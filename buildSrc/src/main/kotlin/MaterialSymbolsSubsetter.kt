import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin/JVM, zero-dependency OpenType Variable Font subsetter for Material Symbols.
 *
 * Preserves all Glyph IDs, GSUB ligatures, cmap, HVAR, hmtx, post, and fvar axes (FILL, wght,
 * GRAD, opsz) verbatim while zeroing out unused glyph outlines in `glyf` and unused variation
 * deltas in `gvar` (which together account for ~96.6% of the full 10.1 MB font).
 *
 * Output is deterministic (does not modify `head.modified`), making it safe for F-Droid
 * reproducible builds with zero external Python/fontTools dependencies.
 */
object MaterialSymbolsSubsetter {

    private val ICON_LITERAL_REGEX = Regex("\"([a-z][a-z0-9_]*)\"")

    data class SubsetReport(
        val totalLigatures: Int,
        val matchedIcons: Int,
        val keptGlyphs: Int,
        val totalGlyphs: Int,
        val inputBytes: Int,
        val outputBytes: Int
    )

    fun subsetFont(
        inputBytes: ByteArray,
        candidateNames: Set<String>
    ): Pair<ByteArray, SubsetReport> {
        val tables = parseSfntTables(inputBytes)
        val head = tables["head"] ?: error("TTF missing 'head' table")
        val maxp = tables["maxp"] ?: error("TTF missing 'maxp' table")
        val cmap = tables["cmap"] ?: error("TTF missing 'cmap' table")
        val gsub = tables["GSUB"] ?: error("TTF missing 'GSUB' table")
        val loca = tables["loca"] ?: error("TTF missing 'loca' table")
        val glyf = tables["glyf"] ?: error("TTF missing 'glyf' table")
        val gvar = tables["gvar"]

        val numGlyphs = readU16(maxp, 4)
        val indexToLocFormat = readS16(head, 50)

        // 1. Map ASCII characters (0..127) <-> Glyph IDs via cmap
        val asciiToGid = parseAsciiCmap(cmap)
        val gidToAscii = HashMap<Int, Char>(asciiToGid.size)
        for ((ch, gid) in asciiToGid) {
            gidToAscii[gid] = ch
        }

        // 2. Parse GSUB ligatures & single substitutions
        val gsubInfo = parseGsub(gsub, gidToAscii)

        // 3. Collect all Glyph IDs to retain
        val keepGids = HashSet<Int>()
        keepGids.add(0) // .notdef

        var matchedIcons = 0
        for (name in candidateNames) {
            val targetGids = gsubInfo.ligatureNameToGids[name] ?: continue
            matchedIcons++
            keepGids.addAll(targetGids)
            for (ch in name) {
                asciiToGid[ch]?.let { keepGids.add(it) }
            }
        }
        // Always keep space if present
        asciiToGid[' ']?.let { keepGids.add(it) }

        if (matchedIcons == 0) {
            error("MaterialSymbolsSubsetter matched 0 icons from ${candidateNames.size} candidates; aborting to avoid empty icon font.")
        }

        // Follow SingleSubst (e.g., RTL mirrored icons) until fixed point
        val queue = ArrayDeque<Int>(keepGids)
        while (queue.isNotEmpty()) {
            val gid = queue.removeFirst()
            gsubInfo.singleSubst[gid]?.forEach { target ->
                if (keepGids.add(target)) queue.addLast(target)
            }
        }

        // Follow composite glyph references in glyf (future-proof if font adds composites)
        val oldLocaOffsets = readLocaOffsets(loca, numGlyphs, indexToLocFormat)
        val compQueue = ArrayDeque<Int>(keepGids)
        while (compQueue.isNotEmpty()) {
            val gid = compQueue.removeFirst()
            if (gid !in 0 until numGlyphs) continue
            val start = oldLocaOffsets[gid]
            val end = oldLocaOffsets[gid + 1]
            if (end - start >= 10 && readS16(glyf, start) < 0) {
                for (componentGid in readCompositeComponentGids(glyf, start, end)) {
                    if (keepGids.add(componentGid)) compQueue.addLast(componentGid)
                }
            }
        }

        // 4. Rebuild glyf + loca keeping only keepGids
        val (newGlyf, newLoca) = rebuildGlyfAndLoca(glyf, oldLocaOffsets, numGlyphs, indexToLocFormat, keepGids)
        tables["glyf"] = newGlyf
        tables["loca"] = newLoca

        // 5. Rebuild gvar keeping only keepGids
        if (gvar != null) {
            tables["gvar"] = rebuildGvar(gvar, keepGids)
        }

        // 6. Re-pack SFNT with recalculated checksums (preserving head.modified for reproducibility)
        val sfntVersion = readU32(inputBytes, 0)
        val outputBytes = packSfnt(sfntVersion, tables)

        return outputBytes to SubsetReport(
            totalLigatures = gsubInfo.ligatureNameToGids.size,
            matchedIcons = matchedIcons,
            keptGlyphs = keepGids.size,
            totalGlyphs = numGlyphs,
            inputBytes = inputBytes.size,
            outputBytes = outputBytes.size
        )
    }

