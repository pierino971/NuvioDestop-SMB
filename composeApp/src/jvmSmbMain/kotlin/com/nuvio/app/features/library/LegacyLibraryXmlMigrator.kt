package com.nuvio.app.features.library

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter

internal data class LegacyXmlMigrationResult(
    val migratedProfiles: Int = 0,
    val skippedExistingProfiles: Int = 0,
    val sawErrors: Boolean = false,
    val completedCleanly: Boolean = false,
) {
    val canDeleteLegacyXml: Boolean
        get() = completedCleanly && !sawErrors
}

/**
 * Constant-memory streaming migrator for Android legacy `nuvio_library.xml` SharedPreferences
 * files that exceed safe in-memory DOM limits (> 2 MB).
 *
 * Streams each `<string name="library_payload_<id>">...</string>` value directly through a 32 KB
 * buffer, decoding XML entities straight into `profile_<id>.json.tmp` without ever allocating the
 * full multi-MB JSON string or decoded `StoredLibraryPayload` object graph on the Java heap.
 */
internal object LegacyLibraryXmlMigrator {
    private const val BUFFER_BYTES = 32 * 1024
    private const val PAYLOAD_KEY_PREFIX = "library_payload_"
    private const val MAX_TAG_HEADER_CHARS = 16 * 1024
    private const val MAX_ENTITY_CHARS = 32

