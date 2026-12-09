package org.vitrivr.engine.index.decode

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FrameGrabber
import org.bytedeco.javacv.Java2DFrameConverter
import org.vitrivr.engine.core.context.Context
import org.vitrivr.engine.core.model.content.element.ContentElement
import org.vitrivr.engine.core.model.relationship.Relationship
import org.vitrivr.engine.core.model.retrievable.Ingested
import org.vitrivr.engine.core.model.retrievable.Retrievable
import org.vitrivr.engine.core.model.retrievable.attributes.SourceAttribute
import org.vitrivr.engine.core.model.retrievable.attributes.time.ShotAudioRangeAttribute
import org.vitrivr.engine.core.model.retrievable.attributes.time.TimeRangeAttribute
import org.vitrivr.engine.core.operators.Operator
import org.vitrivr.engine.core.operators.OperatorFactory
import org.vitrivr.engine.core.operators.ingest.Decoder
import org.vitrivr.engine.core.source.MediaType
import org.vitrivr.engine.core.source.file.FileSource
import org.vitrivr.engine.core.util.extension.loadServiceForName
import org.vitrivr.engine.index.util.boundary.MediaSegmentDescriptor
import org.vitrivr.engine.index.util.boundary.ShotBoundaryProviderFactory
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Decodes one representative frame and one audio segment per inclusive master-shot boundary.
 * Uses presentation timestamps when the supplied frame indices extend past the video stream.
 */
class MasterShotBoundaryDecoder : OperatorFactory {
    private val logger = KotlinLogging.logger {}

    override fun newOperator(
        name: String, inputs: Map<String, Operator<out Retrievable>>, context: Context
    ): Decoder {
        val input = inputs.values.single()
        val providerName = context[name, "sbProvider"] ?: "FileSystemShotBoundaryProvider"
        val provider = requireNotNull(loadServiceForName<ShotBoundaryProviderFactory>(providerName)) {
            "Unknown shot boundary provider: $providerName."
        }.newShotBoundaryProvider(name, context)
        val sampleSize = context[name, "videoSampleSize"]?.toInt() ?: 512
        val decodeShotAudio = context[name, "decodeShotAudio"]?.toBooleanStrict() ?: true
        require(sampleSize > 0) { "videoSampleSize must be positive." }

        return object : Decoder {
            override val name = name
            override val input = input

            override fun toFlow(scope: CoroutineScope) = flow {
                input.toFlow(scope).collect { sourceItem ->
                    val source = sourceItem.filteredAttribute(SourceAttribute::class.java)?.source
                    if (source?.type != MediaType.VIDEO) {
                        emit(sourceItem)
                        return@collect
                    }
                    require(source is FileSource) { "MasterShotBoundaryDecoder requires a local video file." }
                    val fileName = source.path.fileName.toString()
                    val shots = provider.decode(fileName.substringBeforeLast('.'))
                    require(shots.isNotEmpty()) { "No master-shot boundaries for ${source.name}." }
                    require(shots.all { it.start >= 0 && it.end >= it.start && it.endAbs >= it.startAbs } &&
                        shots.zipWithNext().all { (a, b) -> a.end < b.start && a.startAbs <= b.startAbs }) {
                        "Master shots must have ordered start times and disjoint frame ranges in ${source.name}."
                    }
                    FFmpegFrameGrabber(source.path.toFile()).use { video ->
                        video.start()
                        val fps = video.videoFrameRate
                        require(fps.isFinite() && fps > 0) { "Invalid video frame rate for ${source.name}." }
                        val frameDurationNs = (1_000_000_000.0 / fps).toLong()
                        val lastBoundaryFrame = shots.last().end
                        val frameCount = video.formatContext.streams(video.videoStream).nb_frames()
                        val hasLastBoundaryFrame = if (frameCount > 0) {
                            lastBoundaryFrame < frameCount
                        } else {
                            hasFrameAt(source, lastBoundaryFrame)
                        }
                        // Resolve the mode before emitting any data for this video.
                        val targets = if (hasLastBoundaryFrame) {
                            shots.map { it.start + (it.end - it.start) / 2 }
                        } else {
                            logger.warn {
                                "Shot boundary frame $lastBoundaryFrame exceeds the frame range of ${source.name}. " +
                                    "Selecting representative frames by timestamp."
                            }
                            selectFramesByTimestamp(source, shots)
                        }
                        emit(sourceItem)
                        FFmpegFrameGrabber(source.path.toFile()).use { audio ->
                            val hasAudio = decodeShotAudio && video.audioChannels > 0
                            if (hasAudio) {
                                audio.audioChannels = 1
                                audio.sampleRate = AUDIO_SAMPLE_RATE
                                audio.sampleMode = FrameGrabber.SampleMode.SHORT
                                audio.start()
                            }
                            Java2DFrameConverter().use { converter ->
                                var frameIndex = -1
                                val audioCursor = if (hasAudio) ShotAudioCursor(audio) else null
                                for ((index, shot) in shots.withIndex()) {
                                    val target = targets[index]
                                    while (frameIndex < target - 1) {
                                        checkNotNull(video.grabUnprocessedImage()) {
                                            "Missing frame $target in ${source.name}."
                                        }
                                        frameIndex++
                                    }
                                    val frame = checkNotNull(video.grabImage()) { "Missing frame $target in ${source.name}." }
                                    frameIndex++
                                    val image = resizedCopy(converter.convert(frame), sampleSize)
                                    val content = mutableListOf<ContentElement<*>>(context.contentFactory.newImageContent(image))
                                    val start = shot.startAbs.toNanos()
                                    val end = shot.endAbs.toNanos()
                                    val audioEnd = end + frameDurationNs
                                    val nextStart = shots.getOrNull(index + 1)?.startAbs?.toNanos()
                                    val audioEndExclusive = if (nextStart == null) audioEnd else minOf(audioEnd, nextStart)
                                    // Preserve the shot's time range while keeping shared audio with the later shot.
                                    val audioReadEnd = if (nextStart != null && end >= nextStart) nextStart else audioEnd
                                    audioCursor?.read(start, audioReadEnd)?.let { samples ->
                                        content.add(context.contentFactory.newAudioContent(1, AUDIO_SAMPLE_RATE, samples))
                                    }
                                    val id = UUID.randomUUID()
                                    emit(Ingested(
                                        id, "SEGMENT", content,
                                        attributes = setOf(
                                            SourceAttribute(source), TimeRangeAttribute(start, end),
                                            ShotAudioRangeAttribute(start, audioEndExclusive)
                                        ),
                                        relationships = setOf(Relationship.ById(id, "partOf", sourceItem.id, false)),
                                        transient = false
                                    ))
                                }
                            }
                        }
                    }
                }
            }.flowOn(Dispatchers.IO)
        }
    }