    fun collectCandidateIconNames(sourceFiles: Collection<File>, extraIcons: Set<String>): Set<String> {
        val candidates = HashSet<String>(extraIcons)
        val sortedFiles = sourceFiles.sortedBy { it.path }
        for (file in sortedFiles) {
            if (!file.isFile || !file.name.endsWith(".kt")) continue
            val content = file.readText(Charsets.UTF_8)
            if (!content.contains("MaterialSymbolIcon") && !content.contains("SymbolName")) continue
            for (match in ICON_LITERAL_REGEX.findAll(content)) {
                candidates.add(match.groupValues[1])
            }
        }
        return candidates
    }

    private fun parseSfntTables(data: ByteArray): MutableMap<String, ByteArray> {
        val numTables = readU16(data, 4)
        val map = LinkedHashMap<String, ByteArray>(numTables)
        for (i in 0 until numTables) {
            val recOffset = 12 + i * 16
            val tag = String(data, recOffset, 4, Charsets.US_ASCII)
            val offset = readU32(data, recOffset + 8).toInt()
            val length = readU32(data, recOffset + 12).toInt()
            map[tag] = data.copyOfRange(offset, offset + length)
        }
        return map
    }

    private fun parseAsciiCmap(cmap: ByteArray): Map<Char, Int> {
        val numSubtables = readU16(cmap, 2)
        var format4Offset = -1
        for (i in 0 until numSubtables) {
            val rec = 4 + i * 8
            val platformId = readU16(cmap, rec)
            val encodingId = readU16(cmap, rec + 2)
            val subOffset = readU32(cmap, rec + 4).toInt()
            val format = readU16(cmap, subOffset)
            if (format == 4) {
                format4Offset = subOffset
                if (platformId == 3 && encodingId == 1) break
            }
        }
        if (format4Offset < 0) error("TTF cmap missing Format 4 subtable")

        val segCountX2 = readU16(cmap, format4Offset + 6)
        val segCount = segCountX2 / 2
        val endCodeBase = format4Offset + 14
        val startCodeBase = endCodeBase + segCountX2 + 2
        val idDeltaBase = startCodeBase + segCountX2
        val idRangeOffsetBase = idDeltaBase + segCountX2

        val result = HashMap<Char, Int>()
        for (s in 0 until segCount) {
            val endCode = readU16(cmap, endCodeBase + s * 2)
            val startCode = readU16(cmap, startCodeBase + s * 2)
            if (startCode > 127) continue
            val idDelta = readS16(cmap, idDeltaBase + s * 2)
            val idRangeOffsetPos = idRangeOffsetBase + s * 2
            val idRangeOffset = readU16(cmap, idRangeOffsetPos)

            val upper = minOf(endCode, 127)
            for (cp in startCode..upper) {
                val gid = if (idRangeOffset == 0) {
                    (cp + idDelta) and 0xFFFF
                } else {
                    val glyphAddr = idRangeOffsetPos + idRangeOffset + (cp - startCode) * 2
                    val raw = readU16(cmap, glyphAddr)
                    if (raw == 0) 0 else (raw + idDelta) and 0xFFFF
                }
                if (gid != 0) {
                    result[cp.toChar()] = gid
                }
            }
        }
        return result
    }

    private data class GsubInfo(
        val ligatureNameToGids: Map<String, MutableSet<Int>>,
        val singleSubst: Map<Int, MutableSet<Int>>
    )

