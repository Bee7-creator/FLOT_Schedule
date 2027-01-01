# DayFloat — Agent Handoff

Read this file first before making any changes. It is the single source
of truth for project context across sessions and agents.

## Agents

- Agent on record: **AZZ** (took over from **bee2** on 2027-01-01).
- **bee2** owned the v2.1.2 -> v2.1.4 line (hour rail, flush bezel
  clamping, dock-margin wiring, HTTP-400 gate, the Expressive settings
  polish in PR #19 and the workflow-guard analysis) and wrote the
  handoff discipline this file follows. **Bee** owns all pre-2026-12-30
  work (the entire v2 / v2.1 / v2.1.1 line and the original overlay
  engine). v2.1.5 below is AZZ's first change to this repo and re-uses
  both predecessors' patterns without reworking them.
- The user is **Moz** — when Moz introduces a new agent, reference
  the prior agent (AZZ, or bee2 for pre-2027-01-01 work, or Bee for
  pre-2026-12-30 work) by name.
- Read this file plus the recent merged PRs before touching anything;
  keep every change minimal and targeted.

## What is working (verified)

- **Custom event-label colours end-to-end**: Google Calendar
  `events.list` with `eventLabelVersion=1` on every calendar/page across
  the full day window; colour chain label -> top-level `eventLabelId` ->
  extendedProperties -> `colorId` (palette 1–11) -> calendar
  backgroundColor -> keyword/hash fallback. Label-id map keys and every
  lookup are normalized (trimmed + lowercased) so upcoming/recurring
  blocks resolve the same colors as the active block; any block falling
  back logs eventId / calendarId / eventLabelId (tag `DayFloat`; a
  non-blank eventLabelId that still misses is warn-level).
- **Offline snapshot (v2.1.1, offline-video root cause fixed)**: the
  snapshot (events + eventLabelId + colorId + resolved hex + description
  + label map + syncedAt) is only overwritten by a run in which at least
  one calendar was actually fetched; a failed, logged-out, auth-pending
  or 0-reachable-calendar run NEVER wipes it (fetchTodayEvents throws on
  the zero-reachable path). Cache-first render on floating-window open
  and prefs/auth re-check works regardless of connection state; while
  cached data is on screen the header shows the cue SPLIT around the
  centered drag handle — "Offline" on the left, the cached HH:mm on the
  right, zero overlap (v2.1.2); cleared when live data arrives; the
  settings "Refresh now" keeps its offline-fallback toast.
- **Hour rail (v2.1.2)**: slim low-contrast left gutter with compact
  bold 9sp 12-hour numerals (1..12) right-aligned just above each hour
  gridline plus a tiny gutter tick; gutter width is user-configurable
  via the new "Hour rail width (0 = hidden)" slider (0–32 dp, default
  14, tightened from 22): 0 hides the rail (blocks back to 8 dp
  padding), below 12 dp draws ticks only, 12+ draws numerals too —
  narrower values give event blocks more width. Pure Canvas,
  paint-only, no layout cost.
- **Flush bezel clamping (v2.1.2)**: the card and bubble may sit flush
  against the left, right and bottom physical screen edges (the old
  2 dp edgeSnap floor and the bottom navigation-bar margin are removed);
  only the top keeps the status/notification-bar clearance. "Edge dock
  margin" is wired consistently everywhere: card dock targets X/Y, the
  bubble's collapse + release snap offsets (previously hardcoded 6 dp),
  and dockMarginY at the bottom (previously a hard max(10dp, nav+6dp)
  floor) — 0 = flush against the bezel everywhere.
- **Apps Script /exec sandbox & main sync**: the sandbox-first
  "Test label color (sandbox)" self-test button passes (GET probe +
  apply by UUID and by hex); regular label sync targets the
  selected/main calendars only (`PROBE_SANDBOX_IN_SYNC = false`), never
  the sandbox. The self-test lives in a de-emphasized Debug card at the
  bottom of the settings screen.
- **Data sources**: Google Calendar (OAuth PKCE read-only) live ->
  snapshot -> device CalendarProvider fallback; 60 s poll +
  ContentObserver (800 ms debounce) + day/timezone broadcasts.
- **Overlay UX (v2.1 transition work)**: MINI/BUBBLE/TUCKED states map
  to the reusable window / collapsed / docked model; every morph runs
  through one `TransitionConfig` (300 ms morph, 250 ms tuck, 180 ms
  alpha, 0.55 docked peek) and is compositor-only (bounds + alpha,
  no layout thrashing, no full fade-out); 1:1 drag tracking; per-axis
  edge-rail docking with configurable dock margin and snap zone
  (0 = free placement); collapse morph locks Y to the tap level and
  slides horizontally straight to the edge rail — no 4-quadrant corner
  snap; the per-minute bars tick pauses only on screen off.
- **Event detail mini-window**: a single tap on a timeline block
  (touch-slop distinguished from scroll/drag) opens a compact second
  overlay window (programmatic `EventDetailCard`: color badge, full
  title, h:mm a time range, description when present); dismissed by
  tap-outside (FLAG_WATCH_OUTSIDE_TOUCH), the close button, any main-
  window touch or a state change. `DayEvent.description` is optional
  (defaulted) and flows from Instances/Events fallback and
  events.list, and persists in the offline snapshot.
- **Auto-pop-up near block end**: prefs threshold (Off/3s/5s/10s/1m/2m)
  + expand duration (3s/5s/10s/1m/2m) with spinners in the Auto-duck
  card; a 1 s probe expands the bubble when the active block is within
  the threshold (once per occurrence key title|begin, never while the
  card is already expanded or a drag is live), holds it for the
  duration, then returns to the bubble; tap/drag/scroll/pin-toggle
  cancels only the pending auto-collapse.
- **Settings screen (v2.1 UI, versionName 2.1.0 / versionCode 3)**:
  full-width elevated expandable Permissions card with a compact
  "n/3 granted" status pill, animated rotating chevron, tonal header
  shift to `surface_elevated_active` when expanded, left-accent
  indented child rows, layered `surface_elevated` surfaces, tonal pill
  buttons for Choose calendars / Refresh now.
- **Settings UI Expressive polish (v2.1.4, bee2, PR #19)**: Material 3
  Expressive refinements adapted from the aShellYou reference (visual
  patterns only — no source copied, no dependencies added):
  stepped surface-container layering (permission child rows moved to
  the darker `surface_dark` tone so grouped rows read as a layer below
  the `surface_elevated` section cards, expanded header stays on
  `surface_elevated_active`); harmonized corner radii (all section
  cards 20 dp, nested child rows 14 dp, status pill fully rounded);
  stroke-free tonal pills everywhere (the 5 in-row
  `OutlinedButton`s — Overlay/Calendar/Notifications settings,
  Refresh calendars, Google connect — swapped to `TonalButton`,
  matching the existing full-width Choose calendars / Refresh now
  pills); the permissions status pill lost its 1 dp outline stroke and
  now carries its state in color (new `permissions_pill_bg_granted`
  drawable — status_ok green at low alpha — plus status_ok text when
  all 3 permissions are granted, swapped in
  `MainActivity.refreshPermissionsPill`); the expanded permission rows
  are inset symmetrically (`paddingEnd` added to the container) for
  the softly-grouped accordion look. Chevron animation, tonal header
  shift, fade timing and every behavior (offline snapshot, hour rail,
  bezel clamping, dock margin, TransitionConfig, HTTP-400 gate) are
  untouched; versionName stays 2.1.0 / versionCode 3.
- **Scheduled sleep / auto-wake (v2.1.5, AZZ — code complete, PR open,
  pending merge + on-device checks)**: a daily background quiet-hours
  window that hides the floating timeline at the sleep time and restores
  it at the wake time. Storage: three SharedPreferences keys via [Prefs]
  — `enabled`, `sleepMinutesFromMidnight`, `wakeMinutesFromMidnight`
  (minutes-from-midnight 0..1439, defaults 23:30 / 06:30) — so window
  membership is a pure integer comparison and a cross-midnight window
  (sleep > wake, e.g. 23:30 -> 06:30) wraps around midnight; equal
  values are a zero-length window (never quiet).
  Settings UI: a new Expressive section card on the setup screen
  (stepped `surface_elevated` card, 20 dp radius, tonal pills) with a
  switch and Sleep/Wake rows opened as Material time pickers (device
  12/24 h format, stable 24 h HH:mm on the buttons). Every change calls
  `SleepWakeReceiver.scheduleAlarms` + `reconcileQuietHours`, so the
  state applies immediately (enabling the schedule inside the window
  sleeps the running overlay right away).
  Alarms: `SleepWakeReceiver` (new, manifest-registered, exported=false)
  arms two one-shot `RTC_WAKEUP` alarms — exact via
  `setExactAndAllowWhileIdle` when SCHEDULE_EXACT_ALARM is granted,
  gracefully degrading to a 10-minute `setWindow` when it is not
  (Android 14+ denies it by default; the settings card shows a small
  hint instead of an error). Both alarms re-arm after every fire and on
  BOOT_COMPLETED / TIME_SET / TIMEZONE_CHANGED, where a manual clock
  jump is also reconciled (moved into the window -> sleep, out -> wake).
  Sleep behavior: the receiver only ROUTES to the running
  [OverlayService] with a plain `startService` (the process holds a
  running FGS, so no background FGS start is ever attempted; if the
  service is not running the action is dropped) — the service's
  `enterQuietHours` reuses `teardown` to remove the overlay window and
  stop the 60 s poll, calendar observer, screen broadcasts, auto-duck,
  auto-pop-up timers and per-minute tick, while the specialUse FGS
  itself stays alive (idle, silent notification kept) so `exitQuietHours`
  can rebuild everything through `showOverlay` at the wake time. A
  sticky restart during quiet hours stays hidden (`isSleeping` guard in
  `onStartCommand` + `refreshEvents`).
  Also restored in this change: the missing root `</LinearLayout>` in
  `activity_main.xml` (the file was unparseable — `aapt` would have
  failed the build). Version bump deferred (versionName stays 2.1.0 /
  versionCode 3, same convention as the v2.1.3 HTTP-400 gate).
- **HTTP 400 gate for `eventLabelVersion` (v2.1.3, bee2, PR #18)**:
  if Google ever rejects `eventLabelVersion=1` with HTTP 400, the
  failing page is retried once without the parameter and every later
  events.list URL omits it for the rest of the process (warn log +
  the fetch summary names the disabled state) — one 400 can never
  kill the whole refresh, and the offline snapshot is safe either
  way. Version bump deferred (code-complete, versionName stays
  2.1.0 / versionCode 3) since this is a defensive no-op unless the
  400 actually occurs.
- **Workflow guard — DEFERRED, not in PR #18**: the prepared change
  adds a `concurrency` group to `build.yml`
  (`build-debug-apk-${{ github.ref }}`, `cancel-in-progress: true`) so
  a fresh push to main cancels the run it supersedes instead of
  stacking queued runs (dispatch runs on the same ref share the
  group). It is NOT part of this PR: the connector's OAuth token
  lacks the `Workflows` write permission, so writes under
  `.github/workflows/` return 403 "Resource not accessible by
  integration" and the whole push was rejected when the file was
  included. The ready-to-apply diff sits at
  `download/bee2-v2.1.3-changes/build.yml.diff` (verified against
  main `639eb87`); apply it in a follow-up commit. Facts verified
  meanwhile: no Pages workflow exists in this repo (build.yml is the
  only workflow, trigger-gated to main/master pushes +
  workflow_dispatch), so no Pages deploy can spam on push, and all
  action versions are already v4/Node-20 (no deprecation warnings).

## Remaining checks

- On-device (Moz's Lenovo Idea Tab Pro): header cue split at the
  narrowest card width (120 dp — "Offline"/time must not touch the
  grabber); hour-rail slider across 0/8/14/32 (rail hidden, ticks-only,
  numerals, wide gutter) at 20–100% opacity in both orientations; flush
  docking at 0 dock margin on all four rails and drag-to-bezel clamping
  (left/right/bottom flush, top keeps status clearance); bubble snap
  offset following the dock margin. Offline flow: open overlay offline
  (snapshot + cue, no "No events today" flip), "Refresh now" offline
  (cache toast, snapshot intact). Collapse morph feel, docked-peek
  opacity (0.55), detail mini-window placement, auto-pop-up timings;
  labeled blocks that still render wrong show a warn-level
  `label color fallback` line carrying eventId/calendarId/eventLabelId.
  New for the Expressive polish (PR #19): the settings screen at a
  glance — stepped child rows vs section cards, harmonized 20/14 dp
  radii, stroke-free tonal pills, and the green all-granted pill state.
- Quiet hours (v2.1.5) on the same device, four checks:
  (1) with the schedule enabled at 23:30/06:30 and the overlay running,
  the card is gone at 23:30 and back at 06:30 (logcat tag `DayFloat`:
  "Quiet hours: overlay hidden" / "Quiet hours ended");
  (2) cross-midnight window actually used (set 01:00/05:00, verify the
  same behavior within the same night);
  (3) exact-alarm degradation: with SCHEDULE_EXACT_ALARM not granted
  (Settings -> Apps -> DayFloat -> Alarms & reminders), the schedule
  still works via windowed alarms and the settings card shows the
  "may fire a few minutes late" hint;
  (4) reboot inside the quiet window with the schedule enabled: after
  BOOT_COMPLETED the alarms are re-armed (the overlay stays hidden
  until the wake time — the overlay itself never auto-starts on boot,
  same as before v2.1.5).
- Optional housekeeping resolved by bee2 (PR #18): the PR #2
  per-reason drop diagnostics counters already exist
  (`CalendarReader.DropStats`, logged every Events-fallback refresh)
  and every GitHub Actions step already runs a v4/Node-20 action —
  nothing left to bump.
- CI confirmation for PR #19: the `assembleDebug` Actions run on main
  after the merge is the build confirmation (PR branches get no check
  runs). Moz merges PR #19 with one click; the deferred `build.yml`
  concurrency guard remains the only workflow follow-up.

## Workflow rules (hard constraints)

- Edit files only via the GitHub API: `create_branch` ->
  `push_files`/`create_or_update_file` -> verify with `get_commit`
  stats -> `create_pull_request` -> `merge_pull_request`. Never clone
  or build locally.
- Never push files under `.github/workflows/` — the connector's OAuth
  token lacks the `Workflows` write permission and any push touching
  them is rejected wholesale with 403 (bee2, 2026-12-30). Leave
  workflow edits for Moz to apply manually.
- CI (`assembleDebug`) triggers only on pushes to main/master and
  workflow_dispatch; PR branches get no check runs, so confirm builds
  by landing changes on main and watching the Actions run.
- English only in code, comments, commits and docs.
