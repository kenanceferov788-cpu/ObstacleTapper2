package com.example.obstacletapper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class ObstacleTapperService : AccessibilityService() {

    companion object {
        var isServiceRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "obstacle_tapper_channel"
        private const val NOTIF_ID = 1001

        private var instance: ObstacleTapperService? = null

        fun startProjection(
            resultCode: Int,
            data: Intent,
            roiXRatio: Float,
            roiYRatio: Float,
            diffThreshold: Int,
            cooldownMs: Long
        ) {
            instance?.beginCapture(resultCode, data, roiXRatio, roiYRatio, diffThreshold, cooldownMs)
        }

        fun stopProjection() {
            instance?.cleanupCapture()
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var overlayContainer: LinearLayout? = null
    private var overlayLabel: TextView? = null
    private var overlayBoxBorder: GradientDrawable? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())

    private var screenWidth = 1080
    private var screenHeight = 2340
    private var screenDensity = 420

    private var lastTapTime = 0L
    private var tapCount = 0
    private var lastUiUpdate = 0L
    private var lastNightState = false
    private var obstacleWasPresent = false
    private var clearFrames = 0
    private val hsv = FloatArray(3)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanupCapture()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceRunning = true

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
    }

    private fun showDebugOverlay(x1: Int, y1: Int, x2: Int, y2: Int) {
        removeDebugOverlay()

        val labelHeight = 36
        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            textSize = 9f
            gravity = Gravity.CENTER
            text = "1x | px:0"
        }

        val border = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(3, Color.GREEN)
        }
        val boxView = TextView(this).apply {
            background = border
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, labelHeight))
            addView(boxView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (y2 - y1).coerceAtLeast(40)))
        }

        val params = WindowManager.LayoutParams(
            (x2 - x1).coerceAtLeast(60),
            (y2 - y1).coerceAtLeast(40) + labelHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = x1
            y = (y1 - labelHeight).coerceAtLeast(0)
        }

        try {
            windowManager?.addView(container, params)
            overlayContainer = container
            overlayLabel = label
            overlayBoxBorder = border
            overlayParams = params
        } catch (_: Exception) {}
    }

    private fun updateOverlayPosition(x1: Int, x2: Int) {
        val params = overlayParams ?: return
        val container = overlayContainer ?: return
        params.x = x1
        params.width = (x2 - x1).coerceAtLeast(60)
        try {
            windowManager?.updateViewLayout(container, params)
        } catch (_: Exception) {}
    }

    private fun removeDebugOverlay() {
        overlayContainer?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {}
        }
        overlayContainer = null
        overlayLabel = null
        overlayBoxBorder = null
        overlayParams = null
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Obstacle Tapper",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val notifBuilder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = notifBuilder
            .setContentTitle("Obstacle Tapper aktivdir")
            .setContentText("PACCO RUN ekranı izlənilir")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION)
