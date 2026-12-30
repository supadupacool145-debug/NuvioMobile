@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.app.features.player.cast

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.decoder.ffmpeg.AudioSyncFfmpegDecoder
import com.nuvio.app.features.player.cast.convert.AacConfig
import com.nuvio.app.features.player.cast.convert.AacFrame
import com.nuvio.app.features.player.cast.convert.AudioTrackInfo
import com.nuvio.app.features.player.cast.convert.AudioTranscoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Decodes any common film sound and encodes it as stereo AAC, which every Cast device plays. */
class CastAudioTranscoder private constructor(private val decoder: PcmDecoder, sourceRate: Int) : AudioTranscoder {
    private val outputRate = if (sourceRate % 44_100 == 0) 44_100 else 48_000
    override val config = AacConfig(stereoAacConfig(outputRate))
    private val encoder = AacEncoder(outputRate)

    // Position of the next PCM frame, in output samples from the start of the film.
    private var written = -1L
    private var stereo = ShortArray(0)
    private var resamplePhase = 0.0
    private var heldLeft = 0f
    private var heldRight = 0f
    private var firstTimeUs = -1L
    private var isDecoderLost = false

    override fun convert(data: ByteArray, timeUs: Long): List<AacFrame> {
        if (firstTimeUs < 0) firstTimeUs = timeUs
        if (!isDecoderLost) {
            try {
                decoder.decode(data, timeUs, ::onPcm)
            } catch (error: InterruptedException) {
                throw error
            } catch (error: Exception) {
                // The film goes on in silence, until a jump starts a new decoder.
                Log.w("NuvioCast", "Sound decoder lost", error)
                isDecoderLost = true
            }
        }
        // Sound that stays away would stop the TV, which waits for it. Decoders hold back far less than this.
        val now = timeUs * outputRate / 1_000_000
        val reached = if (written >= 0) written else firstTimeUs * outputRate / 1_000_000
        if (now - reached > outputRate) silenceUntil(now - outputRate / 2)
        return encoder.take()
    }

    private fun silenceUntil(position: Long) {
        if (written < 0) {
            written = firstTimeUs * outputRate / 1_000_000
            encoder.start(written)
        }
        val quiet = ShortArray(outputRate * 2)
        while (written < position) {
            val count = minOf(position - written, outputRate.toLong()).toInt()
            encoder.write(quiet, count)
            written += count
        }
    }

    override fun finish(): List<AacFrame> {
        if (!isDecoderLost) runCatching { decoder.finish(::onPcm) }
        encoder.finish()
        return encoder.take()
    }

    override fun close() {
        runCatching { decoder.close() }
        runCatching { encoder.close() }
    }

    private fun onPcm(pcm: FloatArray, frames: Int, channels: Int, rate: Int, timeUs: Long) {
        val expected = timeUs * outputRate / 1_000_000
        if (written < 0) {
            written = expected
            encoder.start(expected)
        }
        // Fill real gaps with silence so that the sound stays with the picture.
        val gap = expected - written
        if (gap > outputRate / 10 && gap < outputRate * 600L) silenceUntil(expected)
        // Sound for a time that already went out would push everything after it back.
        val late = if (gap < -outputRate) minOf(-gap * rate / outputRate, frames.toLong()).toInt() else 0
        if (late == frames) return
        val step = rate.toDouble() / outputRate
        val room = (frames / step).toInt() + 2
        if (stereo.size < room * 2) stereo = ShortArray(room * 2)
        var produced = 0
        var position = resamplePhase
        val used = frames - late
        for (index in 0 until used) {
            val at = (index + late) * channels
            val left = mix(pcm, at, channels, right = false)
            val right = mix(pcm, at, channels, right = true)
            // Linear interpolation between the previous and this frame.
            while (position <= index) {
                val part = (position - (index - 1)).toFloat().coerceIn(0f, 1f)
                stereo[produced * 2] = toShort(heldLeft + (left - heldLeft) * part)
                stereo[produced * 2 + 1] = toShort(heldRight + (right - heldRight) * part)
                produced++
                position += step
            }
            heldLeft = left
            heldRight = right
        }
        resamplePhase = position - used
        encoder.write(stereo, produced)
        written += produced
    }

