package com.limelight.xr

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.Hand
import androidx.xr.arcore.HandJointType
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.HandTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.EntityMoveListener
import androidx.xr.scenecore.InputEvent
import androidx.xr.scenecore.InteractableComponent
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import com.limelight.computers.ComputerDatabaseManager
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.Game
import com.limelight.LimeLog
import com.limelight.PcView
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.input.KeyboardPacket
import com.limelight.nvstream.input.MouseButtonPacket
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full Space scene with one panel per host display. Each panel's stream runs in its own
 * process ([LeftStreamService], [RightStreamService]); this activity owns the panels' Surfaces,
 * the "rig" that carries them while walking, the control bar and options menu, and all input.
 */
open class XrStreamActivity : ComponentActivity() {

    /** The third-window app this instance is hosted in (on top of it, in its task), if any. */
    private val hostedApp: String? by lazy {
        if (this is XrHostedActivity) intent.getStringExtra(EXTRA_HOSTED_APP) else null
    }
    private val isHosted get() = hostedApp != null
    private lateinit var barPanel: PanelEntity
    private val shell by lazy { ShellHelper(this) { msg -> runOnUiThread { status(msg) } } }
    private var keysToApp = false
    private lateinit var keysChip: TextView
    private var refreshPanel: PanelEntity? = null
    private var refreshShown = false
    private var appPickerOpen = false


    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: Session
    private var sceneReady = false
    private lateinit var rig: Entity
    private lateinit var handle: PanelEntity
    private var gesturesPanel: PanelEntity? = null
    private var gesturesChip: TextView? = null
    private var appPxPerMeter = APP_PX_PER_METER
    private var appMovable: MovableComponent? = null
    private val attachAppMovable = Runnable {
        if (!isHosted) return@Runnable
        val window = session.scene.mainPanelEntity
        appMovable?.let { window.removeComponent(it) }
        val movable = MovableComponent.createCustomMovable(session, false, mainExecutor,
            object : EntityMoveListener {
                override fun onMoveUpdate(e: Entity, ray: Ray, pose: Pose, scale: Float) {
                    // Proposed pose is in activity space; keep it relative to the rig, upright
                    val local = currentRigPose().inverse.compose(pose)
                    settings.appPose = Pose(local.translation, yawQuat(yawOf(local)))
                    applyRig()
                }
            })
        appMovable = if (window.addComponent(movable)) movable else null
    }
    private lateinit var target: HostTarget

    // ---- Bitrate: full at home; away, it starts lower and steps with what the link carries ----

    private var lastPoorAt = 0L
    private var lastStepDownAt = 0L

    /** Away from home: the PC's address isn't a private one. */
    private fun isAway() = !isPrivate(target.host)

    private fun isPrivate(h: String) = h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("127.") ||
        Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(h) || h.startsWith("fd") || h.startsWith("fe80")

    private fun currentBitrateKbps() =
        if (isAway()) settings.awayBitrateKbps.coerceAtMost(settings.bitrateKbps) else settings.bitrateKbps

