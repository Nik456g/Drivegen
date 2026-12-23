package ru.megadrive.kotlin.emulator

import java.nio.ByteBuffer

class UnsupportedInstructionException(val opcode: Int, val address: Int) : IllegalStateException(
    "Код команды 0x%04X по адресу 0x%06X пока не поддерживается".format(opcode, address)
)

/** Кодировка команды распознана, но использует запрещённый режим эффективного адреса. */
private class IllegalInstructionEncodingException(
    val opcode: Int,
    val instructionAddress: Int,
    message: String
) : IllegalStateException(message)

/** Интерпретатор Motorola 68000. Набор инструкций расширяется поэтапно; пока не cycle-exact. */
class Cpu68000(private val bus: MemoryBus) {
    val d = IntArray(8)
    val a = IntArray(8)
    var pc: Int = 0
        private set
    var sr: Int = 0x2700
        private set
    var totalCycles: Long = 0
        private set
    var haltedOnUnsupported: Boolean = false
        private set
    val halted: Boolean get() = haltedOnUnsupported || stopped
    var stopped: Boolean = false
        private set
    var lastError: String? = null
        private set
    /** Последний принятый вектор исключения (например, 4 = ILLEGAL). */
    var lastExceptionVector: Int? = null
        private set
    /** Адрес инструкции, вызвавшей последнее синхронное исключение. */
    var lastExceptionInstructionAddress: Int? = null
        private set
    /** PC, сохранённый в кадре исключения. */
    var lastExceptionReturnPc: Int? = null
        private set
    private var lastOpcode: Int = 0
    private var currentInstructionAddress: Int = 0
    private var dataReadCount: Long = 0L
    private var lastDataReadPc: Int = 0
    private var lastDataReadOpcode: Int = 0
    private var lastDataReadAddress: Int = 0
    private var lastDataReadSize: Int = 0
    private var lastDataReadValue: Int = 0

    // A7 selects one of two hardware stack-pointer banks according to SR.S.
    private var userStackBank: Int = 0
    private var supervisorStackBank: Int = 0
    private fun supervisorMode(): Boolean = (sr and 0x2000) != 0
    val usp: Int get() = if (supervisorMode()) userStackBank else a[7]
    val ssp: Int get() = if (supervisorMode()) a[7] else supervisorStackBank

    // Кольцевой журнал последних инструкций. Храним только адреса и коды,
    // чтобы диагностика не создавала строк и объектов на каждом такте.
    private val traceAddresses = IntArray(16)
    private val traceOpcodes = IntArray(16)
    private var traceWriteIndex = 0
    private var traceCount = 0

    fun reset() {
        d.fill(0); a.fill(0)
        sr = 0x2700
        userStackBank = 0
        supervisorStackBank = bus.read32(0)
        totalCycles = 0
        haltedOnUnsupported = false
        stopped = false
        lastError = null
        lastExceptionVector = null
        lastExceptionInstructionAddress = null
        lastExceptionReturnPc = null
        lastOpcode = 0
        currentInstructionAddress = 0
        dataReadCount = 0L
        lastDataReadPc = 0; lastDataReadOpcode = 0; lastDataReadAddress = 0
        lastDataReadSize = 0; lastDataReadValue = 0
        traceAddresses.fill(0)
        traceOpcodes.fill(0)
        traceWriteIndex = 0
        traceCount = 0
        a[7] = supervisorStackBank
        pc = bus.read32(4) and 0xFFFFFF
    }

    fun step(): Int {
        if (haltedOnUnsupported || stopped) return 4
        val instructionAddress = pc
        currentInstructionAddress = instructionAddress
        val opcode = fetchWord()
        lastOpcode = opcode
        traceAddresses[traceWriteIndex] = instructionAddress
        traceOpcodes[traceWriteIndex] = opcode
        traceWriteIndex = (traceWriteIndex + 1) and (traceOpcodes.size - 1)
        if (traceCount < traceOpcodes.size) traceCount++
        val cycles = try {
            when {
                opcode == 0x4E71 -> 4 // NOP
                opcode == 0x4E70 -> executeResetInstruction()
                (opcode and 0xFFF0) == 0x4E60 -> executeMoveUsp(opcode)
                opcode in 0x4840..0x4847 -> executeSwap(opcode)
                ((opcode and 0xFB80) == 0x4880 && (((opcode ushr 3) and 7) != 0)) -> executeMovem(opcode)
                (opcode and 0xFFF8) == 0x4880 -> executeExtend(opcode, long = false)
                (opcode and 0xFFF8) == 0x48C0 -> executeExtend(opcode, long = true)
                (opcode and 0xFFC0) == 0x4840 -> executePea(opcode)
                (opcode and 0xF1C0) == 0x41C0 -> executeLea(opcode)
                (opcode and 0xFFC0) == 0x4AC0 -> executeTas(opcode)
                ((opcode and 0xFFC0) == 0x40C0 || (opcode and 0xFFC0) == 0x42C0 || (opcode and 0xFFC0) == 0x44C0 || (opcode and 0xFFC0) == 0x46C0) -> executeMoveStatus(opcode)
                (opcode == 0x003C || opcode == 0x007C || opcode == 0x023C || opcode == 0x027C || opcode == 0x0A3C || opcode == 0x0A7C) -> executeImmediateToStatus(opcode)
                ((opcode and 0xF138) == 0x0108) -> executeMovep(opcode)
                ((opcode and 0xFF00) == 0x0800 || (opcode and 0xF100) == 0x0100) -> executeBitOperation(opcode)
                ((opcode and 0xFF00) == 0x4200 || (opcode and 0xFF00) == 0x4400 || (opcode and 0xFF00) == 0x4600 || (opcode and 0xFF00) == 0x4A00) -> executeUnaryDn(opcode)
                (opcode and 0xF000) == 0x0000 -> executeImmediateDn(opcode)
                ((opcode and 0xF1F8) == 0xC140 || (opcode and 0xF1F8) == 0xC148 || (opcode and 0xF1F8) == 0xC188) -> executeExg(opcode)
                // Memory compare and extend arithmetic have encodings inside the
                // regular OR/ADD/SUB/CMP groups and must be decoded first.
                // CMPM uses size codes 00/01/10 only. Size 11 belongs to CMPA.L
                // in the same broad encoding family; do not swallow it here.
                (opcode and 0xF138) == 0xB108 && ((opcode ushr 6) and 3) != 3 -> executeCompareMemory(opcode)
                (opcode and 0xF130) == 0xD100 && ((opcode ushr 6) and 3) != 3 -> executeExtendArithmetic(opcode, subtract = false)
                (opcode and 0xF130) == 0x9100 && ((opcode ushr 6) and 3) != 3 -> executeExtendArithmetic(opcode, subtract = true)
                ((opcode and 0xF000) == 0x8000 || (opcode and 0xF000) == 0x9000 || (opcode and 0xF000) == 0xB000 || (opcode and 0xF000) == 0xC000 || (opcode and 0xF000) == 0xD000) -> executeRegisterAluDn(opcode)
                (opcode and 0xF8C0) == 0xE0C0 -> executeMemoryShift(opcode)
                (opcode and 0xF000) == 0xE000 -> executeRegisterShift(opcode)
                opcode == 0x4E75 -> { pc = popLong() and 0xFFFFFF; 16 } // RTS
                opcode == 0x4E73 -> executeRte() // RTE
                opcode == 0x4E72 -> executeStopInstruction()
                opcode == 0x4EF9 -> { pc = fetchLong() and 0xFFFFFF; 12 } // JMP abs.l
                opcode == 0x4EB9 -> { val target = fetchLong() and 0xFFFFFF; pushLong(pc); pc = target; 20 } // JSR abs.l
                opcode in 0x4E50..0x4E57 -> executeLink(opcode)
                opcode in 0x4E58..0x4E5F -> executeUnlink(opcode)
                opcode in 0x4ED0..0x4ED7 -> { pc = a[opcode and 7] and 0xFFFFFF; 8 } // JMP (An)
                opcode in 0x4E90..0x4E97 -> { pushLong(pc); pc = a[opcode and 7] and 0xFFFFFF; 16 } // JSR (An)
                (opcode and 0xFFC0) == 0x4E80 -> executeControlTransfer(opcode, subroutine = true)
                (opcode and 0xFFC0) == 0x4EC0 -> executeControlTransfer(opcode, subroutine = false)
                (opcode and 0xF100) == 0x7000 -> executeMoveQ(opcode)
                (opcode and 0xF000) in 0x1000..0x3000 -> executeRegisterMove(opcode)
                (opcode and 0xF000) == 0x5000 -> executeQuickArithmetic(opcode)
                (opcode and 0xF000) == 0x6000 -> executeBranch(opcode)
                else -> throw UnsupportedInstructionException(opcode, instructionAddress)
            }
        } catch (error: IllegalInstructionEncodingException) {
            // MC68000 group-1/2 frame contains old SR and current PC.
            // Keep the exact faulting opcode address separately for diagnostics.
            lastError = error.message
            lastExceptionVector = 4
            lastExceptionInstructionAddress = error.instructionAddress
            lastExceptionReturnPc = pc
            enterException(4, pc)
        } catch (error: UnsupportedInstructionException) {
            haltedOnUnsupported = true
            lastError = error.message
            totalCycles += 4
            throw error
        }
        totalCycles += cycles.toLong()
        return cycles
    }

