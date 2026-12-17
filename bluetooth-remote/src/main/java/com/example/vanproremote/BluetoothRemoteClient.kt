package com.example.vanproremote

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID

class BluetoothRemoteClient private constructor(private val socket: BluetoothSocket) : Closeable {
    @Synchronized
    fun request(payload: JSONObject): JSONObject {
        socket.outputStream.apply {
            write(payload.toString().toByteArray(StandardCharsets.UTF_8))
            write('\n'.code)
            flush()
        }
        val response = readLine(socket) ?: throw IOException("VanPro disconnected.")
        return JSONObject(response)
    }

    override fun close() {
        socket.close()
    }

    private fun readLine(socket: BluetoothSocket): String? {
        val output = ByteArrayOutputStream()
        while (output.size() <= MAX_MESSAGE_LENGTH) {
            val byte = socket.inputStream.read()
            if (byte < 0) {
                if (output.size() == 0) return null
                break
            }
            if (byte == '\n'.code) break
            output.write(byte)
        }
        if (output.size() > MAX_MESSAGE_LENGTH) throw IOException("VanPro response is too large.")
        return output.toString(StandardCharsets.UTF_8.name()).trimEnd('\r').takeIf { it.isNotEmpty() }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("bc7f7d8a-82fb-4c64-94cf-9f4ed83f6f31")
        private const val MAX_MESSAGE_LENGTH = 64 * 1024

        fun connect(device: BluetoothDevice): BluetoothRemoteClient {
            val socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
            try {
                socket.connect()
                return BluetoothRemoteClient(socket)
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }
    }
}
