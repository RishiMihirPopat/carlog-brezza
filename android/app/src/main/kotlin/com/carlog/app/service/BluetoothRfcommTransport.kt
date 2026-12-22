package com.carlog.app.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.carlog.obd.ObdTransport
import com.carlog.obd.ObdTransportException
import com.carlog.obd.cleanElmText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Android Bluetooth Classic SPP RFCOMM transport for ELM327 v2.1 (`OBDII` 00:1D:A5:68:98:8A).
 * Uses insecure RFCOMM first (required by most PIN-1234 clones on Android 12-16) with secure fallback.
 */
class BluetoothRfcommTransport(
    private val context: Context,
    private val macAddress: String,
) : ObdTransport {
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isOpen: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    override suspend fun open() = withContext(Dispatchers.IO) {
        if (isOpen) return@withContext
        val btManager = context.getSystemService(BluetoothManager::class.java)
            ?: throw ObdTransportException("BluetoothManager unavailable")
        val adapter = btManager.adapter
            ?: throw ObdTransportException("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) {
            throw ObdTransportException("Bluetooth is turned off")
        }

        val device = try {
            adapter.getRemoteDevice(macAddress.uppercase())
        } catch (e: IllegalArgumentException) {
            throw ObdTransportException("Invalid OBD adapter MAC: $macAddress", e)
        }

        runCatching { adapter.cancelDiscovery() }

        var lastError: IOException? = null
        for (insecure in listOf(true, false)) {
            var candidate: BluetoothSocket? = null
            try {
                candidate = if (insecure) {
                    device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                } else {
                    device.createRfcommSocketToServiceRecord(SPP_UUID)
                }
                candidate.connect()
                socket = candidate
                input = candidate.inputStream
                output = candidate.outputStream
                return@withContext
            } catch (e: IOException) {
                lastError = e
                runCatching { candidate?.close() }
            }
        }
        throw ObdTransportException("Failed to connect RFCOMM to $macAddress: ${lastError?.message}", lastError)
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    override suspend fun sendCommand(cmd: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val inp = input ?: throw ObdTransportException("RFCOMM input stream closed")
        val out = output ?: throw ObdTransportException("RFCOMM output stream closed")

        try {
            // Drain any stale bytes before issuing command
            while (inp.available() > 0) {
                inp.skip(inp.available().toLong())
            }
            out.write((cmd.trim() + "\r").toByteArray(Charsets.US_ASCII))
            out.flush()

            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(128)
            val deadline = System.currentTimeMillis() + timeoutMs
            var sawPrompt = false

            while (System.currentTimeMillis() < deadline) {
                val avail = inp.available()
                if (avail > 0) {
                    val read = inp.read(chunk, 0, minOf(avail, chunk.size))
                    if (read < 0) throw ObdTransportException("RFCOMM EOF from $macAddress")
                    buf.write(chunk, 0, read)
                    for (i in 0 until read) {
                        if (chunk[i] == '>'.code.toByte()) {
                            sawPrompt = true
                            break
                        }
                    }
                    if (sawPrompt) break
                } else {
                    Thread.sleep(15)
                }
            }
            if (!sawPrompt) {
                throw ObdTransportException("Timed out (${timeoutMs}ms) waiting for '>' on $cmd")
            }
            cleanElmText(buf.toString(Charsets.US_ASCII.name()), echoedCmd = cmd)
        } catch (e: IOException) {
            close()
            throw ObdTransportException("RFCOMM I/O error on $cmd: ${e.message}", e)
        }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
