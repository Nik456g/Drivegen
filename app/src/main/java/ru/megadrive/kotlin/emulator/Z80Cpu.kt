package ru.megadrive.kotlin.emulator

class UnsupportedZ80InstructionException(val opcode: Int, val address: Int) : IllegalStateException(
    "Инструкция Z80 0x%02X по адресу 0x%04X пока не реализована".format(opcode, address)
)

/**
 * Интерпретатор Zilog Z80.
 * Реализовано широкое подмножество базовой группы, CB/ED и части DD/FD,
 * включая индексную адресацию IX/IY и DDCB/FDCB. Не является полным
 * или cycle-exact Z80: редкие и недокументированные случаи ещё требуют проверки.
 */
class Z80Cpu(private val bus: Z80MemoryBus) {
    private val r = IntArray(8) // B,C,D,E,H,L,(HL),A
    private val rAlt = IntArray(8)

    var pc: Int = 0
        private set
    var sp: Int = 0x1FFF
        private set
    var ix: Int = 0
        private set
    var iy: Int = 0
        private set
    var i: Int = 0
        private set
    var refresh: Int = 0
        private set
    var iff1: Boolean = false
        private set
    var iff2: Boolean = false
        private set
    var interruptMode: Int = 0
        private set
    var halted: Boolean = false
        private set
    var haltedOnUnsupported: Boolean = false
        private set
    var totalCycles: Long = 0
        private set
    var lastError: String? = null
        private set

    private var interruptPending = false
    private var interruptVector = 0xFF
    private var interruptRequests = 0L
    private var interruptAccepted = 0L
    private var interruptCoalesced = 0L
    private var lastInterruptReturnPc = 0
    private var eiDelay = 0
    private var lastOpcode = 0
    private val recentInstructionPcs = IntArray(40)
    private val recentInstructionOpcodes = IntArray(40)
    private var recentInstructionWriteIndex = 0
    private var recentInstructionCount = 0

    var a: Int get() = r[7] and 0xFF; set(value) { r[7] = value and 0xFF }
    var f: Int get() = flags; private set(value) { flags = value and 0xFF }
    private var flags = 0
    var b: Int get() = r[0] and 0xFF; set(value) { r[0] = value and 0xFF }
    var c: Int get() = r[1] and 0xFF; set(value) { r[1] = value and 0xFF }
    var d: Int get() = r[2] and 0xFF; set(value) { r[2] = value and 0xFF }
    var e: Int get() = r[3] and 0xFF; set(value) { r[3] = value and 0xFF }
    var h: Int get() = r[4] and 0xFF; set(value) { r[4] = value and 0xFF }
    var l: Int get() = r[5] and 0xFF; set(value) { r[5] = value and 0xFF }

    fun reset() {
        r.fill(0); rAlt.fill(0); flags = 0
        pc = 0; sp = 0x1FFF; ix = 0; iy = 0; i = 0; refresh = 0
        iff1 = false; iff2 = false; interruptMode = 0
        halted = false; haltedOnUnsupported = false
        totalCycles = 0; lastError = null
        interruptPending = false; interruptVector = 0xFF; eiDelay = 0; lastOpcode = 0
        interruptRequests = 0L; interruptAccepted = 0L; interruptCoalesced = 0L; lastInterruptReturnPc = 0
        recentInstructionPcs.fill(0); recentInstructionOpcodes.fill(0)
        recentInstructionWriteIndex = 0; recentInstructionCount = 0
    }

    fun requestInterrupt(vector: Int = 0xFF) {
        interruptRequests++
        if (interruptPending) interruptCoalesced++
        interruptPending = true
        interruptVector = vector and 0xFF
    }

    fun runCycles(cycles: Int): Int {
        require(cycles >= 0)
        var consumed = 0
        var guard = 0
        while (consumed < cycles && guard++ < 100_000) {
            val used = step()
            consumed += used
            if (haltedOnUnsupported) break
        }
        return consumed
    }

    fun step(): Int {
        if (haltedOnUnsupported) return 4
        if (interruptPending && iff1 && eiDelay == 0) return serviceInterrupt()
        if (halted) {
            totalCycles += 4
            refresh = (refresh + 1) and 0x7F
            return 4
        }
        val instructionPc = pc
        val opcode = fetchOpcode()
        lastOpcode = opcode
        recentInstructionPcs[recentInstructionWriteIndex] = instructionPc
        recentInstructionOpcodes[recentInstructionWriteIndex] = opcode
        recentInstructionWriteIndex = (recentInstructionWriteIndex + 1) % recentInstructionPcs.size
        if (recentInstructionCount < recentInstructionPcs.size) recentInstructionCount++
        val cycles = try {
            execute(opcode)
        } catch (error: UnsupportedZ80InstructionException) {
            haltedOnUnsupported = true
            lastError = error.message
            totalCycles += 4
            throw error
        }
        totalCycles += cycles.toLong()
        if (eiDelay > 0) eiDelay--
        return cycles
    }