    /** MOVEP — обмен словом или длинным словом с байтовыми портами через шаг 2. */
    private fun executeMovep(opcode: Int): Int {
        val dataRegister = (opcode ushr 9) and 7
        val addressRegister = opcode and 7
        val operation = (opcode ushr 6) and 3
        val address = (a[addressRegister] + fetchWord().toShort().toInt()) and 0xFFFFFF
        val size = if (operation == 0 || operation == 2) 2 else 4

        when (operation) {
            0, 1 -> { // (d16,An) -> Dn
                var value = 0
                repeat(size) { byteIndex ->
                    value = (value shl 8) or bus.read8((address + byteIndex * 2) and 0xFFFFFF)
                }
                // MOVEP.W updates the low word and preserves the upper word.
                // MOVEP.L replaces the complete data register.
                d[dataRegister] = if (size == 2) {
                    (d[dataRegister] and 0xFFFF0000.toInt()) or (value and 0xFFFF)
                } else {
                    value
                }
            }
            2, 3 -> { // Dn -> (d16,An)
                val value = d[dataRegister]
                repeat(size) { byteIndex ->
                    val shift = (size - 1 - byteIndex) * 8
                    bus.write8((address + byteIndex * 2) and 0xFFFFFF, value ushr shift)
                }
            }
        }
        // MOVEP does not modify condition codes.
        return if (size == 2) 16 else 24
    }

    private fun executeExg(opcode: Int): Int {
        val first = (opcode ushr 9) and 7
        val second = opcode and 7
        when (opcode and 0xF1F8) {
            0xC140 -> { val value = d[first]; d[first] = d[second]; d[second] = value }
            0xC148 -> { val value = a[first]; a[first] = a[second]; a[second] = value }
            0xC188 -> { val value = d[first]; d[first] = a[second]; a[second] = value }
        }
        return 6
    }

    private fun executeMovem(opcode: Int): Int {
        val memoryToRegisters = (opcode and 0x0400) != 0
        val size = if ((opcode and 0x0040) != 0) 4 else 2
        val mode = (opcode ushr 3) and 7
        val baseRegister = opcode and 7
        val registerMask = fetchWord()
        val predecrement = !memoryToRegisters && mode == 4
        val postincrement = memoryToRegisters && mode == 3
        var address = when (mode) {
            2, 3 -> a[baseRegister]
            4 -> a[baseRegister]
            5, 6, 7 -> resolveControlAddress(mode, baseRegister)
            else -> throw UnsupportedInstructionException(opcode, (pc - 4) and 0xFFFFFF)
        }
        var transferred = 0
        if (memoryToRegisters) {
            for (registerIndex in 0..15) {
                if ((registerMask and (1 shl registerIndex)) == 0) continue
                val raw = if (size == 2) bus.read16(address) else bus.read32(address)
                val value = if (size == 2) raw.toShort().toInt() else raw
                if (registerIndex < 8) d[registerIndex] = value else a[registerIndex - 8] = value
                address += size
                transferred++
            }
            if (postincrement) a[baseRegister] = address
        } else {
            if (predecrement) {
                // In predecrement form the mask bit order is reversed: A7..A0,D7..D0.
                for (maskBit in 0..15) {
                    if ((registerMask and (1 shl maskBit)) == 0) continue
                    val registerIndex = 15 - maskBit
                    address -= size
                    val value = if (registerIndex < 8) d[registerIndex] else a[registerIndex - 8]
                    if (size == 2) bus.write16(address, value) else bus.write32(address, value)
                    transferred++
                }
                a[baseRegister] = address
            } else {
                for (registerIndex in 0..15) {
                    if ((registerMask and (1 shl registerIndex)) == 0) continue
                    val value = if (registerIndex < 8) d[registerIndex] else a[registerIndex - 8]
                    if (size == 2) bus.write16(address, value) else bus.write32(address, value)
                    address += size
                    transferred++
                }
            }
        }
        return 8 + transferred * if (size == 4) 8 else 4
    }

    private fun executeTas(opcode: Int): Int {
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        requireDataAlterable(mode, register, opcode)
        val ea = resolveEa(mode, register, 1)
        val old = ea.read() and 0xFF
        ea.write(old or 0x80)
        ea.finish()
        setLogicFlags(old, 1)
        return if (mode == 0) 4 else 14
    }

    private fun executeMoveStatus(opcode: Int): Int {
        val operation = opcode and 0xFFC0
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        when (operation) {
            0x40C0, 0x42C0 -> {
                requireDataAlterable(mode, register, opcode)
                val ea = resolveEa(mode, register, 2)
                ea.write(if (operation == 0x40C0) sr else sr and 0x1F)
                ea.finish()
            }
            0x44C0, 0x46C0 -> {
                if (operation == 0x46C0 && !supervisorMode()) {
                    return enterException(8, (pc - 2) and 0xFFFFFF)
                }
                val ea = resolveEa(mode, register, 2, allowImmediate = true)
                val value = ea.read() and 0xFFFF
                ea.finish()
                if (operation == 0x44C0) writeStatusRegister((sr and 0xFFE0) or (value and 0x1F))
                else writeStatusRegister(value)
            }
        }
        return if (mode == 0) 6 else 12
    }

    private fun executeImmediateToStatus(opcode: Int): Int {
        val toSr = (opcode and 0x0040) != 0
        if (toSr && !supervisorMode()) return enterException(8, (pc - 2) and 0xFFFFFF)
        val immediate = fetchWord()
        val operation = opcode and 0x0F00
        val mask = if (toSr) 0xFFFF else 0x001F
        val old = if (toSr) sr else sr and 0x1F
        val value = when (operation) {
            0x0000 -> old or immediate
            0x0200 -> old and immediate
            0x0A00 -> old xor immediate
            else -> old
        } and mask
        if (toSr) writeStatusRegister(value) else writeStatusRegister((sr and 0xFFE0) or value)
        return 20
    }

    private fun executeBitOperation(opcode: Int): Int {
        val immediate = (opcode and 0xFF00) == 0x0800
        val operation = (opcode ushr 6) and 3 // BTST, BCHG, BCLR, BSET
        val bitNumber = if (immediate) fetchWord() else d[(opcode ushr 9) and 7]
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        requireDataAlterable(mode, register, opcode)
        val size = if (mode == 0) 4 else 1
        val ea = resolveEa(mode, register, size)
        val mask = sizeMask(size)
        val old = ea.read() and mask
        val bit = bitNumber % (size * 8)
        val bitMask = 1 shl bit
        val wasSet = (old and bitMask) != 0
        writeStatusRegister((sr and 0xFFFB) or (if (wasSet) 0 else 0x04))
        val result = when (operation) {
            1 -> old xor bitMask
            2 -> old and bitMask.inv()
            3 -> old or bitMask
            else -> old
        }
        if (operation != 0) ea.write(result)
        ea.finish()
        return if (mode == 0) 8 else if (operation == 0) 8 else 12
    }

