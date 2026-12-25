package io.github.fate_grand_automata.virtualstage

import android.content.Context
import android.content.Intent
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.fate_grand_automata.scripts.enums.GameServers
import io.github.fate_grand_automata.util.KnownException
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

data class VirtualStageTask(
    val displayId: Int,
    val taskId: Int,
    val packageName: String,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val rotation: Int,
)

@Singleton
class VirtualStageConnection @Inject constructor(@param:ApplicationContext private val context: Context) {
    private data class Endpoint(val port: Int, val token: String)

    private val endpointFile = File(context.filesDir, ENDPOINT_FILE_NAME)

    @Volatile
    var activeTask: VirtualStageTask? = null
        private set

    init {
        ensureEndpointFileExists()
    }

    fun ensureEndpointFileExists() {
        try {
            if (!endpointFile.exists()) {
                endpointFile.parentFile?.mkdirs()
                endpointFile.createNewFile()
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not pre-create VirtualStage endpoint file")
        }
    }

    fun isDaemonAvailable(): Boolean = try {
        val resp = sendCommand("PING")
        resp.optBoolean("ok", false)
    } catch (e: Exception) {
        Timber.d(e, "VirtualStage daemon not reachable")
        false
    }

    fun findFgoTask(): VirtualStageTask? {
        val pkgs = GameServers.packageNames.keys.joinToString(",")
        val resp = sendCommand("FIND_TASK $pkgs")
        if (!resp.optBoolean("ok", false) || !resp.optBoolean("found", false)) {
            activeTask = null
            return null
        }

        val displayId = resp.optInt("displayId", -1)
        val width = resp.optInt("width", 0)
        val height = resp.optInt("height", 0)
        if (displayId <= 0 || width <= 0 || height <= 0) {
            activeTask = null
            return null
        }

        val task = VirtualStageTask(
            displayId = displayId,
            taskId = resp.optInt("taskId", -1),
            packageName = resp.optString("packageName", ""),
            width = width,
            height = height,
            dpi = resp.optInt("dpi", 320),
            rotation = resp.optInt("rotation", 0),
        )
        activeTask = task
        return task
    }

    fun requireFgoTask(): VirtualStageTask = findFgoTask()
        ?: throw KnownException(KnownException.Reason.VirtualStageNoFgo)

    fun openCaptureSession(displayId: Int, targetWidth: Int, targetHeight: Int): CaptureSession {
        val socket = openAuthenticatedSocket(readTimeoutMs = 5_000)
        try {
            val out = BufferedOutputStream(socket.getOutputStream(), 1024)
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
            val cmd = "CAPTURE_RGBA_STREAM $displayId $targetWidth $targetHeight\n"
            out.write(cmd.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            return CaptureSession(socket, input, out)
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw KnownException(KnownException.Reason.VirtualStageUnavailable)
        }
    }

    fun openInputSession(displayId: Int): InputSession {
        val socket = openAuthenticatedSocket(readTimeoutMs = 0)
        try {
            val out = BufferedOutputStream(socket.getOutputStream(), 4096)
            val cmd = "INPUT_STREAM $displayId\n"
            out.write(cmd.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            return InputSession(socket, out)
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw KnownException(KnownException.Reason.VirtualStageUnavailable)
        }
    }

    private fun sendCommand(command: String): JSONObject {
        val socket = openAuthenticatedSocket(readTimeoutMs = 3_000)
        return socket.use { s ->
            val out = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream())
            out.write("$command\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val line = readAsciiLine(input)
                ?: throw IOException("Empty response for $command")
            JSONObject(line)
        }
    }

    private fun openAuthenticatedSocket(readTimeoutMs: Int): Socket {
        val ep = readEndpoint()
            ?: throw KnownException(KnownException.Reason.VirtualStageUnavailable)

        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(LOOPBACK_HOST, ep.port), 2_000)
            socket.soTimeout = 3_000
            val out = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream())
            out.write("AUTH ${ep.token}\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val authResp = readAsciiLine(input)
            if (authResp != AUTH_OK) {
                throw IOException("VirtualStage auth failed: $authResp")
            }
            socket.soTimeout = readTimeoutMs
            return socket
        } catch (e: KnownException) {
            runCatching { socket.close() }
            throw e
        } catch (e: Throwable) {
            runCatching { socket.close() }
            Timber.w(e, "Failed connecting to VirtualStage daemon on port ${ep.port}")
            throw KnownException(KnownException.Reason.VirtualStageUnavailable)
        }
    }

    private fun readEndpoint(): Endpoint? {
        readEndpointFromProvider()?.let { return it }
        ensureEndpointFileExists()
        if (!endpointFile.exists() || !endpointFile.isFile) return null
        return try {
            val raw = endpointFile.readText(StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            val obj = JSONObject(raw)
            val port = obj.optInt("port", -1)
            val token = obj.optString("token", "").trim()
            if (port !in 1..65535 || token.length < 32) return null
            Endpoint(port, token)
        } catch (e: Throwable) {
            Timber.w(e, "Could not parse VirtualStage endpoint file")
            null
        }
    }

    private fun readEndpointFromProvider(): Endpoint? {
        val candidates = linkedSetOf<String>()
        runCatching {
            val intent = Intent(BRIDGE_DISCOVERY_ACTION)
            val matches = context.packageManager.queryBroadcastReceivers(intent, 0)
            for (info in matches) {
                val pkg = info.activityInfo?.packageName
                if (!pkg.isNullOrBlank()) {
                    candidates.add(pkg)
                }
            }
        }.onFailure { e ->
            Timber.d(e, "VirtualStage bridge discovery query failed")
        }
        candidates.add(DEFAULT_VIRTUALSTAGE_PACKAGE)

        for (pkg in candidates) {
            val uri = Uri.parse("content://$pkg.$BRIDGE_AUTHORITY_SUFFIX")
            val bundle = runCatching {
                context.contentResolver.call(uri, PROVIDER_METHOD_GET_ENDPOINT, null, null)
            }.onFailure { e ->
                Timber.d(e, "VirtualStage provider query failed for $pkg")
            }.getOrNull() ?: continue

            val port = bundle.getInt(KEY_PORT, -1)
            val token = bundle.getString(KEY_TOKEN, "").trim()
            if (port in 1..65535 && token.length >= 32) {
                return Endpoint(port, token)
            }
        }
        return null
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) {
                if (b == -1 && sb.isEmpty()) return null
                return sb.toString()
            }
            if (b != '\r'.code && sb.length < 65536) {
                sb.append(b.toChar())
            }
        }
    }