    private fun execute(op: Int): Int {
        when {
            op == 0xDD -> return executeIndexPrefix(useIx = true)
            op == 0xFD -> return executeIndexPrefix(useIx = false)
            op == 0x00 -> return 4 // NOP
            op == 0x76 -> { halted = true; return 4 }
            op == 0xF3 -> { iff1 = false; iff2 = false; eiDelay = 0; return 4 }
            op == 0xFB -> { iff1 = true; iff2 = true; eiDelay = 2; return 4 }
            op == 0xC9 -> { pc = pop16(); return 10 }
            op == 0xCD -> { val target = fetch16(); push16(pc); pc = target; return 17 }
            op == 0xC3 -> { pc = fetch16(); return 10 }
            op == 0x18 -> { pc = (pc + fetch8().toByte().toInt()) and 0xFFFF; return 12 }
            op == 0x10 -> { val displacement = fetch8().toByte().toInt(); b = (b - 1) and 0xFF; if (b != 0) { pc = (pc + displacement) and 0xFFFF; return 13 }; return 8 }
            op == 0x20 || op == 0x28 || op == 0x30 || op == 0x38 -> {
                val displacement = fetch8().toByte().toInt()
                val take = when (op) { 0x20 -> (flags and FLAG_Z) == 0; 0x28 -> (flags and FLAG_Z) != 0; 0x30 -> (flags and FLAG_C) == 0; else -> (flags and FLAG_C) != 0 }
                if (take) { pc = (pc + displacement) and 0xFFFF; return 12 }; return 7
            }
            op == 0x32 -> { val address = fetch16(); bus.writeByte(address, a); return 13 }
            op == 0x3A -> { val address = fetch16(); a = bus.readByte(address); return 13 }
            op == 0xD3 -> { val port = fetch8(); bus.writeIoPort((a shl 8) or port, a); return 11 }
            op == 0xDB -> { val port = fetch8(); a = bus.readIoPort((a shl 8) or port); return 11 }
            op == 0x22 -> { val address = fetch16(); write16(address, hl()); return 16 }
            op == 0x2A -> { val address = fetch16(); setHl(read16(address)); return 16 }
            op == 0x02 -> { bus.writeByte(bc(), a); return 7 }
            op == 0x12 -> { bus.writeByte(de(), a); return 7 }
            op == 0x0A -> { a = bus.readByte(bc()); return 7 }
            op == 0x1A -> { a = bus.readByte(de()); return 7 }
            op == 0xF9 -> { sp = hl(); return 6 }
            op == 0xEB -> { val old = de(); setDe(hl()); setHl(old); return 4 }
            op == 0x08 -> { val oldA = a; a = rAlt[7] and 0xFF; rAlt[7] = oldA; val oldF = flags; flags = altFlags; altFlags = oldF; return 4 }
            op == 0xD9 -> { for (index in 0..5) { val tmp = r[index]; r[index] = rAlt[index]; rAlt[index] = tmp }; return 4 }
            op == 0xCB -> return executeCb(fetchOpcode())
            op == 0xED -> return executeEd(fetchOpcode())
            (op and 0xCF) == 0x01 -> { setPair((op ushr 4) and 3, fetch16()); return 10 }
            (op and 0xCF) == 0x03 -> { val p = (op ushr 4) and 3; setPair(p, (pair(p) + 1) and 0xFFFF); return 6 }
            (op and 0xCF) == 0x0B -> { val p = (op ushr 4) and 3; setPair(p, (pair(p) - 1) and 0xFFFF); return 6 }
            (op and 0xCF) == 0x09 -> { addHl(pair((op ushr 4) and 3)); return 11 }
            (op and 0xC7) == 0x06 -> { val target = (op ushr 3) and 7; writeReg(target, fetch8()); return if (target == 6) 10 else 7 }
            (op and 0xC7) == 0x04 -> { val target = (op ushr 3) and 7; val old = readReg(target); val result = (old + 1) and 0xFF; writeReg(target, result); flags = (flags and FLAG_C) or sz53(result) or (if ((old and 0x0F) == 0x0F) FLAG_H else 0) or (if (old == 0x7F) FLAG_PV else 0); return if (target == 6) 11 else 4 }
            (op and 0xC7) == 0x05 -> { val target = (op ushr 3) and 7; val old = readReg(target); val result = (old - 1) and 0xFF; writeReg(target, result); flags = (flags and FLAG_C) or FLAG_N or sz53(result) or (if ((old and 0x0F) == 0) FLAG_H else 0) or (if (old == 0x80) FLAG_PV else 0); return if (target == 6) 11 else 4 }
            op in 0x40..0x7F -> { val dst = (op ushr 3) and 7; val src = op and 7; writeReg(dst, readReg(src)); return if (dst == 6 || src == 6) 7 else 4 }
            op in 0x80..0xBF -> { executeAlu((op ushr 3) and 7, readReg(op and 7)); return if ((op and 7) == 6) 7 else 4 }
            (op and 0xC7) == 0xC6 -> { executeAlu((op ushr 3) and 7, fetch8()); return 7 }
            (op and 0xC7) == 0xC7 -> { push16(pc); pc = op and 0x38; return 11 } // RST p
            (op and 0xC7) == 0xC0 -> { val cc = (op ushr 3) and 7; if (condition(cc)) { pc = pop16(); return 11 }; return 5 }
            (op and 0xC7) == 0xC2 -> { val target = fetch16(); if (condition((op ushr 3) and 7)) pc = target; return 10 }
            (op and 0xC7) == 0xC4 -> { val target = fetch16(); if (condition((op ushr 3) and 7)) { push16(pc); pc = target; return 17 }; return 10 }
            (op and 0xCF) == 0xC5 -> { push16(stackPair((op ushr 4) and 3)); return 11 }
            (op and 0xCF) == 0xC1 -> { setStackPair((op ushr 4) and 3, pop16()); return 10 }
            op == 0x07 -> { val c = a ushr 7; a = ((a shl 1) or c) and 0xFF; flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or c; return 4 }
            op == 0x0F -> { val c = a and 1; a = (a ushr 1) or (c shl 7); flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or c; return 4 }
            op == 0x17 -> { val oldC = if ((flags and FLAG_C) != 0) 1 else 0; val c = a ushr 7; a = ((a shl 1) or oldC) and 0xFF; flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or c; return 4 }
            op == 0x1F -> { val oldC = if ((flags and FLAG_C) != 0) 1 else 0; val c = a and 1; a = (a ushr 1) or (oldC shl 7); flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or c; return 4 }
            op == 0x27 -> { daa(); return 4 }
            op == 0x2F -> { a = a xor 0xFF; flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV or FLAG_C)) or FLAG_H or FLAG_N or (a and (FLAG_X or FLAG_Y)); return 4 }
            op == 0x37 -> { flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or FLAG_C; return 4 }
            op == 0x3F -> { val c = flags and FLAG_C; flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or (a and (FLAG_X or FLAG_Y)) or (if (c != 0) FLAG_H else FLAG_C); return 4 }
            op == 0xE3 -> { val old = read16(sp); write16(sp, hl()); setHl(old); return 19 }
            op == 0xE9 -> { pc = hl(); return 4 }
            else -> throw UnsupportedZ80InstructionException(op, (pc - 1) and 0xFFFF)
        }
    }

    /** DD/FD index prefixes: IX/IY pair operations, IXH/IXL/IYH/IYL and indexed memory. */
    private fun executeIndexPrefix(useIx: Boolean): Int {
        val index = if (useIx) ix else iy
        val op = fetchOpcode()
        if (op == 0xDD || op == 0xFD) return 4 + executeIndexPrefix(useIx = op == 0xDD)
        if (op == 0xCB) {
            val displacement = fetch8().toByte().toInt()
            val indexedAddress = (index + displacement) and 0xFFFF
            val cbOpcode = fetch8() // final byte of DD/FD-CB is not an M1 fetch
            return executeIndexedCb(indexedAddress, cbOpcode)
        }
        if (op == 0xED) return 4 + executeEd(fetchOpcode()) // DD/FD is ignored before ED.

        // The three register/memory groups that replace (HL) with (IX/IY+d).
        if (op in 0x40..0x7F && op != 0x76) {
            val destination = (op ushr 3) and 7
            val source = op and 7
            if (destination == 6 || source == 6) {
                val address = (index + fetch8().toByte().toInt()) and 0xFFFF
                if (source == 6) {
                    val value = bus.readByte(address) and 0xFF
                    writeReg(destination, value)
                } else {
                    bus.writeByte(address, readReg(source))
                }
                return 19
            }
        }
        if (op in 0x80..0xBF && (op and 7) == 6) {
            val address = (index + fetch8().toByte().toInt()) and 0xFFFF
            executeAlu((op ushr 3) and 7, bus.readByte(address) and 0xFF)
            return 19
        }
        if ((op and 0xC7) == 0x06 && ((op ushr 3) and 7) == 6) {
            val address = (index + fetch8().toByte().toInt()) and 0xFFFF
            val value = fetch8()
            bus.writeByte(address, value)
            return 19
        }
        if (((op and 0xC7) == 0x04 || (op and 0xC7) == 0x05) && ((op ushr 3) and 7) == 6) {
            val address = (index + fetch8().toByte().toInt()) and 0xFFFF
            val old = bus.readByte(address) and 0xFF
            val increment = (op and 0xC7) == 0x04
            val result = if (increment) (old + 1) and 0xFF else (old - 1) and 0xFF
            bus.writeByte(address, result)
            flags = (flags and FLAG_C) or
                (if (increment) sz53(result) else sz53(result) or FLAG_N) or
                (if (increment && (old and 0x0F) == 0x0F || !increment && (old and 0x0F) == 0) FLAG_H else 0) or
                (if (increment && old == 0x7F || !increment && old == 0x80) FLAG_PV else 0)
            return 23
        }

        // Other documented uses of HL/H/L are handled by temporarily mapping
        // the HL register pair to IX or IY while the common decoder executes.
        val savedHl = hl()
        setHl(index)
        return try {
            val cycles = execute(op)
            if (useIx) ix = hl() else iy = hl()
            cycles + 4
        } finally {
            setHl(savedHl)
        }
    }

    private fun executeIndexedCb(address: Int, opcode: Int): Int {
        val group = opcode ushr 6
        val bit = (opcode ushr 3) and 7
        val destination = opcode and 7
        val old = bus.readByte(address) and 0xFF
        when (group) {
            0 -> {
                val carry: Int
                val result: Int
                when (bit) {
                    0 -> { carry = old ushr 7; result = ((old shl 1) or carry) and 0xFF }
                    1 -> { carry = old and 1; result = (old ushr 1) or (carry shl 7) }
                    2 -> { val previousCarry = if ((flags and FLAG_C) != 0) 1 else 0; carry = old ushr 7; result = ((old shl 1) or previousCarry) and 0xFF }
                    3 -> { val previousCarry = if ((flags and FLAG_C) != 0) 1 else 0; carry = old and 1; result = (old ushr 1) or (previousCarry shl 7) }
                    4 -> { carry = old ushr 7; result = (old shl 1) and 0xFF }
                    5 -> { carry = old and 1; result = (old ushr 1) or (old and 0x80) }
                    6 -> { carry = old ushr 7; result = ((old shl 1) or 1) and 0xFF }
                    else -> { carry = old and 1; result = old ushr 1 }
                }
                bus.writeByte(address, result)
                if (destination != 6) writeReg(destination, result)
                flags = sz53(result) or parityFlag(result) or if (carry != 0) FLAG_C else 0
            }
            1 -> {
                val zero = (old and (1 shl bit)) == 0
                // Undocumented X/Y bits come from the high byte of the effective address.
                flags = (flags and FLAG_C) or FLAG_H or (address ushr 8 and (FLAG_X or FLAG_Y)) or
                    (if (zero) FLAG_Z or FLAG_PV else 0) or
                    (if (bit == 7 && !zero) FLAG_S else 0)
            }
            2 -> {
                val result = old and (1 shl bit).inv()
                bus.writeByte(address, result)
                if (destination != 6) writeReg(destination, result)
            }
            3 -> {
                val result = old or (1 shl bit)
                bus.writeByte(address, result)
                if (destination != 6) writeReg(destination, result)
            }
        }
        return if (group == 1) 20 else 23
    }

    private fun executeAlu(operation: Int, value: Int) {
        val left = a
        val v = value and 0xFF
        when (operation) {
            0 -> { val sum = left + v; val result = sum and 0xFF; a = result; flags = sz53(result) or (if (((left xor v xor result) and 0x10) != 0) FLAG_H else 0) or (if (((left.inv() xor v) and (left xor result) and 0x80) != 0) FLAG_PV else 0) or (if (sum > 0xFF) FLAG_C else 0) }
            1 -> { val carry = if ((flags and FLAG_C) != 0) 1 else 0; val sum = left + v + carry; val result = sum and 0xFF; a = result; flags = sz53(result) or (if (((left xor v xor result) and 0x10) != 0) FLAG_H else 0) or (if (((left.inv() xor v) and (left xor result) and 0x80) != 0) FLAG_PV else 0) or (if (sum > 0xFF) FLAG_C else 0) }
            2 -> { val result = left - v; val out = result and 0xFF; a = out; flags = FLAG_N or sz53(out) or (if (((left xor v xor out) and 0x10) != 0) FLAG_H else 0) or (if (((left xor v) and (left xor out) and 0x80) != 0) FLAG_PV else 0) or (if (result < 0) FLAG_C else 0) }
            3 -> { val carry = if ((flags and FLAG_C) != 0) 1 else 0; val result = left - v - carry; val out = result and 0xFF; a = out; flags = FLAG_N or sz53(out) or (if (((left xor v xor out) and 0x10) != 0) FLAG_H else 0) or (if (((left xor v) and (left xor out) and 0x80) != 0) FLAG_PV else 0) or (if (result < 0) FLAG_C else 0) }
            4 -> { a = left and v; flags = sz53(a) or FLAG_H or parityFlag(a) }
            5 -> { a = left xor v; flags = sz53(a) or parityFlag(a) }
            6 -> { a = left or v; flags = sz53(a) or parityFlag(a) }
            7 -> { val result = left - v; flags = FLAG_N or sz53(result and 0xFF) or (if (((left xor v xor result) and 0x10) != 0) FLAG_H else 0) or (if (((left xor v) and (left xor result) and 0x80) != 0) FLAG_PV else 0) or (if (result < 0) FLAG_C else 0) }
        }
    }

    private fun executeCb(op: Int): Int {
        val reg = op and 7
        val group = op ushr 6
        val bit = (op ushr 3) and 7
        val value = readReg(reg)
        when (group) {
            0 -> {
                val carry: Int
                val result: Int
                when (bit) {
                    0 -> { carry = value ushr 7; result = ((value shl 1) or carry) and 0xFF }
                    1 -> { carry = value and 1; result = (value ushr 1) or (carry shl 7) }
                    2 -> { val old = if ((flags and FLAG_C) != 0) 1 else 0; carry = value ushr 7; result = ((value shl 1) or old) and 0xFF }
                    3 -> { val old = if ((flags and FLAG_C) != 0) 1 else 0; carry = value and 1; result = (value ushr 1) or (old shl 7) }
                    4 -> { carry = value ushr 7; result = (value shl 1) and 0xFF }
                    5 -> { carry = value and 1; result = (value ushr 1) or (value and 0x80) }
                    6 -> { carry = value ushr 7; result = ((value shl 1) or 1) and 0xFF }
                    else -> { carry = value and 1; result = value ushr 1 }
                }
                writeReg(reg, result)
                flags = sz53(result) or parityFlag(result) or if (carry != 0) FLAG_C else 0
            }
            1 -> { val zero = (value and (1 shl bit)) == 0; flags = (flags and FLAG_C) or FLAG_H or (value and (FLAG_X or FLAG_Y)) or (if (zero) FLAG_Z or FLAG_PV else 0) or (if (bit == 7 && !zero) FLAG_S else 0) }
            2 -> writeReg(reg, value and (1 shl bit).inv())
            3 -> writeReg(reg, value or (1 shl bit))
        }
        return if (reg == 6) 15 else 8
    }

    private fun executeEd(op: Int): Int {
        when {
            // ADC/SBC HL,rr
            (op and 0xCF) == 0x4A -> { adcSbcHl(pair((op ushr 4) and 3), subtract = false); return 15 }
            (op and 0xCF) == 0x42 -> { adcSbcHl(pair((op ushr 4) and 3), subtract = true); return 15 }

            // LD (nn),rr / LD rr,(nn)
            (op and 0xCF) == 0x43 -> {
                val address = fetch16()
                write16(address, pair((op ushr 4) and 3))
                return 20
            }
            (op and 0xCF) == 0x4B -> {
                val address = fetch16()
                setPair((op ushr 4) and 3, read16(address))
                return 20
            }

            // NEG has several undocumented aliases.
            (op and 0xC7) == 0x44 -> { negateAccumulator(); return 8 }

            // RETN / RETI aliases.
            (op and 0xC7) == 0x45 -> { pc = pop16(); iff1 = iff2; return 14 }

            // Interrupt mode aliases.
            op in intArrayOf(0x46, 0x4E, 0x66, 0x6E) -> { interruptMode = 0; return 8 }
            op == 0x56 || op == 0x76 -> { interruptMode = 1; return 8 }
            op == 0x5E || op == 0x7E -> { interruptMode = 2; return 8 }

            // IN r,(C), including IN (C) which only changes flags.
            (op and 0xC7) == 0x40 -> {
                val register = (op ushr 3) and 7
                val value = bus.readIoPort(bc()) and 0xFF
                if (register != 6) writeReg(register, value)
                flags = (flags and FLAG_C) or sz53(value) or parityFlag(value)
                return 12
            }

            // OUT (C),r. OUT (C),0 is the documented hardware behaviour for r=6.
            (op and 0xC7) == 0x41 -> {
                val register = (op ushr 3) and 7
                bus.writeIoPort(bc(), if (register == 6) 0 else readReg(register))
                return 12
            }

            op == 0x47 -> { i = a; return 9 }
            op == 0x4F -> { refresh = (refresh and 0x80) or a; return 9 }
            op == 0x57 -> {
                a = i
                flags = (flags and FLAG_C) or (a and (FLAG_S or FLAG_X or FLAG_Y)) or
                    (if (a == 0) FLAG_Z else 0) or (if (iff2) FLAG_PV else 0)
                return 9
            }
            op == 0x5F -> {
                a = refresh
                flags = (flags and FLAG_C) or (a and (FLAG_S or FLAG_X or FLAG_Y)) or
                    (if (a == 0) FLAG_Z else 0) or (if (iff2) FLAG_PV else 0)
                return 9
            }
            op == 0x67 -> { rrd(); return 18 }
            op == 0x6F -> { rld(); return 18 }

            // Block transfer, compare and block I/O groups.
            op == 0xA0 || op == 0xA8 || op == 0xB0 || op == 0xB8 -> {
                val decrement = op == 0xA8 || op == 0xB8
                val repeat = op == 0xB0 || op == 0xB8
                return blockTransfer(decrement, repeat)
            }
            op == 0xA1 || op == 0xA9 || op == 0xB1 || op == 0xB9 -> {
                val decrement = op == 0xA9 || op == 0xB9
                val repeat = op == 0xB1 || op == 0xB9
                return blockCompare(decrement, repeat)
            }
            op == 0xA2 || op == 0xAA || op == 0xB2 || op == 0xBA -> {
                val decrement = op == 0xAA || op == 0xBA
                val repeat = op == 0xB2 || op == 0xBA
                return blockInput(decrement, repeat)
            }
            op == 0xA3 || op == 0xAB || op == 0xB3 || op == 0xBB -> {
                val decrement = op == 0xAB || op == 0xBB
                val repeat = op == 0xB3 || op == 0xBB
                return blockOutput(decrement, repeat)
            }

            // Undefined ED opcodes are NOPs on the NMOS Z80.
            else -> return 8
        }
    }

    private fun addHl(value: Int) {
        val left = hl()
        val right = value and 0xFFFF
        val result = left + right
        val word = result and 0xFFFF
        setHl(word)
        flags = (flags and (FLAG_S or FLAG_Z or FLAG_PV)) or
            ((word ushr 8) and (FLAG_X or FLAG_Y)) or
            (if (((left and 0x0FFF) + (right and 0x0FFF)) > 0x0FFF) FLAG_H else 0) or
            (if (result > 0xFFFF) FLAG_C else 0)
    }

    private fun adcSbcHl(value: Int, subtract: Boolean) {
        val left = hl()
        val right = value and 0xFFFF
        val carry = if ((flags and FLAG_C) != 0) 1 else 0
        val result = if (subtract) left - right - carry else left + right + carry
        val word = result and 0xFFFF
        val half = if (subtract) ((left xor right xor word) and 0x1000) != 0
            else ((left xor right xor word) and 0x1000) != 0
        val overflow = if (subtract) ((left xor right) and (left xor word) and 0x8000) != 0
            else ((left.inv() xor right) and (left xor word) and 0x8000) != 0
        setHl(word)
        flags = ((word ushr 8) and (FLAG_S or FLAG_X or FLAG_Y)) or
            (if (word == 0) FLAG_Z else 0) or
            (if (half) FLAG_H else 0) or
            (if (overflow) FLAG_PV else 0) or
            (if (subtract) FLAG_N else 0) or
            (if (if (subtract) result < 0 else result > 0xFFFF) FLAG_C else 0)
    }

    private fun negateAccumulator() {
        val old = a
        val result = (-old) and 0xFF
        a = result
        flags = FLAG_N or sz53(result) or
            (if ((old and 0x0F) != 0) FLAG_H else 0) or
            (if (old == 0x80) FLAG_PV else 0) or
            (if (old != 0) FLAG_C else 0)
    }

    private fun rrd() {
        val memory = bus.readByte(hl()) and 0xFF
        val newMemory = ((a and 0x0F) shl 4) or (memory ushr 4)
        a = (a and 0xF0) or (memory and 0x0F)
        bus.writeByte(hl(), newMemory)
        flags = (flags and FLAG_C) or sz53(a) or parityFlag(a)
    }

    private fun rld() {
        val memory = bus.readByte(hl()) and 0xFF
        val newMemory = ((memory shl 4) or (a and 0x0F)) and 0xFF
        a = (a and 0xF0) or (memory ushr 4)
        bus.writeByte(hl(), newMemory)
        flags = (flags and FLAG_C) or sz53(a) or parityFlag(a)
    }

    private fun blockTransfer(decrement: Boolean, repeat: Boolean): Int {
        val delta = if (decrement) -1 else 1
        val value = bus.readByte(hl()) and 0xFF
        bus.writeByte(de(), value)
        setHl((hl() + delta) and 0xFFFF)
        setDe((de() + delta) and 0xFFFF)
        setBc((bc() - 1) and 0xFFFF)
        val sum = (a + value) and 0xFF
        flags = (flags and (FLAG_S or FLAG_Z or FLAG_C)) or
            (if (bc() != 0) FLAG_PV else 0) or
            (sum and FLAG_X) or ((sum and 0x02) shl 4)
        if (repeat && bc() != 0) {
            pc = (pc - 2) and 0xFFFF
            return 21
        }
        return 16
    }

    private fun blockCompare(decrement: Boolean, repeat: Boolean): Int {
        val delta = if (decrement) -1 else 1
        val value = bus.readByte(hl()) and 0xFF
        val result = a - value
        val adjusted = (result - if (((a xor value xor result) and 0x10) != 0) 1 else 0) and 0xFF
        setHl((hl() + delta) and 0xFFFF)
        setBc((bc() - 1) and 0xFFFF)
        flags = (flags and FLAG_C) or FLAG_N or
            (if ((result and 0x80) != 0) FLAG_S else 0) or
            (if ((result and 0xFF) == 0) FLAG_Z else 0) or
            (if (((a xor value xor result) and 0x10) != 0) FLAG_H else 0) or
            (if (bc() != 0) FLAG_PV else 0) or
            (adjusted and (FLAG_X or FLAG_Y))
        if (repeat && bc() != 0 && (flags and FLAG_Z) == 0) {
            pc = (pc - 2) and 0xFFFF
            return 21
        }
        return 16
    }

    private fun blockInput(decrement: Boolean, repeat: Boolean): Int {
        val delta = if (decrement) -1 else 1
        val value = bus.readIoPort(bc()) and 0xFF
        bus.writeByte(hl(), value)
        b = (b - 1) and 0xFF
        setHl((hl() + delta) and 0xFFFF)
        val k = value + ((c + delta) and 0xFF)
        val carry = k > 0xFF
        flags = sz53(b) or
            (if (value and 0x80 != 0) FLAG_N else 0) or
            (if (carry) FLAG_H or FLAG_C else 0) or
            (if (parityFlag(((k and 7) xor b)) != 0) FLAG_PV else 0)
        if (repeat && b != 0) {
            pc = (pc - 2) and 0xFFFF
            return 21
        }
        return 16
    }

    private fun blockOutput(decrement: Boolean, repeat: Boolean): Int {
        val delta = if (decrement) -1 else 1
        val value = bus.readByte(hl()) and 0xFF
        val port = bc()
        bus.writeIoPort(port, value)
        setHl((hl() + delta) and 0xFFFF)
        b = (b - 1) and 0xFF
        val k = value + (l and 0xFF)
        val carry = k > 0xFF
        flags = sz53(b) or FLAG_N or
            (if (carry) FLAG_H or FLAG_C else 0) or
            (if (parityFlag(((k and 7) xor b)) != 0) FLAG_PV else 0)
        if (repeat && b != 0) {
            pc = (pc - 2) and 0xFFFF
            return 21
        }
        return 16
    }

    private fun serviceInterrupt(): Int {
        interruptPending = false
        interruptAccepted++
        lastInterruptReturnPc = pc
        halted = false
        iff1 = false; iff2 = false
        // Interrupt acknowledge is an M1 cycle and increments R.
        refresh = (refresh and 0x80) or ((refresh + 1) and 0x7F)
        push16(pc)
        pc = when (interruptMode) {
            2 -> { val address = ((i and 0xFF) shl 8) or (interruptVector and 0xFE); read16(address) }
            0 -> if ((interruptVector and 0xC7) == 0xC7) interruptVector and 0x38 else 0x0038
            else -> 0x0038
        }
        totalCycles += when (interruptMode) { 2 -> 19; else -> 13 }
        return when (interruptMode) { 2 -> 19; else -> 13 }
    }

    private fun daa() {
        var correction = 0
        var carry = (flags and FLAG_C) != 0
        if ((flags and FLAG_H) != 0 || ((flags and FLAG_N) == 0 && (a and 0x0F) > 9)) correction = correction or 0x06
        if (carry || ((flags and FLAG_N) == 0 && a > 0x99)) { correction = correction or 0x60; carry = true }
        val result = if ((flags and FLAG_N) != 0) a - correction else a + correction
        a = result and 0xFF
        flags = (flags and FLAG_N) or sz53(a) or parityFlag(a) or (if (carry) FLAG_C else 0)
    }

    private fun fetch8(): Int { val v = bus.readByte(pc); pc = (pc + 1) and 0xFFFF; return v }
    private fun fetchOpcode(): Int { val v = bus.readByte(pc); pc = (pc + 1) and 0xFFFF; refresh = (refresh and 0x80) or ((refresh + 1) and 0x7F); return v }
    private fun fetch16(): Int { val lo = fetch8(); return lo or (fetch8() shl 8) }
    private fun read16(address: Int): Int = bus.readByte(address) or (bus.readByte((address + 1) and 0xFFFF) shl 8)
    private fun write16(address: Int, value: Int) { bus.writeByte(address, value); bus.writeByte((address + 1) and 0xFFFF, value ushr 8) }
    private fun push16(value: Int) { sp = (sp - 1) and 0xFFFF; bus.writeByte(sp, value ushr 8); sp = (sp - 1) and 0xFFFF; bus.writeByte(sp, value) }
    private fun pop16(): Int { val lo = bus.readByte(sp); sp = (sp + 1) and 0xFFFF; val hi = bus.readByte(sp); sp = (sp + 1) and 0xFFFF; return lo or (hi shl 8) }

    private fun readReg(index: Int): Int = if (index == 6) bus.readByte(hl()) else r[index] and 0xFF
    private fun writeReg(index: Int, value: Int) { if (index == 6) bus.writeByte(hl(), value) else r[index] = value and 0xFF }
    private fun bc() = ((b shl 8) or c) and 0xFFFF
    private fun de() = ((d shl 8) or e) and 0xFFFF
    private fun hl() = ((h shl 8) or l) and 0xFFFF
    private fun setBc(value: Int) { b = value ushr 8; c = value }
    private fun setDe(value: Int) { d = value ushr 8; e = value }
    private fun setHl(value: Int) { h = value ushr 8; l = value }
    private fun pair(index: Int) = when (index) { 0 -> bc(); 1 -> de(); 2 -> hl(); else -> sp }
    private fun setPair(index: Int, value: Int) { when (index) { 0 -> setBc(value); 1 -> setDe(value); 2 -> setHl(value); else -> sp = value and 0xFFFF } }
    private fun stackPair(index: Int) = if (index == 3) ((a shl 8) or flags) else pair(index)
    private fun setStackPair(index: Int, value: Int) {
        if (index == 3) { a = value ushr 8; flags = value and 0xFF } else setPair(index, value)
    }
    private fun condition(code: Int): Boolean = when (code) { 0 -> (flags and FLAG_Z) == 0; 1 -> (flags and FLAG_Z) != 0; 2 -> (flags and FLAG_C) == 0; 3 -> (flags and FLAG_C) != 0; 4 -> (flags and FLAG_PV) == 0; 5 -> (flags and FLAG_PV) != 0; 6 -> (flags and FLAG_S) == 0; else -> (flags and FLAG_S) != 0 }
    private fun sz53(value: Int): Int { val v = value and 0xFF; return (v and (FLAG_S or FLAG_X or FLAG_Y)) or (if (v == 0) FLAG_Z else 0) }
    private fun parityFlag(value: Int): Int = if (Integer.bitCount(value and 0xFF) % 2 == 0) FLAG_PV else 0

    private var altFlags: Int
        get() = rAlt[6] and 0xFF
        set(value) { rAlt[6] = value and 0xFF }

    fun debugState(): String = buildString {
        appendLine("AF=%02X%02X BC=%04X DE=%04X HL=%04X".format(a, flags, bc(), de(), hl()))
        appendLine("PC=%04X SP=%04X IX=%04X IY=%04X".format(pc, sp, ix, iy))
        appendLine("Разрешение прерываний: $iff1 / $iff2; режим: $interruptMode; остановка: $halted")
        appendLine("Z80 INT: pending=$interruptPending requests=$interruptRequests accepted=$interruptAccepted coalesced=$interruptCoalesced lastReturnPC=%04X".format(lastInterruptReturnPc))
        appendLine("Последний opcode: %02X; остановлен на неизвестной команде: %s".format(lastOpcode, haltedOnUnsupported))
        if (lastError != null) appendLine("Последняя ошибка: $lastError")
        append("Последние инструкции Z80: ")
        for (i in 0 until recentInstructionCount) {
            val index = (recentInstructionWriteIndex - recentInstructionCount + i + recentInstructionPcs.size) % recentInstructionPcs.size
            if (i > 0) append(' ')
            append("%04X:%02X".format(recentInstructionPcs[index], recentInstructionOpcodes[index]))
        }
        appendLine()
        append("Такты Z80: $totalCycles")
    }

    fun saveState(): ByteArray = StateIO.encode(0x5A383043) { out ->
        r.forEach(out::writeInt); rAlt.forEach(out::writeInt); out.writeInt(flags); out.writeInt(altFlags)
        out.writeInt(pc); out.writeInt(sp); out.writeInt(ix); out.writeInt(iy); out.writeInt(i); out.writeInt(refresh)
        out.writeBoolean(iff1); out.writeBoolean(iff2); out.writeInt(interruptMode)
        out.writeBoolean(halted); out.writeBoolean(haltedOnUnsupported); out.writeLong(totalCycles)
        out.writeBoolean(lastError != null); if (lastError != null) out.writeUTF(lastError!!)
        out.writeBoolean(interruptPending); out.writeInt(interruptVector); out.writeInt(eiDelay); out.writeInt(lastOpcode)
    }

    fun loadState(state: ByteArray) {
        val p = StateIO.decode(state, 0x5A383043) { input ->
            val nr = IntArray(8) { input.readInt() }; val na = IntArray(8) { input.readInt() }
            val nf = input.readInt(); val naf = input.readInt()
            val npc = input.readInt(); val nsp = input.readInt(); val nix = input.readInt(); val niy = input.readInt()
            val ni = input.readInt(); val nrefresh = input.readInt()
            val niff1 = input.readBoolean(); val niff2 = input.readBoolean(); val nim = input.readInt()
            val nhalted = input.readBoolean(); val nunsupported = input.readBoolean(); val ncycles = input.readLong()
            val nerror = if (input.readBoolean()) input.readUTF() else null
            val ninterrupt = input.readBoolean(); val nvector = input.readInt(); val ndelay = input.readInt(); val nopcode = input.readInt()
            require(nr.all { it in 0..255 } && na.all { it in 0..255 })
            require(nf in 0..255 && naf in 0..255 && npc in 0..0xFFFF && nsp in 0..0xFFFF)
            require(nix in 0..0xFFFF && niy in 0..0xFFFF && ni in 0..255 && nrefresh in 0..255)
            require(nim in 0..2 && ncycles >= 0 && nvector in 0..255 && ndelay in 0..2)
            Z80State(nr, na, nf, naf, npc, nsp, nix, niy, ni, nrefresh, niff1, niff2, nim, nhalted, nunsupported, ncycles, nerror, ninterrupt, nvector, ndelay, nopcode)
        }
        p.r.copyInto(r); p.alt.copyInto(rAlt); flags = p.flags; altFlags = p.altFlags
        pc = p.pc; sp = p.sp; ix = p.ix; iy = p.iy; i = p.i; refresh = p.refresh
        iff1 = p.iff1; iff2 = p.iff2; interruptMode = p.im
        halted = p.halted; haltedOnUnsupported = p.unsupported; totalCycles = p.cycles; lastError = p.error
        interruptPending = p.pending; interruptVector = p.vector; eiDelay = p.eiDelay; lastOpcode = p.opcode
    }

    private data class Z80State(
        val r: IntArray, val alt: IntArray, val flags: Int, val altFlags: Int,
        val pc: Int, val sp: Int, val ix: Int, val iy: Int, val i: Int, val refresh: Int,
        val iff1: Boolean, val iff2: Boolean, val im: Int, val halted: Boolean, val unsupported: Boolean,
        val cycles: Long, val error: String?, val pending: Boolean, val vector: Int, val eiDelay: Int, val opcode: Int
    )

    companion object {
        private const val FLAG_S = 0x80
        private const val FLAG_Z = 0x40
        private const val FLAG_Y = 0x20
        private const val FLAG_H = 0x10
        private const val FLAG_X = 0x08
        private const val FLAG_PV = 0x04
        private const val FLAG_N = 0x02
        private const val FLAG_C = 0x01
    }
}
