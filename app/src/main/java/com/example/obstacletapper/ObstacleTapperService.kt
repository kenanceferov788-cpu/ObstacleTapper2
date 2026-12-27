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

    // Kvadrat 2 (ön maneə detektoru)
    private var overlayContainer: LinearLayout? = null
    private var overlayLabel: TextView? = null
    private var overlayBoxBorder: GradientDrawable? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    // Kvadrat 1 (adamın üstündəki yerdə/havada detektoru)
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
    private var hasUsedMidAirJump = false
    private var obstacleClearedSinceJump = false
    private var clearAirFrames = 0

    // Real yol xətti sürət izləməsi (heç bir vaxt aralığı təxmini yoxdur!)
    private var prevDashRow: ByteArray? = null
    private var prevFrameTime = 0L
    private var smoothedSpeedNorm = 1.07f // ekran-eni / saniyə (1x videodan ölçülmüş başlanğıc)
    private var lastX1Ratio = 0.43f
    private var lastX2Ratio = 0.56f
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
            text = "1.0x | px:0"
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
            .setContentText("Real sürət izləməsi aktivdir")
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
        hasUsedMidAirJump = false
        obstacleClearedSinceJump = false
        clearAirFrames = 0
        prevDashRow = null
        prevFrameTime = 0L
        smoothedSpeedNorm = 1.07f
        lastX1Ratio = 0.43f
        lastX2Ratio = 0.56f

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
            val dashRowY = (captureHeight * 0.7436f).toInt().coerceIn(0, captureHeight - 1)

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

            val minObstaclePixels = (6 + (diffThreshold.coerceIn(10, 150) / 16)).coerceIn(6, 15)

            Toast.makeText(this, "Real sürət izləməsi başladı!", Toast.LENGTH_SHORT).show()

            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val limit = buffer.limit()
                    val nowFrame = System.currentTimeMillis()

                    // 1. REAL SÜRƏT ÖLÇMƏ: qara asfaltdakı ağ/bej yol xətlərini (y=0.7436) izlə
                    val curDashRow = ByteArray(captureWidth)
                    for (x in 0 until captureWidth) {
                        val offset = dashRowY * rowStride + x * pixelStride
                        if (offset < 0 || offset + 2 >= limit) continue
                        val r = buffer.get(offset).toInt() and 0xFF
                        val g = buffer.get(offset + 1).toInt() and 0xFF
                        val b = buffer.get(offset + 2).toInt() and 0xFF
                        val luma = (r + g + b) / 3
                        curDashRow[x] = if (luma > 100) 1 else 0
                    }

                    val oldRow = prevDashRow
                    val dtMs = nowFrame - prevFrameTime
                    if (oldRow != null && dtMs in 8L..180L) {
                        var bestShift = 0
                        var bestScore = -1
                        val maxShift = (captureWidth / 12).coerceAtLeast(32)
                        for (shift in 0..maxShift) {
                            var score = 0
                            var x = shift
                            while (x < captureWidth) {
                                if (oldRow[x] == curDashRow[x - shift]) {
                                    score++
                                }
                                x += 2
                            }
                            if (score > bestScore) {
                                bestScore = score
                                bestShift = shift
                            }
                        }
                        val dtSec = dtMs / 1000f
                        val instantSpeedNorm = (bestShift / captureWidth.toFloat()) / dtSec
                        if (bestShift == 0) {
                            // Yol dayanıbsa (Game Over / menyu) sürəti sakitcə 1.0x-ə qaytar
                            smoothedSpeedNorm = smoothedSpeedNorm * 0.90f + 1.07f * 0.10f
                        } else if (instantSpeedNorm in 0.5f..3.2f) {
                            smoothedSpeedNorm = smoothedSpeedNorm * 0.85f + instantSpeedNorm * 0.15f
                        }
                    }
                    prevDashRow = curDashRow
                    prevFrameTime = nowFrame

                    // Fiziki sürətə görə kvadratın mövqeyini avtomatik hesabla (0.16s reaksiya qabaqlaması)
                    val speedMultiplier = (smoothedSpeedNorm / 1.07f).coerceIn(0.9f, 2.6f)
                    val leadRatio = (smoothedSpeedNorm * 0.13f).coerceIn(0.12f, 0.36f)
                    val x1Ratio = (0.26f + leadRatio).coerceIn(0.38f, 0.60f)
                    val x2Ratio = (x1Ratio + 0.13f).coerceIn(0.51f, 0.73f)
                    val scanXStart = (captureWidth * x1Ratio).toInt() + pad
                    val scanXEnd = (captureWidth * x2Ratio).toInt() - pad

                    // 2. Kvadrat 1: Personajın narıncı köynəyi kvadratdadırsa -> yerdədir
                    var playerOrangePixels = 0
                    for (y in pScanY1..pScanY2 step 2) {
                        for (x in pScanX1..pScanX2 step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue
                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF
                            Color.RGBToHSV(r, g, b, hsv)
                            if (hsv[0] in 8f..32f && hsv[1] >= 0.60f && hsv[2] >= 0.55f) {
                                playerOrangePixels++
                            }
                        }
                    }
                    val isGrounded = playerOrangePixels >= 6

                    // 3. Kvadrat 2: Ön maneə detektoru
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

                            val isLightNeutral = (sat < 0.35f && valBright > 0.45f)
                            val isBgBeige = (hue in 16f..48f && sat < 0.62f && valBright > 0.60f)
                            val isDarkBg = (valBright < 0.38f)

                            if (isLightNeutral || isBgBeige || isDarkBg) continue
                            if (sat >= 0.52f && valBright >= 0.38f) {
                                obstaclePixels++
                            }
                        }
                    }

                    val extraRight = ((speedMultiplier - 1.0f) * captureWidth * 0.06f).toInt().coerceIn(0, (captureWidth * 0.12f).toInt())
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
                            if (hsv[1] >= 0.45f && hsv[2] >= 0.38f && !(hsv[0] in 16f..48f && hsv[1] < 0.62f && hsv[2] > 0.60f)) {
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
                            if (hsv[0] in 175f..215f && hsv[1] >= 0.45f && hsv[2] >= 0.55f) {
                                lampPixels++
                            }
                        }
                    }

                    val minCooldown = (120f / speedMultiplier).toLong().coerceIn(45L, 120L)
                    val doubleJumpDelay = (75f / speedMultiplier).toLong().coerceIn(38L, 75L)
                    val hasGroundObstacle = obstaclePixels >= minObstaclePixels
                    val isTallObstacle = (hasGroundObstacle && tallPixels >= if (speedMultiplier >= 1.5f) 4 else 6) || (lampPixels >= 4)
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
                    if (isGrounded) {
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
                    } else if (!hasUsedMidAirJump && obstacleClearedSinceJump && hasObstacle && (nowFrame - lastTapTime) > 105L) {
                        hasUsedMidAirJump = true
                        obstacleClearedSinceJump = false
                        clearAirFrames = 0
                        usedAirRescue = true
                        lastTapTime = nowFrame
                        tapCount++
                        performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                    }

                    val posChanged = (abs(x1Ratio - lastX1Ratio) >= 0.01f) || (abs(x2Ratio - lastX2Ratio) >= 0.01f)
                    if (posChanged || nowFrame - lastUiUpdate > 100) {
                        lastUiUpdate = nowFrame
                        if (posChanged) {
                            lastX1Ratio = x1Ratio
                            lastX2Ratio = x2Ratio
                        }
                        val pxCopy = obstaclePixels
                        val tapCopy = tapCount
                        val x1Copy = x1Ratio
                        val x2Copy = x2Ratio
                        val groundedCopy = isGrounded
                        val airCopy = usedAirRescue || hasUsedMidAirJump
                        val speedStr = String.format("%.1fx", speedMultiplier)
                        handler.post {
                            if (posChanged) {
                                updateOverlayPosition(
                                    (screenWidth * x1Copy).toInt(),
                                    (screenWidth * x2Copy).toInt()
                                )
                            }
                            overlayLabel?.text = "$speedStr | px:$pxCopy | $tapCopy"
                            overlayBoxBorder?.setStroke(3, if (hasObstacle) Color.RED else Color.GREEN)

                            playerOverlayLabel?.text = if (groundedCopy) "Y" else if (airCopy) "H2" else "H"
                            playerOverlayBorder?.setStroke(3, if (groundedCopy) Color.CYAN else if (airCopy) Color.MAGENTA else Color.YELLOW)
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
