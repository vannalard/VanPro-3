package com.example.player

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.model.VideoItem
import com.example.model.YouTubeUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothRemoteServer private constructor(
    private val serverSocket: BluetoothServerSocket,
    private val handleCommand: (JSONObject) -> JSONObject
) : Closeable {
    private val running = AtomicBoolean(true)
    @Volatile
    private var activeSocket: BluetoothSocket? = null

    init {
        Thread(::acceptConnections, "VanPro-Bluetooth-Remote").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket.close() }
        runCatching { activeSocket?.close() }
    }

    private fun acceptConnections() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                if (running.get()) close()
                return
            }
            activeSocket = socket
            socket.use { client ->
                try {
                    val input = client.inputStream
                    val output = client.outputStream
                    while (running.get()) {
                        val line = readLine(input) ?: break
                        val response = try {
                            handleCommand(JSONObject(line))
                        } catch (error: RuntimeException) {
                            JSONObject().put("error", error.message ?: "Remote command failed")
                        }
                        output.write(response.toString().toByteArray(StandardCharsets.UTF_8))
                        output.write('\n'.code)
                        output.flush()
                    }
                } catch (_: IOException) {
                    // The client may disconnect while a command is in flight.
                }
            }
            activeSocket = null
        }
    }

    private fun readLine(input: java.io.InputStream): String? {
        val line = ByteArrayOutputStream()
        while (line.size() <= MAX_MESSAGE_LENGTH) {
            val byte = input.read()
            if (byte < 0) {
                return if (line.size() == 0) null else line.toString(StandardCharsets.UTF_8.name())
                    .trimEnd('\r')
            }
            if (byte == '\n'.code) {
                return line.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            }
            line.write(byte)
        }
        throw IOException("Bluetooth message is too long")
    }

    companion object {
        const val SERVICE_NAME = "VanPro Bluetooth Remote"
        val SERVICE_UUID: UUID = UUID.fromString("bc7f7d8a-82fb-4c64-94cf-9f4ed83f6f31")
        private const val MAX_MESSAGE_LENGTH = 64 * 1024

        fun start(context: Context, handleCommand: (JSONObject) -> JSONObject): BluetoothRemoteServer {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("Grant the Nearby devices permission to start Bluetooth remote.")
            }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: throw IOException("This device does not support Bluetooth.")
            if (!adapter.isEnabled) throw IOException("Turn on Bluetooth on this phone first.")
            val serverSocket = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
            return BluetoothRemoteServer(serverSocket, handleCommand)
        }

        internal fun stateJson(
            title: String?,
            isPlaying: Boolean,
            queue: List<VideoItem>,
            currentIndex: Int
        ): JSONObject {
            val items = JSONArray()
            queue.forEach { item ->
                items.put(
                    JSONObject()
                        .put("videoId", item.videoId)
                        .put("title", item.title)
                        .put("thumbnail", YouTubeUtils.getThumbUrl(item.videoId))
                )
            }
            return JSONObject()
                .put("type", "state")
                .put("title", title ?: JSONObject.NULL)
                .put("isPlaying", isPlaying)
                .put("queue", items)
                .put("currentIndex", currentIndex)
        }
    }
}
