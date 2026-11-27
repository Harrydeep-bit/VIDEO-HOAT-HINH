package com.quang.videohoathinh

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var btnPick: MaterialButton
    private lateinit var btnPreview: MaterialButton
    private lateinit var btnStart: MaterialButton
    private lateinit var txtVideo: TextView
    private lateinit var txtStatus: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var rowCompare: LinearLayout
    private lateinit var imgBefore: ImageView
    private lateinit var imgAfter: ImageView
    private lateinit var imgLive: ImageView
    private lateinit var rowDone: LinearLayout
    private lateinit var grpStyle: RadioGroup
    private lateinit var grpQuality: RadioGroup
    private lateinit var grpFps: RadioGroup

    private val worker = Executors.newSingleThreadExecutor()
    private val models = HashMap<String, AnimeModel>()

    private var videoUri: Uri? = null
    private var videoInfo: VideoInfo? = null
    private var savedUri: Uri? = null

    @Volatile private var running = false
    @Volatile private var cancelled = false

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) setVideo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPick = findViewById(R.id.btnPick)
        btnPreview = findViewById(R.id.btnPreview)
        btnStart = findViewById(R.id.btnStart)
        txtVideo = findViewById(R.id.txtVideo)
        txtStatus = findViewById(R.id.txtStatus)
        progress = findViewById(R.id.progress)
        rowCompare = findViewById(R.id.rowCompare)
        imgBefore = findViewById(R.id.imgBefore)
        imgAfter = findViewById(R.id.imgAfter)
        imgLive = findViewById(R.id.imgLive)
        rowDone = findViewById(R.id.rowDone)
        grpStyle = findViewById(R.id.grpStyle)
        grpQuality = findViewById(R.id.grpQuality)
        grpFps = findViewById(R.id.grpFps)

        btnPick.setOnClickListener {
            if (running) return@setOnClickListener
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        btnPreview.setOnClickListener { previewFrame() }
        btnStart.setOnClickListener { if (running) askStop() else startConvert() }
        findViewById<MaterialButton>(R.id.btnOpen).setOnClickListener { openResult() }
        findViewById<MaterialButton>(R.id.btnShare).setOnClickListener { shareResult() }

        // Mở từ nút "Chia sẻ" của ứng dụng khác (ví dụ Thư viện ảnh)
        if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val shared = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            if (shared != null) setVideo(shared)
        }
    }

    private fun styleAsset() =
        if (grpStyle.checkedRadioButtonId == R.id.styleColor) "paprika.onnx" else "face_paint_512_v2.onnx"

    private fun maxSide() = when (grpQuality.checkedRadioButtonId) {
        R.id.q480 -> 480
        R.id.q960 -> 960
        else -> 640
    }

    private fun fps() = when (grpFps.checkedRadioButtonId) {
        R.id.fps12 -> 12
        R.id.fps24 -> 24
        else -> 15
    }

    private fun getModel(asset: String): AnimeModel =
        synchronized(models) { models.getOrPut(asset) { AnimeModel(applicationContext, asset) } }

    private fun setVideo(uri: Uri) {
        videoUri = uri
        rowDone.visibility = View.GONE
        rowCompare.visibility = View.GONE
        imgLive.visibility = View.GONE
        txtStatus.text = ""
        try {
            val info = VideoTools.readInfo(this, uri)
            videoInfo = info
            val sec = info.durationUs / 1_000_000
            txtVideo.text = "Video ${info.width}×${info.height}, dài ${sec / 60} phút ${sec % 60} giây" +
                if (info.hasAudio) ", có tiếng" else ", không có tiếng"
            btnPreview.isEnabled = true
            btnStart.isEnabled = true
        } catch (e: Exception) {
            videoInfo = null
            txtVideo.text = "Không đọc được video: ${e.message}"
            btnPreview.isEnabled = false
            btnStart.isEnabled = false
        }
    }

    private fun previewFrame() {
        val uri = videoUri ?: return
        val info = videoInfo ?: return
        if (running) return
        val asset = styleAsset()
        val side = maxSide()
        btnPreview.isEnabled = false
        txtStatus.text = "Đang vẽ thử một khung hình…"
        worker.execute {
            try {
                val (w, h) = VideoTools.outputSize(info, side)
                val before = VideoTools.grabPreviewFrame(this, uri, info, w, h)
                val model = getModel(asset)
                val t1 = SystemClock.elapsedRealtime()
                val after = model.stylize(before)
                val ms = SystemClock.elapsedRealtime() - t1
                val frames = (info.durationUs / 1_000_000.0 * fps()).toLong()
                val estMin = frames * (ms + 120) / 60_000.0
                runOnUiThread {
                    imgBefore.setImageBitmap(before)
                    imgAfter.setImageBitmap(after)
                    rowCompare.visibility = View.VISIBLE
                    txtStatus.text = "Trái: gốc · Phải: anime.\nMỗi khung hình mất khoảng ${ms / 1000.0} giây, " +
                        "cả video ước chừng ${formatMinutes(estMin)}."
                    btnPreview.isEnabled = true
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    txtStatus.text = "Lỗi khi xem thử: ${e.message}"
                    btnPreview.isEnabled = true
                }
            }
        }
    }

    private fun formatMinutes(min: Double): String =
        if (min < 1) "dưới 1 phút" else "${Math.round(min)} phút"

    private fun startConvert() {
        val uri = videoUri ?: return
        val asset = styleAsset()
        val side = maxSide()
        val fps = fps()
        running = true
        cancelled = false
        setControlsEnabled(false)
        btnStart.text = "Dừng lại"
        btnStart.isEnabled = true
        rowDone.visibility = View.GONE
        rowCompare.visibility = View.GONE
        imgLive.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.progress = 0
        txtStatus.text = "Đang chuẩn bị…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val outFile = File(cacheDir, "anime_out.mp4")
        val start = SystemClock.elapsedRealtime()
        var lastUi = 0L

        worker.execute {
            var error: Throwable? = null
            try {
                val model = getModel(asset)
                VideoConverter(
                    applicationContext, uri, outFile, model, side, fps,
                    onProgress = { f, bmp ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUi > 400 || f >= 1f) {
                            lastUi = now
                            val elapsed = (now - start) / 1000.0
                            val remain = if (f > 0.01f) elapsed * (1 - f) / f else -1.0
                            runOnUiThread {
                                progress.progress = (f * 1000).toInt()
                                if (bmp != null) imgLive.setImageBitmap(bmp)
                                txtStatus.text = "Đã xong ${(f * 100).toInt()}%" +
                                    (if (remain >= 0) " · còn khoảng ${formatMinutes(remain / 60)}" else "") +
                                    "\nCứ để máy sáng màn hình và mở app này nhé."
                            }
                        }
                    },
                    isCancelled = { cancelled },
                ).run()
                val saved = saveToGallery(outFile)
                savedUri = saved
            } catch (e: Throwable) {
                error = e
            } finally {
                outFile.delete()
            }
            val took = (SystemClock.elapsedRealtime() - start) / 60_000.0
            runOnUiThread {
                running = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setControlsEnabled(true)
                btnStart.text = "Chuyển sang anime"
                progress.visibility = View.GONE
                when {
                    error is CancelledException -> txtStatus.text = "Đã dừng."
                    error != null -> txtStatus.text = "Có lỗi: ${error.message ?: error.javaClass.simpleName}"
                    else -> {
                        txtStatus.text = "Xong rồi! Mất ${formatMinutes(took)}. Video đã lưu vào thư mục Movies/VideoHoatHinh."
                        rowDone.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun setControlsEnabled(on: Boolean) {
        btnPick.isEnabled = on
        btnPreview.isEnabled = on && videoUri != null
        btnStart.isEnabled = on && videoUri != null
        for (g in listOf(grpStyle, grpQuality, grpFps)) {
            for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = on
        }
    }

    private fun askStop() {
        AlertDialog.Builder(this)
            .setMessage("Dừng chuyển video? Phần đã làm sẽ bị bỏ.")
            .setPositiveButton("Dừng") { _, _ -> cancelled = true }
            .setNegativeButton("Tiếp tục", null)
            .show()
    }

    private fun saveToGallery(file: File): Uri {
        val name = "Anime_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoHoatHinh")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không lưu được vào thư viện")
        resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun openResult() {
        val uri = savedUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "Không có app xem video", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareResult() {
        val uri = savedUri ?: return
        val send = Intent(Intent.ACTION_SEND).setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Chia sẻ video anime"))
    }

    override fun onDestroy() {
        cancelled = true
        worker.shutdown()
        super.onDestroy()
    }

}
