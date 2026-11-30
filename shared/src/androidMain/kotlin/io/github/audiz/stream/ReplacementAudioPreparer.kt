package io.github.audiz.stream

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import io.github.audiz.util.AppLogger
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Часть файлов F_ckCensor — fragmented MP4/AAC: `mvhd`/`mdhd` duration = 0,
 * длительность лежит во фрагментах. Android MediaPlayer показывает первый фрагмент
 * (около 10 секунд), поэтому такой файл один раз перепаковывается в обычный MP4.
 */
internal object ReplacementAudioPreparer {

    fun isFragmentedMp4(head: ByteArray): Boolean {
        if (head.size < 12) return false
        fun tag(offset: Int): String =
            String(head, offset, 4, Charsets.ISO_8859_1)
        return tag(0) == "styp" || tag(4) == "ftyp"
    }

    fun remux(
        context: Context,
        cacheKey: String,
        data: ByteArray,
        expectedDurationMs: Long? = null,
    ): String? {
        if (data.size < 16) return null
        val dir = File(context.cacheDir, "fckcensor_audio").apply { mkdirs() }
        val output = File(dir, "${sha256(cacheKey)}.m4a")
        if (output.exists() && output.length() > 0L) return output.absolutePath

        val input = File.createTempFile("fckcensor_in_", ".mp4", dir)
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        try {
            input.writeBytes(data)
            extractor = MediaExtractor()
            extractor.setDataSource(input.absolutePath)

            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    audioFormat = format
                    break
                }
            }
            if (audioTrack < 0 || audioFormat == null) {
                AppLogger.w("FckCensor", "В fMP4 не найдена аудиодорожка")
                return null
            }

            extractor.selectTrack(audioTrack)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val maxInputSize = try {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } catch (_: Throwable) {
                0
            }.takeIf { it > 0 } ?: (1 shl 20)
            val buffer = ByteBuffer.allocateDirect(maxInputSize)
            val info = MediaCodec.BufferInfo()
            var samples = 0

            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(outTrack, buffer, info)
                samples++
                if (!extractor.advance()) break
            }

            if (samples == 0) return null
            muxer.stop()
            muxer.release()
            muxer = null
            if (!hasExpectedDuration(output, expectedDurationMs)) {
                AppLogger.w("FckCensor", "После ремукса длительность не совпала, играем оригинал")
                output.delete()
                return null
            }
            return output.absolutePath.takeIf { output.length() > 0L }
        } catch (t: Throwable) {
            AppLogger.e("FckCensor", "Не удалось перепаковать fMP4: ${t.message}", t)
            output.delete()
            return null
        } finally {
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor?.release()
            } catch (_: Throwable) {
            }
            input.delete()
        }
    }

    private fun hasExpectedDuration(file: File, expectedMs: Long?): Boolean {
        if (expectedMs == null || expectedMs < 30_000L) return true
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val actual = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            actual > 0L && actual >= expectedMs / 2
        } catch (_: Throwable) {
            false
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
