package com.dogecoding.android_embedded.sample.serial

import android.content.Context
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.serial.SerialInterface
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.serial.SerialListener
import java.util.concurrent.CopyOnWriteArraySet

/**
 * In-memory loopback implementation of [SerialInterface] so the Serial & COBS UART console
 * can be exercised end-to-end (including `SerialDebugView` and `UartMessenger` COBS +
 * Fletcher-16 framing) with zero external USB or BLE hardware connected.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class LoopbackSerialInterface(
    private val onWireBytesWritten: ((ByteArray) -> Unit)? = null,
) : SerialInterface {

    private val listeners = CopyOnWriteArraySet<SerialListener>()
    @Volatile
    private var connected: Boolean = false

    override fun isConnected(): Boolean = connected

    override fun isConnecting(): Boolean = false

    override fun connect(context: Context, serialListener: SerialListener) {
        listeners.add(serialListener)
        val wasConnected = connected
        connected = true
        if (!wasConnected) {
            listeners.forEach { it.onConnected() }
        } else {
            serialListener.onConnected()
        }
    }

    /**
     * Connects without an Android [Context] (handy for pure JVM unit tests).
     */
    fun connectLoopback(serialListener: SerialListener) {
        listeners.add(serialListener)
        val wasConnected = connected
        connected = true
        if (!wasConnected) {
            listeners.forEach { it.onConnected() }
        } else {
            serialListener.onConnected()
        }
    }

    override fun removeListener(serialListener: SerialListener) {
        listeners.remove(serialListener)
    }

    override fun disconnect() {
        if (!connected) return
        connected = false
        listeners.forEach { it.onDisconnected() }
    }

    override fun serialWrite(value: UByte) {
        if (!connected) return
        val chunk = ubyteArrayOf(value)
        onWireBytesWritten?.invoke(byteArrayOf(value.toByte()))
        listeners.forEach { it.onNewData(chunk) }
    }

    override fun serialWrite(data: UByteArray, size: Int) {
        if (!connected || size <= 0) return
        val count = size.coerceAtMost(data.size)
        val slice = data.copyOfRange(0, count)
        onWireBytesWritten?.invoke(slice.toByteArray())
        listeners.forEach { it.onNewData(slice) }
    }
}
