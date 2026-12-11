package com.example.screenhelpai

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var keyInput: EditText
    private lateinit var overallStatus: TextView
    private lateinit var apiStatus: TextView
    private lateinit var overlayStatus: TextView
    private lateinit var captureStatus: TextView
    private lateinit var notifyStatus: TextView
    private var requestingCapture = false
    private var startAfterGrant = false

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            requestingCapture = false
            val data = result.data
            if (result.resultCode != Activity.RESULT_OK || data == null) {
                startAfterGrant = false
                Toast.makeText(this, "Screen Help needs the Entire screen permission to work.", Toast.LENGTH_LONG).show()
                refreshStatus()
                return@registerForActivityResult
            }
            // On Android 14+ this consent token is single-use: hand it straight to the service,
            // which creates the MediaProjection immediately and keeps it for the whole session.
            ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_DATA, data)
                putExtra(OverlayService.EXTRA_SHOW_BUBBLE, startAfterGrant)
            })
            startAfterGrant = false
            // The service needs a moment to set the projection up.
            window.decorView.postDelayed({ refreshStatus() }, 500)
        }

    private val notifyLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Opening or returning to the app never requests permissions automatically.
        // The user must tap the corresponding status item to request each permission.
        // MediaProjection (Entire screen) is intentionally never requested here.
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        // Returning to the app only refreshes the status indicators.
        // Never pop an Android permission/settings dialog automatically.
        refreshStatus()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(9, 14, 22))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }

        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val title = TextView(this).apply {
            text = "Screen Help"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        val subtitle = TextView(this).apply {
            text = "Your AI screen assistant"
            textSize = 13f
            setTextColor(Color.rgb(145, 163, 184))
            setPadding(0, dp(3), 0, 0)
        }
        titleBlock.addView(title)
        titleBlock.addView(subtitle)
        overallStatus = TextView(this).apply {
            text = "●"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 183, 77))
            contentDescription = "System status. Tap for details."
            setPadding(dp(12), dp(8), dp(8), dp(8))
            setOnClickListener { showStatusDialog() }
        }
        top.addView(titleBlock)
        top.addView(overallStatus)
        content.addView(top)

        val keyCard = makeCard().apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) }
        }
        keyCard.addView(sectionLabel("GEMINI API KEY"))
        keyInput = EditText(this).apply {
            hint = "Paste your API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(111, 129, 151))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBackground(Color.rgb(12, 20, 30), dp(10), Color.rgb(54, 72, 91))
            setText(Prefs.apiKey(this@MainActivity))
        }
        keyCard.addView(keyInput, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(10) })

        val save = Button(this).apply {
            text = "Save API key"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBackground(Color.rgb(40, 83, 122), dp(10))
            setOnClickListener { saveKey() }
        }
        keyCard.addView(save, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(10) })
        content.addView(keyCard)

        val start = Button(this).apply {
            text = "START SCREEN HELP"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBackground(Color.rgb(20, 139, 204), dp(13))
            setOnClickListener { startScreenHelp() }
        }
        content.addView(start, LinearLayout.LayoutParams(-1, dp(54)).apply { topMargin = dp(14) })

        val statusCard = makeCard().apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) }
        }
        statusCard.addView(sectionLabel("SETUP STATUS"))
        val statusHint = TextView(this).apply {
            text = "Tap an item to complete its setup."
            textSize = 12f
            setTextColor(Color.rgb(133, 151, 173))
            setPadding(0, dp(4), 0, dp(10))
        }
        statusCard.addView(statusHint)
        apiStatus = addStatusRow(statusCard, "Gemini API key")
        overlayStatus = addStatusRow(statusCard, "Appear on top")
        captureStatus = addStatusRow(statusCard, "Entire screen")
        notifyStatus = addStatusRow(statusCard, "Notifications")
        content.addView(statusCard)

        val note = TextView(this).apply {
            text = "Privacy tip: the screenshot is sent to Gemini only when you tap HELP. Hold the HELP bubble for 4 seconds to switch it to X, then tap X to stop."
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setTextColor(Color.rgb(115, 132, 153))
            setPadding(dp(2), dp(16), dp(2), 0)
        }
        content.addView(note)

        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = roundedBackground(Color.rgb(20, 29, 41), dp(16), Color.rgb(43, 59, 77))
    }

    private fun sectionLabel(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 11f
        letterSpacing = 0.08f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.rgb(125, 188, 220))
    }

    private fun roundedBackground(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun addStatusRow(root: LinearLayout, label: String): TextView {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBackground(Color.rgb(13, 21, 31), dp(10))
        }
        val name = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.rgb(229, 236, 245))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val state = TextView(this).apply {
            textSize = 10f
            letterSpacing = 0.04f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        row.addView(name)
        row.addView(state)
        row.setOnClickListener {
            when (label) {
                "Gemini API key" -> keyInput.requestFocus()
                "Appear on top" -> openOverlaySettings()
                "Entire screen" -> requestCapture()
                "Notifications" -> requestNotifications()
            }
        }
        root.addView(row, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(7) })
        return state
    }

    private fun hasKey() = Prefs.apiKey(this).isNotBlank()

    private fun hasOverlay() = Settings.canDrawOverlays(this)

    private fun hasNotify() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Derived from the service, so it stays correct after rotation / re-opening the app. */
    private fun captureReady() = OverlayService.isCaptureActive

    private fun saveKey() {
        val key = keyInput.text.toString().trim()
        if (key.isBlank()) {
            keyInput.error = "Enter your Gemini API key"
            return
        }
        Prefs.saveApiKey(this, key)
        refreshStatus()
        Toast.makeText(this, "API key saved", Toast.LENGTH_SHORT).show()
    }

    private fun refreshStatus() {
        val keyOk = hasKey()
        val overlayOk = hasOverlay()
        val captureOk = captureReady()
        val notifyOk = hasNotify()
        setState(apiStatus, keyOk)
        setState(overlayStatus, overlayOk)
        setState(captureStatus, captureOk)
        setState(notifyStatus, notifyOk)
        val ready = keyOk && overlayOk && captureOk && notifyOk
        overallStatus.text = "●"
        overallStatus.setTextColor(if (ready) Color.rgb(72, 220, 145) else Color.rgb(255, 183, 77))
        // Do not start the overlay just because all permissions are ready.
        // The user explicitly starts Screen Help with the START button.
    }

    private fun setState(view: TextView, ok: Boolean) {
        view.text = if (ok) "READY" else "SET UP"
        view.setTextColor(if (ok) Color.rgb(105, 231, 170) else Color.rgb(255, 193, 92))
        view.background = roundedBackground(
            if (ok) Color.rgb(20, 58, 48) else Color.rgb(67, 49, 27),
            7
        )
    }

    private fun showStatusDialog() {
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        val text = "Gemini API key: ${mark(hasKey())}\nAppear on top: ${mark(hasOverlay())}\n" +
            "Entire screen: ${mark(captureReady())}\nNotifications: ${mark(hasNotify())}\n\n" +
            "Screen Help only runs when all required items are READY."
        AlertDialog.Builder(this).setTitle("Screen Help status").setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !hasNotify()) {
            notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            refreshStatus()
        }
    }

    private fun openOverlaySettings() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun requestCapture() {
        if (requestingCapture || captureReady()) return
        if (!hasOverlay()) {
            openOverlaySettings()
            return
        }
        requestingCapture = true
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Entire screen only. Without this the Android 14+ dialog lets the user share a single
            // app, and every screenshot taken over another app would come out blank.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        captureLauncher.launch(intent)
    }

    private fun startScreenHelp() {
        // Use what is typed even if SAVE was not pressed.
        val typed = keyInput.text.toString().trim()
        if (typed.isNotBlank() && typed != Prefs.apiKey(this)) Prefs.saveApiKey(this, typed)

        if (!hasKey()) {
            keyInput.error = "Enter your Gemini API key first"
            keyInput.requestFocus()
            return
        }
        if (!hasOverlay()) {
            openOverlaySettings()
            return
        }
        if (!hasNotify()) {
            requestNotifications()
            return
        }
        if (!captureReady()) {
            // Ask for screen capture now; the bubble appears as soon as it is granted.
            startAfterGrant = true
            requestCapture()
            return
        }

        startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_SHOW))
        Toast.makeText(this, "Screen Help is running", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