    /** Checks the required frame directly when the container has no video frame count. */
    private fun hasFrameAt(source: FileSource, target: Int): Boolean =
        FFmpegFrameGrabber(source.path.toFile()).use { video ->
            video.start()
            for (index in 0..target) {
                if (video.grabUnprocessedImage() == null) return false
            }
            true
        }

    /** Maps source timestamps to decoded frame indices before the normal extraction pass. */
    private fun selectFramesByTimestamp(source: FileSource, shots: List<MediaSegmentDescriptor>): List<Int> =
        FFmpegFrameGrabber(source.path.toFile()).use { video ->
            video.start()
            var frame = video.grabUnprocessedImage()
            var frameIndex = 0
            var lastTarget = -1
            shots.map { shot ->
                // JavaCV reports presentation timestamps at microsecond precision.
                val start = Math.round(shot.startAbs.toNanos() / 1000.0)
                val end = Math.round(shot.endAbs.toNanos() / 1000.0)
                val midpoint = start + (end - start) / 2
                var earlierIndex = -1
                var earlierTimestamp = 0L
                while (true) {
                    val timestamp = frame?.timestamp ?: break
                    if (frameIndex > lastTarget && timestamp >= midpoint) break
                    if (frameIndex > lastTarget && timestamp >= start) {
                        earlierIndex = frameIndex
                        earlierTimestamp = timestamp
                    }
                    frame = video.grabUnprocessedImage()
                    frameIndex++
                }
                val laterTimestamp = frame?.timestamp
                lastTarget = if (laterTimestamp != null && laterTimestamp <= end &&
                    (earlierIndex < 0 || laterTimestamp - midpoint < midpoint - earlierTimestamp)
                ) {
                    frameIndex
                } else {
                    check(earlierIndex >= 0) {
                        "No next video frame in shot ${shot.startAbs}–${shot.endAbs} of ${source.name}."
                    }
                    earlierIndex
                }
                lastTarget
            }
        }

    /** Advances the video decoder without converting the frame's pixel format. */
    private fun FFmpegFrameGrabber.grabUnprocessedImage() =
        grabFrame(false, true, false, false, false)

    private fun resizedCopy(image: BufferedImage, maxSide: Int): BufferedImage {
        val scale = (maxSide.toDouble() / maxOf(image.width, image.height)).coerceAtMost(1.0)
        val copy = BufferedImage(
            (image.width * scale).roundToInt().coerceAtLeast(1),
            (image.height * scale).roundToInt().coerceAtLeast(1),
            BufferedImage.TYPE_INT_RGB
        )
        val graphics = copy.createGraphics()
        try {
            graphics.drawImage(image, 0, 0, copy.width, copy.height, null)
        } finally {
            graphics.dispose()
        }
        return copy
    }

    /** Keeps the first audio frame that crosses a boundary for the next shot. */
    private class ShotAudioCursor(private val audio: FFmpegFrameGrabber) {
        private var frame = audio.grabSamples()

        fun read(startNs: Long, endNs: Long): ShortBuffer? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val current = frame ?: break
                val start = current.timestamp * 1000
                if (start >= endNs) break
                val samples = (current.samples.single() as ShortBuffer).duplicate()
                val count = samples.remaining()
                val from = sampleOffset(startNs - start, count)
                val until = sampleOffset(endNs - start, count)
                for (i in from until until) {
                    val value = samples[samples.position() + i].toInt()
                    bytes.write(value and 0xff)
                    bytes.write((value shr 8) and 0xff)
                }
                if (until < count) break
                frame = audio.grabSamples()
            }
            if (bytes.size() == 0) return null
            return ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        }

        private fun sampleOffset(offsetNs: Long, count: Int): Int =
            ceil(offsetNs * (AUDIO_SAMPLE_RATE / 1_000_000_000.0)).toInt().coerceIn(0, count)
    }

    private companion object {
        const val AUDIO_SAMPLE_RATE = 16000
    }
}