    private fun executeSwap(opcode: Int): Int {
        val register = opcode and 7
        val value = d[register]
        val result = (value shl 16) or (value ushr 16)
        d[register] = result
        setLogicFlags(result, 4)
        return 4
    }

    private fun executeExtend(opcode: Int, long: Boolean): Int {
        val register = opcode and 7
        if (long) {
            d[register] = d[register].toShort().toInt()
            setLogicFlags(d[register], 4)
        } else {
            val low = d[register] and 0xFF
            val extended = low.toByte().toInt() and 0xFFFF
            d[register] = (d[register] and -0x10000) or extended
            setLogicFlags(extended, 2)
        }
        return 4
    }

    private fun executePea(opcode: Int): Int {
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        val address = resolveControlAddress(mode, register)
        pushLong(address)
        return 12
    }

    private fun executeLea(opcode: Int): Int {
        val destination = (opcode ushr 9) and 7
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        a[destination] = resolveControlAddress(mode, register)
        return 8
    }

    private fun executeUnaryDn(opcode: Int): Int {
        val operation = opcode and 0xFF00
        val sizeCode = (opcode ushr 6) and 3
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        if (sizeCode == 3) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        requireDataAlterable(mode, register, opcode)
        val ea = resolveEa(mode, register, size)
        val old = ea.read() and sizeMask(size)
        val result = when (operation) {
            0x4200 -> 0 // CLR
            0x4400 -> (-old) and sizeMask(size) // NEG
            0x4600 -> old.inv() and sizeMask(size) // NOT
            0x4A00 -> old // TST
            else -> old
        }
        if (operation != 0x4A00) ea.write(result)
        ea.finish()
        if (operation == 0x4400) setSubFlags(old, 0, result, size, affectExtend = true)
        else setLogicFlags(result, size)
        return when (mode) {
            0 -> if (size == 4) 6 else 4
            2, 3, 4 -> if (size == 4) 12 else 8
            else -> if (size == 4) 16 else 12
        }
    }

    private fun executeImmediateDn(opcode: Int): Int {
        val operation = opcode and 0x0F00
        if (operation != 0x0000 && operation != 0x0200 && operation != 0x0400 && operation != 0x0600 && operation != 0x0A00 && operation != 0x0C00) {
            throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        }
        val sizeCode = (opcode ushr 6) and 3
        if (sizeCode == 3) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        val immediate = when (size) { 1 -> fetchWord() and 0xFF; 2 -> fetchWord(); else -> fetchLong() }
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        requireDataAlterable(mode, register, opcode)
        val ea = resolveEa(mode, register, size)
        if (operation == 0x0C00 && !ea.writable) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val mask = sizeMask(size)
        val destination = ea.read() and mask
        val source = immediate and mask
        val result = when (operation) {
            0x0000 -> destination or source
            0x0200 -> destination and source
            0x0400, 0x0C00 -> (destination - source) and mask
            0x0600 -> (destination + source) and mask
            0x0A00 -> destination xor source
            else -> destination
        }
        if (operation != 0x0C00) ea.write(result)
        ea.finish()
        when (operation) {
            0x0400, 0x0C00 -> setSubFlags(destination, source, result, size, affectExtend = operation == 0x0400)
            0x0600 -> setAddFlags(destination, source, result, size)
            else -> setLogicFlags(result, size)
        }
        return if (mode == 0) { if (size == 4) 16 else 8 } else { if (size == 4) 28 else 16 }
    }

    private fun executeRegisterAluDn(opcode: Int): Int {
        val top = (opcode ushr 12) and 0xF
        val opMode = (opcode ushr 6) and 7
        val mode = (opcode ushr 3) and 7
        val eaRegister = opcode and 7
        val dataRegister = (opcode ushr 9) and 7

        // MULU/MULS and DIVU/DIVS: <ea>.W, Dn.
        if ((top == 0xC || top == 0x8) && (opMode == 3 || opMode == 7)) {
            val ea = resolveEa(mode, eaRegister, 2, allowImmediate = true)
            val sourceWord = ea.read() and 0xFFFF
            ea.finish()
            if (top == 0xC) {
                val left = if (opMode == 3) sourceWord else sourceWord.toShort().toInt()
                val right = if (opMode == 3) d[dataRegister] and 0xFFFF else d[dataRegister].toShort().toInt()
                val result = left * right
                d[dataRegister] = result
                setLogicFlags(result, 4)
                return 70
            }
            if (sourceWord == 0) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            val dividend = d[dataRegister]
            if (opMode == 3) {
                val unsignedDividend = dividend.toLong() and 0xFFFFFFFFL
                val quotient = unsignedDividend / sourceWord.toLong()
                val remainder = unsignedDividend % sourceWord.toLong()
                if (quotient > 0xFFFFL) {
                    writeStatusRegister((sr and 0xFFE0) or (sr and 0x10) or 0x02)
                } else {
                    d[dataRegister] = ((remainder.toInt() and 0xFFFF) shl 16) or (quotient.toInt() and 0xFFFF)
                    setLogicFlags(quotient.toInt(), 2)
                }
            } else {
                val divisor = sourceWord.toShort().toInt()
                val quotient = dividend / divisor
                val remainder = dividend % divisor
                if (quotient !in Short.MIN_VALUE..Short.MAX_VALUE) {
                    writeStatusRegister((sr and 0xFFE0) or (sr and 0x10) or 0x02)
                } else {
                    d[dataRegister] = ((remainder and 0xFFFF) shl 16) or (quotient and 0xFFFF)
                    setLogicFlags(quotient, 2)
                }
            }
            return 140
        }

        // ADDA/SUBA/CMPA use a word or long source and a 32-bit An destination.
        if (opMode == 3 || opMode == 7) {
            val sourceSize = if (opMode == 3) 2 else 4
            val ea = resolveEa(mode, eaRegister, sourceSize, allowImmediate = true)
            val rawSource = ea.read()
            ea.finish()
            val source = if (sourceSize == 2) rawSource.toShort().toInt() else rawSource
            val destination = a[dataRegister]
            when (top) {
                0x9 -> a[dataRegister] = destination - source
                0xD -> a[dataRegister] = destination + source
                0xB -> setSubFlags(destination, source, destination - source, 4, affectExtend = false)
                else -> throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            }
            return 8
        }

        val size = when (opMode) {
            0, 4 -> 1
            1, 5 -> 2
            2, 6 -> 4
            else -> throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        }
        val mask = sizeMask(size)
        if (opMode <= 2) {
            // EA -> Dn source rules differ by instruction family on MC68000:
            // ADD/SUB/CMP permit An direct for word/long, but not byte;
            // OR/AND do not permit An direct at any size.
            val byteOperation = size == 1
            val addressRegisterSourceAllowed =
                (top == 0x9 || top == 0xB || top == 0xD) && !byteOperation
            if (mode == 1 && !addressRegisterSourceAllowed) {
                throw IllegalInstructionEncodingException(
                    opcode,
                    (pc - 2) and 0xFFFFFF,
                    "Недопустимый источник An в команде 0x%04X по адресу 0x%06X".format(opcode, (pc - 2) and 0xFFFFFF)
                )
            }
            // <ea> -> Dn: OR, SUB, CMP, AND, ADD.
            val ea = resolveEa(mode, eaRegister, size, allowImmediate = true)
            val source = ea.read() and mask
            ea.finish()
            val destination = d[dataRegister] and mask
            val result = when (top) {
                0x8 -> destination or source
                0x9 -> destination - source
                0xB -> destination - source
                0xC -> destination and source
                0xD -> destination + source
                else -> throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            } and mask
            if (top != 0xB) d[dataRegister] = (d[dataRegister] and mask.inv()) or result
            when (top) {
                0x9 -> setSubFlags(destination, source, result, size, affectExtend = true)
                0xB -> setSubFlags(destination, source, result, size, affectExtend = false)
                0xD -> setAddFlags(destination, source, result, size)
                else -> setLogicFlags(result, size)
            }
            return if (mode == 0) 4 else if (size == 4) 14 else 8
        }

        // Dn -> <ea>: OR, SUB, EOR, AND, ADD.
        // An is not a data-alterable destination on the MC68000. In particular,
        // opcode $B348 decodes to EOR.W D1,A0 and must raise vector 4.
        if (mode == 1) {
            val operationName = when (top) {
                0x8 -> "OR"
                0x9 -> "SUB"
                0xB -> "EOR"
                0xC -> "AND"
                0xD -> "ADD"
                else -> "ALU"
            }
            val sizeName = when (size) { 1 -> "B"; 2 -> "W"; else -> "L" }
            val disassembly = "$operationName.$sizeName D$dataRegister,A$eaRegister"
            throw IllegalInstructionEncodingException(
                opcode,
                (pc - 2) and 0xFFFFFF,
                "Недопустимая команда $disassembly (0x%04X) по адресу 0x%06X: An не является допустимым назначением для этой операции. Выполнено исключение 4 (ILLEGAL).".format(opcode, (pc - 2) and 0xFFFFFF)
            )
        }
        requireDataAlterable(mode, eaRegister, opcode)
        val ea = resolveEa(mode, eaRegister, size)
        if (!ea.writable) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val source = d[dataRegister] and mask
        val destination = ea.read() and mask
        val result = when (top) {
            0x8 -> destination or source
            0x9 -> destination - source
            0xB -> destination xor source
            0xC -> destination and source
            0xD -> destination + source
            else -> throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        } and mask
        ea.write(result)
        ea.finish()
        when (top) {
            0x9 -> setSubFlags(destination, source, result, size, affectExtend = true)
            0xD -> setAddFlags(destination, source, result, size)
            else -> setLogicFlags(result, size)
        }
        return if (mode == 0) 4 else if (size == 4) 14 else 8
    }

