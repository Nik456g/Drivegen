package ru.megadrive.kotlin.emulator

/** Объединяет процессоры, шины, VDP, контроллеры и звуковые устройства. */
class MegaDriveMachine(val sound: MegaDriveSoundSystem = MegaDriveSoundSystem()) {
    var cartridge: Cartridge? = null
        private set
    lateinit var video: VideoProcessor
        private set
    lateinit var controllers: ControllerPorts
        private set
    lateinit var bus: MemoryBus
        private set
    lateinit var cpu: Cpu68000
        private set
    lateinit var z80Bus: Z80MemoryBus
        private set
    lateinit var z80Cpu: Z80Cpu
        private set
    private var standaloneScheduler: MachineScheduler? = null
    private var observedZ80ResetGeneration = 0L

    val videoWidth: Int get() = video.width
    val videoHeight: Int get() = video.height

    fun loadCartridge(fileName: String, bytes: ByteArray) {
        val parsed = Cartridge.parse(fileName, bytes)
        val newVideo = VideoProcessor()
        val newControllers = ControllerPorts()
        val newMainBus = MemoryBus(parsed.rom, newVideo, newControllers, sound)
        val newMainCpu = Cpu68000(newMainBus)
        val newZ80Bus = Z80MemoryBus(newMainBus, newVideo, sound)
        val newZ80Cpu = Z80Cpu(newZ80Bus)
        cartridge = parsed
        video = newVideo; controllers = newControllers
        bus = newMainBus; cpu = newMainCpu
        z80Bus = newZ80Bus; z80Cpu = newZ80Cpu
        standaloneScheduler = MachineScheduler(this)
        reset()
    }

    fun insertCartridge(fileName: String, romBytes: ByteArray) = loadCartridge(fileName, romBytes)

    fun reset() {
        check(cartridge != null) { "Сначала загрузите образ игры" }
        bus.reset(); video.reset(); controllers.reset(); z80Bus.reset()
        cpu.reset(); z80Cpu.reset(); sound.reset()
        observedZ80ResetGeneration = bus.z80ResetGeneration
        standaloneScheduler?.reset()
    }

    fun step(): Int {
        check(cartridge != null) { "Сначала загрузите образ игры" }
        return cpu.step()
    }

    fun runFrame(): IntArray {
        check(cartridge != null) { "Сначала загрузите образ игры" }
        val active = standaloneScheduler ?: MachineScheduler(this).also { standaloneScheduler = it }
        return active.runFrame().pixels
    }

    fun setControllerButtons(player: Int, buttons: Int) = controllers.setButtons(player, buttons)
    /** VDP VBlank asserts the Z80 /INT line independently of the 68000 V-INT enable bit. */
    fun requestZ80Interrupt() = z80Cpu.requestInterrupt(0xFF)

    /** Applies a hardware RESET edge written by the 68000 through A11200. */
    fun synchronizeZ80ResetLine() {
        val generation = bus.z80ResetGeneration
        if (generation != observedZ80ResetGeneration) {
            z80Cpu.reset()
            observedZ80ResetGeneration = generation
        }
    }
    fun cartridgeSummary(): String = cartridge?.description() ?: "Картридж не загружен"

    /** Все компоненты, необходимые для восстановления текущего состояния машины. */
    @Synchronized
    fun saveStateSections(): Map<String, ByteArray> {
        check(cartridge != null) { "Сначала загрузите образ игры" }
        return sortedMapOf(
            "main_cpu" to cpu.saveState(),
            "z80_cpu" to z80Cpu.saveState(),
            "main_ram" to bus.saveRamState(),
            "z80_ram" to z80Bus.saveRamState(),
            "vdp" to video.saveState(),
            "controllers" to controllers.saveState(),
            "sound" to sound.saveState()
        )
    }

    /** Загружает набор блоков транзакционно: при ошибке возвращает машину к прежнему состоянию. */
    @Synchronized
    fun loadStateSections(sections: Map<String, ByteArray>) {
        check(cartridge != null) { "Сначала загрузите образ игры" }
        val required = setOf("main_cpu", "z80_cpu", "main_ram", "z80_ram", "vdp", "controllers", "sound")
        require(sections.keys.containsAll(required)) { "В сохранении отсутствуют обязательные блоки: ${required - sections.keys}" }
        val backup = saveStateSections()
        try {
            // Сначала компоненты с независимыми проверками содержимого.
            video.loadState(sections.getValue("vdp"))
            controllers.loadState(sections.getValue("controllers"))
            bus.loadRamState(sections.getValue("main_ram"))
            z80Bus.loadRamState(sections.getValue("z80_ram"))
            sound.loadState(sections.getValue("sound"))
            cpu.loadState(sections.getValue("main_cpu"))
            z80Cpu.loadState(sections.getValue("z80_cpu"))
        } catch (error: Exception) {
            // All components have their own atomic loaders; restore their snapshots too.
            runCatching { video.loadState(backup.getValue("vdp")) }
            runCatching { controllers.loadState(backup.getValue("controllers")) }
            runCatching { bus.loadRamState(backup.getValue("main_ram")) }
            runCatching { z80Bus.loadRamState(backup.getValue("z80_ram")) }
            runCatching { sound.loadState(backup.getValue("sound")) }
            runCatching { cpu.loadState(backup.getValue("main_cpu")) }
            runCatching { z80Cpu.loadState(backup.getValue("z80_cpu")) }
            throw error
        }
    }
}
