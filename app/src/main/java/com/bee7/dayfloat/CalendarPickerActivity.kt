package com.bee7.dayfloat

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Google Calendar sign-in + calendar picker.
 *
 * One screen covers both actions:
 *  - Not connected: a Sign in with Google button opens the system browser
 *    at the PKCE authorization URL from [GoogleAuth]; the redirect lands
 *    back here through the com.googleusercontent.apps deep-link intent
 *    filter (handled in BOTH onCreate and onNewIntent, singleTask), the
 *    code is exchanged for tokens OFF the main thread (NetworkOnMainThread
 *    protection) and the calendar list loads immediately.
 *  - Connected: every calendar from users/me/calendarList is shown with
 *    its color dot and a checkbox; the selection persists in [Prefs] and
 *    drives the overlay's Google data source. Disconnect revokes the
 *    token (also off the main thread) and falls back to the local data
 *    source.
 */
class CalendarPickerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DayFloat"
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnSignIn: MaterialButton
    private lateinit var btnSignOut: MaterialButton
    private lateinit var calendarsContainer: LinearLayout

    private var suppressCalendarCallback = false

    /** Code value of the last redirect we exchanged, to dedupe double delivery. */
    private var lastHandledCode: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calendar_picker)

        tvStatus = findViewById(R.id.tv_google_status)
        tvHint = findViewById(R.id.tv_google_hint)
        btnSignIn = findViewById(R.id.btn_google_sign_in)
        btnSignOut = findViewById(R.id.btn_google_sign_out)
        calendarsContainer = findViewById(R.id.google_calendar_list)

        btnSignIn.setOnClickListener { startSignIn() }
        btnSignOut.setOnClickListener {
            // Optimistic feedback; the revoke POST runs off the main thread.
            Toast.makeText(this, R.string.google_disconnected, Toast.LENGTH_SHORT).show()
            Thread {
                GoogleAuth.disconnect(this)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    refreshUi()
                }
            }.start()
        }

        handleDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!data.scheme.orEmpty().startsWith("com.googleusercontent.apps")) return

        // Deep link from the OAuth browser redirect. Handle it in both
        // onCreate (fresh launch) and onNewIntent (existing singleTask
        // instance) - never gate on isConnected(), which is false right
        // after a fresh sign-in and would silently drop the code.
        val code = data.getQueryParameter("code")
        if (code != null && code == lastHandledCode) return
        lastHandledCode = code

        // The code exchange POSTs to oauth2.googleapis.com/token: network
        // I/O must run off the main thread or Android throws
        // NetworkOnMainThreadException (which surfaced here as
        // "Sign-in failed: NetworkOnMainThreadException").
        setStatus(getString(R.string.google_status_signing_in), R.color.on_surface_variant)
        Thread {
            val result = GoogleAuth.handleRedirect(this, data)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.success) {
                    Toast.makeText(this, R.string.google_connected, Toast.LENGTH_SHORT).show()
                }
                // On failure refreshUi() renders the persisted error
                // message in the status line instead of failing silently.
                refreshUi()
            }
        }.start()
    }

    private fun startSignIn() {
        if (!GoogleAuth.isConfigured()) {
            setStatus(getString(R.string.google_error_no_client), R.color.status_error)
            return
        }
        val authUri = GoogleAuth.buildAuthUri(this)
        if (authUri == null) {
            setStatus(getString(R.string.google_error_no_client), R.color.status_error)
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, authUri))
        } catch (t: Throwable) {
            Log.w(TAG, "No browser available for OAuth", t)
            Toast.makeText(this, R.string.google_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshUi() {
        if (isFinishing || isDestroyed) return

        if (!GoogleAuth.isConfigured()) {
            btnSignIn.visibility = View.GONE
            btnSignOut.visibility = View.GONE
            calendarsContainer.removeAllViews()
            tvHint.text = getString(R.string.google_error_no_client)
            setStatus(getString(R.string.google_status_disconnected), R.color.status_error)
            return
        }

        if (!GoogleAuth.isConnected(this)) {
            btnSignIn.visibility = View.VISIBLE
            btnSignOut.visibility = View.GONE
            calendarsContainer.removeAllViews()
            tvHint.text = getString(R.string.google_hint)
            val lastError = Prefs.getGoogleLastError(this)
            if (lastError.isNotBlank()) {
                setStatus(lastError, R.color.status_error)
            } else {
                setStatus(getString(R.string.google_status_disconnected), R.color.on_surface_variant)
            }
            return
        }

        btnSignIn.visibility = View.GONE
        btnSignOut.visibility = View.VISIBLE
        tvHint.text = getString(R.string.google_hint)
        loadCalendars()
    }

    private fun loadCalendars() {
        setStatus(getString(R.string.google_status_loading), R.color.on_surface_variant)
        Thread {
            val calendars = try {
                GoogleCalendarClient.listCalendars(this)
            } catch (t: Throwable) {
                Log.w(TAG, "calendarList fetch failed", t)
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                try {
                    if (calendars == null) {
                        setStatus(getString(R.string.google_status_error), R.color.status_error)
                        return@runOnUiThread
                    }
                    showCalendars(calendars)
                } catch (t: Throwable) {
                    Log.e(TAG, "Google calendar UI failed", t)
                }
            }
        }.start()
    }

    private fun showCalendars(calendars: List<GoogleCalendarClient.GoogleCalendar>) {
        calendarsContainer.removeAllViews()
        setStatus(
            getString(R.string.google_status_connected),
            R.color.status_ok
        )

        if (calendars.isEmpty()) {
            val empty = TextView(this)
            empty.setText(R.string.google_no_calendars)
            empty.setTextColor(getColor(R.color.on_surface_variant))
            empty.textSize = 13f
            calendarsContainer.addView(empty)
            return
        }

        // First sign-in: default to every calendar selected, like the
        // local provider picker does.
        if (!Prefs.isGoogleCalendarsConfigured(this)) {
            Prefs.setGoogleCalendarIds(this, calendars.map { it.id }.toSet())
            Prefs.setGoogleCalendarsConfigured(this)
        }
        val selected = Prefs.getGoogleCalendarIds(this)

        suppressCalendarCallback = true
        for (calendar in calendars) {
            calendarsContainer.addView(buildCalendarRow(calendar, selected))
        }
        suppressCalendarCallback = false
    }

    private fun buildCalendarRow(
        calendar: GoogleCalendarClient.GoogleCalendar,
        selected: Set<String>
    ): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(10f).toInt(), 0, dp(10f).toInt())

        val dot = View(this)
        val dotBackground = GradientDrawable()
        dotBackground.shape = GradientDrawable.OVAL
        dotBackground.setColor(calendar.colorInt())
        dot.background = dotBackground
        row.addView(dot, LinearLayout.LayoutParams(dp(14f).toInt(), dp(14f).toInt()))

        val textColumn = LinearLayout(this)
        textColumn.orientation = LinearLayout.VERTICAL

        val name = TextView(this)
        name.text = calendar.summary
        name.setTextColor(getColor(R.color.on_surface))
        name.textSize = 14f
        name.setTypeface(name.typeface, Typeface.BOLD)
        name.maxLines = 1
        name.ellipsize = android.text.TextUtils.TruncateAt.END
        textColumn.addView(name)

        if (calendar.accountName.isNotBlank() && !calendar.isPrimary) {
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

        val checkbox = android.widget.CheckBox(this)
        checkbox.isChecked = selected.contains(calendar.id)
        checkbox.setOnCheckedChangeListener { _, checked ->
            if (suppressCalendarCallback) return@setOnCheckedChangeListener
            val current = Prefs.getGoogleCalendarIds(this).toMutableSet()
            if (checked) current.add(calendar.id) else current.remove(calendar.id)
            Prefs.setGoogleCalendarIds(this, current)
        }
        row.addView(checkbox)

        return row
    }

    private fun setStatus(text: String, colorRes: Int) {
        tvStatus.text = text
        tvStatus.setTextColor(getColor(colorRes))
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
