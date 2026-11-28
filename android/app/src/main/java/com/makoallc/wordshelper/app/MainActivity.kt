package com.makoallc.wordshelper.app

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import java.io.File

/**
 * Stage 1 start screen: app identity, version, update channel, and the
 * updater. Start/Stop are placeholders — screen capture, detection,
 * solving and the overlay arrive in later stages.
 */
class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var updateText: TextView
    private lateinit var installButton: Button
    private var pendingApk: File? = null

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private fun channel(): UpdateChannel {
        val saved = prefs.getString("channel", null)
        return when (saved) {
            "STABLE" -> UpdateChannel.STABLE
            "BETA" -> UpdateChannel.BETA
            else -> if (AppUpdater.installedVersion(this).contains("beta")) {
                UpdateChannel.BETA
            } else {
                UpdateChannel.STABLE
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 64, 48, 48)
        }

        root.addView(TextView(this).apply {
            text = "Words Helper"
            textSize = 28f
            gravity = Gravity.CENTER
        })
        val versionName = AppUpdater.installedVersion(this)
        @Suppress("DEPRECATION")
        val versionCode = packageManager.getPackageInfo(packageName, 0).versionCode
        root.addView(TextView(this).apply {
            text = "Version $versionName (code $versionCode)"
            textSize = 16f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Update channel"
            textSize = 16f
            setPadding(0, 32, 0, 8)
        })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val stableBtn = RadioButton(this).apply {
            text = "Stable"
            id = 1
        }
        val betaBtn = RadioButton(this).apply {
            text = "Beta"
            id = 2
        }
        group.addView(stableBtn)
        group.addView(betaBtn)
        group.check(if (channel() == UpdateChannel.BETA) 2 else 1)
        group.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit()
                .putString("channel", if (checkedId == 2) "BETA" else "STABLE")
                .apply()
        }
        root.addView(group)

        statusText = TextView(this).apply {
            text = "Capture arrives in a later stage."
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 8)
        }
        root.addView(statusText)
        val startBtn = Button(this).apply { text = "Start" }
        val stopBtn = Button(this).apply { text = "Stop" }
        startBtn.setOnClickListener {
            statusText.text = "Capture arrives in a later stage."
        }
        stopBtn.setOnClickListener {
            statusText.text = "Capture arrives in a later stage."
        }
        root.addView(startBtn)
        root.addView(stopBtn)

        updateText = TextView(this).apply {
            text = ""
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 8)
        }
        root.addView(updateText)
        val checkBtn = Button(this).apply { text = "Check for updates" }
        checkBtn.setOnClickListener { checkForUpdates() }
        root.addView(checkBtn)
        installButton = Button(this).apply {
            text = "Install update"
            visibility = android.view.View.GONE
        }
        installButton.setOnClickListener {
            pendingApk?.let { startActivity(AppUpdater.installIntent(this, it)) }
        }
        root.addView(installButton)

        setContentView(root)
        checkForUpdates()
    }

    private fun checkForUpdates() {
        installButton.visibility = android.view.View.GONE
        AppUpdater.check(this, channel()) { status ->
            runOnUiThread {
                when (status) {
                    is UpdateStatus.Checking -> updateText.text = status.message
                    is UpdateStatus.UpToDate -> updateText.text = status.message
                    is UpdateStatus.Downloading ->
                        updateText.text = "Downloading ${status.version}: ${status.percent}%"
                    is UpdateStatus.ReadyToInstall -> {
                        pendingApk = status.apk
                        updateText.text = "Update ${status.version} ready to install"
                        installButton.visibility = android.view.View.VISIBLE
                    }
                    is UpdateStatus.Failed -> updateText.text = status.message
                }
            }
        }
    }
}
