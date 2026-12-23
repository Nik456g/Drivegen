package ru.megadrive.kotlin.emulator

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * UDP host для телефона, который раздаёт точку доступа.
 * Сначала вызови bind(), затем acceptClient() на рабочем потоке.
 */
class UdpNetplayHost(private val port: Int = DEFAULT_PORT) : Closeable {
    private val socket = DatagramSocket(null)
    val localPort: Int get() = socket.localPort

    fun bind() {
        check(!socket.isBound) { "Сетевой сокет уже привязан" }
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
    }

    fun acceptClient(rom: ByteArray, timeoutMs: Int = 30_000): UdpNetplayPeer {
        check(socket.isBound && !socket.isClosed) { "Сначала выполните привязку сетевого сокета" }
        require(timeoutMs > 0)
        val expectedHash = sha256(rom)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val buffer = ByteArray(NetplayProtocol.MAX_PACKET_SIZE)
        var acceptedRemote: InetSocketAddress? = null
        var sessionId = 0L

        // Клиент повторяет HELLO, пока не получит ответ. Поэтому WELCOME
        // отправляется повторно для каждой копии HELLO до подтверждения.
        while (System.nanoTime() < deadline) {
            socket.soTimeout = remainingTimeout(deadline)
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val message = runCatching {
                NetplayProtocol.decode(packet.data.copyOf(packet.length))
            }.getOrNull() ?: continue
            val remote = InetSocketAddress(packet.address, packet.port)

            when (message.type) {
                NetplayMessageType.HELLO -> {
                    if (message.playerSlot != 2 || message.sessionId != 0L) continue
                    if (!message.payload.contentEquals(expectedHash)) {
                        send(remote, NetplayMessage(
                            NetplayMessageType.REJECT,
                            payload = "Образы игры на устройствах не совпадают".toByteArray(Charsets.UTF_8)
                        ))
                        throw IOException("На втором устройстве открыт другой образ игры")
                    }
                    if (acceptedRemote == null) {
                        acceptedRemote = remote
                        sessionId = SecureRandom().nextLong().let { if (it == 0L) 1L else it }
                    }
                    if (remote != acceptedRemote) continue
                    send(remote, NetplayMessage(
                        NetplayMessageType.WELCOME,
                        sessionId = sessionId,
                        playerSlot = 1,
                        payload = expectedHash
                    ))
                }
                NetplayMessageType.WELCOME_ACK -> {
                    if (remote != acceptedRemote || sessionId == 0L) continue
                    if (message.sessionId != sessionId || message.playerSlot != 2 ||
                        !message.payload.contentEquals(expectedHash)
                    ) continue
                    socket.soTimeout = 100
                    return UdpNetplayPeer(socket, remote, sessionId, localPlayerSlot = 1)
                }
                else -> Unit
            }
        }
        throw SocketTimeoutException("За отведённое время второй телефон не подключился")
    }

    private fun send(remote: InetSocketAddress, message: NetplayMessage) {
        val data = NetplayProtocol.encode(message)
        socket.send(DatagramPacket(data, data.size, remote))
    }

    override fun close() = socket.close()

    companion object {
        const val DEFAULT_PORT = 27888
    }
}

