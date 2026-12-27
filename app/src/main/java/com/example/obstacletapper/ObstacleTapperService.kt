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
import kotlin.math.abs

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

    private var playerOverlayContainer: LinearLayout? = null
    private var playerOverlayLabel: TextView? = null
    private var playerOverlayBorder: GradientDrawable? = null

    private val handler = Handler(Looper.getMainLooper())

    private var screenWidth = 1080
    private var screenHeight = 2340
    private var screenDensity = 420

    private var lastTapTime = 0L
    private var tapCount = 0
    private var lastUiUpdate = 0L
    private var lastNightState = false
    private var hasUsedMidAirJump = false
    private var obstacleClearedSinceJump = false
    private var clearAirFrames = 0
    private var runStartTime = 0L
    private var lastX1Ratio = 0.42f
    private var lastX2Ratio = 0.54f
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

    private fun showDebugOverlays(
        frontX1: Int, frontY1: Int, frontX2: Int, frontY2: Int,
        playerX1: Int, playerY1: Int, playerX2: Int, playerY2: Int
    ) {
        removeDebugOverlays()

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
        val boxView = TextView(this).apply { background = border }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, labelHeight))
            addView(boxView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (frontY2 - frontY1).coerceAtLeast(40)))
        }
        val params = WindowManager.LayoutParams(
            (frontX2 - frontX1).coerceAtLeast(60),
            (frontY2 - frontY1).coerceAtLeast(40) + labelHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = frontX1
            y = (frontY1 - labelHeight).coerceAtLeast(0)
        }

        val pLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            textSize = 9f
            gravity = Gravity.CENTER
            text = "Y"
        }
        val pBorder = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(3, Color.CYAN)
        }
        val pBoxView = TextView(this).apply { background = pBorder }
        val pContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, labelHeight))
            addView(pBoxView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (playerY2 - playerY1).coerceAtLeast(40)))
        }
        val pParams = WindowManager.LayoutParams(
            (playerX2 - playerX1).coerceAtLeast(50),
            (playerY2 - playerY1).coerceAtLeast(40) + labelHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = playerX1
            y = (playerY1 - labelHeight).coerceAtLeast(0)
        }

        try {
            windowManager?.addView(container, params)
            overlayContainer = container
            overlayLabel = label
            overlayBoxBorder = border
            overlayParams = params

            windowManager?.addView(pContainer, pParams)
            playerOverlayContainer = pContainer
            playerOverlayLabel = pLabel
            playerOverlayBorder = pBorder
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

    private fun removeDebugOverlays() {
        overlayContainer?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        playerOverlayContainer?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        overlayContainer = null
        overlayLabel = null
        overlayBoxBorder = null
        overlayParams = null
        playerOverlayContainer = null
        playerOverlayLabel = null
        playerOverlayBorder = null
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
            .setContentText("PACCO RUN sabit rejim")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun beginCapture(
        resultCode: Int,
        data: Intent,
        @Suppress("UNUSED_PARAMETER") roiXRatio: Float,
        @Suppress("UNUSED_PARAMETER") roiYRatio: Float,
        diffThreshold: Int,
        @Suppress("UNUSED_PARAMETER") cooldownMs: Long
    ) {
        cleanupCapture()
        tapCount = 0
        lastNightState = false
        hasUsedMidAirJump = false
        obstacleClearedSinceJump = false
        clearAirFrames = 0
        runStartTime = System.currentTimeMillis()
        lastX1Ratio = 0.42f
        lastX2Ratio = 0.54f

        try {
            startForegroundCompat()

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: return
            mediaProjection = mp
            mp.registerCallback(projectionCallback, handler)

            val captureWidth = (screenWidth / 2).coerceAtLeast(360)
            val captureHeight = (screenHeight / 2).coerceAtLeast(640)

            val boxY1Ratio = 0.658f
            val boxY2Ratio = 0.688f
            val pX1Ratio = 0.19f
            val pX2Ratio = 0.28f
            val pY1Ratio = 0.625f
            val pY2Ratio = 0.675f
            val pad = 4

            val scanYStart = (captureHeight * boxY1Ratio).toInt() + pad
            val scanYEnd = (captureHeight * boxY2Ratio).toInt() - pad
            val tallY1 = (captureHeight * 0.615f).toInt()
            val tallY2 = (captureHeight * 0.645f).toInt()
            val lampY1 = (captureHeight * 0.56f).toInt()
            val lampY2 = (captureHeight * 0.62f).toInt()

            val pScanX1 = (captureWidth * pX1Ratio).toInt() + pad
            val pScanX2 = (captureWidth * pX2Ratio).toInt() - pad
            val pScanY1 = (captureHeight * pY1Ratio).toInt() + pad
            val pScanY2 = (captureHeight * pY2Ratio).toInt() - pad

            val skySampleX = (captureWidth * 0.50f).toInt()
            val skySampleY = (captureHeight * 0.25f).toInt()

            showDebugOverlays(
                (screenWidth * lastX1Ratio).toInt(),
                (screenHeight * boxY1Ratio).toInt(),
                (screenWidth * lastX2Ratio).toInt(),
                (screenHeight * boxY2Ratio).toInt(),
                (screenWidth * pX1Ratio).toInt(),
                (screenHeight * pY1Ratio).toInt(),
                (screenWidth * pX2Ratio).toInt(),
                (screenHeight * pY2Ratio).toInt()
            )

            imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            virtualDisplay = mp.createVirtualDisplay(
                "PaccoObstacleDetector",
                captureWidth,
                captureHeight,
                screenDensity / 2,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                handler
            )

            // Daha təmiz hədd: xırda fon ləkələrini maneə saymır
            val minObstaclePixels = (8 + (diffThreshold.coerceIn(10, 150) / 18)).coerceIn(8, 16)

            Toast.makeText(this, "Sabit 2-kvadratlı rejim başladı!", Toast.LENGTH_SHORT).show()

            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val limit = buffer.limit()
                    val nowFrame = System.currentTimeMillis()

                    // Ağ "Bağlama yerə düşdü" pəncərəsi görünəndə sürəti sıfırla
                    val centerOffset = (captureHeight / 2) * rowStride + (captureWidth / 2) * pixelStride
                    if (centerOffset >= 0 && centerOffset + 2 < limit) {
                        val cr = buffer.get(centerOffset).toInt() and 0xFF
                        val cg = buffer.get(centerOffset + 1).toInt() and 0xFF
                        val cb = buffer.get(centerOffset + 2).toInt() and 0xFF
                        if (cr > 245 && cg > 245 && cb > 245) {
                            runStartTime = nowFrame
                        }
                    }

                    // Kvadrat 1: Adamın yerdə (Y) / havada (H) olması + maneə dəyməsi (təhlükə!)
                    var playerOrangePixels = 0
                    var playerDangerPixels = 0
                    for (y in pScanY1..pScanY2 step 2) {
                        for (x in pScanX1..pScanX2 step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue
                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF
                            Color.RGBToHSV(r, g, b, hsv)
                            val pHue = hsv[0]
                            val pSat = hsv[1]
                            val pVal = hsv[2]
                            if (pHue in 8f..32f && pSat >= 0.60f && pVal >= 0.55f) {
                                playerOrangePixels++
                            } else if (!(pHue in 8f..48f) && pSat >= 0.58f && pVal >= 0.40f) {
                                // Adamın öz narıncı rəngindən və fondan fərqli canlı maneə rəngi
                                playerDangerPixels++
                            }
                        }
                    }
                    val isGrounded = playerOrangePixels >= 6
                    val playerHitDanger = playerDangerPixels >= 10

                    // Sabit Gündüz (1x) / Gecə (2x) rejimi — sıçrayışsız!
                    val skyOffset = skySampleY * rowStride + skySampleX * pixelStride
                    var isNightMode = false
                    if (skyOffset >= 0 && skyOffset + 2 < limit) {
                        val sr = buffer.get(skyOffset).toInt() and 0xFF
                        val sg = buffer.get(skyOffset + 1).toInt() and 0xFF
                        val sb = buffer.get(skyOffset + 2).toInt() and 0xFF
                        Color.RGBToHSV(sr, sg, sb, hsv)
                        isNightMode = hsv[2] < 0.42f
                    }

                    val elapsedSec = ((nowFrame - runStartTime) / 1000L).coerceAtLeast(0L)
                    val timeBoost = if (isNightMode) {
                        ((elapsedSec / 8L) * 0.025f).coerceAtMost(0.14f)
                    } else {
                        ((elapsedSec / 12L) * 0.02f).coerceAtMost(0.08f)
                    }
                    val baseX1 = if (isNightMode) 0.56f else 0.42f
                    val baseX2 = if (isNightMode) 0.70f else 0.54f
                    val x1Ratio = (baseX1 + timeBoost).coerceAtMost(0.68f)
                    val x2Ratio = (baseX2 + timeBoost).coerceAtMost(0.82f)
                    val scanXStart = (captureWidth * x1Ratio).toInt() + pad
                    val scanXEnd = (captureWidth * x2Ratio).toInt() - pad

                    // Kvadrat 2: Yalnız güclü, canlı maneə rəngləri (sıfır səhv tullanma!)
                    var obstaclePixels = 0
                    for (y in scanYStart..scanYEnd step 2) {
                        for (x in scanXStart..scanXEnd step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue
                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF
                            Color.RGBToHSV(r, g, b, hsv)
                            val hue = hsv[0]
                            val sat = hsv[1]
                            val valBright = hsv[2]

                            val isLightNeutral = (sat < 0.40f && valBright > 0.40f)
                            val isBgBeige = (hue in 14f..50f && sat < 0.66f && valBright > 0.55f)
                            val isDarkBg = (valBright < 0.40f)

                            if (isLightNeutral || isBgBeige || isDarkBg) continue
                            if (sat >= 0.55f && valBright >= 0.40f) {
                                obstaclePixels++
                            }
                        }
                    }

                    val extraRight = if (isNightMode) (captureWidth * 0.05f).toInt() else 0
                    val tallScanXEnd = (scanXEnd + extraRight).coerceAtMost(captureWidth - pad)

                    var tallPixels = 0
                    for (y in tallY1..tallY2 step 2) {
                        for (x in scanXStart..tallScanXEnd step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue
                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF
                            Color.RGBToHSV(r, g, b, hsv)
                            if (hsv[1] >= 0.55f && hsv[2] >= 0.40f && !(hsv[0] in 14f..50f && hsv[1] < 0.66f && hsv[2] > 0.55f)) {
                                tallPixels++
                            }
                        }
                    }

                    var lampPixels = 0
                    for (y in lampY1..lampY2 step 2) {
                        for (x in scanXStart..tallScanXEnd step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue
                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF
                            Color.RGBToHSV(r, g, b, hsv)
                            if (hsv[0] in 175f..215f && hsv[1] >= 0.50f && hsv[2] >= 0.55f) {
                                lampPixels++
                            }
                        }
                    }

                    val minCooldown = if (isNightMode) 50L else 100L
                    val doubleJumpDelay = if (isNightMode) 40L else 65L
                    val hasGroundObstacle = obstaclePixels >= minObstaclePixels
                    val isTallObstacle = (hasGroundObstacle && tallPixels >= 6) || (lampPixels >= 5)
                    val hasObstacle = hasGroundObstacle || (lampPixels >= 5)

                    if (!hasObstacle) {
                        clearAirFrames++
                        if (clearAirFrames >= 2) {
                            obstacleClearedSinceJump = true
                        }
                    } else {
                        clearAirFrames = 0
                    }

                    var usedAirRescue = false
                    if (playerHitDanger && (nowFrame - lastTapTime) > 85L) {
                        // TƏCİLİ XİLAS: maneə adamın kvadratına dəydi -> dərhal 2 dəfə vur!
                        hasUsedMidAirJump = true
                        usedAirRescue = true
                        lastTapTime = nowFrame
                        tapCount++
                        performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                        handler.postDelayed({
                            tapCount++
                            performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                        }, 40L)
                    } else if (isGrounded) {
                        hasUsedMidAirJump = false
                        if (hasObstacle && (nowFrame - lastTapTime) > minCooldown) {
                            obstacleClearedSinceJump = false
                            clearAirFrames = 0
                            lastTapTime = nowFrame
                            tapCount++
                            performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                            if (isTallObstacle) {
                                hasUsedMidAirJump = true
                                handler.postDelayed({
                                    tapCount++
                                    performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                                }, doubleJumpDelay)
                            }
                        }
                    } else if (!hasUsedMidAirJump && obstacleClearedSinceJump && hasObstacle && (nowFrame - lastTapTime) > 110L) {
                        hasUsedMidAirJump = true
                        obstacleClearedSinceJump = false
                        clearAirFrames = 0
                        usedAirRescue = true
                        lastTapTime = nowFrame
                        tapCount++
                        performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                    }

                    val posChanged = (abs(x1Ratio - lastX1Ratio) >= 0.01f) || (abs(x2Ratio - lastX2Ratio) >= 0.01f)
                    if (posChanged || isNightMode != lastNightState || nowFrame - lastUiUpdate > 100) {
                        lastUiUpdate = nowFrame
                        lastNightState = isNightMode
                        if (posChanged) {
                            lastX1Ratio = x1Ratio
                            lastX2Ratio = x2Ratio
                        }
                        val pxCopy = obstaclePixels
                        val tapCopy = tapCount
                        val nightCopy = isNightMode
                        val x1Copy = x1Ratio
                        val x2Copy = x2Ratio
                        val groundedCopy = isGrounded
                        val secCopy = elapsedSec
                        val boostPct = (timeBoost * 100f).toInt()
                        val airCopy = usedAirRescue || hasUsedMidAirJump
                        val dangerCopy = playerHitDanger
                        handler.post {
                            if (posChanged) {
                                updateOverlayPosition(
                                    (screenWidth * x1Copy).toInt(),
                                    (screenWidth * x2Copy).toInt()
                                )
                            }
                            overlayLabel?.text = "${if (nightCopy) "2x" else "1x"} ${secCopy}s +$boostPct | $pxCopy"
                            overlayBoxBorder?.setStroke(3, if (hasObstacle) Color.RED else Color.GREEN)

                            playerOverlayLabel?.text = if (dangerCopy) "!" else if (groundedCopy) "Y" else if (airCopy) "H2" else "H"
                            playerOverlayBorder?.setStroke(3, if (dangerCopy) Color.RED else if (groundedCopy) Color.CYAN else if (airCopy) Color.MAGENTA else Color.YELLOW)
                        }
                    }
                } finally {
                    image.close()
                }
            }, handler)
        } catch (e: Exception) {
            Toast.makeText(this, "Xəta: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 15)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun cleanupCapture() {
        removeDebugOverlays()
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {}
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        cleanupCapture()
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupCapture()
        isServiceRunning = false
        instance = null
    }
}
