package io.github.fate_grand_automata.virtualstage

import io.github.fate_grand_automata.scripts.prefs.IGesturesPreferences
import io.github.lib_automata.GestureService
import io.github.lib_automata.Location
import io.github.lib_automata.Waiter
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Injects touch events directly into VirtualStage's isolated VirtualDisplay via its persistent
 * `INPUT_STREAM` socket, leaving Display 0 completely untouched.
 */
class VirtualStageGestures @Inject constructor(
    private val gesturePrefs: IGesturesPreferences,
    private val wait: Waiter,
    private val connection: VirtualStageConnection,
) : GestureService {
    private companion object {
        val fingerDownHold = 200.milliseconds
        val fingerUpHold = 400.milliseconds
        val moveInterval = 8.milliseconds
    }

    private val lock = Any()
    private var session: VirtualStageConnection.InputSession? = null
    private var sessionDisplayId: Int = -1

    override fun click(location: Location, times: Int) {
        Timber.d("VirtualStage click $location x$times")

        repeat(times) {
            sleep(gesturePrefs.clickDelay)
            sendTouch('D', location)
            sleep(gesturePrefs.clickDuration)
            sendTouch('U', location)
        }

        wait(gesturePrefs.clickWaitTime)
    }

    override fun swipe(start: Location, end: Location) {
        Timber.d("VirtualStage swipe $start -> $end")

        sendTouch('D', start)
        sleep(fingerDownHold)

        val steps = (gesturePrefs.swipeDuration / moveInterval).toInt().coerceAtLeast(1)
        val stepDuration = gesturePrefs.swipeDuration / steps

        for (step in 1..steps) {
            val point = start + (end - start) * (step.toDouble() / steps)
            sendTouch('M', point)
            sleep(stepDuration)
        }

        sleep(fingerUpHold)
        sendTouch('U', end)
    }

    private fun sendTouch(action: Char, location: Location) = synchronized(lock) {
        val targetDisplayId = connection.activeTask?.displayId
            ?: connection.requireFgoTask().displayId

        if (session == null || sessionDisplayId != targetDisplayId) {
            resetSession()
            session = connection.openInputSession(targetDisplayId)
            sessionDisplayId = targetDisplayId
        }

        try {
            session?.sendTouch(action, location.x.toFloat(), location.y.toFloat())
        } catch (e: Exception) {
            Timber.w(e, "VirtualStage input stream write failed, reconnecting")
            resetSession()
            val refreshedId = connection.requireFgoTask().displayId
            session = connection.openInputSession(refreshedId)
            sessionDisplayId = refreshedId
            session?.sendTouch(action, location.x.toFloat(), location.y.toFloat())
        }
    }

    private fun resetSession() {
        session?.close()
        session = null
        sessionDisplayId = -1
    }

    private fun sleep(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

    override fun close() = synchronized(lock) {
        resetSession()
    }
}
