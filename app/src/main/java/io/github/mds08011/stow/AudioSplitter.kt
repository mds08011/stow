package io.github.mds08011.stow

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Android half of sending a long recording in pieces: measuring it, copying a stretch
 * of it into a file of its own, and listening for a pause near a planned cut. The plan is
 * in [AudioPieces].
 *
 * A piece is copied, not re-encoded: the compressed audio frames between two times go into
 * a new file as they are. It is quick, it loses nothing, and the source is only read.
 */
object AudioSplitter {

    /**
     * One piece as written. [endMs] is where the next piece starts. [reachedEnd] means
     * the audio ran out, and [endMs] is then just past the last frame there was.
     */
    data class Cut(val endMs: Long, val bytes: Long, val reachedEnd: Boolean)

    private const val FALLBACK_BUFFER_BYTES = 256 * 1024

    /** Listening for a pause is a nicety. It never holds a note up for longer than this. */
    private const val LISTEN_DEADLINE_MS = 4_000L
    private const val CODEC_TIMEOUT_US = 10_000L

    /** The recording's length, or null when it cannot be read as audio. */
    fun durationMs(file: File): Long? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val track = audioTrack(extractor) ?: return null
            val format = extractor.getTrackFormat(track)
            if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
            (format.getLong(MediaFormat.KEY_DURATION) / 1000).takeIf { it > 0 }
        } catch (e: Exception) {
            null
        } finally {
            release(extractor)
        }
    }

    /**
     * Copies the audio from [startMs] up to [endMs] into [out], stopping early if the piece
     * would pass [maxBytes]. Throws when the source cannot be read or [out] cannot be
     * written. A [Cut] of no bytes means nothing was left to copy.
     */
    @Throws(IOException::class)
    fun cut(source: File, startMs: Long, endMs: Long, out: File, maxBytes: Long): Cut {
        val result = try {
            copyStretch(source, startMs, endMs, out, maxBytes)
        } catch (e: IOException) {
            out.delete()
            throw e
        } catch (e: Exception) {
            out.delete()
            throw IOException("could not cut the recording: ${e.message}", e)
        }
        if (result.bytes == 0L) out.delete()
        return result
    }

    private fun copyStretch(source: File, startMs: Long, endMs: Long, out: File, maxBytes: Long): Cut {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val track = audioTrack(extractor) ?: throw IOException("no audio track")
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            // The seek lands on or before the start. The piece before ended exactly at
            // startMs, so anything before it is already transcribed.
            while (extractor.sampleTime in 0 until startUs) {
                if (!extractor.advance()) break
            }

            val declared = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            val buffer = ByteBuffer.allocate(maxOf(declared, FALLBACK_BUFFER_BYTES))
            val info = MediaCodec.BufferInfo()

            if (out.exists()) out.delete()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(format)
            muxer.start()

            var firstUs = -1L
            var lastUs = startUs
            var written = 0L
            var samples = 0
            var reachedEnd = false
            var nextUs = endUs
            while (true) {
                val at = extractor.sampleTime
                if (at < 0) {
                    reachedEnd = true
                    break
                }
                if (at >= endUs) {
                    nextUs = at
                    break
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    reachedEnd = true
                    break
                }
                if (samples > 0 && written + size > maxBytes) {
                    nextUs = at
                    break
                }
                if (firstUs < 0) firstUs = at
                lastUs = at
                // Every compressed audio frame stands on its own, so each is a key frame.
                info.set(0, size, at - firstUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(outTrack, buffer, info)
                written += size
                samples++
                if (!extractor.advance()) {
                    reachedEnd = true
                    break
                }
            }

            if (samples == 0) {
                // Nothing was left to copy. The caller removes the empty file.
                return Cut(endMs = startMs, bytes = 0L, reachedEnd = true)
            }
            // The file is not whole until the muxer has closed it.
            muxer.stop()
            // Where the audio ran out is where the last frame was, not where the file says
            // it ends. The caller compares the two, and so notices a file that stops short.
            val end = if (reachedEnd) lastUs / 1000 + 1 else nextUs / 1000
            return Cut(endMs = end, bytes = out.length(), reachedEnd = reachedEnd)
        } finally {
            if (muxer != null) {
                try {
                    // After a failure part way, or with nothing written. A muxer already
                    // stopped refuses a second stop, which is the ordinary case here.
                    muxer.stop()
                } catch (e: Exception) {
                    // Nothing more to do with it.
                }
                release(muxer)
            }
            release(extractor)
        }
    }

    /**
     * How loud the recording is, moment by moment, within [windowMs] each side of
     * [targetMs]. Empty when the audio cannot be decoded here or in time: the caller then
     * cuts at the planned time, which always works.
     */
    fun levelsAround(source: File, targetMs: Long, windowMs: Long): List<AudioPieces.Level> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val levels = ArrayList<AudioPieces.Level>()
        try {
            extractor.setDataSource(source.absolutePath)
            val track = audioTrack(extractor) ?: return emptyList()
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return emptyList()
            extractor.selectTrack(track)

            val fromUs = (targetMs - windowMs).coerceAtLeast(0) * 1000
            val toUs = (targetMs + windowMs) * 1000
            extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + LISTEN_DEADLINE_MS
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                // Out of time: what has been heard so far is still worth having.
                if (SystemClock.elapsedRealtime() > deadline) return levels
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)
                        val at = extractor.sampleTime
                        val size = if (input == null || at < 0 || at > toUs) -1 else extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, at, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                if (index >= 0) {
                    if (info.size > 0) {
                        val output = codec.getOutputBuffer(index)
                        if (output != null) {
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            val rms = rmsOf(output)
                            if (!rms.isNaN()) levels += AudioPieces.Level(info.presentationTimeUs / 1000, rms)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            return levels
        } catch (e: Exception) {
            return emptyList()
        } finally {
            if (codec != null) {
                try {
                    codec.stop()
                } catch (e: Exception) {
                    // Already stopped or never started.
                }
                try {
                    codec.release()
                } catch (e: Exception) {
                    // Nothing more to do with it.
                }
            }
            release(extractor)
        }
    }

    /** Loudness of one decoded buffer of 16-bit samples, the decoder's default output. */
    private fun rmsOf(pcm: ByteBuffer): Double {
        val samples = pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
        val count = samples.remaining()
        if (count == 0) return Double.NaN
        var sum = 0.0
        while (samples.hasRemaining()) {
            val v = samples.get().toDouble()
            sum += v * v
        }
        return Math.sqrt(sum / count)
    }

    private fun audioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    private fun release(extractor: MediaExtractor) {
        try {
            extractor.release()
        } catch (e: Exception) {
            // Nothing more to do with it.
        }
    }

    private fun release(muxer: MediaMuxer?) {
        try {
            muxer?.release()
        } catch (e: Exception) {
            // Nothing more to do with it.
        }
    }
}