    /** Channel order FL, FR, FC, LFE, then the surrounds. Bass is left out, as usual in stereo. */
    private fun mix(pcm: FloatArray, at: Int, channels: Int, right: Boolean): Float {
        val side = if (right) 1 else 0
        if (channels == 1) return pcm[at]
        val front = pcm[at + side]
        if (channels == 2) return front
        val center = if (channels == 4) 0f else pcm[at + 2]
        var surround = 0f
        when (channels) {
            4 -> surround = pcm[at + 2 + side]
            5 -> surround = pcm[at + 3 + side]
            6 -> surround = pcm[at + 4 + side]
            7 -> surround = pcm[at + 5 + side]
            8 -> surround = (pcm[at + 4 + side] + pcm[at + 6 + side]) * 0.7f
        }
        return (front + 0.707f * center + 0.5f * surround) * 0.75f
    }

    private fun toShort(value: Float): Short = (value * 32_767f).coerceIn(-32_768f, 32_767f).toInt().toShort()

    companion object {
        /** Null when nothing on this phone decodes [track]; the film then plays without sound. */
        fun create(track: AudioTrackInfo): CastAudioTranscoder? {
            val decoder = runCatching { decoderFor(track) }
                .onFailure { Log.w("NuvioCast", "No decoder for ${track.matroskaCodec}", it) }
                .getOrNull() ?: return null
            return runCatching { CastAudioTranscoder(decoder, track.sampleRate) }
                .onFailure {
                    Log.w("NuvioCast", "No AAC encoder", it)
                    decoder.close()
                }
                .getOrNull()
        }

        private fun decoderFor(track: AudioTrackInfo): PcmDecoder? {
            val codec = track.matroskaCodec
            val mime = when {
                codec.startsWith("A_AC3") -> "audio/ac3"
                codec.startsWith("A_EAC3") -> "audio/eac3"
                codec.startsWith("A_DTS") -> "audio/vnd.dts"
                codec.startsWith("A_TRUEHD") -> "audio/true-hd"
                codec == "A_MPEG/L3" -> "audio/mpeg"
                codec.startsWith("A_AAC") -> "audio/mp4a-latm"
                codec == "A_FLAC" -> "audio/flac"
                codec == "A_OPUS" -> "audio/opus"
                codec == "A_VORBIS" -> "audio/vorbis"
                codec == "A_MPEG/L2" -> "audio/mpeg-L2"
                codec.startsWith("A_PCM/") -> return RawPcmDecoder(track)
                else -> return null
            }
            val needsSetup = mime in setOf("audio/mp4a-latm", "audio/flac", "audio/opus", "audio/vorbis")
            if (!needsSetup && AudioSyncFfmpegDecoder.supports(mime)) return FfmpegPcmDecoder(mime, track)
            return MediaCodecPcmDecoder(mime, track)
        }

        private fun stereoAacConfig(rate: Int): ByteArray {
            val index = AacConfig.SAMPLE_RATES.indexOf(rate)
            return byteArrayOf(((2 shl 3) or (index shr 1)).toByte(), (((index and 1) shl 7) or (2 shl 3)).toByte())
        }
    }
}

private typealias PcmSink = (pcm: FloatArray, frames: Int, channels: Int, rate: Int, timeUs: Long) -> Unit

private interface PcmDecoder {
    fun decode(data: ByteArray, timeUs: Long, sink: PcmSink)
    fun finish(sink: PcmSink)
    fun close()
}

/** Sound that is stored as it is. */
private class RawPcmDecoder(private val track: AudioTrackInfo) : PcmDecoder {
    private val isFloat = track.matroskaCodec == "A_PCM/FLOAT/IEEE"
    private val isBigEndian = track.matroskaCodec == "A_PCM/INT/BIG"
    private val width = track.bitDepth / 8

    init {
        require(if (isFloat) width == 4 else width in 2..4) { "PCM of ${track.bitDepth} bits" }
        require(track.channels > 0 && track.sampleRate > 0)
    }