    class CaptureSession(
        private val socket: Socket,
        private val input: DataInputStream,
        private val out: OutputStream,
    ) : AutoCloseable {
        @Synchronized
        fun capture(onHeader: (width: Int, height: Int) -> ByteArray): Boolean {
            out.write('C'.code)
            out.flush()
            val width = readIntLE(input)
            val height = readIntLE(input)
            if (width <= 0 || height <= 0) {
                return false
            }
            val buffer = onHeader(width, height)
            input.readFully(buffer, 0, width * height * 4)
            return true
        }

        private fun readIntLE(stream: DataInputStream): Int {
            val b0 = stream.readUnsignedByte()
            val b1 = stream.readUnsignedByte()
            val b2 = stream.readUnsignedByte()
            val b3 = stream.readUnsignedByte()
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        override fun close() {
            runCatching {
                out.write('Q'.code)
                out.flush()
            }
            runCatching { socket.close() }
        }
    }

    class InputSession(private val socket: Socket, private val out: OutputStream) : AutoCloseable {
        @Synchronized
        fun sendTouch(action: Char, x: Float, y: Float) {
            val line = "T $action 0 $x $y\n"
            out.write(line.toByteArray(StandardCharsets.UTF_8))
            out.flush()
        }

        @Synchronized
        fun reset() {
            runCatching {
                out.write("R\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
        }

        override fun close() {
            reset()
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val AUTH_OK = "OK"
        const val ENDPOINT_FILE_NAME = ".daemon_endpoint.json"
        const val BRIDGE_DISCOVERY_ACTION = "io.github.fate_grand_automata.ACTION_STAGE_BRIDGE"
        const val DEFAULT_VIRTUALSTAGE_PACKAGE = "io.github.linoleic.virtualstage"
        const val BRIDGE_AUTHORITY_SUFFIX = "fga_bridge"
        const val PROVIDER_METHOD_GET_ENDPOINT = "get_endpoint"
        const val KEY_PORT = "port"
        const val KEY_TOKEN = "token"
    }
}
