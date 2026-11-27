package com.quang.videohoathinh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

class CancelledException : Exception("Đã dừng")

/** Thông tin cơ bản của video gốc. */
data class VideoInfo(
    val width: Int,       // chiều rộng khi đã xoay đúng chiều
    val height: Int,
    val rotation: Int,
    val durationUs: Long,
    val hasAudio: Boolean,
)

object VideoTools {

    fun readInfo(ctx: Context, uri: Uri): VideoInfo {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
            val audio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            if (w <= 0 || h <= 0) throw IllegalStateException("Không đọc được video này")
            val swap = rot == 90 || rot == 270
            return VideoInfo(if (swap) h else w, if (swap) w else h, rot, dur, audio)
        } finally {
            mmr.release()
        }
    }

    /** Kích thước xử lý: cạnh dài nhất <= maxSide, chia hết cho 16 (hợp với bộ mã hóa và mô hình). */
    fun outputSize(info: VideoInfo, maxSide: Int): Pair<Int, Int> {
        val scale = minOf(1f, maxSide.toFloat() / max(info.width, info.height))
        fun r16(v: Float) = max(16, (v / 16f).roundToInt() * 16)
        return Pair(r16(info.width * scale), r16(info.height * scale))
    }

    /** Lấy một khung hình ở giữa video để xem thử. */
    fun grabPreviewFrame(ctx: Context, uri: Uri, info: VideoInfo, outW: Int, outH: Int): Bitmap {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            val frame = mmr.getFrameAtTime(info.durationUs / 2, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: throw IllegalStateException("Không lấy được khung hình")
            // Tùy máy, khung hình có thể chưa được xoay. Nếu chiều dọc/ngang chưa khớp thì tự xoay.
            val wantPortrait = info.height > info.width
            val isPortrait = frame.height > frame.width
            val rot = if (wantPortrait != isPortrait && info.width != info.height) info.rotation else 0
            return transform(frame, Rect(0, 0, frame.width, frame.height), rot, outW, outH)
        } finally {
            mmr.release()
        }
    }

    /** Cắt + xoay + co giãn khung hình về đúng kích thước xử lý (có lọc mịn). */
    fun transform(src: Bitmap, crop: Rect, rotation: Int, outW: Int, outH: Int): Bitmap {
        val m = Matrix()
        m.postTranslate(-crop.left.toFloat(), -crop.top.toFloat())
        m.postRotate(rotation.toFloat())
        // Sau khi xoay, kích thước khung hình
        val rw = if (rotation == 90 || rotation == 270) crop.height() else crop.width()
        val rh = if (rotation == 90 || rotation == 270) crop.width() else crop.height()
        when (rotation) {
            90 -> m.postTranslate(crop.height().toFloat(), 0f)
            180 -> m.postTranslate(crop.width().toFloat(), crop.height().toFloat())
            270 -> m.postTranslate(0f, crop.width().toFloat())
        }
        m.postScale(outW.toFloat() / rw, outH.toFloat() / rh)
        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(dst)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
        canvas.drawBitmap(src, m, paint)
        return dst
    }
}

/**
 * Chuyển cả video: giải mã từng khung hình → vẽ lại kiểu anime → mã hóa H.264 → ghép lại âm thanh gốc.
 */
