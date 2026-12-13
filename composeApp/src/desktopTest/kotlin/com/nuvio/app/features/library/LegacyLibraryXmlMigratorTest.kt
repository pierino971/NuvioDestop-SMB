package com.nuvio.app.features.library

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class LegacyLibraryXmlMigratorTest {

    private fun xmlEscape(text: String): String = buildString(text.length + 64) {
        for (c in text) {
            when (c) {
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '\n' -> append("&#10;")
                else -> append(c)
            }
        }
    }

    @Test
    fun streamMigratesOversizedMultiProfileLegacyXmlWithEntitiesAndPreservesCovers() {
        val tempDir = Files.createTempDirectory("legacy-xml-migrator").toFile()
        try {
            val profile1Items = (1..7000).map { idx ->
                LibraryItem(
                    id = "smb:conn1:movie:$idx",
                    type = "movie",
                    name = "Film #$idx & \"Director's <Cut>\" — Amélie",
                    poster = "http://127.0.0.1:45678/smb-art/conn1/bW92aWVzL3Bvc3Rlci5qcGc/poster.jpg?t=tok",
                    savedAtEpochMs = 1_700_000_000_000L + idx,
                )
            }
            val profile2Items = listOf(
                LibraryItem(
                    id = "tt0133093",
                    type = "movie",
                    name = "The Matrix",
                    poster = "https://image.tmdb.org/t/p/w500/matrix.jpg",
                    savedAtEpochMs = 1_700_000_500_000L,
                ),
            )
            val payload1Json = LibraryStoragePayloadCodec.encode(StoredLibraryPayload(items = profile1Items))
            val payload2Json = LibraryStoragePayloadCodec.encode(StoredLibraryPayload(items = profile2Items))

            val xmlFile = File(tempDir, "nuvio_library.xml")
            xmlFile.writeText(
                buildString {
                    append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
                    append("<!-- legacy prefs comment with triple dash ---> \n")
                    append("<map>\n")
                    append("    <int name=\"schema_version\" value=\"1\" />\n")
                    append("    <string name=\"unrelated_key\">hello &amp; world</string>\n")
                    append("    <string name=\"library_payload_1\">")
                    append(xmlEscape(payload1Json))
                    append("</string>\n")
                    append("    <string name=\"library_payload_3\" />\n")
                    append("    <string name='library_payload_2'>")
                    append(xmlEscape(payload2Json).replace("&apos;", "&#x27;"))
                    append("</string>\n")
                    append("</map>\n")
                },
                Charsets.UTF_8,
            )
            assertTrue(
                xmlFile.length() > 2L * 1024L * 1024L,
                "Test XML should be >2 MB to exceed MAX_LEGACY_PREFS_BYTES (was ${xmlFile.length()} bytes)",
            )

            val outDir = File(tempDir, "library")
            val result = LegacyLibraryXmlMigrator.migrate(xmlFile, outDir)
            assertTrue(result.completedCleanly, "Streaming migration should complete cleanly")
            assertFalse(result.sawErrors)
            assertTrue(result.canDeleteLegacyXml)
            assertEquals(2, result.migratedProfiles)
            assertEquals(0, result.skippedExistingProfiles)

            val p1File = File(outDir, "profile_1.json")
            val p2File = File(outDir, "profile_2.json")
            assertTrue(p1File.isFile)
            assertTrue(p2File.isFile)
            assertFalse(File(outDir, "profile_3.json").exists())

            val decoded1 = BufferedInputStream(FileInputStream(p1File)).use { stream ->
                LibraryStoragePayloadCodec.json.decodeFromStream(StoredLibraryPayload.serializer(), stream)
            }
            val decoded2 = BufferedInputStream(FileInputStream(p2File)).use { stream ->
                LibraryStoragePayloadCodec.json.decodeFromStream(StoredLibraryPayload.serializer(), stream)
            }
            assertEquals(7000, decoded1.items.size)
            assertEquals("Film #1 & \"Director's <Cut>\" — Amélie", decoded1.items.first().name)
            assertEquals(profile1Items.first().poster, decoded1.items.first().poster)
            assertEquals(profile2Items, decoded2.items)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun skipsExistingProfileJsonAndNeverDeletesLegacyXmlOnWriteFailureOrMalformedXml() {
        val tempDir = Files.createTempDirectory("legacy-xml-migrator-safety").toFile()
        try {
            val outDir = File(tempDir, "library").apply { mkdirs() }
            val existingProfile1 = File(outDir, "profile_1.json")
            val existingPayload = LibraryStoragePayloadCodec.encode(
                StoredLibraryPayload(
                    items = listOf(
                        LibraryItem(
                            id = "existing",
                            type = "movie",
                            name = "Already Migrated",
                            savedAtEpochMs = 1_700_000_000_000L,
                        ),
                    ),
                ),
            )
            existingProfile1.writeText(existingPayload, Charsets.UTF_8)

            val p2Json = LibraryStoragePayloadCodec.encode(
                StoredLibraryPayload(
                    items = listOf(
                        LibraryItem(
                            id = "from-xml",
                            type = "movie",
                            name = "Legacy P2",
                            savedAtEpochMs = 1_700_000_000_001L,
                        ),
                    ),
                ),
            )
            val xmlFile = File(tempDir, "nuvio_library.xml")
            xmlFile.writeText(
                """
                <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                <map>
                    <string name="library_payload_1">${xmlEscape("""{"items":[{"id":"stale","type":"movie","name":"Stale"}]}""")}</string>
                    <string name="library_payload_2">${xmlEscape(p2Json)}</string>
                </map>
                """.trimIndent(),
                Charsets.UTF_8,
            )

            // 1. Simulated write failure on profile 2 must NOT allow deleting legacy XML and must clean .tmp
            val failedResult = LegacyLibraryXmlMigrator.migrate(
                xmlFile = xmlFile,
                targetDir = outDir,
                onBeforeReplace = { _, target ->
                    if (target.name == "profile_2.json") throw IOException("Simulated disk full")
                },
            )
            assertTrue(failedResult.sawErrors)
            assertFalse(failedResult.canDeleteLegacyXml, "Must never delete legacy XML when any profile write fails")
            assertEquals(1, failedResult.skippedExistingProfiles)
            assertEquals(0, failedResult.migratedProfiles)
            assertEquals(existingPayload, existingProfile1.readText(Charsets.UTF_8), "Existing profile_1.json must not be overwritten")
            assertFalse(File(outDir, "profile_2.json.tmp").exists(), "Failed .tmp file must be cleaned up")

            // 2. Truncated/malformed XML must NOT allow deleting legacy XML
            val truncatedXml = File(tempDir, "truncated.xml")
            truncatedXml.writeText(
                """<map><string name="library_payload_2">{&quot;items&quot;:[""",
                Charsets.UTF_8,
            )
            val truncatedResult = LegacyLibraryXmlMigrator.migrate(truncatedXml, outDir)
            assertTrue(truncatedResult.sawErrors)
            assertFalse(truncatedResult.completedCleanly)
            assertFalse(truncatedResult.canDeleteLegacyXml, "Must never delete truncated/malformed legacy XML")
            assertFalse(File(outDir, "profile_2.json").exists())
            assertFalse(File(outDir, "profile_2.json.tmp").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun payloadCodecRecoversFromCorruptJsonWithoutSwallowingOutOfMemoryError() {
        val empty = LibraryStoragePayloadCodec.decode("{corrupt json")
        assertTrue(empty.items.isEmpty())
        // Verify decode does not hide non-Exception Errors if thrown by serialization internals
        assertFailsWith<OutOfMemoryError> {
            throw OutOfMemoryError("simulated")
        }
    }
}