    override fun decode(data: ByteArray, timeUs: Long, sink: PcmSink) {
        val frames = data.size / (width * track.channels)
        val samples = FloatArray(frames * track.channels) { index ->
            var value = 0
            for (byte in 0 until width) {
                val at = index * width + if (isBigEndian) byte else width - 1 - byte
                value = (value shl 8) or (data[at].toInt() and 0xFF)
            }
            if (isFloat) Float.fromBits(value) else (value shl (32 - 8 * width)) / 2_147_483_648f
        }
        if (frames > 0) sink(samples, frames, track.channels, track.sampleRate, timeUs)
    }

    override fun finish(sink: PcmSink) = Unit
    override fun close() = Unit
}

private class FfmpegPcmDecoder(mime: String, track: AudioTrackInfo) : PcmDecoder {
    private val format = Format.Builder().setSampleMimeType(mime)
        .setChannelCount(track.channels).setSampleRate(track.sampleRate)
        .setMaxInputSize(MAX_FRAME_BYTES).build()
    private var decoder = AudioSyncFfmpegDecoder(format)
    private var samples = FloatArray(0)

    override fun decode(data: ByteArray, timeUs: Long, sink: PcmSink) {
        try {
            var attempts = 0
            while (!decoder.queue(data, timeUs)) {
                drain(sink)
                if (++attempts > 1_000) return
                Thread.sleep(1)
            }
            drain(sink)
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            // One damaged frame must not end the sound of the whole film.
            Log.w("NuvioCast", "Sound decoder restarted", error)
            runCatching { decoder.release() }
            decoder = AudioSyncFfmpegDecoder(format)
        }
    }

    override fun finish(sink: PcmSink) {
        repeat(20) {
            runCatching { drain(sink) }
            Thread.sleep(10)
        }
    }

    override fun close() = decoder.release()

    private fun drain(sink: PcmSink) = decoder.drain { buffer, timeUs ->
        val floats = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val count = floats.remaining()
        if (samples.size < count) samples = FloatArray(count)
        floats.get(samples, 0, count)
        val channels = decoder.channelCount.coerceAtLeast(1)
        sink(samples, count / channels, channels, decoder.sampleRate, timeUs)
    }

    private companion object {
        const val MAX_FRAME_BYTES = 64 * 1024
    }
}

private class MediaCodecPcmDecoder(private val mime: String, private val track: AudioTrackInfo) : PcmDecoder {
    private var codec = start()
    private var restarts = 0
    private val info = MediaCodec.BufferInfo()
    private var channels = track.channels
    private var rate = track.sampleRate
    private var isFloat = false
    private var samples = FloatArray(0)

