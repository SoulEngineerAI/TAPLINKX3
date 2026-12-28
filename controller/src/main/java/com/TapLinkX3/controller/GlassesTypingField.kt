package com.TapLinkX3.controller

import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText

/**
 * The phone's text field for typing on the glasses. Text waits here until Send, so when the field
 * is empty the soft keyboard's delete key has nothing to remove; it then deletes on the glasses
 * instead through [onDeleteWhenEmpty].
 */
class GlassesTypingField(context: Context) : EditText(context) {
    var onDeleteWhenEmpty: (() -> Unit)? = null

    private fun deleteOnGlassesIfEmpty(): Boolean {
        if (!text.isNullOrEmpty()) return false
        onDeleteWhenEmpty?.invoke()
        return true
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            // Most soft keyboards delete through this call.
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0 && afterLength == 0 && deleteOnGlassesIfEmpty()) return true
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun deleteSurroundingTextInCodePoints(
                    beforeLength: Int,
                    afterLength: Int
            ): Boolean {
                if (beforeLength > 0 && afterLength == 0 && deleteOnGlassesIfEmpty()) return true
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }

            // Others, and an empty field on some keyboards, send a DEL key event instead.
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                    if (text.isNullOrEmpty()) {
                        if (event.action == KeyEvent.ACTION_DOWN) onDeleteWhenEmpty?.invoke()
                        return true
                    }
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    // A hardware or Bluetooth keyboard's Backspace arrives here rather than through the IME.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DEL && deleteOnGlassesIfEmpty()) return true
        return super.onKeyDown(keyCode, event)
    }
}