    fun migrate(
        xmlFile: File,
        targetDir: File,
        onBeforeReplace: ((File, File) -> Unit)? = null,
    ): LegacyXmlMigrationResult {
        if (!xmlFile.isFile) return LegacyXmlMigrationResult()
        var migratedProfiles = 0
        var skippedExisting = 0
        var sawErrors = false
        var sawMapOpen = false
        var sawMapClose = false

        BufferedReader(
            InputStreamReader(
                BufferedInputStream(FileInputStream(xmlFile), BUFFER_BYTES),
                Charsets.UTF_8,
            ),
            BUFFER_BYTES,
        ).use { reader ->
            while (true) {
                val ch = reader.read()
                if (ch == -1) break
                if (ch != '<'.code) continue

                val next = reader.read()
                if (next == -1) {
                    sawErrors = true
                    break
                }
                when (next.toChar()) {
                    '?' -> {
                        if (!skipUntilSequence(reader, "?>")) {
                            sawErrors = true
                            break
                        }
                    }

                    '!' -> {
                        val afterBang = reader.read()
                        if (afterBang == -1) {
                            sawErrors = true
                            break
                        }
                        if (afterBang == '-'.code) {
                            val dash2 = reader.read()
                            if (dash2 != '-'.code || !skipUntilSequence(reader, "-->")) {
                                sawErrors = true
                                break
                            }
                        } else if (afterBang == '['.code) {
                            // CDATA or DOCTYPE
                            if (!skipUntilSequence(reader, "]]>")) {
                                sawErrors = true
                                break
                            }
                        } else {
                            if (!skipUntilChar(reader, '>')) {
                                sawErrors = true
                                break
                            }
                        }
                    }

                    '/' -> {
                        val closingName = readTagUntilClose(reader)
                        if (closingName == null) {
                            sawErrors = true
                            break
                        }
                        if (closingName.trim().equals("map", ignoreCase = false)) {
                            sawMapClose = true
                        }
                    }

                    else -> {
                        val header = readStartTagHeader(reader, next.toChar())
                        if (header == null) {
                            sawErrors = true
                            break
                        }
                        val selfClosing = header.endsWith('/')
                        val trimmedHeader = if (selfClosing) header.dropLast(1).trim() else header.trim()
                        val tagName = extractTagName(trimmedHeader)
                        if (tagName == "map") {
                            sawMapOpen = true
                            if (selfClosing) sawMapClose = true
                        } else if (tagName == "string" && !selfClosing) {
                            val nameAttr = extractAttribute(trimmedHeader, "name")
                            val profileId = nameAttr
                                ?.takeIf { it.startsWith(PAYLOAD_KEY_PREFIX) }
                                ?.removePrefix(PAYLOAD_KEY_PREFIX)
                                ?.toIntOrNull()
                            if (profileId != null) {
                                val targetFile = File(targetDir, "profile_$profileId.json")
                                if (targetFile.isFile) {
                                    skippedExisting++
                                    if (!skipStringElementBody(reader)) {
                                        sawErrors = true
                                        break
                                    }
                                } else {
                                    when (streamStringElementToProfileFile(reader, targetDir, targetFile, onBeforeReplace)) {
                                        StreamOutcome.MIGRATED -> migratedProfiles++
                                        StreamOutcome.EMPTY -> Unit
                                        StreamOutcome.WRITE_FAILED -> sawErrors = true
                                        StreamOutcome.MALFORMED_XML -> {
                                            sawErrors = true
                                            break
                                        }
                                    }
                                }
                            } else {
                                if (!skipStringElementBody(reader)) {
                                    sawErrors = true
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }

        return LegacyXmlMigrationResult(
            migratedProfiles = migratedProfiles,
            skippedExistingProfiles = skippedExisting,
            sawErrors = sawErrors,
            completedCleanly = sawMapOpen && sawMapClose && !sawErrors,
        )
    }

    private enum class StreamOutcome {
        MIGRATED,
        EMPTY,
        WRITE_FAILED,
        MALFORMED_XML,
    }

    private fun streamStringElementToProfileFile(
        reader: BufferedReader,
        targetDir: File,
        targetFile: File,
        onBeforeReplace: ((File, File) -> Unit)?,
    ): StreamOutcome {
        val tempFile = File(targetDir, "${targetFile.name}.tmp")
        var firstNonWs: Char? = null
        var lastNonWs: Char? = null
        var nonWsCount = 0L
        var writeFailed = false

        try {
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                writeFailed = true
            }
        } catch (err: Throwable) {
            if (err is Error) throw err
            writeFailed = true
        }

        var writer: BufferedWriter? = null
        if (!writeFailed) {
            writer = try {
                BufferedWriter(
                    OutputStreamWriter(
                        BufferedOutputStream(FileOutputStream(tempFile), BUFFER_BYTES),
                        Charsets.UTF_8,
                    ),
                    BUFFER_BYTES,
                )
            } catch (err: Throwable) {
                if (err is Error) throw err
                writeFailed = true
                null
            }
        }

        fun emitChar(c: Char) {
            if (!c.isWhitespace()) {
                if (firstNonWs == null) firstNonWs = c
                lastNonWs = c
                nonWsCount++
            }
            if (!writeFailed) {
                try {
                    writer?.write(c.code)
                } catch (err: Throwable) {
                    if (err is Error) throw err
                    writeFailed = true
                }
            }
        }

        fun emitCodePoint(cp: Int) {
            val chars = Character.toChars(cp)
            for (c in chars) emitChar(c)
        }

        var sawClosingTag = false
        var malformedXml = false
        try {
            while (true) {
                val r = reader.read()
                if (r == -1) {
                    malformedXml = true
                    break
                }
                val c = r.toChar()
                if (c == '<') {
                    val afterLt = reader.read()
                    if (afterLt == -1) {
                        malformedXml = true
                        break
                    }
                    if (afterLt == '/'.code) {
                        val closeName = readTagUntilClose(reader)
                        if (closeName == null || closeName.trim() != "string") {
                            malformedXml = true
                        } else {
                            sawClosingTag = true
                        }
                        break
                    } else if (afterLt == '!'.code) {
                        // Support <![CDATA[...]]> inside <string>
                        val cdataPrefix = "[CDATA["
                        var matched = true
                        for (expected in cdataPrefix) {
                            val nextCh = reader.read()
                            if (nextCh != expected.code) {
                                matched = false
                                break
                            }
                        }
                        if (!matched) {
                            malformedXml = true
                            break
                        }
                        if (!streamCdata(reader, ::emitChar)) {
                            malformedXml = true
                            break
                        }
                    } else {
                        malformedXml = true
                        break
                    }
                } else if (c == '&') {
                    val decoded = readAndDecodeEntity(reader)
                    if (decoded == null) {
                        malformedXml = true
                        break
                    }
                    emitCodePoint(decoded)
                } else {
                    emitChar(c)
                }
            }
            if (!writeFailed) {
                try {
                    writer?.flush()
                } catch (err: Throwable) {
                    if (err is Error) throw err
                    writeFailed = true
                }
            }
        } finally {
            runCatching { writer?.close() }
        }

        if (malformedXml || !sawClosingTag) {
            runCatching { tempFile.delete() }
            return StreamOutcome.MALFORMED_XML
        }
        if (writeFailed) {
            runCatching { tempFile.delete() }
            return StreamOutcome.WRITE_FAILED
        }
        if (nonWsCount == 0L) {
            runCatching { tempFile.delete() }
            return StreamOutcome.EMPTY
        }
        if (firstNonWs != '{' || lastNonWs != '}') {
            runCatching { tempFile.delete() }
            return StreamOutcome.WRITE_FAILED
        }

        return try {
            onBeforeReplace?.invoke(tempFile, targetFile)
            replaceAtomically(tempFile, targetFile)
            StreamOutcome.MIGRATED
        } catch (err: Throwable) {
            if (err is Error) throw err
            runCatching { tempFile.delete() }
            StreamOutcome.WRITE_FAILED
        }
    }

    private fun streamCdata(reader: BufferedReader, emit: (Char) -> Unit): Boolean {
        var state = 0 // 0=normal, 1=saw ']', 2=saw "]]"
        while (true) {
            val r = reader.read()
            if (r == -1) return false
            val c = r.toChar()
            when (state) {
                0 -> if (c == ']') state = 1 else emit(c)
                1 -> when (c) {
                    ']' -> state = 2
                    else -> {
                        emit(']')
                        emit(c)
                        state = 0
                    }
                }

                2 -> when (c) {
                    '>' -> return true
                    ']' -> emit(']')
                    else -> {
                        emit(']')
                        emit(']')
                        emit(c)
                        state = 0
                    }
                }
            }
        }
    }

    private fun skipStringElementBody(reader: BufferedReader): Boolean {
        while (true) {
            val r = reader.read()
            if (r == -1) return false
            if (r == '<'.code) {
                val afterLt = reader.read()
                if (afterLt == -1) return false
                if (afterLt == '/'.code) {
                    val closeName = readTagUntilClose(reader) ?: return false
                    return closeName.trim() == "string"
                } else if (afterLt == '!'.code) {
                    if (!skipUntilSequence(reader, "]]>")) return false
                } else {
                    return false
                }
            }
        }
    }

    private fun readAndDecodeEntity(reader: BufferedReader): Int? {
        val sb = StringBuilder(12)
        while (sb.length < MAX_ENTITY_CHARS) {
            val r = reader.read()
            if (r == -1) return null
            val c = r.toChar()
            if (c == ';') {
                return decodeEntityName(sb.toString())
            }
            sb.append(c)
        }
        return null
    }

    private fun decodeEntityName(entity: String): Int? = when (entity) {
        "quot" -> '"'.code
        "apos" -> '\''.code
        "amp" -> '&'.code
        "lt" -> '<'.code
        "gt" -> '>'.code
        else -> if (entity.startsWith("#x", ignoreCase = true)) {
            entity.substring(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }
        } else if (entity.startsWith('#')) {
            entity.substring(1).toIntOrNull(10)?.takeIf { Character.isValidCodePoint(it) }
        } else {
            null
        }
    }

    private fun readStartTagHeader(reader: BufferedReader, firstChar: Char): String? {
        val sb = StringBuilder(64)
        sb.append(firstChar)
        var quote: Char? = null
        while (sb.length < MAX_TAG_HEADER_CHARS) {
            val r = reader.read()
            if (r == -1) return null
            val c = r.toChar()
            if (quote != null) {
                if (c == quote) quote = null
                sb.append(c)
            } else {
                when (c) {
                    '"', '\'' -> {
                        quote = c
                        sb.append(c)
                    }

                    '>' -> return sb.toString()
                    else -> sb.append(c)
                }
            }
        }
        return null
    }

    private fun readTagUntilClose(reader: BufferedReader): String? {
        val sb = StringBuilder(32)
        while (sb.length < 256) {
            val r = reader.read()
            if (r == -1) return null
            val c = r.toChar()
            if (c == '>') return sb.toString()
            sb.append(c)
        }
        return null
    }

    private fun skipUntilChar(reader: BufferedReader, target: Char): Boolean {
        while (true) {
            val r = reader.read()
            if (r == -1) return false
            if (r == target.code) return true
        }
    }

    private fun skipUntilSequence(reader: BufferedReader, seq: String): Boolean {
        val window = CharArray(seq.length)
        var filled = 0
        while (true) {
            val r = reader.read()
            if (r == -1) return false
            val c = r.toChar()
            if (filled < seq.length) {
                window[filled++] = c
            } else {
                for (i in 1 until seq.length) {
                    window[i - 1] = window[i]
                }
                window[seq.length - 1] = c
            }
            if (filled == seq.length) {
                var allMatch = true
                for (i in seq.indices) {
                    if (window[i] != seq[i]) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return true
            }
        }
    }

    private fun extractTagName(header: String): String {
        var end = 0
        while (end < header.length && !header[end].isWhitespace()) end++
        return header.substring(0, end)
    }

    private fun extractAttribute(header: String, attrName: String): String? {
        var i = extractTagName(header).length
        val len = header.length
        while (i < len) {
            while (i < len && header[i].isWhitespace()) i++
            if (i >= len) break
            val nameStart = i
            while (i < len && !header[i].isWhitespace() && header[i] != '=') i++
            val name = header.substring(nameStart, i)
            while (i < len && header[i].isWhitespace()) i++
            if (i >= len || header[i] != '=') continue
            i++
            while (i < len && header[i].isWhitespace()) i++
            if (i >= len) break
            val quote = header[i]
            if (quote != '"' && quote != '\'') break
            i++
            val valStart = i
            while (i < len && header[i] != quote) i++
            if (i >= len) break
            val rawValue = header.substring(valStart, i)
            i++
            if (name == attrName) {
                return unescapeSmallAttribute(rawValue)
            }
        }
        return null
    }

    private fun unescapeSmallAttribute(raw: String): String {
        if ('&' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '&') {
                val semi = raw.indexOf(';', startIndex = i + 1)
                if (semi > i + 1 && semi - i <= MAX_ENTITY_CHARS) {
                    val cp = decodeEntityName(raw.substring(i + 1, semi))
                    if (cp != null) {
                        out.append(Character.toChars(cp))
                        i = semi + 1
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun replaceAtomically(temp: File, target: File) {
        if (temp.renameTo(target)) return
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
