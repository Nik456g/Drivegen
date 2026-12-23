package ru.megadrive.kotlin.emulator

/** 24-битная системная шина 68000 с базовым отображением устройств Mega Drive. */
class MemoryBus(
    private val rom: ByteArray,
    val video: VideoProcessor = VideoProcessor(),
    val controllers: ControllerPorts = ControllerPorts(),
    private val sound: Z80SoundDevice = MegaDriveSoundSystem()
) {
    private val workRam = ByteArray(0x10000)
    private val z80Ram = ByteArray(0x2000)
    private var z80BusRequested = false
    private var z80ResetAsserted = false
    private var ymAddressWritesFrom68000 = 0L
    private var ymDataWritesFrom68000 = 0L
    private var psgWritesFrom68000 = 0L
    /** Console hardware version register at $A10001 (region and video standard). */
    private val systemVersion: Int = detectSystemVersion(rom)
    private var z80RamWritesFrom68000 = 0L
    private var z80RamDeniedWritesFrom68000 = 0L

    // Sonic 3 SMPS-Z80 mailbox (Z80 RAM offsets documented by the S3/S&K driver):
    // 1C0A = music request, 1C0B/1C0C = SFX requests.
    private val s3MailboxWriteCounts = LongArray(3)
    private val s3MailboxLastValues = IntArray(3)
    private val s3MailboxTraceOffsets = IntArray(24)
    private val s3MailboxTraceValues = IntArray(24)
    private var s3MailboxTraceWriteIndex = 0
    private var s3MailboxTraceCount = 0
    /** Incremented on each low-going Z80 RESET edge (A11200 bit 0 = 0). */
    var z80ResetGeneration: Long = 0L
        private set

    init {
        // VDP DMA reads source words through the same 24-bit address map as 68000.
        // Without this connection memory-to-VDP DMA silently transfers nothing.
        video.dmaReadWord = { sourceAddress -> read16(sourceAddress) }
    }

    fun readByte(address: Int): Int {
        val a = address and 0xFFFFFF
        return when {
            a < 0x400000 -> if (a < rom.size) rom[a].toInt() and 0xFF else 0xFF
            a in 0xA00000..0xA01FFF -> if (z80RamAccessAllowedByMain()) z80Ram[a and 0x1FFF].toInt() and 0xFF else 0xFF
            a in 0xA04000..0xA04003 -> sound.readYm2612(a and 3) and 0xFF
            // $A10001 is the Genesis/Mega Drive version register, not DATA1.
            a == 0xA10001 -> systemVersion and 0xFF
            a in 0xA10000..0xA1001F -> controllers.read(a and 0x1F)
            a == 0xA11100 -> if (z80BusRequested) 0x00 else 0x01
            a == 0xA11200 -> if (z80ResetAsserted) 0x00 else 0x01
            a in 0xC00000..0xDFFFFF -> {
                val word = video.readPort(a and 0x1F)
                if ((a and 1) == 0) (word ushr 8) and 0xFF else word and 0xFF
            }
            a >= 0xE00000 -> workRam[a and 0xFFFF].toInt() and 0xFF
            else -> 0xFF
        }
    }

    fun read16(address: Int): Int {
        val a = address and 0xFFFFFF
        if (a in 0xC00000..0xDFFFFF) return video.readPort(a and 0x1F) and 0xFFFF
        if (a in 0xA04000..0xA04003) return sound.readYm2612(a and 3) and 0xFF
        return ((readByte(a) shl 8) or readByte((a + 1) and 0xFFFFFF)) and 0xFFFF
    }

    fun read32(address: Int): Int = (read16(address) shl 16) or read16((address + 2) and 0xFFFFFF)
    fun read8(address: Int): Int = readByte(address)

    fun writeByte(address: Int, value: Int) {
        val a = address and 0xFFFFFF
        val v = value and 0xFF
        when {
            a in 0xA00000..0xA01FFF -> {
                val offset = a and 0x1FFF
                if (z80RamAccessAllowedByMain()) {
                    z80Ram[offset] = v.toByte()
                    z80RamWritesFrom68000++
                    recordS3MailboxWrite(offset, v)
                } else if (offset in 0x1C0A..0x1C0C) {
                    // Count only attempts to alter the known sound-command mailbox
                    // without bus ownership; this catches missed BUSREQ handshakes.
                    z80RamDeniedWritesFrom68000++
                }
            }
            a in 0xA04000..0xA04003 -> {
                if (((a and 3) and 1) == 0) ymAddressWritesFrom68000++ else ymDataWritesFrom68000++
                sound.writeYm2612(a and 3, v)
            }
            // The hardware version register is read-only.
            a == 0xA10001 -> Unit
            a in 0xA10000..0xA1001F -> controllers.write(a and 0x1F, v)
            a == 0xA11100 -> z80BusRequested = (v and 1) != 0
            a == 0xA11200 -> {
                val asserted = (v and 1) == 0
                if (asserted && !z80ResetAsserted) z80ResetGeneration++
                z80ResetAsserted = asserted
            }
            a == 0xC00011 -> { psgWritesFrom68000++; sound.writePsg(v) }
            a >= 0xE00000 -> workRam[a and 0xFFFF] = v.toByte()
        }
    }

    fun write16(address: Int, value: Int) {
        val a = address and 0xFFFFFF
        val v = value and 0xFFFF
        when {
            a == 0xC00010 || a == 0xC00011 -> { psgWritesFrom68000++; sound.writePsg(v and 0xFF) }
            a in 0xC00000..0xDFFFFF -> video.writePort(a and 0x1F, v)
            a in 0xA04000..0xA04003 -> {
                if (((a and 3) and 1) == 0) ymAddressWritesFrom68000++ else ymDataWritesFrom68000++
                sound.writeYm2612(a and 3, v and 0xFF)
            }
            a == 0xA11100 || a == 0xA11200 -> writeByte(a, v ushr 8)
            else -> { writeByte(a, v ushr 8); writeByte((a + 1) and 0xFFFFFF, v) }
        }
    }

    fun write32(address: Int, value: Int) {
        write16(address, value ushr 16)
        write16((address + 2) and 0xFFFFFF, value)
    }
    fun write8(address: Int, value: Int) = writeByte(address, value)
    fun resetRam() = reset()

    fun reset() {
        workRam.fill(0); z80Ram.fill(0)
        z80BusRequested = false
        z80ResetAsserted = false
        ymAddressWritesFrom68000 = 0L
        ymDataWritesFrom68000 = 0L
        psgWritesFrom68000 = 0L
        z80RamWritesFrom68000 = 0L
        z80RamDeniedWritesFrom68000 = 0L
        s3MailboxWriteCounts.fill(0)
        s3MailboxLastValues.fill(0)
        s3MailboxTraceOffsets.fill(0)
        s3MailboxTraceValues.fill(0)
        s3MailboxTraceWriteIndex = 0
        s3MailboxTraceCount = 0
    }

    private fun recordS3MailboxWrite(offset: Int, value: Int) {
        val slot = offset - 0x1C0A
        if (slot !in 0..2) return
        s3MailboxWriteCounts[slot]++
        s3MailboxLastValues[slot] = value and 0xFF
        s3MailboxTraceOffsets[s3MailboxTraceWriteIndex] = offset
        s3MailboxTraceValues[s3MailboxTraceWriteIndex] = value and 0xFF
        s3MailboxTraceWriteIndex = (s3MailboxTraceWriteIndex + 1) % s3MailboxTraceOffsets.size
        if (s3MailboxTraceCount < s3MailboxTraceOffsets.size) s3MailboxTraceCount++
    }

    fun diagnostics(): String = buildString {
        append("System version \$A10001=0x%02X; ".format(systemVersion))
        append("68000→Z80: busRequested=$z80BusRequested resetAsserted=$z80ResetAsserted ")
        append("RAM writes=$z80RamWritesFrom68000 denied mailbox writes=$z80RamDeniedWritesFrom68000; ")
        append("YM address/data=$ymAddressWritesFrom68000/$ymDataWritesFrom68000; ")
        append("PSG writes=$psgWritesFrom68000; resetGeneration=$z80ResetGeneration")
        appendLine()
        append("Sonic 3 mailbox (68000): music[$1C0A]=0x%02X writes=%d, ".format(
            z80Ram[0x1C0A].toInt() and 0xFF, s3MailboxWriteCounts[0]))
        append("SFX0[$1C0B]=0x%02X writes=%d, ".format(
            z80Ram[0x1C0B].toInt() and 0xFF, s3MailboxWriteCounts[1]))
        append("SFX1[$1C0C]=0x%02X writes=%d; last values=%02X/%02X/%02X".format(
            z80Ram[0x1C0C].toInt() and 0xFF,
            s3MailboxWriteCounts[2],
            s3MailboxLastValues[0], s3MailboxLastValues[1], s3MailboxLastValues[2]))
        appendLine()
        append("Sonic 3 mailbox write trace: ")
        for (i in 0 until s3MailboxTraceCount) {
            val index = (s3MailboxTraceWriteIndex - s3MailboxTraceCount + i + s3MailboxTraceOffsets.size) % s3MailboxTraceOffsets.size
            if (i > 0) append(' ')
            append("%04X=%02X".format(s3MailboxTraceOffsets[index], s3MailboxTraceValues[index]))
        }
    }

    fun z80RamPreview(length: Int = 16): String {
        val count = length.coerceIn(0, 64)
        return z80Ram.take(count).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    }

    /** Возвращает true, когда Z80 отпущен из reset и имеет доступ к собственной шине. */
    fun canRunZ80(): Boolean = !z80ResetAsserted && !z80BusRequested

    private fun z80RamAccessAllowedByMain(): Boolean = z80BusRequested || z80ResetAsserted

    internal fun readZ80Ram(address: Int): Int = z80Ram[address and 0x1FFF].toInt() and 0xFF
    internal fun isCartridgeAddressMapped(address: Int): Boolean = (address and 0xFFFFFF) < rom.size
    internal fun cartridgeImageSize(): Int = rom.size
    internal fun writeZ80Ram(address: Int, value: Int) { z80Ram[address and 0x1FFF] = value.toByte() }

    @Synchronized
    fun saveRamState(): ByteArray = StateIO.encode(0x4D52414D) { out ->
        out.write(workRam)
        out.writeBoolean(z80BusRequested)
        out.writeBoolean(z80ResetAsserted)
    }

    @Synchronized
    fun loadRamState(state: ByteArray) {
        val parsed = StateIO.decode(state, 0x4D52414D) { input ->
            val ram = ByteArray(workRam.size).also(input::readFully)
            Triple(ram, input.readBoolean(), input.readBoolean())
        }
        parsed.first.copyInto(workRam)
        z80BusRequested = parsed.second
        z80ResetAsserted = parsed.third
    }

    @Synchronized
    fun saveZ80RamState(): ByteArray = StateIO.encode(0x5A52414D) { it.write(z80Ram) }

    @Synchronized
    fun loadZ80RamState(state: ByteArray) {
        val ram = StateIO.decode(state, 0x5A52414D) { input -> ByteArray(z80Ram.size).also(input::readFully) }
        ram.copyInto(z80Ram)
    }

    private fun detectSystemVersion(bytes: ByteArray): Int {
        if (bytes.size < 0x200) return 0xA0 // default overseas NTSC Genesis profile
        val region = String(bytes, 0x1F0, 0x10, Charsets.US_ASCII)
            .filter { it in 'A'..'Z' || it in 'a'..'z' }
            .uppercase()
        return when {
            region.startsWith('E') || region.startsWith('P') -> 0xE0 // overseas PAL
            'U' in region -> 0xA0 // overseas NTSC
            'J' in region -> 0x20 // Japanese NTSC
            else -> 0xA0
        }
    }
}
