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
- **Tucked edge tab** - after 3 seconds of inactivity (or when pushed against
  the edge) the bubble tucks halfway off-screen at 55% opacity. Tap it or pull
  it inward to bring the timeline back.
- **4-corner snapping** - drag the card anywhere; on release it snaps to the
  nearest of the four screen corners with safe status/navigation-bar margins.
- **Live now-line** - crisp white horizontal line with a dot on the left,
  updated every 60 seconds, plus the remaining-minutes text for the running
  event.
- Accurate recurring events via `CalendarContract.Instances`.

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
| `Prefs.kt` | `SharedPreferences` (size, auto-tuck, last corner) |

## Tech notes

- Pure Kotlin + platform Views; no Jetpack Compose.
- `WindowManager.maximumWindowMetrics` (WindowMetrics API) drives all bounds
  math; the overlay re-snaps itself on configuration and orientation changes.
- Window flags: `TYPE_APPLICATION_OVERLAY | FLAG_NOT_FOCUSABLE |
  FLAG_LAYOUT_IN_SCREEN`.
- minSdk 30, targetSdk/compileSdk 35, AGP 8.7.3, Kotlin 2.0.21, Gradle 8.10.2.
