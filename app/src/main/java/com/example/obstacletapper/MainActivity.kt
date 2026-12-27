package com.example.obstacletapper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private var isUnlocked = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val prefs = getSharedPreferences("tapper_prefs", Context.MODE_PRIVATE)
            ObstacleTapperService.startProjection(
                resultCode = result.resultCode,
                data = result.data!!,
                roiXRatio = prefs.getFloat("roi_x", 0.50f),
                roiYRatio = prefs.getFloat("roi_y", 0.65f),
                diffThreshold = prefs.getInt("threshold", 45),
                cooldownMs = prefs.getLong("cooldown", 250L)
            )
            statusText.text = "Status: Aktivdir (ekran izlənilir)"
        } else {
            Toast.makeText(this, "Ekran icazəsi verilmədi", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLockScreen()
    }

    private fun showLockScreen() {
        val biometricManager = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        if (biometricManager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS) {
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    isUnlocked = true
                    buildControlUi()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    showFallbackPinUi()
                }
            })

            val promptInfo = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Proqram Kilidi")
                .setSubtitle("Yalnız siz daxil ola bilərsiniz")
                .setAllowedAuthenticators(authenticators)
                .build()

            prompt.authenticate(promptInfo)
        } else {
            showFallbackPinUi()
        }
    }

    private fun showFallbackPinUi() {
        val prefs = getSharedPreferences("tapper_prefs", Context.MODE_PRIVATE)
        val savedPin = prefs.getString("user_pin", "1234") ?: "1234"

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 96, 64, 64)
        }

        val title = TextView(this).apply {
            text = "PIN kodu daxil edin"
            textSize = 20f
        }
        val pinInput = EditText(this).apply {
            hint = "PIN"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val unlockBtn = Button(this).apply {
            text = "Daxil ol"
            setOnClickListener {
                if (pinInput.text.toString() == savedPin) {
                    isUnlocked = true
                    buildControlUi()
                } else {
                    Toast.makeText(this@MainActivity, "Yanlış PIN", Toast.LENGTH_SHORT).show()
                }
            }
        }

        layout.addView(title)
        layout.addView(pinInput)
        layout.addView(unlockBtn)
        setContentView(layout)
    }

    private fun buildControlUi() {
        val prefs = getSharedPreferences("tapper_prefs", Context.MODE_PRIVATE)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        statusText = TextView(this).apply {
            text = "Status: Hazırdır"
            textSize = 18f
        }

        val accessibilityBtn = Button(this).apply {
            text = "1. Əlçatanlıq (Accessibility) icazəsini aç"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val thresholdLabel = TextView(this).apply {
            text = "Maneə həssaslığı (rəng fərqi): ${prefs.getInt("threshold", 45)}"
        }
        val thresholdSeek = SeekBar(this).apply {
            max = 150
            progress = prefs.getInt("threshold", 45)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val safeVal = value.coerceAtLeast(10)
                    thresholdLabel.text = "Maneə həssaslığı (rəng fərqi): $safeVal"
                    prefs.edit().putInt("threshold", safeVal).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val startBtn = Button(this).apply {
            text = "2. Ekran izləməni və avtomatik toxunmanı başlat"
            setOnClickListener {
                if (!ObstacleTapperService.isServiceRunning) {
                    Toast.makeText(
                        this@MainActivity,
                        "Əvvəlcə Əlçatanlıq xidmətini aktiv edin",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        val stopBtn = Button(this).apply {
            text = "Dayandır"
            setOnClickListener {
                ObstacleTapperService.stopProjection()
                statusText.text = "Status: Dayandırıldı"
            }
        }

        layout.addView(statusText)
        layout.addView(accessibilityBtn)
        layout.addView(thresholdLabel)
        layout.addView(thresholdSeek)
        layout.addView(startBtn)
        layout.addView(stopBtn)
        setContentView(layout)
    }

    override fun onPause() {
        super.onPause()
        if (isUnlocked && !isChangingConfigurations) {
            isUnlocked = false
        }
    }
}