    private fun parseGsub(gsub: ByteArray, gidToAscii: Map<Int, Char>): GsubInfo {
        val lookupListOffset = readU16(gsub, 8)
        val lookupCount = readU16(gsub, lookupListOffset)
        val ligatureNameToGids = HashMap<String, MutableSet<Int>>()
        val singleSubst = HashMap<Int, MutableSet<Int>>()

        for (i in 0 until lookupCount) {
            val lookupPos = lookupListOffset + readU16(gsub, lookupListOffset + 2 + i * 2)
            val lookupType = readU16(gsub, lookupPos)
            val subTableCount = readU16(gsub, lookupPos + 4)

            for (s in 0 until subTableCount) {
                val stPos = lookupPos + readU16(gsub, lookupPos + 6 + s * 2)
                val actualType: Int
                val actualPos: Int
                if (lookupType == 7) {
                    actualType = readU16(gsub, stPos + 2)
                    actualPos = stPos + readU32(gsub, stPos + 4).toInt()
                } else {
                    actualType = lookupType
                    actualPos = stPos
                }

                when (actualType) {
                    4 -> parseLigatureSubst(gsub, actualPos, gidToAscii, ligatureNameToGids)
                    1 -> parseSingleSubst(gsub, actualPos, singleSubst)
                }
            }
        }
        return GsubInfo(ligatureNameToGids, singleSubst)
    }

    private fun parseLigatureSubst(
        gsub: ByteArray,
        pos: Int,
        gidToAscii: Map<Int, Char>,
        out: MutableMap<String, MutableSet<Int>>
    ) {
        val format = readU16(gsub, pos)
        if (format != 1) return
        val coveragePos = pos + readU16(gsub, pos + 2)
        val coverage = parseCoverage(gsub, coveragePos)
        val ligSetCount = readU16(gsub, pos + 4)

        val sb = StringBuilder(32)
        for (idx in 0 until ligSetCount) {
            val firstGid = coverage[idx]
            val firstChar = gidToAscii[firstGid] ?: continue
            val setPos = pos + readU16(gsub, pos + 6 + idx * 2)
            val ligCount = readU16(gsub, setPos)

            for (j in 0 until ligCount) {
                val ligPos = setPos + readU16(gsub, setPos + 2 + j * 2)
                val ligGlyph = readU16(gsub, ligPos)
                val compCount = readU16(gsub, ligPos + 2)
                sb.setLength(0)
                sb.append(firstChar)
                var allAscii = true
                for (c in 0 until compCount - 1) {
                    val compGid = readU16(gsub, ligPos + 4 + c * 2)
                    val ch = gidToAscii[compGid]
                    if (ch == null) {
                        allAscii = false
                        break
                    }
                    sb.append(ch)
                }
                if (allAscii) {
                    out.getOrPut(sb.toString()) { HashSet() }.add(ligGlyph)
                }
            }
        }
    }

    private fun parseSingleSubst(
        gsub: ByteArray,
        pos: Int,
        out: MutableMap<Int, MutableSet<Int>>
    ) {
        val format = readU16(gsub, pos)
        val coverage = parseCoverage(gsub, pos + readU16(gsub, pos + 2))
        when (format) {
            1 -> {
                val delta = readS16(gsub, pos + 4)
                for (gid in coverage) {
                    out.getOrPut(gid) { HashSet() }.add((gid + delta) and 0xFFFF)
                }
            }
            2 -> {
                val glyphCount = readU16(gsub, pos + 4)
                for (i in 0 until minOf(glyphCount, coverage.size)) {
                    val subGid = readU16(gsub, pos + 6 + i * 2)
                    out.getOrPut(coverage[i]) { HashSet() }.add(subGid)
                }
            }
        }
    }

    private fun parseCoverage(data: ByteArray, pos: Int): IntArray {
        val format = readU16(data, pos)
        return when (format) {
            1 -> {
                val count = readU16(data, pos + 2)
                IntArray(count) { i -> readU16(data, pos + 4 + i * 2) }
            }
            2 -> {
                val rangeCount = readU16(data, pos + 2)
                val list = ArrayList<Int>()
                for (r in 0 until rangeCount) {
                    val rPos = pos + 4 + r * 6
                    val startGid = readU16(data, rPos)
                    val endGid = readU16(data, rPos + 2)
                    for (gid in startGid..endGid) list.add(gid)
                }
                list.toIntArray()
            }
            else -> IntArray(0)
        }
    }

    private fun readLocaOffsets(loca: ByteArray, numGlyphs: Int, indexToLocFormat: Int): IntArray {
        return IntArray(numGlyphs + 1) { i ->
            if (indexToLocFormat == 0) {
                readU16(loca, i * 2) * 2
            } else {
                readU32(loca, i * 4).toInt()
            }
        }
    }

