package com.example.file

import java.io.File
import com.example.diff.DiffItem
import com.example.diff.DiffType

class ArscBuffer(private val bytes: ByteArray, var offset: Int = 0) {
    fun readUShort(off: Int): Int {
        val b1 = bytes[offset + off].toInt() and 0xFF
        val b2 = bytes[offset + off + 1].toInt() and 0xFF
        return b1 or (b2 shl 8)
    }

    fun readInt(off: Int): Int {
        val b1 = bytes[offset + off].toInt() and 0xFF
        val b2 = bytes[offset + off + 1].toInt() and 0xFF
        val b3 = bytes[offset + off + 2].toInt() and 0xFF
        val b4 = bytes[offset + off + 3].toInt() and 0xFF
        return b1 or (b2 shl 8) or (b3 shl 16) or (b4 shl 24)
    }

    fun readByte(off: Int): Byte {
        return bytes[offset + off]
    }
}

class StringPool(val bytes: ByteArray, val chunkOffset: Int) {
    val stringCount: Int
    val flags: Int
    val stringsStart: Int
    val isUtf8: Boolean
    val offsets: IntArray

    init {
        val buffer = ArscBuffer(bytes, chunkOffset)
        val headerSize = buffer.readUShort(2)
        stringCount = buffer.readInt(8)
        flags = buffer.readInt(16)
        stringsStart = buffer.readInt(20)
        isUtf8 = (flags and (1 shl 8)) != 0

        offsets = IntArray(stringCount)
        for (i in 0 until stringCount) {
            offsets[i] = buffer.readInt(headerSize + i * 4)
        }
    }

