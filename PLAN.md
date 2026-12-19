# MoonlightXR — plan and status

Fork of moonlight-android for the Android XR puck: Joey's two PC monitors as two panels
(one patched Sunshine, `outputName` per session), plus later a third panel for a local
Android app. The functional spec follows the status section; it was drafted and tested
2026-12-18 (demo app: `~/AndroidStudioProjects/XRPanelLaunchDemo`).

## Status (2026-12-18)

Built (branch `moonlightxr`, local only: no GitHub fork yet; it goes to `thejoeba` when
Joey says so). Not yet installed or run on the puck.

- **Core:** `StreamConfiguration.outputName` → `&outputName=` on `/launch` and `/resume`
  (`NvHTTP.launchApp`). `MediaCodecDecoderRenderer` takes a Context and can render into a
  plain `Surface` (`setRenderSurface`).
- **Stream processes:** `xr/StreamService.kt` runs one NvConnection + decoder per process
  (`LeftStreamService` in `:left`, `RightStreamService` in `:right`), driven over AIDL
  (`IStreamService`, callbacks in `IStreamCallback`). Left plays audio; right is silent.
- **XR scene:** `xr/XrStreamActivity.kt`, Full Space:
  - two `SurfaceEntity` quads (1.4 m wide, 16:9) on a "rig" entity, each movable
  - walking rig: follows head position; heading follows after >35° for 1.5 s
  - fixed mode; recenter via button or Ctrl+Alt+R
  - per-panel status label and auto-reconnect with backoff (2 s → 15 s); right panel
    starts once the left one is up (it resumes the app the left one launched)
  - control bar (the activity's main panel, follows the rig): Recenter, Mode, Right-click
    next, Reconnect, Displays… (outputs, resolution, fps, Mbps), PCs
- **Input:**
  - Hand rays: hover moves the PC cursor; pinch = click; pinch + move = drag; pinch held
    ~0.4 s = scroll (hand up/down)
  - Right click: arm it with "Right-click next" (gesture is a TODO)
  - Physical mouse: absolute position on whichever panel it points at; buttons pass
    through; wheel goes to the last hovered panel
  - Keyboard: all keys go to the left panel's session (Sunshine's input is shared, so
    the PC's own focus decides)
- **Launch:** picking an app in Moonlight's app list opens the XR scene (not `Game`). The
  next app start goes straight back to the last PC and app; "PCs" in the control bar
  opens the PC list.
- **Settings:** defaults DP-1 / DP-2, 2560x1440@60, 40 Mbps each, walking on. Stored in
  `xr_settings`.

Verified 2026-12-18 16:10 (headless test, puck asleep): two concurrent sessions against the
patched Sunshine (`sunshine-xr` user service on the Aurora, X11 capture, VA-API HEVC), one
on `DisplayPort-0` and one on `DisplayPort-1`, each decoded on the puck in its own process
at 59–60 fps. Sunshine used ~50% of one core. Debug builds can rerun it with
`am start -n com.thejoeba.moonlightxr.debug/com.limelight.PcView --ez headless_test true`.
`android.permission.HEAD_TRACKING` is the right permission (granted via `pm grant`).

Known: while the puck is asleep and locked, `SurfaceEntity.create` blocks the main thread
(the XR renderer isn't running), so the scene only comes up once the puck is awake.

Unverified, check on first run:
- `SurfaceEntity.getSurface()` valid right after create, and MediaCodec in the `:right`
  process can render into it
- Whether hit positions arrive in activity space (ray → pixel mapping in `toPixels`)
- Whether a physical mouse produces `InputEvent.Source.MOUSE` events on the panels, and
  whether the wheel reaches the activity

## TODO
1. **First on-device run** (ask before installing): the list above.
2. **Extra-app panel (P-3), for whichever app the user picks in settings, not Teams only.**
   Approach proven in the demo: a Shizuku shell helper finds the selected app's task
   (`getTasks`) and starts our scene activity into it (`am start --task <id>`) with a
   translucent, alpha-0, non-touchable window. The app's task becomes Full Space, its
   window is the main panel (native app, touch works), and our panels sit around it.
   Consequences for MoonlightXR: when an extra app is selected, the XR scene activity must
   live in that app's task (move the control bar into its own PanelEntity), and stream
   panels must be parented to `activitySpace`, never to the main panel.
   Typing into the hosted app: it can't get input focus (our activity is on top). An
   accessibility service that edits its text field works for appending (Joey saw typing
   reach Teams), but reading the field back failed: each key replaced the text. Fix later:
   keep our own buffer (started in `XRPanelLaunchDemo/TypingService.kt`, untested).
3. Right-click gesture (thumb–middle pinch from `androidx.xr.arcore.Hand`) and a Gestures
   preferences screen for remapping.
4. Anchored mode with persistent anchors (`Anchor.persist`/`load`).
5. Cross-panel ray drag (needs the Sunshine full-desktop mapping during a drag).
6. Stats overlay per panel; battery/thermal check with two decoders.
7. Release: rename the package away from `com.limelight` sources where needed, icons,
   Play listing (Shizuku setup flow for P-3).

---

## 1. Goal
A fork of moonlight-android for the Android XR puck (SXR2330P, Android 14) that shows
Joey's two PC monitors (DP-1 left, DP-2 right, 2560x1440 each) as two independent
panels from ONE Sunshine (fork `thejoeba/Sunshine`, branch `per-session-display`), plus a
third panel hosting a local Android app (Teams, mail, YouTube/music) "as a 3rd monitor".
Primary use: walking around with all screens in view.

## 2. Functional spec

### 2.1 Panels
- P-L, P-R: one stream each, 2560x1440 quads, placed independently (move/resize each
  on its own with the system grab handle).
- P-3: local Android app panel (see 2.7).
- Default layout: P-L and P-R side by side ahead, P-3 to one side. In walking mode the
  default leaves a clear gap straight ahead (panels shifted out to the sides and up a bit),
  with a panel-opacity setting. [default: Joey didn't answer]

### 2.2 Placement modes
- **Walking (default):** the whole layout ("rig") follows head *position* smoothly as Joey
  walks. Yaw follows lazily: if the head stays turned more than ~35° from the rig's
  center for ~1.5 s, the rig swings to the new heading. So turning the head shows all the
  panels, and turning the body 45/90° gets accommodated. Threshold and delay are
  settings. [default: Joey didn't answer]
- **Anchored:** each panel is pinned to the room with an ARCore persistent anchor
  (`Anchor.persist`/`load`) and comes back in place next launch. If the room isn't
  recognized, panels fall back to the default layout in front of him.
- **Recenter:** snaps the rig to the current heading at once. Triggers: a configurable
  hand gesture, a keyboard shortcut caught locally (e.g. Ctrl+Alt+R), and a small
  floating control orb (Recenter / Walking↔Anchored / Disconnect / Settings).
  [default: all three; Joey didn't answer]

### 2.3 Connect / launch
- Opening the app auto-connects to the last-used PC and app. P-L `/launch`es it, or
  `/resume`s if it is already running, with `outputName` = left display; P-R `/resume`s with
  `outputName` = right display.
- Pairing, the PC list and the app list live in a Settings screen (reusing moonlight's
  PcView/AppView).

### 2.4 Stream
- HEVC, low-latency decoder, 2560x1440 @ 60 fps, ~40 Mbps per panel (~80 Mbps total).
- Audio: from P-L's session only. P-R's session asks for no audio. (Decide later whether
  Teams audio should duck the PC audio.)

### 2.5 Input (both paths are v1 quality)
- **Physical keyboard + mouse:** all keys and relative mouse go through P-L's session.
  Sunshine's shared virtual mouse makes the cursor cross monitors like at the desk.
  When the cursor is on P-3, local Android input goes to the app instead (2.7).
- **Hand rays (absolute):** the hit point on a panel's quad becomes pixel coordinates and
  `sendMousePosition` on that panel's session.
  - Pinch = left click. Pinch and move right away = left-drag.
  - Pinch held still ~0.4 s = scroll mode (hand up/down scrolls, no button pressed).
    [drag/scroll split is a default; Joey didn't answer]
  - Right click = thumb–middle-finger pinch (custom gesture from `androidx.xr.arcore.Hand`
    joints).
  - Every mapping can be remapped in a Gestures preferences screen.
- **Cross-panel ray drag:** while dragging, the cursor holds at the edge until the ray
  enters the other stream panel, then continues there with the button still down. Needs
  the pending Sunshine change: full-desktop absolute mapping during a drag.

### 2.6 Reconnect
- Each panel reconnects on its own. The dropped panel shows its last frame dimmed with
  "Reconnecting…" and retries `/resume` with backoff, and the other keeps streaming.
  After ~30 s it offers Retry / Close.

### 2.7 Third panel: local Android app
**Tested 2026-12-18 with `~/AndroidStudioProjects/XRPanelLaunchDemo` on the puck:**
- `ActivityPanelEntity.startActivity` with our OWN activity: embedded in the panel (same
  task, embedded TaskFragment). Session reports `EMBED_ACTIVITY`.
- With Teams (fresh task) and Settings: the system does NOT embed them. Each opens as its
  own Home Space task, and our Full Space app drops to the background. Native embedding of
  other apps is ruled out, so option 1 below is dead.
- The puck's shell user holds ADD_TRUSTED_DISPLAY, CAPTURE_VIDEO_OUTPUT, INJECT_EVENTS
  and ADD_ALWAYS_UNLOCKED_DISPLAY (all granted). Shizuku 13.6 is installed and
  `shizuku_server` is running.
- **Shizuku virtual display, tested the same day: also blocked.** The helper works: a
  TRUSTED, shell-owned 1600x1000 display 7 renders into our PanelEntity's SurfaceView.
  But `am start --display 7` (Teams, Settings) lands on display 0. Android XR's
  `IXLaunchParamsModifier` picks display 0, and `am display move-stack <task> 7` fails with
  "can't reparent". Root cause: the puck doesn't declare
  `android.software.activities_on_secondary_displays`, so the system allows no activities
  on any secondary display. That's a read-only device feature; changing it needs root.
  So options 0 and 1 are dead, and `overlay_display_devices` would hit the same wall.
- **Shell-uid TaskFragmentOrganizer, tested the same day: embedding works, the target's
  task model is the blocker.** In the puck's `TaskFragment.isFullyTrustedEmbedding`, an
  organizer whose uid holds MANAGE_ACTIVITY_TASKS can embed any app; shell holds it. The XR
  path in `createTaskFragment` (`isEmbeddedInsideHostActivity`) has no caller-uid check. The
  demo's Shizuku helper registers `TaskFragmentOrganizer(executor, isSpatial=true)` as
  shell, creates the fragment in our activity with a token our app binds to an
  ActivityPanelEntity's node (`IXrWindowManager.setTaskFragmentNode`), and calls
  `startActivityInTaskFragment`. Teams' launcher activity WAS embedded in our task. But
  Teams' splash then starts its MainActivity with NEW_TASK|CLEAR_TASK (0x10008000), and
  YouTube Music's launcher is singleTask, so the real UI lands in its own task.
  `reparentActivityToTaskFragment` requires the same task ("The reparented activity is not
  in the same Task as the target TaskFragment"). Task affinity can't be borrowed either: it's
  keyed by uid. Shell lacks START_ANY_ACTIVITY, so it can't launch Teams' non-exported
  MainActivity directly.
- **Adopting Teams' activity into our fragment: blocked by design.** On the XR
  embedded-in-host path, `createEmbeddedTaskFragment` sets the fragment's organizer uid to
  the HOST activity's uid, not the caller's, so a shell organizer gains nothing. With
  HostActivity started inside Teams' task (`am start --task`), `reparentActivityToTaskFragment`
  fails with "The task fragment is not allowed to embed the given activity".
- **WORKS (first pixels, 14:31): transparent host on top of Teams in Teams' own task.** The
  shell helper (Shizuku) finds Teams' task via `getTasks()` and runs `am start --task <id>`
  with our exported HostActivity (Theme.Translucent, FLAG_NOT_TOUCHABLE|NOT_FOCUSABLE,
  FULL_SPACE_MANAGED). The whole Teams task switches to `full-space-managed`; Teams' window
  stays visible and drawn under our transparent one, so the task's main panel shows native
  Teams in Full Space. The glasses capture (`screencap -d <XREAL display id>`) showed it.
  Our session can add its own panels around it (the demo's log panel).
  Touch: first blocked by untrusted-touch occlusion ("Dropping untrusted touch event due to
  com.thejoeba.xrpaneldemo", our window alpha 1.0). With the host window's
  `attributes.alpha = 0f` (at most 0.8 is allowed through), Joey's pinches work in Teams
  (14:33).
  Keyboard: FAILS (Joey's BT keyboard works in Firefox, not in Teams; no on-screen keyboard
  either). Input focus follows the top resumed activity, which is our HostActivity (focused
  window = our own embedded panel or SystemUI's launcher). Tapping Teams doesn't move focus.
  Teams can only get focus by being top of the task, and the only ways to put it on top that
  we know of (its launcher, which runs NEW_TASK|CLEAR_TASK) would wipe our activity.
  Candidate fixes: an accessibility service typing into Teams (ACTION_SET_TEXT /
  ACTION_IME_ENTER; enable via shell settings; Play needs an accessibility declaration);
  a Teams entry point (notification or deep link) that brings MainActivity to the front without
  CLEAR_TASK; or testing whether Full Space and our scene survive with Teams on top.
  Teams-on-top precheck (own activities): with another activity on top in a Full Space task,
  the task stays full-space-managed, the top activity becomes the main panel, and keyboard
  focus moves to it. The covered host gets onPause+onStop; whether its own side panels stay
  visible while stopped: NO. Joey saw the host's panel vanish once an opaque activity
  covered it (14:52). So Teams on top would hide our scene: the Teams-on-top route is dead.
  Also learned: a panel parented to a host whose window alpha is 0 is not visible; parent
  side panels to activitySpace. All Teams entry points go through SplashActivity (icon,
  msteams:// and https deep links, tel:), so there's no other way in anyway.
  Remaining keyboard route: accessibility typing (ACTION_SET_TEXT / ACTION_IME_ENTER).
  Other open questions (our
  NOT_FOCUSABLE window may leave keys with no target), Teams running paused under the
  resumed HostActivity, and Teams' own CLEAR_TASK relaunch wiping our activity.
- **What's left otherwise:** (a) the WebView panel (option 3) inside our Full Space rig, or (b) a
  Home Space architecture: MoonlightXR's two streams as two system windows (an activity
  per stream, each its own task and process), next to native Teams as a third system
  window. (b) gives native Teams but drops the custom walking rig; the system places the
  windows and handles recenter. While our app is in Full Space, other apps' windows are
  hidden (seen in the test), so there's no mixing.

Joey's real case is a local Teams. He has run Teams on an `overlay_display_devices`
display before. That display is public and trusted, so apps may launch onto it, but the
system draws it into its own overlay window and we can't route its pixels into a panel.
Options, best first:
0. **Trusted virtual display via a shell-uid helper (scrcpy `--new-display` style):** a
   small helper running as the `shell` user (started through Shizuku, which uses the puck's
   wireless debugging, or `adb shell app_process`) creates a TRUSTED|PUBLIC VirtualDisplay
   whose Surface is P-3's SurfaceEntity Surface, passed over binder. It then launches Teams
   with `setLaunchDisplayId` and injects ray/pinch/keyboard input with that displayId.
   This is native Teams, rendered in our panel, following the rig. Costs: Shizuku (or adb)
   must be running after each reboot. To verify on device: shell holds ADD_TRUSTED_DISPLAY
   and INJECT_EVENTS, and Teams runs happily on a secondary display (it did on the
   overlay display).
1. **`ActivityPanelEntity.startActivity(<Teams launch intent>)`** puts the other app's
   activity into our own panel, so it follows the rig like P-L/P-R. Unknown whether
   Android XR allows another app's (other-UID) activity there; it may be limited to our
   own activities. First thing to test on the device.
2. **Home Space hybrid:** if (1) is blocked, Teams runs as a normal system window next to
   our app. That only works if MoonlightXR runs in Home Space, which loses our custom
   panels and walking rig (the system's own recenter applies). A big trade-off; not
   recommended unless (1) and (3) both fail.
3. **In-app WebView panel:** Teams web / Outlook web / YouTube / YouTube Music in a
   WebView `PanelEntity`. Our own process, so it always works and follows the rig.
   WebRTC calls with mic need WebView permission plumbing (camera is moot on the puck).
   It's a web app, not the native one.
- Ruled out without the shell helper: a VirtualDisplay that the app creates itself is
  untrusted, so it only accepts activities marked allowEmbedded (Teams isn't).
  `ADD_TRUSTED_DISPLAY` is not grantable to a normal app, which is why option 0 needs
  the shell user.
- P-3 input: rays and pinch go through as normal Android touch. When the physical
  keyboard is focused on P-3, keys go to it and not to the PC.

## 3. Architecture (verified against SceneCore 1.0.0 / moonlight-android master)
- **One XR activity** (Full Space) owns the scene: SurfaceEntity quads for P-L/P-R
  (`SurfaceEntity.getSurface()`), P-3, the control orb, the rig math (head pose from
  `ArDevice` state), anchors, gestures (`InteractableComponent` hit info + `Hand` joints).
- **Two stream services** in separate processes (`:left`, `:right`), because
  moonlight-common-c keeps connection state in process globals. The activity passes each
  service its `Surface` over AIDL (Surface is Parcelable). The service runs
  `NvConnection` + `MediaCodecDecoderRenderer`, which only needs `renderTarget.getSurface()`,
  so the SurfaceHolder becomes a small Surface wrapper. Input goes over oneway binder calls
  (mouse pos/button/scroll, keys). Status and errors come back through a callback interface.
- This avoids the untested "ActivityPanelEntity hosting another process's activity"
  question for the streams. That question still applies to P-3 (2.7).
- NvHTTP: add `&outputName=` to `/launch` and `/resume`. Each process uses the same paired
  client cert/uniqueid.
- Sunshine dependencies: (a) per-session `outputName` (in progress), (b) per-session
  `mode=` respected, (c) full-desktop absolute mapping during a drag (pending Joey's yes),
  (d) a second session from the same client that sends no audio.

## 4. Implementation plan (milestones)
0. Fork moonlight-android to `thejoeba/MoonlightXR` (on Joey's say-so), Gradle update,
   add Jetpack XR deps (scenecore/arcore 1.0.0, compose 1.0.0-rc01 as in SuperZoomXR).
1. **Spike (on device, ask first):** (a) the SurfaceEntity Surface passed to a `:right`
   process decodes fine; (b) `ActivityPanelEntity.startActivity` with Teams' intent.
   The results decide 2.7.
2. Stream service: refactor Game.java's connection/decoder/input core into
   `StreamService` (no UI), AIDL interface, NvHTTP `outputName`.
3. XR activity: two SurfaceEntity panels, auto-connect flow, per-panel status/reconnect.
4. Input: physical kb/mouse → P-L session; rays → per-panel absolute; gesture engine +
   preferences; cross-panel drag (after the Sunshine change).
5. Placement: walking rig with lazy yaw, recenter (gesture/shortcut/orb), anchored mode
   with persisted anchors.
6. P-3 per the spike result (ActivityPanelEntity or WebView).
7. Settings: PC/app/pairing (reuse), stream, gestures, walking thresholds, opacity.
8. Polish: battery/thermal check with two decoders, stats overlay per panel.

## 5. Open questions for Joey
- Walking follow defaults (35° / 1.5 s lazy follow), recenter triggers, clear center
  path, drag-vs-scroll split: all set to the recommended defaults above. OK?
- P-3: if native Teams can't be embedded, is Teams web in a panel acceptable, or is
  native Teams a hard requirement (then Home Space hybrid)?
- Should Teams audio/calls duck or mute the PC stream's audio?

## Controls (2026-12-18, untested in the headset)

- **Bar** under the screens: Menu, Recenter, Keyboard, pointer mode, Right-click, status, ✕ exit.
- **Menu** (opens above the bar, two columns):
  - View: recenter, reset layout, swap displays, follow mode, distance, size, curve, height
  - Input: pointer mode, trackpad speed, hold time
  - Keyboard: show keyboard, Esc, Tab, Alt+Tab, Super, Ctrl+Alt+Del, Copy, Paste, Alt+F4
  - Stream: audio, displays & quality, reconnect, switch PC
  - A gesture cheat sheet and Exit.
- **Pointer modes:**
  - Mouse: pinch+move drags, hold still scrolls
  - Touch: pinch+move scrolls naturally, hold still drags
  - Trackpad: relative cursor; hold still drags
- **Move handle** above the screens: drag to move both, tap twice to recenter.
- **Recenter gesture:** pinch with both hands and hold 0.7 s (hand tracking).
- **Keyboard:** the system keyboard types through `KeyCaptureView`. Text goes to the host as UTF-8 and edits become backspaces, so nothing is buffered on the puck. Physical keys go through as before.
- **Shortcuts:** Ctrl+Alt+R recenter, Ctrl+Alt+M menu.
