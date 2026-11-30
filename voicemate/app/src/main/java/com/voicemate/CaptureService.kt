package com.voicemate

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** Foreground service: screen capture -> on-device OCR -> Reader, plus the floating overlay. */
class CaptureService : Service() {
    companion object { @Volatile var running = false }

    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("voicemate-capture").also { it.start() }
    private val bg = Handler(thread.looper)
    private val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private lateinit var prefs: Prefs
    private lateinit var speaker: Speaker
    private lateinit var reader: Reader
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var ir: ImageReader? = null
    private var wm: WindowManager? = null
    private var box: LinearLayout? = null
    private var tvEn: TextView? = null
    private var tvHi: TextView? = null
    private var tvSt: TextView? = null
    @Volatile private var busy = false
    private var boxView: FrameLayout? = null
    private var boxLp: WindowManager.LayoutParams? = null
    private var editing = true
    @Volatile private var blackCount = 0

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        when (i?.action) {
            "start" -> if (!running) begin(i)
            "pause" -> if (running) togglePause()
            "stop" -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun pi(a: String) = PendingIntent.getService(this, a.hashCode(),
        Intent(this, CaptureService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    @Suppress("DEPRECATION")
    private fun begin(i: Intent) {
        prefs = Prefs(this)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("vm", "VoiceMate", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "vm").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("VoiceMate is reading your screen").setContentText("Screen capture is active")
            .setOngoing(true).addAction(0, "Pause / resume", pi("pause")).addAction(0, "Stop", pi("stop")).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
        val data = i.getParcelableExtra<Intent>("data") ?: return stopSelf()
        val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
        mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() { ui.post { Toast.makeText(this@CaptureService, "Screen capture was stopped by Android or by the app on screen", Toast.LENGTH_LONG).show(); stopSelf() } } }, bg)
        proj = mp
        speaker = Speaker(this, prefs)
        reader = Reader(prefs, speaker) { en, hi -> tvEn?.text = en; tvHi?.text = hi ?: "" }
        buildOverlay(); buildBox(); setupDisplay()
        running = true
        bg.post(tick)
    }

    private fun setupDisplay() {
        val dm = resources.displayMetrics
        val s = minOf(1f, 1600f / maxOf(dm.widthPixels, dm.heightPixels))
        val w = (dm.widthPixels * s).toInt(); val h = (dm.heightPixels * s).toInt()
        val old = ir
        ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        if (vd == null) vd = proj!!.createVirtualDisplay("voicemate", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir!!.surface, null, bg)
        else { vd!!.resize(w, h, dm.densityDpi); vd!!.surface = ir!!.surface }
        old?.close()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        if (proj != null) { setupDisplay(); applyBox() }   // game rotated: resize capture and box
    }

    private val tick = object : Runnable {
        override fun run() { if (!reader.paused) grab(); bg.postDelayed(this, prefs.interval.toLong()) }
    }

    private fun grab() {
        if (busy) return
        val img = ir?.acquireLatestImage() ?: return
        try {
            val pl = img.planes[0]
            val full = Bitmap.createBitmap(pl.rowStride / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            val x = (img.width * prefs.bx).toInt().coerceIn(0, img.width - 2)
            val y = (img.height * prefs.by).toInt().coerceIn(0, img.height - 2)
            val w = (img.width * prefs.bw).toInt().coerceIn(2, img.width - x)
            val h = (img.height * prefs.bh).toInt().coerceIn(2, img.height - y)
            val crop = Bitmap.createBitmap(full, x, y, w, h)
            if (crop !== full) full.recycle()
            blackCheck(crop)
            busy = true
            rec.process(InputImage.fromBitmap(crop, 0))
                .addOnSuccessListener { reader.onOcr(it.text) }
                .addOnCompleteListener { busy = false; crop.recycle() }
        } finally { img.close() }
    }

    private fun togglePause() {
        reader.paused = !reader.paused
        if (reader.paused) speaker.stop()
        tvSt?.text = if (reader.paused) "Paused" else "Listening…"
    }

    private fun buildOverlay() {
        wm = getSystemService(WindowManager::class.java)
        val d = resources.displayMetrics.density; val p = (10 * d).toInt()
        fun tv(sz: Float, c: Int) = TextView(this).apply { textSize = sz; setTextColor(c) }
        tvEn = tv(15f, Color.WHITE); tvHi = tv(15f, Color.rgb(255, 224, 130)); tvSt = tv(11f, Color.LTGRAY).apply { text = "Listening…" }
        fun btn(t: String, a: () -> Unit) = TextView(this).apply {
            text = t; textSize = 18f; setTextColor(Color.WHITE); setPadding(p, 0, p, 0); setOnClickListener { a() }
        }
        val row = LinearLayout(this).apply {
            addView(tvSt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btn("⏯") { togglePause() }); addView(btn("↺") { reader.replay() }); addView(btn("▭") { toggleBox() }); addView(btn("✕") { stopSelf() })
        }
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(190, 15, 18, 28)); setPadding(p, p, p, p)
            addView(row); addView(tvEn); addView(tvHi)
        }
        val sw = resources.displayMetrics.widthPixels
        val lp = WindowManager.LayoutParams((sw * 0.9f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = (sw * 0.05f).toInt(); y = (24 * d).toInt() }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        b.setOnTouchListener { _, e ->                      // drag the window anywhere
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
                MotionEvent.ACTION_MOVE -> { lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt(); wm?.updateViewLayout(b, lp) }
            }
            true
        }
        wm!!.addView(b, lp); box = b
    }


