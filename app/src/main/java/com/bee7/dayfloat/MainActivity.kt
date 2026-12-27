package com.bee7.dayfloat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Minimal dark Material setup screen: permission statuses, the master
 * switch for the floating timeline, the size selector and the auto-tuck
 * toggle. Everything persists in SharedPreferences via [Prefs].
 *
 * Every startup path is wrapped in a fail-safe handler: if anything in
 * the normal setup throws, the full stack trace is rendered in a
 * scrollable monospace TextView instead of crashing silently. This way
 * the app always shows its state on screen, never a bare crash dialog.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DayFloat"
        private const val REQUEST_CALENDAR = 101
        private const val REQUEST_NOTIFICATIONS = 102
    }

    private var suppressSwitchCallback = false
    private var uiReady = false

    private lateinit var statusOverlay: TextView
    private lateinit var statusCalendar: TextView
    private lateinit var statusNotifications: TextView
    private lateinit var btnCalendar: MaterialButton
    private lateinit var btnNotifications: MaterialButton
    private lateinit var switchMaster: MaterialSwitch
    private lateinit var switchAutoTuck: MaterialSwitch
    private lateinit var sizeGroup: RadioGroup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            setupUi()
            uiReady = true
        } catch (t: Throwable) {
            Log.e(TAG, "Startup failed", t)
            showFatalError(t)
        }
    }

    private fun setupUi() {
        statusOverlay = findViewById(R.id.status_overlay)
        statusCalendar = findViewById(R.id.status_calendar)
        statusNotifications = findViewById(R.id.status_notifications)
        btnCalendar = findViewById(R.id.btn_calendar)
        btnNotifications = findViewById(R.id.btn_notifications)
        switchMaster = findViewById(R.id.switch_master)
        switchAutoTuck = findViewById(R.id.switch_auto_tuck)
        sizeGroup = findViewById(R.id.rg_size)

        findViewById<MaterialButton>(R.id.btn_overlay).setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }

        btnCalendar.setOnClickListener {
            if (hasCalendarPermission()) {
                refreshStatuses()
            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.READ_CALENDAR),
                    REQUEST_CALENDAR
                )
            }
        }

        btnNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission()) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATIONS
                )
            } else {
                refreshStatuses()
            }
        }

        switchMaster.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            if (checked) startOverlay() else stopOverlay()
        }

        sizeGroup.setOnCheckedChangeListener { _, checkedId ->
            val size = when (checkedId) {
                R.id.rb_small -> Prefs.SIZE_SMALL
                R.id.rb_large -> Prefs.SIZE_LARGE
                else -> Prefs.SIZE_MEDIUM
            }
            Prefs.setSize(this, size)
            notifyServicePrefsChanged()
        }

        switchAutoTuck.isChecked = Prefs.isAutoTuck(this)
        switchAutoTuck.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoTuck(this, checked)
            notifyServicePrefsChanged()
        }

        when (Prefs.getSize(this)) {
            Prefs.SIZE_SMALL -> sizeGroup.check(R.id.rb_small)
            Prefs.SIZE_LARGE -> sizeGroup.check(R.id.rb_large)
            else -> sizeGroup.check(R.id.rb_medium)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!uiReady) return
        try {
            refreshStatuses()
            suppressSwitchCallback = true
            switchMaster.isChecked = OverlayService.isRunning
            suppressSwitchCallback = false
        } catch (t: Throwable) {
            Log.e(TAG, "Resume failed", t)
            showFatalError(t)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!uiReady) return
        try {
            refreshStatuses()
        } catch (t: Throwable) {
            Log.e(TAG, "Permission result handling failed", t)
            showFatalError(t)
        }
    }

    private fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshStatuses() {
        val overlayOk = Settings.canDrawOverlays(this)
        setStatus(statusOverlay, overlayOk)

        val calendarOk = hasCalendarPermission()
        setStatus(statusCalendar, calendarOk)
        btnCalendar.text = getString(if (calendarOk) R.string.btn_ok else R.string.btn_grant)

        if (Build.VERSION.SDK_INT >= 33) {
            val notificationsOk = hasNotificationPermission()
            setStatus(statusNotifications, notificationsOk)
            btnNotifications.text =
                getString(if (notificationsOk) R.string.btn_ok else R.string.btn_grant)
        } else {
            statusNotifications.text = getString(R.string.status_not_required)
            statusNotifications.setTextColor(getColor(R.color.status_ok))
            btnNotifications.text = getString(R.string.btn_ok)
        }
    }

    private fun setStatus(view: TextView, granted: Boolean) {
        view.setText(if (granted) R.string.status_granted else R.string.status_not_granted)
        view.setTextColor(getColor(if (granted) R.color.status_ok else R.color.status_error))
    }

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            refreshStatuses()
            suppressSwitchCallback = true
            switchMaster.isChecked = false
            suppressSwitchCallback = false
            return
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START)
        )
    }

    private fun stopOverlay() {
        stopService(Intent(this, OverlayService::class.java))
    }

    private fun notifyServicePrefsChanged() {
        if (OverlayService.isRunning) {
            startService(
                Intent(this, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_REFRESH_PREFS)
            )
        }
    }

    /**
     * Renders the failing exception in a plain scrollable monospace view.
     * Uses only framework widgets (ScrollView + TextView) with hard-coded
     * colors so this path works even when the app theme or the Material
     * widget classes themselves are what failed to load.
     */
    private fun showFatalError(t: Throwable) {
        try {
            val sw = StringWriter()
            sw.write("DayFloat startup error\n\n")
            sw.write("Device: ${Build.MANUFACTURER} ${Build.MODEL}\n")
            sw.write("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            val versionName = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            } catch (e: Exception) {
                "?"
            }
            sw.write("App version: $versionName\n\n")
            sw.write(t.toString())
            sw.write("\n\n")
            val pw = PrintWriter(sw)
            t.printStackTrace(pw)
            pw.flush()

            val text = TextView(this)
            text.text = sw.toString()
            text.typeface = Typeface.MONOSPACE
            text.textSize = 12f
            text.setTextColor(Color.parseColor("#E8EAED"))
            text.setPadding(40, 40, 40, 40)
            text.setTextIsSelectable(true)

            val scroll = ScrollView(this)
            scroll.setBackgroundColor(Color.parseColor("#0F1114"))
            scroll.addView(text)

            setContentView(scroll)
        } catch (render: Throwable) {
            Log.e(TAG, "Could not render error screen", render)
        }
    }
}