class VideoConverter(
    private val ctx: Context,
    private val uri: Uri,
    private val outFile: File,
    private val model: AnimeModel,
    private val maxSide: Int,
    private val fps: Int,
    private val onProgress: (fraction: Float, preview: Bitmap?) -> Unit,
    private val isCancelled: () -> Boolean,
) {
    private val timeoutUs = 10_000L

    fun run() {
        val info = VideoTools.readInfo(ctx, uri)
        val (outW, outH) = VideoTools.outputSize(info, maxSide)
        val frameDurUs = 1_000_000L / fps

        val extractor = MediaExtractor()
        extractor.setDataSource(ctx, uri, null)
        var videoTrack = -1
        var audioTrack = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (videoTrack < 0 && mime.startsWith("video/")) videoTrack = i
            if (audioTrack < 0 && mime.startsWith("audio/")) audioTrack = i
        }
        if (videoTrack < 0) throw IllegalStateException("Tệp này không có hình video")
        extractor.selectTrack(videoTrack)
        val inFormat = extractor.getTrackFormat(videoTrack)
        val durationUs = if (info.durationUs > 0) info.durationUs
        else if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 1L

        // Bộ giải mã
        val decoder = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
        inFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        decoder.configure(inFormat, null, null, 0)
        decoder.start()

        // Bộ mã hóa H.264
        val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (outW * outH * fps * 0.25f).toInt().coerceIn(1_500_000, 12_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        outFile.delete()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val mux = MuxState(muxer, if (info.hasAudio) audioTrack else -1, extractor)

        var lastPts = 0L
        try {
            val dInfo = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var nextT = 0L
            var frameIndex = 0L

            while (!outDone) {
                if (isCancelled()) throw CancelledException()
                if (!inDone) {
                    val ii = decoder.dequeueInputBuffer(timeoutUs)
                    if (ii >= 0) {
                        val buf = decoder.getInputBuffer(ii)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            decoder.queueInputBuffer(ii, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val oi = decoder.dequeueOutputBuffer(dInfo, timeoutUs)
                if (oi >= 0) {
                    val pts = dInfo.presentationTimeUs
                    val eos = (dInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (dInfo.size > 0 && pts >= nextT) {
                        val image = decoder.getOutputImage(oi)
                            ?: throw IllegalStateException("Máy không hỗ trợ đọc khung hình kiểu này")
                        val crop = Rect(image.cropRect)
                        val full = yuvToBitmap(image)
                        image.close()
                        decoder.releaseOutputBuffer(oi, false)

                        val small = VideoTools.transform(full, crop, info.rotation, outW, outH)
                        full.recycle()
                        val anime = model.stylize(small)
                        small.recycle()

                        while (nextT <= pts) {
                            encodeFrame(encoder, anime, nextT, mux)
                            lastPts = nextT
                            frameIndex++
                            nextT = frameIndex * frameDurUs
                        }
                        onProgress((pts.toFloat() / durationUs).coerceIn(0f, 1f), anime)
                    } else {
                        decoder.releaseOutputBuffer(oi, false)
                    }
                    if (eos) outDone = true
                }
            }

            // Báo kết thúc cho bộ mã hóa
            var ei: Int
            do {
                ei = encoder.dequeueInputBuffer(timeoutUs)
                if (ei < 0) drainEncoder(encoder, mux, false)
            } while (ei < 0)
            encoder.queueInputBuffer(ei, 0, 0, lastPts + frameDurUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainEncoder(encoder, mux, true)

            if (!mux.started) throw IllegalStateException("Không tạo được video (không có khung hình nào)")
            copyAudio(mux, lastPts + frameDurUs)
            onProgress(1f, null)
        } finally {
            runCatching { decoder.stop() }; runCatching { decoder.release() }
            runCatching { encoder.stop() }; runCatching { encoder.release() }
            runCatching { if (mux.started) muxer.stop() }; runCatching { muxer.release() }
            runCatching { extractor.release() }
        }
    }

    private class MuxState(val muxer: MediaMuxer, val audioSrcTrack: Int, val extractor: MediaExtractor) {
        var started = false
        var videoTrack = -1
        var audioTrack = -1
    }

    private fun encodeFrame(encoder: MediaCodec, bmp: Bitmap, ptsUs: Long, mux: MuxState) {
        var idx: Int
        while (true) {
            idx = encoder.dequeueInputBuffer(timeoutUs)
            if (idx >= 0) break
            drainEncoder(encoder, mux, false)
            if (isCancelled()) throw CancelledException()
        }
        val image = encoder.getInputImage(idx) ?: throw IllegalStateException("Bộ mã hóa video của máy không hỗ trợ")
        writeBitmapToYuv(bmp, image)
        val size = bmp.width * bmp.height * 3 / 2
        encoder.queueInputBuffer(idx, 0, size, ptsUs, 0)
        drainEncoder(encoder, mux, false)
    }

    private fun drainEncoder(encoder: MediaCodec, mux: MuxState, untilEos: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val oi = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                oi == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEos) return
                oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    mux.videoTrack = mux.muxer.addTrack(encoder.outputFormat)
                    if (mux.audioSrcTrack >= 0) {
                        mux.audioTrack = try {
                            mux.muxer.addTrack(mux.extractor.getTrackFormat(mux.audioSrcTrack))
                        } catch (e: Exception) {
                            -1 // Âm thanh định dạng lạ: bỏ qua, vẫn giữ video
                        }
                    }
                    mux.muxer.start()
                    mux.started = true
                }
                oi >= 0 -> {
                    val buf = encoder.getOutputBuffer(oi)!!
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0 && !isConfig && mux.started) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        mux.muxer.writeSampleData(mux.videoTrack, buf, info)
                    }
                    encoder.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun copyAudio(mux: MuxState, endUs: Long) {
        if (mux.audioTrack < 0) return
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            ex.selectTrack(mux.audioSrcTrack)
            val fmt = ex.getTrackFormat(mux.audioSrcTrack)
            val cap = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 1 shl 20
            val buf = ByteBuffer.allocateDirect(max(cap, 64 * 1024))
            val info = MediaCodec.BufferInfo()
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val t = ex.sampleTime
                if (t > endUs) break
                info.set(0, n, t, if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.muxer.writeSampleData(mux.audioTrack, buf, info)
                ex.advance()
            }
        } finally {
            ex.release()
        }
    }

    // ---------- Chuyển đổi màu ----------

    private fun planeBytes(p: Image.Plane): ByteArray {
        val b = p.buffer
        b.rewind()
        val arr = ByteArray(b.remaining())
        b.get(arr)
        return arr
    }

    /** YUV_420_888 (bộ giải mã) → Bitmap ARGB, giữ nguyên kích thước ảnh. */
    private fun yuvToBitmap(image: Image): Bitmap {
        val w = image.width
        val h = image.height
        val planes = image.planes
        val y = planeBytes(planes[0]); val u = planeBytes(planes[1]); val v = planeBytes(planes[2])
        val yRow = planes[0].rowStride; val yPix = planes[0].pixelStride
        val uRow = planes[1].rowStride; val uPix = planes[1].pixelStride
        val vRow = planes[2].rowStride; val vPix = planes[2].pixelStride
        val out = IntArray(w * h)
        for (j in 0 until h) {
            val yOff = j * yRow
            val uOff = (j shr 1) * uRow
            val vOff = (j shr 1) * vRow
            for (i in 0 until w) {
                val yi = yOff + i * yPix
                val Y = if (yi < y.size) (y[yi].toInt() and 0xFF) - 16 else 0
                val ui = uOff + (i shr 1) * uPix
                val vi = vOff + (i shr 1) * vPix
                val U = (if (ui < u.size) u[ui].toInt() and 0xFF else 128) - 128
                val V = (if (vi < v.size) v[vi].toInt() and 0xFF else 128) - 128
                val c = 298 * (if (Y < 0) 0 else Y)
                var r = (c + 409 * V + 128) shr 8
                var g = (c - 100 * U - 208 * V + 128) shr 8
                var b = (c + 516 * U + 128) shr 8
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                out[j * w + i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Bitmap ARGB → ảnh YUV_420_888 đầu vào của bộ mã hóa. */
    private fun writeBitmapToYuv(bmp: Bitmap, image: Image) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val planes = image.planes
        val yP = planes[0]; val uP = planes[1]; val vP = planes[2]
        val yBuf = yP.buffer; val uBuf = uP.buffer; val vBuf = vP.buffer
        val yRow = yP.rowStride; val yPix = yP.pixelStride
        val uRow = uP.rowStride; val uPix = uP.pixelStride
        val vRow = vP.rowStride; val vPix = vP.pixelStride

        val rowBytes = ByteArray(w)
        for (j in 0 until h) {
            for (i in 0 until w) {
                val c = px[j * w + i]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                rowBytes[i] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            }
            if (yPix == 1) {
                yBuf.position(j * yRow)
                yBuf.put(rowBytes, 0, w)
            } else {
                for (i in 0 until w) yBuf.put(j * yRow + i * yPix, rowBytes[i])
            }
        }
        for (j in 0 until h / 2) {
            for (i in 0 until w / 2) {
                // trung bình 4 điểm ảnh
                var r = 0; var g = 0; var b = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val c = px[(2 * j + dy) * w + 2 * i + dx]
                    r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
                }
                r = r shr 2; g = g shr 2; b = b shr 2
                val U = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val V = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                uBuf.put(j * uRow + i * uPix, U.toByte())
                vBuf.put(j * vRow + i * vPix, V.toByte())
            }
        }
    }
}
