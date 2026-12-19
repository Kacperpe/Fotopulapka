package pl.kacperpe.fotopulapka

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Skleja kilka plików mp4 (ten sam kodek) w jeden, bez rekompresji. */
object ClipMerger {

    /** Zwraca długość sklejonego klipu w mikrosekundach. */
    fun merge(files: List<File>, out: File): Long {
        require(files.isNotEmpty())

        var rotation = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(files.last().absolutePath)
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotation)
        var videoTrack = -1
        var audioTrack = -1
        var started = false
        var offsetUs = 0L
        val buf = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()

        try {
            for (f in files) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(f.absolutePath)
                    val map = HashMap<Int, Int>()
                    for (t in 0 until ex.trackCount) {
                        val fmt = ex.getTrackFormat(t)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                        if (mime.startsWith("video/")) {
                            if (!started && videoTrack < 0) videoTrack = muxer.addTrack(fmt)
                            if (videoTrack >= 0) map[t] = videoTrack
                        } else if (mime.startsWith("audio/")) {
                            if (!started && audioTrack < 0) audioTrack = muxer.addTrack(fmt)
                            if (audioTrack >= 0) map[t] = audioTrack
                        }
                    }
                    if (!started) {
                        if (videoTrack < 0) continue
                        muxer.start()
                        started = true
                    }
                    for (t in map.keys) ex.selectTrack(t)

                    var segMaxUs = 0L
                    while (true) {
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0) break
                        val track = map[ex.sampleTrackIndex]
                        val t = ex.sampleTime
                        if (track != null) {
                            val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            info.set(0, size, (t + offsetUs).coerceAtLeast(0L), flags)
                            muxer.writeSampleData(track, buf, info)
                            if (t > segMaxUs) segMaxUs = t
                        }
                        ex.advance()
                    }
                    offsetUs += segMaxUs + 33_000
                } finally {
                    try { ex.release() } catch (_: Exception) {}
                }
            }
        } finally {
            try { if (started) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
        if (!started) throw IllegalStateException("brak wideo w segmentach")
        return offsetUs
    }
}
