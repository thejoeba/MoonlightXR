package com.limelight.xr

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * Invisible text target for the system keyboard. Nothing is kept here: committed text goes to
 * the host as UTF-8, and edits the keyboard makes (composing, backspace) become key presses, so
 * the host's own text field stays the only copy.
 */
class KeyCaptureView(
    context: Context,
    private val sendText: (String) -> Unit,
    private val sendKey: (keyCode: Int) -> Unit,
) : View(context) {

    // Text the keyboard is still composing, already typed on the host
    private var composing = ""

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // A visible-password field: no suggestions or autocorrect rewriting what was already sent
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        composing = ""
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString())
                composing = ""
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString())
                return true
            }

            override fun finishComposingText(): Boolean {
                composing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { sendKey(KeyEvent.KEYCODE_DEL) }
                repeat(afterLength) { sendKey(KeyEvent.KEYCODE_FORWARD_DEL) }
                return true
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                sendKey(KeyEvent.KEYCODE_ENTER)
                return true
            }

            // Lets keyboards that backspace via surrounding text see something to delete
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = " ".repeat(minOf(n, 1))
            override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""
        }
    }

    /** Turns the host's copy of the composing text into [next] with backspaces and typing. */
    private fun replaceComposing(next: String) {
        val common = composing.commonPrefixWith(next).length
        repeat(composing.length - common) { sendKey(KeyEvent.KEYCODE_DEL) }
        val add = next.substring(common)
        if (add.isNotEmpty()) {
            // Enter is a key on the host, not text
            add.split('\n').forEachIndexed { i, part ->
                if (i > 0) sendKey(KeyEvent.KEYCODE_ENTER)
                if (part.isNotEmpty()) sendText(part)
            }
        }
        composing = next
    }

    fun show() {
        requestFocus()
        imm().showSoftInput(this, InputMethodManager.SHOW_FORCED)
    }

    fun hide() {
        imm().hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    private fun imm() = context.getSystemService(InputMethodManager::class.java)
}
