# DayFloat — Agent Handoff

Read this file first before making any changes. It is the single source
of truth for project context across sessions and agents.

## Agents

- Agent on record: **Bee** (all prior context and prior work in this
  repo came from Bee; the v2 label/snapshot/UI work below is Bee's
  too).
- The user is **Moz** — when Moz introduces a new agent, reference
  the prior agent (Bee) by name.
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
  or 0-reachable-calendar run NEVER wipes it. ROOT CAUSE of the offline
  "No events today" flip: `GoogleCalendarClient.fetchTodayEvents`
  returned an EMPTY LIST (instead of throwing) when no calendar was
  reachable, so the overlay rendered empty over valid cached data — it
  now throws IOException on that path and every caller falls back to the
  persisted snapshot. Cache-first render on floating-window open and
  prefs/auth re-check no longer requires an active connection
  (`isConnected` gate removed), and cached renders carry a subtle
  "Offline • cached HH:mm" cue in the header (cleared when live data
  arrives); the settings "Refresh now" keeps its offline-fallback toast.
- **Hour rail**: slim low-contrast left gutter in the floating card with
  compact bold 9sp 12-hour numerals (1..12) right-aligned just above
  each hour gridline plus a tiny gutter->gridline tick; numerals align
  with the block start/end geometry; blocks start at gutter+4dp. Pure
  Canvas, paint-only, no layout cost; no heavy border/box/clutter.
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
  (0 = free placement); collapse morph locks Y to the tap level
  (clamped below the status/timer clearance, above the nav bar) and
  slides horizontally straight to the edge rail — no 4-quadrant corner
  snap; the per-minute bars tick now pauses only on screen off
  (ACTION_SCREEN_OFF/ON) and never while the overlay is visible.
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

## Remaining checks

- On-device (Moz's Lenovo Idea Tab Pro): offline flow end-to-end —
  open the overlay offline (snapshot + "Offline • cached HH:mm" cue,
  no "No events today" flip), run "Refresh now" offline (cache toast,
  snapshot intact); hour-rail legibility at 20–100% opacity and in
  portrait/landscape (numerals must stay crisp inside the 22dp gutter);
  collapse morph feel with the new TransitionConfig timings, docked-
  peek opacity (0.55), event detail mini-window placement near screen
  edges, auto-pop-up timings; upcoming-block colors — a labeled block
  that still renders wrong shows a warn-level `label color fallback`
  line carrying its eventId/calendarId/eventLabelId.
- If Google returns HTTP 400 for `eventLabelVersion=1`, gate the
  parameter behind a follow-up.
- Optional housekeeping: PR #2 per-reason drop diagnostics counters;
  bump GitHub Actions to Node 20 action versions (warnings only).

## Workflow rules (hard constraints)

- Edit files only via the GitHub API: `create_branch` ->
  `push_files`/`create_or_update_file` -> verify with `get_commit`
  stats -> `create_pull_request` -> `merge_pull_request`. Never clone
  or build locally.
- CI (`assembleDebug`) triggers only on pushes to main/master and
  workflow_dispatch; PR branches get no check runs, so confirm builds
  by landing changes on main and watching the Actions run.
- English only in code, comments, commits and docs.
