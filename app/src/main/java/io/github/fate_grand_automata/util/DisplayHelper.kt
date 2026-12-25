package io.github.fate_grand_automata.util

import android.util.DisplayMetrics
import android.view.WindowManager
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.virtualstage.VirtualStageConnection
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DisplayHelper @Inject constructor(
    windowManager: WindowManager,
    private val prefsCore: PrefsCore,
    private val virtualStageConnection: VirtualStageConnection,
) {
    private val display = windowManager.defaultDisplay

    val metrics: DisplayMetrics
        get() {
            if (prefsCore.useVirtualStage.get()) {
                virtualStageConnection.activeTask?.let { task ->
                    return DisplayMetrics().apply {
                        widthPixels = task.width
                        heightPixels = task.height
                        densityDpi = task.dpi
                        density = task.dpi / 160f
                    }
                }
            }
            return DisplayMetrics().also { display.getRealMetrics(it) }
        }

    val rotation: Int
        get() {
            if (prefsCore.useVirtualStage.get()) {
                virtualStageConnection.activeTask?.let { return it.rotation }
            }
            return display.rotation
        }
}
