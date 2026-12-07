package com.dogecoding.android_embedded.sample.serial

import com.dogecoding.android_embedded.uart_interface.UartMessenger
import com.dogecoding.android_embedded.uart_interface.model.UartMessengerListener
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalUnsignedTypes::class)
class LoopbackUartMessengerTest {

    @Test
    fun cobsFletcher16_roundTripsPayloadWithEmbeddedZeroBytes() {
        val wireBytes = ArrayList<Byte>()
        val loopback = LoopbackSerialInterface { chunk ->
            for (b in chunk) wireBytes.add(b)
        }
        val key = ubyteArrayOf(0xA5u, 0x5Au, 0x3Cu, 0xC3u)
        val messenger = UartMessenger(serialInterface = loopback, key = key, checkPeriodMillis = 1L)

        val latch = CountDownLatch(1)
        var rxHeader: UByte? = null
        var rxPayload: ByteArray? = null

        messenger.receiveListener = object : UartMessengerListener {
            override fun onMessageReceived(header: UByte, payload: UByteArray?) {
                rxHeader = header
                rxPayload = payload?.toByteArray()
                latch.countDown()
            }

            override fun onUartStateChange(uartConnected: Boolean) = Unit
        }

        loopback.connectLoopback(messenger)
        val payload = ubyteArrayOf(0x00u, 0x11u, 0x00u, 0xFFu, 0x48u, 0x69u)
        val sent = messenger.sendMessage(header = 0x42u, payload = payload)

        assertThat(sent).isTrue()
        // Wire bytes must be delimited by leading and trailing 0x00 packet markers with no interior 0x00.
        assertThat(wireBytes.first()).isEqualTo(0.toByte())
        assertThat(wireBytes.last()).isEqualTo(0.toByte())
        val interior = wireBytes.subList(1, wireBytes.lastIndex)
        assertThat(interior).doesNotContain(0.toByte())

        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(rxHeader).isEqualTo(0x42u.toUByte())
        assertThat(rxPayload).isEqualTo(payload.toByteArray())
    }
}
