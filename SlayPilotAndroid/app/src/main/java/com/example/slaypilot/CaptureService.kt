package com.example.slaypilot

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.abs

/**
 * Experimental visual controller.
 * It looks for the orange crystal tips that mark the top/bottom of the next rock column.
 * This is deliberately conservative: no tap is sent if the image is ambiguous.
 */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastTap = 0L
    private var lastFrame = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotification()
        val code = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = intent.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(code, data)
        thread = HandlerThread("SlayFrameWorker").also { it.start() }
        handler = Handler(thread!!.looper)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        reader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
        reader!!.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrame > 100) {
                    lastFrame = now
                    analyze(image)
                }
            } finally { image.close() }
        }, handler)
        display = projection!!.createVirtualDisplay(
            "SlayPilotCapture", metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler
        )
        return START_NOT_STICKY
    }

    private fun analyze(image: Image) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        val rowPadding = rowStride - pixelStride * width
        val bmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        val scale = bmp.width.toFloat() / width
        val xStart = (width * 0.42f * scale).toInt().coerceAtLeast(0)
        val xEnd = (width * 0.78f * scale).toInt().coerceAtMost(bmp.width - 1)
        val yStart = (height * 0.12f).toInt()
        val yEnd = (height * 0.94f).toInt()

        // Find orange/red crystal pixels in a narrow vertical band ahead of the avatar.
        val hits = ArrayList<Int>()
        var y = yStart
        while (y < yEnd) {
            var count = 0
            var x = xStart
            while (x <= xEnd) {
                val c = bmp.getPixel(x, y)
                val red = (c shr 16) and 255
                val green = (c shr 8) and 255
                val blue = c and 255
                if (red > 175 && green in 35..145 && blue < 75 && red > green * 1.35) count++
                x += 3
            }
            if (count >= 2) hits.add(y)
            y += 3
        }
        bmp.recycle()

        // Character usually sits left of the obstacle. Aim near the middle of the largest
        // vertical interval between crystal clusters. This heuristic requires real-device tuning.
        if (hits.size < 2) return
        val clusters = mutableListOf<IntRange>()
        var start = hits.first()
        var prev = start
        for (v in hits.drop(1)) {
            if (v - prev > 24) { clusters.add(start..prev); start = v }
            prev = v
        }
        clusters.add(start..prev)
        if (clusters.size < 2) return
        val gaps = clusters.zipWithNext().map { (a, b) -> (a.last + b.first) / 2 }
        val targetY = gaps.maxByOrNull { candidate ->
            val idx = gaps.indexOf(candidate)
            clusters[idx + 1].first - clusters[idx].last
        } ?: return
        val screenY = targetY / scale
        val avatarY = height * 0.68f // approximate from the supplied gameplay screenshots
        val now = System.currentTimeMillis()
        // Single tap raises the avatar; only tap when clearly below the estimated gap centre.
        if (avatarY - screenY > height * 0.07f && now - lastTap > 850) {
            val svc = TapService.instance ?: return
            svc.tap(width * 0.5f, height * 0.55f)
            lastTap = now
        }
    }

    private fun createNotification() {
        val channelId = "slay_pilot"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "Slay Pilot", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Slay Pilot is analyzing the game")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(7, notification)
    }

    override fun onDestroy() {
        display?.release(); reader?.close(); projection?.stop()
        thread?.quitSafely()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
