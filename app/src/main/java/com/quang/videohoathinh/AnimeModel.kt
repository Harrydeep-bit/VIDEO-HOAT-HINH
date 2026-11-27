package com.quang.videohoathinh

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Bọc mô hình AnimeGANv2 (định dạng ONNX) để vẽ lại một khung hình theo kiểu anime.
 * Ảnh vào nên có chiều rộng và chiều cao chia hết cho 4.
 */
class AnimeModel(context: Context, assetName: String) : Closeable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    private var inBuf: FloatBuffer? = null
    private var pixels: IntArray? = null

    init {
        val bytes = context.assets.open(assetName).use { it.readBytes() }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(bytes, opts)
    }

    fun stylize(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val plane = w * h

        var px = pixels
        if (px == null || px.size != plane) {
            px = IntArray(plane); pixels = px
        }
        var buf = inBuf
        if (buf == null || buf.capacity() != plane * 3) {
            buf = ByteBuffer.allocateDirect(plane * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            inBuf = buf
        }

        src.getPixels(px, 0, w, 0, 0, w, h)
        val k = 1f / 127.5f
        for (i in 0 until plane) {
            val c = px[i]
            buf!!.put(i, ((c shr 16) and 0xFF) * k - 1f)
            buf.put(plane + i, ((c shr 8) and 0xFF) * k - 1f)
            buf.put(2 * plane + i, (c and 0xFF) * k - 1f)
        }
        buf!!.rewind()

        OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, h.toLong(), w.toLong())).use { input ->
            session.run(mapOf("input" to input)).use { result ->
                val out = (result[0] as OnnxTensor).floatBuffer
                for (i in 0 until plane) {
                    val r = toByte(out.get(i))
                    val g = toByte(out.get(plane + i))
                    val b = toByte(out.get(2 * plane + i))
                    px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(px, 0, w, 0, 0, w, h)
        return dst
    }

    private fun toByte(v: Float): Int {
        val x = ((v + 1f) * 127.5f + 0.5f).toInt()
        return if (x < 0) 0 else if (x > 255) 255 else x
    }

    override fun close() {
        session.close()
    }
}
