package com.henen.dict

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

data class DictEntryRef(
    val word: String,
    val dictName: String,
    val format: String,
    val sourceUri: Uri,
    val recordStart: Long,
    val recordLength: Int,
    val charsetName: String,
    val inlineHtml: String? = null
)

data class DictSource(
    val uri: Uri,
    val name: String,
    val format: String,
    var enabled: Boolean = true,
    var entryCount: Int = 0,
    val entries: MutableList<DictEntryRef> = mutableListOf(),
    val warnings: MutableList<String> = mutableListOf(),
    val recordBlocksMeta: MutableList<RecordBlockMeta> = mutableListOf()
)

data class RecordBlockMeta(
    val fileOffset: Long,
    val compSize: Long,
    val decompSize: Long,
    val streamStart: Long,
    val streamEnd: Long
)

private class DictIndexDb(context: Context) :
    SQLiteOpenHelper(context, "henendict_index.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dict_sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                format TEXT NOT NULL,
                uri TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                entry_count INTEGER NOT NULL DEFAULT 0,
                warnings TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dict_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dict_name TEXT NOT NULL,
                format TEXT NOT NULL,
                word TEXT NOT NULL,
                word_lower TEXT NOT NULL,
                source_uri TEXT NOT NULL,
                record_start INTEGER NOT NULL DEFAULT 0,
                record_length INTEGER NOT NULL DEFAULT 0,
                charset_name TEXT NOT NULL DEFAULT 'UTF-8',
                inline_html TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_word_lower ON dict_entries(word_lower)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_dict_name ON dict_entries(dict_name)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS dict_entries")
        db.execSQL("DROP TABLE IF EXISTS dict_sources")
        onCreate(db)
    }

    fun clearAll() {
        writableDatabase.execSQL("DELETE FROM dict_entries")
        writableDatabase.execSQL("DELETE FROM dict_sources")
    }

    fun insertSourceAndEntries(source: DictSource) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val warnStr = source.warnings.joinToString("\n")
            val insSrc = db.compileStatement(
                "INSERT INTO dict_sources(name, format, uri, enabled, entry_count, warnings) VALUES(?, ?, ?, ?, ?, ?)"
            )
            insSrc.bindString(1, source.name)
            insSrc.bindString(2, source.format)
            insSrc.bindString(3, source.uri.toString())
            insSrc.bindLong(4, if (source.enabled) 1L else 0L)
            insSrc.bindLong(5, source.entries.size.toLong())
            insSrc.bindString(6, warnStr)
            insSrc.executeInsert()
            insSrc.close()

            if (source.entries.isNotEmpty()) {
                val insEntry = db.compileStatement(
                    """
                    INSERT INTO dict_entries(
                        dict_name, format, word, word_lower, source_uri,
                        record_start, record_length, charset_name, inline_html
                    ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                )
                for (e in source.entries) {
                    insEntry.clearBindings()
                    insEntry.bindString(1, e.dictName)
                    insEntry.bindString(2, e.format)
                    insEntry.bindString(3, e.word)
                    insEntry.bindString(4, e.word.lowercase(Locale.ROOT))
                    insEntry.bindString(5, e.sourceUri.toString())
                    insEntry.bindLong(6, e.recordStart)
                    insEntry.bindLong(7, e.recordLength.toLong())
                    insEntry.bindString(8, e.charsetName)
                    if (e.inlineHtml != null) {
                        insEntry.bindString(9, e.inlineHtml)
                    } else {
                        insEntry.bindNull(9)
                    }
                    insEntry.executeInsert()
                }
                insEntry.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateSourceEnabled(dictName: String, enabled: Boolean) {
        val stmt = writableDatabase.compileStatement(
            "UPDATE dict_sources SET enabled = ? WHERE name = ?"
        )
        stmt.bindLong(1, if (enabled) 1L else 0L)
        stmt.bindString(2, dictName)
        stmt.executeUpdateDelete()
        stmt.close()
    }

    fun loadSavedSources(): List<DictSource> {
        val list = mutableListOf<DictSource>()
        readableDatabase.rawQuery(
            "SELECT name, format, uri, enabled, entry_count, warnings FROM dict_sources ORDER BY id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)
                val fmt = c.getString(1)
                val uri = Uri.parse(c.getString(2))
                val enabled = c.getInt(3) != 0
                val count = c.getInt(4)
                val warns = c.getString(5)
                    .split("\n")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toMutableList()
                list.add(
                    DictSource(
                        uri = uri,
                        name = name,
                        format = fmt,
                        enabled = enabled,
                        entryCount = count,
                        warnings = warns
                    )
                )
            }
        }
        return list
    }

    fun totalActiveEntries(): Int {
        readableDatabase.rawQuery(
            """
            SELECT COUNT(*) FROM dict_entries e
            INNER JOIN dict_sources s ON e.dict_name = s.name
            WHERE s.enabled = 1
            """.trimIndent(),
            null
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun searchEntries(query: String, dictFilter: String?, limit: Int = 120): List<DictEntryRef> {
        val q = query.trim().lowercase(Locale.ROOT)
        val results = mutableListOf<DictEntryRef>()
        val db = readableDatabase

        val dictClause = if (!dictFilter.isNullOrBlank()) " AND e.dict_name = ?" else ""
        val baseWhere = " FROM dict_entries e INNER JOIN dict_sources s ON e.dict_name = s.name WHERE s.enabled = 1$dictClause"

        fun addRows(sql: String, args: Array<String>) {
            if (results.size >= limit) return
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext() && results.size < limit) {
                    results.add(
                        DictEntryRef(
                            word = c.getString(0),
                            dictName = c.getString(1),
                            format = c.getString(2),
                            sourceUri = Uri.parse(c.getString(3)),
                            recordStart = c.getLong(4),
                            recordLength = c.getInt(5),
                            charsetName = c.getString(6),
                            inlineHtml = if (c.isNull(7)) null else c.getString(7)
                        )
                    )
                }
            }
        }

        val cols = "SELECT e.word, e.dict_name, e.format, e.source_uri, e.record_start, e.record_length, e.charset_name, e.inline_html"

        if (q.isEmpty()) {
            val args = if (!dictFilter.isNullOrBlank()) arrayOf(dictFilter) else emptyArray()
            addRows("$cols$baseWhere ORDER BY e.id ASC LIMIT ?", args + limit.toString())
            return results
        }

        val exactArgs = if (!dictFilter.isNullOrBlank()) arrayOf(q, dictFilter) else arrayOf(q)
        addRows("$cols$baseWhere AND e.word_lower = ? LIMIT 30", exactArgs)

        val prefixArgs = if (!dictFilter.isNullOrBlank()) arrayOf("$q%", q, dictFilter) else arrayOf("$q%", q)
        addRows("$cols$baseWhere AND e.word_lower LIKE ? AND e.word_lower != ? LIMIT 60", prefixArgs)

        val containsArgs = if (!dictFilter.isNullOrBlank()) arrayOf("%$q%", "$q%", dictFilter) else arrayOf("%$q%", "$q%")
        addRows("$cols$baseWhere AND e.word_lower LIKE ? AND e.word_lower NOT LIKE ? LIMIT 50", containsArgs)

        return results
    }
}

class DictionaryEngine(private val context: Context) {

    private val dbHelper by lazy { DictIndexDb(context) }

    fun getSavedSources(): List<DictSource> = dbHelper.loadSavedSources()

    fun getTotalActiveEntries(): Int = dbHelper.totalActiveEntries()

    fun searchEntries(query: String, dictFilter: String?, limit: Int = 120): List<DictEntryRef> =
        dbHelper.searchEntries(query, dictFilter, limit)

    fun setDictionaryEnabled(dictName: String, enabled: Boolean) {
        dbHelper.updateSourceEnabled(dictName, enabled)
    }

    fun scanAndIndex(
        rootDoc: DocumentFile,
        onProgress: (String) -> Unit
    ): Triple<List<DictSource>, List<String>, Map<String, Uri>> {
        val allFiles = mutableListOf<DocumentFile>()
        collectFiles(rootDoc, allFiles)

        val cssList = mutableListOf<String>()
        val mediaMap = linkedMapOf<String, Uri>()

        for (f in allFiles) {
            val fname = f.name ?: continue
            val lower = fname.lowercase(Locale.ROOT)
            when {
                lower.endsWith(".css") -> {
                    readTextFile(f.uri)?.let { if (it.isNotBlank()) cssList.add(it) }
                }
                lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                    lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".mp3") ||
                    lower.endsWith(".ogg") || lower.endsWith(".wav") -> {
                    mediaMap[lower] = f.uri
                    mediaMap["/$lower"] = f.uri
                }
            }
        }

        dbHelper.clearAll()

        val sources = mutableListOf<DictSource>()
        val supportedExts = setOf("mdx", "dsl", "dz", "ifo", "json", "tsv", "csv", "txt", "html", "htm")

        for (file in allFiles) {
            val fileName = file.name ?: continue
            val lower = fileName.lowercase(Locale.ROOT)
            val ext = when {
                lower.endsWith(".dsl.dz") -> "dsl.dz"
                lower.endsWith(".dict.dz") -> "dict.dz"
                else -> fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            }
            if (ext !in supportedExts) continue

            val title = fileName
                .removeSuffix(".dsl.dz")
                .removeSuffix(".dict.dz")
                .substringBeforeLast('.')

            onProgress("Indexing $title ($ext)...")
            val warnings = mutableListOf<String>()
            val blocksMeta = mutableListOf<RecordBlockMeta>()
            val refs = runCatching {
                parseSource(file, title, ext, allFiles, warnings, blocksMeta)
            }.getOrElse { err ->
                warnings.add("$title: ${err.message ?: "unexpected parse error"}")
                emptyList()
            }

            val src = DictSource(
                uri = file.uri,
                name = title,
                format = ext.uppercase(Locale.ROOT),
                enabled = true,
                entryCount = refs.size,
                entries = refs.toMutableList(),
                warnings = warnings,
                recordBlocksMeta = blocksMeta
            )
            dbHelper.insertSourceAndEntries(src)
            src.entries.clear()
            sources.add(src)
        }

        return Triple(sources, cssList, mediaMap)
    }

    fun loadDefinitionHtml(entry: DictEntryRef, mediaMap: Map<String, Uri>): String {
        if (entry.inlineHtml != null) {
            return resolveMediaLinks(entry.inlineHtml, mediaMap)
        }

        return try {
            context.contentResolver.openFileDescriptor(entry.sourceUri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    when (entry.format) {
                        "MDX" -> readMdxDefinition(fis, entry, mediaMap)
                        "DSL", "DSL.DZ", "IFO" -> readByteRangeText(
                            fis, entry.recordStart, entry.recordLength, entry.charsetName
                        )
                        else -> "<p>${escapeHtml(entry.word)}</p>"
                    }
                }
            } ?: "<p>Unable to open dictionary file.</p>"
        } catch (e: Exception) {
            "<p>Error reading definition: ${escapeHtml(e.message ?: "I/O error")}</p>"
        }
    }

    private fun readMdxDefinition(
        fis: FileInputStream,
        entry: DictEntryRef,
        mediaMap: Map<String, Uri>
    ): String {
        if (entry.recordLength <= 0) {
            return "<p><b>${escapeHtml(entry.word)}</b><br>No definition body found in this entry.</p>"
        }
        val channel = fis.channel
        if (entry.recordStart < 0 || entry.recordStart >= channel.size()) {
            return "<p><b>${escapeHtml(entry.word)}</b><br>Offset out of bounds.</p>"
        }
        channel.position(entry.recordStart)
        val buf = ByteBuffer.allocate(entry.recordLength.coerceIn(1, 2_000_000))
        while (buf.hasRemaining()) {
            val read = channel.read(buf)
            if (read <= 0) break
        }
        val raw = buf.array().copyOf(buf.position())
        val charset = runCatching { Charset.forName(entry.charsetName) }.getOrDefault(StandardCharsets.UTF_8)
        val text = String(raw, charset)
            .replace("\u0000", "")
            .trim()
        val formatted = if (text.contains("<") && text.contains(">")) {
            text
        } else {
            "<p>${escapeHtml(text).replace("\n", "<br>")}</p>"
        }
        return resolveMediaLinks(formatted, mediaMap)
    }

    private fun readByteRangeText(
        fis: FileInputStream,
        offset: Long,
        length: Int,
        charsetName: String
    ): String {
        if (length <= 0) return ""
        val channel = fis.channel
        channel.position(offset)
        val buf = ByteBuffer.allocate(length.coerceIn(1, 2_000_000))
        while (buf.hasRemaining()) {
            val r = channel.read(buf)
            if (r <= 0) break
        }
        val charset = runCatching { Charset.forName(charsetName) }.getOrDefault(StandardCharsets.UTF_8)
        return String(buf.array(), 0, buf.position(), charset).trim()
    }

    private fun resolveMediaLinks(html: String, mediaMap: Map<String, Uri>): String {
        if (mediaMap.isEmpty()) return html
        return Regex("""(src|href)=["']([^"']+)["']""", RegexOption.IGNORE_CASE).replace(html) { m ->
            val attr = m.groupValues[1]
            val rawPath = m.groupValues[2].trim()
            val normalized = rawPath.replace("\\", "/").lowercase(Locale.ROOT)
            val matchedUri = mediaMap[normalized]
                ?: mediaMap["/$normalized"]
                ?: mediaMap[normalized.substringAfterLast('/')]
            if (matchedUri != null) {
                """$attr="${matchedUri}""""
            } else {
                m.value
            }
        }
    }

    private fun collectFiles(dir: DocumentFile, out: MutableList<DocumentFile>) {
        val children = runCatching { dir.listFiles() }.getOrElse { emptyArray() }
        for (child in children) {
            if (child.isDirectory) {
                collectFiles(child, out)
            } else if (child.isFile) {
                out.add(child)
            }
        }
    }

    private fun readTextFile(uri: Uri): String? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                readAllBytes(ins).toString(StandardCharsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSource(
        file: DocumentFile,
        title: String,
        ext: String,
        allFiles: List<DocumentFile>,
        warnings: MutableList<String>,
        blocksMeta: MutableList<RecordBlockMeta>
    ): List<DictEntryRef> {
        return try {
            when (ext) {
                "mdx" -> parseMdxIndexed(file, title, warnings, blocksMeta)
                "dsl", "dsl.dz" -> parseDslIndexed(file, title, ext == "dsl.dz", warnings)
                "ifo" -> parseStarDictIndexed(file, title, allFiles, warnings)
                "json" -> parseJsonEntries(file, title, ext.uppercase(Locale.ROOT))
                else -> parseDelimitedEntries(file, title, ext.uppercase(Locale.ROOT))
            }
        } catch (e: Exception) {
            warnings.add("$title: ${e.message ?: "failed to parse"}")
            emptyList()
        }
    }

    private fun parseMdxIndexed(
        file: DocumentFile,
        title: String,
        warnings: MutableList<String>,
        blocksMeta: MutableList<RecordBlockMeta>
    ): List<DictEntryRef> {
        val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(file.uri, "r")
            ?: run {
                warnings.add("$title: cannot open file")
                return emptyList()
            }

        pfd.use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val fileSize = ch.size()
                if (fileSize < 16) {
                    warnings.add("$title: MDX file too small")
                    return emptyList()
                }

                val headerLenBytes = readExact(ch, 0L, 4) ?: return emptyList()
                val headerLen = ByteBuffer.wrap(headerLenBytes).order(ByteOrder.BIG_ENDIAN).int
                if (headerLen <= 0 || 4L + headerLen + 4L > fileSize) {
                    warnings.add("$title: invalid MDX header length")
                    return emptyList()
                }

                val headerXmlBytes = readExact(ch, 4L, headerLen) ?: return emptyList()
                val headerXml = String(headerXmlBytes, StandardCharsets.UTF_16LE).trim('\u0000')
                val charset = detectEncoding(headerXml)
                val encryptedFlag = Regex("""Encrypted\s*=\s*["']?(\d+)["']?""")
                    .find(headerXml)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

                val versionStr = Regex("""GeneratedByEngineVersion\s*=\s*["']?([\d.]+)["']?""")
                    .find(headerXml)?.groupValues?.getOrNull(1) ?: "2.0"
                val isV2 = versionStr.startsWith("2.") || versionStr.startsWith("3.")

                var pos = 4L + headerLen + 4L
                val keyHeaderRaw = readExact(ch, pos, if (isV2) 40 else 16) ?: return emptyList()
                val kb = ByteBuffer.wrap(keyHeaderRaw).order(ByteOrder.BIG_ENDIAN)

                val numKeyBlocks: Long
                val keyIndexDecompLen: Long
                val keyIndexCompLen: Long

                if (isV2) {
                    numKeyBlocks = kb.long
                    kb.long
                    keyIndexDecompLen = kb.long
                    keyIndexCompLen = kb.long
                    kb.long
                    pos += 44
                } else {
                    numKeyBlocks = kb.int.toLong()
                    kb.int
                    keyIndexDecompLen = 0L
                    keyIndexCompLen = kb.int.toLong()
                    kb.int
                    pos += 16
                }

                if (numKeyBlocks <= 0 || numKeyBlocks > 500_000) {
                    warnings.add("$title: invalid key block count ($numKeyBlocks)")
                    return emptyList()
                }

                val blockCompSizes = mutableListOf<Long>()
                val blockDecompSizes = mutableListOf<Long>()
                val isUtf16 = charset == StandardCharsets.UTF_16LE || charset == StandardCharsets.UTF_16BE
                val unit = if (isUtf16) 2 else 1

                if (isV2 && keyIndexCompLen > 0 && keyIndexCompLen < 50_000_000) {
                    var keyIndexRaw = readExact(ch, pos, keyIndexCompLen.toInt())
                    if (keyIndexRaw != null) {
                        pos += keyIndexCompLen
                        if ((encryptedFlag and 2) != 0 && keyIndexRaw.size >= 8) {
                            val checksumBytes = keyIndexRaw.copyOfRange(4, 8)
                            val key = ripemd128(checksumBytes + byteArrayOf(0x95.toByte(), 0x36.toByte(), 0x00, 0x00))
                            val decBody = fastDecrypt(keyIndexRaw.copyOfRange(8, keyIndexRaw.size), key)
                            keyIndexRaw = keyIndexRaw.copyOfRange(0, 8) + decBody
                        }

                        val keyIndexDecomp = decodeMdxBlock(keyIndexRaw, keyIndexDecompLen.toInt().coerceAtMost(16_000_000))
                        if (keyIndexDecomp != null) {
                            var kiPos = 0
                            val kiBuf = ByteBuffer.wrap(keyIndexDecomp).order(ByteOrder.BIG_ENDIAN)
                            for (i in 0 until numKeyBlocks.toInt()) {
                                if (kiPos + 8 > keyIndexDecomp.size) break
                                kiPos += 8
                                if (kiPos + 2 > keyIndexDecomp.size) break
                                val firstLen = ((kiBuf.getShort(kiPos).toInt() and 0xFFFF) * unit).coerceAtMost(4096)
                                kiPos += 2 + firstLen + unit
                                if (kiPos + 2 > keyIndexDecomp.size) break
                                val lastLen = ((kiBuf.getShort(kiPos).toInt() and 0xFFFF) * unit).coerceAtMost(4096)
                                kiPos += 2 + lastLen + unit
                                if (kiPos + 16 > keyIndexDecomp.size) break
                                val cSz = kiBuf.getLong(kiPos)
                                val dSz = kiBuf.getLong(kiPos + 8)
                                kiPos += 16
                                blockCompSizes.add(cSz)
                                blockDecompSizes.add(dSz)
                            }
                        }
                    }
                }

                if (blockCompSizes.isEmpty()) {
                    val infoBytesLen = ((if (isV2) numKeyBlocks * 32 else numKeyBlocks * 8)).coerceAtMost(16_000_000L).toInt()
                    val infoRaw = readExact(ch, pos, infoBytesLen)
                    if (infoRaw != null) {
                        pos += infoRaw.size
                        val ib = ByteBuffer.wrap(infoRaw).order(ByteOrder.BIG_ENDIAN)
                        for (i in 0 until numKeyBlocks.toInt()) {
                            if (isV2 && ib.remaining() >= 32) {
                                ib.long
                                ib.long
                                blockCompSizes.add(ib.long)
                                blockDecompSizes.add(ib.long)
                            } else if (!isV2 && ib.remaining() >= 8) {
                                blockCompSizes.add(ib.int.toLong())
                                blockDecompSizes.add(ib.int.toLong())
                            }
                        }
                    }
                }

                val rawKeys = mutableListOf<Pair<Long, String>>()
                for (i in blockCompSizes.indices) {
                    val cSz = blockCompSizes[i].toInt()
                    val dSz = blockDecompSizes[i].toInt()
                    if (cSz <= 0 || cSz > 20_000_000 || pos + cSz > fileSize) continue
                    val rawBlock = readExact(ch, pos, cSz)
                    pos += cSz
                    if (rawBlock == null) continue
                    val decBlock = decodeMdxBlock(rawBlock, dSz.coerceAtMost(24_000_000)) ?: continue
                    extractKeyOffsets(decBlock, isV2, charset, rawKeys)
                }

                if (rawKeys.isEmpty()) {
                    warnings.add("$title: no keys decoded (enc=$encryptedFlag, ver=$versionStr)")
                    return emptyList()
                }

                val recHdrSize = if (isV2) 32 else 16
                if (pos + recHdrSize > fileSize) {
                    return rawKeys.map { (_, w) ->
                        DictEntryRef(w, title, "MDX", file.uri, 0L, 0, charset.name(), null)
                    }
                }

                val recHdrRaw = readExact(ch, pos, recHdrSize) ?: return rawKeys.map { (_, w) ->
                    DictEntryRef(w, title, "MDX", file.uri, 0L, 0, charset.name(), null)
                }
                pos += recHdrRaw.size
                val rh = ByteBuffer.wrap(recHdrRaw).order(ByteOrder.BIG_ENDIAN)
                val recNumBlocks = (if (isV2) rh.long else rh.int.toLong()).coerceAtMost(500_000L).toInt()
                val recIndexBytes = (if (isV2) rh.long else rh.int.toLong()).coerceAtMost(16_000_000L).toInt()

                val recInfoRaw = if (recIndexBytes > 0) readExact(ch, pos, recIndexBytes) else null
                pos += recInfoRaw?.size ?: 0

                val recPairs = mutableListOf<Pair<Long, Long>>()
                if (recInfoRaw != null) {
                    val ri = ByteBuffer.wrap(recInfoRaw).order(ByteOrder.BIG_ENDIAN)
                    for (i in 0 until recNumBlocks) {
                        if (isV2 && ri.remaining() >= 16) {
                            recPairs.add(ri.long to ri.long)
                        } else if (!isV2 && ri.remaining() >= 8) {
                            recPairs.add(ri.int.toLong() to ri.int.toLong())
                        }
                    }
                }

                var streamCursor = 0L
                val tempDir = File(context.cacheDir, "mdx_cache").apply { mkdirs() }
                val cacheFile = File(tempDir, "${title.hashCode()}_${fileSize}_v4.bin")

                if (!cacheFile.exists() || cacheFile.length() == 0L) {
                    FileOutputStream(cacheFile).use { fos ->
                        for ((cSzL, dSzL) in recPairs) {
                            val cSz = cSzL.toInt()
                            val dSz = dSzL.toInt()
                            if (cSz <= 0 || cSz > 20_000_000 || pos + cSz > fileSize) continue
                            val rawRec = readExact(ch, pos, cSz)
                            pos += cSz
                            if (rawRec == null) continue
                            val decRec = decodeMdxBlock(rawRec, dSz.coerceAtMost(24_000_000)) ?: continue
                            fos.write(decRec)
                            val startOff = streamCursor
                            streamCursor += decRec.size.toLong()
                            blocksMeta.add(RecordBlockMeta(pos - cSz, cSzL, dSzL, startOff, streamCursor))
                        }
                    }
                } else {
                    streamCursor = cacheFile.length()
                }

                val entries = mutableListOf<DictEntryRef>()
                val cacheUri = Uri.fromFile(cacheFile)
                for (i in rawKeys.indices) {
                    val (off, word) = rawKeys[i]
                    if (streamCursor <= 0L || off < 0L || off >= streamCursor) {
                        entries.add(DictEntryRef(word, title, "MDX", file.uri, 0L, 0, charset.name(), null))
                        continue
                    }
                    val nextOff = if (i + 1 < rawKeys.size && rawKeys[i + 1].first > off) {
                        minOf(rawKeys[i + 1].first, streamCursor)
                    } else {
                        minOf(off + 16384L, streamCursor)
                    }
                    val len = (nextOff - off).toInt().coerceAtLeast(0)
                    entries.add(DictEntryRef(word, title, "MDX", cacheUri, off, len, charset.name()))
                }
                return entries
            }
        }
    }

    private fun parseDslIndexed(
        file: DocumentFile,
        title: String,
        isDz: Boolean,
        warnings: MutableList<String>
    ): List<DictEntryRef> {
        val rawBytes = context.contentResolver.openInputStream(file.uri)?.use { ins ->
            val stream = if (isDz) GZIPInputStream(BufferedInputStream(ins)) else BufferedInputStream(ins)
            readAllBytes(stream)
        } ?: return emptyList()

        val charset = if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
            StandardCharsets.UTF_16LE
        } else {
            StandardCharsets.UTF_8
        }

        val text = String(rawBytes, charset)
        val entries = mutableListOf<DictEntryRef>()
        var currentHeadword: String? = null
        val bodyBuilder = StringBuilder()

        fun flush() {
            val hw = currentHeadword?.trim().orEmpty()
            val body = bodyBuilder.toString().trim()
            if (hw.isNotEmpty() && body.isNotEmpty()) {
                entries.add(DictEntryRef(hw, title, "DSL", file.uri, 0L, 0, charset.name(), body))
            }
            bodyBuilder.clear()
        }

        text.lineSequence().forEach { line ->
            if (line.startsWith("#")) return@forEach
            if (line.isNotEmpty() && !line[0].isWhitespace()) {
                flush()
                currentHeadword = line.replace(Regex("""\[/?[a-zA-Z0-9_]+\]"""), "").trim()
            } else if (currentHeadword != null) {
                val cleaned = line.trim()
                    .replace(Regex("""\[/?[a-zA-Z0-9_]+(?:\s+[^\]]*)?\]"""), "")
                    .replace(Regex("""\{\{[^}]*\}\}"""), "")
                if (cleaned.isNotBlank()) {
                    if (bodyBuilder.isNotEmpty()) bodyBuilder.append("<br>")
                    bodyBuilder.append(escapeHtml(cleaned))
                }
            }
        }
        flush()
        if (entries.isEmpty()) warnings.add("$title: no DSL entries found")
        return entries
    }

    private fun parseStarDictIndexed(
        ifoFile: DocumentFile,
        title: String,
        allFiles: List<DocumentFile>,
        warnings: MutableList<String>
    ): List<DictEntryRef> {
        val baseName = (ifoFile.name ?: title).substringBeforeLast('.').lowercase(Locale.ROOT)
        val idxFile = allFiles.firstOrNull {
            it.name?.lowercase(Locale.ROOT) == "$baseName.idx"
        }
        val dictFile = allFiles.firstOrNull {
            val n = it.name?.lowercase(Locale.ROOT)
            n == "$baseName.dict" || n == "$baseName.dict.dz"
        }

        if (idxFile == null || dictFile == null) {
            warnings.add("$title: missing .idx or .dict/.dict.dz file")
            return emptyList()
        }

        val isDz = dictFile.name?.lowercase(Locale.ROOT)?.endsWith(".dz") == true
        val dictBytes = context.contentResolver.openInputStream(dictFile.uri)?.use { ins ->
            val stream = if (isDz) GZIPInputStream(BufferedInputStream(ins)) else BufferedInputStream(ins)
            readAllBytes(stream)
        } ?: return emptyList()

        val idxBytes = context.contentResolver.openInputStream(idxFile.uri)?.use {
            readAllBytes(it)
        } ?: return emptyList()

        val entries = mutableListOf<DictEntryRef>()
        var p = 0
        while (p + 8 < idxBytes.size) {
            val startWord = p
            while (p < idxBytes.size && idxBytes[p] != 0.toByte()) p++
            if (p >= idxBytes.size) break
            val word = String(idxBytes, startWord, p - startWord, StandardCharsets.UTF_8).trim()
            p += 1
            if (p + 8 > idxBytes.size) break
            val offset = ByteBuffer.wrap(idxBytes, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val size = ByteBuffer.wrap(idxBytes, p + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            p += 8

            if (word.isNotEmpty() && offset >= 0 && offset + size <= dictBytes.size && size > 0) {
                val defText = String(dictBytes, offset.toInt(), size, StandardCharsets.UTF_8).trim()
                entries.add(
                    DictEntryRef(
                        word,
                        title,
                        "STARDICT",
                        ifoFile.uri,
                        0L,
                        0,
                        "UTF-8",
                        "<p>${escapeHtml(defText).replace("\n", "<br>")}</p>"
                    )
                )
            }
        }
        return entries
    }

    private fun parseJsonEntries(file: DocumentFile, title: String, fmt: String): List<DictEntryRef> {
        val raw = readTextFile(file.uri)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val arr = JSONArray(raw)
        val out = mutableListOf<DictEntryRef>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val w = obj.optString("word").ifBlank { obj.optString("term") }.trim()
            val d = obj.optString("definition").ifBlank { obj.optString("meaning") }.trim()
            if (w.isNotEmpty() && d.isNotEmpty()) {
                out.add(DictEntryRef(w, title, fmt, file.uri, 0L, 0, "UTF-8", "<p>${escapeHtml(d).replace("\n", "<br>")}</p>"))
            }
        }
        return out
    }

    private fun parseDelimitedEntries(file: DocumentFile, title: String, fmt: String): List<DictEntryRef> {
        val raw = readTextFile(file.uri).orEmpty()
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DictEntryRef>()
        raw.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@forEach
            val parts = when {
                t.contains("\t") -> t.split("\t", limit = 2)
                t.contains(" :: ") -> t.split(" :: ", limit = 2)
                else -> return@forEach
            }
            val w = parts[0].trim()
            val d = parts.getOrElse(1) { "" }.trim()
            if (w.isNotEmpty() && d.isNotEmpty()) {
                out.add(DictEntryRef(w, title, fmt, file.uri, 0L, 0, "UTF-8", "<p>${escapeHtml(d).replace("\n", "<br>")}</p>"))
            }
        }
        return out
    }

    private fun decodeMdxBlock(rawBlock: ByteArray, expectedDecompSize: Int): ByteArray? {
        if (rawBlock.size < 8) return null
        val compType = ByteBuffer.wrap(rawBlock, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val payload = rawBlock.copyOfRange(8, rawBlock.size)
        return when (compType) {
            0 -> payload
            1 -> decompressLzo1xSafe(payload, expectedDecompSize)
            2 -> inflateZlib(payload, expectedDecompSize)
            else -> inflateZlib(payload, expectedDecompSize) ?: decompressLzo1xSafe(payload, expectedDecompSize)
        }
    }

    private fun inflateZlib(data: ByteArray, expectedSize: Int): ByteArray? {
        return try {
            val inflater = Inflater()
            inflater.setInput(data)
            val cap = expectedSize.coerceIn(1024, 24_000_000)
            val out = ByteArrayOutputStream(cap)
            val buf = ByteArray(8192)
            while (!inflater.finished() && out.size() < 24_000_000) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(buf, 0, n)
            }
            inflater.end()
            val res = out.toByteArray()
            if (res.isNotEmpty()) res else null
        } catch (_: Exception) {
            null
        }
    }

    private fun decompressLzo1xSafe(src: ByteArray, expectedSize: Int): ByteArray? {
        if (src.isEmpty()) return null
        return try {
            val maxOut = 24_000_000
            val outCap = if (expectedSize > 0) expectedSize.coerceIn(256, maxOut) else (src.size * 6 + 1024).coerceIn(256, maxOut)
            var out = ByteArray(outCap)
            var ip = 0
            var op = 0
            var t: Int
            var mPos: Int

            fun ensureSpace(needed: Int): Boolean {
                if (op + needed <= out.size) return true
                if (out.size >= maxOut) return false
                val newCap = ((out.size + needed) * 2).coerceAtMost(maxOut)
                if (op + needed > newCap) return false
                out = out.copyOf(newCap)
                return true
            }

            val first = src[ip].toInt() and 0xFF
            if (first > 17) {
                t = first - 17
                ip++
                if (ip + t > src.size || !ensureSpace(t)) return null
                for (i in 0 until t) out[op++] = src[ip++]
            }

            loop@ while (ip < src.size) {
                t = src[ip++].toInt() and 0xFF
                if (t < 16) {
                    if (t == 0) {
                        while (ip < src.size && src[ip] == 0.toByte()) {
                            t += 255
                            ip++
                        }
                        if (ip >= src.size) break@loop
                        t += 15 + (src[ip++].toInt() and 0xFF)
                    }
                    val lit = t + 3
                    if (ip + lit > src.size || !ensureSpace(lit)) return null
                    for (i in 0 until lit) out[op++] = src[ip++]
                    if (ip >= src.size) break@loop
                    t = src[ip++].toInt() and 0xFF
                    if (t < 16) {
                        if (ip >= src.size) return null
                        mPos = op - (1 + 0x0800) - (t shr 2) - ((src[ip++].toInt() and 0xFF) shl 2)
                        if (mPos < 0 || !ensureSpace(6)) return null
                        out[op++] = out[mPos++]
                        out[op++] = out[mPos++]
                        out[op++] = out[mPos++]
                        val trail = t and 3
                        if (ip + trail > src.size || !ensureSpace(trail)) return null
                        for (i in 0 until trail) out[op++] = src[ip++]
                        continue@loop
                    }
                }

                while (true) {
                    if (t >= 64) {
                        if (ip >= src.size) return null
                        mPos = op - 1 - ((t shr 2) and 7) - ((src[ip++].toInt() and 0xFF) shl 3)
                        t = (t shr 5) - 1
                    } else if (t >= 32) {
                        t = t and 31
                        if (t == 0) {
                            while (ip < src.size && src[ip] == 0.toByte()) {
                                t += 255
                                ip++
                            }
                            if (ip >= src.size) break@loop
                            t += 31 + (src[ip++].toInt() and 0xFF)
                        }
                        if (ip + 2 > src.size) return null
                        val b0 = src[ip++].toInt() and 0xFF
                        val b1 = src[ip++].toInt() and 0xFF
                        mPos = op - 1 - ((b0 shr 2) + (b1 shl 6))
                        t += 2
                    } else if (t >= 16) {
                        mPos = op - ((t and 8) shl 11)
                        t = t and 7
                        if (t == 0) {
                            while (ip < src.size && src[ip] == 0.toByte()) {
                                t += 255
                                ip++
                            }
                            if (ip >= src.size) break@loop
                            t += 7 + (src[ip++].toInt() and 0xFF)
                        }
                        if (ip + 2 > src.size) return null
                        val b0 = src[ip++].toInt() and 0xFF
                        val b1 = src[ip++].toInt() and 0xFF
                        mPos -= ((b0 shr 2) + (b1 shl 6))
                        if (mPos == op) break@loop
                        mPos -= 0x4000
                        t += 2
                    } else {
                        if (ip >= src.size) return null
                        mPos = op - 1 - (t shr 2) - ((src[ip++].toInt() and 0xFF) shl 2)
                        if (mPos < 0 || !ensureSpace(5)) return null
                        out[op++] = out[mPos++]
                        out[op++] = out[mPos++]
                        val trail = t and 3
                        if (ip + trail > src.size || !ensureSpace(trail)) return null
                        for (i in 0 until trail) out[op++] = src[ip++]
                        break
                    }

                    if (mPos < 0 || t <= 0 || t > 1_000_000 || !ensureSpace(t + 8)) return null
                    for (i in 0 until t) {
                        if (mPos >= out.size) return null
                        out[op++] = out[mPos++]
                    }

                    if (ip < 2) return null
                    val prevByte = src[ip - 2].toInt() and 3
                    if (prevByte == 0) break
                    if (ip + prevByte > src.size || !ensureSpace(prevByte)) return null
                    for (i in 0 until prevByte) out[op++] = src[ip++]
                    if (ip >= src.size) break@loop
                    t = src[ip++].toInt() and 0xFF
                }
            }
            if (op > 0) out.copyOf(op) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractKeyOffsets(
        block: ByteArray,
        isV2: Boolean,
        charset: Charset,
        out: MutableList<Pair<Long, String>>
    ) {
        var p = 0
        val isUtf16 = charset == StandardCharsets.UTF_16LE || charset == StandardCharsets.UTF_16BE
        val step = if (isUtf16) 2 else 1

        while (p + (if (isV2) 8 else 4) < block.size) {
            val offset = if (isV2) {
                ByteBuffer.wrap(block, p, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                ByteBuffer.wrap(block, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
            }
            p += if (isV2) 8 else 4

            val start = p
            while (p + step <= block.size) {
                if (isUtf16) {
                    if (block[p] == 0.toByte() && block[p + 1] == 0.toByte()) {
                        val word = String(block, start, p - start, charset).trim()
                        p += 2
                        if (word.isNotEmpty() && word.length <= 240 && !isGarbage(word)) {
                            out.add(offset to word)
                        }
                        break
                    }
                    p += 2
                } else {
                    if (block[p] == 0.toByte()) {
                        val word = String(block, start, p - start, charset).trim()
                        p += 1
                        if (word.isNotEmpty() && word.length <= 240 && !isGarbage(word)) {
                            out.add(offset to word)
                        }
                        break
                    }
                    p += 1
                }
            }
            if (p == start) break
        }
    }

    private fun detectEncoding(headerXml: String): Charset {
        val m = Regex("""Encoding\s*=\s*["']?([A-Za-z0-9_-]+)["']?""", RegexOption.IGNORE_CASE)
            .find(headerXml)
        return when (m?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)) {
            "UTF-16", "UTF-16LE" -> StandardCharsets.UTF_16LE
            "UTF-16BE" -> StandardCharsets.UTF_16BE
            else -> StandardCharsets.UTF_8
        }
    }

    private fun fastDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        if (key.isEmpty()) return data
        var previous = 0x36
        val out = ByteArray(data.size)
        for (i in data.indices) {
            var t = ((data[i].toInt() shr 4) or (data[i].toInt() shl 4)) and 0xFF
            t = t xor previous xor (i and 0xFF) xor (key[i % key.size].toInt() and 0xFF)
            previous = t
            out[i] = t.toByte()
        }
        return out
    }

    private fun ripemd128(msg: ByteArray): ByteArray {
        val ml = msg.size.toLong() * 8L
        val padLen = ((56 - (msg.size + 1) % 64) + 64) % 64
        val totalLen = msg.size + 1 + padLen + 8
        val padded = ByteArray(totalLen)
        System.arraycopy(msg, 0, padded, 0, msg.size)
        padded[msg.size] = 0x80.toByte()
        ByteBuffer.wrap(padded, totalLen - 8, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(ml)

        var h0 = 0x67452301
        var h1 = 0xefcdab89.toInt()
        var h2 = 0x98badcfe.toInt()
        var h3 = 0x10325476

        val r1 = intArrayOf(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15, 7,4,13,1,10,6,15,3,12,0,9,5,2,14,11,8, 3,10,14,4,9,15,8,1,2,7,0,6,13,11,5,12, 1,9,11,10,0,8,12,4,13,3,7,15,14,5,6,2)
        val r2 = intArrayOf(5,14,7,0,9,2,11,4,13,6,15,8,1,10,3,12, 6,11,3,7,0,13,5,10,14,15,8,12,4,9,1,2, 15,5,1,3,7,14,6,9,11,8,12,2,10,0,4,13, 8,6,4,1,3,11,15,0,5,12,2,13,9,7,10,14)
        val s1 = intArrayOf(11,14,15,12,5,8,7,9,11,13,14,15,6,7,9,8, 7,6,8,13,11,9,7,15,7,12,15,9,11,7,13,12, 11,13,6,7,14,9,13,15,14,8,13,6,5,12,7,5, 11,12,14,15,14,15,9,8,9,14,5,6,8,6,5,12)
        val s2 = intArrayOf(8,9,9,11,13,15,15,5,7,7,8,11,14,14,12,6, 9,13,15,7,12,8,9,11,7,7,12,7,6,15,13,11, 9,7,15,11,8,6,6,14,12,13,5,14,13,13,7,5, 15,5,8,11,14,14,6,14,6,9,12,9,12,5,15,8)

        fun rol(x: Int, n: Int) = (x shl n) or (x ushr (32 - n))
        fun f(j: Int, x: Int, y: Int, z: Int): Int = when (j) {
            in 0..15 -> x xor y xor z
            in 16..31 -> (x and y) or (x.inv() and z)
            in 32..47 -> (x or y.inv()) xor z
            else -> (x and z) or (y and z.inv())
        }
        fun k1(j: Int): Int = when (j) {
            in 0..15 -> 0x00000000
            in 16..31 -> 0x5a827999
            in 32..47 -> 0x6ed9eba1
            else -> 0x8f1bbcdc.toInt()
        }
        fun k2(j: Int): Int = when (j) {
            in 0..15 -> 0x50a28be6
            in 16..31 -> 0x5c4dd124
            in 32..47 -> 0x6d703ef3
            else -> 0x00000000
        }

        val x = IntArray(16)
        val buf = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        for (offset in 0 until totalLen step 64) {
            for (i in 0..15) x[i] = buf.getInt(offset + i * 4)
            var al = h0; var bl = h1; var cl = h2; var dl = h3
            var ar = h0; var br = h1; var cr = h2; var dr = h3
            for (j in 0..63) {
                var t = rol(al + f(j, bl, cl, dl) + x[r1[j]] + k1(j), s1[j])
                al = dl; dl = cl; cl = bl; bl = t
                t = rol(ar + f(63 - j, br, cr, dr) + x[r2[j]] + k2(j), s2[j])
                ar = dr; dr = cr; cr = br; br = t
            }
            val t = h1 + cl + dr
            h1 = h2 + dl + ar
            h2 = h3 + al + br
            h3 = h0 + bl + cr
            h0 = t
        }
        return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(h0).putInt(h1).putInt(h2).putInt(h3).array()
    }

    private fun isGarbage(s: String): Boolean {
        var bad = 0
        for (c in s) {
            if (c == '\uFFFD' || (c.code < 32 && c.code != 9 && c.code != 10 && c.code != 13)) bad++
        }
        return bad > 1
    }

    private fun readExact(ch: FileChannel, pos: Long, len: Int): ByteArray? {
        if (len <= 0 || len > 24_000_000 || pos < 0 || pos + len > ch.size()) return null
        ch.position(pos)
        val buf = ByteBuffer.allocate(len)
        while (buf.hasRemaining()) {
            val n = ch.read(buf)
            if (n <= 0) break
        }
        return if (buf.position() == len) buf.array() else buf.array().copyOf(buf.position())
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val buf = BufferedInputStream(input)
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        while (true) {
            val n = buf.read(chunk)
            if (n <= 0) break
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
