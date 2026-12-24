package com.limelight.xr

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * In third-window mode MoonlightXR's scene sits on top of the hosted app in the app's own
 * task, with a window that can't take focus, so no window gets the keyboard. This service sees
 * every key first and sends it where the user last pointed: the PC (through [keySink]) or the
 * hosted app, whose focused text field it edits through accessibility.
 *
 * The app may not report back text we set (Teams doesn't), so we keep our own copy and only
 * take the field's text when it shows something we didn't put there.
 */
class AppTypingService : AccessibilityService() {

    private var buffer = ""

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = hostedPackage ?: return
        if (event?.packageName != pkg) return
        // A tap or focus change inside the app means the user is working there now
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
            // Not scrolls or selections: apps make those on their own (carousels, players)
            event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
        ) {
            // A text field tapped or focused: the keyboard can open for it by itself
            onAppTouched?.invoke(event.source?.isEditable == true)
        }
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val pkg = hostedPackage ?: return false
        if (keySink?.invoke(event) == true) return true
        val window = windows.firstOrNull { it.root?.packageName == pkg } ?: return false
        // The app holds focus itself (one of its screens is on top): it gets keys normally
        if (window.isFocused) return false
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

        val edit = when (event.keyCode) {
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> true
            else -> event.getUnicodeChar(event.metaState) != 0
        }
        if (!edit) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true

        val current = currentText() ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> setAppText(current.dropLast(1))
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (event.isShiftPressed) setAppText(current + "\n") else sendApp()
            else -> setAppText(current + event.getUnicodeChar(event.metaState).toChar())
        }
        return true
    }

    private fun currentText(): String? {
        val box = findBox() ?: return null
        val reported = if (box.isShowingHintText) "" else box.text?.toString().orEmpty()
        if (reported.isNotEmpty() && reported != buffer) buffer = reported
        return buffer
    }

    /** Types [text] at the end of the app's field (the on-screen keyboard's path). */
    fun appendApp(text: String): Boolean = currentText()?.let { setAppText(it + text) } ?: false

    fun backspaceApp(): Boolean = currentText()?.let { setAppText(it.dropLast(1)) } ?: false

    /**
     * Sets the app's field to what it already holds. Typing into it moves the focus off our
     * toolbar and back to the host window, which is where the keyboard then stays.
     */
    fun touchApp(): Boolean {
        currentText()?.let { return setAppText(it) }
        // No field to find (the app's tree can be out of date): any action on the app may do
        // it; accessibility focus on its window changes nothing the user sees
        val root = appRoot() ?: return false.also { Log.d(TAG, "touch app: no app window") }
        root.refresh()
        val ok = root.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        Log.d(TAG, "touch app: no text field; accessibility focus ${if (ok) "ok" else "refused"}")
        return ok
    }

    /** Replaces the hosted app's text field contents. */
    fun setAppText(text: String): Boolean {
        val box = findBox() ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) buffer = text
        return ok
    }

    /** Presses the app's Send button, or the field's IME action. */
    fun sendApp(): Boolean {
        val root = appRoot() ?: return false
        val button = findNode(root) { n ->
            n.isClickable && n.isVisibleToUser &&
                n.contentDescription?.toString()?.startsWith("Send", ignoreCase = true) == true
        }
        val ok = button?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ?: findBox()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            ?: false
        if (ok) buffer = ""
        return ok
    }

    /**
     * Clicks the app's own back (or up, or close) button, as a back key can't reach it: the
     * host on top has the focus. Returns what it clicked, or null when there's none.
     */
    fun pressBackInApp(): String? {
        val root = appRoot() ?: return null
        val names = listOf("navigate up", "back", "go back", "close", "dismiss")
        val node = findNode(root) { n ->
            val said = (n.contentDescription ?: n.text)?.toString()?.trim()?.lowercase() ?: return@findNode false
            n.isVisibleToUser && (n.isClickable || n.parent?.isClickable == true) &&
                names.any { said == it || said.startsWith("$it ") || said.startsWith("$it,") }
        } ?: run {
            // What there was instead, to match against next time
            val seen = mutableListOf<String>()
            fun walk(n: AccessibilityNodeInfo) {
                if (n.isClickable && n.isVisibleToUser) (n.contentDescription ?: n.text)?.let { seen += it.toString() }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            walk(root)
            Log.d(TAG, "back: buttons on screen: ${seen.take(30)}")
            return null
        }
        val target = if (node.isClickable) node else node.parent
        return if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            (node.contentDescription ?: node.text).toString() else null
    }

    private fun appRoot(): AccessibilityNodeInfo? {
        val pkg = hostedPackage ?: return null
        return windows.firstOrNull { it.root?.packageName == pkg }?.root
    }

    private fun findBox(): AccessibilityNodeInfo? {
        val root = appRoot() ?: return null
        val box = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: findNode(root) { it.isEditable && it.isVisibleToUser }
        box?.refresh()
        return box
    }

    private fun findNode(node: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (match(node)) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> findNode(child, match)?.let { return it } }
        }
        return null
    }

    companion object {
        private const val TAG = "MoonlightXR"

        @Volatile var instance: AppTypingService? = null

        /** Set while MoonlightXR is hosted in this app's task; null turns the service off. */
        @Volatile var hostedPackage: String? = null

        /** Gets each key first; returns true when it went to the PC. */
        @Volatile var keySink: ((KeyEvent) -> Boolean)? = null

        /** Called (on the service's thread) when the user taps or focuses something in the app. */
        @Volatile var onAppTouched: ((editable: Boolean) -> Unit)? = null
    }
}