    fun getString(index: Int): String {
        if (index < 0 || index >= stringCount) return ""
        val offset = chunkOffset + stringsStart + offsets[index]
        if (offset < 0 || offset >= bytes.size) return ""

        return try {
            if (isUtf8) {
                var p = offset
                // 1st length: UTF-16 length (1 or 2 bytes), 2nd length: UTF-8 byte length (1 or 2 bytes)
                var l1 = bytes[p++].toInt() and 0xFF
                if (l1 and 0x80 != 0) p++
                var byteLen = bytes[p++].toInt() and 0xFF
                if (byteLen and 0x80 != 0) {
                    byteLen = ((byteLen and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
                }
                if (byteLen >= 0 && p + byteLen <= bytes.size) String(bytes, p, byteLen, Charsets.UTF_8) else ""
            } else {
                var p = offset
                var len = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
                p += 2
                if (len and 0x8000 != 0) {
                    val low = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
                    len = ((len and 0x7FFF) shl 16) or low
                    p += 2
                }
                val charBytes = len * 2
                if (charBytes >= 0 && p + charBytes <= bytes.size) String(bytes, p, charBytes, Charsets.UTF_16LE) else ""
            }
        } catch (e: Exception) {
            ""
        }
    }
}

data class ArscResourceEntry(
    val typeName: String,
    val resName: String,
    val config: String,
    val valueStr: String
) {
    val key: String get() = "$typeName/$resName ($config)"
    override fun toString(): String = "$typeName/$resName = $valueStr"
}

object ArscParser {

    private const val MAX_ENTRIES = 1_000_000

    private class RawEntry(
        val id: Int,
        val typeName: String,
        val resName: String,
        val config: String,
        val isComplex: Boolean,
        val dataType: Int,
        val data: Int,
        val parent: Int,
        val items: List<IntArray>?
    )

    fun parseToTextRepresentation(file: File): String {
        if (!file.exists() || file.isDirectory) return "File not found."
        return try {
            val entries = parseResourceEntries(file)
            if (entries.isEmpty()) {
                "No resources found in resources.arsc."
            } else {
                entries.sortedBy { it.key }.joinToString("\n") { "${it.key} = ${it.valueStr}" }
            }
        } catch (e: Exception) {
            "Error parsing resources.arsc: ${e.message}"
        }
    }

    fun parseResourceEntries(file: File): List<ArscResourceEntry> {
        if (!file.exists() || file.isDirectory) return emptyList()
        return try {
            parseResourceEntries(file.readBytes())
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Resource id (0x7fXXXXXX) -> "type/name" for every entry of the table. */
    fun buildIdNameMap(bytes: ByteArray): Map<Int, String> {
        val ids = HashMap<Int, String>()
        parseTable(bytes, ArrayList(), ids)
        return ids
    }

    fun parseResourceEntries(bytes: ByteArray): List<ArscResourceEntry> {
        val raw = ArrayList<RawEntry>()
        val ids = HashMap<Int, String>()
        val pool = parseTable(bytes, raw, ids)
        return raw.map { r ->
            val value = if (r.isComplex) formatBag(r, pool, ids) else formatValue(r.dataType, r.data, pool, ids)
            ArscResourceEntry(r.typeName, r.resName, r.config, value)
        }
    }

    private fun parseTable(bytes: ByteArray, raw: MutableList<RawEntry>, ids: MutableMap<Int, String>): StringPool? {
        if (bytes.size < 12) return null
        var globalStringPool: StringPool? = null
        try {
            val buffer = ArscBuffer(bytes, 0)
            if (buffer.readUShort(0) != 0x0002) return null // RES_TABLE_TYPE
            val headerSize = buffer.readUShort(2)
            val totalSize = buffer.readInt(4)

            var offset = headerSize
            while (offset + 8 <= bytes.size && offset < totalSize) {
                val chunk = ArscBuffer(bytes, offset)
                val cType = chunk.readUShort(0)
                val cSize = chunk.readInt(4)
                if (cSize <= 0 || offset + cSize > bytes.size) break
                when (cType) {
                    0x0001 -> if (globalStringPool == null) globalStringPool = StringPool(bytes, offset)
                    0x0200 -> parsePackage(bytes, offset, raw, ids)
                }
                offset += cSize
            }
        } catch (e: Exception) {
            // keep what was parsed so far
        }
        return globalStringPool
    }

    private fun parsePackage(bytes: ByteArray, packageOffset: Int, out: MutableList<RawEntry>, ids: MutableMap<Int, String>) {
        val pkg = ArscBuffer(bytes, packageOffset)
        val pkgId = pkg.readInt(8)
        val pkgHeaderSize = pkg.readUShort(2)
        val packageSize = pkg.readInt(4)
        val typeStringPool = StringPool(bytes, packageOffset + pkg.readInt(268))
        val keyStringPool = StringPool(bytes, packageOffset + pkg.readInt(276))

        var offset = packageOffset + pkgHeaderSize
        val endOffset = minOf(packageOffset + packageSize, bytes.size)

        while (offset + 8 <= endOffset) {
            val chunk = ArscBuffer(bytes, offset)
            val cType = chunk.readUShort(0)
            val cHeaderSize = chunk.readUShort(2)
            val cSize = chunk.readInt(4)
            if (cSize <= 0 || offset + cSize > bytes.size) break

            if (cType == 0x0201) { // RES_TABLE_TYPE_TYPE
                try {
                    parseTypeChunk(bytes, offset, cHeaderSize, pkgId, typeStringPool, keyStringPool, out, ids)
                } catch (e: Exception) {
                    // skip a damaged type chunk, continue with the next one
                }
            }
            offset += cSize
        }
    }

    private fun parseTypeChunk(
        bytes: ByteArray,
        offset: Int,
        cHeaderSize: Int,
        pkgId: Int,
        typeStringPool: StringPool,
        keyStringPool: StringPool,
        out: MutableList<RawEntry>,
        ids: MutableMap<Int, String>
    ) {
        val chunk = ArscBuffer(bytes, offset)
        val chunkSize = chunk.readInt(4)
        val typeId = chunk.readByte(8).toInt() and 0xFF
        val flags = chunk.readByte(9).toInt() and 0xFF
        val entryCount = chunk.readInt(12)
        val entriesStart = chunk.readInt(16)
        if (entryCount < 0 || entryCount > 0x10000) return

        val typeName = typeStringPool.getString(typeId - 1)
        val config = parseConfigString(bytes, offset)
        val sparse = (flags and 0x01) != 0
        val offset16 = (flags and 0x02) != 0
        val tableStart = offset + cHeaderSize

        for (i in 0 until entryCount) {
            if (out.size >= MAX_ENTRIES) return
            val entryIndex: Int
            val entryOffsetInChunk: Long
            if (sparse) {
                val pos = tableStart + i * 4
                if (pos + 4 > bytes.size) return
                val v = ArscBuffer(bytes, pos)
                entryIndex = v.readUShort(0)
                entryOffsetInChunk = v.readUShort(2).toLong() * 4L
            } else if (offset16) {
                val pos = tableStart + i * 2
                if (pos + 2 > bytes.size) return
                val v = ArscBuffer(bytes, pos).readUShort(0)
                if (v == 0xFFFF) continue
                entryIndex = i
                entryOffsetInChunk = v.toLong() * 4L
            } else {
                val pos = tableStart + i * 4
                if (pos + 4 > bytes.size) return
                val v = ArscBuffer(bytes, pos).readInt(0)
                if (v == -1) continue // NO_ENTRY
                entryIndex = i
                entryOffsetInChunk = v.toLong() and 0xFFFFFFFFL
            }

            val entryPos = offset.toLong() + entriesStart + entryOffsetInChunk
            if (entryPos + 8 > bytes.size || entryPos + 8 > offset.toLong() + chunkSize) continue
            val ePos = entryPos.toInt()
            try {
                val e = ArscBuffer(bytes, ePos)
                val eSize = e.readUShort(0)
                val eFlags = e.readUShort(2)
                val keyIdx = e.readInt(4)
                val resName = keyStringPool.getString(keyIdx)
                if (resName.isEmpty()) continue

                val id = (pkgId shl 24) or (typeId shl 16) or entryIndex
                ids[id] = "$typeName/$resName"

                if ((eFlags and 0x0001) != 0) { // FLAG_COMPLEX: ResTable_map_entry
                    val parent = e.readInt(8)
                    val count = e.readInt(12)
                    val items = ArrayList<IntArray>()
                    if (count in 0..4096) {
                        var p = ePos + eSize
                        for (k in 0 until count) {
                            if (p + 12 > bytes.size) break
                            val m = ArscBuffer(bytes, p)
                            items.add(intArrayOf(m.readInt(0), m.readByte(7).toInt() and 0xFF, m.readInt(8)))
                            p += 12
                        }
                    }
                    out.add(RawEntry(id, typeName, resName, config, true, 0, 0, parent, items))
                } else {
                    val vPos = ePos + eSize
                    if (vPos + 8 > bytes.size) continue
                    val v = ArscBuffer(bytes, vPos)
                    out.add(RawEntry(id, typeName, resName, config, false, v.readByte(3).toInt() and 0xFF, v.readInt(4), 0, null))
                }
            } catch (ex: Exception) {
                // skip damaged entry
            }
        }
    }

    // ---- value formatting (aapt style) -------------------------------------------------------

    private fun hex8(v: Int) = "0x" + Integer.toHexString(v).padStart(8, '0')

    private fun refName(id: Int, prefix: String, ids: Map<Int, String>): String {
        if (id == 0) return "@null"
        val n = ids[id]
        return if (n != null) "$prefix$n" else "$prefix${hex8(id)}"
    }

    private fun trimFloat(f: Float): String {
        val s = f.toString()
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }

    private fun formatValue(dataType: Int, data: Int, pool: StringPool?, ids: Map<Int, String>): String {
        return when (dataType) {
            0x00 -> if (data == 1) "@empty" else "@null"
            0x01 -> refName(data, "@", ids)
            0x02 -> refName(data, "?", ids)
            0x03 -> {
                val s = pool?.getString(data) ?: "string_idx_$data"
                s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
            }
            0x04 -> trimFloat(java.lang.Float.intBitsToFloat(data))
            0x05 -> { // dimension
                val mult = when ((data shr 4) and 0x3) {
                    0 -> 0.00390625f
                    1 -> 3.051758E-005f
                    2 -> 1.192093E-007f
                    else -> 4.656613E-010f
                }
                val v = (data and 0xFFFFFF00.toInt()).toFloat() * mult
                val unit = when (data and 0xF) {
                    0 -> "px"; 1 -> "dp"; 2 -> "sp"; 3 -> "pt"; 4 -> "in"; 5 -> "mm"
                    else -> "?"
                }
                trimFloat(v) + unit
            }
            0x06 -> { // fraction
                val mult = when ((data shr 4) and 0x3) {
                    0 -> 0.00390625f
                    1 -> 3.051758E-005f
                    2 -> 1.192093E-007f
                    else -> 4.656613E-010f
                }
                val v = (data and 0xFFFFFF00.toInt()).toFloat() * mult * 100f
                trimFloat(v) + if ((data and 0xF) == 1) "%p" else "%"
            }
            0x10 -> data.toString()
            0x11 -> "0x" + Integer.toHexString(data)
            0x12 -> if (data != 0) "true" else "false"
            0x1C, 0x1D, 0x1E, 0x1F -> "#" + Integer.toHexString(data).padStart(8, '0')
            else -> "type=0x${Integer.toHexString(dataType)} data=0x${Integer.toHexString(data)}"
        }
    }

    private fun formatBag(r: RawEntry, pool: StringPool?, ids: Map<Int, String>): String {
        val sb = StringBuilder()
        sb.append("{")
        var first = true
        if (r.parent != 0) {
            sb.append("parent=").append(refName(r.parent, "@", ids))
            first = false
        }
        for (item in r.items ?: emptyList()) {
            if (!first) sb.append("; ")
            first = false
            val nameId = item[0]
            sb.append(ids[nameId] ?: hex8(nameId)).append('=').append(formatValue(item[1], item[2], pool, ids))
        }
        sb.append("}")
        return sb.toString()
    }

    // ---- configuration qualifiers ------------------------------------------------------------

    private fun unpackLangOrRegion(b0: Int, b1: Int, base: Int): String {
        if (b0 and 0x80 != 0) {
            val c0 = base + (b1 and 0x1F)
            val c1 = base + ((b0 and 0x03) shl 3) + ((b1 and 0xE0) shr 5)
            val c2 = base + ((b0 and 0x7C) shr 2)
            return "${c0.toChar()}${c1.toChar()}${c2.toChar()}"
        }
        if (b0 == 0 && b1 == 0) return ""
        if (b0 !in 32..126 || b1 !in 32..126) return ""
        return "${b0.toChar()}${b1.toChar()}"
    }

    private fun asciiOrEmpty(bytes: ByteArray, pos: Int, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until len) {
            val c = bytes[pos + i].toInt() and 0xFF
            if (c == 0) break
            if (c in 32..126) sb.append(c.toChar())
        }
        return sb.toString()
    }

    /** ResTable_config starts 20 bytes into the type chunk; only fields inside its `size` are valid. */
    private fun parseConfigString(bytes: ByteArray, chunkOffset: Int): String {
        try {
            val base = chunkOffset + 20
            if (base + 4 > bytes.size) return "default"
            val cfgSize = ArscBuffer(bytes, base).readInt(0)
            if (cfgSize < 28) return "default"
            val b = ArscBuffer(bytes, base)
            fun has(rel: Int, len: Int) = rel + len <= cfgSize && base + rel + len <= bytes.size
            fun u8(rel: Int) = if (has(rel, 1)) b.readByte(rel).toInt() and 0xFF else 0
            fun u16(rel: Int) = if (has(rel, 2)) b.readUShort(rel) else 0

            val parts = ArrayList<String>()
            val mcc = u16(4)
            val mnc = u16(6)
            if (mcc != 0) parts.add("mcc$mcc")
            if (mnc != 0) parts.add("mnc" + (if (mnc == 0xFFFF) "00" else mnc.toString()))

            val lang = unpackLangOrRegion(u8(8), u8(9), 'a'.code)
            val region = unpackLangOrRegion(u8(10), u8(11), '0'.code)
            val script = if (has(36, 4)) asciiOrEmpty(bytes, base + 36, 4) else ""
            val variant = if (has(40, 8)) asciiOrEmpty(bytes, base + 40, 8) else ""
            if (script.isNotEmpty() || variant.isNotEmpty()) {
                val sb = StringBuilder("b+").append(lang)
                if (script.isNotEmpty()) sb.append('+').append(script)
                if (region.isNotEmpty()) sb.append('+').append(region)
                if (variant.isNotEmpty()) sb.append('+').append(variant)
                parts.add(sb.toString())
            } else if (lang.isNotEmpty()) {
                parts.add(if (region.isNotEmpty()) "$lang-r$region" else lang)
            } else if (region.isNotEmpty()) {
                parts.add("r$region")
            }

            val screenLayout = u8(28)
            when ((screenLayout shr 6) and 0x3) { 1 -> parts.add("ldltr"); 2 -> parts.add("ldrtl") }
            val sw = u16(30)
            if (sw != 0) parts.add("sw${sw}dp")
            val wdp = u16(32)
            if (wdp != 0) parts.add("w${wdp}dp")
            val hdp = u16(34)
            if (hdp != 0) parts.add("h${hdp}dp")
            when (screenLayout and 0xF) { 1 -> parts.add("small"); 2 -> parts.add("normal"); 3 -> parts.add("large"); 4 -> parts.add("xlarge") }
            when ((screenLayout shr 4) and 0x3) { 1 -> parts.add("notlong"); 2 -> parts.add("long") }
            when (u8(48) and 0x3) { 1 -> parts.add("notround"); 2 -> parts.add("round") }
            val colorMode = u8(49)
            when (colorMode and 0x3) { 1 -> parts.add("nowidecg"); 2 -> parts.add("widecg") }
            when ((colorMode shr 2) and 0x3) { 1 -> parts.add("lowdr"); 2 -> parts.add("highdr") }
            when (u8(12)) { 1 -> parts.add("port"); 2 -> parts.add("land"); 3 -> parts.add("square") }
            val uiMode = u8(29)
            when (uiMode and 0xF) {
                2 -> parts.add("desk"); 3 -> parts.add("car"); 4 -> parts.add("television")
                5 -> parts.add("appliance"); 6 -> parts.add("watch"); 7 -> parts.add("vrheadset")
            }
            when ((uiMode shr 4) and 0x3) { 1 -> parts.add("notnight"); 2 -> parts.add("night") }
            val density = u16(14)
            if (density != 0) {
                parts.add(
                    when (density) {
                        120 -> "ldpi"; 160 -> "mdpi"; 213 -> "tvdpi"; 240 -> "hdpi"; 320 -> "xhdpi"
                        480 -> "xxhdpi"; 640 -> "xxxhdpi"; 0xFFFE -> "nodpi"; 0xFFFF -> "anydpi"
                        else -> "${density}dpi"
                    }
                )
            }
            when (u8(13)) { 1 -> parts.add("notouch"); 2 -> parts.add("stylus"); 3 -> parts.add("finger") }
            val inputFlags = u8(18)
            when (inputFlags and 0x3) { 1 -> parts.add("keysexposed"); 2 -> parts.add("keyshidden"); 3 -> parts.add("keyssoft") }
            when (u8(16)) { 1 -> parts.add("nokeys"); 2 -> parts.add("qwerty"); 3 -> parts.add("12key") }
            when ((inputFlags shr 2) and 0x3) { 1 -> parts.add("navexposed"); 2 -> parts.add("navhidden") }
            when (u8(17)) { 1 -> parts.add("nonav"); 2 -> parts.add("dpad"); 3 -> parts.add("trackball"); 4 -> parts.add("wheel") }
            val sw0 = u16(20)
            val sh0 = u16(22)
            if (sw0 != 0 || sh0 != 0) parts.add("${maxOf(sw0, sh0)}x${minOf(sw0, sh0)}")
            val sdk = u16(24)
            if (sdk != 0) parts.add("v$sdk")

            return if (parts.isEmpty()) "default" else parts.joinToString("-")
        } catch (e: Exception) {
            return "default"
        }
    }

    fun compareArscFiles(srcFile: File, modFile: File): List<DiffItem<String>> {
        val srcBytes = if (srcFile.exists()) srcFile.readBytes() else ByteArray(0)
        val modBytes = if (modFile.exists()) modFile.readBytes() else ByteArray(0)
        return compareArscBytes(srcBytes, modBytes)
    }

    /** key -> value; identical keys (same type/name/config) get a #n suffix instead of overwriting each other. */
    private fun toKeyedMap(entries: List<ArscResourceEntry>): Map<String, String> {
        val map = LinkedHashMap<String, String>(entries.size * 2)
        val seen = HashMap<String, Int>()
        for (e in entries) {
            val n = (seen[e.key] ?: 0) + 1
            seen[e.key] = n
            map[if (n == 1) e.key else "${e.key}#$n"] = e.valueStr
        }
        return map
    }

    fun compareArscBytes(srcBytes: ByteArray, modBytes: ByteArray): List<DiffItem<String>> {
        val stockEntries = if (srcBytes.isNotEmpty()) parseResourceEntries(srcBytes) else emptyList()
        val modifiedEntries = if (modBytes.isNotEmpty()) parseResourceEntries(modBytes) else emptyList()
        
        // Build a name -> value map for each file, mapping resource key to its string value
        val stockMap = toKeyedMap(stockEntries)
        val modifiedMap = toKeyedMap(modifiedEntries)
        
        // Diff by key (resource name), not by line/index position
        val allKeys = (stockMap.keys + modifiedMap.keys).sorted()
        val diffList = mutableListOf<DiffItem<String>>()
        
        var originalLineCounter = 0
        var revisedLineCounter = 0
        
        // Header
        diffList.add(DiffItem(
            type = DiffType.EQUAL,
            value = "=================================================================",
            originalIndex = originalLineCounter++,
            revisedIndex = revisedLineCounter++
        ))
        diffList.add(DiffItem(
            type = DiffType.EQUAL,
            value = "  RESOURCES.ARSC SPECIALIZED COMPARISON REPORT  ",
            originalIndex = originalLineCounter++,
            revisedIndex = revisedLineCounter++
        ))
        diffList.add(DiffItem(
            type = DiffType.EQUAL,
            value = "  (Diffed by resource name key, ignoring line/index position)  ",
            originalIndex = originalLineCounter++,
            revisedIndex = revisedLineCounter++
        ))
        diffList.add(DiffItem(
            type = DiffType.EQUAL,
            value = "=================================================================",
            originalIndex = originalLineCounter++,
            revisedIndex = revisedLineCounter++
        ))
        
        var changeCount = 0
        for (key in allKeys) {
            val stockValue = stockMap[key]
            val modifiedValue = modifiedMap[key]
            
            if (stockValue != null && modifiedValue == null) {
                // Deleted
                diffList.add(DiffItem(
                    type = DiffType.DELETE,
                    value = "$key = $stockValue",
                    originalIndex = originalLineCounter++,
                    revisedIndex = null
                ))
                changeCount++
            } else if (stockValue == null && modifiedValue != null) {
                // Added
                diffList.add(DiffItem(
                    type = DiffType.INSERT,
                    value = "$key = $modifiedValue",
                    originalIndex = null,
                    revisedIndex = revisedLineCounter++
                ))
                changeCount++
            } else if (stockValue != null && modifiedValue != null && stockValue != modifiedValue) {
                // Modified
                val origIdx = originalLineCounter++
                val revIdx = revisedLineCounter++
                diffList.add(DiffItem(
                    type = DiffType.MODIFIED,
                    value = "$key = $stockValue",
                    originalIndex = origIdx,
                    revisedIndex = null
                ))
                diffList.add(DiffItem(
                    type = DiffType.MODIFIED,
                    value = "$key = $modifiedValue",
                    originalIndex = null,
                    revisedIndex = revIdx
                ))
                changeCount++
            }
        }
        
        if (changeCount == 0) {
            diffList.add(DiffItem(
                type = DiffType.EQUAL,
                value = "  No modified, added, or deleted resource values detected.  ",
                originalIndex = originalLineCounter++,
                revisedIndex = revisedLineCounter++
            ))
        } else {
            diffList.add(DiffItem(
                type = DiffType.EQUAL,
                value = "-----------------------------------------------------------------",
                originalIndex = originalLineCounter++,
                revisedIndex = revisedLineCounter++
            ))
            diffList.add(DiffItem(
                type = DiffType.EQUAL,
                value = "  Total string/value modifications found: $changeCount  ",
                originalIndex = originalLineCounter++,
                revisedIndex = revisedLineCounter++
            ))
        }
        
        return diffList
    }
}
