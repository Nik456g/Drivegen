package ru.megadrive.kotlin.emulator

/**
 * I/O-порты двух трёхкнопочных контроллеров Mega Drive.
 *
 * В адресном пространстве 68000 регистры находятся по нечётным адресам:
 * A10003 — DATA1, A10005 — DATA2, A10009 — CTRL1, A1000B — CTRL2.
 * Важно: DATA и CTRL — разные регистры; прежняя реализация смешивала
 * соседние байтовые адреса и фактически настраивала не тот порт.
 */
class ControllerPorts {
    companion object {
        const val BUTTON_UP = 1 shl 0
        const val BUTTON_DOWN = 1 shl 1
        const val BUTTON_LEFT = 1 shl 2
        const val BUTTON_RIGHT = 1 shl 3
        const val BUTTON_B = 1 shl 4
        const val BUTTON_C = 1 shl 5
        const val BUTTON_A = 1 shl 6
        const val BUTTON_START = 1 shl 7

        private const val DATA1 = 0x03
        private const val DATA2 = 0x05
        private const val CTRL1 = 0x09
        private const val CTRL2 = 0x0B
    }

    private val buttons = IntArray(2)
    // Hardware reset leaves all pins as inputs. Pull-ups make TH and data
    // lines read high; bit 7 of DATA is a separate write/read latch.
    private val control = IntArray(2)
    private val output = IntArray(2) { 0x7F }

    @Synchronized
    fun setButtons(player: Int, value: Int) {
        require(player in 0..1) { "Номер игрока должен быть 0 или 1" }
        buttons[player] = value and 0xFF
    }

    @Synchronized
    fun getButtons(player: Int): Int {
        require(player in 0..1) { "Номер игрока должен быть 0 или 1" }
        return buttons[player]
    }

    @Synchronized
    fun read(offset: Int): Int {
        val index = when (offset and 0x1F) {
            DATA1, CTRL1 -> 0
            DATA2, CTRL2 -> 1
            else -> return 0xFF
        }
        if ((offset and 0x1F) == CTRL1 || (offset and 0x1F) == CTRL2) return control[index]

        val thIsOutput = (control[index] and 0x40) != 0
        val thHigh = if (thIsOutput) (output[index] and 0x40) != 0 else true

        // The six data lines are active-low. TH=1 selects U/D/L/R/B/C;
        // TH=0 selects U/D, A and START (D2/D3 are pulled low).
        val selectedPressed = if (thHigh) {
            buttons[index] and 0x3F
        } else {
            (buttons[index] and 0x03) or (((buttons[index] ushr 6) and 0x03) shl 4)
        }
        var dataLines = selectedPressed.inv() and 0x3F
        if (!thHigh) dataLines = dataLines and 0x33

        // Respect direction bits: output-configured lines return the output
        // latch, input-configured lines return controller/pull-up levels.
        val dataControlMask = control[index] and 0x3F
        val dataOutput = output[index] and 0x3F
        val data = (dataLines and dataControlMask.inv()) or (dataOutput and dataControlMask)
        val thLine = if (thHigh) 0x40 else 0x00
        return (output[index] and 0x80) or thLine or data
    }

    @Synchronized
    fun write(offset: Int, value: Int) {
        when (offset and 0x1F) {
            DATA1 -> output[0] = value and 0xFF
            CTRL1 -> control[0] = value and 0xFF
            DATA2 -> output[1] = value and 0xFF
            CTRL2 -> control[1] = value and 0xFF
            else -> return
        }
    }

    /** Output latch is exposed separately for tests/debugging; CTRL is the only writable register here. */
    @Synchronized
    fun reset() {
        buttons.fill(0)
        control.fill(0x00)
        output.fill(0x7F)
    }

    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x4354524C, version = 3) { out ->
        for (i in 0..1) {
            out.writeInt(buttons[i])
            out.writeInt(control[i])
            out.writeInt(output[i])
        }
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        val parsed = StateIO.decodeCompatible(0x4354524C, state, minimumVersion = 2, maximumVersion = 3) { input, _ ->
            val b = IntArray(2)
            val c = IntArray(2)
            val o = IntArray(2)
            for (i in 0..1) {
                b[i] = input.readInt()
                c[i] = input.readInt()
                o[i] = input.readInt()
            }
            require(b.all { it in 0..0xFF })
            require(c.all { it in 0..0xFF } && o.all { it in 0..0xFF })
            Triple(b, c, o)
        }
        parsed.first.copyInto(buttons)
        parsed.second.copyInto(control)
        parsed.third.copyInto(output)
    }
}
