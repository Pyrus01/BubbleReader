package com.bubblereader

import android.view.KeyEvent

interface VolumeKeyListener {
    fun onVolumeUp(): Boolean
    fun onVolumeDown(): Boolean
}

class VolumeKeyController {
    private var activeListener: VolumeKeyListener? = null

    fun registerListener(listener: VolumeKeyListener) {
        activeListener = listener
    }

    fun unregisterListener(listener: VolumeKeyListener) {
        if (activeListener === listener) {
            activeListener = null
        }
    }

    fun dispatchKeyDown(keyCode: Int): Boolean {
        val listener = activeListener ?: return false
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> listener.onVolumeUp()
            KeyEvent.KEYCODE_VOLUME_DOWN -> listener.onVolumeDown()
            else -> false
        }
    }

    fun dispatchKeyUp(keyCode: Int): Boolean {
        if (activeListener == null) return false
        return keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
    }
}
