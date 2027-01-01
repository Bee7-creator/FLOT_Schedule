package com.bee7.dayfloat

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.timepicker.MaterialTimePicker
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Locale

/**
 * Minimal dark Material setup screen: permission statuses, the master
 * switch for the floating timeline, the local calendar selector and the
 * live opacity/width/height/hour-rail sliders. Everything persists in
 * SharedPreferences via [Prefs]; every change notifies [OverlayService]
 * immediately so the floating card updates live.
 *
 * Permissions (v2): a full-width elevated card with a compact "n/3
 * granted" status pill and a trailing chevron. Tapping the card
 * expands/collapses the individual permission rows with a smooth fade;
 * the expanded state persists in [Prefs]. Expanded vs collapsed is
 * unmistakably distinct: the header card shifts to a brighter tonal
 * surface when expanded, the chevron rotates (animated, not swapped),
 * and each child row carries a left accent bar and sits visually
 * indented under the header.
 *
 * Google Calendar: the Google card shows the sign-in state, a
 * Connect/Manage button opening [CalendarPickerActivity] (sign-in +
 * calendar picker), a Use Google Calendar switch for the data source, a
 * Choose calendars shortcut and a "Refresh now" button that forces a
 * fresh online pull from Google Calendar (offline cache is only used as
 * a fallback when the online refresh fails). The device provider
 * selector stays fully functional as the offline fallback source. OAuth
 * sign-in failures are surfaced as red status text in this card instead
 * of failing silently.
 *
 * Debug: the sandbox "Test label color" button lives in its own de-
 * emphasized Debug card at the bottom of the screen (moved out of the
 * primary Google settings). It runs
 * [EventLabelClient.selfTestAgainstSandbox] against the dedicated
 * sandbox calendar and test event and reports the outcome as a Toast
 * (PASS/FAIL + the error text, if any). It never touches the main
 * calendar.
 *
 * Auto-duck: the bubble card carries a delay spinner (Off/3s/5s/10s)
 * persisted in [Prefs]; the overlay re-reads it live on
 * ACTION_REFRESH_PREFS.
 *
 * Auto-pop-up: two more spinners pick the remaining-time threshold
 * (Off/3s/5s/10s/1m/2m) that auto-expands the bubble near a block's end
 * and how long the card stays expanded (3s/5s/10s/1m/2m) before it
 * returns to the bubble.
 *
 * Scheduled sleep / auto-wake (v2.1.5): a switch plus two Material time
 * pickers persist the daily quiet-hours window (minutes-from-midnight,
 * cross-midnight windows supported). Every change re-arms the daily
 * alarms through [SleepWakeReceiver.scheduleAlarms] and reconciles the
 * running overlay's quiet-hours state immediately.
 *
 * Hour rail: a slider (0-32 dp, 0 = hidden) controls how much gutter
 * the slim left hour axis gets inside the floating card; lower values
 * give the event blocks more width.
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
    private var suppressCalendarCallback = false
    private var uiReady = false

    private lateinit var statusOverlay: TextView
    private lateinit var statusCalendar: TextView
    private lateinit var statusNotifications: TextView
    private lateinit var statusGoogle: TextView
    private lateinit var btnCalendar: MaterialButton
    private lateinit var btnNotifications: MaterialButton
    private lateinit var btnGoogleConnect: MaterialButton
    private lateinit var btnGoogleChoose: MaterialButton
    private lateinit var btnGoogleRefresh: MaterialButton
    private lateinit var permissionsHeader: MaterialCardView
    private lateinit var permissionsContainer: LinearLayout
    private lateinit var permissionsChevron: TextView
    private lateinit var permissionsPill: TextView
    private lateinit var switchMaster: MaterialSwitch
    private lateinit var spinnerAutoTuckDelay: Spinner
    private lateinit var spinnerAutoPopupThreshold: Spinner
    private lateinit var spinnerAutoPopupExpand: Spinner
    private lateinit var switchSleepSchedule: MaterialSwitch
    private lateinit var btnSleepTime: MaterialButton
    private lateinit var btnWakeTime: MaterialButton
    private lateinit var tvSleepExactHint: TextView
    private lateinit var switchGoogleSource: MaterialSwitch
    private lateinit var btnRefreshCalendars: MaterialButton
    private lateinit var tvCalendarCount: TextView
    private lateinit var calendarsContainer: LinearLayout
    private lateinit var tvOpacityValue: TextView
    private lateinit var tvWidthValue: TextView
    private lateinit var tvHeightValue: TextView
    private lateinit var tvDockMarginValue: TextView
    private lateinit var tvSnapZoneValue: TextView
    private lateinit var tvHourRailValue: TextView
    private lateinit var sbOpacity: SeekBar
    private lateinit var sbWidth: SeekBar
    private lateinit var sbHeight: SeekBar
    private lateinit var sbDockMargin: SeekBar
    private lateinit var sbSnapZone: SeekBar
    private lateinit var sbHourRail: SeekBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            setupUi()
            uiReady = true
            // Re-arm the quiet-hours alarms on every cold start: pending
            // alarms do not survive reboots and the BOOT_COMPLETED path
            // can be delayed by aggressive OEM battery managers. No-op
            // (cancels both alarms) while the schedule is disabled.
            SleepWakeReceiver.scheduleAlarms(this)
            loadCalendars()
        } catch (t: Throwable) {
            Log.e(TAG, "Startup failed", t)
            showFatalError(t)
        }
    }

    private fun setupUi() {
        statusOverlay = findViewById(R.id.status_overlay)
        statusCalendar = findViewById(R.id.status_calendar)
        statusNotifications = findViewById(R.id.status_notifications)
        statusGoogle = findViewById(R.id.tv_google_status)
        btnCalendar = findViewById(R.id.btn_calendar)
        btnNotifications = findViewById(R.id.btn_notifications)
        btnGoogleConnect = findViewById(R.id.btn_google_connect)
        btnGoogleChoose = findViewById(R.id.btn_google_choose)
        btnGoogleRefresh = findViewById(R.id.btn_google_refresh)
        permissionsHeader = findViewById(R.id.permissions_header)
        permissionsContainer = findViewById(R.id.permissions_container)
        permissionsChevron = findViewById(R.id.permissions_chevron)
        permissionsPill = findViewById(R.id.permissions_pill)
        switchMaster = findViewById(R.id.switch_master)
        spinnerAutoTuckDelay = findViewById(R.id.spinner_auto_tuck_delay)
        spinnerAutoPopupThreshold = findViewById(R.id.spinner_auto_popup_threshold)
        spinnerAutoPopupExpand = findViewById(R.id.spinner_auto_popup_expand)
        switchGoogleSource = findViewById(R.id.switch_google_source)
        btnRefreshCalendars = findViewById(R.id.btn_refresh_calendars)
        tvCalendarCount = findViewById(R.id.tv_calendar_count)
        calendarsContainer = findViewById(R.id.calendar_list)
        tvOpacityValue = findViewById(R.id.tv_opacity_value)
        tvWidthValue = findViewById(R.id.tv_width_value)
        tvHeightValue = findViewById(R.id.tv_height_value)
        tvDockMarginValue = findViewById(R.id.tv_dock_margin_value)
        tvSnapZoneValue = findViewById(R.id.tv_snap_zone_value)
        tvHourRailValue = findViewById(R.id.tv_hour_rail_value)
        sbOpacity = findViewById(R.id.sb_opacity)
        sbWidth = findViewById(R.id.sb_width)
        sbHeight = findViewById(R.id.sb_height)
        sbDockMargin = findViewById(R.id.sb_dock_margin)
        sbSnapZone = findViewById(R.id.sb_snap_zone)
        sbHourRail = findViewById(R.id.sb_hour_rail)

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
                loadCalendars()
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

        btnRefreshCalendars.setOnClickListener {
            if (hasCalendarPermission()) {
                refreshStatuses()
                loadCalendars()
            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.READ_CALENDAR),
                    REQUEST_CALENDAR
                )
            }
        }

        switchMaster.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            if (checked) startOverlay() else stopOverlay()
        }

        // Auto-duck delay spinner (Off/3s/5s/10s). The initial selection is
        // applied before the listener is attached so no spurious callback
        // fires during setup.
        spinnerAutoTuckDelay.setSelection(Prefs.getAutoTuckDelayIndex(this))
        spinnerAutoTuckDelay.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (!uiReady) return
                    val seconds = Prefs.AUTO_TUCK_DELAY_OPTIONS_SECONDS[position]
                    Prefs.setAutoTuckDelaySeconds(this@MainActivity, seconds)
                    notifyServicePrefsChanged()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        // Auto-pop-up threshold spinner (Off/3s/5s/10s/1m/2m) + how long
        // the card stays expanded (3s/5s/10s/1m/2m). Same pattern as the
        // auto-duck spinner: selection applied before the listener.
        spinnerAutoPopupThreshold.setSelection(Prefs.getAutoPopupThresholdIndex(this))
        spinnerAutoPopupThreshold.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (!uiReady) return
                    val seconds = Prefs.AUTO_POPUP_THRESHOLD_OPTIONS_SECONDS[position]
                    Prefs.setAutoPopupThresholdSeconds(this@MainActivity, seconds)
                    notifyServicePrefsChanged()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        spinnerAutoPopupExpand.setSelection(Prefs.getAutoPopupExpandIndex(this))
        spinnerAutoPopupExpand.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (!uiReady) return
                    val seconds = Prefs.AUTO_POPUP_EXPAND_OPTIONS_SECONDS[position]
                    Prefs.setAutoPopupExpandSeconds(this@MainActivity, seconds)
                    notifyServicePrefsChanged()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        // Scheduled sleep / auto-wake (v2.1.5). Initial states are applied
        // before the listeners are attached so no spurious callback fires
        // during setup.
        switchSleepSchedule = findViewById(R.id.switch_sleep_schedule)
        btnSleepTime = findViewById(R.id.btn_sleep_time)
        btnWakeTime = findViewById(R.id.btn_wake_time)
        tvSleepExactHint = findViewById(R.id.tv_sleep_exact_hint)
        switchSleepSchedule.isChecked = Prefs.isSleepScheduleEnabled(this)
        switchSleepSchedule.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            Prefs.setSleepScheduleEnabled(this, checked)
            commitSleepSchedule()
        }
        btnSleepTime.text = formatMinutes(Prefs.getSleepMinutesFromMidnight(this))
        btnSleepTime.setOnClickListener { showQuietTimePicker(forSleep = true) }
        btnWakeTime.text = formatMinutes(Prefs.getWakeMinutesFromMidnight(this))
        btnWakeTime.setOnClickListener { showQuietTimePicker(forSleep = false) }
        updateSleepExactHint()

        bindGoogleUi()
        applyPermissionsExpanded(Prefs.isPermissionsExpanded(this))

        bindSlider(
            sbOpacity,
            Prefs.OPACITY_MIN,
            Prefs.OPACITY_MAX - Prefs.OPACITY_MIN,
            Prefs.getOpacity(this) - Prefs.OPACITY_MIN,
            Prefs.OPACITY_DEFAULT - Prefs.OPACITY_MIN,
            tvOpacityValue
        ) { value -> "$value%" }

        bindSlider(
            sbWidth,
            Prefs.WIDTH_MIN,
            Prefs.WIDTH_MAX - Prefs.WIDTH_MIN,
            Prefs.getWidthDp(this) - Prefs.WIDTH_MIN,
            Prefs.WIDTH_DEFAULT - Prefs.WIDTH_MIN,
            tvWidthValue
        ) { value -> "${value}dp" }

        bindSlider(
            sbHeight,
            Prefs.HEIGHT_MIN,
            Prefs.HEIGHT_MAX - Prefs.HEIGHT_MIN,
            Prefs.getHeightDp(this) - Prefs.HEIGHT_MIN,
            Prefs.HEIGHT_DEFAULT - Prefs.HEIGHT_MIN,
            tvHeightValue
        ) { value -> "${value}dp" }

        bindSlider(
            sbDockMargin,
            Prefs.DOCK_MARGIN_MIN,
            Prefs.DOCK_MARGIN_MAX - Prefs.DOCK_MARGIN_MIN,
            Prefs.getDockMarginDp(this) - Prefs.DOCK_MARGIN_MIN,
            Prefs.DOCK_MARGIN_DEFAULT - Prefs.DOCK_MARGIN_MIN,
            tvDockMarginValue
        ) { value -> "${value}dp" }

        bindSlider(
            sbSnapZone,
            Prefs.SNAP_ZONE_MIN,
            Prefs.SNAP_ZONE_MAX - Prefs.SNAP_ZONE_MIN,
            Prefs.getSnapZoneDp(this) - Prefs.SNAP_ZONE_MIN,
            Prefs.SNAP_ZONE_DEFAULT - Prefs.SNAP_ZONE_MIN,
            tvSnapZoneValue
        ) { value -> if (value == 0) getString(R.string.snap_zone_free) else "${value}dp" }

        bindSlider(
            sbHourRail,
            Prefs.HOUR_RAIL_WIDTH_MIN,
            Prefs.HOUR_RAIL_WIDTH_MAX - Prefs.HOUR_RAIL_WIDTH_MIN,
            Prefs.getHourRailWidthDp(this) - Prefs.HOUR_RAIL_WIDTH_MIN,
            Prefs.HOUR_RAIL_WIDTH_DEFAULT - Prefs.HOUR_RAIL_WIDTH_MIN,
            tvHourRailValue
        ) { value -> if (value == 0) getString(R.string.hour_rail_hidden) else "${value}dp" }
    }

    // ------------------------------------------------------------------
    // Collapsible Permissions section (v2 elevated card)
    // ------------------------------------------------------------------

    /** Collapses/expands the permission rows; state persists in [Prefs]. */
    private fun togglePermissions() {
        val expanded = !Prefs.isPermissionsExpanded(this)
        Prefs.setPermissionsExpanded(this, expanded)
        applyPermissionsExpanded(expanded)
    }

    /**
     * Applies the expanded state with a smooth fade (no abrupt appear/
     * disappear), keeps the chevron direction, refreshes the "n/3
     * granted" status pill, and makes expanded unmistakably distinct:
     * the chevron rotates continuously (the glyph stays "\u25B8" and
     * turns 90 degrees - no text swap), and the header card shifts to a
     * brighter tonal surface while expanded.
     */
    private fun applyPermissionsExpanded(expanded: Boolean) {
        permissionsChevron.animate()
            .rotation(if (expanded) 90f else 0f)
            .setDuration(180L)
            .start()
        permissionsChevron.contentDescription = getString(
            if (expanded) R.string.permissions_header_collapse
            else R.string.permissions_header_expand
        )
        // Tonal shift: the expanded header uses a brighter elevated
        // surface (plus its rotating chevron) so the two states can never
        // be confused at a glance.
        permissionsHeader.setCardBackgroundColor(
            getColor(if (expanded) R.color.surface_elevated_active else R.color.surface_elevated)
        )
        if (expanded) {
            permissionsContainer.alpha = 0f
            permissionsContainer.visibility = View.VISIBLE
            permissionsContainer.animate().alpha(1f).setDuration(180L).start()
        } else {
            permissionsContainer.animate()
                .alpha(0f)
                .setDuration(160L)
                .withEndAction {
                    // Only hide if the section is still collapsed: a fast
                    // re-tap during the fade must not leave the rows
                    // invisible while expanded.
                    if (!Prefs.isPermissionsExpanded(this)) {
                        permissionsContainer.visibility = View.GONE
                        permissionsContainer.alpha = 1f
                    }
                }
                .start()
        }
        refreshPermissionsPill()
    }

    /** Updates the compact "n/3 granted" pill on the Permissions card. */
    private fun refreshPermissionsPill() {
        var granted = 0
        if (Settings.canDrawOverlays(this)) granted++
        if (hasCalendarPermission()) granted++
        if (hasNotificationPermission()) granted++
        permissionsPill.text = getString(R.string.permissions_pill_granted, granted, 3)
        // Expressive chip semantics: the pill itself carries the state -
        // green tonal surface + status_ok text when everything is granted,
        // the neutral primary-toned pill otherwise (both stroke-free,
        // fully rounded; no outline restyling needed here).
        val allGranted = granted == 3
        permissionsPill.setBackgroundResource(
            if (allGranted) R.drawable.permissions_pill_bg_granted
            else R.drawable.permissions_pill_bg
        )
        permissionsPill.setTextColor(
            getColor(if (allGranted) R.color.status_ok else R.color.primary)
        )
    }

    // ------------------------------------------------------------------
    // Google Calendar source (sign-in + calendar choice + online refresh)
    // ------------------------------------------------------------------

    private fun bindGoogleUi() {
        btnGoogleConnect.setOnClickListener { openGooglePicker() }
        btnGoogleChoose.setOnClickListener { openGooglePicker() }

        permissionsHeader.setOnClickListener { togglePermissions() }

        findViewById<MaterialButton>(R.id.btn_test_label).setOnClickListener {
            runLabelSelfTest()
        }

        btnGoogleRefresh.setOnClickListener { refreshGoogleOnline() }

        switchGoogleSource.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            if (checked && !GoogleAuth.isConnected(this)) {
                // Not signed in yet: revert the switch and open the
                // picker, which drives the whole sign-in flow.
                suppressSwitchCallback = true
                switchGoogleSource.isChecked = false
                suppressSwitchCallback = false
                openGooglePicker()
                return@setOnCheckedChangeListener
            }
            Prefs.setDataSource(
                this,
                if (checked) Prefs.DATA_SOURCE_GOOGLE else Prefs.DATA_SOURCE_LOCAL
            )
            notifyServicePrefsChanged()
        }
        refreshGoogleUi()
    }

    private fun openGooglePicker() {
        startActivity(Intent(this, CalendarPickerActivity::class.java))
    }

    /**
     * Forces a fresh online pull from Google Calendar, bypassing the
     * offline cache: the day window is re-fetched live through
     * [GoogleCalendarClient.fetchTodayEvents] (which also re-loads the
     * custom label colors), the overlay is notified to re-render and a
     * Toast reports the outcome. On failure the running overlay still
     * falls back to the cached events (its own fallback path) and the
     * Toast says so - the cache stays a fallback only, never the first
     * choice. Loading feedback: the Google status line switches to
     * "Loading..." and the button is disabled until the refresh finishes.
     */
    private fun refreshGoogleOnline() {
        btnGoogleRefresh.isEnabled = false
        statusGoogle.text = getString(R.string.google_status_loading)
        statusGoogle.setTextColor(getColor(R.color.on_surface_variant))
        Thread {
            // try/catch is used as an expression so `outcome` is a val
            // assigned exactly once: Kotlin forbids assigning the same
            // val in both the try and the catch block ("val cannot be
            // reassigned"), so this is the idiomatic single-assignment
            // form with identical behavior.
            val outcome: String = try {
                val startMillis = CalendarReader.startOfDay(System.currentTimeMillis())
                val endMillis = CalendarReader.endOfDay(startMillis)
                val selection: Set<String>? =
                    if (Prefs.isGoogleCalendarsConfigured(this)) {
                        Prefs.getGoogleCalendarIds(this)
                    } else {
                        null
                    }
                val events = GoogleCalendarClient.fetchTodayEvents(
                    this,
                    startMillis,
                    endMillis,
                    selection
                )
                notifyOverlayRefresh()
                getString(R.string.google_refresh_ok, events.size)
            } catch (t: Throwable) {
                Log.w(TAG, "Online Google refresh failed", t)
                val cached = GoogleCalendarClient.loadCachedEvents(this)
                if (cached.isNotEmpty()) {
                    notifyOverlayRefresh()
                    getString(R.string.google_refresh_failed_cache, cached.size)
                } else {
                    getString(
                        R.string.google_refresh_failed,
                        t.message ?: t.javaClass.simpleName
                    )
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnGoogleRefresh.isEnabled = true
                Toast.makeText(this, outcome, Toast.LENGTH_LONG).show()
                refreshGoogleUi()
            }
        }.start()
    }

    private fun notifyOverlayRefresh() {
        if (OverlayService.isRunning) {
            startService(
                Intent(this, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_REFRESH)
            )
        }
    }

    /**
     * Debug: runs the sandbox label self-test on a background thread
     * (it performs network calls) and shows the outcome as a Toast on
     * the UI thread: PASS/FAIL plus the error text, if any. Targets the
     * sandbox calendar and test event only - never the main calendar.
     */
    private fun runLabelSelfTest() {
        Toast.makeText(this, R.string.test_label_running, Toast.LENGTH_SHORT).show()
        Thread {
            val result = try {
                EventLabelClient.selfTestAgainstSandbox(this)
            } catch (t: Throwable) {
                Log.w(TAG, "label self-test crashed", t)
                EventLabelClient.LabelSelfTestResult(
                    false,
                    t.message ?: t.javaClass.simpleName
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = (if (result.success) "PASS: " else "FAIL: ") + result.message
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /**
     * Mirrors the Google sign-in state into the setup card. A persisted
     * sign-in failure (denied grant, state mismatch, HTTP error, ...) is
     * shown in red instead of the generic "Not signed in" text.
     */
    private fun refreshGoogleUi() {
        val connected = GoogleAuth.isConnected(this)
        if (connected) {
            statusGoogle.text = getString(R.string.google_main_status_connected)
            statusGoogle.setTextColor(getColor(R.color.status_ok))
        } else {
            val lastError = Prefs.getGoogleLastError(this)
            if (lastError.isNotBlank()) {
                statusGoogle.text = lastError
                statusGoogle.setTextColor(getColor(R.color.status_error))
            } else {
                statusGoogle.text = getString(R.string.google_main_status_disconnected)
                statusGoogle.setTextColor(getColor(R.color.on_surface_variant))
            }
        }
        btnGoogleConnect.text = getString(
            if (connected) R.string.btn_google_manage else R.string.btn_google_connect
        )
        btnGoogleChoose.isEnabled = connected
        btnGoogleRefresh.isEnabled = connected
        switchGoogleSource.isEnabled = connected
        suppressSwitchCallback = true
        switchGoogleSource.isChecked = connected && Prefs.isGoogleSource(this)
        suppressSwitchCallback = false
    }

    /**
     * Wires one SeekBar to its preference: the label shows the live
     * value, every move is persisted and the overlay service is notified
     * immediately so the floating card resizes live.
     */
    private fun bindSlider(
        seekBar: SeekBar,
        offset: Int,
        max: Int,
        storedProgress: Int,
        defaultProgress: Int,
        valueLabel: TextView,
        format: (Int) -> String
    ) {
        seekBar.max = max
        val progress = if (storedProgress in 0..max) storedProgress else defaultProgress
        seekBar.progress = progress
        valueLabel.text = format(progress + offset)
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (!uiReady) return
                val real = value + offset
                valueLabel.text = format(real)
                persistSlider(seekBar, real)
                if (fromUser) notifyServicePrefsChanged()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }

    private fun persistSlider(seekBar: SeekBar, value: Int) {
        when (seekBar.id) {
            R.id.sb_opacity -> Prefs.setOpacity(this, value)
            R.id.sb_width -> Prefs.setWidthDp(this, value)
            R.id.sb_height -> Prefs.setHeightDp(this, value)
            R.id.sb_dock_margin -> Prefs.setDockMarginDp(this, value)
            R.id.sb_snap_zone -> Prefs.setSnapZoneDp(this, value)
            R.id.sb_hour_rail -> Prefs.setHourRailWidthDp(this, value)
        }
    }

    // ------------------------------------------------------------------
    // Scheduled sleep / auto-wake (v2.1.5 background quiet hours)
    // ------------------------------------------------------------------

    /**
     * Re-arms the daily sleep/wake alarms after any schedule change,
     * applies the current quiet-window state immediately (enabling the
     * schedule inside the quiet window sleeps the running overlay right
     * away; leaving it wakes it) and refreshes the exact-alarm hint.
     */
    private fun commitSleepSchedule() {
        SleepWakeReceiver.scheduleAlarms(this)
        SleepWakeReceiver.reconcileQuietHours(this)
        updateSleepExactHint()
    }

    /**
     * Shows the Material time picker for the sleep or wake time and
     * persists the picked minutes-from-midnight; the daily alarms are
     * re-armed with the new time immediately.
     */
    private fun showQuietTimePicker(forSleep: Boolean) {
        val current = if (forSleep) {
            Prefs.getSleepMinutesFromMidnight(this)
        } else {
            Prefs.getWakeMinutesFromMidnight(this)
        }
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(
                if (android.text.format.DateFormat.is24HourFormat(this)) {
                    MaterialTimePicker.CLOCK_24H
                } else {
                    MaterialTimePicker.CLOCK_12H
                }
            )
            .setHour(current / 60)
            .setMinute(current % 60)
            .setTitleText(
                if (forSleep) R.string.sleep_time_picker_title else R.string.wake_time_picker_title
            )
            .build()
        picker.addOnPositiveButtonClickListener {
            val minutes = picker.hour * 60 + picker.minute
            if (forSleep) {
                Prefs.setSleepMinutesFromMidnight(this, minutes)
                btnSleepTime.text = formatMinutes(minutes)
            } else {
                Prefs.setWakeMinutesFromMidnight(this, minutes)
                btnWakeTime.text = formatMinutes(minutes)
            }
            commitSleepSchedule()
        }
        picker.show(
            supportFragmentManager,
            if (forSleep) "sleep_time_picker" else "wake_time_picker"
        )
    }

    /** Sleep/wake times are stored and shown as stable 24-hour HH:mm. */
    private fun formatMinutes(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

    /**
     * The quiet-hours alarms degrade gracefully when SCHEDULE_EXACT_ALARM
     * is not granted (Android 14+ denies it by default): the schedule
     * still works via windowed alarms, so a short hint says they may
     * fire a few minutes late instead of a scary error.
     */
    private fun updateSleepExactHint() {
        val am = getSystemService(ALARM_SERVICE) as? AlarmManager
        val exactAllowed = am == null ||
            Build.VERSION.SDK_INT < 31 ||
            am.canScheduleExactAlarms()
        tvSleepExactHint.visibility = if (exactAllowed) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------
    // Local calendar selector (no account login, pure device provider)
    // ------------------------------------------------------------------

    private fun loadCalendars() {
        tvCalendarCount.text = getString(R.string.calendars_count_checking)
        Thread {
            val calendars = try {
                CalendarReader.queryCalendars(this)
            } catch (t: Throwable) {
                Log.e(TAG, "Calendar listing failed", t)
                emptyList()
            }
            runOnUiThread {
                if (!uiReady || isFinishing || isDestroyed) return@runOnUiThread
                try {
                    showCalendars(calendars)
                } catch (t: Throwable) {
                    Log.e(TAG, "Calendar UI failed", t)
                }
            }
        }.start()
    }

    private fun showCalendars(calendars: List<CalendarReader.DeviceCalendar>) {
        calendarsContainer.removeAllViews()

        // Raw count straight from CalendarContract.Calendars: the
        // Refresh button re-runs this query and shows the total.
        tvCalendarCount.text = if (!hasCalendarPermission()) {
            getString(R.string.calendars_count_no_permission)
        } else {
            resources.getQuantityString(
                R.plurals.calendars_found,
                calendars.size,
                calendars.size
            )
        }

        if (calendars.isEmpty()) {
            val hint = TextView(this)
            hint.setText(R.string.empty_no_permission)
            hint.setTextColor(getColor(R.color.on_surface_variant))
            hint.textSize = 13f
            calendarsContainer.addView(hint)
            return
        }

        // First launch: default to all calendars selected and persist so
        // the overlay service can filter on the stored set.
        if (!Prefs.isCalendarsConfigured(this)) {
            Prefs.setSelectedCalendarIds(
                this,
                calendars.map { it.id.toString() }.toSet()
            )
            Prefs.setCalendarsConfigured(this)
        }
        val selected = Prefs.getSelectedCalendarIds(this)

        suppressCalendarCallback = true
        for (calendar in calendars) {
            calendarsContainer.addView(buildCalendarRow(calendar, selected))
        }
        suppressCalendarCallback = false
    }

    private fun buildCalendarRow(
        calendar: CalendarReader.DeviceCalendar,
        selected: Set<String>
    ): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(10f).toInt(), 0, dp(10f).toInt())

        // Color dot for the calendar.
        val dot = View(this)
        val dotBackground = GradientDrawable()
        dotBackground.shape = GradientDrawable.OVAL
        dotBackground.setColor(
            if (calendar.color == 0 || Color.alpha(calendar.color) == 0) 0xFF8AB4F8.toInt()
            else calendar.color
        )
        dot.background = dotBackground
        val dotParams = LinearLayout.LayoutParams(dp(14f).toInt(), dp(14f).toInt())
        row.addView(dot, dotParams)

        // Name + account sub-label.
        val textColumn = LinearLayout(this)
        textColumn.orientation = LinearLayout.VERTICAL

        val name = TextView(this)
        name.text = calendar.displayName
        name.setTextColor(getColor(R.color.on_surface))
        name.textSize = 14f
        name.setTypeface(name.typeface, Typeface.BOLD)
        name.maxLines = 1
        name.ellipsize = android.text.TextUtils.TruncateAt.END
        textColumn.addView(name)

        if (calendar.accountName.isNotBlank()) {
            val account = TextView(this)
            account.text = calendar.accountName
            account.setTextColor(getColor(R.color.on_surface_variant))
            account.textSize = 12f
            account.maxLines = 1
            account.ellipsize = android.text.TextUtils.TruncateAt.END
            textColumn.addView(account)
        }

        val textParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        textParams.marginStart = dp(12f).toInt()
        row.addView(textColumn, textParams)

        // Selection checkbox.
        val checkbox = CheckBox(this)
        checkbox.isChecked = selected.contains(calendar.id.toString())
        checkbox.setOnCheckedChangeListener { _, checked ->
            if (suppressCalendarCallback) return@setOnCheckedChangeListener
            toggleCalendar(calendar.id.toString(), checked)
        }
        row.addView(checkbox)

        return row
    }

    private fun toggleCalendar(calendarId: String, checked: Boolean) {
        val current = Prefs.getSelectedCalendarIds(this).toMutableSet()
        if (checked) current.add(calendarId) else current.remove(calendarId)
        Prefs.setSelectedCalendarIds(this, current)
        notifyServicePrefsChanged()
    }

    // ------------------------------------------------------------------
    // Lifecycle + statuses
    // ------------------------------------------------------------------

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
            if (requestCode == REQUEST_CALENDAR) loadCalendars()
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

        refreshGoogleUi()
        refreshPermissionsPill()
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

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