    private fun readCompositeComponentGids(glyf: ByteArray, start: Int, end: Int): List<Int> {
        val result = ArrayList<Int>()
        var pos = start + 10 // skip glyf header
        while (pos + 4 <= end) {
            val flags = readU16(glyf, pos)
            val compGid = readU16(glyf, pos + 2)
            result.add(compGid)
            pos += 4
            // ARG_1_AND_2_ARE_WORDS (0x0001)
            pos += if ((flags and 0x0001) != 0) 4 else 2
            when {
                (flags and 0x0008) != 0 -> pos += 2 // WE_HAVE_A_SCALE
                (flags and 0x0040) != 0 -> pos += 4 // WE_HAVE_AN_X_AND_Y_SCALE
                (flags and 0x0080) != 0 -> pos += 8 // WE_HAVE_A_TWO_BY_TWO
            }
            if ((flags and 0x0020) == 0) break // MORE_COMPONENTS
        }
        return result
    }

    private fun rebuildGlyfAndLoca(
        glyf: ByteArray,
        oldOffsets: IntArray,
        numGlyphs: Int,
        indexToLocFormat: Int,
        keepGids: Set<Int>
    ): Pair<ByteArray, ByteArray> {
        val glyfOut = ByteArrayOutputStream(glyf.size / 10)
        val newOffsets = IntArray(numGlyphs + 1)

        for (gid in 0 until numGlyphs) {
            newOffsets[gid] = glyfOut.size()
            val start = oldOffsets[gid]
            val end = oldOffsets[gid + 1]
            if (gid in keepGids && end > start) {
                glyfOut.write(glyf, start, end - start)
                val pad = (4 - (glyfOut.size() % 4)) % 4
                for (p in 0 until pad) glyfOut.write(0)
            }
        }
        newOffsets[numGlyphs] = glyfOut.size()

        val locaBuf = ByteBuffer.allocate((numGlyphs + 1) * if (indexToLocFormat == 0) 2 else 4)
            .order(ByteOrder.BIG_ENDIAN)
        for (offset in newOffsets) {
            if (indexToLocFormat == 0) {
                locaBuf.putShort((offset / 2).toShort())
            } else {
                locaBuf.putInt(offset)
            }
        }

        val newGlyf = glyfOut.toByteArray()
        return (if (newGlyf.isEmpty()) ByteArray(4) else newGlyf) to locaBuf.array()
    }

    private fun rebuildGvar(gvar: ByteArray, keepGids: Set<Int>): ByteArray {
        val glyphCount = readU16(gvar, 12)
        val flags = readU16(gvar, 14)
        val dataArrayOffset = readU32(gvar, 16).toInt()
        val isLongOffset = (flags and 1) != 0
        val offsetEntrySize = if (isLongOffset) 4 else 2
        val offsetsStart = 20
        val offsetsEnd = offsetsStart + (glyphCount + 1) * offsetEntrySize

        val oldOffsets = IntArray(glyphCount + 1) { i ->
            if (isLongOffset) {
                readU32(gvar, offsetsStart + i * 4).toInt()
            } else {
                readU16(gvar, offsetsStart + i * 2) * 2
            }
        }

        val dataOut = ByteArrayOutputStream(gvar.size / 10)
        val newOffsets = IntArray(glyphCount + 1)
        for (gid in 0 until glyphCount) {
            newOffsets[gid] = dataOut.size()
            val start = oldOffsets[gid]
            val end = oldOffsets[gid + 1]
            if (gid in keepGids && end > start) {
                dataOut.write(gvar, dataArrayOffset + start, end - start)
                if (!isLongOffset && (dataOut.size() and 1) != 0) {
                    dataOut.write(0)
                }
            }
        }
        newOffsets[glyphCount] = dataOut.size()

        val newData = dataOut.toByteArray()
        val totalSize = dataArrayOffset + newData.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        // Copy 20-byte gvar header verbatim
        out.put(gvar, 0, 20)
        // Write updated glyphVariationDataOffsets
        for (offset in newOffsets) {
            if (isLongOffset) {
                out.putInt(offset)
            } else {
                out.putShort((offset / 2).toShort())
            }
        }
        // Copy sharedTuples / padding between offsets table and dataArrayOffset verbatim
        if (dataArrayOffset > offsetsEnd) {
            out.put(gvar, offsetsEnd, dataArrayOffset - offsetsEnd)
        }
        out.put(newData)
        return out.array()
    }

