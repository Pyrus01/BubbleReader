package com.bubblereader

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import com.bubblereader.ui.navigation.BubbleReaderNavGraph
import com.bubblereader.ui.theme.BubbleReaderTheme

val LocalVolumeKeyController = staticCompositionLocalOf<VolumeKeyController?> { null }

class MainActivity : ComponentActivity() {
    private val volumeKeyController = VolumeKeyController()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BubbleReaderTheme {
                CompositionLocalProvider(LocalVolumeKeyController provides volumeKeyController) {
                    BubbleReaderNavGraph()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volumeKeyController.dispatchKeyDown(keyCode)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