    /**
     * Moves the away bitrate one step down (-1) or up (+1) and reconnects both screens at it.
     * False if there's no step to take (at home, or already at the end).
     */
    private fun stepBitrate(direction: Int, why: String): Boolean {
        if (!isAway()) return false
        val now = currentBitrateKbps()
        val next = if (direction < 0) AWAY_STEPS.firstOrNull { it < now } else
            AWAY_STEPS.lastOrNull { it > now }?.takeIf { it <= settings.bitrateKbps }
        next ?: return false
        settings.awayBitrateKbps = next
        if (direction < 0) lastStepDownAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "bitrate ${now / 1000} -> ${next / 1000} Mbps: $why")
        status("Network: ${next / 1000} Mbps per screen")
        panels.filter { !it.off }.forEach { it.restartNow() }
        return true
    }

    /** Called every frame: steps down on a sustained poor connection, up after a long steady one. */
    private fun checkBitrate(now: Long) {
        val panels = panels.filter { !it.off }
        if (!isAway() || panels.isEmpty()) return
        if (panels.any { it.poorSince != 0L && now - it.poorSince > 4_000 }) {
            panels.forEach { it.poorSince = 0 }
            stepBitrate(-1, "connection poor")
            return
        }
        val steadySince = panels.maxOfOrNull { it.streamingSince } ?: 0L
        if (panels.all { it.streamingSince != 0L } && now - steadySince > 5 * 60_000 &&
            now - lastPoorAt > 5 * 60_000 && now - lastStepDownAt > 15 * 60_000
        ) {
            stepBitrate(+1, "steady for 5 minutes")
        }
    }
    private var hostCheckedAt = 0L
    private var checkingHost = false

    /**
     * Picks the first of the PC's addresses (the last one used, then Moonlight's local, manual and
     * remote ones) that answers on its HTTP port, so the same setup works at home and away.
     */
    private fun checkHost(then: () -> Unit) {
        checkingHost = true
        Thread({
            val candidates = LinkedHashSet<String>().apply {
                add(target.host)
                runCatching {
                    val db = ComputerDatabaseManager(this@XrStreamActivity)
                    try {
                        db.getComputerByName(target.pcName)?.let { pc ->
                            listOfNotNull(pc.localAddress, pc.manualAddress, pc.remoteAddress, pc.ipv6Address)
                                .forEach { add(it.address) }
                        }
                    } finally {
                        db.close()
                    }
                }
            }
            // Home addresses first: from inside the house the public one may answer through the
            // router (NAT loopback) while its video and control traffic don't make it back
            val ordered = candidates.sortedBy { if (isPrivate(it)) 0 else 1 }
            val found = ordered.firstOrNull { host ->
                runCatching {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, target.port), 1_500) }
                }.isSuccess
            }
            val displays = found?.let { fetchDisplays(it) }
            main.post {
                if (displays != null) applyHostDisplays(displays)
                checkingHost = false
                hostCheckedAt = SystemClock.elapsedRealtime()
                if (found != null && found != target.host) {
                    Log.i(TAG, "PC answers at $found (not ${target.host})")
                    target = target.copy(host = found)
                    target.save(this)
                } else if (found == null) {
                    Log.w(TAG, "PC not answering at any of $candidates")
                }
                then()
            }
        }, "check-host").start()
    }
    /**
     * Asks the PC which displays it can stream, over the paired HTTPS connection. Null when it
     * can't be asked (no answer); an empty list when its Sunshine doesn't list them.
     */
    private fun fetchDisplays(host: String): List<String>? = runCatching {
        val cert = target.serverCert?.let {
            java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(java.io.ByteArrayInputStream(it)) as java.security.cert.X509Certificate
        } ?: return null
        val http = com.limelight.nvstream.http.NvHTTP(
            com.limelight.nvstream.http.ComputerDetails.AddressTuple(host, target.port), target.httpsPort,
            target.uniqueId, cert, com.limelight.binding.PlatformBinding.getCryptoProvider(this))
        val info = http.getServerInfo(true)
        val parser = android.util.Xml.newPullParser().apply { setInput(java.io.StringReader(info)) }
        val names = mutableListOf<String>()
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "Display") {
                parser.nextText().trim().takeIf { it.isNotEmpty() }?.let { names += it }
            }
            event = parser.next()
        }
        Log.i(TAG, "PC displays: ${if (names.isEmpty()) "not listed (stock Sunshine)" else names.joinToString()}")
        names
    }.onFailure { Log.w(TAG, "couldn't ask the PC for its displays", it) }.getOrNull()

    /** Picks the displays to stream from what the PC lists, and one screen or two. */
    private fun applyHostDisplays(displays: List<String>) {
        val before = Triple(settings.hostDisplays, settings.leftOutput, settings.rightOutput)
        settings.hostDisplays = displays
        when {
            displays.size >= 2 -> {
                if (settings.leftOutput !in displays) settings.leftOutput = displays[0]
                if (settings.rightOutput !in displays || settings.rightOutput == settings.leftOutput) {
                    settings.rightOutput = displays.first { it != settings.leftOutput }
                }
            }
            displays.size == 1 -> settings.leftOutput = displays[0]
        }
        if (before == Triple(settings.hostDisplays, settings.leftOutput, settings.rightOutput)) return
        if (::screensChip.isInitialized) {
            screensChip.visibility = if (twoScreensAvailable()) View.VISIBLE else View.GONE
            screensChipSpacer?.visibility = screensChip.visibility
            screensChip.text = screensLabel()
        }
        // Streams already going on a display that's no longer picked start again on the new one
        if (before.second != settings.leftOutput) panels.firstOrNull()?.takeIf { it.startedOnce }?.restartNow()
        if (before.third != settings.rightOutput) panels.lastOrNull()?.takeIf { it.startedOnce }?.restartNow()
        applyScreens()
        if (menuOpen) rebuildMenu()
    }

    private lateinit var settings: XrSettings
    private val panels = mutableListOf<StreamPanel>()

    /** Two screens need a Sunshine that captures a display per session and lists them. */
    private fun twoScreensAvailable() = (settings.hostDisplays?.size ?: 0) >= 2

    // Control bar and menu, both in the activity's own main panel
    private lateinit var statusView: TextView
    private lateinit var pointerChip: TextView
    private lateinit var puckChip: TextView
    private lateinit var screensChip: TextView
    private var screensChipSpacer: View? = null
    private var puckChipSpacer: View? = null
    private lateinit var keyboardChip: TextView
    private lateinit var menuChip: TextView
    private lateinit var menuHolder: FrameLayout
    private var menuOpenedAt = 0L
    private var barPxPerMeter = 0f
    private lateinit var keyCapture: KeyCaptureView
    private var menuOpen = false
    private var keyboardShown = false

    // Rig placement, in activity space: base (from the head) composed with the user's own move
    private var walking = true
    private var headTracking = false
    private var handTracking = false
    private var basePos = Vector3(0f, 0f, 0f)
    private var followPos = Vector3(0f, 0f, 0f)
    private var following = false
    private var followingHeight = false
    private var heightOffSince = 0L
    private var headHeight: Float? = null  // smoothed, for following height changes
    private var baseYaw = 0f
    private var targetYaw = 0f
    private var turnedSince = 0L
    private var lastHeadPos: Vector3? = null
    private var walkVelocity = Vector3(0f, 0f, 0f)
    private var walkingSince = 0L
    private var rigInitialized = false
    private var userOffset = Pose()

    // Handle: a quick pinch-and-release twice recenters
    private var handleMoveStart = 0L
    private var handleMoved = false
    private var lastHandleTap = 0L

    // Two-hand pinch held still recenters
    private var bothPinchedLast = 0L
    private var bothPinchedSince = 0L
    private var bothPinchFired = false

    private var headless: HeadlessStreamTest? = null
    private var lastHoverPanel: StreamPanel? = null

    private val trackingPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { enableTracking() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = XrSettings(this)
        target = HostTarget.fromIntent(intent) ?: HostTarget.load(this) ?: run {
            startActivity(Intent(this, PcView::class.java).putExtra(EXTRA_NO_AUTOCONNECT, true))
            finish()
            return
        }
        target.save(this)
        walking = settings.walking

        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val root = buildRoot()
        if (isHosted) {
            // The app's window under us is the main panel: ours draws nothing and passes touch
            // through (at most 0.8 alpha, or untrusted-touch occlusion drops it); the bar
            // becomes a panel of its own. It stays focusable: we're the focused app, and a key
            // with no focused window to go to freezes input for us (an ANR)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            // One pixel, not the app's whole window: covering it, accessibility counts the app's
            // window as hidden and leaves it out, so its taps, text boxes and buttons never reach
            // the typing service. At the bottom middle, as the keyboard opens next to it
            window.setLayout(1, 1)
            window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            // Focus coming back here (after each letter typed into the app) mustn't close the keyboard
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED)
            // Not 0: a window at alpha 0 counts as not visible, so it can't take focus and a key
            // then waits on it until the app is declared frozen. It draws nothing either way
            window.attributes = window.attributes.apply { alpha = 0.01f }
            // The keyboard opens for a view in the focused window, which is this one: the key
            // capture lives here rather than in the toolbar's panel
            (keyCapture.parent as? ViewGroup)?.removeView(keyCapture)
            setContentView(FrameLayout(this).apply { addView(keyCapture, FrameLayout.LayoutParams(1, 1)) })
        } else {
            setContentView(root)
            if (handOffToThirdWindow()) return
        }

        Log.i(TAG, "target ${target.pcName} ${target.host} app ${target.appName} (${target.appId})")
        if (com.limelight.BuildConfig.DEBUG && intent.getBooleanExtra("headless_test", false)) {
            headless = HeadlessStreamTest(this, target, settings).also { it.start() }
            return
        }
        val result = Session.create(this)
        if (result !is SessionCreateSuccess) {
            status("XR session failed: $result")
            return
        }
        session = result.session
        try {
            session.scene.requestFullSpaceMode()
            rig = Entity.create(session, "rig", Pose(), session.scene.activitySpace)
            // Hidden until the system has finished moving the origin at startup: placed before
            // that, the screens show up at your face and then jump out
            hideRigUntilSettled()
            barPanel = if (isHosted) {
                PanelEntity.create(session, root, IntSize2d(BAR_WIDTH, BAR_HEIGHT), "controls", Pose(),
                    session.scene.activitySpace)
            } else {
                session.scene.mainPanelEntity
            }
            barPanel.sizeInPixels = IntSize2d(BAR_WIDTH, BAR_HEIGHT)
            if (barPanel.size.width > 0f) barPxPerMeter = barPanel.sizeInPixels.width / barPanel.size.width
            if (isHosted) setUpAppWindow()
            panels += StreamPanel("Left", LeftStreamService::class.java, -1)
            panels += StreamPanel("Right", RightStreamService::class.java, 1)
            handle = createHandle()
            gesturesPanel = createGesturesPanel()
            if (isHosted) refreshPanel = createRefreshPanel()
            keysPanel = createKeysPanel()
            // A system recenter moves the origin everything is placed in: place it all again
            session.scene.activitySpace.addOriginChangedListener(mainExecutor) {
                val was = lastHeadPos
                val now = headPose()?.translation
                Log.i(TAG, "activity space origin changed: head was $was now $now")
                // The app opening one of its screens reports this too, with nothing moved: realigning
                // then would swing the screens to wherever you happen to look
                val jumped = was == null || now == null || (now - was).length > ORIGIN_JUMP
                if (rigInitialized && jumped && !placeFromCarried("refreshed, then the origin moved")) {
                    realign("the system moved the origin (system recenter)")
                }
                if (rigHidden) {
                    main.removeCallbacks(showRig)
                    main.postDelayed(showRig, RIG_SETTLE_MS)
                }
            }
            sceneReady = true
            layoutPanels()
        } catch (t: Throwable) {
            Log.e(TAG, "scene setup failed", t)
            status("Scene setup failed: $t")
            return
        }
        panels.forEach { it.bind() }
        applyScreens()
        watchTouchpad()
        rikka.shizuku.Shizuku.addBinderReceivedListener(shizukuUp)
        rikka.shizuku.Shizuku.addBinderDeadListener(shizukuDown)

        val missing = listOf(HEAD_TRACKING, HAND_TRACKING)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) enableTracking() else trackingPermissions.launch(missing.toTypedArray())

        // On the display's frame clock, so the screens move in even steps
        var lastFrame = 0L
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (isDestroyed || isFinishing) return
                val dt = if (lastFrame == 0L) 0.016f else ((frameTimeNanos - lastFrame) / 1e9f).coerceIn(0f, 0.1f)
                lastFrame = frameTimeNanos
                val now = SystemClock.elapsedRealtime()
                updateRig(dt, now)
                checkHands(now)
                checkBitrate(now)
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private var stoppedAt = 0L

    override fun onStart() {
        super.onStart()
        // Covered by one of the app's screens, the system may have put the app's window (and
        // our panels) somewhere else meanwhile: put everything back where it belongs
        if (sceneReady) {
            for (delayMs in longArrayOf(0, 250, 1000)) main.postDelayed({ layoutPanels(); applyRig() }, delayMs)
        }
    }

    private var resumedNow = false

    override fun onResume() {
        super.onResume()
        resumedNow = true
        if (sceneReady) watchTouchpad()
        if (stoppedAt != 0L) {
            Log.i(TAG, "back on top ${SystemClock.elapsedRealtime() - stoppedAt} ms after pause")
            stoppedAt = 0L
            // One of the app's screens is under us now: when it closes, offer a refresh
            if (isHosted) setRefreshShown(false)
            if (isHosted && !watchingCover) {
                watchingCover = true
                main.postDelayed(::watchCover, COVER_POLL_MS)
            }
            if (sceneReady) for (delayMs in longArrayOf(0, 250, 1000)) main.postDelayed({ layoutPanels(); applyRig() }, delayMs)
        }
    }

    override fun onPause() {
        super.onPause()
        resumedNow = false
        // One of the app's own screens opening on top of us pauses us at once (stop comes over
        // a second later): go back on top now. The helper skips this if another task took
        // the front, e.g. going home. The new screen may not be on top yet, so try a few times.
        if (isHosted && !isFinishing) {
            stoppedAt = SystemClock.elapsedRealtime()
            for (delayMs in longArrayOf(0, 120, 300, 600)) {
                main.postDelayed({
                    if (!resumedNow && !isFinishing) shell.withService { s -> Log.i(TAG, s.rehost(taskId, hostedComponent())) }
                }, delayMs)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (isHosted && !isFinishing && !resumedNow) {
            shell.withService { s -> Log.i(TAG, s.rehost(taskId, hostedComponent())) }
        }
    }

    override fun onDestroy() {
        rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuUp)
        rikka.shizuku.Shizuku.removeBinderDeadListener(shizukuDown)
        if (isHosted) {
            if (AppTypingService.hostedPackage == hostedApp) AppTypingService.hostedPackage = null
            AppTypingService.keySink = null
            AppTypingService.onAppTouched = null
        }
        // The reader is shared: the launcher copy closing after handing over to the hosted copy
        // mustn't stop the hosted copy's reader
        if (touchpadOwner === this) {
            touchpadOwner = null
            if (ShellHelper.available()) shell.withService { it.stopTouchpad() }
        }
        shell.release()
        headless?.stop()
        main.removeCallbacksAndMessages(null)
        panels.forEach { it.release() }
        super.onDestroy()
        // Outlives this activity: its own helper connection goes with it
        hostNext?.invoke()
        hostNext = null
    }

    // ---- Refresh: when the third-window app stops responding under us ----

    private var watchingCover = false
    private var coverDepth = 0

    /**
     * While one of the app's own screens (a player, say) is open under us, checks for it to
     * close; then offers a refresh above the app, so its main screen can get what that screen
     * sent back. Not by itself: most screens closing (a chat, a room) need none, and a refresh
     * blinks the window and reconnects the PC screens.
     */
    private fun watchCover() {
        if (isDestroyed || isFinishing) return
        val id = taskId
        shell.withService { s ->
            val depth = s.taskActivities(id).size
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (depth > coverDepth) coverDepth = depth
                when {
                    depth in 1 until coverDepth && depth <= 2 -> {
                        watchingCover = false
                        coverDepth = 0
                        setRefreshShown(true)
                    }
                    depth in 1 until coverDepth -> {
                        coverDepth = depth
                        main.postDelayed(::watchCover, COVER_POLL_MS)
                    }
                    depth <= 2 && coverDepth <= 2 -> {
                        watchingCover = false
                        coverDepth = 0
                    }
                    else -> main.postDelayed(::watchCover, COVER_POLL_MS)
                }
            }
        }
    }

    /**
     * Lets the app's main screen resume. It's never the resumed one while we're on top, and
     * some apps ignore what's asked until it is: after a player closes, a file manager may not
     * open another. We step off the top (bringing its screen forward instead clears us out of
     * the task, ending Full Space), and a moment later the shell helper puts a new host back
     * over it, with the screens and the window where they were.
     */
    private fun wakeApp() {
        val app = hostedApp ?: return
        Log.i(TAG, "refresh: letting $app resume, then back on top")
        carryRig()
        refreshing = true
        keepStreams()
        val host = hostedComponent()
        val id = taskId
        // The next host starts the streams again anyway. Stopped first, as a decoder still
        // drawing into this host's Surface once it's gone crashes its stream process
        val services = panels.mapNotNull { it.service }
        Thread {
            services.forEach { runCatching { it.stopNow() } }
            runOnUiThread {
                // The next host starts once this one is gone (onDestroy): its XR scene tearing
                // down while the next one's is up in the same process crashes the runtime
                hostNext = { keeper(applicationContext).withService { s ->
                    Thread.sleep(WAKE_MS)
                    Log.i(TAG, "back over $app: " + s.hostAgain(id, app, host))
                } }
                panels.forEach { it.release() }
                disposeScene()
                finish()
            }
        }.start()
    }

    /**
     * Removes our panels and screens while Full Space is still up. Hosted, stepping off the app
     * ends Full Space at once, and the screens' video surfaces cleaned up after that (in the
     * background, as the activity goes) crash the XR runtime.
     */
    private fun disposeScene() {
        if (!sceneReady) return
        sceneReady = false
        runCatching {
            panels.forEach { it.dispose() }
            listOfNotNull(refreshPanel, keysPanel, gesturesPanel).forEach { it.dispose() }
            if (::handle.isInitialized) handle.dispose()
            if (isHosted && ::barPanel.isInitialized) barPanel.dispose()
            if (::rig.isInitialized) rig.dispose()
        }.onFailure { Log.w(TAG, "disposing the scene failed", it) }
    }

    /** Starts the host replacing this one on a refresh; run once this one is destroyed. */
    private var hostNext: (() -> Unit)? = null

    /** Set once a refresh is handing over to the next host: the streams stopping isn't a drop. */
    private var refreshing = false

    /**
     * Holds the stream processes for a few seconds while the next host replaces this one:
     * with nobody bound for a moment they'd be torn down, and starting them again is slower.
     */
    private fun keepStreams() {
        val context = applicationContext
        for (service in listOf(LeftStreamService::class.java, RightStreamService::class.java)) {
            val holder = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            if (context.bindService(Intent(context, service), holder, Context.BIND_AUTO_CREATE)) {
                Handler(Looper.getMainLooper()).postDelayed({ runCatching { context.unbindService(holder) } }, STREAM_KEEP_MS)
            }
        }
    }

    /**
     * Keeps where the screens are placed from, relative to your head, for the host that replaces
     * this one on a refresh. Not in world terms: the new Full Space session has its own origin
     * (and perception space), and you hardly move during the blink.
     */
    private fun carryRig() {
        if (!sceneReady || !rigInitialized) return
        val head = headPose() ?: return
        carriedRig = Pose(head.translation, yawQuat(yawOf(head))).inverse.compose(Pose(basePos, yawQuat(baseYaw)))
        carriedOffset = userOffset
        carriedFor = hostedApp
        carriedAt = SystemClock.elapsedRealtime()
    }

    /**
     * Places everything where the host before this one had it, for a few seconds after a
     * refresh: the new Full Space session moves the origin once it's up, and placing from your
     * head then would move everything. False when there's nothing carried (or it's too old).
     */
    private fun placeFromCarried(reason: String): Boolean {
        val world = carriedRig ?: return false
        if (carriedFor != hostedApp || SystemClock.elapsedRealtime() - carriedAt > CARRY_MS) {
            carriedRig = null
            return false
        }
        val head = headPose() ?: return false
        recenter(reason, from = Pose(head.translation, yawQuat(yawOf(head))).compose(world))
        userOffset = carriedOffset
        settings.rigOffset = carriedOffset
        layoutPanels()
        applyRig()
        return true
    }

    private fun exit() {
        panels.forEach { it.release() }
        // Hosted, the task is the app's own: leave it running, out of sight. Finishing first
        // keeps onPause from putting us back on top
        if (isHosted) {
            disposeScene()
            finish()
            moveTaskToBack(true)
        } else {
            finishAndRemoveTask()
        }
    }

    // ---- Third window: another app's window as the Full Space main panel ----

    private fun hostedComponent() = "$packageName/${XrHostedActivity::class.java.name}"

    /**
     * When a third-window app is picked, opens it and has the Shizuku helper start the hosted
     * scene on top of it in its task; this instance then goes away. False to carry on here.
     */
    private fun handOffToThirdWindow(): Boolean {
        val pkg = settings.thirdApp ?: return false
        if (intent.getBooleanExtra(EXTRA_NO_THIRD_WINDOW, false)) return false
        if (!ShellHelper.available()) {
            status("Third window needs Shizuku running; showing the PC only")
            return false
        }
        openThirdWindow(pkg)
        return true
    }

    private fun openThirdWindow(pkg: String) {
        val launch = launchIntent(pkg) ?: return status("${appLabel(pkg)} can't be opened")
        status("Opening ${appLabel(pkg)}…")
        val started = shell.withService { s ->
            // Open it at the size it'll have once attached, so it doesn't jump from its default
            val bounds = android.graphics.Rect(0, 0, (settings.appWidth * SYSTEM_PX_PER_METER).toInt(),
                (settings.appHeight * SYSTEM_PX_PER_METER).toInt())
            val options = android.app.ActivityOptions.makeBasic().setLaunchBounds(bounds).toBundle()
            // Already running: attach to it as it is. Its launcher would open a tablet-sized
            // screen first, which the headset shows before we can hide it
            if (!s.hasTask(pkg)) runOnUiThread { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options) }
            Log.i(TAG, "typing service: " + s.enableAccessibility("$packageName/${AppTypingService::class.java.name}",
                AppTypingService.instance != null))
            val result = s.hostIn(pkg, hostedComponent())
            Log.i(TAG, "third window: $result")
            runOnUiThread {
                if (result.startsWith("ok")) {
                    if (isHosted) finish() else finishAndRemoveTask()
                } else {
                    status("Couldn't open the third window: $result")
                }
            }
        }
        if (!started) status("Third window needs Shizuku running")
    }

    /**
     * An exported launcher screen of pkg. The package's default launch intent can name one that
     * isn't exported (an INFO screen), which throws a SecurityException when started.
     */
    private fun launchIntent(pkg: String): Intent? {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val exported = packageManager.queryIntentActivities(query, 0).firstOrNull { it.activityInfo.exported }
        return exported?.let { Intent(query).setClassName(pkg, it.activityInfo.name) }
            ?: packageManager.getLaunchIntentForPackage(pkg)
    }

    private fun closeThirdWindow() {
        settings.thirdApp = null
        if (!isHosted) return rebuildMenu()
        startActivity(Intent(this, XrStreamActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtras(intent.extras ?: Bundle())
            .putExtra(EXTRA_NO_THIRD_WINDOW, true))
        finish()
    }

    private fun appLabel(pkg: String) = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun launcherApps(): List<Pair<String, String>> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(query, 0)
            .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }

    /** The app's window rides with the rig, can be dragged anywhere, and is sized in meters. */
    private fun setUpAppWindow() {
        val pkg = hostedApp ?: return
        AppTypingService.hostedPackage = pkg
        AppTypingService.keySink = { event -> if (keysToApp) false else sendKeyToPc(event) }
        // A tap in the app takes the focus, and the keyboard with it: once focus is back here, it
        // reopens. A text field there opens the keyboard by itself, and anything else closes it
        // again if it opened that way
        AppTypingService.onAppTouched = { editable ->
            main.post {
                setKeysToApp(true)
                when {
                    editable && !keyboardShown -> {
                        Log.i(TAG, "text field tapped: keyboard opens")
                        showKeyboard(auto = true)
                    }
                    !editable && keyboardShown && keyboardAuto -> {
                        Log.i(TAG, "left the text field: keyboard closes")
                        hideKeyboard()
                    }
                    else -> reopenKeyboard()
                }
            }
        }
        keysToApp = false
        val window = session.scene.mainPanelEntity
        // The system's own pixels-per-meter for this window, before we resize it: sizing it in
        // pixels with this ratio keeps what the app draws and the system's border the same size
        val initialMeters = window.size.width
        if (initialMeters > 0f) appPxPerMeter = window.sizeInPixels.width / initialMeters
        Log.d(TAG, "app window ${window.sizeInPixels} px, ${window.size} m, $appPxPerMeter px/m")
        // The app opens at its own default size: keep it hidden until our size has landed, so
        // it appears at the size it stays
        window.setAlpha(0f)
        setAppSize(settings.appWidth, settings.appHeight)
        val wanted = window.sizeInPixels
        val shownBy = SystemClock.elapsedRealtime() + 2500
        main.post(object : Runnable {
            override fun run() {
                if (isDestroyed) return
                val now = window.sizeInPixels
                val landed = abs(now.width - wanted.width) <= 2 && abs(now.height - wanted.height) <= 2
                if (landed || SystemClock.elapsedRealtime() > shownBy) {
                    // A frame more for the app to draw at the new size
                    main.postDelayed({ if (!isDestroyed) window.setAlpha(1f) }, 150)
                } else {
                    main.postDelayed(this, 50)
                }
            }
        })
        status("${appLabel(pkg)} is the third window")
    }

    private fun setAppSize(width: Float, height: Float) {
        if (!isHosted) return
        val w = width.coerceIn(0.25f, 2.5f)
        val h = height.coerceIn(0.25f, 2f)
        settings.appWidth = w
        settings.appHeight = h
        val window = session.scene.mainPanelEntity
        window.sizeInPixels = IntSize2d((w * appPxPerMeter).toInt(), (h * appPxPerMeter).toInt())
        applyRig()
        // The move control takes the window's size when it's added, and a resize lands a moment
        // later, so (re)add it once the new size is in
        main.removeCallbacks(attachAppMovable)
        main.postDelayed(attachAppMovable, 600)
        main.postDelayed(attachAppMovable, 2000)
    }

    /** Left of the left screen, turned a bit further toward you, unless the user moved it. */
    private fun appLocalPose(): Pose {
        settings.appPose?.let { return it }
        val w = settings.panelWidth
        val single = panels.count { !it.off } == 1
        val a = if (single) 0f else Math.toRadians(settings.curveDegrees.toDouble()).toFloat()
        val b = a + Math.toRadians(15.0).toFloat()
        val outerX = if (single) -w / 2 - 0.01f else -0.01f - w * cos(a)
        val outerZ = -settings.distance + if (single) 0f else w * sin(a)
        val half = settings.appWidth / 2 + 0.05f
        return Pose(Vector3(outerX - half * cos(b), screenCenterY(), outerZ + half * sin(b)), yawQuat(b))
    }

    private fun setKeysToApp(toApp: Boolean) {
        keysToApp = toApp
        if (!::keysChip.isInitialized) return
        keysChip.text = if (toApp) "Keys → ${appLabel(hostedApp ?: "")}" else "Keys → PC"
        keysChip.background = XrUi.pressable(if (toApp) XrUi.ACCENT else XrUi.CHIP, TOOLBAR_RADIUS)
    }

    // ---- Control bar and options menu (the activity's own main panel) ----

    private fun buildRoot(): View {
        keyCapture = KeyCaptureView(
            this,
            sendText = { text ->
                val app = AppTypingService.instance
                when {
                    keysToApp && app != null -> app.appendApp(text)
                    armedModifiers.isNotEmpty() -> text.forEach { c -> keyCodeOf(c)?.let { withModifiers(it) } }
                    else -> panels.firstOrNull()?.call { text(text) }
                }
            },
            sendKey = { code ->
                val app = AppTypingService.instance
                if (keysToApp && app != null) {
                    when (code) {
                        KeyEvent.KEYCODE_DEL -> app.backspaceApp()
                        KeyEvent.KEYCODE_ENTER -> app.sendApp()
                        else -> Unit
                    }
                } else {
                    withModifiers(code)
                }
            },
        )
        // Taps right after opening are ignored: the panel is still growing then, so the menu
        // can pass under the pointer and catch a stray tap (e.g. landing on Recenter)
        menuHolder = object : FrameLayout(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent) =
                SystemClock.elapsedRealtime() - menuOpenedAt < 400 || super.onInterceptTouchEvent(ev)

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(ev: MotionEvent) = SystemClock.elapsedRealtime() - menuOpenedAt < 400
        }.apply { visibility = View.GONE }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(menuHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(buildBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, BAR_HEIGHT))
            addView(keyCapture, LinearLayout.LayoutParams(1, 1))
        }
    }

    private fun buildBar(): View {
        statusView = XrUi.text(this, "${target.pcName} · ${target.appName}", 16f, XrUi.MUTED).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(20, 0, 20, 0)
        }
        menuChip = XrUi.chip(this, "☰  Menu", color = XrUi.ACCENT, radius = TOOLBAR_RADIUS) { toggleMenu() }
        pointerChip = XrUi.chip(this, pointerLabel(), radius = TOOLBAR_RADIUS) { cyclePointerMode() }
        puckChip = XrUi.chip(this, puckLabel(), radius = TOOLBAR_RADIUS) { togglePuckMouse() }
        screensChip = XrUi.chip(this, screensLabel(), radius = TOOLBAR_RADIUS) { cycleScreens() }
        keyboardChip = XrUi.chip(this, "⌨  Keyboard", radius = TOOLBAR_RADIUS) { toggleKeyboard() }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = XrUi.rounded(XrUi.BACKGROUND, TOOLBAR_RADIUS + 14f, Color.argb(60, 255, 255, 255))
            setPadding(22, 14, 22, 14)
            addView(menuChip)
            addView(XrUi.spacer(context))
            addView(XrUi.chip(context, "⟲  Recenter", radius = TOOLBAR_RADIUS) { recenter("Recenter button") })
            addView(XrUi.spacer(context))
            addView(keyboardChip)
            addView(XrUi.spacer(context))
            addView(pointerChip)
            addView(XrUi.spacer(context))
            addView(puckChip)
            puckChipSpacer = XrUi.spacer(context).also { addView(it) }
            addView(screensChip)
            screensChipSpacer = XrUi.spacer(context).also { addView(it) }
            if (!twoScreensAvailable()) {
                screensChip.visibility = View.GONE
                screensChipSpacer?.visibility = View.GONE
            }
            if (!ShellHelper.available()) {
                puckChip.visibility = View.GONE
                puckChipSpacer?.visibility = View.GONE
            }
            gesturesChip = XrUi.chip(context, "✋  Gestures", radius = TOOLBAR_RADIUS) { toggleGestures() }
            addView(gesturesChip)
            if (isHosted) {
                keysChip = XrUi.chip(context, "Keys → PC", radius = TOOLBAR_RADIUS) { setKeysToApp(!keysToApp) }
                addView(XrUi.spacer(context))
                addView(keysChip)
            }
            addView(statusView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(XrUi.chip(context, "✕", color = XrUi.CHIP, radius = TOOLBAR_RADIUS) { exit() })
            // Tall buttons: easy to hit with a hand pointer while walking
            for (i in 0 until childCount) {
                val chip = getChildAt(i) as? TextView ?: continue
                if (chip === statusView) continue
                chip.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
    }

    private fun toggleMenu() = setMenuOpen(!menuOpen)

    private var gesturesOpen = false

    private fun toggleGestures() = setGesturesOpen(!gesturesOpen)

    private fun setGesturesOpen(open: Boolean) {
        gesturesOpen = open
        gesturesChip?.background = XrUi.pressable(if (open) XrUi.ACCENT else XrUi.CHIP, TOOLBAR_RADIUS)
        if (open) fillGestures()
        gesturesPanel?.setEnabled(open)
        applyRig()
    }

    private lateinit var gesturesHolder: FrameLayout

    /** The list follows the pointer mode, so it's built each time it opens. */
    private fun fillGestures() {
        fun column(title: String, lines: List<Pair<String, String>>) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(XrUi.text(context, title, 18f, bold = true).apply { setPadding(0, 14, 0, 10) })
            for ((gesture, effect) in lines) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 5, 0, 5)
                    addView(XrUi.text(context, gesture, 15f),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
                    addView(XrUi.text(context, effect, 15f, XrUi.MUTED),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                })
            }
        }
        val mode = settings.pointerMode
        val hands = column("Hands", listOf(
            "Point" to "aim the cursor",
            "Index pinch" to "click",
            "Index pinch, move" to listOf("drag", "scroll", "move the cursor")[mode],
        ) + (if (mode == POINTER_MOUSE) emptyList() else listOf(
            "Index pinch, hold still" to "drag",
        )) + listOf(
            "Two-finger pinch" to "right-click",
            "Two-finger pinch, move" to "scroll",
            "Index pinch both hands, hold" to "recenter",
        ))
        val pad = column("Puck touchpad", listOf(
            "Slide one finger" to "move the cursor",
            "Click" to "click",
            "Click and hold, slide" to "drag",
            "Slide two fingers" to "scroll",
            "Tap two fingers" to "right-click",
        )).apply {
            addView(column("Keyboard", listOf(
                "Ctrl+Alt+R" to "recenter",
                "Ctrl+Alt+M" to "menu",
            )))
        }
        val pill = column("Pill above the screens", listOf(
            "Drag left half" to "swing around you",
            "Drag right half" to "slide",
            "+ slide a second finger" to "nearer / farther",
            "+ push or pull your hand" to "nearer / farther",
            "Tap twice" to "recenter",
        ))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = XrUi.rounded(Color.argb(235, 22, 24, 31), 36f, Color.argb(60, 255, 255, 255))
            setPadding(40, 18, 40, 26)
            addView(hands, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
            addView(XrUi.spacer(context, 40, 1))
            addView(pad, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(XrUi.spacer(context, 40, 1))
            addView(pill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        gesturesHolder.removeAllViews()
        gesturesHolder.addView(card)
    }

    /** A card under the toolbar listing the hand, touchpad and pill gestures. */
    private fun createGesturesPanel(): PanelEntity {
        gesturesHolder = FrameLayout(this)
        val view = gesturesHolder
        val entity = PanelEntity.create(session, view, IntSize2d(GESTURES_WIDTH, GESTURES_HEIGHT), "gestures",
            Pose(), session.scene.activitySpace)
        entity.setEnabled(false)
        return entity
    }

    private fun setMenuOpen(open: Boolean) {
        menuOpen = open
        if (open) menuOpenedAt = SystemClock.elapsedRealtime()
        menuChip.text = if (open) "✕  Close" else "☰  Menu"
        if (open) rebuildMenu()
        menuHolder.visibility = if (open) View.VISIBLE else View.GONE
        if (sceneReady) {
            barPanel.sizeInPixels = IntSize2d(BAR_WIDTH, BAR_HEIGHT + if (open) MENU_HEIGHT else 0)
            applyRig()
        }
    }

    /** Without Shizuku: what's missing, and a way to start it. */
    private fun shizukuRequired(menu: MenuColumn) = with(menu) {
        section("Shizuku required")
        note(
            "Start Shizuku to turn these on:" +
                "\n• Third window: an Android app next to your screens" +
                "\n• Typing into that app" +
                "\n• Puck touchpad: two-finger scroll and right-click, pushing the screens back" +
                "\n• Puck: PC, the touchpad as the PC's mouse"
        )
        buttons(listOf("Open Shizuku" to { openShizuku() }), perRow = 1)
    }

    private fun openShizuku() {
        val app = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        val intent = app ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { status("Install Shizuku from shizuku.rikka.app") }
    }

    /** Shizuku started or stopped: show or hide what needs it. */
    private fun onShizukuChanged() {
        if (isDestroyed || !::puckChip.isInitialized) return
        val available = ShellHelper.available()
        Log.i(TAG, "shizuku ${if (available) "running" else "stopped"}")
        puckChip.visibility = if (available) View.VISIBLE else View.GONE
        puckChipSpacer?.visibility = puckChip.visibility
        if (available && sceneReady) watchTouchpad()
        if (menuOpen) rebuildMenu()
    }

    private val shizukuUp = rikka.shizuku.Shizuku.OnBinderReceivedListener { main.post { onShizukuChanged() } }
    private val shizukuDown = rikka.shizuku.Shizuku.OnBinderDeadListener { main.post { onShizukuChanged() } }

    private fun rebuildMenu() {
        val left = MenuColumn(this).apply {
            section("View")
            buttons(listOf(
                "⟲  Recenter" to { recenter("menu Recenter") },
                "Reset layout" to { resetLayout() },
                "Realign pointer" to { resetSpace() },
            ) + if (twoScreensAvailable()) listOf("Swap displays" to { swapDisplays() }) else emptyList(), perRow = 2)
            choice("Follow", listOf("Walking", "Fixed"), if (walking) 0 else 1,
                hint = if (headTracking) "Walking keeps the screens with you" else "Needs head tracking") {
                setWalking(it == 0)
            }
            stepper("Turn to follow at", "${settings.turnAngleDegrees}°",
                hint = "Walking: how far your walking direction turns before the screens follow it") {
                settings.turnAngleDegrees = (settings.turnAngleDegrees + it * 5).coerceIn(10, 120); rebuildMenu()
            }
            stepper("Turn after", "%.1f s".format(settings.turnDelayMs / 1000f),
                hint = "Walking: how long you walk that way first") {
                settings.turnDelayMs = (settings.turnDelayMs + it * 250).coerceIn(MIN_TURN_DELAY_MS, 5000); rebuildMenu()
            }
                        stepper("Distance", "%.1f m".format(settings.distance)) {
                settings.distance = (settings.distance + it * 0.1f).coerceIn(0.6f, 3.5f); layoutChanged()
            }
            stepper("Screen size", "%.1f m wide".format(settings.panelWidth)) {
                settings.panelWidth = (settings.panelWidth + it * 0.1f).coerceIn(0.6f, 3f); layoutChanged()
            }
            stepper("Curve", "${settings.curveDegrees}°", hint = "Angle of each screen toward you") {
                settings.curveDegrees = (settings.curveDegrees + it * 3).coerceIn(0, 45); layoutChanged()
            }
            stepper("Height", "%+.2f m".format(settings.heightOffset)) {
                settings.heightOffset = (settings.heightOffset + it * 0.05f).coerceIn(-1f, 1f); layoutChanged()
            }

            section("Input")
            choice("Pointer", listOf("Mouse", "Touch", "Trackpad"), settings.pointerMode,
                hint = POINTER_HINTS[settings.pointerMode]) { setPointerMode(it) }
            stepper("Trackpad speed", "%.1f×".format(settings.trackpadSpeed)) {
                settings.trackpadSpeed = (settings.trackpadSpeed + it * 0.25f).coerceIn(0.5f, 4f); rebuildMenu()
            }
            stepper("Scroll hold", "${settings.scrollHoldMs} ms",
                hint = "How long a still pinch waits before scrolling or dragging") {
                settings.scrollHoldMs = (settings.scrollHoldMs + it * 100).coerceIn(200, 1500); rebuildMenu()
            }
        }
        val right = MenuColumn(this).apply {
            section("Keyboard")
            buttons(listOf(
                "⌨  Show keyboard" to { setMenuOpen(false); showKeyboard() },
                "Esc" to { combo(KeyEvent.KEYCODE_ESCAPE) },
                "Tab" to { combo(KeyEvent.KEYCODE_TAB) },
                "Alt+Tab" to { combo(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_TAB) },
                "Super" to { combo(KeyEvent.KEYCODE_META_LEFT) },
                "Ctrl+Alt+Del" to {
                    combo(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_FORWARD_DEL)
                },
                "Copy" to { combo(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_C) },
                "Paste" to { combo(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V) },
                "Alt+F4" to { combo(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_F4) },
            ))

            if (!isHosted && !ShellHelper.available()) shizukuRequired(this) else {
            section("Third window")
            val third = settings.thirdApp
            action(if (third != null) appLabel(third) else "None",
                hint = if (isHosted) "Drag its window to move it" else if (third != null) "Opens next to your screens" else "An Android app next to your screens (needs Shizuku)",
                button = if (appPickerOpen) "Cancel" else "Choose…") { appPickerOpen = !appPickerOpen; rebuildMenu() }
            if (appPickerOpen) {
                buttons(launcherApps().map { (pkg, label) ->
                    label to {
                        appPickerOpen = false
                        settings.thirdApp = pkg
                        settings.appPose = null
                        rebuildMenu()
                        openThirdWindow(pkg)
                    }
                } + listOf("None" to { appPickerOpen = false; closeThirdWindow() }))
            }
            if (isHosted) {
                buttons(listOf(
                    "Phone" to { setAppSize(0.42f, 0.80f) },
                    "Tablet" to { setAppSize(0.90f, 0.66f) },
                    "Wide" to { setAppSize(1.10f, 0.62f) },
                ))
                stepper("Window size", "%.2f × %.2f m".format(settings.appWidth, settings.appHeight)) {
                    val f = if (it > 0) 1.15f else 1 / 1.15f
                    setAppSize(settings.appWidth * f, settings.appHeight * f); rebuildMenu()
                }
                choice("Keys go to", listOf("PC", appLabel(hostedApp ?: "")), if (keysToApp) 1 else 0,
                    hint = "Switches by itself when you tap a screen or the app") { setKeysToApp(it == 1); rebuildMenu() }
                buttons(listOf("Reset position" to { settings.appPose = null; applyRig() }), perRow = 1)
            }
            }

            section("Stream")
            choice("Audio", listOf("On", "Off"), if (settings.audio) 0 else 1,
                hint = "Plays the PC's sound on the puck") {
                settings.audio = it == 0
                panels.firstOrNull()?.restartNow()
                rebuildMenu()
            }
            action("Displays & quality",
                (if (twoScreensAvailable()) "${settings.leftOutput} + ${settings.rightOutput}" else "One screen") +
                    ", ${settings.width}×${settings.height} " +
                    "@ ${settings.fps} fps, ${currentBitrateKbps() / 1000} Mbps" +
                    (if (isAway()) " (away: adapts to the network)" else "") +
                    if (isHosted) " (edit without the third window)" else "", "Edit…") {
                if (isHosted) status("Settings dialogs can't show over the third window yet") else showDisplaySettings()
            }
            buttons(listOf(
                "Reconnect" to { panels.forEach { p -> p.restartNow() } },
                "Switch PC" to {
                    startActivity(Intent(this@XrStreamActivity, PcView::class.java)
                        .putExtra(EXTRA_NO_AUTOCONNECT, true))
                },
            ), perRow = 2)

            section("Gestures")
            note(
                "Pinch: click   ·   Pinch and move: " + listOf("drag", "scroll", "move cursor")[settings.pointerMode] +
                    (if (settings.pointerMode == POINTER_MOUSE) "" else "\nPinch and hold still: drag") +
                    "\nPinch with both hands and hold: recenter" +
                    "\nBar above the screens: drag to move, tap twice to recenter" +
                    "\nKeyboard: Ctrl+Alt+R recenter · Ctrl+Alt+M menu"
            )
            view.addView(XrUi.spacer(this@XrStreamActivity, 1, 18))
            view.addView(XrUi.chip(this@XrStreamActivity, "Exit MoonlightXR", color = XrUi.DANGER) { exit() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(36, 32, 36, 32)
            addView(left.view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(XrUi.spacer(context, 36, 1))
            addView(right.view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(40, 28, 40, 0)
            addView(XrUi.text(context, "MoonlightXR", 24f, bold = true))
            addView(XrUi.text(context, "   ${target.pcName} · ${target.host}", 15f, XrUi.MUTED),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        menuHolder.removeAllViews()
        menuHolder.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = XrUi.rounded(XrUi.BACKGROUND, 40f, Color.argb(60, 255, 255, 255))
            addView(title)
            addView(ScrollView(context).apply { addView(columns) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            .apply { bottomMargin = 16 })
    }

    private fun status(text: String) {
        Log.i(TAG, text)
        statusView.text = text
    }

    private fun pointerLabel() = "🖱  " + listOf("Mouse", "Touch", "Trackpad")[settings.pointerMode]

    private fun cyclePointerMode() = setPointerMode((settings.pointerMode + 1) % 3)

    private fun setPointerMode(mode: Int) {
        settings.pointerMode = mode
        pointerChip.text = pointerLabel()
        panels.forEach { it.cancelGesture() }
        status(POINTER_HINTS[mode])
        if (menuOpen) rebuildMenu()
    }

    private fun setWalking(on: Boolean) {
        walking = on
        settings.walking = on
        if (on && !headTracking) status("Walking mode needs head tracking")
        if (menuOpen) rebuildMenu()
    }

    private fun toggleKeyboard() = if (keyboardShown) hideKeyboard() else showKeyboard()

    // The keyboard opened by itself for a text field in the app (not with the button): it
    // closes by itself too
    private var keyboardAuto = false

    // Whether the keyboard is meant to be open is tracked here rather than read back: the
    // window insets say it's hidden even while it shows
    private fun showKeyboard(auto: Boolean = false) {
        keyboardShown = true
        keyboardAuto = auto
        keyboardChip.background = XrUi.pressable(XrUi.ACCENT, TOOLBAR_RADIUS)
        if (isHosted && keysToApp) openKeyboardInHost(tries = 4) else main.post { keyCapture.show() }
        keysPanel?.setEnabled(true)
        applyRig()
    }

    /**
     * Opens the keyboard for the host window while typing into the app. Opened from the
     * toolbar it would close at the first letter (focus comes back to the host after each
     * one), so first the app's field is touched, which sends focus to the host. The app's
     * windows can be missing just after a tap on the toolbar, so it tries a few times.
     */
    private fun openKeyboardInHost(tries: Int) {
        if (!keyboardShown || isDestroyed) return
        if (AppTypingService.instance?.touchApp() == true) {
            main.postDelayed({ if (keyboardShown && !isDestroyed) keyCapture.show() }, 600)
        } else if (tries > 1) {
            main.postDelayed({ openKeyboardInHost(tries - 1) }, 200)
        } else {
            keyCapture.show()
        }
    }

    /** Opens the keyboard again if it's meant to be open, after the app took the focus. */
    private fun reopenKeyboard() {
        if (!keyboardShown) return
        // Focus comes back here a moment after the app had it (once the pointer leaves it)
        for (wait in longArrayOf(400, 1000, 2000)) {
            main.postDelayed({ if (keyboardShown && !isDestroyed) keyCapture.show() }, wait)
        }
    }

    // After each letter typed into the app, focus comes back to this window; with no editor
    // focused in it the system closes the keyboard, so the key capture takes focus and opens it
    // again here
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !isHosted || !::keyCapture.isInitialized) return
        keyCapture.requestFocus()
        if (keyboardShown) main.post { if (keyboardShown) keyCapture.show() }
    }

    private fun hideKeyboard() {
        keyboardShown = false
        keyboardAuto = false
        keyboardChip.background = XrUi.pressable(XrUi.CHIP, TOOLBAR_RADIUS)
        keyCapture.hide()
        keysPanel?.setEnabled(false)
        setArmed(emptySet())
        applyRig()
    }

    // ---- Shortcut keys: a row under the toolbar while the keyboard is open ----

    private var keysPanel: PanelEntity? = null
    private val modifierChips = HashMap<Int, TextView>()
    private var armedModifiers = emptySet<Int>()

    /**
     * A Refresh button above the app, offered once one of its screens (a player, say) has
     * closed: some apps won't open another until their main screen has resumed, which it can't
     * while we're on top.
     */
    private fun createRefreshPanel(): PanelEntity {
        // Styled like the move pill under the screens: refresh on the left, dismiss on the right
        fun part(label: String, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(XrUi.MUTED)
            gravity = Gravity.CENTER
            background = XrUi.pressable(Color.TRANSPARENT, 999f)
            setOnClickListener { onTap() }
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = XrUi.rounded(Color.argb(215, 30, 33, 42), 999f, Color.argb(70, 255, 255, 255))
            addView(part("↻   refresh") { setRefreshShown(false); wakeApp() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(View(context).apply { setBackgroundColor(Color.argb(70, 255, 255, 255)) },
                LinearLayout.LayoutParams(2, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, 14, 0, 14) })
            addView(part("✕") { setRefreshShown(false) }, LinearLayout.LayoutParams(110, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        // The panel is taller than the pill so it's easy to hit; the margin is transparent
        val holder = FrameLayout(this).apply {
            addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64, Gravity.CENTER))
        }
        val entity = PanelEntity.create(session, holder, IntSize2d(REFRESH_WIDTH, REFRESH_HEIGHT), "refresh",
            Pose(), session.scene.activitySpace)
        entity.setEnabled(false)
        return entity
    }

    private fun setRefreshShown(shown: Boolean) {
        val panel = refreshPanel ?: return
        if (shown == refreshShown) return
        refreshShown = shown
        panel.setEnabled(shown)
        if (shown) applyRig()
    }

    private fun createKeysPanel(): PanelEntity {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = XrUi.rounded(XrUi.BACKGROUND, 999f, Color.argb(60, 255, 255, 255))
            setPadding(18, 12, 18, 12)
        }
        fun add(label: String, onTap: () -> Unit): TextView {
            val chip = XrUi.chip(this, label, size = 15f) { onTap() }.apply { setPadding(8, 14, 8, 14) }
            row.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(4, 0, 4, 0) })
            return chip
        }
        for ((label, code) in listOf(
            "Ctrl" to KeyEvent.KEYCODE_CTRL_LEFT, "Alt" to KeyEvent.KEYCODE_ALT_LEFT,
            "Super" to KeyEvent.KEYCODE_META_LEFT, "Shift" to KeyEvent.KEYCODE_SHIFT_LEFT,
        )) {
            modifierChips[code] = add(label) { tapModifier(code) }
        }
        for ((label, code) in listOf(
            "Esc" to KeyEvent.KEYCODE_ESCAPE, "Tab" to KeyEvent.KEYCODE_TAB,
            "←" to KeyEvent.KEYCODE_DPAD_LEFT, "↑" to KeyEvent.KEYCODE_DPAD_UP,
            "↓" to KeyEvent.KEYCODE_DPAD_DOWN, "→" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "Home" to KeyEvent.KEYCODE_MOVE_HOME, "End" to KeyEvent.KEYCODE_MOVE_END,
            "PgUp" to KeyEvent.KEYCODE_PAGE_UP, "PgDn" to KeyEvent.KEYCODE_PAGE_DOWN,
            "Del" to KeyEvent.KEYCODE_FORWARD_DEL,
        )) {
            add(label) { withModifiers(code) }
        }
        val entity = PanelEntity.create(session, row, IntSize2d(KEYS_WIDTH, KEYS_HEIGHT), "keys",
            Pose(), session.scene.activitySpace)
        entity.setEnabled(false)
        return entity
    }

    /** A modifier applies to the next key; tapped again before one, it's sent on its own (Super opens the launcher). */
    private fun tapModifier(code: Int) {
        if (code in armedModifiers) {
            combo(*(armedModifiers.toIntArray()))
            setArmed(emptySet())
        } else {
            setArmed(armedModifiers + code)
        }
    }

    private fun setArmed(modifiers: Set<Int>) {
        armedModifiers = modifiers
        for ((code, chip) in modifierChips) {
            chip.background = XrUi.pressable(if (code in modifiers) XrUi.ACCENT else XrUi.CHIP, 999f)
        }
    }

    /** Sends a key to the PC with any armed modifiers, then clears them. */
    private fun withModifiers(code: Int) {
        if (armedModifiers.isEmpty()) return tapKey(code)
        combo(*(armedModifiers.toIntArray() + code))
        setArmed(emptySet())
    }

    /** The key that types [c] on a US layout; null if none does. */
    private fun keyCodeOf(c: Char): Int? =
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(c.lowercaseChar()))
            ?.firstOrNull { it.action == KeyEvent.ACTION_DOWN && modifierOf(it.keyCode) == 0 }?.keyCode

    private fun layoutChanged() {
        layoutPanels()
        if (menuOpen) rebuildMenu()
    }

    private fun resetLayout() {
        settings.resetLayout()
        settings.appPose = null
        userOffset = Pose()
        layoutChanged()
        recenter("Reset layout")
    }

    private fun swapDisplays() {
        val l = settings.leftOutput
        settings.leftOutput = settings.rightOutput
        settings.rightOutput = l
        panels.forEach { it.restartNow() }
        if (menuOpen) rebuildMenu()
    }

    @SuppressLint("SetTextI18n")
    private fun showDisplaySettings() {
        fun field(hint: String, value: String, numeric: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
        }
        val displays = settings.hostDisplays.orEmpty()
        fun picker(label: String, value: String) = Spinner(this).apply {
            adapter = ArrayAdapter(this@XrStreamActivity, android.R.layout.simple_spinner_dropdown_item,
                displays.map { "$label: $it" })
            setSelection(displays.indexOf(value).coerceAtLeast(0))
        }
        val left = picker("Left", settings.leftOutput).takeIf { twoScreensAvailable() }
        val right = picker("Right", settings.rightOutput).takeIf { twoScreensAvailable() }
        val note = TextView(this).apply {
            text = when {
                twoScreensAvailable() -> "Displays your PC streams"
                displays.size == 1 -> "Your PC streams one display: ${displays[0]}"
                settings.hostDisplays == null -> "Not checked with your PC yet: one screen"
                else -> "This PC's Sunshine streams one display. Two screens need the MoonlightXR build of Sunshine."
            }
            setPadding(0, 0, 0, 12)
        }
        val width = field("Width", settings.width.toString(), true)
        val height = field("Height", settings.height.toString(), true)
        val fps = field("FPS", settings.fps.toString(), true)
        val mbps = field("Mbps per display", (settings.bitrateKbps / 1000).toString(), true)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            listOfNotNull(note, left, right, width, height, fps, mbps).forEach { addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle("Displays & quality")
            .setView(form)
            .setPositiveButton("Save and reconnect") { _, _ ->
                if (left != null && right != null) {
                    settings.leftOutput = displays[left.selectedItemPosition]
                    settings.rightOutput = displays[right.selectedItemPosition]
                }
                settings.width = width.text.toString().toIntOrNull() ?: settings.width
                settings.height = height.text.toString().toIntOrNull() ?: settings.height
                settings.fps = fps.text.toString().toIntOrNull() ?: settings.fps
                settings.bitrateKbps = (mbps.text.toString().toIntOrNull() ?: (settings.bitrateKbps / 1000)) * 1000
                panels.forEach { it.restartNow() }
                if (menuOpen) rebuildMenu()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Move handle above the screens ----

    private fun createHandle(): PanelEntity {
        // Left half swings the screens around you, right half slides them; tap twice to recenter
        fun half(label: String) = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(XrUi.MUTED)
            gravity = Gravity.CENTER
        }
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = XrUi.rounded(Color.argb(215, 30, 33, 42), 999f, Color.argb(70, 255, 255, 255))
            addView(half("⟲   swing"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(View(context).apply { setBackgroundColor(Color.argb(70, 255, 255, 255)) },
                LinearLayout.LayoutParams(2, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, 14, 0, 14) })
            addView(half("slide   ✥"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        // The panel is taller than the pill so it's easy to grab; the margin is transparent
        val holder = FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64, Gravity.CENTER))
        }
        val entity = PanelEntity.create(session, holder, IntSize2d(620, 180), "move-handle", Pose(), rig)
        // Our own drag rather than the system's move control, which only grabbed in the
        // transparent margin: the bar's view took the pointer as an ordinary touch
        entity.addComponent(InteractableComponent.create(session, mainExecutor) { onHandleRay(it, entity) })
        return entity
    }

    private var handleGrabOrigin = Vector3(0f, 0f, 0f)
    private var handleSliding = false  // grabbed on the pill's right half: slide, don't swing
    private var handleLastOrigin = Vector3(0f, 0f, 0f)
    private var handleLastDirection = Vector3(0f, 0f, -1f)
    private var handleTouchDepth = 0f  // meters added by a second finger on the touchpad
    private var handleGrabHand: Hand? = null
    private var handleGrabPalm: Vector3? = null

    /** The palm's position in activity space, while the hand is tracked. */
    private fun palmPosition(hand: Hand?): Vector3? {
        val state = hand?.state?.value ?: return null
        if (state.trackingState != TrackingState.TRACKING) return null
        val palm = state.handJoints[HandJointType.PALM] ?: return null
        return runCatching { session.scene.perceptionSpace.transformPoseTo(palm, session.scene.activitySpace).translation }.getOrNull()
    }

    /**
     * The screens swing around your head, sideways and up/down, at the same distance and still
     * facing you. Pushing or pulling your hand along the ray, or a second finger sliding on the
     * puck's touchpad while one holds, moves them away or closer.
     */
    private fun updateHandleDrag() {
        val start = handleGrabPoint ?: return
        val now = handleLastOrigin + handleLastDirection.toNormalized() * handleGrabDistance
        val pivot = handleGrabPivot
        if (handleSliding) {
            // Flat: the screens follow the ray's movement without turning, plus any push
            val grabbed = (start - pivot).length
            val push = touchAndHandPush().coerceIn(0.4f - grabbed, 6f - grabbed)
            val toward = (start - pivot).toNormalized()
            val newRig = Pose(handleGrabRig.translation + (now - start) + toward * push, handleGrabRig.rotation)
            userOffset = basePose().inverse.compose(newRig)
            applyRig()
            return
        }
        val turn = angleDiff(yawToward(pivot, now), yawToward(pivot, start))
        val tilt = elevation(now - pivot) - elevation(start - pivot)
        val heading = yawToward(pivot, now)
        val spin = axisAngle(Vector3(cos(heading), 0f, -sin(heading)), tilt) * yawQuat(turn)
        val offset = spin * (handleGrabRig.translation - pivot)
        var push = touchAndHandPush()
        // The rig's origin sits at your head, not at the screens: push along the line from your
        // head to the pill, keeping the pill between 0.4 and 6 m away
        val grabbed = (start - pivot).length
        push = push.coerceIn(0.4f - grabbed, 6f - grabbed)
        val toward = (now - pivot).toNormalized()
        val newRig = Pose(pivot + offset + toward * push, spin * handleGrabRig.rotation)
        userOffset = basePose().inverse.compose(newRig)
        applyRig()
    }
    private var handleGrabPivot = Vector3(0f, 0f, 0f)
    private var handleGrabDirection = Vector3(0f, 0f, -1f)

    /** Meters to push the screens away (negative: closer), from a second finger or the grabbing hand. */
    private fun touchAndHandPush(): Float {
        var push = handleTouchDepth
        // The hand ray starts near your head, so pushing your hand barely moves it: use the palm
        val palmStart = handleGrabPalm
        val palmNow = palmPosition(handleGrabHand)
        if (palmStart != null && palmNow != null) push += (palmNow - palmStart).dot(handleGrabDirection) * HANDLE_PUSH_GAIN
        return push
    }

    /** Angle of [v] above the horizontal. */
    private fun elevation(v: Vector3) = atan2(v.y, kotlin.math.hypot(v.x, v.z))

    private fun axisAngle(axis: Vector3, angle: Float): Quaternion {
        val a = axis.toNormalized() * sin(angle / 2)
        return Quaternion(a.x, a.y, a.z, cos(angle / 2))
    }

    /** Heading (about +Y, as [yawOf]) of the direction from [from] to [to], ignoring height. */
    private fun yawToward(from: Vector3, to: Vector3) = atan2(-(to.x - from.x), -(to.z - from.z))

    private var handleGrabDistance = 0f
    private var handleGrabPoint: Vector3? = null
    private var handleGrabRig = Pose()

    /** Drags the rig along with the ray, keeping the grabbed point under it; a quick double tap recenters. */
    private fun onHandleRay(event: InputEvent, handle: Entity) {
        when (event.action) {
            InputEvent.Action.DOWN -> {
                val hit = event.hitInfoList.firstOrNull { it.inputEntity == handle }?.hitPosition ?: return
                handleGrabPoint = hit
                handleGrabOrigin = event.origin
                handleSliding = handle.getPose(Space.ACTIVITY).inverse.transformPoint(hit).x > 0f
                handleGrabPivot = headPose()?.translation ?: event.origin
                handleGrabDirection = event.direction.toNormalized()
                handleLastOrigin = event.origin
                handleLastDirection = event.direction
                handleTouchDepth = 0f
                handleGrabHand = when (event.pointerType) {
                    InputEvent.Pointer.LEFT -> runCatching { Hand.left(session) }.getOrNull()
                    InputEvent.Pointer.RIGHT -> runCatching { Hand.right(session) }.getOrNull()
                    else -> null
                }.takeIf { event.source == InputEvent.Source.HANDS }
                handleGrabPalm = palmPosition(handleGrabHand)
                handleGrabDistance = (hit - event.origin).length
                handleGrabRig = currentRigPose()
                handleMoveStart = SystemClock.elapsedRealtime()
                handleMoved = false
            }
            InputEvent.Action.MOVE -> {
                val start = handleGrabPoint ?: return
                handleLastOrigin = event.origin
                handleLastDirection = event.direction
                val now = event.origin + event.direction.toNormalized() * handleGrabDistance
                val palmStart = handleGrabPalm
                val palmMoved = palmStart != null && (palmPosition(handleGrabHand)?.minus(palmStart)?.length ?: 0f) > 0.01f
                if (!handleMoved && (now - start).length < 0.01f && !palmMoved) return
                handleMoved = true
                updateHandleDrag()
            }
            InputEvent.Action.UP, InputEvent.Action.CANCEL -> {
                if (handleGrabPoint == null) return
                handleGrabPoint = null
                if (handleMoved) {
                    settings.rigOffset = userOffset
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (event.action == InputEvent.Action.UP && now - handleMoveStart < 350) {
                    if (now - lastHandleTap < 500) {
                        lastHandleTap = 0
                        recenter("double tap on the pill")
                    } else {
                        lastHandleTap = now
                    }
                }
            }
            else -> {}
        }
    }

    // ---- Rig: follows head position, and heading lazily, while walking ----

    private fun enableTracking() {
        if (!sceneReady) return
        val head = checkSelfPermission(HEAD_TRACKING) == PackageManager.PERMISSION_GRANTED
        val hands = checkSelfPermission(HAND_TRACKING) == PackageManager.PERMISSION_GRANTED
        runCatching {
            session.configure(session.config.copy(
                deviceTracking = if (head) DeviceTrackingMode.LAST_KNOWN else DeviceTrackingMode.DISABLED,
                handTracking = if (hands) HandTrackingMode.BOTH else HandTrackingMode.DISABLED,
            ))
            headTracking = head
            handTracking = hands
        }.onFailure { status("Tracking unavailable: ${it.message}") }
        if (!head) status("Head tracking denied: walking mode off")
    }

    private fun headPose(): Pose? {
        if (!headTracking) return null
        return runCatching {
            val device = ArDevice.getInstance(session).state.value.devicePose
            session.scene.perceptionSpace.transformPoseTo(device, session.scene.activitySpace)
        }.getOrNull()
    }

    private fun basePose() = Pose(basePos, yawQuat(baseYaw))

    private fun currentRigPose() = basePose().compose(userOffset)

    /**
     * Leaves Full Space and comes straight back, so the system rebuilds the frame it reports
     * pointer rays in: after the origin moves at startup, rays can arrive in a shifted frame
     * until then.
     */
    private fun resetSpace(reason: String = "menu Realign pointer") {
        Log.i(TAG, "resetting space for the pointer: $reason")
        lastSpaceReset = SystemClock.elapsedRealtime()
        driftSeen.clear()
        hideRigUntilSettled()
        setMenuOpen(false)
        runCatching { session.scene.requestHomeSpaceMode() }.onFailure { Log.w(TAG, "home space: $it") }
        main.postDelayed({
            runCatching { session.scene.requestFullSpaceMode() }.onFailure { Log.w(TAG, "full space: $it") }
            main.postDelayed({
                realign(reason)
                main.removeCallbacks(showRig)
                main.postDelayed(showRig, RIG_SETTLE_MS)
            }, 500)
        }, 400)
    }

    private var rigHidden = false
    private val showRig = Runnable {
        rigHidden = false
        rig.setEnabled(true)
    }

    /** Hides the screens until the origin has stopped moving: shown RIG_SETTLE_MS after the last move, 2 s at most. */
    private fun hideRigUntilSettled() {
        rigHidden = true
        rig.setEnabled(false)
        main.removeCallbacks(showRig)
        main.postDelayed(showRig, 3_000)
    }

    private var lastSpaceReset = 0L
    private val driftSeen = ArrayDeque<Long>()

    /**
     * Pointer rays that disagree with the scene a few times in a row: the system's pointer frame
     * has drifted, so reset space, as Realign pointer does. Never mid-press, at most every 30 s.
     */
    fun noteDrift(why: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSpaceReset < 30_000) return
        if (driftSeen.lastOrNull()?.let { now - it < 1_000 } == true) return
        driftSeen.addLast(now)
        while (driftSeen.isNotEmpty() && now - driftSeen.first() > 10_000) driftSeen.removeFirst()
        if (driftSeen.size < 3 || panels.any { it.mouseButtonHeld != 0 }) return
        resetSpace("pointer drifted ($why)")
    }

    /** Places everything again around you, keeping where you dragged the screens. */
    private fun realign(reason: String) {
        val offset = userOffset
        recenter(reason, keepsOffset = true)
        userOffset = offset
        settings.rigOffset = offset
        layoutPanels()
        applyRig()
    }

    private fun recenter(reason: String, keepsOffset: Boolean = false, from: Pose? = null) {
        val text = (if (keepsOffset) "Realigned: " else "Recentered: ") + reason
        Log.i(TAG, text)
        userOffset = Pose()
        settings.rigOffset = null
        val head = from ?: headPose() ?: return applyRig()
        basePos = head.translation
        followPos = basePos
        lastHeadPos = headPose()?.translation ?: head.translation
        walkVelocity = Vector3(0f, 0f, 0f)
        following = false
        followingHeight = false
        heightOffSince = 0
        headHeight = null
        baseYaw = yawOf(head)
        targetYaw = baseYaw
        turnedSince = 0
        applyRig()
    }

    private fun updateRig(dt: Float, now: Long) {
        if (!sceneReady) return
        if (!rigInitialized) {
            rigInitialized = headPose() != null || !headTracking
            if (rigInitialized) {
                if (!placeFromCarried("refreshed")) recenter("app start")
                // Back where the user last dragged the screens, relative to where they look
                settings.rigOffset?.let { userOffset = it; settings.rigOffset = it; applyRig() }
            }
            return
        }
        if (!walking) return
        val head = headPose() ?: return
        // Follow along the floor only (the height stays where it was recentered, so steps
        // don't bob the screens), only once you've moved off, and through two smoothing
        // stages, so neither tracking noise nor head sway shakes them
        // Height: steps bob a few cm and spring back; sitting, standing and stairs move it for good
        // Against your head height smoothed over about a second, so the bob of each step doesn't
        // stop the screens partway and start them again (they used to stutter their way there)
        val smoothY = (headHeight ?: head.translation.y) + (head.translation.y - (headHeight ?: head.translation.y)) *
            (1f - exp(-dt / HEIGHT_SMOOTHING))
        headHeight = smoothY
        val rise = smoothY - basePos.y
        if (abs(rise) > HEIGHT_START) {
            if (heightOffSince == 0L) heightOffSince = now
            if (now - heightOffSince > HEIGHT_DELAY_MS) followingHeight = true
        } else {
            heightOffSince = 0
        }
        if (followingHeight) {
            val y = basePos.y + rise * (1f - exp(-dt / 0.4f))
            basePos = Vector3(basePos.x, y, basePos.z)
            followPos = Vector3(followPos.x, y, followPos.z)
            if (abs(rise) < HEIGHT_STOP) followingHeight = false
        }
        // Lead by the walking velocity: the two smoothing stages trail about 0.6 s behind, which at
        // walking pace would bring the screens half a meter closer to your face
        val lead = walkVelocity * FOLLOW_LEAD
        val target = Vector3(head.translation.x + lead.x, basePos.y, head.translation.z + lead.z)
        val away = (target - basePos).length
        if (!following && away > FOLLOW_START) following = true
        if (following && away < FOLLOW_STOP && walkVelocity.length < 0.1f) following = false
        if (following) {
            val follow = 1f - exp(-dt / 0.3f)
            followPos = lerp(followPos, target, follow)
            basePos = lerp(basePos, followPos, follow)
        } else {
            followPos = basePos
        }

        // Heading follows the way you walk, not the way you look: smoothed horizontal velocity,
        // counted only while walking steadily and roughly forward (not backing up or sidestepping)
        val previous = lastHeadPos
        lastHeadPos = head.translation
        if (previous == null || dt <= 0f) return applyRig()
        val raw = (head.translation - previous) / dt
        // Faster than anyone walks: the origin moved under us, not you
        if (raw.length > MAX_WALK_SPEED) return applyRig()
        walkVelocity = lerp(walkVelocity, Vector3(raw.x, 0f, raw.z), 1f - exp(-dt / 0.3f))
        val speed = walkVelocity.length
        val walkYaw = atan2(-walkVelocity.x, -walkVelocity.z)
        val forward = abs(angleDiff(walkYaw, yawOf(head))) < Math.toRadians(70.0).toFloat()
        // Turn after: counted from when you've been walking off the screens' way, so a long
        // delay holds mid-walk too
        if (speed > WALK_SPEED && forward && abs(angleDiff(walkYaw, targetYaw)) > settings.turnDegrees) {
            if (walkingSince == 0L) walkingSince = now
            if (now - walkingSince > settings.turnDelayMs) {
                targetYaw = walkYaw
                walkingSince = 0
                Log.i(TAG, "Turned: following your walking direction")
            }
        } else {
            walkingSince = 0
        }
        baseYaw += angleDiff(targetYaw, baseYaw) * (1f - exp(-dt / 0.3f))
        applyRig()
    }

    private fun applyRig() {
        if (!sceneReady) return
        val rigPose = currentRigPose()
        rig.setPose(rigPose)
        // The bar sits under the screens; with the menu open the panel grows upward from it
        val barBottom = screenCenterY() - screenHeight() / 2 - 0.22f
        // The height it's about to have: a resize lands a moment later than we ask for it
        val pixels = BAR_HEIGHT + if (menuOpen) MENU_HEIGHT else 0
        val height = if (barPxPerMeter > 0f) pixels / barPxPerMeter else barPanel.size.height
        val z = -settings.distance + if (menuOpen) 0.45f else 0.25f
        barPanel.setPose(rigPose.compose(Pose(Vector3(0f, barBottom + height / 2, z))))
        // Shortcut keys just above the toolbar (and the menu, when open)
        keysPanel?.takeIf { keyboardShown }?.let { k ->
            val h = if (barPxPerMeter > 0f) KEYS_HEIGHT / barPxPerMeter else k.size.height
            k.setPose(rigPose.compose(Pose(Vector3(0f, barBottom + height + 0.015f + h / 2, z))))
        }
        // Gestures under the toolbar, out of the way of the screens and the menu
        gesturesPanel?.takeIf { gesturesOpen }?.let { g ->
            val h = if (barPxPerMeter > 0f) GESTURES_HEIGHT / barPxPerMeter else g.size.height
            g.setPose(rigPose.compose(Pose(Vector3(0f, barBottom - 0.03f - h / 2, -settings.distance + 0.25f))))
        }
        if (isHosted) {
            val appPose = rigPose.compose(appLocalPose())
            session.scene.mainPanelEntity.setPose(appPose)
            // The Refresh button just above the app's window, facing the same way
            refreshPanel?.takeIf { refreshShown }?.let { r ->
                val h = if (barPxPerMeter > 0f) REFRESH_HEIGHT / barPxPerMeter else r.size.height
                // The system draws the app's window scaled up (1.76× on the puck): its size alone
                // is short of what's seen
                val window = session.scene.mainPanelEntity
                val appHeight = (window.size.height.takeIf { it > 0f } ?: settings.appHeight) * window.getScale()
                r.setPose(appPose.compose(Pose(Vector3(0f, appHeight / 2 + 0.03f + h / 2, 0f))))
            }
        }
    }

    private fun screenCenterY() = 0.05f + settings.heightOffset
    private fun screenHeight() = settings.panelWidth * 9f / 16f

    /** Places both screens, curved toward the viewer, with the handle above them. */
    private fun layoutPanels() {
        if (!sceneReady) return
        val w = settings.panelWidth
        val angle = Math.toRadians(settings.curveDegrees.toDouble()).toFloat()
        val d = settings.distance
        val y = screenCenterY()
        val single = panels.count { !it.off } == 1
        panels.forEach { p ->
            if (single) {
                // One screen: straight ahead
                p.entity.setPose(Pose(Vector3(0f, y, -d), Quaternion.Identity))
                p.entity.setScale(w / QUAD_WIDTH)
                return@forEach
            }
            val side = if (p.isLeft) -1 else 1
            // The inner edges meet at z = -d; each screen turns toward the viewer about its inner edge
            val x = side * (0.01f + w / 2 * cos(angle))
            val z = -d + w / 2 * sin(angle)
            p.entity.setPose(Pose(Vector3(x, y, z), yawQuat(-side * angle)))
            p.entity.setScale(w / QUAD_WIDTH)
        }
        handle.setPose(handleLocalPose())
        applyRig()
    }

    private fun handleLocalPose() =
        Pose(Vector3(0f, screenCenterY() + screenHeight() / 2 + 0.08f, -settings.distance + 0.02f))

    /** Both hands pinching, held for a moment, recenters. */
    private fun checkHands(now: Long) {
        if (!handTracking) return
        val left = runCatching { Hand.left(session) }.getOrNull()
        val right = runCatching { Hand.right(session) }.getOrNull()
        checkTwoFingerPinch("left", left, now)
        checkTwoFingerPinch("right", right, now)
        val both = recenterPinch(left) && recenterPinch(right)
        if (both) bothPinchedLast = now
        // Tracking drops a hand for a moment now and then: a short gap while a hand is lost
        // doesn't end the hold, but a tracked hand that isn't pinching ends it at once
        val handLost = !isTracked(left) || !isTracked(right)
        if (!both && (!handLost || now - bothPinchedLast > 400)) {
            bothPinchedSince = 0
            bothPinchFired = false
            return
        }
        if (!both) return
        if (bothPinchedSince == 0L) bothPinchedSince = now
        if (!bothPinchFired && now - bothPinchedSince > 1000) {
            bothPinchFired = true
            panels.forEach { it.cancelGesture() }
            recenter("both hands pinched and held")
        }
    }

    // ---- Scroll and right-click: two fingers on the puck's touchpad, or a two-finger pinch ----

    // The screen each pointer (puck, left hand, right hand) is over, if it's one of ours
    private val pointerPanel = HashMap<String, StreamPanel>()

    private fun pointerKey(event: InputEvent) =
        if (event.source == InputEvent.Source.MOUSE) "mouse" else event.pointerType.toString()

    private var lastRayLog = 0L

    private fun trackPointer(event: InputEvent, panel: StreamPanel, onIt: Boolean) {
        val key = pointerKey(event)
        val now = SystemClock.elapsedRealtime()
        // The puck's ray starts at your head; when it doesn't, the pointer frame has drifted
        if (event.source == InputEvent.Source.MOUSE) {
            headPose()?.translation?.let { head ->
                if ((event.origin - head).length > 0.1f) noteDrift("puck ray starts ${"%.2f".format((event.origin - head).length)} m from your head")
            }
        }
        if (now - lastRayLog > 2000) {
            lastRayLog = now
            val head = headPose()?.translation
            Log.d(TAG, "ray debug: $key origin ${event.origin} dir ${event.direction} head $head " +
                "origin-head ${head?.let { "%.2f m".format((event.origin - it).length) }}")
            event.hitInfoList.firstOrNull { it.inputEntity == panel.entity }?.let { hit ->
                val m = hit.transform
                val d = m.data
                val p = hit.hitPosition
                val colMajor = p?.let { floatArrayOf(
                    d[0] * it.x + d[4] * it.y + d[8] * it.z + d[12],
                    d[1] * it.x + d[5] * it.y + d[9] * it.z + d[13],
                    d[2] * it.x + d[6] * it.y + d[10] * it.z + d[14]).joinToString { v -> "%.3f".format(v) } }
                val rowMajor = p?.let { floatArrayOf(
                    d[0] * it.x + d[1] * it.y + d[2] * it.z + d[3],
                    d[4] * it.x + d[5] * it.y + d[6] * it.z + d[7],
                    d[8] * it.x + d[9] * it.y + d[10] * it.z + d[11]).joinToString { v -> "%.3f".format(v) } }
                Log.d(TAG, "ray debug: hit $p data ${d.joinToString { "%.3f".format(it) }} col [$colMajor] row [$rowMajor] " +
                    "entity t ${panel.entity.getPose(Space.ACTIVITY).translation} r ${panel.entity.getPose(Space.ACTIVITY).rotation} " +
                    "scale ${panel.entity.getScale(Space.ACTIVITY)}")
            }
        }
        when {
            event.action == InputEvent.Action.HOVER_EXIT -> if (pointerPanel[key] === panel) pointerPanel.remove(key)
            onIt && (event.action == InputEvent.Action.HOVER_MOVE || event.action == InputEvent.Action.HOVER_ENTER ||
                event.action == InputEvent.Action.DOWN) -> pointerPanel[key] = panel
        }
    }

    private fun watchTouchpad() {
        val available = ShellHelper.available()
        Log.i(TAG, "touchpad: shizuku ${if (available) "available" else "not running"}")
        if (available) shell.withService { s ->
            touchpadOwner = this
            Log.i(TAG, "touchpad: " + s.watchTouchpad(touchpadListener))
        }
    }

    private var touchpadScroll = 0f
    private var touchpadHScroll = 0f

    private val touchpadListener = object : ITouchpadListener.Stub() {
        override fun onScroll(dx: Float, dy: Float) {
            main.post {
                if (handleGrabPoint != null) {
                    // Holding the pill: a second finger sliding away pushes the screens back
                    handleTouchDepth += -dy * TOUCHPAD_DEPTH
                    handleMoved = true
                    updateHandleDrag()
                    return@post
                }
                val panel = (if (settings.puckPcMouse) mousePanel() else pointerPanel["mouse"]) ?: return@post
                // Natural, like a phone: content follows the fingers
                touchpadScroll += dy * TOUCHPAD_SCROLL
                touchpadHScroll += -dx * TOUCHPAD_SCROLL
                touchpadScroll = panel.flushScroll(touchpadScroll, vertical = true)
                touchpadHScroll = panel.flushScroll(touchpadHScroll, vertical = false)
            }
        }

        override fun onTwoFingerTap() {
            main.post { mousePanel()?.rightClick() }
        }

        override fun onOneFinger(action: Int, dx: Float, dy: Float) {
            if (action != 1) Log.d(TAG, "puck finger ${if (action == 0) "down" else "up"} (pc mouse ${settings.puckPcMouse})")
            main.post { if (settings.puckPcMouse) puckFinger(action, dx, dy) }
        }
    }

    // ---- Puck touchpad as the PC's own mouse: relative moves, so it can't drift off the screens ----

    private var fingerDownAt = 0L
    private var fingerMoved = 0f
    private var lastTapAt = 0L
    private var puckDragging = false
    /** Where the PC's cursor is on the one screen streaming, when the app knows; host pixels. */
    private var puckCursor: Pair<Float, Float>? = null
    private var puckMoveX = 0f
    private var puckMoveY = 0f

    /** The screen the puck's input goes to: the one it points at, else the last one used. */
    private fun mousePanel() = pointerPanel["mouse"] ?: lastHoverPanel?.takeIf { !it.off } ?: primaryPanel()

    private fun puckFinger(action: Int, dx: Float, dy: Float) {
        val panel = mousePanel() ?: return
        val now = SystemClock.elapsedRealtime()
        when (action) {
            0 -> {
                fingerDownAt = now
                fingerMoved = 0f
                // Tap, then touch again straight away: drag
                if (now - lastTapAt < DOUBLE_TAP_MS) {
                    puckDragging = true
                    panel.pressLeft()
                }
            }
            1 -> {
                fingerMoved += hypot(dx, dy)
                // Faster swipes cover more of the screen
                val gain = PUCK_MOUSE_GAIN * (1f + min(hypot(dx, dy) / 40f, 2f))
                puckMoveX += dx * gain
                puckMoveY += dy * gain
                // One screen: the PC may have other monitors that aren't streamed, so the cursor
                // stays on this one: placed exactly, held at its edges
                if (panels.count { !it.off } == 1) {
                    val (cx, cy) = puckCursor ?: (settings.width / 2f to settings.height / 2f)
                    val nx = (cx + puckMoveX).coerceIn(0f, settings.width - 1f)
                    val ny = (cy + puckMoveY).coerceIn(0f, settings.height - 1f)
                    puckMoveX = 0f
                    puckMoveY = 0f
                    if (nx.toInt() != cx.toInt() || ny.toInt() != cy.toInt()) {
                        panel.call { mousePosition(nx.toInt(), ny.toInt(), settings.width, settings.height) }
                    }
                    puckCursor = nx to ny
                    return
                }
                puckCursor = null
                val mx = puckMoveX.toInt()
                val my = puckMoveY.toInt()
                if (mx != 0 || my != 0) {
                    panel.call { mouseMove(mx, my) }
                    puckMoveX -= mx
                    puckMoveY -= my
                }
            }
            2 -> {
                if (puckDragging) {
                    puckDragging = false
                    panel.endPress()
                } else if (now - fingerDownAt < TAP_MS && fingerMoved < TAP_SLOP) {
                    panel.pressLeft()
                    panel.endPress()
                    lastTapAt = now
                }
            }
        }
    }

    /**
     * Where a pointer ray really starts. The system can report pointer rays in a frame shifted
     * from the one the screens and tracking use (a hand's ray half a meter above the hand), while
     * it draws its dot from the real one: a hand's ray starts at its palm and the puck's at your
     * head, so a start far from those is moved back, keeping the ray's direction.
     */
    private fun pointerOrigin(event: InputEvent): Vector3 {
        val real = when (event.source) {
            InputEvent.Source.MOUSE -> headPose()?.translation
            InputEvent.Source.HANDS -> palmPosition(runCatching {
                if (event.pointerType == InputEvent.Pointer.LEFT) Hand.left(session) else Hand.right(session)
            }.getOrNull())
            else -> null
        } ?: return event.origin
        val gap = (event.origin - real).length
        if (gap < POINTER_ORIGIN_SLACK) return event.origin
        val now = SystemClock.elapsedRealtime()
        if (now - lastOriginFixLog > 10_000) {
            lastOriginFixLog = now
            Log.i(TAG, "pointer ray (${event.source}) starts ${"%.2f".format(gap)} m off; using the tracked position")
        }
        return real
    }

    private var lastOriginFixLog = 0L

    /** The first screen that's on: it finds the PC, launches the session and plays the sound. */
    private fun primaryPanel() = panels.firstOrNull { !it.off }

    private fun screensLabel() = when (settings.screens) {
        SCREENS_LEFT -> "▭▯  Left only"
        SCREENS_RIGHT -> "▯▭  Right only"
        else -> "▭▭  Both screens"
    }

    /** Both screens, left only, right only: one screen streams half the data, handy away from home. */
    private fun cycleScreens() {
        settings.screens = (settings.screens + 1) % 3
        screensChip.text = screensLabel()
        applyScreens()
        status(screensLabel().substringAfter("  "))
    }

    /** The screens that stream: always just one when the PC can't stream two. */
    private fun effectiveScreens() = if (twoScreensAvailable()) settings.screens else SCREENS_LEFT

    private fun applyScreens() {
        if (panels.size < 2) return
        val before = primaryPanel()
        panels.first().setOff(effectiveScreens() == SCREENS_RIGHT)
        panels.last().setOff(effectiveScreens() == SCREENS_LEFT)
        layoutPanels()
        // The sound and the session move to the screen that's now first
        val after = primaryPanel()
        if (after !== before && after != null && after.startedOnce) after.restartNow()
    }

    private fun puckLabel() = if (settings.puckPcMouse) "◉  Puck: PC" else "◉  Puck: XR"

    private fun togglePuckMouse() {
        settings.puckPcMouse = !settings.puckPcMouse
        puckChip.text = puckLabel()
        status(if (settings.puckPcMouse) "Puck touchpad moves the PC's mouse" else "Puck touchpad moves the XR pointer")
    }

    private class HandGesture {
        var since = 0L
        var start: Vector3? = null
        var last: Vector3? = null
        var scrolling = false
        var scroll = 0f
        var hScroll = 0f
    }

    private val handGestures = mapOf("left" to HandGesture(), "right" to HandGesture())

    /** Thumb to index and middle together: a quick pinch right-clicks; pinch and move scrolls the screen pointed at. */
    private fun checkTwoFingerPinch(side: String, hand: Hand?, now: Long) {
        val g = handGestures.getValue(side)
        val tip = twoFingerPinchPoint(hand)
        // The system sees an index pinch in this too: keep it from clicking or dragging
        if (tip != null) pointedPanel(side)?.suppressHandPinch()
        if (tip == null) {
            if (g.since != 0L && !g.scrolling && now - g.since < 400) pointedPanel(side)?.rightClick()
            g.since = 0L; g.start = null; g.last = null; g.scrolling = false; g.scroll = 0f; g.hScroll = 0f
            return
        }
        if (g.since == 0L) {
            g.since = now; g.start = tip; g.last = tip
            return
        }
        val start = g.start ?: return
        if (!g.scrolling && (tip - start).length > 0.015f) g.scrolling = true
        val last = g.last ?: tip
        g.last = tip
        if (!g.scrolling) return
        val panel = pointedPanel(side) ?: return
        // Movement relative to the screens: up/down scrolls, sideways scrolls horizontally.
        // Natural, like grabbing the page: move up and the content moves up.
        val local = currentRigPose().rotation.inverse * (tip - last)
        g.scroll += -local.y * HAND_SCROLL
        g.hScroll += -local.x * HAND_SCROLL
        g.scroll = panel.flushScroll(g.scroll, vertical = true)
        g.hScroll = panel.flushScroll(g.hScroll, vertical = false)
    }

    /** The screen that hand points at; if the system doesn't say which hand a ray is, any hand ray. */
    private fun pointedPanel(side: String) =
        pointerPanel.entries.firstOrNull { it.key.equals(side, ignoreCase = true) }?.value
            ?: pointerPanel.entries.firstOrNull { it.key != "mouse" && it.key != "LEFT" && it.key != "RIGHT" }?.value

    /** Where the thumb meets index and middle together (activity space), while it does. */
    private fun twoFingerPinchPoint(hand: Hand?): Vector3? {
        val state = hand?.state?.value ?: return null
        if (state.trackingState != TrackingState.TRACKING) return null
        val thumb = state.handJoints[HandJointType.THUMB_TIP] ?: return null
        val middle = state.handJoints[HandJointType.MIDDLE_TIP]?.translation ?: return null
        val index = state.handJoints[HandJointType.INDEX_TIP]?.translation ?: return null
        val toIndex = (thumb.translation - index).length
        val toMiddle = (thumb.translation - middle).length
        // A plain index pinch leaves the middle finger 3+ cm off, as tracked
        if (toIndex > INDEX_PINCH || toMiddle > TWO_FINGER_MIDDLE) return null
        return runCatching {
            session.scene.perceptionSpace.transformPoseTo(thumb, session.scene.activitySpace).translation
        }.getOrNull()
    }

    private fun isTracked(hand: Hand?) = hand?.state?.value?.trackingState == TrackingState.TRACKING

    /** A firm index pinch with the hand raised in front of you, not resting at your side. */
    private fun recenterPinch(hand: Hand?): Boolean {
        if (!isPinching(hand, RECENTER_PINCH)) return false
        val palm = palmPosition(hand) ?: return false
        val head = headPose()?.translation ?: return true
        return palm.y > head.y - 0.45f
    }

    private fun isPinching(hand: Hand?, threshold: Float = INDEX_PINCH): Boolean {
        val state = hand?.state?.value ?: return false
        if (state.trackingState != TrackingState.TRACKING) return false
        val thumb = state.handJoints[HandJointType.THUMB_TIP]?.translation ?: return false
        val index = state.handJoints[HandJointType.INDEX_TIP]?.translation ?: return false
        val middle = state.handJoints[HandJointType.MIDDLE_TIP]?.translation ?: return false
        val toIndex = (thumb - index).length
        return toIndex < threshold && (thumb - middle).length > toIndex + 0.01f
    }

    // ---- Keyboard and wheel: keys go to the left display's session (the PC's own focus decides) ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !event.isFromKeyboard()) {
            if (event.action == KeyEvent.ACTION_UP) {
                when {
                    menuOpen -> setMenuOpen(false)
                    keyboardShown -> hideKeyboard()
                    isHosted -> backInApp()
                    else -> return super.dispatchKeyEvent(event)
                }
            }
            return true
        }
        // The on-screen keyboard sends backspace and enter as key presses to this window, past
        // the typing service: while keys go to the app, they edit its field here
        if (isHosted && keysToApp && event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) {
            val app = AppTypingService.instance
            if (app != null && typeKeyIntoApp(app, event)) return true
        }
        return sendKeyToPc(event) || super.dispatchKeyEvent(event)
    }

    /** Edits the app's field for a key from the on-screen keyboard; false when it isn't an edit. */
    private fun typeKeyIntoApp(app: AppTypingService, event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> if (down) app.backspaceApp()
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (down) app.sendApp()
            else -> {
                val c = event.getUnicodeChar(event.metaState)
                if (c == 0) return false
                if (down) app.appendApp(c.toChar().toString())
            }
        }
        return true
    }

    /**
     * Back, in the third-window app. The key comes to this window, which has the focus, so it
     * presses the app's own back, up or close button for it.
     */
    private fun backInApp() {
        val app = AppTypingService.instance ?: return status("Back needs the typing service: reopen the third window")
        val what = app.pressBackInApp()
        Log.i(TAG, "back: ${what ?: "no back button found"}")
        if (what == null) status("No back button on screen in ${appLabel(hostedApp ?: "")}")
    }

    /** Sends a key to the PC; Ctrl+Alt+R and Ctrl+Alt+M are ours. Safe from any thread. */
    private fun sendKeyToPc(event: KeyEvent): Boolean {
        // Only typing goes to the PC; buttons on the glasses and the puck (dimming, volume) stay
        // with the system
        if (!event.isFromKeyboard() && event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.isCtrlPressed && event.isAltPressed) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_R -> { if (down) main.post { recenter("Ctrl+Alt+R") }; return true }
                KeyEvent.KEYCODE_M -> { if (down) main.post { toggleMenu() }; return true }
            }
        }
        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            // Keyboards send characters with no key code this way
            event.characters?.let { chars -> panels.firstOrNull()?.call { text(chars) } }
            return true
        }
        var modifiers = 0
        if (event.isShiftPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_SHIFT.toInt()
        if (event.isCtrlPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_CTRL.toInt()
        if (event.isAltPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_ALT.toInt()
        if (event.isMetaPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_META.toInt()
        panels.firstOrNull()?.call { key(event.keyCode, event.deviceId, down, modifiers) }
        return true
    }

    private fun KeyEvent.isFromKeyboard() = device?.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC

    private fun tapKey(keyCode: Int) = combo(keyCode)

    /** Presses the keys in order, then releases them in reverse, with modifiers kept in step. */
    private fun combo(vararg keyCodes: Int) {
        val panel = panels.firstOrNull() ?: return
        val device = KeyCharacterMap.VIRTUAL_KEYBOARD
        var modifiers = 0
        keyCodes.forEach { code ->
            modifiers = modifiers or modifierOf(code)
            val m = modifiers
            panel.call { key(code, device, true, m) }
        }
        keyCodes.reversed().forEach { code ->
            modifiers = modifiers and modifierOf(code).inv()
            val m = modifiers
            panel.call { key(code, device, false, m) }
        }
    }

    private fun modifierOf(code: Int) = when (code) {
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyboardPacket.MODIFIER_SHIFT.toInt()
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> KeyboardPacket.MODIFIER_CTRL.toInt()
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> KeyboardPacket.MODIFIER_ALT.toInt()
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> KeyboardPacket.MODIFIER_META.toInt()
        else -> 0
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val panel = lastHoverPanel ?: panels.firstOrNull()
            if (v != 0f) panel?.call { scroll((v * 120).toInt()) }
            if (h != 0f) panel?.call { hscroll((h * 120).toInt()) }
            if (v != 0f || h != 0f) return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ---- One screen: SurfaceEntity + its stream process ----

    private inner class StreamPanel(
        val name: String,
        val serviceClass: Class<out StreamService>,
        side: Int,
    ) {
        val isLeft = side < 0
        val entity: SurfaceEntity = SurfaceEntity.create(
            session,
            Pose(),
            SurfaceEntity.Shape.Quad(FloatSize2d(QUAD_WIDTH, QUAD_HEIGHT)),
        )
        private val label = XrUi.text(this@XrStreamActivity, "$name: waiting", 18f).apply {
            background = XrUi.rounded(Color.argb(220, 20, 22, 28), 999f)
            gravity = Gravity.CENTER
            setPadding(30, 0, 30, 0)
        }
        private val labelEntity: PanelEntity

        var service: IStreamService? = null
        private var running = false
        var startedOnce = false
        var connecting = false
        var streamingSince = 0L  // when this stream last came up; 0 while it's down
        var poorSince = 0L  // when the connection turned poor; 0 while it's okay
        private var attempts = 0
        private var failingSince = 0L
        private val retry = Runnable { maybeStart() }

        // Ray gesture state
        var gesture = Gesture.IDLE
        private var downAt = 0L
        private var downX = 0
        private var downY = 0
        private var lastX = 0
        private var lastY = 0
        private var scrollRemainder = 0f
        private var hScrollRemainder = 0f
        var mouseButtonHeld = 0
            private set

        init {
            entity.parent = rig
            entity.addComponent(InteractableComponent.create(session, mainExecutor) { onRay(it) })
            labelEntity = PanelEntity.create(
                session, label, IntSize2d(900, 100), "$name-status",
                Pose(Vector3(0f, 0f, 0.01f)), entity,
            )
        }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                service = IStreamService.Stub.asInterface(binder)
                running = false
                maybeStart()
            }

            override fun onServiceDisconnected(component: ComponentName) {
                service = null
                running = false
                showLabel("$name: stream process died, restarting")
            }
        }

        fun bind() {
            bindService(Intent(this@XrStreamActivity, serviceClass), connection, Context.BIND_AUTO_CREATE)
        }

        fun dispose() {
            labelEntity.dispose()
            entity.dispose()
        }

        fun release() {
            main.removeCallbacks(retry)
            // No stop(): a new instance taking over may already be streaming through this
            // service; once nobody is bound the service ends its stream
            runCatching { unbindService(connection) }
            service = null
        }

        fun call(block: IStreamService.() -> Unit) {
            val s = service ?: return
            try {
                s.block()
            } catch (e: RemoteException) {
                LimeLog.warning("XR $name: ${e.message}")
            }
        }

        /** Turned off from the toolbar: no stream, nothing shown, saving its bandwidth. */
        var off = false
            private set

        fun setOff(value: Boolean) {
            off = value
            if (value) {
                main.removeCallbacks(retry)
                call { stop() }
                running = false
                connecting = false
                streamingSince = 0
                poorSince = 0
                endPress()
                entity.setEnabled(false)
                labelEntity.setEnabled(false)
            } else {
                entity.setEnabled(true)
                attempts = 0
                maybeStart()
            }
        }

        fun maybeStart() {
            main.removeCallbacks(retry)
            if (off) return
            val s = service ?: return
            if (running) return
            // Home or away: the left screen finds which of the PC's addresses answers first
            val primary = this === primaryPanel()
            if (primary && SystemClock.elapsedRealtime() - hostCheckedAt > 5_000) {
                if (!checkingHost) checkHost { maybeStart() }
                return
            }
            // The second session resumes the app the first one launched
            if (!primary && primaryPanel()?.startedOnce != true) {
                showLabel("$name: waiting for the left display")
                return
            }
            // One screen connects at a time: overlapping launches can hand one screen the other's
            // keys, which fails the encrypted handshake used away from home
            if (panels.any { it !== this && it.connecting }) {
                main.removeCallbacks(retry)
                main.postDelayed(retry, 1_000)
                return
            }
            val args = target.toArgs().apply {
                putString(StreamArgs.OUTPUT_NAME, if (isLeft) settings.leftOutput else settings.rightOutput)
                putInt(StreamArgs.WIDTH, settings.width)
                putInt(StreamArgs.HEIGHT, settings.height)
                putInt(StreamArgs.FPS, settings.fps)
                putInt(StreamArgs.BITRATE_KBPS, currentBitrateKbps())
                // One process plays the PC's sound
                putBoolean(StreamArgs.AUDIO, primary && settings.audio)
            }
            running = true
            connecting = true
            showLabel("$name: connecting")
            try {
                s.start(entity.getSurface(), args, callback)
            } catch (e: RemoteException) {
                running = false
                connecting = false
                scheduleRetry("start failed: ${e.message}")
            }
        }

        fun restartNow() {
            // Our own restart, not a drop: keep onTerminated from stepping the bitrate down again
            streamingSince = 0
            poorSince = 0
            call { stop() }
            running = false
            attempts = 0
            main.removeCallbacks(retry)
            main.postDelayed({ maybeStart() }, 500)
        }

        private fun scheduleRetry(why: String) {
            if (failingSince == 0L) failingSince = SystemClock.elapsedRealtime()
            val delayMs = min(15_000L, 2_000L shl min(attempts, 3))
            attempts++
            val longFail = SystemClock.elapsedRealtime() - failingSince > 30_000
            showLabel("$name: $why. ${if (longFail) "Still failing; " else ""}retrying in ${delayMs / 1000}s")
            main.removeCallbacks(retry)
            main.postDelayed(retry, delayMs)
        }

        private val callback = object : IStreamCallback.Stub() {
            override fun onStage(stage: String) = main.post { showLabel("$name: $stage") }.let { }

            override fun onStarted() = main.post {
                connecting = false
                streamingSince = SystemClock.elapsedRealtime()
                attempts = 0
                failingSince = 0
                labelEntity.setEnabled(false)
                val first = !startedOnce
                startedOnce = true
                if (first && this@StreamPanel === primaryPanel()) panels.filter { it !== this@StreamPanel }.forEach { it.maybeStart() }
            }.let { }

            override fun onTerminated(errorCode: Int, message: String) = main.post {
                running = false
                connecting = false
                if (off || refreshing) return@post
                // A stream that was up and dropped: likely the link couldn't carry it
                val dropped = streamingSince != 0L
                streamingSince = 0
                if (dropped && stepBitrate(-1, "$name dropped")) return@post
                scheduleRetry(message)
            }.let { }

            override fun onMessage(message: String) = main.post { status("$name: $message") }.let { }

            override fun onConnectionStatus(status: Int) = main.post {
                poorSince = if (status == MoonBridge.CONN_STATUS_POOR) {
                    lastPoorAt = SystemClock.elapsedRealtime()
                    if (poorSince == 0L) SystemClock.elapsedRealtime() else poorSince
                } else 0L
            }.let { }
        }

        private fun showLabel(text: String) {
            Log.i(TAG, text)
            label.text = text
            labelEntity.setEnabled(true)
        }

        // ---- Ray input ----
        // Mouse:    hover moves the cursor; pinch = click; pinch+move = drag
        // Touch:    hover moves the cursor; pinch = click; pinch+move = scroll; pinch held still = drag
        // Trackpad: cursor moves only with pinch+move (relative); pinch = click; pinch held still = drag

        private var handPinchSuppressed = false
        private var suppressedAt = 0L

        /** A two-finger pinch is under way: this hand's index pinch mustn't click or drag. */
        fun suppressHandPinch() {
            if (!handPinchSuppressed) endPress()
            handPinchSuppressed = true
            suppressedAt = SystemClock.elapsedRealtime()
        }

        private fun onRay(event: InputEvent) {
            val hit = event.hitInfoList.firstOrNull { it.inputEntity == entity }
            trackPointer(event, this, hit != null)
            // A new pinch long after the two-finger one ended: that pinch's release went missing
            if (handPinchSuppressed && event.action == InputEvent.Action.DOWN &&
                SystemClock.elapsedRealtime() - suppressedAt > 300) handPinchSuppressed = false
            if (handPinchSuppressed && event.source == InputEvent.Source.HANDS &&
                event.action != InputEvent.Action.HOVER_MOVE && event.action != InputEvent.Action.HOVER_ENTER &&
                event.action != InputEvent.Action.HOVER_EXIT
            ) {
                if (event.action == InputEvent.Action.UP || event.action == InputEvent.Action.CANCEL) {
                    handPinchSuppressed = false
                    gesture = Gesture.IDLE
                }
                return
            }
            if (hit == null) {
                if (event.action == InputEvent.Action.CANCEL || event.action == InputEvent.Action.UP) panels.forEach { it.endPress() }
                // A drag that leaves this screen carries on across the other one: both sessions
                // drive the PC's one mouse, so the button stays held
                else if (mouseButtonHeld != 0 && event.action == InputEvent.Action.MOVE) dragOnto(event)
                return
            }
            // While a button is held (pinch drag or the trackpad), the system keeps reporting this
            // screen, with no hit point once the ray leaves it, so follow the ray ourselves, onto
            // the other screen when it gets there
            if (mouseButtonHeld != 0 && event.action == InputEvent.Action.MOVE) {
                val own = rayToPixels(pointerOrigin(event), event.direction)
                if (own != null) {
                    lastHoverPanel = this
                    call { mousePosition(own.first, own.second, settings.width, settings.height) }
                } else {
                    dragOnto(event)
                }
                return
            }
            val releasing = event.action == InputEvent.Action.UP || event.action == InputEvent.Action.CANCEL
            val hitPosition = hit.hitPosition
            if (hitPosition == null || (releasing && mouseButtonHeld == 0 && gesture == Gesture.IDLE)) {
                // A release after a drag crossed screens can come with no hit point, or land on the
                // other screen: let go of the button wherever it's held
                if (releasing) panels.forEach { it.endPress() }
                return
            }
            // Our own crossing of the pointer ray with the screen: the system's hit position can
            // drift off it after the origin moves at startup, mirrored on the two screens
            val (x, y) = rayToPixels(pointerOrigin(event), event.direction) ?: toPixels(hitPosition)
            lastHoverPanel = this
            // Pointing in mouse mode puts the PC's cursor here: the puck carries on from it
            if (settings.pointerMode == POINTER_MOUSE && !(event.source == InputEvent.Source.MOUSE && settings.puckPcMouse)) {
                puckCursor = x.toFloat() to y.toFloat()
            }
            val w = settings.width
            val h = settings.height
            // The puck is driving the PC's mouse directly: its XR pointer mustn't click too
            if (event.source == InputEvent.Source.MOUSE && settings.puckPcMouse) return
            if (event.source == InputEvent.Source.MOUSE) {
                when (event.action) {
                    InputEvent.Action.DOWN -> {
                        if (keysToApp) setKeysToApp(false)
                        call { mousePosition(x, y, w, h) }
                        pressButton()
                    }
                    InputEvent.Action.UP, InputEvent.Action.CANCEL -> endPress()
                    else -> call { mousePosition(x, y, w, h) }
                }
                return
            }
            val mode = settings.pointerMode
            when (event.action) {
                InputEvent.Action.HOVER_MOVE, InputEvent.Action.HOVER_ENTER ->
                    if (gesture == Gesture.IDLE && mode != POINTER_TRACKPAD) call { mousePosition(x, y, w, h) }
                InputEvent.Action.DOWN -> {
                    if (keysToApp) setKeysToApp(false)
                    gesture = Gesture.PENDING
                    downAt = SystemClock.elapsedRealtime()
                    downX = x; downY = y; lastX = x; lastY = y
                    scrollRemainder = 0f
                    hScrollRemainder = 0f
                    if (mode != POINTER_TRACKPAD) call { mousePosition(x, y, w, h) }
                }
                InputEvent.Action.MOVE -> {
                    when (gesture) {
                        Gesture.PENDING -> {
                            val moved = hypot((x - downX).toFloat(), (y - downY).toFloat()) > w * DRAG_SLOP
                            val held = SystemClock.elapsedRealtime() - downAt > settings.scrollHoldMs
                            when {
                                moved -> gesture = when (mode) {
                                    POINTER_MOUSE -> { pressButton(); Gesture.DRAG }
                                    POINTER_TOUCH -> Gesture.SCROLL
                                    else -> Gesture.TRACK
                                }
                                // Mouse: holding still changes nothing; scroll is the middle pinch
                                held && mode != POINTER_MOUSE -> gesture = when (mode) {
                                    POINTER_TOUCH -> { pressButton(); Gesture.DRAG }
                                    else -> { pressButton(); Gesture.TRACK }
                                }
                            }
                        }
                        Gesture.DRAG -> call { mousePosition(x, y, w, h) }
                        Gesture.SCROLL -> scrollBy(x, y, natural = mode == POINTER_TOUCH)
                        Gesture.TRACK -> {
                            val s = settings.trackpadSpeed
                            val dx = ((x - lastX) * s).roundToInt()
                            val dy = ((y - lastY) * s).roundToInt()
                            if (dx != 0 || dy != 0) call { mouseMove(dx, dy) }
                        }
                        Gesture.IDLE -> if (mode != POINTER_TRACKPAD) call { mousePosition(x, y, w, h) }
                    }
                    lastX = x
                    lastY = y
                }
                InputEvent.Action.UP -> {
                    if (gesture == Gesture.PENDING) {
                        val button = takeButton()
                        call { mouseButton(true, button) }
                        call { mouseButton(false, button) }
                    }
                    endPress()
                }
                InputEvent.Action.CANCEL -> endPress()
                else -> Unit
            }
        }


        private fun dragOnto(event: InputEvent) {
            for (other in panels) {
                if (other === this) continue
                val (x, y) = other.rayToPixels(pointerOrigin(event), event.direction) ?: continue
                other.call { mousePosition(x, y, settings.width, settings.height) }
                lastHoverPanel = other
                return
            }
        }

        /** Where a ray (activity space) crosses this screen, in host pixels; null if it misses. */
        fun rayToPixels(origin: Vector3, direction: Vector3): Pair<Int, Int>? {
            val pose = entity.getPose(Space.ACTIVITY)
            val scale = entity.getScale(Space.ACTIVITY)
            val inverse = pose.inverse
            val o = inverse.transformPoint(origin)
            val d = Pose(Vector3(), inverse.rotation).transformPoint(direction)
            if (abs(d.z) < 1e-5f) return null
            val t = -o.z / d.z
            if (t <= 0f) return null
            val u = ((o.x + d.x * t) / scale / QUAD_WIDTH + 0.5f)
            val v = (0.5f - (o.y + d.y * t) / scale / QUAD_HEIGHT)
            // A little slack past the edges so the gap between the screens doesn't drop the drag
            if (u < -0.05f || u > 1.05f || v < -0.05f || v > 1.05f) return null
            return (u.coerceIn(0f, 1f) * (settings.width - 1)).toInt() to
                (v.coerceIn(0f, 1f) * (settings.height - 1)).toInt()
        }

        /** A notch (120) per 3% of the screen height. Natural: content follows the hand, like a touchscreen. */
        private fun scrollBy(x: Int, y: Int, natural: Boolean) {
            val sign = if (natural) -1f else 1f
            scrollRemainder += sign * (lastY - y) * 120f / (settings.height * 0.03f)
            hScrollRemainder += -sign * (lastX - x) * 120f / (settings.width * 0.03f)
            val v = scrollRemainder.toInt()
            if (abs(v) >= 30) {
                call { scroll(v) }
                scrollRemainder -= v
            }
            if (natural) {
                val hs = hScrollRemainder.toInt()
                if (abs(hs) >= 30) {
                    call { hscroll(hs) }
                    hScrollRemainder -= hs
                }
            }
        }

        /** Sends whole wheel steps of [amount] (120 = one notch); returns what's left over. */
        fun flushScroll(amount: Float, vertical: Boolean): Float {
            val steps = amount.toInt()
            if (abs(steps) < 30) return amount
            if (vertical) call { scroll(steps) } else call { hscroll(steps) }
            return amount - steps
        }

        fun rightClick() {
            val button = MouseButtonPacket.BUTTON_RIGHT.toInt()
            call { mouseButton(true, button) }
            call { mouseButton(false, button) }
        }

        fun pressLeft() = pressButton()

        private fun pressButton() {
            mouseButtonHeld = takeButton()
            val button = mouseButtonHeld
            call { mouseButton(true, button) }
        }

        private fun takeButton() = MouseButtonPacket.BUTTON_LEFT.toInt()

        fun endPress() {
            if (mouseButtonHeld != 0) {
                val button = mouseButtonHeld
                call { mouseButton(false, button) }
                mouseButtonHeld = 0
            }
            gesture = Gesture.IDLE
        }

        fun cancelGesture() = endPress()

        /** Hit position (activity space) to host pixels on this panel's display. */
        private fun toPixels(hitPosition: Vector3): Pair<Int, Int> {
            val pose = entity.getPose(Space.ACTIVITY)
            val scale = entity.getScale(Space.ACTIVITY)
            val local = pose.inverse.transformPoint(hitPosition)
            val u = (local.x / scale / QUAD_WIDTH + 0.5f).coerceIn(0f, 1f)
            val v = (0.5f - local.y / scale / QUAD_HEIGHT).coerceIn(0f, 1f)
            return (u * (settings.width - 1)).toInt() to (v * (settings.height - 1)).toInt()
        }
    }

    private enum class Gesture { IDLE, PENDING, DRAG, SCROLL, TRACK }

    companion object {
        const val EXTRA_NO_AUTOCONNECT = "com.limelight.xr.NO_AUTOCONNECT"
        const val EXTRA_HOSTED_APP = "hosted_app"
        const val EXTRA_NO_THIRD_WINDOW = "com.limelight.xr.NO_THIRD_WINDOW"
        private const val APP_PX_PER_METER = 1600f
        private const val SYSTEM_PX_PER_METER = 2550f  // what the system's own windows measure
        private const val TAG = "MoonlightXR"
        private const val HEAD_TRACKING = "android.permission.HEAD_TRACKING"
        private const val HAND_TRACKING = "android.permission.HAND_TRACKING"
        private const val DRAG_SLOP = 0.012f
        private const val BAR_WIDTH = 1850
        private const val BAR_HEIGHT = 230
        private const val TOOLBAR_RADIUS = 44f  // squircle-ish, not pills
        private const val MENU_HEIGHT = 980
        private const val GESTURES_WIDTH = 1500
        private const val KEYS_WIDTH = 1500
        private const val KEYS_HEIGHT = 96
        private const val GESTURES_HEIGHT = 470
        private const val PUCK_MOUSE_GAIN = 0.5f  // PC pixels per touchpad unit (25 per mm), before speed-up
        private const val TAP_MS = 250L
        private const val TAP_SLOP = 50f  // touchpad units
        private const val DOUBLE_TAP_MS = 300L
        private const val TOUCHPAD_SCROLL = 1.2f  // wheel units per touchpad unit (25 per mm)
        private const val HAND_SCROLL = 8000f  // wheel units per meter: a notch per 1.5 cm
        private const val TOUCHPAD_DEPTH = 0.002f  // meters per touchpad unit (25 per mm) of finger centroid
        private const val HANDLE_PUSH_GAIN = 3f  // screen distance per meter the hand pushes along the ray
        private const val INDEX_PINCH = 0.03f  // thumb to index tip, as tracked, when pinched
        private const val TWO_FINGER_MIDDLE = 0.028f  // thumb to middle tip, as tracked, touching
        private const val RECENTER_PINCH = 0.025f  // firmer, so resting hands don't recenter
        private const val FOLLOW_START = 0.15f  // meters you move off before the screens start to follow
        private const val FOLLOW_STOP = 0.03f
        /** The activity whose listener the shared touchpad reader reports to. */
        private var touchpadOwner: XrStreamActivity? = null
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REFRESH_WIDTH = 420
        private const val REFRESH_HEIGHT = 140
        private const val ORIGIN_JUMP = 0.2f  // meters the head must seem to jump for an origin change to count
        private const val WAKE_MS = 60L  // the app's screen resumes in this, before we're back on top
        private const val COVER_POLL_MS = 300L  // how often to check for the app's screen over its main one closing
        private const val CARRY_MS = 5000L  // how long a refresh's carried placement stays good
        private const val STREAM_KEEP_MS = 8000L  // the stream processes held through a refresh
        // Handed from a host to the one replacing it on a refresh
        private var carriedRig: Pose? = null
        private var carriedOffset = Pose()
        private var carriedFor: String? = null
        private var carriedAt = 0L
        private var keeperShell: ShellHelper? = null
        /** A shell helper connection that outlives any one activity, for the step back on top after a refresh. */
        fun keeper(context: Context) = keeperShell ?: ShellHelper(context) { msg -> Log.i(TAG, msg) }.also { keeperShell = it }
        /** Shorter than this, detecting the turn takes longer than the delay anyway. */
        const val MIN_TURN_DELAY_MS = 1000L
        /** How far a pointer ray may start from the hand or head before it's taken as shifted. */
        const val POINTER_ORIGIN_SLACK = 0.15f
        const val SCREENS_BOTH = 0
        const val SCREENS_LEFT = 1
        const val SCREENS_RIGHT = 2
        private const val MAX_WALK_SPEED = 3f  // m/s
        private const val RIG_SETTLE_MS = 1_200L
        private val AWAY_STEPS = listOf(31_000, 20_000, 12_000, 8_000, 5_000)  // kbps per screen, high to low
        private const val FOLLOW_LEAD = 0.6f  // seconds of walking velocity to aim ahead by
        private const val HEIGHT_START = 0.12f  // meters your head rises or drops before the screens follow
        private const val HEIGHT_DELAY_MS = 500L  // ...and for how long, so step bob never counts
        private const val HEIGHT_SMOOTHING = 0.8f  // seconds: longer than a step, so the bob averages out
        private const val HEIGHT_STOP = 0.01f  // meters: followed all the way, not stopped short
        private const val WALK_SPEED = 0.35f  // m/s of steady walking before the heading follows it
        private const val QUAD_WIDTH = 1.4f
        private const val QUAD_HEIGHT = QUAD_WIDTH * 9f / 16f
        const val POINTER_MOUSE = 0
        const val POINTER_TOUCH = 1
        const val POINTER_TRACKPAD = 2
        private val POINTER_HINTS = listOf(
            "Mouse: pinch and move drags, hold still to scroll",
            "Touch: pinch and move scrolls, hold still to drag",
            "Trackpad: pinch and move moves the cursor, hold still to drag",
        )

        private fun yawQuat(yawRadians: Float) = Quaternion(0f, sin(yawRadians / 2), 0f, cos(yawRadians / 2))

        /** Heading of the pose's forward (-Z) direction about +Y, in radians. */
        private fun yawOf(pose: Pose): Float {
            val forward = Pose(Vector3(0f, 0f, 0f), pose.rotation).transformPoint(Vector3(0f, 0f, -1f))
            return atan2(-forward.x, -forward.z)
        }

        private fun angleDiff(a: Float, b: Float): Float {
            var d = a - b
            while (d > Math.PI) d -= (2 * Math.PI).toFloat()
            while (d < -Math.PI) d += (2 * Math.PI).toFloat()
            return d
        }

        private fun lerp(a: Vector3, b: Vector3, t: Float) =
            Vector3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)

        /** Whether launching the app should go straight to the last streamed PC and app. */
        @JvmStatic
        fun shouldAutoConnect(context: Context, intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_NO_AUTOCONNECT, false) != true && HostTarget.load(context) != null
    }
}

/** The PC, paired identity and app the panels stream; saved so the next launch reconnects. */
data class HostTarget(
    val host: String,
    val port: Int,
    val httpsPort: Int,
    val uniqueId: String,
    val serverCert: ByteArray?,
    val appName: String,
    val appId: Int,
    val pcName: String,
) {
    fun toArgs() = Bundle().apply {
        putString(StreamArgs.HOST, host)
        putInt(StreamArgs.PORT, port)
        putInt(StreamArgs.HTTPS_PORT, httpsPort)
        putString(StreamArgs.UNIQUE_ID, uniqueId)
        putByteArray(StreamArgs.SERVER_CERT, serverCert)
        putString(StreamArgs.APP_NAME, appName)
        putInt(StreamArgs.APP_ID, appId)
    }

    fun save(context: Context) {
        prefs(context).edit()
            .putString("host", host).putInt("port", port).putInt("httpsPort", httpsPort)
            .putString("uniqueId", uniqueId)
            .putString("serverCert", serverCert?.let { Base64.encodeToString(it, Base64.NO_WRAP) })
            .putString("appName", appName).putInt("appId", appId).putString("pcName", pcName)
            .apply()
    }

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("xr_last_target", Context.MODE_PRIVATE)

        fun fromIntent(intent: Intent): HostTarget? {
            val host = intent.getStringExtra(Game.EXTRA_HOST) ?: return null
            return HostTarget(
                host,
                intent.getIntExtra(Game.EXTRA_PORT, NvHTTP.DEFAULT_HTTP_PORT),
                intent.getIntExtra(Game.EXTRA_HTTPS_PORT, 0),
                intent.getStringExtra(Game.EXTRA_UNIQUEID) ?: return null,
                intent.getByteArrayExtra(Game.EXTRA_SERVER_CERT),
                intent.getStringExtra(Game.EXTRA_APP_NAME) ?: "",
                intent.getIntExtra(Game.EXTRA_APP_ID, 0),
                intent.getStringExtra(Game.EXTRA_PC_NAME) ?: host,
            )
        }

        fun load(context: Context): HostTarget? {
            val p = prefs(context)
            val host = p.getString("host", null) ?: return null
            return HostTarget(
                host, p.getInt("port", NvHTTP.DEFAULT_HTTP_PORT), p.getInt("httpsPort", 0),
                p.getString("uniqueId", null) ?: return null,
                p.getString("serverCert", null)?.let { Base64.decode(it, Base64.NO_WRAP) },
                p.getString("appName", "") ?: "", p.getInt("appId", 0), p.getString("pcName", host) ?: host,
            )
        }
    }
}


/** MoonlightXR's own settings, separate from Moonlight's stream preferences. */
class XrSettings(context: Context) {
    private val p = context.getSharedPreferences("xr_settings", Context.MODE_PRIVATE)

    var leftOutput: String
        get() = p.getString("leftOutput", "") ?: ""
        set(v) = p.edit().putString("leftOutput", v).apply()
    var rightOutput: String
        get() = p.getString("rightOutput", "") ?: ""
        set(v) = p.edit().putString("rightOutput", v).apply()

    /**
     * The displays the PC's Sunshine lists for paired clients, from the last check; empty when it
     * doesn't list them (stock Sunshine: one screen), null before the first check.
     */
    var hostDisplays: List<String>?
        get() = p.getString("hostDisplays", null)?.let { s -> if (s.isEmpty()) emptyList() else s.split('\n') }
        set(v) = p.edit().putString("hostDisplays", v?.joinToString("\n")).apply()
    var width: Int
        get() = p.getInt("width", 2560)
        set(v) = p.edit().putInt("width", v).apply()
    var height: Int
        get() = p.getInt("height", 1440)
        set(v) = p.edit().putInt("height", v).apply()
    var fps: Int
        get() = p.getInt("fps", 60)
        set(v) = p.edit().putInt("fps", v).apply()
    var bitrateKbps: Int
        get() = p.getInt("bitrateKbps", 40_000)
        set(v) = p.edit().putInt("bitrateKbps", v).apply()

    /** Away from home, the last bitrate per screen that held up; starts at 12 Mbps. */
    var awayBitrateKbps: Int
        get() = p.getInt("awayBitrateKbps", 12_000)
        set(v) = p.edit().putInt("awayBitrateKbps", v).apply()
    var audio: Boolean
        get() = p.getBoolean("audio", true)
        set(v) = p.edit().putBoolean("audio", v).apply()
    var walking: Boolean
        get() = p.getBoolean("walking", true)
        set(v) = p.edit().putBoolean("walking", v).apply()
    /** Which screens stream: SCREENS_BOTH, SCREENS_LEFT or SCREENS_RIGHT. */
    var screens: Int
        get() = p.getInt("screens", 0)
        set(v) = p.edit().putInt("screens", v).apply()

    /** The puck's touchpad moves the PC's mouse directly instead of the XR pointer. */
    var puckPcMouse: Boolean
        get() = p.getBoolean("puckPcMouse", false)
        set(v) = p.edit().putBoolean("puckPcMouse", v).apply()
    var pointerMode: Int
        get() = p.getInt("pointerMode", 0)
        set(v) = p.edit().putInt("pointerMode", v).apply()
    var trackpadSpeed: Float
        get() = p.getFloat("trackpadSpeed", 1.5f)
        set(v) = p.edit().putFloat("trackpadSpeed", v).apply()
    var scrollHoldMs: Long
        get() = p.getInt("scrollHoldMs", 400).toLong()
        set(v) = p.edit().putInt("scrollHoldMs", v.toInt()).apply()

    // Layout
    var distance: Float
        get() = p.getFloat("distance", 1.6f)
        set(v) = p.edit().putFloat("distance", v).apply()
    var panelWidth: Float
        get() = p.getFloat("panelWidth", 1.4f)
        set(v) = p.edit().putFloat("panelWidth", v).apply()
    var curveDegrees: Int
        get() = p.getInt("curveDegrees", 12)
        set(v) = p.edit().putInt("curveDegrees", v).apply()
    var heightOffset: Float
        get() = p.getFloat("heightOffset", 0f)
        set(v) = p.edit().putFloat("heightOffset", v).apply()

    var thirdApp: String?
        get() = p.getString("thirdApp", null)
        set(v) = p.edit().putString("thirdApp", v).apply()
    var appWidth: Float
        get() = p.getFloat("appWidth", 0.9f)
        set(v) = p.edit().putFloat("appWidth", v).apply()
    var appHeight: Float
        get() = p.getFloat("appHeight", 0.66f)
        set(v) = p.edit().putFloat("appHeight", v).apply()
    /** Where the user dragged the third window, relative to the rig; null for the default spot. */
    var appPose: Pose?
        get() = loadPose("app")
        set(v) = savePose("app", v)

    /** Where the user dragged the screens, relative to where they were looking at the time. */
    var rigOffset: Pose?
        get() = loadPose("rig")
        set(v) = savePose("rig", v)

    // Upright poses: position and heading
    private fun loadPose(key: String): Pose? {
        if (!p.contains("${key}X")) return null
        val yaw = p.getFloat("${key}Yaw", 0f)
        return Pose(
            Vector3(p.getFloat("${key}X", 0f), p.getFloat("${key}Y", 0f), p.getFloat("${key}Z", 0f)),
            Quaternion(0f, sin(yaw / 2), 0f, cos(yaw / 2)),
        )
    }

    private fun savePose(key: String, v: Pose?) {
        val e = p.edit()
        if (v == null) {
            e.remove("${key}X").remove("${key}Y").remove("${key}Z").remove("${key}Yaw")
        } else {
            val f = Pose(Vector3(), v.rotation).transformPoint(Vector3(0f, 0f, -1f))
            e.putFloat("${key}X", v.translation.x).putFloat("${key}Y", v.translation.y)
                .putFloat("${key}Z", v.translation.z).putFloat("${key}Yaw", atan2(-f.x, -f.z))
        }
        e.apply()
    }

    fun resetLayout() {
        p.edit().remove("distance").remove("panelWidth").remove("curveDegrees").remove("heightOffset")
            .remove("turnDegrees").remove("turnDelayMs").apply()
    }

    /** Walking: how far the head turns from the screens' heading before they turn to follow. */
    var turnAngleDegrees: Int
        get() = p.getInt("turnDegrees", 35)
        set(v) = p.edit().putInt("turnDegrees", v).apply()
    var turnDelayMs: Long
        get() = p.getInt("turnDelayMs", 1500).toLong().coerceAtLeast(XrStreamActivity.MIN_TURN_DELAY_MS)
        set(v) = p.edit().putInt("turnDelayMs", v.toInt()).apply()
    val turnDegrees get() = Math.toRadians(turnAngleDegrees.toDouble()).toFloat()
}
