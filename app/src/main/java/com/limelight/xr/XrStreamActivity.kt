package com.limelight.xr

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.xr.arcore.ArDevice
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.InputEvent
import androidx.xr.scenecore.InteractableComponent
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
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
import kotlin.math.sin

/**
 * Full Space scene with one panel per host display. Each panel's stream runs in its own
 * process ([LeftStreamService], [RightStreamService]); this activity owns the panels' Surfaces,
 * the "rig" that carries them while walking, and all input.
 */
class XrStreamActivity : ComponentActivity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: Session
    private lateinit var rig: Entity
    private lateinit var target: HostTarget
    private lateinit var settings: XrSettings
    private val panels = mutableListOf<StreamPanel>()
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private lateinit var rightClickButton: Button

    // Rig placement, in activity space
    private var walking = true
    private var headTracking = false
    private var rigPos = Vector3(0f, 0f, 0f)
    private var rigYaw = 0f
    private var targetYaw = 0f
    private var turnedSince = 0L
    private var rigInitialized = false

    private var headless: HeadlessStreamTest? = null
    private var rightClickArmed = false
    private var lastHoverPanel: StreamPanel? = null

    private val headTrackingPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) enableHeadTracking() else status("Head tracking denied: walking mode off")
        }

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

        setContentView(buildControlBar())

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
            session.scene.mainPanelEntity.sizeInPixels = IntSize2d(1500, 150)
            rig = Entity.create(session, "rig", Pose(), session.scene.activitySpace)
            Log.i(TAG, "scene ready")
            panels += StreamPanel("Left", LeftStreamService::class.java, -1, audio = true)
            panels += StreamPanel("Right", RightStreamService::class.java, 1, audio = false)
            Log.i(TAG, "panels created")
        } catch (t: Throwable) {
            Log.e(TAG, "scene setup failed", t)
            status("Scene setup failed: $t")
            return
        }
        panels.forEach { it.bind() }

        if (checkSelfPermission(HEAD_TRACKING) == PackageManager.PERMISSION_GRANTED) {
            enableHeadTracking()
        } else {
            headTrackingPermission.launch(HEAD_TRACKING)
        }
        lifecycleScope.launch {
            var last = SystemClock.elapsedRealtime()
            while (true) {
                delay(16)
                val now = SystemClock.elapsedRealtime()
                updateRig((now - last) / 1000f, now)
                last = now
            }
        }
    }

    override fun onDestroy() {
        headless?.stop()
        main.removeCallbacksAndMessages(null)
        panels.forEach { it.release() }
        super.onDestroy()
    }

    // ---- Control bar (the activity's own main panel) ----

    private fun buildControlBar(): View {
        statusView = TextView(this).apply {
            setTextColor(Color.rgb(200, 230, 200))
            textSize = 16f
            setPadding(24, 0, 24, 0)
            text = "${target.pcName}: ${target.appName}"
        }
        fun button(label: String, onClick: (Button) -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick(this) }
        }
        modeButton = button(modeLabel()) { toggleMode() }
        rightClickButton = button("Right-click next") {
            rightClickArmed = !rightClickArmed
            it.text = if (rightClickArmed) "Right-click armed" else "Right-click next"
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(24, 24, 28))
            setPadding(16, 8, 16, 8)
            addView(button("Recenter") { recenter() })
            addView(modeButton)
            addView(rightClickButton)
            addView(button("Reconnect") { panels.forEach { p -> p.restartNow() } })
            addView(button("Displays…") { showDisplaySettings() })
            addView(button("PCs") {
                startActivity(Intent(this@XrStreamActivity, PcView::class.java).putExtra(EXTRA_NO_AUTOCONNECT, true))
            })
            addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun status(text: String) {
        Log.i(TAG, text)
        statusView.text = text
    }

    private fun modeLabel() = if (walking) "Mode: walking" else "Mode: fixed"

    private fun toggleMode() {
        walking = !walking
        settings.walking = walking
        modeButton.text = modeLabel()
        if (walking && !headTracking) status("Walking mode needs head tracking")
    }

    @SuppressLint("SetTextI18n")
    private fun showDisplaySettings() {
        fun field(hint: String, value: String, numeric: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
        }
        val left = field("Left display (e.g. DP-1)", settings.leftOutput)
        val right = field("Right display (e.g. DP-2)", settings.rightOutput)
        val width = field("Width", settings.width.toString(), true)
        val height = field("Height", settings.height.toString(), true)
        val fps = field("FPS", settings.fps.toString(), true)
        val mbps = field("Mbps per display", (settings.bitrateKbps / 1000).toString(), true)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            listOf(left, right, width, height, fps, mbps).forEach { addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle("Displays")
            .setView(form)
            .setPositiveButton("Save and reconnect") { _, _ ->
                settings.leftOutput = left.text.toString().trim()
                settings.rightOutput = right.text.toString().trim()
                settings.width = width.text.toString().toIntOrNull() ?: settings.width
                settings.height = height.text.toString().toIntOrNull() ?: settings.height
                settings.fps = fps.text.toString().toIntOrNull() ?: settings.fps
                settings.bitrateKbps = (mbps.text.toString().toIntOrNull() ?: (settings.bitrateKbps / 1000)) * 1000
                panels.forEach { it.restartNow() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Rig: follows head position, and heading lazily, while walking ----

    private fun enableHeadTracking() {
        headTracking = runCatching {
            session.configure(session.config.copy(deviceTracking = DeviceTrackingMode.LAST_KNOWN))
            true
        }.getOrElse {
            status("Head tracking unavailable: ${it.message}")
            false
        }
    }

    private fun headPose(): Pose? {
        if (!headTracking) return null
        return runCatching {
            val device = ArDevice.getInstance(session).state.value.devicePose
            session.scene.perceptionSpace.transformPoseTo(device, session.scene.activitySpace)
        }.getOrNull()
    }

    private fun recenter() {
        val head = headPose() ?: return applyRig()
        rigPos = head.translation
        rigYaw = yawOf(head)
        targetYaw = rigYaw
        turnedSince = 0
        applyRig()
    }

    private fun updateRig(dt: Float, now: Long) {
        if (!rigInitialized) {
            rigInitialized = headPose() != null || !headTracking
            if (rigInitialized) recenter()
            return
        }
        if (!walking) return
        val head = headPose() ?: return
        val follow = 1f - exp(-dt / 0.25f)
        rigPos = lerp(rigPos, head.translation, follow)

        val headYaw = yawOf(head)
        if (abs(angleDiff(headYaw, targetYaw)) > settings.turnDegrees) {
            if (turnedSince == 0L) turnedSince = now
            if (now - turnedSince > settings.turnDelayMs) {
                targetYaw = headYaw
                turnedSince = 0
            }
        } else {
            turnedSince = 0
        }
        rigYaw += angleDiff(targetYaw, rigYaw) * (1f - exp(-dt / 0.3f))
        applyRig()
    }

    private fun applyRig() {
        val rigPose = Pose(rigPos, yawQuat(rigYaw))
        rig.setPose(rigPose)
        session.scene.mainPanelEntity.setPose(rigPose.compose(Pose(Vector3(0f, -0.62f, -1.4f))))
    }

    // ---- Keyboard and wheel: keys go to the left display's session (the PC's own focus decides) ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !event.isFromKeyboard()) return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down && event.isCtrlPressed && event.isAltPressed && event.keyCode == KeyEvent.KEYCODE_R) {
            recenter()
            return true
        }
        if (event.action == KeyEvent.ACTION_MULTIPLE) return super.dispatchKeyEvent(event)
        var modifiers = 0
        if (event.isShiftPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_SHIFT.toInt()
        if (event.isCtrlPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_CTRL.toInt()
        if (event.isAltPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_ALT.toInt()
        if (event.isMetaPressed) modifiers = modifiers or KeyboardPacket.MODIFIER_META.toInt()
        panels.first().call { key(event.keyCode, event.deviceId, down, modifiers) }
        return true
    }

    private fun KeyEvent.isFromKeyboard() = device?.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f) {
                (lastHoverPanel ?: panels.first()).call { scroll((v * 120).toInt()) }
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ---- One panel: SurfaceEntity + its stream process ----

    private inner class StreamPanel(
        val name: String,
        val serviceClass: Class<out StreamService>,
        side: Int,
        val audio: Boolean,
    ) {
        val isLeft = side < 0
        val quadWidth = 1.4f
        val quadHeight = quadWidth * 9f / 16f
        val entity: SurfaceEntity = SurfaceEntity.create(
            session,
            Pose(),
            SurfaceEntity.Shape.Quad(FloatSize2d(quadWidth, quadHeight)),
        )
        private val label = TextView(this@XrStreamActivity).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(200, 20, 20, 24))
            gravity = Gravity.CENTER
            textSize = 18f
            text = "$name: waiting"
        }
        private val labelEntity: PanelEntity

        var service: IStreamService? = null
        private var running = false
        var startedOnce = false
        private var attempts = 0
        private var failingSince = 0L
        private val retry = Runnable { maybeStart() }

        // Ray gesture state
        private var gesture = Gesture.IDLE
        private var downAt = 0L
        private var downX = 0
        private var downY = 0
        private var scrollLastY = 0
        private var scrollRemainder = 0f
        private var mouseButtonHeld = 0

        init {
            val yaw = -12f * side
            val angle = Math.toRadians(yaw.toDouble()).toFloat()
            Log.i(TAG, "$name: surface created")
            entity.parent = rig
            entity.setPose(Pose(Vector3(side * 0.74f, 0.05f, -1.6f), yawQuat(angle)))
            Log.i(TAG, "$name: placed")
            entity.addComponent(MovableComponent.createSystemMovable(session, false))
            Log.i(TAG, "$name: movable")
            entity.addComponent(InteractableComponent.create(session, mainExecutor) { onRay(it) })
            Log.i(TAG, "$name: interactable")
            labelEntity = PanelEntity.create(
                session, label, IntSize2d(900, 110), "$name-status",
                Pose(Vector3(0f, 0f, 0.01f)), entity,
            )
            Log.i(TAG, "$name: label")
        }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                Log.i(TAG, "$name: service connected")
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
            Log.i(TAG, "$name: binding ${serviceClass.simpleName}")
            bindService(Intent(this@XrStreamActivity, serviceClass), connection, Context.BIND_AUTO_CREATE)
        }

        fun release() {
            call { stop() }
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

        fun maybeStart() {
            main.removeCallbacks(retry)
            val s = service ?: return
            if (running) return
            // The second session resumes the app the first one launched
            if (!isLeft && !panels.first().startedOnce) {
                showLabel("$name: waiting for the left display")
                return
            }
            val args = target.toArgs().apply {
                putString(StreamArgs.OUTPUT_NAME, if (isLeft) settings.leftOutput else settings.rightOutput)
                putInt(StreamArgs.WIDTH, settings.width)
                putInt(StreamArgs.HEIGHT, settings.height)
                putInt(StreamArgs.FPS, settings.fps)
                putInt(StreamArgs.BITRATE_KBPS, settings.bitrateKbps)
                putBoolean(StreamArgs.AUDIO, audio)
            }
            running = true
            showLabel("$name: connecting")
            try {
                s.start(entity.getSurface(), args, callback)
            } catch (e: RemoteException) {
                running = false
                scheduleRetry("start failed: ${e.message}")
            }
        }

        fun restartNow() {
            call { stop() }
            running = false
            attempts = 0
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
                attempts = 0
                failingSince = 0
                labelEntity.setEnabled(false)
                val first = !startedOnce
                startedOnce = true
                if (isLeft && first) panels.drop(1).forEach { it.maybeStart() }
            }.let { }

            override fun onTerminated(errorCode: Int, message: String) = main.post {
                running = false
                scheduleRetry(message)
            }.let { }

            override fun onMessage(message: String) = main.post { status("$name: $message") }.let { }
        }

        private fun showLabel(text: String) {
            Log.i(TAG, text)
            label.text = text
            labelEntity.setEnabled(true)
        }

        // ---- Ray input: pinch = click, pinch+move = drag, pinch held still = scroll ----

        private fun onRay(event: InputEvent) {
            val hit = event.hitInfoList.firstOrNull { it.inputEntity == entity }
            if (hit == null) {
                if (event.action == InputEvent.Action.CANCEL || event.action == InputEvent.Action.UP) endPress()
                return
            }
            val (x, y) = toPixels(hit.hitPosition ?: return)
            lastHoverPanel = this
            val w = settings.width
            val h = settings.height
            if (event.source == InputEvent.Source.MOUSE) {
                when (event.action) {
                    InputEvent.Action.DOWN -> {
                        call { mousePosition(x, y, w, h) }
                        mouseButtonHeld = takeButton()
                        call { mouseButton(true, mouseButtonHeld) }
                    }
                    InputEvent.Action.UP, InputEvent.Action.CANCEL -> endPress()
                    else -> call { mousePosition(x, y, w, h) }
                }
                return
            }
            when (event.action) {
                InputEvent.Action.HOVER_MOVE, InputEvent.Action.HOVER_ENTER ->
                    if (gesture == Gesture.IDLE) call { mousePosition(x, y, w, h) }
                InputEvent.Action.DOWN -> {
                    gesture = Gesture.PENDING
                    downAt = SystemClock.elapsedRealtime()
                    downX = x
                    downY = y
                    call { mousePosition(x, y, w, h) }
                }
                InputEvent.Action.MOVE -> when (gesture) {
                    Gesture.PENDING -> {
                        val slop = w * DRAG_SLOP
                        if (hypot((x - downX).toFloat(), (y - downY).toFloat()) > slop) {
                            mouseButtonHeld = takeButton()
                            call { mouseButton(true, mouseButtonHeld) }
                            call { mousePosition(x, y, w, h) }
                            gesture = Gesture.DRAG
                        } else if (SystemClock.elapsedRealtime() - downAt > settings.scrollHoldMs) {
                            gesture = Gesture.SCROLL
                            scrollLastY = y
                            scrollRemainder = 0f
                        }
                    }
                    Gesture.DRAG -> call { mousePosition(x, y, w, h) }
                    Gesture.SCROLL -> {
                        // A notch (120) per 3% of the panel height; hand up scrolls up
                        scrollRemainder += (scrollLastY - y) * 120f / (h * 0.03f)
                        scrollLastY = y
                        val send = scrollRemainder.toInt()
                        if (abs(send) >= 30) {
                            call { scroll(send) }
                            scrollRemainder -= send
                        }
                    }
                    Gesture.IDLE -> call { mousePosition(x, y, w, h) }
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

        private fun takeButton(): Int {
            if (!rightClickArmed) return MouseButtonPacket.BUTTON_LEFT.toInt()
            rightClickArmed = false
            rightClickButton.text = "Right-click next"
            return MouseButtonPacket.BUTTON_RIGHT.toInt()
        }

        private fun endPress() {
            if (mouseButtonHeld != 0) {
                val button = mouseButtonHeld
                call { mouseButton(false, button) }
                mouseButtonHeld = 0
            }
            gesture = Gesture.IDLE
        }

        /** Hit position (activity space) to host pixels on this panel's display. */
        private fun toPixels(hitPosition: Vector3): Pair<Int, Int> {
            val pose = entity.getPose(Space.ACTIVITY)
            val scale = entity.getScale(Space.ACTIVITY)
            val local = pose.inverse.transformPoint(hitPosition)
            val u = (local.x / scale / quadWidth + 0.5f).coerceIn(0f, 1f)
            val v = (0.5f - local.y / scale / quadHeight).coerceIn(0f, 1f)
            return (u * (settings.width - 1)).toInt() to (v * (settings.height - 1)).toInt()
        }
    }

    private enum class Gesture { IDLE, PENDING, DRAG, SCROLL }

    companion object {
        const val EXTRA_NO_AUTOCONNECT = "com.limelight.xr.NO_AUTOCONNECT"
        private const val TAG = "MoonlightXR"
        private const val HEAD_TRACKING = "android.permission.HEAD_TRACKING"
        private const val DRAG_SLOP = 0.012f

        private fun yawQuat(yawRadians: Float) = Quaternion(0f, sin(yawRadians / 2), 0f, cos(yawRadians / 2))

        /** Heading of the device's forward (-Z) direction about +Y, in radians. */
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
        get() = p.getString("leftOutput", "DP-1") ?: "DP-1"
        set(v) = p.edit().putString("leftOutput", v).apply()
    var rightOutput: String
        get() = p.getString("rightOutput", "DP-2") ?: "DP-2"
        set(v) = p.edit().putString("rightOutput", v).apply()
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
    var walking: Boolean
        get() = p.getBoolean("walking", true)
        set(v) = p.edit().putBoolean("walking", v).apply()
    val turnDegrees get() = Math.toRadians(p.getInt("turnDegrees", 35).toDouble()).toFloat()
    val turnDelayMs get() = p.getInt("turnDelayMs", 1500).toLong()
    val scrollHoldMs get() = p.getInt("scrollHoldMs", 400).toLong()
}
