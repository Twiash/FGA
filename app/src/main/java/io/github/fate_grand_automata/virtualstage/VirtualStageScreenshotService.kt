package io.github.fate_grand_automata.virtualstage

import io.github.fate_grand_automata.imaging.DroidCvPattern
import io.github.fate_grand_automata.scripts.FgoGameAreaManager
import io.github.fate_grand_automata.util.KnownException
import io.github.lib_automata.ColorManager
import io.github.lib_automata.Location
import io.github.lib_automata.Pattern
import io.github.lib_automata.RealScale
import io.github.lib_automata.ScreenshotService
import io.github.lib_automata.Size
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import timber.log.Timber
import kotlin.math.roundToInt

/**
 * Captures frames directly from VirtualStage's isolated VirtualDisplay via its authenticated
 * loopback daemon, scaling frames on the daemon side to FGA's expected image dimensions.
 */
class VirtualStageScreenshotService(
    private val connection: VirtualStageConnection,
    private val colorManager: ColorManager,
) : ScreenshotService {
    private val lock = Any()

    @Volatile
    private var session: VirtualStageConnection.CaptureSession? = null

    @Volatile
    private var closed = false

    private var buffer: ByteArray? = null
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var bufferMat: Mat? = null
    private val grayscaleMat = Mat()
    private val grayscalePattern = DroidCvPattern(grayscaleMat, ownsMat = false)
    private val colorMat = Mat()
    private val colorPattern = DroidCvPattern(colorMat, ownsMat = false)

    override fun takeScreenshot(): Pattern = synchronized(lock) {
        if (closed) {
            throw KnownException(KnownException.Reason.VirtualStageUnavailable)
        }

        if (!captureWithRetry()) {
            throw KnownException(KnownException.Reason.VirtualStageNoFgo)
        }

        val mat = bufferMat ?: throw KnownException(KnownException.Reason.NoScreenshotReceived)
        if (colorManager.isColor) {
            Imgproc.cvtColor(mat, colorMat, Imgproc.COLOR_RGBA2BGR)
            colorPattern
        } else {
            Imgproc.cvtColor(mat, grayscaleMat, Imgproc.COLOR_RGBA2GRAY)
            grayscalePattern
        }
    }

    private fun captureWithRetry(): Boolean {
        for (attempt in 0..1) {
            val activeSession = session ?: openSession().also { session = it }
            try {
                val ok = activeSession.capture { w, h -> ensureBuffer(w, h) }
                if (ok) {
                    buffer?.let { bufferMat?.put(0, 0, it) }
                    return true
                }
            } catch (e: KnownException) {
                resetSession()
                if (attempt == 1) throw e
            } catch (e: Exception) {
                Timber.w(e, "VirtualStage capture attempt $attempt failed, reconnecting")
                resetSession()
                if (attempt == 1) {
                    throw KnownException(KnownException.Reason.VirtualStageUnavailable)
                }
            }
            resetSession()
        }
        return false
    }

    private fun openSession(): VirtualStageConnection.CaptureSession {
        val task = connection.requireFgoTask()
        val displaySize = Size(task.width, task.height)
        val scale = RealScale(
            gameAreaManager = FgoGameAreaManager(
                displaySize,
                offset = { Location() },
            ),
        ).screenToImage

        val targetW = (task.width * (scale ?: 1.0)).roundToInt().coerceAtLeast(1)
        val targetH = (task.height * (scale ?: 1.0)).roundToInt().coerceAtLeast(1)
        Timber.i(
            "Opening VirtualStage capture stream for ${task.packageName} on D#${task.displayId} " +
                "(${task.width}x${task.height} -> ${targetW}x$targetH)",
        )
        return connection.openCaptureSession(task.displayId, targetW, targetH)
    }

    private fun ensureBuffer(width: Int, height: Int): ByteArray {
        val existing = buffer
        if (existing != null && bufferWidth == width && bufferHeight == height) {
            return existing
        }
        bufferMat?.release()
        val next = ByteArray(width * height * 4)
        buffer = next
        bufferWidth = width
        bufferHeight = height
        bufferMat = Mat(height, width, CvType.CV_8UC4)
        return next
    }

    private fun resetSession() {
        val s = session
        session = null
        s?.close()
    }

    override fun releaseBetweenRuns() = synchronized(lock) {
        resetSession()
    }

    override fun close() = synchronized(lock) {
        closed = true
        resetSession()
        bufferMat?.release()
        bufferMat = null
        grayscaleMat.release()
        colorMat.release()
        grayscalePattern.close()
        colorPattern.close()
        buffer = null
    }

    override fun startRecording(): AutoCloseable? = null
}