    private fun saveBox() {
        val lp = boxLp ?: return; val dm = resources.displayMetrics
        prefs.bx = lp.x / dm.widthPixels.toFloat(); prefs.by = lp.y / dm.heightPixels.toFloat()
        prefs.bw = lp.width / dm.widthPixels.toFloat(); prefs.bh = lp.height / dm.heightPixels.toFloat()
    }

    private fun applyBox() {
        val lp = boxLp ?: return; val dm = resources.displayMetrics
        lp.x = (prefs.bx * dm.widthPixels).toInt(); lp.y = (prefs.by * dm.heightPixels).toInt()
        lp.width = (prefs.bw * dm.widthPixels).toInt(); lp.height = (prefs.bh * dm.heightPixels).toInt()
        boxView?.let { wm?.updateViewLayout(it, lp) }
    }

    /** The blue scan-area box: drag to move, drag the corner to resize, tap the lock button to let touches pass to the game. */
    private fun buildBox() {
        val d = resources.displayMetrics.density; val dm = resources.displayMetrics
        val v = FrameLayout(this).apply {
            background = GradientDrawable().apply { setStroke((3 * d).toInt(), Color.rgb(0, 200, 255)); setColor(Color.argb(30, 0, 200, 255)) }
        }
        val label = TextView(this).apply {
            text = "Scan area: drag to move, corner to resize"; textSize = 11f; setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(170, 0, 120, 160)); setPadding(8, 2, 8, 2)
        }
        val grip = TextView(this).apply { text = "◢"; textSize = 26f; setTextColor(Color.rgb(0, 200, 255)); gravity = Gravity.CENTER }
        v.addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        v.addView(grip, FrameLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt(), Gravity.BOTTOM or Gravity.END))
        val lp = WindowManager.LayoutParams(10, 10, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        boxLp = lp; boxView = v
        val min = (70 * d).toInt()
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = (ox + (e.rawX - sx).toInt()).coerceIn(0, maxOf(0, dm.widthPixels - lp.width))
                    lp.y = (oy + (e.rawY - sy).toInt()).coerceIn(0, maxOf(0, dm.heightPixels - lp.height))
                    wm?.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP -> saveBox()
            }
            true
        }
        grip.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.width; oy = lp.height }
                MotionEvent.ACTION_MOVE -> {
                    lp.width = (ox + (e.rawX - sx).toInt()).coerceIn(min, maxOf(min, dm.widthPixels - lp.x))
                    lp.height = (oy + (e.rawY - sy).toInt()).coerceIn(min, maxOf(min, dm.heightPixels - lp.y))
                    wm?.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP -> saveBox()
            }
            true
        }
        wm!!.addView(v, lp); applyBox()
        tvSt?.text = "Move the blue box over the subtitles, then tap ▭ to lock it"
    }

    private fun toggleBox() {
        val lp = boxLp ?: return; val v = boxView ?: return
        editing = !editing
        lp.flags = if (editing) lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                   else lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        for (i in 0 until v.childCount) v.getChildAt(i).visibility = if (editing) View.VISIBLE else View.GONE
        wm?.updateViewLayout(v, lp)
        tvSt?.text = if (editing) "Move the blue box over the subtitles" else "Scan area locked. Listening…"
    }

    /** If the scan area stays pure black the game or phone is blocking capture. Say so instead of failing silently. */
    private fun blackCheck(b: Bitmap) {
        var dark = true
        loop@ for (i in 1..7) { for (j in 1..7) {
            if ((b.getPixel(b.width * i / 8, b.height * j / 8) and 0xFFFFFF) != 0) { dark = false; break@loop }
        } }
        val was = blackCount >= 6
        blackCount = if (dark) blackCount + 1 else 0
        if (blackCount == 6) ui.post { tvSt?.text = "Scan area looks black: this game or phone may block screen capture" }
        if (was && !dark) ui.post { tvSt?.text = "Listening…" }
    }

    override fun onDestroy() {
        running = false
        bg.removeCallbacksAndMessages(null)
        box?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        boxView?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        vd?.release(); ir?.close(); proj?.stop(); rec.close()
        if (::speaker.isInitialized) speaker.shutdown()
        thread.quitSafely()
        super.onDestroy()
    }
}