    private fun packSfnt(sfntVersion: Long, tables: Map<String, ByteArray>): ByteArray {
        val sortedTags = tables.keys.sorted()
        val numTables = sortedTags.size

        // Zero checkSumAdjustment in head before checksumming
        val tableBytes = LinkedHashMap<String, ByteArray>(numTables)
        for (tag in sortedTags) {
            val copy = tables.getValue(tag).copyOf()
            if (tag == "head" && copy.size >= 12) {
                copy[8] = 0; copy[9] = 0; copy[10] = 0; copy[11] = 0
            }
            tableBytes[tag] = copy
        }

        var entrySelector = 0
        var powerOf2 = 1
        while (powerOf2 * 2 <= numTables) {
            powerOf2 *= 2
            entrySelector++
        }
        val searchRange = powerOf2 * 16
        val rangeShift = numTables * 16 - searchRange

        val headerSize = 12 + numTables * 16
        val offsets = HashMap<String, Int>(numTables)
        var cursor = headerSize
        for (tag in sortedTags) {
            offsets[tag] = cursor
            val len = tableBytes.getValue(tag).size
            cursor += (len + 3) and 3.inv()
        }

        val out = ByteBuffer.allocate(cursor).order(ByteOrder.BIG_ENDIAN)
        out.putInt(sfntVersion.toInt())
        out.putShort(numTables.toShort())
        out.putShort(searchRange.toShort())
        out.putShort(entrySelector.toShort())
        out.putShort(rangeShift.toShort())

        for (tag in sortedTags) {
            val bytes = tableBytes.getValue(tag)
            out.put(tag.toByteArray(Charsets.US_ASCII))
            out.putInt(computeTableChecksum(bytes))
            out.putInt(offsets.getValue(tag))
            out.putInt(bytes.size)
        }

        for (tag in sortedTags) {
            val bytes = tableBytes.getValue(tag)
            out.put(bytes)
            val pad = (4 - (bytes.size % 4)) % 4
            for (p in 0 until pad) out.put(0)
        }

        val result = out.array()
        val headOffset = offsets["head"]
        if (headOffset != null) {
            val wholeChecksum = computeTableChecksum(result)
            val adjustment = (0xB1B0AFBAL - (wholeChecksum.toLong() and 0xFFFFFFFFL)).toInt()
            ByteBuffer.wrap(result, headOffset + 8, 4)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(adjustment)
        }
        return result
    }

    private fun computeTableChecksum(data: ByteArray): Int {
        var sum = 0L
        var i = 0
        val fullEnd = data.size and 3.inv()
        while (i < fullEnd) {
            val word = ((data[i].toLong() and 0xFF) shl 24) or
                ((data[i + 1].toLong() and 0xFF) shl 16) or
                ((data[i + 2].toLong() and 0xFF) shl 8) or
                (data[i + 3].toLong() and 0xFF)
            sum = (sum + word) and 0xFFFFFFFFL
            i += 4
        }
        if (i < data.size) {
            var word = 0L
            for (b in 0 until (data.size - i)) {
                word = word or ((data[i + b].toLong() and 0xFF) shl (24 - b * 8))
            }
            sum = (sum + word) and 0xFFFFFFFFL
        }
        return sum.toInt()
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readS16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt()) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
}

@CacheableTask
abstract class SubsetMaterialSymbolsTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceFont: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val kotlinSources: ConfigurableFileCollection

    @get:Input
    abstract val extraIcons: SetProperty<String>

    @get:OutputDirectory
    abstract val outputResDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val inputFontFile = sourceFont.get().asFile
        val inputBytes = inputFontFile.readBytes()
        val candidates = MaterialSymbolsSubsetter.collectCandidateIconNames(
            sourceFiles = kotlinSources.files,
            extraIcons = extraIcons.get()
        )
        val (subsetBytes, report) = MaterialSymbolsSubsetter.subsetFont(inputBytes, candidates)

        val outFontDir = outputResDir.get().asFile.resolve("font")
        outFontDir.mkdirs()
        val outFontFile = outFontDir.resolve(inputFontFile.name)
        outFontFile.writeBytes(subsetBytes)

        val savedMb = (report.inputBytes - report.outputBytes) / (1024.0 * 1024.0)
        val pct = (1.0 - report.outputBytes.toDouble() / report.inputBytes.toDouble()) * 100.0
        logger.lifecycle(
            "Subset Material Symbols: ${report.matchedIcons}/${report.totalLigatures} icons " +
                "(${report.keptGlyphs}/${report.totalGlyphs} glyphs), " +
                "${report.inputBytes / 1024} KB -> ${report.outputBytes / 1024} KB " +
                "(-%.1f%%, saved %.2f MB)".format(pct, savedMb)
        )
    }
}