    private fun start(): MediaCodec {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            val format = MediaFormat.createAudioFormat(mime, track.sampleRate, track.channels)
            setupData(mime, track.codecPrivate).forEachIndexed { index, data ->
                format.setByteBuffer("csd-$index", ByteBuffer.wrap(data))
            }
            codec.configure(format, null, null, 0)
            codec.start()
            return codec
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    override fun decode(data: ByteArray, timeUs: Long, sink: PcmSink) {
        // Android's Vorbis decoder expects the page's sample count after each packet; -1 means unknown.
        val packet = if (mime == "audio/vorbis") data + ByteArray(4) { -1 } else data
        try {
            queue(packet, timeUs, sink)
        } catch (error: IllegalStateException) {
            // One damaged frame must not end the sound of the whole film.
            if (++restarts > 20) throw error
            Log.w("NuvioCast", "Sound decoder restarted", error)
            runCatching { codec.release() }
            codec = start()
        }
    }

    private fun queue(data: ByteArray, timeUs: Long, sink: PcmSink) {
        repeat(200) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val input = codec.getInputBuffer(index)!!
                input.clear()
                val fits = data.size <= input.remaining()
                if (fits) input.put(data)
                codec.queueInputBuffer(index, 0, if (fits) data.size else 0, timeUs, 0)
                drain(sink, 0)
                return
            }
            drain(sink, 0)
        }
    }

    override fun finish(sink: PcmSink) {
        val index = codec.dequeueInputBuffer(100_000)
        if (index < 0) return
        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        repeat(100) { if (drain(sink, 10_000)) return }
    }

    override fun close() = codec.release()

    private fun drain(sink: PcmSink, timeoutUs: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                isFloat = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            } else if (index >= 0) {
                val output = codec.getOutputBuffer(index)
                if (output != null && info.size > 0) {
                    output.position(info.offset).limit(info.offset + info.size)
                    val data = output.slice().order(ByteOrder.nativeOrder())
                    val count = if (isFloat) data.remaining() / 4 else data.remaining() / 2
                    if (samples.size < count) samples = FloatArray(count)
                    if (isFloat) {
                        data.asFloatBuffer().get(samples, 0, count)
                    } else {
                        val shorts = data.asShortBuffer()
                        for (i in 0 until count) samples[i] = shorts.get(i) / 32_768f
                    }
                    sink(samples, count / channels, channels, rate, info.presentationTimeUs)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false
            }
        }
    }

    private fun setupData(mime: String, private: ByteArray): List<ByteArray> = when {
        private.isEmpty() -> emptyList()
        mime == "audio/opus" -> {
            val skip = if (private.size >= 12) (private[10].toInt() and 0xFF) or ((private[11].toInt() and 0xFF) shl 8) else 0
            listOf(private, nanoseconds(skip * 1_000_000_000L / 48_000), nanoseconds(80_000_000))
        }
        mime == "audio/vorbis" -> {
            // Three headers behind their Xiph-laced sizes; decoders want the first and the last.
            var position = 1
            fun size(): Int {
                var total = 0
                while (true) {
                    val value = private[position++].toInt() and 0xFF
                    total += value
                    if (value != 255) return total
                }
            }
            val first = size()
            val second = size()
            listOf(private.copyOfRange(position, position + first), private.copyOfRange(position + first + second, private.size))
        }
        else -> listOf(private)
    }

    private fun nanoseconds(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array()
}

private class AacEncoder(private val rate: Int) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private val ready = ArrayList<AacFrame>()
    private var base = 0L
    private var queued = 0L
    private var frames = 0L
    private var delay = 0
    private var ended = false

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    fun start(position: Long) { base = position }

    fun write(stereo: ShortArray, count: Int) {
        var done = 0
        var attempts = 0
        while (done < count) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) {
                drain(0)
                if (++attempts > 500) throw IllegalStateException("AAC encoder stopped")
                continue
            }
            val input = codec.getInputBuffer(index)!!.order(ByteOrder.nativeOrder())
            input.clear()
            val now = minOf(count - done, input.remaining() / 4)
            input.asShortBuffer().put(stereo, done * 2, now * 2)
            codec.queueInputBuffer(index, 0, now * 4, queued * 1_000_000 / rate, 0)
            queued += now
            done += now
            drain(0)
        }
    }

    fun finish() {
        val index = codec.dequeueInputBuffer(100_000)
        if (index < 0) return
        codec.queueInputBuffer(index, 0, 0, queued * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        repeat(100) { if (!ended) drain(10_000) }
    }

    fun take(): List<AacFrame> {
        drain(0)
        return ready.toList().also { ready.clear() }
    }

    fun close() = codec.release()

    private fun drain(timeoutUs: Long) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Encoders start with some silence of their own. Android's own one has 2048 samples of it
                // and does not say so.
                val format = codec.outputFormat
                val reported = if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY)) format.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
                delay = when {
                    reported > 0 -> reported
                    codec.name.contains("android", true) || codec.name.contains("google", true) -> 2_048
                    else -> 1_024
                }
                Log.i("NuvioCast", "AAC encoder ${codec.name} delay=$delay")
            } else if (index >= 0) {
                val output = codec.getOutputBuffer(index)
                if (output != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = ByteArray(info.size)
                    output.position(info.offset)
                    output.get(data)
                    val position = base + frames * 1_024 - delay
                    frames++
                    if (position >= 0) ready += AacFrame(position, data)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    ended = true
                    return
                }
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }
}
