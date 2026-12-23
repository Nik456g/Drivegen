package ru.megadrive.kotlin.emulator

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Контейнер одного сохранения состояния эмулятора.
 *
 * sections содержит бинарные состояния отдельных компонентов:
 * main_cpu, z80_cpu, main_ram, z80_ram, vdp, sound,
 * controllers и scheduler.
 */
data class LoadedSaveState(
    val frameNumber: Long,
    val sections: Map<String, ByteArray>
)

/**
 * Запись и чтение файлов сохранения.
 *
 * Формат содержит:
 * - сигнатуру и версию;
 * - SHA-256 исходного ROM;
 * - номер кадра;
 * - блоки состояния компонентов;
 * - CRC32 для проверки каждого блока.
 */
class SaveStateManager(
    private val directory: File
) {

    companion object {
        private val MAGIC = byteArrayOf(
            'M'.code.toByte(),
            'D'.code.toByte(),
            'K'.code.toByte(),
            'S'.code.toByte()
        )

        private const val FORMAT_VERSION = 1
        private const val MAX_SECTIONS = 64
        private const val MAX_SECTION_SIZE = 64 * 1024 * 1024
        private const val MAX_TOTAL_SIZE = 128 * 1024 * 1024
    }

    fun save(
        slot: Int,
        rom: ByteArray,
        frameNumber: Long,
        sections: Map<String, ByteArray>
    ): File {
        validateSlot(slot)

        require(frameNumber >= 0L) {
            "Номер кадра не может быть отрицательным"
        }

        require(sections.size <= MAX_SECTIONS) {
            "Слишком много блоков состояния"
        }

        require(sections.isNotEmpty()) {
            "Нельзя создать сохранение без блоков состояния"
        }

        var totalSize = 0L

        for ((id, data) in sections) {
            validateSectionId(id)

            require(data.size <= MAX_SECTION_SIZE) {
                "Блок $id превышает допустимый размер"
            }

            totalSize += data.size

            require(totalSize <= MAX_TOTAL_SIZE) {
                "Общий размер сохранения слишком велик"
            }
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Не удалось создать каталог сохранений")
        }

        val target = File(directory, "slot_$slot.mdks")
        val temporary = File(directory, "slot_$slot.mdks.tmp")
        val romHash = sha256(rom)

        try {
            val fileStream = FileOutputStream(temporary)

            try {
                val output = DataOutputStream(
                    BufferedOutputStream(fileStream)
                )

                try {
                    output.write(MAGIC)
                    output.writeInt(FORMAT_VERSION)
                    output.write(romHash)
                    output.writeLong(frameNumber)
                    output.writeInt(sections.size)

                    for ((id, data) in sections.toSortedMap()) {
                        output.writeUTF(id)
                        output.writeInt(data.size)
                        output.write(data)
                        output.writeLong(crc32(data))
                    }

                    output.flush()
                    fileStream.fd.sync()
                } finally {
                    output.close()
                }
            } finally {
                // DataOutputStream закрывает исходный поток.
            }

            replaceFile(temporary, target)
            return target

        } catch (exception: Exception) {
            temporary.delete()
            throw exception
        }
    }

    fun load(
        slot: Int,
        rom: ByteArray
    ): LoadedSaveState {
        validateSlot(slot)

        val file = File(directory, "slot_$slot.mdks")

        if (!file.exists()) {
            throw IOException("Сохранение в слоте $slot не найдено")
        }

        if (file.length() > MAX_TOTAL_SIZE + 1024L * 1024L) {
            throw IOException("Файл сохранения превышает допустимый размер")
        }

        DataInputStream(
            BufferedInputStream(FileInputStream(file))
        ).use { input ->

            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)

            if (!magic.contentEquals(MAGIC)) {
                throw IOException("Неверная сигнатура файла сохранения")
            }

            val version = input.readInt()

            if (version != FORMAT_VERSION) {
                throw IOException(
                    "Неподдерживаемая версия сохранения: $version"
                )
            }

            val savedRomHash = ByteArray(32)
            input.readFully(savedRomHash)

            val currentRomHash = sha256(rom)

            if (!savedRomHash.contentEquals(currentRomHash)) {
                throw IOException(
                    "Сохранение создано для другого образа игры"
                )
            }

            val frameNumber = input.readLong()

            if (frameNumber < 0L) {
                throw IOException("Некорректный номер кадра")
            }

            val sectionCount = input.readInt()

            if (sectionCount !in 1..MAX_SECTIONS) {
                throw IOException("Некорректное количество блоков")
            }

            val sections = LinkedHashMap<String, ByteArray>()
            var totalSize = 0L

            repeat(sectionCount) {
                val id = input.readUTF()

                try {
                    validateSectionId(id)
                } catch (exception: IllegalArgumentException) {
                    throw IOException("Некорректный идентификатор блока", exception)
                }

                if (sections.containsKey(id)) {
                    throw IOException("Повторяющийся блок: $id")
                }

                val size = input.readInt()

                if (size < 0 || size > MAX_SECTION_SIZE) {
                    throw IOException("Некорректный размер блока $id")
                }

                totalSize += size

                if (totalSize > MAX_TOTAL_SIZE) {
                    throw IOException("Общий размер блоков слишком велик")
                }

                val data = ByteArray(size)
                input.readFully(data)

                val savedCrc = input.readLong()
                val actualCrc = crc32(data)

                if (savedCrc != actualCrc) {
                    throw IOException(
                        "Повреждён блок сохранения: $id"
                    )
                }

                sections[id] = data
            }

            if (input.read() != -1) {
                throw IOException("В файле обнаружены лишние данные")
            }

            return LoadedSaveState(
                frameNumber = frameNumber,
                sections = sections
            )
        }
    }

    /** Сохраняет целиком машину и временную шкалу планировщика в указанный слот. */
    @Synchronized
    fun saveMachine(
        slot: Int,
        machine: MegaDriveMachine,
        scheduler: MachineScheduler
    ): File {
        val cartridge = machine.cartridge ?: throw IllegalStateException("Сначала загрузите образ игры")
        val sections = machine.saveStateSections().toMutableMap()
        sections["scheduler"] = scheduler.saveState()
        return save(slot, cartridge.rom, scheduler.frameNumber, sections)
    }

    /** Восстанавливает машину и планировщик; при ошибке оставляет их в исходном состоянии. */
    @Synchronized
    fun loadMachine(
        slot: Int,
        machine: MegaDriveMachine,
        scheduler: MachineScheduler
    ): LoadedSaveState {
        val cartridge = machine.cartridge ?: throw IllegalStateException("Сначала загрузите образ игры")
        val loaded = load(slot, cartridge.rom)
        val schedulerBlock = loaded.sections["scheduler"]
            ?: throw IOException("В сохранении отсутствует блок планировщика")
        val machineSections = loaded.sections.filterKeys { it != "scheduler" }
        val backupMachine = machine.saveStateSections()
        val backupScheduler = scheduler.saveState()
        try {
            machine.loadStateSections(machineSections)
            scheduler.loadState(schedulerBlock)
            if (scheduler.frameNumber != loaded.frameNumber) {
                throw IOException("Номер кадра в контейнере и планировщике не совпадает")
            }
        } catch (error: Exception) {
            runCatching { machine.loadStateSections(backupMachine) }
            runCatching { scheduler.loadState(backupScheduler) }
            throw error
        }
        return loaded
    }

    fun exists(slot: Int): Boolean {
        validateSlot(slot)
        return File(directory, "slot_$slot.mdks").exists()
    }

    fun delete(slot: Int): Boolean {
        validateSlot(slot)

        val file = File(directory, "slot_$slot.mdks")

        return !file.exists() || file.delete()
    }

    private fun replaceFile(
        temporary: File,
        target: File
    ) {
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (exception: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun validateSlot(slot: Int) {
        require(slot in 0..9) {
            "Допустимые номера слотов: от 0 до 9"
        }
    }

    private fun validateSectionId(id: String) {
        require(id.length in 1..128) {
            "Некорректная длина идентификатора блока"
        }

        require(id.matches(Regex("[a-zA-Z0-9_-]+"))) {
            "Недопустимые символы в идентификаторе блока: $id"
        }
    }

    private fun sha256(data: ByteArray): ByteArray {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(data)
    }

    private fun crc32(data: ByteArray): Long {
        val crc = CRC32()
        crc.update(data)
        return crc.value
    }
}
