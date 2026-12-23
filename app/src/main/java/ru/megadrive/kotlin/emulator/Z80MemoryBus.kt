package ru.megadrive.kotlin.emulator

/** Шина Z80: внутренняя RAM, YM2612, PSG и окно банкового доступа к шине 68000. */
class Z80MemoryBus(
    private val mainBus: MemoryBus,
    private val video: VideoProcessor,
    private val sound: Z80SoundDevice
) {
    private var bankShiftRegister = 0
    private var bankShiftWrites = 0
    private var ymAddressWrites = 0L
    private var ymDataWrites = 0L
    private var psgWrites = 0L
    private var bankWrites = 0L
    private var lastYmPort = -1
    private var lastYmValue = 0
    private var lastPsgValue = 0

    // Sonic 3 SMPS-Z80 sound mailbox/queue tracing. These counters are passive:
    // they never alter the emulated RAM or CPU timing.
    private val s3SoundRamReadCounts = LongArray(8) // 1C05..1C0C
    private val s3SoundRamWriteCounts = LongArray(8)
    private val s3SoundRamLastRead = IntArray(8)
    private val s3SoundRamLastWrite = IntArray(8)
    private val s3SoundRamTraceOffsets = IntArray(32)
    private val s3SoundRamTraceValues = IntArray(32)
    private val s3SoundRamTraceKinds = CharArray(32)
    private var s3SoundRamTraceWriteIndex = 0
    private var s3SoundRamTraceCount = 0
    private var bankedRomReads = 0L
    private var lastBankedZ80Address = 0
    private var lastBankedMainAddress = 0
    private var lastBankedBank = 0
    private var lastBankedValue = 0
    private var bankedRomOutOfRangeReads = 0L
    private val bankedReadsByBank = LongArray(512)
    private val s3MailboxReadValues = Array(3) { LongArray(256) }
    private val s3QueueWriteValues = Array(4) { LongArray(256) } // 1C05, 1C06, 1C07, 1C09
    private val s3FlowOffsets = IntArray(96)
    private val s3FlowValues = IntArray(96)
    private val s3FlowKinds = CharArray(96)
    private var s3FlowWriteIndex = 0
    private var s3FlowCount = 0
    private val ymAddressLatch = IntArray(2)
    private val keyOnWritesByChannel = LongArray(6)
    private val keyOnLastValueByChannel = IntArray(6)
    private val keyOnMaskWritesByChannel = Array(6) { LongArray(16) }
    // Capture SFX track data-pointer updates without allocating in the Z80 write path.
    private val s3SfxPointerWriteCounts = LongArray(7)
    private val s3SfxPointerTrace = Array(32) { IntArray(4) } // track, pointer, control, duration
    private var s3SfxPointerTraceWriteIndex = 0
    private var s3SfxPointerTraceCount = 0

    fun reset() {
        bankShiftRegister = 0
        bankShiftWrites = 0
        ymAddressWrites = 0L; ymDataWrites = 0L; psgWrites = 0L; bankWrites = 0L
        lastYmPort = -1; lastYmValue = 0; lastPsgValue = 0
        s3SoundRamReadCounts.fill(0); s3SoundRamWriteCounts.fill(0)
        s3SoundRamLastRead.fill(0); s3SoundRamLastWrite.fill(0)
        s3SoundRamTraceOffsets.fill(0); s3SoundRamTraceValues.fill(0); s3SoundRamTraceKinds.fill(' ')
        s3SoundRamTraceWriteIndex = 0; s3SoundRamTraceCount = 0
        bankedRomReads = 0L; lastBankedZ80Address = 0; lastBankedMainAddress = 0; lastBankedBank = 0; lastBankedValue = 0
        bankedRomOutOfRangeReads = 0L; bankedReadsByBank.fill(0)
        s3MailboxReadValues.forEach { it.fill(0) }; s3QueueWriteValues.forEach { it.fill(0) }
        s3FlowOffsets.fill(0); s3FlowValues.fill(0); s3FlowKinds.fill(' ')
        s3FlowWriteIndex = 0; s3FlowCount = 0
        ymAddressLatch.fill(0); keyOnWritesByChannel.fill(0); keyOnLastValueByChannel.fill(0)
        keyOnMaskWritesByChannel.forEach { it.fill(0) }
        s3SfxPointerWriteCounts.fill(0)
        s3SfxPointerTrace.forEach { it.fill(0) }
        s3SfxPointerTraceWriteIndex = 0; s3SfxPointerTraceCount = 0
    }

    fun readByte(address: Int): Int {
        val a = address and 0xFFFF
        return when (a) {
            in 0x0000..0x3FFF -> {
                val offset = a and 0x1FFF
                val value = mainBus.readZ80Ram(offset)
                recordS3SoundRamAccess(offset, value, write = false)
                recordS3RequestRead(offset, value)
                value
            }
            in 0x4000..0x5FFF -> sound.readYm2612(a and 3)
            in 0x6000..0x60FF -> 0xFF
            in 0x7F00..0x7FFF -> {
                val word = video.readPort(a and 0x1F)
                if ((a and 1) == 0) (word ushr 8) and 0xFF else word and 0xFF
            }
            in 0x8000..0xFFFF -> {
                val mapped = ((bankShiftRegister and 0x1FF) shl 15) or (a and 0x7FFF)
                val value = mainBus.readByte(mapped)
                bankedRomReads++
                bankedReadsByBank[bankShiftRegister and 0x1FF]++
                if (!mainBus.isCartridgeAddressMapped(mapped)) bankedRomOutOfRangeReads++
                lastBankedZ80Address = a
                lastBankedMainAddress = mapped and 0xFFFFFF
                lastBankedBank = bankShiftRegister and 0x1FF
                lastBankedValue = value and 0xFF
                value
            }
            else -> 0xFF
        }
    }

    fun writeByte(address: Int, value: Int) {
        val a = address and 0xFFFF
        val v = value and 0xFF
        when (a) {
            in 0x0000..0x3FFF -> {
                val offset = a and 0x1FFF
                val previous = mainBus.readZ80Ram(offset)
                mainBus.writeZ80Ram(offset, v)
                recordS3SoundRamAccess(offset, v, write = true)
                recordS3QueueWrite(offset, v)
                recordS3SfxTrackPointerWrite(offset)
                if (offset in 0x1C0A..0x1C0C && previous != 0 && v == 0) recordS3Flow('C', offset, previous)
            }
            in 0x4000..0x5FFF -> {
                val port = a and 3
                if ((port and 1) == 0) {
                    ymAddressWrites++
                    ymAddressLatch[port ushr 1] = v
                } else {
                    ymDataWrites++
                    recordYmDataWrite(ymAddressLatch[port ushr 1], v)
                }
                lastYmPort = port
                lastYmValue = v
                sound.writeYm2612(port, v)
            }
            in 0x6000..0x60FF -> {
                bankShiftRegister = (bankShiftRegister ushr 1) or ((v and 1) shl 8)
                bankWrites++
                bankShiftWrites++
                if (bankShiftWrites >= 9) bankShiftWrites = 0
            }
            0x7F11 -> { psgWrites++; lastPsgValue = v; sound.writePsg(v) }
            in 0x7F00..0x7FFF -> video.writePort(a and 0x1F, v)
            in 0x8000..0xFFFF -> Unit // Read window is mapped; writes are intentionally blocked in this base model.
        }
    }

    fun readIoPort(port: Int): Int = when (port and 0xFFFF) {
        in 0x4000..0x5FFF -> sound.readYm2612(port and 3)
        in 0x7F00..0x7FFF -> video.readPort(port and 0x1F) and 0xFF
        else -> 0xFF
    }

    fun writeIoPort(port: Int, value: Int) {
        when (port and 0xFFFF) {
            in 0x4000..0x5FFF -> {
                val ymPort = port and 3
                if ((ymPort and 1) == 0) {
                    ymAddressWrites++
                    ymAddressLatch[ymPort ushr 1] = value and 0xFF
                } else {
                    ymDataWrites++
                    recordYmDataWrite(ymAddressLatch[ymPort ushr 1], value)
                }
                lastYmPort = ymPort
                lastYmValue = value and 0xFF
                sound.writeYm2612(ymPort, value)
            }
            0x7F11 -> { psgWrites++; lastPsgValue = value and 0xFF; sound.writePsg(value) }
        }
    }


    private fun recordS3SoundRamAccess(offset: Int, value: Int, write: Boolean) {
        if (offset !in 0x1C05..0x1C0C) return
        val slot = offset - 0x1C05
        if (write) {
            s3SoundRamWriteCounts[slot]++
            s3SoundRamLastWrite[slot] = value and 0xFF
        } else {
            s3SoundRamReadCounts[slot]++
            s3SoundRamLastRead[slot] = value and 0xFF
        }
        s3SoundRamTraceOffsets[s3SoundRamTraceWriteIndex] = offset
        s3SoundRamTraceValues[s3SoundRamTraceWriteIndex] = value and 0xFF
        s3SoundRamTraceKinds[s3SoundRamTraceWriteIndex] = if (write) 'W' else 'R'
        s3SoundRamTraceWriteIndex = (s3SoundRamTraceWriteIndex + 1) % s3SoundRamTraceOffsets.size
        if (s3SoundRamTraceCount < s3SoundRamTraceOffsets.size) s3SoundRamTraceCount++
    }

    private fun recordS3RequestRead(offset: Int, value: Int) {
        if (offset !in 0x1C0A..0x1C0C || value == 0) return
        s3MailboxReadValues[offset - 0x1C0A][value and 0xFF]++
        recordS3Flow('R', offset, value)
    }

    private fun recordS3QueueWrite(offset: Int, value: Int) {
        if (value == 0) return
        val slot = when (offset) {
            0x1C05 -> 0
            0x1C06 -> 1
            0x1C07 -> 2
            0x1C09 -> 3
            else -> -1
        }
        if (slot < 0) return
        s3QueueWriteValues[slot][value and 0xFF]++
        recordS3Flow('W', offset, value)
    }

    private fun recordS3Flow(kind: Char, offset: Int, value: Int) {
        s3FlowKinds[s3FlowWriteIndex] = kind
        s3FlowOffsets[s3FlowWriteIndex] = offset
        s3FlowValues[s3FlowWriteIndex] = value and 0xFF
        s3FlowWriteIndex = (s3FlowWriteIndex + 1) % s3FlowOffsets.size
        if (s3FlowCount < s3FlowOffsets.size) s3FlowCount++
    }

    private fun recordYmDataWrite(register: Int, value: Int) {
        if (register != 0x28) return
        val channelCode = value and 0x07
        val channel = when (channelCode) {
            in 0..2 -> channelCode
            in 4..6 -> channelCode - 1
            else -> -1
        }
        if (channel in 0..5) {
            keyOnWritesByChannel[channel]++
            keyOnLastValueByChannel[channel] = value and 0xFF
            keyOnMaskWritesByChannel[channel][(value ushr 4) and 0x0F]++
        }
    }

    private fun recordS3SfxTrackPointerWrite(offset: Int) {
        val first = 0x1DF0
        val relative = offset - first
        if (relative < 0) return
        val track = relative / 0x30
        val field = relative % 0x30
        if (track !in 0..6 || field !in 3..4) return
        val base = first + track * 0x30
        val pointer = mainBus.readZ80Ram(base + 3) or (mainBus.readZ80Ram(base + 4) shl 8)
        val entry = s3SfxPointerTrace[s3SfxPointerTraceWriteIndex]
        entry[0] = track
        entry[1] = pointer
        entry[2] = mainBus.readZ80Ram(base)
        entry[3] = mainBus.readZ80Ram(base + 0x0B)
        s3SfxPointerTraceWriteIndex = (s3SfxPointerTraceWriteIndex + 1) % s3SfxPointerTrace.size
        if (s3SfxPointerTraceCount < s3SfxPointerTrace.size) s3SfxPointerTraceCount++
        s3SfxPointerWriteCounts[track]++
    }

    private fun valueHistogram(counts: LongArray): String = counts.indices
        .filter { counts[it] > 0L }
        .sortedByDescending { counts[it] }
        .take(8)
        .joinToString(",") { "%02X:%d".format(it, counts[it]) }
        .ifEmpty { "нет" }

    private fun trackSnapshot(base: Int): String {
        val control = mainBus.readZ80Ram(base)
        val voice = mainBus.readZ80Ram(base + 1)
        val pointer = mainBus.readZ80Ram(base + 3) or (mainBus.readZ80Ram(base + 4) shl 8)
        val volume = mainBus.readZ80Ram(base + 6)
        val voiceIndex = mainBus.readZ80Ram(base + 8)
        return "ctl=%02X voice=%02X ptr=%04X vol=%02X raw+08=%02X".format(control, voice, pointer, volume, voiceIndex)
    }

    fun diagnostics(): String = buildString {
        append("Z80→звук: YM addr/data=$ymAddressWrites/$ymDataWrites; ")
        append("PSG=$psgWrites last=0x%02X; ".format(lastPsgValue))
        append("bank writes=$bankWrites bank=0x%03X shiftBits=$bankShiftWrites; ".format(bankShiftRegister))
        append("last YM port=$lastYmPort value=0x%02X".format(lastYmValue))
        appendLine()
        append("Sonic 3 SMPS RAM: ")
        for (offset in 0x1C05..0x1C0C) {
            val slot = offset - 0x1C05
            if (slot > 0) append(" | ")
            append("%04X R=%d(last=%02X) W=%d(last=%02X)".format(
                offset, s3SoundRamReadCounts[slot], s3SoundRamLastRead[slot],
                s3SoundRamWriteCounts[slot], s3SoundRamLastWrite[slot]))
        }
        appendLine()
        append("Z80 bank window: reads=$bankedRomReads last=$%04X bank=$%03X→$%06X value=%02X".format(
            lastBankedZ80Address, lastBankedBank, lastBankedMainAddress, lastBankedValue))
        appendLine()
        append("Sonic 3 sound RAM trace: ")
        for (i in 0 until s3SoundRamTraceCount) {
            val index = (s3SoundRamTraceWriteIndex - s3SoundRamTraceCount + i + s3SoundRamTraceOffsets.size) % s3SoundRamTraceOffsets.size
            if (i > 0) append(' ')
            append("%c%04X=%02X".format(s3SoundRamTraceKinds[index], s3SoundRamTraceOffsets[index], s3SoundRamTraceValues[index]))
        }
        appendLine()
        append("SMPS nonzero mailbox reads: music=")
        append(valueHistogram(s3MailboxReadValues[0]))
        append(" SFX0=")
        append(valueHistogram(s3MailboxReadValues[1]))
        append(" SFX1=")
        append(valueHistogram(s3MailboxReadValues[2]))
        appendLine()
        append("SMPS queue writes: Q0=")
        append(valueHistogram(s3QueueWriteValues[0]))
        append(" Q1=")
        append(valueHistogram(s3QueueWriteValues[1]))
        append(" Q2=")
        append(valueHistogram(s3QueueWriteValues[2]))
        append(" nextSound=")
        append(valueHistogram(s3QueueWriteValues[3]))
        appendLine()
        append("SMPS handoff nonzero trace: ")
        for (i in 0 until s3FlowCount) {
            val index = (s3FlowWriteIndex - s3FlowCount + i + s3FlowOffsets.size) % s3FlowOffsets.size
            if (i > 0) append(' ')
            append("%c%04X=%02X".format(s3FlowKinds[index], s3FlowOffsets[index], s3FlowValues[index]))
        }
        appendLine()
        append("SMPS music tracks: ")
        for (track in 0 until 9) {
            if (track > 0) append(" | ")
            append("M$track ")
            append(trackSnapshot(0x1C40 + track * 0x30))
        }
        appendLine()
        append("SMPS SFX tracks: ")
        for (track in 0 until 7) {
            if (track > 0) append(" | ")
            append("S$track ")
            append(trackSnapshot(0x1DF0 + track * 0x30))
        }
        appendLine()
        append("YM KEY-ON/OFF writes by channel: ")
        append((0 until 6).joinToString(" ") { channel ->
            val masks = keyOnMaskWritesByChannel[channel]
            val on = masks.indices.filter { it != 0 }.sumOf { masks[it] }
            val off = masks[0]
            "C$channel on=$on off=$off last=%02X mask=%X".format(
                keyOnLastValueByChannel[channel], keyOnLastValueByChannel[channel] ushr 4 and 0x0F)
        })
        appendLine()
        append("SFX pointer writes: ")
        append((0 until 7).joinToString(" ") { "S$it=${s3SfxPointerWriteCounts[it]}" })
        appendLine()
        append("SFX pointer trace: ")
        for (i in 0 until s3SfxPointerTraceCount) {
            val index = (s3SfxPointerTraceWriteIndex - s3SfxPointerTraceCount + i + s3SfxPointerTrace.size) % s3SfxPointerTrace.size
            val event = s3SfxPointerTrace[index]
            if (i > 0) append(' ')
            append("S${event[0]}:%04X(c=%02X,d=%02X)".format(event[1], event[2], event[3]))
        }
        appendLine()
        val bankedS2Pointer = 0x1DF0 + 2 * 0x30
        val s2Pointer = mainBus.readZ80Ram(bankedS2Pointer + 3) or (mainBus.readZ80Ram(bankedS2Pointer + 4) shl 8)
        val s2PointerInWindow = s2Pointer in 0x8000..0xFFFF
        val s2Physical = if (s2PointerInWindow) {
            ((bankShiftRegister and 0x1FF) shl 15) or (s2Pointer and 0x7FFF)
        } else -1
        val s2PhysicalInRom = s2Physical in 0 until mainBus.cartridgeImageSize()
        append("S2 ROM pointer map: bank=$%03X Z80=$%04X ROM=%s byte=%s".format(
            bankShiftRegister and 0x1FF,
            s2Pointer,
            if (s2PhysicalInRom) "%06X".format(s2Physical) else "OUT-OF-WINDOW",
            if (s2PhysicalInRom) "%02X".format(mainBus.readByte(s2Physical)) else "--"))
        appendLine()
        append("Z80 bank ROM: image=${mainBus.cartridgeImageSize()} bytes reads=$bankedRomReads outOfRange=$bankedRomOutOfRangeReads topBanks=")
        append(bankedReadsByBank.indices.filter { bankedReadsByBank[it] > 0L }
            .sortedByDescending { bankedReadsByBank[it] }.take(8)
            .joinToString(",") { "%02X:%d".format(it, bankedReadsByBank[it]) }.ifEmpty { "нет" })
    }

    @Synchronized
    fun saveRamState(): ByteArray = StateIO.encode(0x5A384255) { out ->
        out.write(mainBus.saveZ80RamState())
        out.writeInt(bankShiftRegister)
        out.writeInt(bankShiftWrites)
    }

    @Synchronized
    fun loadRamState(state: ByteArray) {
        val parsed = StateIO.decode(state, 0x5A384255) { input ->
            val ramState = ByteArray(8 + 8 * 1024) // nested state includes magic/version + 8 KiB
            input.readFully(ramState)
            val bank = input.readInt()
            val writes = input.readInt()
            require(bank in 0..0x1FF && writes in 0..8)
            Triple(ramState, bank, writes)
        }
        // Nested memory RAM block is validated before any mutation.
        mainBus.loadZ80RamState(parsed.first)
        bankShiftRegister = parsed.second
        bankShiftWrites = parsed.third
    }
}
