package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class ControllerPortsTest {
    @Test fun resetStateMatchesFloatingInputPorts() {
        val ports = ControllerPorts()
        assertEquals(0x00, ports.read(0x09)) // CTRL1: all input after reset
        assertEquals(0x7F, ports.read(0x03)) // pull-ups high; DATA bit 7 latch low
    }

    @Test fun allEightButtonsAreStoredWithoutTruncation() {
        val ports = ControllerPorts()
        val allButtons = ControllerPorts.BUTTON_UP or ControllerPorts.BUTTON_DOWN or
            ControllerPorts.BUTTON_LEFT or ControllerPorts.BUTTON_RIGHT or
            ControllerPorts.BUTTON_A or ControllerPorts.BUTTON_B or
            ControllerPorts.BUTTON_C or ControllerPorts.BUTTON_START
        ports.setButtons(0, allButtons)
        assertEquals(0xFF, ports.getButtons(0))
    }

    @Test fun dataAndControlUseRealMegaDriveOddByteOffsets() {
        val ports = ControllerPorts()
        ports.setButtons(0, ControllerPorts.BUTTON_B or ControllerPorts.BUTTON_C)
        ports.setButtons(1, ControllerPorts.BUTTON_A or ControllerPorts.BUTTON_START)
        assertEquals(0x40, ports.read(0x03) and 0xC0) // TH input is pulled high; DATA bit 7 latch defaults low
        assertEquals(0, ports.read(0x03) and 0x30)
        assertEquals(0x30, ports.read(0x05) and 0x30) // TH high: A/START not selected
        ports.write(0x09, 0x40) // CTRL1: TH is output
        ports.write(0x03, 0x00) // DATA1: drive TH low
        ports.write(0x0B, 0x40) // CTRL2: TH is output
        ports.write(0x05, 0x00) // DATA2: drive TH low
        assertEquals(0x30, ports.read(0x03) and 0x30) // A/START not pressed
        assertEquals(0x00, ports.read(0x05) and 0x30) // A/START pressed
        assertEquals(0x00, ports.read(0x03) and 0x40)
        assertEquals(0x00, ports.read(0x05) and 0x40)
    }

    @Test fun firstAndSecondControllerControlRegistersAreIndependent() {
        val ports = ControllerPorts()
        ports.setButtons(0, ControllerPorts.BUTTON_A)
        ports.setButtons(1, ControllerPorts.BUTTON_B)
        ports.write(0x09, 0x40)
        ports.write(0x03, 0x00)
        assertEquals(0, ports.read(0x03) and 0x40)
        assertEquals(0x40, ports.read(0x05) and 0x40)
        assertEquals(0, ports.read(0x03) and 0x10) // A selected on TH low
        assertEquals(0, ports.read(0x05) and 0x10) // B selected on TH high and is pressed
    }

    @Test fun mainBusMapsControllerRegistersAtCorrectAddresses() {
        val ports = ControllerPorts()
        val bus = MemoryBus(ByteArray(0x100), controllers = ports)
        ports.setButtons(0, ControllerPorts.BUTTON_B)
        ports.setButtons(1, ControllerPorts.BUTTON_C)
        assertEquals(0, bus.readByte(0xA10003) and 0x10)
        assertEquals(0, bus.readByte(0xA10005) and 0x20)
        bus.writeByte(0xA10009, 0x40)
        bus.writeByte(0xA10003, 0x00)
        assertEquals(0, bus.readByte(0xA10003) and 0x40)
        assertEquals(0x40, bus.readByte(0xA10005) and 0x40)
    }

    @Test fun legacyVersionTwoControllerStateStillLoads() {
        val legacy = StateIO.encode(0x4354524C, version = 2) { out ->
            out.writeInt(ControllerPorts.BUTTON_A)
            out.writeInt(0x40)
            out.writeInt(0x00)
            out.writeInt(ControllerPorts.BUTTON_C)
            out.writeInt(0x40)
            out.writeInt(0x40)
        }
        val ports = ControllerPorts()
        ports.loadState(legacy)
        assertEquals(ControllerPorts.BUTTON_A, ports.getButtons(0))
        assertEquals(ControllerPorts.BUTTON_C, ports.getButtons(1))
        assertEquals(0x00, ports.read(0x03) and 0x40)
        assertEquals(0x40, ports.read(0x05) and 0x40)
    }

    @Test fun secondControllerIsIndependentAndStateCanBeRestored() {
        val ports = ControllerPorts()
        ports.setButtons(0, ControllerPorts.BUTTON_A)
        ports.setButtons(1, ControllerPorts.BUTTON_RIGHT or ControllerPorts.BUTTON_C)
        ports.write(0x09, 0x40)
        ports.write(0x03, 0x00)
        ports.write(0x0B, 0x40)
        val saved = ports.saveState()
        ports.reset()
        ports.loadState(saved)
        assertEquals(ControllerPorts.BUTTON_A, ports.getButtons(0))
        assertEquals(ControllerPorts.BUTTON_RIGHT or ControllerPorts.BUTTON_C, ports.getButtons(1))
        assertEquals(0, ports.read(0x03) and 0x40)
        assertEquals(0x40, ports.read(0x05) and 0x40)
        assertArrayEquals(saved, ports.saveState())
    }
}
