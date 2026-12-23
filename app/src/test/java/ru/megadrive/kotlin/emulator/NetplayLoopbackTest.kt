package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NetplayLoopbackTest {
    @Test fun twoPeersAgreeOnInputForTheSameFrame() {
        val rom = ByteArray(0x2000)
        val hash = ByteArray(32) { (it * 3).toByte() }
        val executor = Executors.newFixedThreadPool(3)
        val host = UdpNetplayHost(0)
        var hostPeer: UdpNetplayPeer? = null
        var clientPeer: UdpNetplayPeer? = null
        try {
            host.bind()
            val clientFuture = executor.submit(Callable {
                UdpNetplayClient.connect("127.0.0.1", host.localPort, rom, timeoutMs = 5_000)
            })
            hostPeer = host.acceptClient(rom, timeoutMs = 5_000)
            clientPeer = clientFuture.get(5, TimeUnit.SECONDS)

            val first = hostPeer
            val second = clientPeer
            val firstFuture = executor.submit(Callable {
                first.exchangeInputWithStateHash(0L, ControllerPorts.BUTTON_A, hash, timeoutMs = 3_000)
            })
            val secondFuture = executor.submit(Callable {
                second.exchangeInputWithStateHash(0L, ControllerPorts.BUTTON_START, hash, timeoutMs = 3_000)
            })
            val firstResult = firstFuture.get(5, TimeUnit.SECONDS)
            val secondResult = secondFuture.get(5, TimeUnit.SECONDS)

            assertEquals(ControllerPorts.BUTTON_A, firstResult.player1Buttons)
            assertEquals(ControllerPorts.BUTTON_START, firstResult.player2Buttons)
            assertEquals(firstResult.player1Buttons, secondResult.player1Buttons)
            assertEquals(firstResult.player2Buttons, secondResult.player2Buttons)
        } finally {
            runCatching { clientPeer?.close() }
            runCatching { hostPeer?.close() }
            host.close()
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
