package com.limelight.xr

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import kotlin.system.exitProcess

/**
 * Shizuku user service: runs as the shell user (uid 2000), which may start activities into
 * another app's task. That's how MoonlightXR's scene ends up on top of the third-window app,
 * making the app's window the Full Space main panel.
 */
class ShellHelperService(@Suppress("UNUSED_PARAMETER") context: Context) : IShellHelper.Stub() {

    init {
        HiddenApiBypass.addHiddenApiExemptions("")
    }

    override fun destroy() = exitProcess(0)

    override fun hostIn(pkg: String, hostComponent: String): String = try {
        val host = ComponentName.unflattenFromString(hostComponent)
        var task = settledTask(pkg)
        var out = am("start", "--task", task.id.toString(), "-n", hostComponent, "--es", "hosted_app", pkg)
        // A cold start can still clear the task under us (its splash opens the main screen with
        // CLEAR_TASK): check, and attach again over whatever settled
        for (attempt in 1..2) {
            Thread.sleep(1_500)
            if (tasks(50).firstOrNull { it.id == task.id }?.top == host) break
            task = settledTask(pkg)
            out = "re-attached: " + am("start", "--task", task.id.toString(), "-n", hostComponent, "--es", "hosted_app", pkg)
        }
        "ok: task ${task.id} over ${task.top?.shortClassName}; $out"
    } catch (t: Throwable) {
        Log.e(TAG, "hostIn failed", t)
        "failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    /** Waits for pkg's task to show one of its real screens for a moment, not a splash or trampoline. */
    private fun settledTask(pkg: String): TaskSnapshot {
        val deadline = System.currentTimeMillis() + 20_000
        var stableKey = ""
        var stableSince = 0L
        while (System.currentTimeMillis() < deadline) {
            val t = tasks(50).firstOrNull { it.top?.packageName == pkg }
            val passing = t?.top?.className?.let { TRANSIENT_SCREEN.containsMatchIn(it) } ?: true
            val key = if (passing) "" else "${t!!.id}/${t.top?.className}"
            if (key.isNotEmpty() && key == stableKey) {
                // Attach almost at once, so the app is hardly seen before we hide it until it has
                // its size. If it then opens another screen over us, onPause puts us back on top
                if (System.currentTimeMillis() - stableSince > 300) return t!!
            } else {
                stableKey = key
                stableSince = System.currentTimeMillis()
            }
            Thread.sleep(100)
        }
        throw IllegalStateException("$pkg didn't settle into a task")
    }

    override fun hasTask(pkg: String): Boolean =
        runCatching { tasks(50).any { it.top?.packageName == pkg } }.getOrDefault(false)

    override fun rehost(taskId: Int, hostComponent: String): String = try {
        val top = tasks(1).firstOrNull()
        val host = ComponentName.unflattenFromString(hostComponent)
        when {
            top?.id != taskId -> "skipped: task ${top?.id} is in front"
            top.top == host -> "skipped: already on top"
            else -> {
                // FLAG_ACTIVITY_REORDER_TO_FRONT: move the existing instance up, don't add one
                "rehosted over ${top.top?.shortClassName}: " +
                    am("start", "--task", taskId.toString(), "-f", "0x00020000", "-n", hostComponent)
            }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "rehost failed", t)
        "rehost failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    override fun enableAccessibility(component: String, running: Boolean): String = try {
        val current = shell("settings", "get", "secure", "enabled_accessibility_services").trim()
        val list = current.takeUnless { it == "null" || it.isEmpty() }?.split(':').orEmpty()
        if (component in list && running) {
            "already enabled"
        } else if (component in list) {
            val others = list - component
            shell("settings", "put", "secure", "enabled_accessibility_services", others.joinToString(":").ifEmpty { "null" })
            Thread.sleep(300)
            shell("settings", "put", "secure", "enabled_accessibility_services", (others + component).joinToString(":"))
            shell("settings", "put", "secure", "accessibility_enabled", "1")
            "re-enabled (it wasn't running)"
        } else {
            shell("settings", "put", "secure", "enabled_accessibility_services", (list + component).joinToString(":"))
            shell("settings", "put", "secure", "accessibility_enabled", "1")
            "enabled"
        }
    } catch (t: Throwable) {
        "failed: ${t.message}"
    }
    override fun taskActivities(taskId: Int): List<String> = try {
        // "* Hist  #1: ActivityRecord{abc u0 pkg/.Activity t813 ...}", top first
        val record = Regex("""\bHist +#\d+: ActivityRecord\{\S+ u\d+ (\S+) t(\d+)""")
        shell("dumpsys", "activity", "activities").lineSequence()
            .mapNotNull { record.find(it) }
            .filter { it.groupValues[2] == taskId.toString() }
            .map { it.groupValues[1] }
            .toList()
    } catch (t: Throwable) {
        emptyList()
    }

    override fun hostAgain(taskId: Int, pkg: String, hostComponent: String): String = try {
        am("start", "--task", taskId.toString(), "-n", hostComponent, "--es", "hosted_app", pkg)
    } catch (t: Throwable) {
        "hostAgain failed: ${t.message}"
    }

    @Volatile private var touchpadThread: Thread? = null

    @Synchronized
    override fun watchTouchpad(listener: ITouchpadListener): String {
        stopTouchpad()
        val device = touchpadDevice() ?: return "no touchpad found"
        val thread = Thread({ readTouchpad(device, listener) }, "touchpad")
        touchpadThread = thread
        thread.start()
        return "watching ${device.path}"
    }

    @Synchronized
    override fun stopTouchpad() {
        touchpadThread?.interrupt()
        touchpadThread = null
    }

    /** The touchpad's /dev/input node. Sysfs names aren't readable by the shell user; getevent asks the device. */
    private fun touchpadDevice(): java.io.File? {
        var path: String? = null
        for (line in shell("getevent", "-i").lines()) {
            line.trim().let {
                if (it.startsWith("add device")) path = it.substringAfter(": ").trim()
                else if (it.startsWith("name:") && it.contains("\"$TOUCHPAD_NAME\"")) return path?.let { p -> java.io.File(p) }
            }
        }
        return null
    }

    /**
     * Raw multitouch events: two fingers that move together scroll; two fingers lifted quickly
     * without moving are a tap. One finger is left to the system, which drives the pointer with it.
     */
    private fun readTouchpad(device: java.io.File, listener: ITouchpadListener) {
        val slots = HashMap<Int, FloatArray>()  // slot -> [x, y]
        val active = HashSet<Int>()
        var slot = 0
        var two = false
        var scrolling = false
        var startedAt = 0L
        var startX = 0f; var startY = 0f; var lastX = 0f; var lastY = 0f
        var one = false
        var oneX = 0f; var oneY = 0f
        Log.i(TAG, "touchpad reader started on ${device.path}")
        val event = ByteArray(24)  // struct input_event on 64-bit: timeval(16) type(2) code(2) value(4)
        try {
            java.io.FileInputStream(device).use { input ->
                val buffer = java.nio.ByteBuffer.wrap(event).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                // A blocked read ignores the interrupt, so a replaced reader stops at its next event
                while (touchpadThread === Thread.currentThread()) {
                    var read = 0
                    while (read < 24) {
                        val n = input.read(event, read, 24 - read)
                        if (n < 0) { Log.w(TAG, "touchpad reader: end of input"); return }
                        read += n
                    }
                    val type = buffer.getShort(16).toInt()
                    val code = buffer.getShort(18).toInt()
                    val value = buffer.getInt(20)
                    when {
                        type == EV_ABS && code == ABS_MT_SLOT -> slot = value
                        type == EV_ABS && code == ABS_MT_TRACKING_ID -> if (value < 0) active -= slot else active += slot
                        type == EV_ABS && code == ABS_MT_POSITION_X -> slots.getOrPut(slot) { FloatArray(2) }[0] = value.toFloat()
                        type == EV_ABS && code == ABS_MT_POSITION_Y -> slots.getOrPut(slot) { FloatArray(2) }[1] = value.toFloat()
                        type == EV_SYN && code == SYN_REPORT -> {
                            val now = System.currentTimeMillis()
                            // One finger, before any second one joins: reported for the PC-mouse mode
                            if (active.size == 1 && !two) {
                                val p = slots[active.first()]
                                if (p != null) {
                                    if (!one) {
                                        one = true; oneX = p[0]; oneY = p[1]
                                        listener.onOneFinger(0, 0f, 0f)
                                    } else if (p[0] != oneX || p[1] != oneY) {
                                        listener.onOneFinger(1, p[0] - oneX, p[1] - oneY)
                                        oneX = p[0]; oneY = p[1]
                                    }
                                }
                            } else if (one) {
                                one = false
                                listener.onOneFinger(2, 0f, 0f)
                            }
                            if (active.size >= 2) {
                                val points = active.mapNotNull { slots[it] }
                                val x = points.map { it[0] }.average().toFloat()
                                val y = points.map { it[1] }.average().toFloat()
                                if (!two) {
                                    two = true; scrolling = false; startedAt = now
                                    startX = x; startY = y; lastX = x; lastY = y
                                } else {
                                    if (!scrolling && kotlin.math.hypot(x - startX, y - startY) > SCROLL_SLOP) {
                                        scrolling = true
                                        lastX = x; lastY = y
                                    }
                                    if (scrolling && (x != lastX || y != lastY)) {
                                        listener.onScroll(x - lastX, y - lastY)
                                        lastX = x; lastY = y
                                    }
                                }
                            } else if (active.isEmpty() && two) {
                                if (!scrolling && now - startedAt < TAP_MS) listener.onTwoFingerTap()
                                two = false
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "touchpad reader stopped: $t")
        } finally {
            Log.i(TAG, "touchpad reader done (current: ${touchpadThread === Thread.currentThread()})")
        }
    }

    private class TaskSnapshot(val id: Int, val top: ComponentName?)

    private fun tasks(max: Int): List<TaskSnapshot> {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
        val getTasks = atm.javaClass.methods.first { it.name == "getTasks" && it.parameterTypes.size == 4 }
        val info = Class.forName("android.app.TaskInfo")
        return (getTasks.invoke(atm, max, false, false, -1) as List<*>).map {
            TaskSnapshot(info.getField("taskId").getInt(it), info.getField("topActivity").get(it) as ComponentName?)
        }
    }

    private fun am(vararg args: String) = shell("am", *args)

    private fun shell(vararg args: String): String {
        val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        return out
    }

    companion object {
        private const val TAG = "MoonlightXR"
        private const val TOUCHPAD_NAME = "IQS9150"
        // Screens apps pass through on the way to their real one
        private val TRANSIENT_SCREEN = Regex("splash|launcher|trampoline", RegexOption.IGNORE_CASE)
        private const val EV_SYN = 0
        private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_MT_SLOT = 0x2f
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39
        private const val SCROLL_SLOP = 60f  // touchpad units (25 per mm) before two fingers scroll
        private const val TAP_MS = 300
    }
}

/** App side of [ShellHelperService]: binds through Shizuku, asking for its permission once. */
class ShellHelper(private val context: Context, private val log: (String) -> Unit) {

    private var service: IShellHelper? = null
    private val pending = mutableListOf<(IShellHelper) -> Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = IShellHelper.Stub.asInterface(binder)
            service = s
            shared = s
            val actions = pending.toList()
            pending.clear()
            actions.forEach { runInBackground(s, it) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) bind() else log("Shizuku permission denied")
    }

    /** Runs [action] on a background thread once the helper is bound. False if Shizuku isn't running. */
    fun withService(action: (IShellHelper) -> Unit): Boolean {
        if (!available()) return false
        // Shizuku tells only the first connection in a process when the helper is ready, and the
        // hosted activity binds right after the one that launched it: share the connection
        (service ?: shared?.takeIf { it.asBinder().isBinderAlive })?.let { runInBackground(it, action); return true }
        pending += action
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            bind()
        } else {
            log("Approve MoonlightXR in the Shizuku prompt")
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.requestPermission(REQUEST_CODE)
        }
        return true
    }

    fun release() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        runCatching { Shizuku.unbindUserService(args(), connection, false) }
    }

    private fun runInBackground(s: IShellHelper, action: (IShellHelper) -> Unit) {
        Thread {
            runCatching { action(s) }.onFailure {
                Log.w("MoonlightXR", "Shizuku helper call failed", it)
                log("Shizuku helper: ${it.message}")
            }
        }.start()
    }

    private fun bind() = Shizuku.bindUserService(args(), connection)

    private fun args(): Shizuku.UserServiceArgs {
        val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        return Shizuku.UserServiceArgs(ComponentName(context.packageName, ShellHelperService::class.java.name))
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(com.limelight.BuildConfig.DEBUG)
            // A new install replaces a helper still running from the old one
            .version((updated / 1000 % Int.MAX_VALUE).toInt())
    }

    companion object {
        private const val REQUEST_CODE = 47

        @Volatile private var shared: IShellHelper? = null

        fun available() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }
}