    /** CMPM: compare source (Ay)+ with destination (Ax)+, preserving X. */
    private fun executeCompareMemory(opcode: Int): Int {
        val sizeCode = (opcode ushr 6) and 3
        if (sizeCode == 3) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        val sourceRegister = opcode and 7
        val destinationRegister = (opcode ushr 9) and 7
        val sourceAddress = a[sourceRegister] and 0xFFFFFF
        val source = readMemory(sourceAddress, size) and sizeMask(size)
        a[sourceRegister] += if (size == 1 && sourceRegister == 7) 2 else size
        val destinationAddress = a[destinationRegister] and 0xFFFFFF
        val destination = readMemory(destinationAddress, size) and sizeMask(size)
        a[destinationRegister] += if (size == 1 && destinationRegister == 7) 2 else size
        val result = (destination - source) and sizeMask(size)
        setSubFlags(destination, source, result, size, affectExtend = false)
        return if (size == 4) 20 else 12
    }

    /** ADDX/SUBX for data registers and predecrement memory operands. */
    private fun executeExtendArithmetic(opcode: Int, subtract: Boolean): Int {
        val sizeCode = (opcode ushr 6) and 3
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        val mask = sizeMask(size)
        val sign = sizeSign(size)
        val sourceRegister = opcode and 7
        val destinationRegister = (opcode ushr 9) and 7
        val memoryMode = (opcode and 0x0008) != 0
        val source: Int
        val destination: Int
        if (memoryMode) {
            val sourceStep = if (size == 1 && sourceRegister == 7) 2 else size
            a[sourceRegister] -= sourceStep
            source = readMemory(a[sourceRegister], size) and mask
            val destinationStep = if (size == 1 && destinationRegister == 7) 2 else size
            a[destinationRegister] -= destinationStep
            destination = readMemory(a[destinationRegister], size) and mask
        } else {
            source = d[sourceRegister] and mask
            destination = d[destinationRegister] and mask
        }

        val extendIn = if ((sr and 0x10) != 0) 1L else 0L
        val unsignedSource = source.toLong() and mask.toLong()
        val unsignedDestination = destination.toLong() and mask.toLong()
        val wideResult = if (subtract) unsignedDestination - unsignedSource - extendIn
            else unsignedDestination + unsignedSource + extendIn
        val result = (wideResult and mask.toLong()).toInt()
        val carryOrBorrow = if (subtract) wideResult < 0L else wideResult > mask.toLong()

        val modulus = mask.toLong() + 1L
        fun signed(value: Int): Long {
            val raw = value.toLong() and mask.toLong()
            return if ((raw and sign.toLong()) != 0L) raw - modulus else raw
        }
        val signedResult = if (subtract) signed(destination) - signed(source) - extendIn
            else signed(destination) + signed(source) + extendIn
        val minimum = -(modulus / 2L)
        val maximum = (modulus / 2L) - 1L
        val overflow = signedResult < minimum || signedResult > maximum
        val oldZero = (sr and 0x04) != 0
        val xAndC = if (carryOrBorrow) 0x11 else 0x00
        val n = if ((result and sign) != 0) 0x08 else 0
        val z = if (result == 0 && oldZero) 0x04 else 0
        val v = if (overflow) 0x02 else 0
        writeStatusRegister((sr and 0xFFE0) or xAndC or n or z or v)

        if (memoryMode) {
            writeMemory(a[destinationRegister], size, result)
        } else {
            d[destinationRegister] = (d[destinationRegister] and mask.inv()) or result
        }
        return when {
            memoryMode && size == 4 -> 30
            memoryMode -> 18
            size == 4 -> 8
            else -> 4
        }
    }

    /** Однобитовые сдвиги и циклические сдвиги слова в памяти (ASR/ASL/LSR/LSL/ROXR/ROXL/ROR/ROL). */
    private fun executeMemoryShift(opcode: Int): Int {
        val operation = (opcode ushr 9) and 7
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        val validEa = mode in 2..6 || (mode == 7 && register in 0..1)
        if (!validEa) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)

        val ea = resolveEa(mode, register, 2)
        val old = ea.read() and 0xFFFF
        val oldExtend = (sr and 0x10) != 0
        val oldSign = (old and 0x8000) != 0
        var carry = 0
        var result = old
        var overflow = false
        var extendOut = oldExtend

        when (operation) {
            0 -> { // ASR.W: preserve sign bit.
                carry = old and 1
                result = (old ushr 1) or (if (oldSign) 0x8000 else 0)
                extendOut = carry != 0
            }
            1 -> { // ASL.W
                carry = (old ushr 15) and 1
                result = (old shl 1) and 0xFFFF
                overflow = oldSign != ((result and 0x8000) != 0)
                extendOut = carry != 0
            }
            2 -> { // LSR.W
                carry = old and 1
                result = old ushr 1
                extendOut = carry != 0
            }
            3 -> { // LSL.W
                carry = (old ushr 15) and 1
                result = (old shl 1) and 0xFFFF
                overflow = oldSign != ((result and 0x8000) != 0)
                extendOut = carry != 0
            }
            4 -> { // ROXR.W through X.
                carry = old and 1
                result = (old ushr 1) or (if (oldExtend) 0x8000 else 0)
                extendOut = carry != 0
            }
            5 -> { // ROXL.W through X.
                carry = (old ushr 15) and 1
                result = ((old shl 1) or if (oldExtend) 1 else 0) and 0xFFFF
                extendOut = carry != 0
            }
            6 -> { // ROR.W; X is unaffected.
                carry = old and 1
                result = (old ushr 1) or (carry shl 15)
            }
            7 -> { // ROL.W; X is unaffected.
                carry = (old ushr 15) and 1
                result = ((old shl 1) or carry) and 0xFFFF
            }
        }

