package com.bubblereader.detection

import android.content.Context
import android.util.Log
import com.bubblereader.data.repository.ModelRepository

class BubbleDetectorManager(
    private val context: Context,
    private val modelRepository: ModelRepository,
) {
    fun createActiveDetector(): BubbleDetector {
        val resolved = modelRepository.resolveActiveTfliteModel()
        if (resolved != null) {
            try {
                return TfliteBubbleDetector.create(context.applicationContext, resolved)
            } catch (t: Throwable) {
                Log.w(TAG, "Falling back to ClassicalBubbleDetector after TFLite init failure", t)
            }
        }
        return ClassicalBubbleDetector()
    }

    private companion object {
        private const val TAG = "BubbleDetectorManager"
    }
}
