package ru.megadrive.kotlin.emulator

import java.nio.charset.Charset

data class Cartridge(
    val fileName: String,
    val rom: ByteArray,
    val domesticTitle: String,
    val internationalTitle: String,
    val serialNumber: String,
    val checksum: Int,
    val declaredRomStart: Long?,
    val declaredRomEnd: Long?
) {
    /** Региональная строка из заголовка картриджа Mega Drive ($1F0-$1FF). */
    val regionCode: String
        get() = if (rom.size >= 0x200) {
            String(rom, 0x1F0, 0x10, Charset.forName("US-ASCII"))
                .filter { it in 'A'..'Z' || it in 'a'..'z' }
                .uppercase()
        } else ""

    /** Приближённый TV-стандарт по региональному полю ROM; J/U имеют приоритет над E в коде JUE. */
    val preferredVideoStandard: VideoStandard
        get() = VideoStandard.fromCartridgeRegion(regionCode)

    val regionDescription: String
        get() = when (regionCode.firstOrNull()) {
            'U' -> "США"
            'J' -> if ('U' in regionCode || 'E' in regionCode) "мультисистемный J/U/E" else "Япония"
            'E', 'P' -> "Европа"
            else -> "не определён"
        }

    /** SHA-1 используется только для распознавания известных ревизий, ROM не изменяется. */
    val sha1: String by lazy {
        java.security.MessageDigest.getInstance("SHA-1")
            .digest(rom)
            .joinToString("") { "%02x".format(it) }
    }

    val knownGameName: String?
        get() = when (sha1) {
            DUNE_USA_SHA1 -> "Dune: The Battle for Arrakis (USA)"
            DUNE_EUROPE_SHA1 -> "Dune II: The Battle for Arrakis (Europe)"
            else -> {
                val header = "$internationalTitle $domesticTitle $fileName".uppercase()
                if (header.contains("DUNE")) "Dune: The Battle for Arrakis" else null
            }
        }

    val isDuneTheBattleForArrakis: Boolean
        get() = knownGameName?.contains("Dune", ignoreCase = true) == true

    fun description(): String = buildString {
        appendLine("Игровой образ успешно загружен.")
        appendLine("Размер: ${rom.size} байт (${String.format("%.2f", rom.size / 1024.0 / 1024.0)} МБ)")
        appendLine("Заголовок: ${internationalTitle.ifBlank { domesticTitle.ifBlank { "не найден" } }}")
        appendLine("Серийный номер: ${serialNumber.ifBlank { "не указан" }}")
        appendLine("Регион ROM: ${regionDescription.ifBlank { "не определён" }} (код: ${regionCode.ifBlank { "—" }})")
        appendLine("Видеостандарт выбран автоматически: ${if (preferredVideoStandard == VideoStandard.PAL) "PAL" else "NTSC"}")
        knownGameName?.let { appendLine("Распознанная игра: $it") }
        appendLine("SHA-1 образа: $sha1")
        appendLine("Контрольная сумма из заголовка: %04X".format(checksum))
        if (declaredRomStart != null && declaredRomEnd != null) {
            appendLine("Заявленный диапазон адресов образа: %08X–%08X".format(declaredRomStart, declaredRomEnd))
        }
    }

    companion object {
        private const val DUNE_USA_SHA1 = "0f7c1c130cb39abc97f57545933e1ef6c481783d"
        private const val DUNE_EUROPE_SHA1 = "133cc86b43afe133fc9c9142b448340c17fa668e"
        private const val SMD_HEADER_SIZE = 0x200
        private const val SMD_BLOCK_SIZE = 0x4000
        private const val SMD_HALF_BLOCK = 0x2000

        fun parse(fileName: String, source: ByteArray): Cartridge {
            require(source.size >= 8) { "Файл игры слишком короткий: отсутствуют векторы сброса." }

            val extension = fileName.substringAfterLast('.', "").lowercase()
            val smdHeader = source.size > SMD_HEADER_SIZE &&
                (source[1].toInt() and 0xFF) == 0x03 &&
                (source[8].toInt() and 0xFF) == 0xAA &&
                (source[9].toInt() and 0xFF) == 0xBB
            val isSmd = extension == "smd" || smdHeader

            val normalizedLayout = when {
                isSmd -> decodeSmd(source)
                looksLikeMgdInterleaved(source) -> decodeWholeFileInterleaved(source)
                else -> source.copyOf()
            }
            val hasCopierHeader = has512ByteCopierHeader(normalizedLayout) ||
                has512ByteWordSwappedCopierHeader(normalizedLayout)
            val withoutCopierHeader = if (hasCopierHeader) {
                normalizedLayout.copyOfRange(0x200, normalizedLayout.size)
            } else {
                normalizedLayout
            }
            val rom = if (looksLikeWordSwapped(withoutCopierHeader)) {
                decodeWordSwapped(withoutCopierHeader)
            } else {
                withoutCopierHeader
            }

            require(rom.size >= 8) { "После обработки заголовка ROM слишком короткий." }
            val initialStack = readU32(rom, 0)
            val resetVector = readU32(rom, 4)
            require(initialStack != null && resetVector != null && (resetVector and 1L) == 0L) {
                "Некорректные векторы сброса. Проверь формат и целостность ROM."
            }
            require(resetVector < rom.size.toLong() || resetVector >= 0xE00000L) {
                "Вектор сброса указывает за пределы ROM: 0x%08X".format(resetVector)
            }

            fun readText(start: Int, length: Int): String {
                if (start + length > rom.size) return ""
                return String(rom, start, length, Charset.forName("US-ASCII"))
                    .map { if (it.code in 32..126) it else ' ' }.joinToString("").trim()
            }
            val checksum = if (rom.size >= 0x190) {
                ((rom[0x18E].toInt() and 0xFF) shl 8) or (rom[0x18F].toInt() and 0xFF)
            } else 0
            return Cartridge(
                fileName,
                rom,
                readText(0x120, 48),
                readText(0x150, 48),
                readText(0x180, 14),
                checksum,
                readU32(rom, 0x1A0),
                readU32(rom, 0x1A4)
            )
        }

        private fun decodeSmd(source: ByteArray): ByteArray {
            require(source.size > SMD_HEADER_SIZE) { "SMD-файл не содержит данных ROM." }
            require((source[2].toInt() and 0x40) == 0) {
                "Этот SMD-файл отмечен как часть многотомного набора. Сначала объедините части образа."
            }
            val dataSize = source.size - SMD_HEADER_SIZE
            require(dataSize % SMD_BLOCK_SIZE == 0) {
                "Неполный SMD-образ: размер данных после 512-байтового заголовка должен быть кратен 16 КиБ."
            }
            val result = ByteArray(dataSize)
            var blockStart = SMD_HEADER_SIZE
            while (blockStart < source.size) {
                val outputStart = blockStart - SMD_HEADER_SIZE
                for (i in 0 until SMD_HALF_BLOCK) {
                    // SMD stores odd ROM bytes in the first half and even bytes in the second.
                    result[outputStart + i * 2] = source[blockStart + SMD_HALF_BLOCK + i]
                    result[outputStart + i * 2 + 1] = source[blockStart + i]
                }
                blockStart += SMD_BLOCK_SIZE
            }
            return result
        }

        private fun looksLikeMgdInterleaved(data: ByteArray): Boolean {
            if (data.size < 0x200 || data.size % 2 != 0) return false
            val half = data.size / 2
            val oddHeader = data[0x80].toInt() and 0xFF == 'E'.code &&
                data[0x81].toInt() and 0xFF == 'A'.code &&
                (data[0x82].toInt() and 0xFF) in setOf('M'.code, 'G'.code)
            val evenHeader = data[half + 0x80].toInt() and 0xFF == 'S'.code &&
                data[half + 0x81].toInt() and 0xFF == 'G'.code
            return oddHeader && evenHeader
        }

        private fun decodeWholeFileInterleaved(data: ByteArray): ByteArray {
            val half = data.size / 2
            return ByteArray(data.size).also { output ->
                for (i in 0 until half) {
                    output[i * 2] = data[half + i]
                    output[i * 2 + 1] = data[i]
                }
            }
        }

        private fun looksLikeWordSwapped(data: ByteArray): Boolean {
            if (data.size < 0x104 || ascii(data, 0x100, 4) == "SEGA") return false
            return (data[0x100].toInt() and 0xFF) == 'E'.code &&
                (data[0x101].toInt() and 0xFF) == 'S'.code &&
                (data[0x102].toInt() and 0xFF) == 'A'.code &&
                (data[0x103].toInt() and 0xFF) == 'G'.code
        }

        private fun decodeWordSwapped(data: ByteArray): ByteArray {
            require(data.size % 2 == 0) { "Образ с перепутанным порядком байтов имеет нечётный размер." }
            return ByteArray(data.size) { index -> data[index xor 1] }
        }

        private fun has512ByteCopierHeader(data: ByteArray): Boolean {
            if (data.size <= 0x200 || data.size % 512 != 0) return false
            if (ascii(data, 0x100, 4) == "SEGA") return false
            return ascii(data, 0x300, 4) == "SEGA"
        }

        private fun has512ByteWordSwappedCopierHeader(data: ByteArray): Boolean {
            if (data.size <= 0x200 || data.size % 512 != 0) return false
            if (ascii(data, 0x100, 4) == "SEGA") return false
            return ascii(data, 0x300, 4) == "ESAG"
        }

        private fun readU32(data: ByteArray, start: Int): Long? {
            if (start < 0 || start + 4 > data.size) return null
            return ((data[start].toLong() and 0xFF) shl 24) or
                ((data[start + 1].toLong() and 0xFF) shl 16) or
                ((data[start + 2].toLong() and 0xFF) shl 8) or
                (data[start + 3].toLong() and 0xFF)
        }

        private fun ascii(data: ByteArray, offset: Int, count: Int): String {
            if (offset < 0 || offset + count > data.size) return ""
            return String(data, offset, count, Charset.forName("US-ASCII"))
        }
    }
}
