# DayFloat

A minimal, always-on-top **floating Day View calendar** for Android tablets
(Android 11+; designed for Android 14-16, landscape and portrait).

DayFloat renders a Google Calendar-style 24-hour timeline as a pure
`SYSTEM_ALERT_WINDOW` overlay driven by a `specialUse` foreground service. It
never launches an Activity or Picture-in-Picture window for the floating view,
so Android Digital Wellbeing does not count it as active screen time.

## Features

- **Mini live window (default)** - compact dark card (~150 x 230 dp,
  Small / Medium / Large) showing a live, auto-centered timeline of today's
  events with rounded, color-coded blocks.
- **Edge bubble** - drag the card to the left or right screen edge and it
  collapses into a 48 dp rounded-square bubble. Tap the bubble to restore the
  card at the nearest corner.
- **Tucked edge tab** - after 3 seconds of inactivity (or when pushed against the edge) the bubble tucks halfway off-screen at 55% opacity. Tap it or pull it inward to bring the timeline back.
- **4-corner snapping** - drag the card anywhere; on release it snaps to the
  nearest of the four screen corners with safe status/navigation-bar margins.
- **Live now-line** - crisp white horizontal line with a dot on the left,
  updated every 60 seconds, plus the remaining-minutes text for the running
  event.
- Accurate recurring events via `CalendarContract.Instances`.
- **Custom event label colors** - events carrying a custom label from the
  Apps Script label-color web app are rendered in that label's color
  (best-effort; normal syncing and the standard palette are never affected).

## Build

### GitHub Actions (recommended)

Every push builds `gradle assembleDebug` with JDK 17 and uploads
`app/build/outputs/apk/debug/app-debug.apk` as the **DayFloat-debug-apk**
artifact. Open the *Actions* tab, pick the latest run, and download it.

### Locally

Requirements: JDK 17, Android SDK 35.

```bash
gradle assembleDebug
```

The Gradle wrapper JAR is intentionally not committed; CI installs Gradle
8.10.2 directly through `gradle/actions/setup-gradle@v4`. Locally you can
generate the wrapper once if you prefer `./gradlew`:

```bash
gradle wrapper --gradle-version 8.10.2
```

Opening the project in Android Studio and running *Sync Project with Gradle
Files* also regenerates the wrapper.

## Setup on device

1. Grant **Display over other apps** (button opens the special app access page).
2. Grant **Calendar** access.
3. (Android 13+) Allow **Notifications** for the silent service notification.
4. Flip **Show Floating Timeline**.

## Project layout

| File | Purpose |
| --- | --- |
| `MainActivity.kt` | Dark Material setup screen (permissions, master switch, size, auto-tuck) |
| `OverlayService.kt` | `specialUse` foreground service owning the overlay window and the drag / snap / bubble / tuck physics |
| `TimelineOverlayView.kt` | Custom `Canvas` view: timeline, event blocks, now-line, bubble glyph |
| `CalendarReader.kt` | Reads today's occurrences from `CalendarContract.Instances` |
| `GoogleCalendarClient.kt` | Google Calendar REST client: calendar picker, today's events fetch, offline cache |
| `EventLabelClient.kt` | Apps Script web-app client for custom event label colors (GET label map + POST apply) |
| `Prefs.kt` | `SharedPreferences` (size, auto-tuck, last corner) |

## Tech notes

- Pure Kotlin + platform Views; no Jetpack Compose.
- `WindowManager.maximumWindowMetrics` (WindowMetrics API) drives all bounds
  math; the overlay re-snaps itself on configuration and orientation changes.
- Window flags: `TYPE_APPLICATION_OVERLAY | FLAG_NOT_FOCUSABLE |
  FLAG_LAYOUT_IN_SCREEN`.
- minSdk 30, targetSdk/compileSdk 35, AGP 8.7.3, Kotlin 2.0.21, Gradle 8.10.2.

### Custom event label colors

`EventLabelClient` talks to the deployed Apps Script web app that manages
custom event labels:

- **GET** `<execUrl>?calendarId=<id>` returns `eventLabels`
  (`id` + `backgroundColor`); the client builds a hex -> label-id map, caches
  it in memory and persists the raw payload so a later sync can survive a
  network failure.
- **POST** `<execUrl>` with `{calendarId, eventId, hex}` applies a color; when
  the hex already exists in the cached map, `{calendarId, eventId, labelId}`
  is sent instead.
- The HTTP layer follows the Apps Script 302/303 redirect chain on POST
  manually (`HttpURLConnection` does not follow POST redirects; 302/303 are
  converted to GET, matching what the content-serving endpoint expects) and
  detects HTML responses - Google sign-in pages and 401/403 are logged as
  auth errors, never parsed as results.
- **Color precedence per event**: custom label color > official `colorId`
  palette > calendar `backgroundColor` > DayFloat keyword/hash fallback. A
  label is attached to an event either explicitly in the web-app payload
  (`eventId`/`eventIds`) or via the event's `extendedProperties`
  (`labelId` / `eventLabelId` / `flotLabelId` keys, private or shared scope).
- **Fail-safe**: every label failure only logs a warning (tag `DayFloat`);
  the sync flow, offline cache and standard colors are completely unaffected.
  `applyEventLabel()` also never throws - it returns `false` on failure.

**Sandbox-first verification** (before pointing anything at the main
calendar): `EventLabelClient` ships with the sandbox calendar id, test event
`k2earl8kf9lp498glajt0dve14` and label `#1e293b` /
`8667d149-e0f4-44e0-931a-dd6c45c1af7a` as constants. During each sync,
`debugProbeSandbox()` logs the sandbox label map to logcat. Call
`EventLabelClient.selfTestAgainstSandbox(context)` (e.g. from a debugger or a
debug-only button) to run the full GET + POST verification.

**Deployment requirement**: the web app must be deployed with
*Execute as: Me* and **Who has access: Anyone**. With a restricted setting,
every call lands on a Google sign-in page / HTTP 401; the client classifies
that as an auth error and keeps syncing with standard colors. Once verified
on the sandbox, flip `PROBE_SANDBOX_IN_SYNC` to `false` in
`EventLabelClient.kt`.
