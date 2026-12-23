package ru.megadrive.kotlin.emulator

/**
 * Доступ к регистрам/памяти VDP выполняется из потока MachineScheduler.
 * Поэтому горячие операции не захватывают monitor на каждом доступе.
 * Сохранение и восстановление вызываются при остановленной эмуляции.
 *
 * Программная модель VDP Mega Drive.
 *
 * В этой версии реализованы базовые порты VDP, VRAM/CRAM/VSRAM,
 * Plane A, Plane B, Window, linked-list sprites, горизонтальная и
 * вертикальная прокрутка, регистры DMA и три режима DMA.
 *
 * Модель не cycle-exact: DMA выполняется атомарно, нет точной модели FIFO,
 * межстрочных задержек, shadow/highlight и всех граничных аппаратных эффектов.
 */
class VideoProcessor(
    val width: Int = 320,
    val height: Int = 224
) {
    val vram = ByteArray(64 * 1024)
    val cram = ShortArray(64)
    val vsram = ShortArray(40)
    val registers = IntArray(0x20)

    // Reusable composition buffers avoid allocating several 320x224 arrays
    // on every rendered frame. renderFrame() is synchronized, so they are safe.
    private val priorityBuffer = IntArray(width * height)
    private val spriteOccupancyBuffer = BooleanArray(width * height)
    private val spriteVisitedBuffer = BooleanArray(128)
    private val spriteMaskLinesBuffer = BooleanArray(height)
    private val spritesPerLineBuffer = IntArray(height)
    private val pixelsPerLineBuffer = IntArray(height)
    private val frameOutputBuffer = IntArray(width * height)
    private val paletteArgbBuffer = IntArray(64)
    // [palette * 256 + packed byte] * 2 + pixel-in-byte -> final ARGB.
    // Zero is reserved for transparent colour index 0.
    private val packedPaletteArgbBuffer = IntArray(4 * 256 * 2)
    private val horizontalScrollBuffer = IntArray(height)
    private val verticalScrollBuffer = IntArray(width)

    private var address = 0
    private var commandCode = 0
    private var pendingControlWord: Int? = null
    private var status = 0x3400
    private var horizontalInterruptCounter = 0
    private var horizontalInterruptPending = false
    private var currentHorizontalCounter = 0
    private var dmaBusy = false

    /** Шина задаёт чтение слова из пространства адресов 68000 для DMA. */
    internal var dmaReadWord: ((Int) -> Int)? = null

    var currentScanline: Int = 0
        private set
    var inVBlank: Boolean = false
        private set
    var vblankPending: Boolean = false
        private set
    // Latched VINT line. Unlike the VBlank edge event, it remains pending
    // until the 68000 accepts the level-6 interrupt.
    private var verticalInterruptPending: Boolean = false

    init {
        require(width > 0 && height > 0)
    }

    @Synchronized
    fun reset() {
        vram.fill(0)
        cram.fill(0)
        vsram.fill(0)
        registers.fill(0)
        address = 0
        commandCode = 0
        pendingControlWord = null
        status = 0x3400
        currentScanline = 0
        inVBlank = false
        vblankPending = false
        verticalInterruptPending = false
        horizontalInterruptCounter = 0
        horizontalInterruptPending = false
        currentHorizontalCounter = 0
        dmaBusy = false
    }

    fun readPort(offset: Int): Int = when (offset and 0x1C) {
        0x00 -> readData()
        0x04 -> readStatus()
        0x08 -> readHvCounter()
        else -> 0xFFFF
    }

    fun writePort(offset: Int, value: Int) {
        when (offset and 0x1C) {
            0x00 -> writeData(value)
            0x04 -> writeControl(value)
            0x10 -> Unit // PSG обслуживается отдельной веткой системной шины.
        }
    }

    private fun writeControl(value: Int) {
        val word = value and 0xFFFF
        if ((word and 0xC000) == 0x8000) {
            val register = (word ushr 8) and 0x1F
            registers[register] = word and 0xFF
            if (register == 0x0A) horizontalInterruptCounter = registers[0x0A]
            pendingControlWord = null
            return
        }

        val first = pendingControlWord
        if (first == null) {
            pendingControlWord = word
            return
        }

        // VDP command address layout: first word carries A13..A0;
        // low two bits of the second word carry A15..A14.
        address = ((first and 0x3FFF) or ((word and 0x0003) shl 14)) and 0xFFFF
        commandCode = (((first ushr 14) and 0x03) or ((word ushr 2) and 0x3C)) and 0x3F
        pendingControlWord = null

        // Для VRAM/CRAM/VSRAM DMA режимов 0, 1 и 3 команда запускает перенос.
        // Режим 2 (fill) ожидает последующее слово на data port.
        if (dmaEnabled() && (commandCode and 0x20) != 0) {
            when ((registers[0x17] ushr 6) and 0x03) {
                0, 1, 3 -> performDma()
            }
        }
    }

    private fun writeData(value: Int) {
        if (dmaEnabled() && (commandCode and 0x20) != 0 && ((registers[0x17] ushr 6) and 3) == 2) {
            performDmaFill(value and 0xFFFF)
            return
        }
        writeTargetWord(value and 0xFFFF)
        address = (address + dataIncrement()) and 0xFFFF
    }

    private fun readData(): Int {
        val result = when (commandCode and 0x0F) {
            0x00 -> readVramWord(address)
            0x04 -> vsram[(address ushr 1) % vsram.size].toInt() and 0xFFFF
            0x08 -> cram[(address ushr 1) and 0x3F].toInt() and 0xFFFF
            else -> 0xFFFF
        }
        address = (address + dataIncrement()) and 0xFFFF
        return result
    }

    /** Compact state needed to diagnose 68000 polling loops against VDP flags. */
    fun diagnostics(): String = "status=0x%04X line=$currentScanline H=0x%02X VBlank=$inVBlank VINTpending=$verticalInterruptPending HINTpending=$horizontalInterruptPending DMA=$dmaBusy R0=0x%02X R1=0x%02X R10=0x%02X R12=0x%02X".format(
        status and 0xFFFF, currentHorizontalCounter and 0xFF, registers[0] and 0xFF,
        registers[1] and 0xFF, registers[0x0A] and 0xFF, registers[0x0C] and 0xFF
    )

    private fun readStatus(): Int {
        var result = status and 0xFFFF
        if (inVBlank) result = result or 0x0008
        if (isHorizontalBlank()) result = result or 0x0004
        if (dmaBusy) result = result or 0x0002
        vblankPending = false
        horizontalInterruptPending = false
        status = status and 0xFF9F // clear collision/overflow pending flags
        pendingControlWord = null
        return result
    }

    private fun isHorizontalBlank(): Boolean {
        val h40 = (registers[0x0C] and 0x01) != 0
        val blankStart = if (h40) 0xB3 else 0x93
        val blankEnd = if (h40) 0x06 else 0x05
        return currentHorizontalCounter >= blankStart || currentHorizontalCounter < blankEnd
    }

    private fun currentVerticalCounter(): Int {
        val line = currentScanline
        val pal = (status and 0x0001) != 0
        val v30 = (registers[1] and 0x08) != 0
        return when {
            pal && !v30 && line >= 259 -> (line + 199) and 0x1FF
            pal && v30 && line >= 267 -> (line + 199) and 0x1FF
            !pal && !v30 && line >= 235 -> (line - 6) and 0xFF
            else -> line and 0x1FF
        }
    }

    private fun readHvCounter(): Int {
        val v = currentVerticalCounter() and 0xFF
        return (v shl 8) or (currentHorizontalCounter and 0xFF)
    }

    /**
     * Updates the visible H-counter from the scheduler's master-clock position.
     * The counter discontinuity during horizontal retrace is modelled, but the
     * value is still instruction-granular rather than pixel/cycle exact.
     */
    fun updateHorizontalPosition(masterClocksIntoLine: Long) {
        val clocks = masterClocksIntoLine.coerceIn(0L, 3_419L)
        val h40 = (registers[0x0C] and 0x01) != 0
        val totalTicks = if (h40) 211 else 171
        val activeTicks = if (h40) 0xB7 else 0x94
        val blankStart = if (h40) 0xE4 else 0xE9
        val tick = ((clocks * totalTicks) / 3_420L).toInt().coerceIn(0, totalTicks - 1)
        currentHorizontalCounter = if (tick < activeTicks) tick else blankStart + (tick - activeTicks)
    }

    fun advanceScanline(line: Int, totalLines: Int, activeLines: Int) {
        require(totalLines > 0 && activeLines in 1..totalLines)
        currentScanline = line.coerceIn(0, totalLines - 1)
        // Status bit 0 identifies PAL timing on the original VDP.
        status = if (totalLines >= 300) status or 0x0001 else status and 0xFFFE

        if (line == 0) {
            inVBlank = false
            vblankPending = false
            verticalInterruptPending = false
            horizontalInterruptCounter = registers[0x0A] and 0xFF
        }
        if (line == activeLines) {
            inVBlank = true
            vblankPending = true
            // VINT is a latched level request, not a one-shot pulse. If the
            // 68000 is still masking level 6 at this scanline, the request
            // must remain asserted until the CPU can acknowledge it.
            verticalInterruptPending = true
        }

        if ((registers[0] and 0x10) != 0) {
            if (horizontalInterruptCounter <= 0) {
                horizontalInterruptPending = true
                horizontalInterruptCounter = registers[0x0A] and 0xFF
            } else {
                horizontalInterruptCounter--
            }
        }
    }

    fun consumeVBlankEvent(): Boolean {
        val result = vblankPending
        vblankPending = false
        return result
    }

    fun isVerticalInterruptPending(): Boolean =
        verticalInterruptPending && inVBlank && (registers[1] and 0x20) != 0

    /** Called only after the 68000 successfully acknowledges level 6. */
    fun acknowledgeVerticalInterrupt() {
        verticalInterruptPending = false
    }

    fun consumeHorizontalInterrupt(): Boolean {
        val result = horizontalInterruptPending
        horizontalInterruptPending = false
        return result
    }

    /** Рисует слои в порядке возрастания приоритета. */
    fun renderFrame(target: IntArray? = null): IntArray {
        // Reuse scheduler-owned buffers to avoid per-frame allocation/GC.
        val output = target ?: IntArray(width * height)
        require(output.size == width * height) { "Размер целевого буфера кадра не совпадает с разрешением VDP" }
        val paletteArgb = paletteArgbBuffer
        for (index in 0 until 64) paletteArgb[index] = colorToArgb(cram[index].toInt())
        val packedPaletteArgb = packedPaletteArgbBuffer
        for (palette in 0..3) {
            val paletteBase = palette shl 4
            val lookupBase = palette shl 9
            for (packed in 0..255) {
                val high = packed ushr 4
                val low = packed and 0x0F
                val lookup = lookupBase + (packed shl 1)
                packedPaletteArgb[lookup] = if (high == 0) 0 else paletteArgb[paletteBase + high]
                packedPaletteArgb[lookup + 1] = if (low == 0) 0 else paletteArgb[paletteBase + low]
            }
        }
        val backdrop = paletteArgb[registers[7] and 0x3F]
        output.fill(backdrop)
        if ((registers[1] and 0x40) == 0) return output

        val priority = priorityBuffer
        priority.fill(-1)
        val spriteOccupancy = spriteOccupancyBuffer
        spriteOccupancy.fill(false)

        val h40 = (registers[0x0C] and 0x01) != 0
        val activeWidth = minOf(if (h40) 320 else 256, width)
        val xOrigin = (width - activeWidth) / 2
        val windowBase = ((registers[3] and 0x3E) shl 10) and 0xFFFF
        val planeABase = ((registers[2] and 0x38) shl 10) and 0xFFFF
        val planeBBase = ((registers[4] and 0x07) shl 13) and 0xFFFF

        // H32 produces 256 active pixels; when the host framebuffer is 320
        // pixels wide the display is centered with 32-pixel side borders.
        // H40 uses the full 320-pixel width.
        drawPlane(output, priority, planeBBase, 1, false, windowBase, packedPaletteArgb, activeWidth, xOrigin)
        drawPlane(output, priority, planeABase, 0, true, windowBase, packedPaletteArgb, activeWidth, xOrigin)
        drawSprites(output, priority, spriteOccupancy, packedPaletteArgb, activeWidth, xOrigin)
        return output
    }

    private fun drawPlane(
        output: IntArray,
        priority: IntArray,
        base: Int,
        plane: Int,
        isPlaneA: Boolean,
        windowBase: Int,
        packedPaletteArgb: IntArray,
        activeWidth: Int,
        xOrigin: Int
    ) {
        val planeWidth = planeCells(registers[0x10] and 0x03)
        val planeHeight = planeCells((registers[0x10] ushr 4) and 0x03)
        val windowEnabled = isPlaneA && windowEnabled()
        val h40 = (registers[0x0C] and 0x01) != 0

        // Scroll values only change per line (H) or per 16-pixel column (V).
        // Precalculate them instead of rereading VRAM/VSRAM for each pixel.
        val horizontalByLine = horizontalScrollBuffer
        val verticalByColumn = verticalScrollBuffer
        for (y in 0 until height) horizontalByLine[y] = horizontalScroll(plane, y)
        for (x in 0 until activeWidth) verticalByColumn[x] = verticalScroll(plane, x)

        val hReg = registers[0x11]
        val vReg = registers[0x12]
        val hBoundary = (hReg and 0x1F) * 16
        val vBoundary = (vReg and 0x1F) * 8
        val hConfigured = (hReg and 0x1F) != 0 || (hReg and 0x80) != 0
        val vConfigured = (vReg and 0x1F) != 0 || (vReg and 0x80) != 0
        val hFromBoundary = (hReg and 0x80) != 0
        val vFromBoundary = (vReg and 0x80) != 0

        var cachedEntryAddress = -1
        var cachedEntry: Int
        var cachedTileIndex = 0
        var cachedFlipH = false
        var cachedFlipV = false
        var cachedPalette = 0
        var cachedHighPriority = false
        var cachedTileRowKey = -1
        var cachedTileRowAddress = 0

        for (y in 0 until height) {
            val hScroll = horizontalByLine[y]
            val vInside = if (vFromBoundary) y >= vBoundary else y < vBoundary
            val rowOffset = y * width

            for (x in 0 until activeWidth) {
                val hInside = if (hFromBoundary) x >= hBoundary else x < hBoundary
                val useWindow = windowEnabled &&
                    ((hConfigured && hInside) || (vConfigured && vInside))

                val sourceX = if (useWindow) x else x - hScroll
                val sourceY = if (useWindow) y else y + verticalByColumn[x]
                val mapBase = if (useWindow) windowBase else base
                // The Window table has a fixed row stride: 64 entries in H40 and 32 in H32.
                // The visible width (40/32 tiles) does not change the table stride.
                val mapWidth = if (useWindow) {
                    if (h40) 64 else 32
                } else planeWidth
                val mapHeight = if (useWindow) 32 else planeHeight

                // Plane dimensions are powers of two (32/64/128 cells), so
                // masking is equivalent to floorMod but considerably cheaper.
                val wrappedX = sourceX and ((mapWidth shl 3) - 1)
                val wrappedY = sourceY and ((mapHeight shl 3) - 1)
                val tileX = wrappedX ushr 3
                val tileY = wrappedY ushr 3
                val localX = wrappedX and 7
                val localY = wrappedY and 7
                val entryAddress = (mapBase + ((tileY * mapWidth + tileX) shl 1)) and 0xFFFF

                if (entryAddress != cachedEntryAddress) {
                    cachedEntryAddress = entryAddress
                    cachedEntry = readVramWord(entryAddress)
                    cachedTileIndex = cachedEntry and 0x07FF
                    cachedFlipH = (cachedEntry and 0x0800) != 0
                    cachedFlipV = (cachedEntry and 0x1000) != 0
                    cachedPalette = (cachedEntry ushr 13) and 3
                    cachedHighPriority = (cachedEntry and 0x8000) != 0
                }

                val sourceTileX = if (cachedFlipH) 7 - localX else localX
                val sourceTileY = if (cachedFlipV) 7 - localY else localY
                // Tile rows are packed 4bpp: each byte stores two pixels.
                val tileRowKey = (cachedTileIndex shl 3) + sourceTileY
                if (tileRowKey != cachedTileRowKey) {
                    cachedTileRowKey = tileRowKey
                    cachedTileRowAddress = (cachedTileIndex shl 5) + (sourceTileY shl 2)
                }
                val packed = vram[(cachedTileRowAddress + (sourceTileX ushr 1)) and 0xFFFF].toInt() and 0xFF
                val colorArgb = packedPaletteArgb[(cachedPalette shl 9) + (packed shl 1) + (sourceTileX and 1)]
                if (colorArgb == 0) continue

                val layerPriority = (if (cachedHighPriority) 4 else 0) +
                    if (useWindow) 3 else if (isPlaneA) 1 else 0
                val index = rowOffset + xOrigin + x
                if (layerPriority >= priority[index]) {
                    output[index] = colorArgb
                    priority[index] = layerPriority
                }
            }
        }
    }

    private fun drawSprites(
        output: IntArray,
        priority: IntArray,
        occupancy: BooleanArray,
        packedPaletteArgb: IntArray,
        activeWidth: Int,
        xOrigin: Int
    ) {
        val base = ((registers[5] and 0x7F) shl 9) and 0xFFFF
        val maxSprites = if ((registers[0x0C] and 1) != 0) 80 else 64
        val maxPerLine = if ((registers[0x0C] and 1) != 0) 20 else 16
        val maxPixelsPerLine = if ((registers[0x0C] and 1) != 0) 320 else 256
        val visited = spriteVisitedBuffer
        visited.fill(false)
        val spriteMaskLines = spriteMaskLinesBuffer
        spriteMaskLines.fill(false)
        val spritesPerLine = spritesPerLineBuffer
        spritesPerLine.fill(0)
        val pixelsPerLine = pixelsPerLineBuffer
        pixelsPerLine.fill(0)
        var link = 0
        var total = 0
        var cachedTileRowKey = -1
        var cachedTileRowAddress = 0

        while (link in 0..127 && !visited[link] && total < maxSprites) {
            visited[link] = true
            total++
            val entry = (base + link * 8) and 0xFFFF
            val yWord = readVramWord(entry)
            val sizeLink = readVramWord(entry + 2)
            val attr = readVramWord(entry + 4)
            val xWord = readVramWord(entry + 6)
            val spriteY = (yWord and 0x03FF) - 128
            val rawSpriteX = xWord and 0x01FF
            val spriteX = rawSpriteX - 128
            val heightTiles = ((sizeLink ushr 8) and 3) + 1
            val widthTiles = ((sizeLink ushr 10) and 3) + 1
            val spriteHeight = heightTiles * 8
            val spriteWidth = widthTiles * 8
            val firstTile = attr and 0x07FF

            // Genesis VDP sprite masking: an in-range sprite at X=0 masks
            // following SAT entries on the scanlines occupied by that sprite.
            // The mask sprite itself is not drawn.
            if (rawSpriteX == 0) {
                val maskTop = maxOf(0, spriteY)
                val maskBottom = minOf(height, spriteY + spriteHeight)
                for (maskY in maskTop until maskBottom) spriteMaskLines[maskY] = true
                link = sizeLink and 0x7F
                if (link == 0) break
                continue
            }
            val flipH = (attr and 0x0800) != 0
            val flipV = (attr and 0x1000) != 0
            val palette = (attr ushr 13) and 3
            val highPriority = (attr and 0x8000) != 0

            for (screenY in maxOf(0, spriteY) until minOf(height, spriteY + spriteHeight)) {
                if (spriteMaskLines[screenY]) continue
                if (spritesPerLine[screenY] >= maxPerLine) {
                    status = status or 0x0040
                    continue
                }
                val left = maxOf(0, spriteX)
                val right = minOf(activeWidth, spriteX + spriteWidth)
                val visibleWidth = (right - left).coerceAtLeast(0)
                if (pixelsPerLine[screenY] + visibleWidth > maxPixelsPerLine) {
                    status = status or 0x0040
                    continue
                }
                spritesPerLine[screenY]++
                pixelsPerLine[screenY] += visibleWidth
                for (screenX in left until right) {
                    val sx = screenX - spriteX
                    val sy = screenY - spriteY
                    val sourceX = if (flipH) spriteWidth - 1 - sx else sx
                    val sourceY = if (flipV) spriteHeight - 1 - sy else sy
                    val tileColumn = sourceX ushr 3
                    val tileRow = sourceY ushr 3
                    val tileIndex = (firstTile + tileColumn * heightTiles + tileRow) and 0x07FF
                    val px = sourceX and 7
                    val py = sourceY and 7
                    val tileRowKey = (tileIndex shl 3) + py
                    if (tileRowKey != cachedTileRowKey) {
                        cachedTileRowKey = tileRowKey
                        cachedTileRowAddress = (tileIndex shl 5) + (py shl 2)
                    }
                    val packed = vram[(cachedTileRowAddress + (px ushr 1)) and 0xFFFF].toInt() and 0xFF
                    val colorArgb = packedPaletteArgb[(palette shl 9) + (packed shl 1) + (px and 1)]
                    if (colorArgb == 0) continue
                    val index = screenY * width + xOrigin + screenX
                    if (occupancy[index]) status = status or 0x0020
                    occupancy[index] = true
                    // Sprites are above Plane A but below Window at equal priority.
                    val layerPriority = (if (highPriority) 4 else 0) + 2
                    if (layerPriority > priority[index]) {
                        output[index] = colorArgb
                        priority[index] = layerPriority
                    }
                }
            }

            link = sizeLink and 0x7F
            if (link == 0) break
        }
    }

    private fun windowEnabled(): Boolean {
        // Window appears when either its horizontal or vertical boundary is configured.
        return (registers[0x11] and 0x1F) != 0 || (registers[0x12] and 0x1F) != 0 ||
            (registers[0x11] and 0x80) != 0 || (registers[0x12] and 0x80) != 0
    }

    private fun isWindowPixel(x: Int, y: Int): Boolean {
        val hBoundary = (registers[0x11] and 0x1F) * 16
        val vBoundary = (registers[0x12] and 0x1F) * 8
        val hInside = if ((registers[0x11] and 0x80) != 0) x >= hBoundary else x < hBoundary
        val vInside = if ((registers[0x12] and 0x80) != 0) y >= vBoundary else y < vBoundary
        val hConfigured = (registers[0x11] and 0x1F) != 0 || (registers[0x11] and 0x80) != 0
        val vConfigured = (registers[0x12] and 0x1F) != 0 || (registers[0x12] and 0x80) != 0
        return (hConfigured && hInside) || (vConfigured && vInside)
    }

    private fun horizontalScroll(plane: Int, y: Int): Int {
        val mode = registers[0x0B] and 3
        val base = ((registers[0x0D] and 0x3F) shl 10) and 0xFFFF
        // R11 bits 1:0: 00=whole-screen, 01=reserved, 10=8-pixel cell,
        // 11=per-scanline. Each table record stores Plane A first, then Plane B.
        val tableOffset = when (mode) {
            0 -> 0
            1 -> 0 // Reserved mode: keep the neutral whole-screen offset.
            2 -> (y / 8) * 4
            else -> y * 4
        }
        val planeOffset = if (plane == 0) 0 else 2
        // В обычном режиме эффективны младшие 10 бит. Положительное
        // значение сдвигает плоскость вправо, поэтому источник для экрана
        // выбирается как screenX - hScroll.
        return readVramWord(base + tableOffset + planeOffset) and 0x03FF
    }

    private fun verticalScroll(plane: Int, screenX: Int): Int {
        val perColumn = (registers[0x0B] and 0x04) != 0
        // VSRAM в режиме 2-cell содержит пары A/B для каждой 16-пиксельной
        // колонки: A0, B0, A1, B1, ... . Здесь аргумент — координата в пикселях.
        val index = if (perColumn) {
            ((screenX / 16).coerceIn(0, 19) * 2 + plane) % vsram.size
        } else {
            plane % vsram.size
        }
        // В невзаимно-переплетённом режиме эффективны младшие 10 бит.
        return vsram[index].toInt() and 0x03FF
    }

    private fun planeCells(code: Int): Int = when (code and 3) {
        1 -> 64
        3 -> 128
        else -> 32
    }

    private fun floorMod(value: Int, divisor: Int): Int = ((value % divisor) + divisor) % divisor

    private fun readVramWord(at: Int): Int {
        val a = at and 0xFFFF
        return ((vram[a].toInt() and 0xFF) shl 8) or (vram[(a + 1) and 0xFFFF].toInt() and 0xFF)
    }

    private fun dataIncrement(): Int = (registers[0x0F] and 0xFF).let { if (it == 0) 2 else it }

    private fun writeTargetWord(value: Int) {
        when (commandCode and 0x0F) {
            0x01 -> {
                vram[address and 0xFFFF] = (value ushr 8).toByte()
                vram[(address + 1) and 0xFFFF] = value.toByte()
            }
            0x03 -> cram[(address ushr 1) and 0x3F] = (value and 0x0EEE).toShort()
            0x05 -> vsram[(address ushr 1) % vsram.size] = value.toShort()
            else -> Unit
        }
    }

    private fun dmaEnabled(): Boolean = (registers[1] and 0x10) != 0

    private fun dmaLength(): Int {
        val value = ((registers[0x14] and 0xFF) shl 8) or (registers[0x13] and 0xFF)
        return if (value == 0) 0x10000 else value
    }

    private fun performDma() {
        if (dmaBusy) return
        val mode = (registers[0x17] ushr 6) and 3
        if (mode == 2) return
        dmaBusy = true
        try {
            var length = dmaLength()
            var source = (((registers[0x17] and 0x7F) shl 17) or
                ((registers[0x16] and 0xFF) shl 9) or
                ((registers[0x15] and 0xFF) shl 1)) and 0xFFFFFF
            when (mode) {
                0, 1 -> {
                    val reader = dmaReadWord ?: return
                    repeat(length) {
                        val value = reader(source) and 0xFFFF
                        writeTargetWord(value)
                        address = (address + dataIncrement()) and 0xFFFF
                        source = (source + 2) and 0xFFFFFF
                    }
                    setDmaSource(source)
                }
                3 -> {
                    var sourceVram = (((registers[0x16] and 0xFF) shl 8) or (registers[0x15] and 0xFF)) and 0xFFFF
                    repeat(length) {
                        val value = vram[sourceVram].toInt() and 0xFF
                        vram[address and 0xFFFF] = value.toByte()
                        address = (address + dataIncrement()) and 0xFFFF
                        sourceVram = (sourceVram + 1) and 0xFFFF
                    }
                    registers[0x15] = sourceVram and 0xFF
                    registers[0x16] = (sourceVram ushr 8) and 0xFF
                }
            }
            registers[0x13] = 0
            registers[0x14] = 0
        } finally {
            dmaBusy = false
        }
    }

    private fun performDmaFill(value: Int) {
        if (dmaBusy) return
        dmaBusy = true
        try {
            val length = dmaLength()
            val fillByte = value and 0xFF
            repeat(length) {
                vram[address and 0xFFFF] = fillByte.toByte()
                address = (address + dataIncrement()) and 0xFFFF
            }
            registers[0x13] = 0
            registers[0x14] = 0
            pendingControlWord = null
        } finally {
            dmaBusy = false
        }
    }

    private fun setDmaSource(source: Int) {
        registers[0x15] = (source ushr 1) and 0xFF
        registers[0x16] = (source ushr 9) and 0xFF
        registers[0x17] = (registers[0x17] and 0xC0) or ((source ushr 17) and 0x7F)
    }

    private fun colorToArgb(raw: Int): Int {
        // CRAM format: 0000 BBB0 GGG0 RRR0.
        val color = raw and 0x0EEE
        val red = (color ushr 1) and 7
        val green = (color ushr 5) and 7
        val blue = (color ushr 9) and 7
        val r = red * 255 / 7
        val g = green * 255 / 7
        val b = blue * 255 / 7
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x56445031, version = 3) { out ->
        out.write(vram)
        cram.forEach { out.writeShort(it.toInt()) }
        vsram.forEach { out.writeShort(it.toInt()) }
        registers.forEach(out::writeInt)
        out.writeInt(address)
        out.writeInt(commandCode)
        out.writeBoolean(pendingControlWord != null)
        pendingControlWord?.let(out::writeInt)
        out.writeInt(status)
        out.writeInt(currentScanline)
        out.writeBoolean(inVBlank)
        out.writeBoolean(vblankPending)
        out.writeBoolean(verticalInterruptPending)
        out.writeInt(horizontalInterruptCounter)
        out.writeBoolean(horizontalInterruptPending)
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        val parsed = StateIO.decodeCompatible(0x56445031, state, 2, 3) { input, version ->
            val nvram = ByteArray(vram.size).also(input::readFully)
            val ncram = ShortArray(cram.size) { input.readShort() }
            val nvsram = ShortArray(vsram.size) { input.readShort() }
            val nregs = IntArray(registers.size) { input.readInt() }
            val naddress = input.readInt()
            val ncommand = input.readInt()
            val pending = if (input.readBoolean()) input.readInt() else null
            val nstatus = input.readInt()
            val scanline = input.readInt()
            val blank = input.readBoolean()
            val pendingBlank = input.readBoolean()
            val pendingVint = if (version >= 3) input.readBoolean() else false
            val hCounter = input.readInt()
            val hPending = input.readBoolean()
            require(naddress in 0..0xFFFF && ncommand in 0..0x3F)
            require(pending == null || pending in 0..0xFFFF)
            require(nregs.all { it in 0..0xFF })
            require(nstatus in 0..0xFFFF)
            require(scanline in 0..1000 && hCounter in 0..255)
            VdpState(nvram, ncram, nvsram, nregs, naddress, ncommand, pending, nstatus,
                scanline, blank, pendingBlank, pendingVint, hCounter, hPending)
        }
        parsed.vram.copyInto(vram)
        parsed.cram.copyInto(cram)
        parsed.vsram.copyInto(vsram)
        parsed.registers.copyInto(registers)
        address = parsed.address
        commandCode = parsed.command
        pendingControlWord = parsed.pending
        status = parsed.status
        currentScanline = parsed.scanline
        inVBlank = parsed.blank
        vblankPending = parsed.pendingBlank
        verticalInterruptPending = parsed.pendingVint
        horizontalInterruptCounter = parsed.hCounter
        horizontalInterruptPending = parsed.hPending
        dmaBusy = false
    }

    private data class VdpState(
        val vram: ByteArray,
        val cram: ShortArray,
        val vsram: ShortArray,
        val registers: IntArray,
        val address: Int,
        val command: Int,
        val pending: Int?,
        val status: Int,
        val scanline: Int,
        val blank: Boolean,
        val pendingBlank: Boolean,
        val pendingVint: Boolean,
        val hCounter: Int,
        val hPending: Boolean
    )
}
