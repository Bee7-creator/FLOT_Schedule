# DayFloat — Agent Handoff

Read this file first before making any changes. It is the single source
of truth for project context across sessions and agents.

## Agents

- Agent on record: **Bee** (all prior context and prior work in this
  repo came from Bee; the v2 label/snapshot/UI work below is Bee's
  too).
- The user is **Rajvir** — when Rajvir introduces a new agent, reference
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
- **Offline snapshot (v2)**: the last-known-good events (including
  labelId, colorId and the resolved hex) plus the label map and a
  syncedAt timestamp persist on every successful sync; a failed
  network/auth run never wipes the snapshot (`anyCalendarFetched`
  guard); the overlay renders the cached snapshot immediately on open
  (cache-first, today-only occurrences) and updates in place; the
  settings "Refresh now" keeps its offline-fallback toast.
- **Apps Script /exec sandbox & main sync**: the sandbox-first
  "Test label color (sandbox)" self-test button passes (GET probe +
  apply by UUID and by hex); regular label sync targets the
  selected/main calendars only (`PROBE_SANDBOX_IN_SYNC = false`), never
  the sandbox. The self-test lives in a de-emphasized Debug card at the
  bottom of the settings screen.
- **Data sources**: Google Calendar (OAuth PKCE read-only) live ->
  snapshot -> device CalendarProvider fallback; 60 s poll +
  ContentObserver (800 ms debounce) + day/timezone broadcasts.
- **Overlay UX**: MINI/BUBBLE/TUCKED states; 1:1 drag tracking; per-axis
  edge-rail docking with configurable dock margin and snap zone
  (0 = free placement); smooth collapse morph into the bubble
  (interpolated bounds + alpha, no teleport); horizontal-level lock on
  collapse (snaps to the nearest left/right rail only when snap zone
  > 0, never forced 4-quadrant corner snapping); top clamp keeps the
  bubble below the status/timer clearance; configurable auto-duck
  (Off/3s/5s/10s) with halfway tuck + fade and restore on touch/drag;
  IME minimal-shift avoidance.
- **Settings screen (v2 UI, versionName 2.0.0 / versionCode 2)**:
  full-width elevated expandable Permissions card with a compact
  "n/3 granted" status pill, trailing chevron and a smooth fade;
  layered `surface_elevated` surfaces over the deeper background;
  tonal pill buttons for Choose calendars / Refresh now.

## Remaining checks

- On-device (Rajvir's Lenovo Idea Tab Pro): collapse morph feel,
  auto-duck timings (Off/3s/5s/10s) and the top clamp in portrait +
  landscape; upcoming-block colors — with the new fallback logging, a
  labeled block that still renders wrong shows a warn-level
  `label color fallback` line carrying its eventId/calendarId/eventLabelId;
  cache-first render when opening the overlay offline.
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