/** Подключение второго телефона к адресу точки доступа первого телефона. */
object UdpNetplayClient {
    fun connect(
        hostAddress: String,
        port: Int = UdpNetplayHost.DEFAULT_PORT,
        rom: ByteArray,
        timeoutMs: Int = 30_000,
        shouldContinue: () -> Boolean = { true }
    ): UdpNetplayPeer {
        require(port in 1..65535 && timeoutMs > 0)
        val address = InetAddress.getByName(hostAddress)
        val remote = InetSocketAddress(address, port)
        val socket = DatagramSocket()
        socket.soTimeout = 400
        val hash = sha256(rom)
        val hello = NetplayProtocol.encode(NetplayMessage(NetplayMessageType.HELLO, playerSlot = 2, payload = hash))
        val packet = DatagramPacket(hello, hello.size, remote)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val buffer = ByteArray(NetplayProtocol.MAX_PACKET_SIZE)
        try {
            while (System.nanoTime() < deadline) {
                if (!shouldContinue()) throw IOException("Подключение отменено")
                socket.send(packet)
                val response = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(response)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (!shouldContinue()) throw IOException("Подключение отменено")
                if (response.address != address || response.port != port) continue
                val message = runCatching { NetplayProtocol.decode(response.data.copyOf(response.length)) }.getOrNull() ?: continue
                when (message.type) {
                    NetplayMessageType.WELCOME -> {
                        if (!message.payload.contentEquals(hash) || message.sessionId == 0L || message.playerSlot != 1) {
                            throw IOException("Ответ ведущего устройства не прошёл проверку образа игры или сеанса")
                        }
                        // Повторная отправка подтверждения снижает вероятность
                        // зависания при потере отдельного UDP-пакета.
                        val ack = NetplayProtocol.encode(NetplayMessage(
                            NetplayMessageType.WELCOME_ACK,
                            sessionId = message.sessionId,
                            playerSlot = 2,
                            payload = hash
                        ))
                        repeat(3) { attempt ->
                            socket.send(DatagramPacket(ack, ack.size, remote))
                            if (attempt < 2) Thread.sleep(25)
                        }
                        socket.soTimeout = 100
                        return UdpNetplayPeer(socket, remote, message.sessionId, localPlayerSlot = 2)
                    }
                    NetplayMessageType.REJECT -> throw IOException(message.payload.toString(Charsets.UTF_8))
                    else -> Unit
                }
            }
            throw SocketTimeoutException("Не удалось подключиться к серверу")
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }
}

/**
 * Lockstep-обмен вводом. Метод exchangeInput блокирующий — вызывай его
 * в Dispatchers.IO/Default, а не в Android UI-потоке.
 *
 * Каждая сторона повторно отправляет свой пакет, пока не получит ввод
 * второго игрока на тот же кадр. Это переживает отдельные потери UDP,
 * но не делает rollback и останавливает кадр при большой задержке.
 */
class UdpNetplayPeer internal constructor(
    private val socket: DatagramSocket,
    private val remote: InetSocketAddress,
    private val sessionId: Long,
    val localPlayerSlot: Int
) : Closeable {
    private val pendingRemoteInputs = HashMap<Long, PendingRemoteInput>()
    private var closed = false

    private data class PendingRemoteInput(
        val buttons: Int,
        val stateHash: ByteArray
    )

    private companion object {
        const val MAX_BUFFERED_FUTURE_FRAMES = 8
    }

    init {
        require(localPlayerSlot == 1 || localPlayerSlot == 2)
    }

    fun exchangeInput(
        frameNumber: Long,
        localButtons: Int,
        timeoutMs: Int = 2_000
    ): NetplayInputFrame = exchangeInputInternal(
        frameNumber, localButtons, ByteArray(0), timeoutMs
    )

    /**
     * Обмен вводом с проверкой SHA-256 состояния перед кадром.
     * Хеш передаётся вместе с INPUT, поэтому не требуется отдельный
     * сетевой раунд и не теряется синхронизация при UDP-переупорядочивании.
     */
    fun exchangeInputWithStateHash(
        frameNumber: Long,
        localButtons: Int,
        localStateHash: ByteArray,
        timeoutMs: Int = 2_000
    ): NetplayInputFrame {
        require(localStateHash.size == 32) { "Хеш состояния должен содержать 32 байта SHA-256" }
        return exchangeInputInternal(frameNumber, localButtons, localStateHash, timeoutMs)
    }

    @Synchronized
    private fun exchangeInputInternal(
        frameNumber: Long,
        localButtons: Int,
        localStateHash: ByteArray,
        timeoutMs: Int
    ): NetplayInputFrame {
        check(!closed && !socket.isClosed) { "Сеанс сетевой игры закрыт" }
        require(frameNumber >= 0L && timeoutMs > 0)
        require(localStateHash.isEmpty() || localStateHash.size == 32)
        val local = localButtons and 0xFF
        val remoteSlot = if (localPlayerSlot == 1) 2 else 1
        pendingRemoteInputs.keys.removeAll { it < frameNumber }
        val bufferedRemoteInput = pendingRemoteInputs.remove(frameNumber)

        val encoded = NetplayProtocol.encode(
            NetplayMessage(
                NetplayMessageType.INPUT,
                sessionId,
                frameNumber,
                localPlayerSlot,
                local,
                localStateHash.copyOf()
            )
        )
        val outgoing = DatagramPacket(encoded, encoded.size, remote)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val buffer = ByteArray(NetplayProtocol.MAX_PACKET_SIZE)
        var receivedRemoteInput = bufferedRemoteInput != null
        var receivedOurAck = false
        var remoteButtons = bufferedRemoteInput?.buttons ?: 0

        if (bufferedRemoteInput != null) {
            sendMessage(NetplayMessage(NetplayMessageType.INPUT_ACK, sessionId, frameNumber, localPlayerSlot))
            verifyRemoteStateHash(frameNumber, localStateHash, bufferedRemoteInput.stateHash)
        }

        // UDP-пакеты могут теряться. Повторяем INPUT до подтверждения
        // и отвечаем на повторные/заблаговременно полученные INPUT.
        while (System.nanoTime() < deadline) {
            socket.send(outgoing)
            if (receivedRemoteInput && receivedOurAck) {
                return makeFrame(frameNumber, local, remoteButtons)
            }
            socket.soTimeout = minOf(50, remainingTimeout(deadline))
            val incoming = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(incoming)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (incoming.address != remote.address || incoming.port != remote.port) continue
            val message = runCatching {
                NetplayProtocol.decode(incoming.data.copyOf(incoming.length))
            }.getOrNull() ?: continue
            if (message.sessionId != sessionId) continue
            when (message.type) {
                NetplayMessageType.INPUT -> {
                    if (message.playerSlot != remoteSlot) continue
                    when {
                        message.frameNumber == frameNumber -> {
                            // ACK отправляется даже при несовпадении хеша, чтобы
                            // другая сторона тоже получила диагностическую ошибку,
                            // а не зависла до тайм-аута.
                            sendMessage(NetplayMessage(NetplayMessageType.INPUT_ACK, sessionId, frameNumber, localPlayerSlot))
                            verifyRemoteStateHash(frameNumber, localStateHash, message.payload)
                            remoteButtons = message.buttons
                            receivedRemoteInput = true
                        }
                        message.frameNumber > frameNumber -> {
                            val framesAhead = message.frameNumber - frameNumber
                            // При синхронизации с ожиданием обеих сторон большой
                            // запас кадров не нужен. Ограничение защищает память
                            // от повреждённых или чрезмерно опережающих пакетов.
                            if (framesAhead <= MAX_BUFFERED_FUTURE_FRAMES &&
                                (pendingRemoteInputs.containsKey(message.frameNumber) ||
                                    pendingRemoteInputs.size < MAX_BUFFERED_FUTURE_FRAMES)
                            ) {
                                pendingRemoteInputs.putIfAbsent(
                                    message.frameNumber,
                                    PendingRemoteInput(message.buttons, message.payload.copyOf())
                                )
                            }
                            sendMessage(NetplayMessage(NetplayMessageType.INPUT_ACK, sessionId, message.frameNumber, localPlayerSlot))
                        }
                        else -> Unit // старый повторный пакет игнорируется
                    }
                }
                NetplayMessageType.INPUT_ACK -> {
                    if (message.playerSlot == remoteSlot && message.frameNumber == frameNumber) {
                        receivedOurAck = true
                    }
                }
                NetplayMessageType.DISCONNECT -> throw IOException("Второй игрок отключился")
                else -> Unit
            }
        }
        throw SocketTimeoutException("Нет подтверждённого ввода второго игрока для кадра $frameNumber")
    }

    private fun verifyRemoteStateHash(
        frameNumber: Long,
        localHash: ByteArray,
        remoteHash: ByteArray
    ) {
        if (!localHash.contentEquals(remoteHash)) {
            throw IOException(
                "Рассинхронизация состояния перед кадром $frameNumber: SHA-256 двух устройств различается"
            )
        }
    }

    private fun sendMessage(message: NetplayMessage) {
        val bytes = NetplayProtocol.encode(message)
        socket.send(DatagramPacket(bytes, bytes.size, remote))
    }

    private fun makeFrame(frame: Long, local: Int, remoteButtons: Int): NetplayInputFrame =
        if (localPlayerSlot == 1) NetplayInputFrame(frame, local, remoteButtons)
        else NetplayInputFrame(frame, remoteButtons, local)

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            val bytes = NetplayProtocol.encode(NetplayMessage(NetplayMessageType.DISCONNECT, sessionId, playerSlot = localPlayerSlot))
            socket.send(DatagramPacket(bytes, bytes.size, remote))
        }
        socket.close()
    }
}

/** Связывает согласованный ввод с уже существующим кадровым планировщиком. */
class NetplayFrameSynchronizer(
    private val machine: MegaDriveMachine,
    private val scheduler: MachineScheduler,
    private val peer: UdpNetplayPeer
) {
    fun runFrame(localButtons: Int, timeoutMs: Int = 2_000): FrameResult {
        val frame = scheduler.frameNumber
        val stateHash = FrameDiagnosticHash.calculateBytes(
            machine = machine,
            frameNumber = frame,
            schedulerState = scheduler.saveState()
        )
        val input = peer.exchangeInputWithStateHash(
            frameNumber = frame,
            localButtons = localButtons,
            localStateHash = stateHash,
            timeoutMs = timeoutMs
        )
        machine.setControllerButtons(0, input.player1Buttons)
        machine.setControllerButtons(1, input.player2Buttons)
        return scheduler.runFrame()
    }
}

private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

private fun remainingTimeout(deadlineNanos: Long): Int {
    val remaining = deadlineNanos - System.nanoTime()
    if (remaining <= 0L) return 1
    return ((remaining + 999_999L) / 1_000_000L).toInt().coerceIn(1, 1000)
}
