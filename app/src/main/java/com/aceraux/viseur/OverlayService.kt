package com.aceraux.viseur

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.math.abs

typealias WLP = WindowManager.LayoutParams

private const val SCALE = 0.5
private const val THRESH = 0.6

class ReticleView(c: Context, private val r: Float, private val t: Float) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, r, p)
        canvas.drawLine(cx - r - t, cy, cx - r, cy, p)
        canvas.drawLine(cx + r, cy, cx + r + t, cy, p)
        canvas.drawLine(cx, cy - r - t, cx, cy - r, p)
        canvas.drawLine(cx, cy + r, cx, cy + r + t, p)
    }
}

class FloatButton(c: Context) : View(c) {
    var locked = false
        set(v) {
            field = v
            invalidate()
        }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    override fun onDraw(canvas: Canvas) {
        bg.color = if (locked) Color.parseColor("#E634C759") else Color.parseColor("#CC101820")
        val cx = width / 2f
        val cy = height / 2f
        val r = width / 2f
        canvas.drawCircle(cx, cy, r, bg)
        canvas.drawCircle(cx, cy, r * 0.42f, fg)
        canvas.drawLine(cx, cy - r * 0.8f, cx, cy - r * 0.42f, fg)
        canvas.drawLine(cx, cy + r * 0.42f, cx, cy + r * 0.8f, fg)
        canvas.drawLine(cx - r * 0.8f, cy, cx - r * 0.42f, cy, fg)
        canvas.drawLine(cx + r * 0.42f, cy, cx + r * 0.8f, cy, fg)
    }
}

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var button: FloatButton
    private lateinit var reticle: ReticleView
    private lateinit var reticleLp: WLP
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val main = Handler(Looper.getMainLooper())
    private var reticleSize = 0
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var locked = false
    private val templates = ArrayList<Mat>()
    private var lastX = -1.0
    private var lastY = -1.0
    private var started = false

    private val dpi: Int get() = resources.displayMetrics.densityDpi

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY

        ServiceCompat.startForeground(
            this, 1, buildNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        )

        val data = intent.getParcelableExtra<Intent>("data")
        val code = intent.getIntExtra("code", 0)
        if (data == null || !OpenCVLoader.initLocal()) {
            stopSelf()
            return START_NOT_STICKY
        }
        started = true

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        thread = HandlerThread("viseur-cv")
        thread.start()
        handler = Handler(thread.looper)

        loadTemplates()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, main)

        buildCapture()
        setupViews()
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("viseur", "Viseur", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(this, "viseur")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Viseur actif")
            .setContentText("Touche le bouton flottant. Maintiens 1 s pour arrêter.")
            .build()
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            Pair(m.widthPixels, m.heightPixels)
        }
    }

    private fun buildCapture() {
        val (w, h) = screenSize()
        val old = reader
        val nr = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        nr.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
        reader = nr
        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection?.createVirtualDisplay(
                "viseur", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                if (locked) nr.surface else null, null, null
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = if (locked) nr.surface else null
        }
        old?.close()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (started && virtualDisplay != null) buildCapture()
    }

    private fun overlayParams(w: Int, h: Int, touchable: Boolean): WLP {
        var flags = WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_LAYOUT_IN_SCREEN or WLP.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WLP.FLAG_NOT_TOUCHABLE
        val lp = WLP(w, h, WLP.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WLP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return lp
    }

    private fun setupViews() {
        val dp = resources.displayMetrics.density

        val r = 40 * dp
        val t = 14 * dp
        reticleSize = (2 * (r + t) + 12).toInt()
        reticle = ReticleView(this, r, t)
        reticle.visibility = View.GONE
        reticleLp = overlayParams(reticleSize, reticleSize, false)
        wm.addView(reticle, reticleLp)

        val size = (56 * dp).toInt()
        button = FloatButton(this)
        val lp = overlayParams(size, size, true)
        lp.x = (16 * dp).toInt()
        lp.y = (300 * dp).toInt()
        button.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            var moved = false
            var t0 = 0L

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x
                        sy = lp.y
                        tx = e.rawX
                        ty = e.rawY
                        moved = false
                        t0 = System.currentTimeMillis()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - tx
                        val dy = e.rawY - ty
                        if (abs(dx) > 10 * dp || abs(dy) > 10 * dp) moved = true
                        if (moved) {
                            lp.x = sx + dx.toInt()
                            lp.y = sy + dy.toInt()
                            wm.updateViewLayout(v, lp)
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (System.currentTimeMillis() - t0 > 900) stopSelf() else toggle()
                        }
                    }
                }
                return true
            }
        })
        wm.addView(button, lp)
    }

    private fun toggle() {
        locked = !locked
        button.locked = locked
        if (locked) {
            lastX = -1.0
            lastY = -1.0
            virtualDisplay?.surface = reader?.surface
        } else {
            virtualDisplay?.surface = null
            reticle.visibility = View.GONE
        }
    }

    private fun loadTemplates() {
        val bmp = BitmapFactory.decodeFile(File(filesDir, "cible.png").absolutePath) ?: return
        val m = Mat()
        Utils.bitmapToMat(bmp, m)
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_RGBA2GRAY)
        val base = Mat()
        Imgproc.resize(g, base, Size(), SCALE, SCALE, Imgproc.INTER_AREA)
        for (sc in doubleArrayOf(0.6, 0.8, 1.0, 1.25, 1.6)) {
            val tpl = Mat()
            val mode = if (sc < 1.0) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
            Imgproc.resize(base, tpl, Size(), sc, sc, mode)
            templates.add(tpl)
        }
        m.release()
        g.release()
        base.release()
    }

    private fun onFrame(r: ImageReader) {
        val img = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img == null) return
        try {
            if (!locked) return
            val plane = img.planes[0]
            val rgba = Mat(img.height, img.width, CvType.CV_8UC4, plane.buffer, plane.rowStride.toLong())
            val gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val small = Mat()
            Imgproc.resize(gray, small, Size(), SCALE, SCALE, Imgproc.INTER_AREA)
            val found = find(small)
            rgba.release()
            gray.release()
            small.release()
            if (found != null) {
                val cx = (found[0] / SCALE).toInt()
                val cy = (found[1] / SCALE).toInt()
                main.post { showReticle(cx, cy) }
            }
        } catch (e: Exception) {
            // image ignorée
        } finally {
            img.close()
        }
    }

    private fun find(small: Mat): DoubleArray? {
        if (templates.isEmpty()) return null
        var res: DoubleArray? = null
        if (lastX >= 0) {
            val rr = 120
            val x0 = maxOf(0, (lastX - rr).toInt())
            val y0 = maxOf(0, (lastY - rr).toInt())
            val x1 = minOf(small.cols(), (lastX + rr).toInt())
            val y1 = minOf(small.rows(), (lastY + rr).toInt())
            res = search(small, x0, y0, x1 - x0, y1 - y0)
        }
        if (res == null) res = search(small, 0, 0, small.cols(), small.rows())
        if (res != null) {
            lastX = res[0]
            lastY = res[1]
        }
        return res
    }

    private fun search(small: Mat, x: Int, y: Int, w: Int, h: Int): DoubleArray? {
        if (w <= 0 || h <= 0) return null
        val region = Mat(small, org.opencv.core.Rect(x, y, w, h))
        var best = THRESH
        var bx = -1.0
        var by = -1.0
        for (t in templates) {
            if (t.cols() >= w || t.rows() >= h) continue
            val out = Mat()
            Imgproc.matchTemplate(region, t, out, Imgproc.TM_CCOEFF_NORMED)
            val m = Core.minMaxLoc(out)
            if (m.maxVal > best) {
                best = m.maxVal
                bx = x + m.maxLoc.x + t.cols() / 2.0
                by = y + m.maxLoc.y + t.rows() / 2.0
            }
            out.release()
        }
        region.release()
        return if (bx >= 0) doubleArrayOf(bx, by) else null
    }

    private fun showReticle(cx: Int, cy: Int) {
        if (!locked) return
        reticleLp.x = cx - reticleSize / 2
        reticleLp.y = cy - reticleSize / 2
        if (reticle.visibility != View.VISIBLE) reticle.visibility = View.VISIBLE
        wm.updateViewLayout(reticle, reticleLp)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!started) return
        locked = false
        try { wm.removeView(button) } catch (e: Exception) { }
        try { wm.removeView(reticle) } catch (e: Exception) { }
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        thread.quitSafely()
        for (t in templates) t.release()
    }
}