        ea.write(result)
        ea.finish()
        val xBit = if (operation == 6 || operation == 7) sr and 0x10 else if (extendOut) 0x10 else 0
        val nBit = if ((result and 0x8000) != 0) 0x08 else 0
        val zBit = if (result == 0) 0x04 else 0
        val vBit = if ((operation == 1 || operation == 3) && overflow) 0x02 else 0
        val cBit = if (carry != 0) 0x01 else 0
        writeStatusRegister((sr and 0xFFE0) or xBit or nBit or zBit or vBit or cBit)

        return when (mode) {
            2, 3, 4 -> 12
            5 -> 16
            6 -> 18
            7 -> if (register == 0) 16 else 20
            else -> 12
        }
    }

    private fun executeRegisterShift(opcode: Int): Int {
        val sizeCode = (opcode ushr 6) and 3
        // Register shifts encode the operation in bits 5..3; these bits are
        // not an effective-address mode. Size code 3 denotes memory shifts.
        if (sizeCode == 3) {
            throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        }
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        val mask = sizeMask(size)
        val sign = sizeSign(size)
        val register = opcode and 7
        val old = d[register] and mask
        val left = (opcode and 0x0100) != 0
        val kind = (opcode ushr 3) and 3
        val count = if ((opcode and 0x0020) != 0) {
            d[(opcode ushr 9) and 7] and 0x3F
        } else {
            ((opcode ushr 9) and 7).let { if (it == 0) 8 else it }
        }
        var value = old
        var carry = 0
        var extend = (sr and 0x10) != 0
        var overflow = false
        repeat(count) {
            val beforeSign = (value and sign) != 0
            when (kind) {
                0 -> { // ASR/ASL
                    if (left) {
                        carry = if (beforeSign) 1 else 0
                        value = (value shl 1) and mask
                        overflow = overflow || (((value and sign) != 0) != beforeSign)
                    } else {
                        carry = value and 1
                        value = (value ushr 1) or (if (beforeSign) sign else 0)
                    }
                    extend = carry != 0
                }
                1 -> { // LSR/LSL
                    if (left) { carry = if (beforeSign) 1 else 0; value = (value shl 1) and mask }
                    else { carry = value and 1; value = value ushr 1 }
                    extend = carry != 0
                }
                2 -> { // ROXR/ROXL
                    val oldExtend = if (extend) 1 else 0
                    if (left) { carry = if (beforeSign) 1 else 0; value = ((value shl 1) or oldExtend) and mask }
                    else { carry = value and 1; value = (value ushr 1) or (oldExtend * sign) }
                    extend = carry != 0
                }
                3 -> { // ROR/ROL
                    if (left) { carry = if (beforeSign) 1 else 0; value = ((value shl 1) or carry) and mask }
                    else { carry = value and 1; value = (value ushr 1) or (carry * sign) }
                }
            }
        }
        d[register] = (d[register] and mask.inv()) or value
        val xBit = if (kind == 3) (sr and 0x10) else if (extend) 0x10 else 0
        val vBit = if (kind == 0 && left && overflow) 0x02 else 0
        val nBit = if ((value and sign) != 0) 0x08 else 0
        val zBit = if (value == 0) 0x04 else 0
        val cBit = if (count != 0 && carry != 0) 0x01 else 0
        writeStatusRegister((sr and 0xFFE0) or xBit or nBit or zBit or vBit or cBit)
        return 6 + count * 2
    }

    private fun sizeMask(size: Int): Int = when (size) { 1 -> 0xFF; 2 -> 0xFFFF; else -> -1 }
    private fun sizeSign(size: Int): Int = when (size) { 1 -> 0x80; 2 -> 0x8000; else -> Int.MIN_VALUE }


    private val eaKindNone = 0
    private val eaKindDataRegister = 1
    private val eaKindAddressRegister = 2
    private val eaKindMemory = 3
    private val eaKindImmediate = 4

    /** Mutable effective-address object reused for every instruction. */
    private inner class EaOperand {
        private var kind = eaKindNone
        private var register = 0
        private var address = 0
        private var size = 2
        private var immediate = 0
        private var postIncrement = 0
        private var memoryWritable = true
        val writable: Boolean
            get() = kind == eaKindDataRegister || (kind == eaKindMemory && memoryWritable)

        fun bindDataRegister(reg: Int, operandSize: Int) {
            kind = eaKindDataRegister
            register = reg
            size = operandSize
            postIncrement = 0
            memoryWritable = true
        }

        fun bindAddressRegister(reg: Int, operandSize: Int) {
            kind = eaKindAddressRegister
            register = reg
            size = operandSize
            postIncrement = 0
            memoryWritable = false
        }

        fun bindMemory(at: Int, operandSize: Int, incrementRegister: Int = -1,
                       increment: Int = 0, canWrite: Boolean = true) {
            kind = eaKindMemory
            address = at and 0xFFFFFF
            size = operandSize
            register = incrementRegister
            postIncrement = increment
            memoryWritable = canWrite
        }

        fun bindImmediate(value: Int, operandSize: Int) {
            kind = eaKindImmediate
            immediate = value
            size = operandSize
            postIncrement = 0
            memoryWritable = false
        }

        fun read(): Int = when (kind) {
            eaKindDataRegister -> d[register] and sizeMask(size)
            eaKindAddressRegister -> a[register] and sizeMask(size)
            eaKindMemory -> {
                val value = readMemory(address, size) and sizeMask(size)
                lastDataReadPc = currentInstructionAddress
                lastDataReadOpcode = lastOpcode
                lastDataReadAddress = address and 0xFFFFFF
                lastDataReadSize = size
                lastDataReadValue = value
                dataReadCount++
                value
            }
            eaKindImmediate -> immediate and sizeMask(size)
            else -> error("Эффективный адрес не настроен")
        }

        fun write(value: Int) {
            val masked = value and sizeMask(size)
            when (kind) {
                eaKindDataRegister -> d[register] = (d[register] and sizeMask(size).inv()) or masked
                eaKindMemory -> {
                    check(memoryWritable) { "Запись через PC-relative эффективный адрес запрещена" }
                    writeMemory(address, size, masked)
                }
                else -> throw IllegalStateException("Эффективный адрес доступен только для чтения")
            }
        }

        fun finish() {
            if (postIncrement != 0) a[register] += postIncrement
            postIncrement = 0
        }
    }

    private val eaScratch = EaOperand()

    private fun readMemory(address: Int, size: Int): Int {
        val normalized = address and 0xFFFFFF
        return when (size) {
            1 -> bus.read8(normalized) and 0xFF
            2 -> bus.read16(normalized) and 0xFFFF
            else -> bus.read32(normalized)
        }
    }

    private fun writeMemory(address: Int, size: Int, value: Int) {
        val normalized = address and 0xFFFFFF
        when (size) {
            1 -> bus.write8(normalized, value)
            2 -> bus.write16(normalized, value)
            else -> bus.write32(normalized, value)
        }
    }

    /** Resolve EA using one reusable operand; callers must finish/read/write it before resolving another EA. */
    private fun resolveEa(mode: Int, register: Int, size: Int, allowImmediate: Boolean = false): EaOperand {
        val operand = eaScratch
        when (mode) {
            0 -> operand.bindDataRegister(register, size)
            1 -> {
                require(size != 1) { "Байтовый доступ к адресному регистру запрещён" }
                operand.bindAddressRegister(register, size)
            }
            2 -> operand.bindMemory(a[register], size)
            3 -> {
                val increment = if (size == 1 && register == 7) 2 else size
                operand.bindMemory(a[register], size, register, increment)
            }
            4 -> {
                val decrement = if (size == 1 && register == 7) 2 else size
                a[register] -= decrement
                operand.bindMemory(a[register], size)
            }
            5 -> {
                val displacement = fetchWord().toShort().toInt()
                operand.bindMemory(a[register] + displacement, size)
            }
            6 -> {
                val extension = fetchWord()
                if ((extension and 0x0100) != 0) throw UnsupportedInstructionException(lastOpcode, (pc - 4) and 0xFFFFFF)
                val indexRegister = (extension ushr 12) and 7
                val indexValue = if ((extension and 0x8000) != 0) a[indexRegister] else d[indexRegister]
                val index = if ((extension and 0x0800) != 0) indexValue else indexValue.toShort().toInt()
                val displacement = (extension and 0xFF).toByte().toInt()
                operand.bindMemory(a[register] + index + displacement, size)
            }
            7 -> when (register) {
                0 -> operand.bindMemory(fetchWord().toShort().toInt(), size)
                1 -> operand.bindMemory(fetchLong(), size)
                2 -> {
                    val base = pc
                    val displacement = fetchWord().toShort().toInt()
                    operand.bindMemory(base + displacement, size, canWrite = false)
                }
                3 -> {
                    val base = pc
                    val extension = fetchWord()
                    if ((extension and 0x0100) != 0) throw UnsupportedInstructionException(lastOpcode, (pc - 4) and 0xFFFFFF)
                    val indexRegister = (extension ushr 12) and 7
                    val indexValue = if ((extension and 0x8000) != 0) a[indexRegister] else d[indexRegister]
                    val index = if ((extension and 0x0800) != 0) indexValue else indexValue.toShort().toInt()
                    val displacement = (extension and 0xFF).toByte().toInt()
                    operand.bindMemory(base + index + displacement, size, canWrite = false)
                }
                4 -> {
                    if (!allowImmediate) throw UnsupportedInstructionException(lastOpcode, (pc - 2) and 0xFFFFFF)
                    val value = when (size) {
                        1, 2 -> fetchWord().let { if (size == 1) it and 0xFF else it }
                        else -> fetchLong()
                    }
                    operand.bindImmediate(value, size)
                }
                else -> throw UnsupportedInstructionException(lastOpcode, (pc - 2) and 0xFFFFFF)
            }
            else -> throw UnsupportedInstructionException(lastOpcode, (pc - 2) and 0xFFFFFF)
        }
        return operand
    }

    /** JSR/JMP по всем допустимым режимам control addressing 68000. */
    private fun executeControlTransfer(opcode: Int, subroutine: Boolean): Int {
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        val valid = mode == 2 || mode == 5 || mode == 6 ||
            (mode == 7 && register in 0..3)
        if (!valid) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)

        val target = resolveControlAddress(mode, register) and 0xFFFFFF
        if (subroutine) pushLong(pc)
        pc = target

        return when (mode) {
            2 -> if (subroutine) 16 else 8
            5 -> if (subroutine) 18 else 10
            6 -> if (subroutine) 22 else 14
            7 -> when (register) {
                0 -> if (subroutine) 18 else 10 // absolute short
                1 -> if (subroutine) 20 else 12 // absolute long
                2 -> if (subroutine) 18 else 10 // d16(PC)
                else -> if (subroutine) 22 else 14 // d8(PC,Xn)
            }
            else -> 4 // guarded above; keeps the expression exhaustive
        }
    }

    /** Эффективный адрес для LEA/PEA; режимы с изменением An здесь не разрешены. */
    private fun resolveControlAddress(mode: Int, register: Int): Int = when (mode) {
        2 -> a[register]
        5 -> (a[register] + fetchWord().toShort().toInt())
        6 -> {
            val extension = fetchWord()
            if ((extension and 0x0100) != 0) throw UnsupportedInstructionException(lastOpcode, (pc - 4) and 0xFFFFFF)
            val indexRegister = (extension ushr 12) and 7
            val indexValue = if ((extension and 0x8000) != 0) a[indexRegister] else d[indexRegister]
            val index = if ((extension and 0x0800) != 0) indexValue else indexValue.toShort().toInt()
            (a[register] + index + (extension and 0xFF).toByte().toInt())
        }
        7 -> when (register) {
            0 -> fetchWord().toShort().toInt()
            1 -> fetchLong()
            2 -> { val base = pc; (base + fetchWord().toShort().toInt()) }
            3 -> {
                val base = pc
                val extension = fetchWord()
                if ((extension and 0x0100) != 0) throw UnsupportedInstructionException(lastOpcode, (pc - 4) and 0xFFFFFF)
                val indexRegister = (extension ushr 12) and 7
                val indexValue = if ((extension and 0x8000) != 0) a[indexRegister] else d[indexRegister]
                val index = if ((extension and 0x0800) != 0) indexValue else indexValue.toShort().toInt()
                (base + index + (extension and 0xFF).toByte().toInt())
            }
            else -> throw UnsupportedInstructionException(lastOpcode, (pc - 2) and 0xFFFFFF)
        }
        else -> throw UnsupportedInstructionException(lastOpcode, (pc - 2) and 0xFFFFFF)
    }

    private fun requireDataAlterable(mode: Int, register: Int, opcode: Int) {
        if (mode == 1 || (mode == 7 && register >= 2)) {
            val address = (pc - 2) and 0xFFFFFF
            throw IllegalInstructionEncodingException(
                opcode,
                address,
                "Недопустимый режим адресации в команде 0x%04X по адресу 0x%06X".format(opcode, address)
            )
        }
    }

    private fun setLogicFlags(result: Int, size: Int) {
        val value = result and sizeMask(size)
        val n = if ((value and sizeSign(size)) != 0) 0x08 else 0
        val z = if (value == 0) 0x04 else 0
        writeStatusRegister((sr and 0xFFE0) or (sr and 0x10) or n or z)
    }

    private fun setAddFlags(left: Int, right: Int, result: Int, size: Int) {
        val mask = sizeMask(size)
        val sign = sizeSign(size)
        val aValue = left and mask
        val bValue = right and mask
        val rValue = result and mask
        val carry = if (size == 4) {
            (aValue.toLong() and 0xFFFFFFFFL) + (bValue.toLong() and 0xFFFFFFFFL) > 0xFFFFFFFFL
        } else aValue.toLong() + bValue.toLong() > mask.toLong()
        val overflow = ((aValue.inv() xor bValue) and (aValue xor rValue) and sign) != 0
        val x = if (carry) 0x10 else 0
        val c = if (carry) 0x01 else 0
        val v = if (overflow) 0x02 else 0
        val n = if ((rValue and sign) != 0) 0x08 else 0
        val z = if (rValue == 0) 0x04 else 0
        writeStatusRegister((sr and 0xFFE0) or x or n or z or v or c)
    }

    private fun setSubFlags(left: Int, right: Int, result: Int, size: Int, affectExtend: Boolean) {
        val mask = sizeMask(size)
        val sign = sizeSign(size)
        val aValue = left and mask
        val bValue = right and mask
        val rValue = result and mask
        val borrow = if (size == 4) (aValue.toLong() and 0xFFFFFFFFL) < (bValue.toLong() and 0xFFFFFFFFL)
            else aValue < bValue
        val overflow = ((aValue xor bValue) and (aValue xor rValue) and sign) != 0
        val x = if (affectExtend && borrow) 0x10 else if (affectExtend) 0 else sr and 0x10
        val c = if (borrow) 0x01 else 0
        val v = if (overflow) 0x02 else 0
        val n = if ((rValue and sign) != 0) 0x08 else 0
        val z = if (rValue == 0) 0x04 else 0
        writeStatusRegister((sr and 0xFFE0) or x or n or z or v or c)
    }

    private fun executeLink(opcode: Int): Int {
        val register = opcode and 7
        val displacement = fetchWord().toShort().toInt()
        pushLong(a[register])
        a[register] = a[7]
        a[7] = a[7] + displacement
        return 16
    }

    private fun executeUnlink(opcode: Int): Int {
        val register = opcode and 7
        a[7] = a[register]
        a[register] = popLong()
        return 12
    }

    /** MOVE between data/address registers and immediate-to-data-register forms. */
    /** MOVE/MOVEA с основными режимами адресации данных и памяти. */
    private fun executeRegisterMove(opcode: Int): Int {
        val top = (opcode ushr 12) and 0xF
        val size = when (top) { 1 -> 1; 3 -> 2; else -> 4 }
        val sourceMode = (opcode ushr 3) and 7
        val sourceReg = opcode and 7
        val destinationMode = (opcode ushr 6) and 7
        val destinationReg = (opcode ushr 9) and 7
        val sourceEa = resolveEa(sourceMode, sourceReg, size, allowImmediate = true)
        val value = sourceEa.read() and sizeMask(size)
        sourceEa.finish()

        if (destinationMode == 1) {
            if (size == 1) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            a[destinationReg] = if (size == 2) value.toShort().toInt() else value
            return if (sourceMode == 0) 4 else 8
        }

        if (destinationMode == 7 && destinationReg >= 2) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val destinationEa = resolveEa(destinationMode, destinationReg, size)
        if (!destinationEa.writable) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        destinationEa.write(value)
        destinationEa.finish()
        setMoveFlags(value, size)
        return when {
            sourceMode == 0 && destinationMode == 0 -> 4
            size == 4 -> 12
            else -> 8
        }
    }

    /** ADDQ/SUBQ для Dn и An; остальные режимы адресации пока отмечаются как неподдерживаемые. */
    /** ADDQ/SUBQ для Dn, An и доступных областей памяти. */
    private fun executeQuickArithmetic(opcode: Int): Int {
        val quick = ((opcode ushr 9) and 7).let { if (it == 0) 8 else it }
        val subtract = (opcode and 0x0100) != 0
        val sizeCode = (opcode ushr 6) and 3
        val mode = (opcode ushr 3) and 7
        val register = opcode and 7
        if (sizeCode == 3) {
            val condition = (opcode ushr 8) and 0x0F
            if (mode == 1) { // DBcc Dn,disp16
                // Как и у Bcc.W, база смещения DBcc — PC сразу после
                // основного слова команды, до чтения слова displacement.
                val displacementBase = pc
                val displacement = fetchWord().toShort().toInt()
                if (!testCondition(condition)) {
                    val counter = (d[register] - 1) and 0xFFFF
                    d[register] = (d[register] and 0xFFFF0000.toInt()) or counter
                    if (counter != 0xFFFF) {
                        pc = (displacementBase + displacement) and 0xFFFFFF
                        return 10
                    }
                }
                return 12
            }
            // Scc writes one byte to any data-alterable effective address,
            // not just Dn. Sonic 3 uses forms such as ST (xxx).W.
            requireDataAlterable(mode, register, opcode)
            val ea = resolveEa(mode, register, 1)
            if (!ea.writable) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            ea.write(if (testCondition(condition)) 0xFF else 0x00)
            ea.finish()
            return when (mode) {
                0 -> 4
                2 -> 8
                3, 4 -> 10
                else -> 12
            }
        }
        val size = when (sizeCode) { 0 -> 1; 1 -> 2; else -> 4 }
        if (mode == 1) {
            if (size == 1) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
            a[register] = if (subtract) a[register] - quick else a[register] + quick
            return 8
        }
        requireDataAlterable(mode, register, opcode)
        val ea = resolveEa(mode, register, size)
        if (!ea.writable) throw UnsupportedInstructionException(opcode, (pc - 2) and 0xFFFFFF)
        val mask = sizeMask(size)
        val old = ea.read() and mask
        val result = if (subtract) (old - quick) and mask else (old + quick) and mask
        ea.write(result)
        ea.finish()
        if (subtract) setSubFlags(old, quick, result, size, affectExtend = true)
        else setAddFlags(old, quick, result, size)
        return when (mode) {
            0 -> if (size == 4) 8 else 4
            2, 3, 4 -> if (size == 4) 12 else 8
            else -> if (size == 4) 16 else 12
        }
    }

    private fun setMoveFlags(value: Int, size: Int) {
        val mask = when (size) { 1 -> 0xFF; 2 -> 0xFFFF; else -> -1 }
        val sign = when (size) { 1 -> 0x80; 2 -> 0x8000; else -> Int.MIN_VALUE }
        val v = value and mask
        val n = if ((v and sign) != 0) 0x08 else 0
        val z = if (v == 0) 0x04 else 0
        writeStatusRegister((sr and 0xFFE0) or (sr and 0x10) or n or z)
    }

    private fun executeMoveQ(opcode: Int): Int {
        val register = (opcode ushr 9) and 7
        val immediate = (opcode and 0xFF).toByte().toInt()
        d[register] = immediate
        setNegativeZeroFlags(immediate)
        return 4
    }

    private fun executeBranch(opcode: Int): Int {
        val condition = (opcode ushr 8) and 0x0F
        val encoded = opcode and 0xFF

        // У 68000 база относительного смещения — адрес сразу после слова
        // команды, а не PC после чтения дополнительного слова смещения.
        // Для Bcc.W/BRA.W/BSR.W fetchWord() сдвигает PC ещё на два байта,
        // поэтому сохраняем базу до чтения расширения.
        val displacementBase = pc
        val displacement = if (encoded == 0) {
            fetchWord().toShort().toInt()
        } else {
            encoded.toByte().toInt()
        }
        val returnAddress = pc
        val target = (displacementBase + displacement) and 0xFFFFFF

        if (condition == 1) {
            pushLong(returnAddress)
            pc = target
            return if (encoded == 0) 18 else 18
        }
        if (condition == 0 || testCondition(condition)) {
            pc = target
            return if (encoded == 0) 10 else 10
        }
        return if (encoded == 0) 12 else 8
    }

    private fun testCondition(condition: Int): Boolean {
        val c = (sr and 0x0001) != 0
        val v = (sr and 0x0002) != 0
        val z = (sr and 0x0004) != 0
        val n = (sr and 0x0008) != 0
        return when (condition) {
            0 -> true; 1 -> false
            2 -> !c && !z; 3 -> c || z; 4 -> !c; 5 -> c
            6 -> !z; 7 -> z; 8 -> !v; 9 -> v; 10 -> !n; 11 -> n
            12 -> n == v; 13 -> n != v; 14 -> !z && n == v; 15 -> z || n != v
            else -> false
        }
    }

    private fun setNegativeZeroFlags(value: Int) {
        val n = if (value < 0) 0x0008 else 0
        val z = if (value == 0) 0x0004 else 0
        val x = sr and 0x0010
        writeStatusRegister((sr and 0xFFE0) or x or n or z)
    }

    private fun writeStatusRegister(value: Int) {
        val normalized = value and 0xFFFF
        val wasSupervisor = supervisorMode()
        val becomesSupervisor = (normalized and 0x2000) != 0
        if (wasSupervisor != becomesSupervisor) {
            if (wasSupervisor) {
                supervisorStackBank = a[7]
                a[7] = userStackBank
            } else {
                userStackBank = a[7]
                a[7] = supervisorStackBank
            }
        }
        sr = normalized
    }

    private fun executeMoveUsp(opcode: Int): Int {
        if (!supervisorMode()) return enterException(8, (pc - 2) and 0xFFFFFF)
        val register = opcode and 7
        if ((opcode and 0x0008) == 0) userStackBank = a[register] // MOVE An,USP
        else a[register] = userStackBank // MOVE USP,An
        return 4
    }

    private fun executeResetInstruction(): Int {
        if (!supervisorMode()) return enterException(8, (pc - 2) and 0xFFFFFF)
        return 132 // External-device reset sequencing is not yet modelled.
    }

    private fun executeStopInstruction(): Int {
        if (!supervisorMode()) return enterException(8, (pc - 2) and 0xFFFFFF)
        writeStatusRegister(fetchWord())
        stopped = true
        return 4
    }

    private fun enterException(vector: Int, returnPc: Int, interruptMask: Int? = null, cycleCost: Int = 34): Int {
        val oldSr = sr and 0xFFFF
        var newSr = (oldSr or 0x2000) and 0x7FFF // enter supervisor mode and clear trace
        if (interruptMask != null) newSr = (newSr and 0xF8FF) or ((interruptMask and 7) shl 8)
        stopped = false
        writeStatusRegister(newSr) // switches from USP to SSP before stacking
        pushLong(returnPc and 0xFFFFFF)
        pushWord(oldSr)
        pc = bus.read32((vector * 4) and 0xFFFFFF) and 0xFFFFFF
        return cycleCost
    }

    private fun fetchWord(): Int {
        val result = bus.read16(pc)
        pc = (pc + 2) and 0xFFFFFF
        return result
    }
    private fun fetchLong(): Int = (fetchWord() shl 16) or fetchWord()
    private fun pushWord(value: Int) { a[7] -= 2; bus.write16(a[7], value) }
    private fun popWord(): Int { val result = bus.read16(a[7]); a[7] += 2; return result }
    private fun pushLong(value: Int) { a[7] -= 4; bus.write32(a[7], value) }
    private fun popLong(): Int { val result = bus.read32(a[7]); a[7] += 4; return result }

    /** Принимает автопереход 68000 уровня 1..7, если он выше маски SR. */
    fun acceptInterrupt(level: Int): Int {
        require(level in 1..7) { "Уровень прерывания 68000 должен находиться в диапазоне 1..7" }
        if (haltedOnUnsupported) return 0
        val currentMask = (sr ushr 8) and 7
        if (level <= currentMask) return 0
        val cycles = enterException(24 + level, pc, interruptMask = level, cycleCost = 44)
        totalCycles += cycles.toLong()
        return cycles
    }

    private fun executeRte(): Int {
        if (!supervisorMode()) return enterException(8, (pc - 2) and 0xFFFFFF)
        val restoredSr = popWord() and 0xFFFF
        val restoredPc = popLong() and 0xFFFFFF
        writeStatusRegister(restoredSr) // switch to USP only after reading the full frame from SSP
        pc = restoredPc
        return 20
    }

    fun debugState(): String = buildString {
        appendLine("PC = %06X    SR = %04X".format(pc, sr))
        appendLine("A7 = %08X    USP = %08X    SSP = %08X".format(a[7], usp, ssp))
        for (i in 0..7 step 2) appendLine("D$i = %08X   D${i + 1} = %08X".format(d[i], d[i + 1]))
        appendLine("Такты: $totalCycles")
        if (dataReadCount > 0) {
            appendLine("Последнее чтение данных: PC=%06X opcode=%04X EA=%06X size=%d value=%08X (чтений=%d)".format(
                lastDataReadPc, lastDataReadOpcode, lastDataReadAddress,
                lastDataReadSize, lastDataReadValue, dataReadCount
            ))
        }
        if (haltedOnUnsupported) appendLine("Остановка: $lastError")
        if (stopped) appendLine("Процессор находится в режиме остановки (STOP)")
        if (lastExceptionVector != null) {
            appendLine("Последнее исключение: вектор $lastExceptionVector, команда @ %06X, сохранённый PC = %06X".format(
                lastExceptionInstructionAddress ?: 0,
                lastExceptionReturnPc ?: 0
            ))
            lastError?.let { appendLine("Причина: $it") }
        }
        if (traceCount > 0) {
            appendLine("Последние инструкции (адрес: код):")
            val first = (traceWriteIndex - traceCount) and (traceOpcodes.size - 1)
            for (i in 0 until traceCount) {
                val index = (first + i) and (traceOpcodes.size - 1)
                append("%06X: %04X".format(traceAddresses[index], traceOpcodes[index]))
                if (i != traceCount - 1) append("  ")
            }
            appendLine()
        }
    }

    fun saveState(): ByteArray = StateIO.encode(0x4D36384B, version = 3) { out ->
        d.forEach(out::writeInt); a.forEach(out::writeInt)
        out.writeInt(pc); out.writeInt(sr); out.writeLong(totalCycles)
        out.writeBoolean(haltedOnUnsupported); out.writeBoolean(stopped)
        out.writeBoolean(lastError != null); if (lastError != null) out.writeUTF(lastError!!)
        out.writeInt(lastOpcode)
        out.writeInt(usp); out.writeInt(ssp)
        out.writeInt(lastExceptionVector ?: -1)
        out.writeInt(lastExceptionInstructionAddress ?: -1)
        out.writeInt(lastExceptionReturnPc ?: -1)
    }

    fun loadState(state: ByteArray) {
        require(state.size >= 8) { "Повреждён блок состояния CPU" }
        val version = ByteBuffer.wrap(state).getInt(4)
        val parsed = when (version) {
            1 -> StateIO.decode(state, 0x4D36384B, version = 1) { input ->
                val nd = IntArray(8) { input.readInt() }; val na = IntArray(8) { input.readInt() }
                val npc = input.readInt(); val nsr = input.readInt(); val cycles = input.readLong()
                val halted = input.readBoolean(); val stop = input.readBoolean()
                val error = if (input.readBoolean()) input.readUTF() else null
                val opcode = input.readInt()
                require(nsr in 0..0xFFFF && cycles >= 0 && npc in 0..0xFFFFFF)
                val supervisor = (nsr and 0x2000) != 0
                CpuState(nd, na, npc, nsr, cycles, halted, stop, error, opcode,
                    if (supervisor) 0 else na[7], if (supervisor) na[7] else 0)
            }
            2 -> StateIO.decode(state, 0x4D36384B, version = 2) { input ->
                val nd = IntArray(8) { input.readInt() }; val na = IntArray(8) { input.readInt() }
                val npc = input.readInt(); val nsr = input.readInt(); val cycles = input.readLong()
                val halted = input.readBoolean(); val stop = input.readBoolean()
                val error = if (input.readBoolean()) input.readUTF() else null
                val opcode = input.readInt(); val savedUsp = input.readInt(); val savedSsp = input.readInt()
                require(nsr in 0..0xFFFF && cycles >= 0 && npc in 0..0xFFFFFF)
                CpuState(nd, na, npc, nsr, cycles, halted, stop, error, opcode, savedUsp, savedSsp, -1, -1, -1)
            }
            3 -> StateIO.decode(state, 0x4D36384B, version = 3) { input ->
                val nd = IntArray(8) { input.readInt() }; val na = IntArray(8) { input.readInt() }
                val npc = input.readInt(); val nsr = input.readInt(); val cycles = input.readLong()
                val halted = input.readBoolean(); val stop = input.readBoolean()
                val error = if (input.readBoolean()) input.readUTF() else null
                val opcode = input.readInt(); val savedUsp = input.readInt(); val savedSsp = input.readInt()
                val vector = input.readInt(); val faultAddress = input.readInt(); val returnPc = input.readInt()
                require(nsr in 0..0xFFFF && cycles >= 0 && npc in 0..0xFFFFFF)
                require(vector == -1 || vector in 0..255)
                require(faultAddress == -1 || faultAddress in 0..0xFFFFFF)
                require(returnPc == -1 || returnPc in 0..0xFFFFFF)
                CpuState(nd, na, npc, nsr, cycles, halted, stop, error, opcode, savedUsp, savedSsp, vector, faultAddress, returnPc)
            }
            else -> throw IllegalArgumentException("Неподдерживаемая версия состояния CPU: $version")
        }
        parsed.d.copyInto(d); parsed.a.copyInto(a)
        pc = parsed.pc; sr = parsed.sr; totalCycles = parsed.cycles
        haltedOnUnsupported = parsed.halted; stopped = parsed.stopped
        lastError = parsed.error; lastOpcode = parsed.opcode
        lastExceptionVector = parsed.exceptionVector.takeIf { it >= 0 }
        lastExceptionInstructionAddress = parsed.exceptionAddress.takeIf { it >= 0 }
        lastExceptionReturnPc = parsed.exceptionReturnPc.takeIf { it >= 0 }
        userStackBank = parsed.usp; supervisorStackBank = parsed.ssp
        if (supervisorMode()) supervisorStackBank = a[7] else userStackBank = a[7]
        traceAddresses.fill(0); traceOpcodes.fill(0); traceWriteIndex = 0; traceCount = 0
    }

    private data class CpuState(
        val d: IntArray, val a: IntArray, val pc: Int, val sr: Int, val cycles: Long,
        val halted: Boolean, val stopped: Boolean, val error: String?, val opcode: Int,
        val usp: Int, val ssp: Int,
        val exceptionVector: Int = -1,
        val exceptionAddress: Int = -1,
        val exceptionReturnPc: Int = -1
    )
}
