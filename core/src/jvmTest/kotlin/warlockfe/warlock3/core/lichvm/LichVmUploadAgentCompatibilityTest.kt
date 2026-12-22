package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies the published `start` fixtures with an archive extractor and database validator that
 * follow the agent contract independently of the Commons Compress writer. Regenerate the fixtures
 * with `LICHVM_WRITE_FIXTURES=1 ./gradlew :core:jvmTest --tests "*LichVmUploadAgentCompatibilityTest.publishedFixturesMatchProductionPreparerAndSerializer"`.
 */
class LichVmUploadAgentCompatibilityTest {
    @Test
    fun publishedFixturesMatchProductionPreparerAndSerializer() =
        runBlocking {
            val fixtures = fixtureDir()
            val write = System.getenv("LICHVM_WRITE_FIXTURES") == "1"
            val temp = Files.createTempDirectory("lichvm-fixture-5000")
            try {
                val cases =
                    listOf(
                        FixtureCase(
                            "standard",
                            "fixture-standard",
                            fixtures.resolve("standard/scripts"),
                            fixtures.resolve("standard/lich.db3"),
                        ),
                        FixtureCase("long-paths", "fixture-long-paths", fixtures.resolve("long-paths/scripts"), null),
                        FixtureCase(
                            "5000-entries",
                            "fixture-5000-entries",
                            create5000Scripts(Files.createDirectory(temp.resolve("5000"))),
                            null,
                        ),
                        FixtureCase(
                            "long-paths-5000-entries",
                            "fixture-long-paths-5000-entries",
                            createLongPath5000Scripts(Files.createDirectory(temp.resolve("long-5000"))),
                            null,
                        ),
                    )
                for (case in cases) {
                    val encoded =
                        LichVmProtocol.encodeStart(
                            startRequestFor(case.requestId, case.scripts, case.database),
                        )
                    val fixtureFile = fixtures.resolve("${case.name}/start.json")
                    if (write) {
                        Files.createDirectories(fixtureFile.parent)
                        Files.writeString(fixtureFile, encoded)
                    }
                    val published = Files.readString(fixtureFile)
                    assertSameWorkspace(workspaceOf(published), workspaceOf(encoded))
                }
            } finally {
                temp.toFile().deleteRecursively()
            }
        }

    @Test
    fun publishedFixturesExtractAndValidateForTheAgent() {
        val fixtures = fixtureDir()
        verifyStandard(fixtures.resolve("standard"))
        verifyLongPaths(fixtures.resolve("long-paths"))
        verify5000Entries(fixtures.resolve("5000-entries"))
        verifyLongPath5000Entries(fixtures.resolve("long-paths-5000-entries"))
    }

    @Test
    fun restoredEmptyDirectoryUnderIgnoredParentValidatesForTheAgent() =
        runBlocking {
            val temp = Files.createTempDirectory("lichvm-restored-empty-dir")
            try {
                val scripts = Files.createDirectory(temp.resolve("scripts"))
                Files.writeString(scripts.resolve(".lichvmignore"), "Visualizer/\n!Visualizer/Keep/\n")
                Files.createDirectories(scripts.resolve("Visualizer/Keep"))
                Files.writeString(scripts.resolve("Visualizer/ignored.lic"), "ignored")

                val request = startRequestFor("fixture-restored-empty-dir", scripts, null)
                val archive = ReferenceAgent.extractScripts(assertNotNull(request.scriptsTarGzBase64))
                assertWorkspaceShape(archive)
                assertEquals(2, archive.entryCount)
                assertEquals(setOf("scripts/Visualizer", "scripts/Visualizer/Keep"), workspaceDirectories(archive))
                assertTrue(archive.files.isEmpty())
            } finally {
                temp.toFile().deleteRecursively()
            }
        }

    private fun verifyStandard(dir: Path) {
        val start = Json.parseToJsonElement(Files.readString(dir.resolve("start.json"))).jsonObject
        assertEquals("start", start.getValue("type").jsonPrimitive.content)
        val scripts = requireString(start, "scripts_tar_gz_b64")
        val database = requireString(start, "lich_db3_b64")
        val archive = ReferenceAgent.extractScripts(scripts)
        assertWorkspaceShape(archive)
        assertEquals(3, archive.entryCount)
        assertEquals(0, archive.paxHeaders)
        assertSameFiles(sourceFiles(dir.resolve("scripts")).mapKeys { "scripts/${it.key}" }, workspaceFiles(archive))
        assertEquals(sourceDirectories(dir.resolve("scripts")).map { "scripts/$it" }.toSet(), workspaceDirectories(archive))
        assertContentEquals(Files.readAllBytes(dir.resolve("lich.db3")), ReferenceAgent.validateDatabase(database))
    }

    private fun verifyLongPaths(dir: Path) {
        val start = Json.parseToJsonElement(Files.readString(dir.resolve("start.json"))).jsonObject
        assertEquals("start", start.getValue("type").jsonPrimitive.content)
        assertFalse("lich_db3_b64" in start)
        val scripts = requireString(start, "scripts_tar_gz_b64")
        val archive = ReferenceAgent.extractScripts(scripts)
        assertWorkspaceShape(archive)
        assertEquals(3, archive.entryCount)
        assertTrue(archive.paxHeaders > 0, "long paths must exercise PAX headers")
        assertTrue(workspaceFiles(archive).keys.single { it.endsWith(".lic") && it.contains("/ddd") }.length > 100)
        assertSameFiles(sourceFiles(dir.resolve("scripts")).mapKeys { "scripts/${it.key}" }, workspaceFiles(archive))
        assertEquals(sourceDirectories(dir.resolve("scripts")).map { "scripts/$it" }.toSet(), workspaceDirectories(archive))
        assertTrue("scripts/unicode-é世界.lic" in workspaceFiles(archive))
    }

    private fun verify5000Entries(dir: Path) {
        val start = Json.parseToJsonElement(Files.readString(dir.resolve("start.json"))).jsonObject
        assertEquals("start", start.getValue("type").jsonPrimitive.content)
        assertFalse("lich_db3_b64" in start)
        val scripts = requireString(start, "scripts_tar_gz_b64")
        val archive = ReferenceAgent.extractScripts(scripts)
        assertWorkspaceShape(archive)
        assertEquals(LichVmUploadLimits.MAX_SCRIPT_ENTRIES, archive.entryCount)
        assertEquals(0, archive.paxHeaders)
        val expectedFiles =
            buildMap {
                repeat(ROOT_FILE_COUNT) { index ->
                    put("scripts/${rootScriptName(index)}", ByteArray(0))
                }
                put("scripts/nested/inside.lic", NESTED_SCRIPT_CONTENT.encodeToByteArray())
            }
        assertSameFiles(expectedFiles, workspaceFiles(archive))
        assertEquals(setOf("scripts/nested"), workspaceDirectories(archive))
    }

    private fun verifyLongPath5000Entries(dir: Path) {
        val start = Json.parseToJsonElement(Files.readString(dir.resolve("start.json"))).jsonObject
        assertEquals("start", start.getValue("type").jsonPrimitive.content)
        assertFalse("lich_db3_b64" in start)
        val scripts = requireString(start, "scripts_tar_gz_b64")
        val archive = ReferenceAgent.extractScripts(scripts)
        assertWorkspaceShape(archive)
        assertEquals(LichVmUploadLimits.MAX_SCRIPT_ENTRIES, archive.entryCount)
        assertTrue(archive.paxHeaders > 0, "combined fixture must exercise PAX headers at the entry limit")
        val expectedFiles =
            buildMap {
                repeat(ROOT_FILE_COUNT) { index ->
                    put("scripts/${rootScriptName(index)}", ByteArray(0))
                }
                put("scripts/$LONG_DIRECTORY/$LONG_SCRIPT_NAME", NESTED_SCRIPT_CONTENT.encodeToByteArray())
            }
        assertSameFiles(expectedFiles, workspaceFiles(archive))
        assertEquals(setOf("scripts/$LONG_DIRECTORY"), workspaceDirectories(archive))
        assertTrue(
            workspaceFiles(archive).keys.any { it.length > 100 && it.contains("/$LONG_DIRECTORY/") },
            "combined fixture must contain a path that needs PAX metadata",
        )
    }

    private fun assertWorkspaceShape(archive: ExtractedArchive) {
        val paths = workspaceFiles(archive).keys + workspaceDirectories(archive)
        assertTrue(paths.none { it == "scripts/scripts" || it.startsWith("scripts/scripts/") })
        for (path in paths) {
            assertFalse(path.startsWith("/"), path)
            assertFalse('\\' in path, path)
            assertFalse(path.split('/').any { it.isEmpty() || it == "." || it == ".." }, path)
        }
        ReferenceAgent.validateWorkspaceOverlap(archive)
    }

    private fun assertSameWorkspace(
        expected: AgentWorkspace,
        actual: AgentWorkspace,
    ) {
        if (expected.archive == null || actual.archive == null) {
            assertEquals(expected.archive == null, actual.archive == null)
        } else {
            assertEquals(expected.archive.entryCount, actual.archive.entryCount)
            assertEquals(expected.archive.paxHeaders, actual.archive.paxHeaders)
            assertEquals(expected.archive.directories, actual.archive.directories)
            assertSameFiles(expected.archive.files, actual.archive.files)
        }
        if (expected.database == null || actual.database == null) {
            assertEquals(expected.database == null, actual.database == null)
        } else {
            assertContentEquals(expected.database, actual.database)
        }
    }

    private fun assertSameFiles(
        expected: Map<String, ByteArray>,
        actual: Map<String, ByteArray>,
    ) {
        assertEquals(expected.keys, actual.keys)
        for (key in expected.keys) {
            assertContentEquals(expected.getValue(key), actual.getValue(key), key)
        }
    }

    private fun workspaceFiles(archive: ExtractedArchive): Map<String, ByteArray> = archive.files.mapKeys { "scripts/${it.key}" }

    private fun workspaceDirectories(archive: ExtractedArchive): Set<String> = archive.directories.map { "scripts/$it" }.toSet()

    private suspend fun startRequestFor(
        requestId: String,
        scripts: Path,
        database: Path?,
    ): LichVmStartRequest {
        val uploads =
            JvmLichVmUploadPreparer(Dispatchers.IO).prepare(
                LichVmUploadSettings(
                    uploadScripts = true,
                    uploadDatabase = database != null,
                    scriptsDirectory = scripts.toString(),
                    databasePath = database?.toString(),
                ),
            )
        return LichVmStartRequest(
            requestId = requestId,
            characters =
                listOf(
                    LichVmCharacter(
                        name = "Aether",
                        gameCode = "GS3",
                        frontend = "stormfront",
                        sal = listOf("GAME=GS3", "KEY=fixture-key"),
                    ),
                ),
            scriptsTarGzBase64 = uploads.scriptsTarGzB64,
            lichDb3Base64 = uploads.lichDb3B64,
        )
    }

    private fun workspaceOf(startJson: String): AgentWorkspace {
        val json = Json.parseToJsonElement(startJson).jsonObject
        val scripts = optionalString(json, "scripts_tar_gz_b64")
        val database = optionalString(json, "lich_db3_b64")
        return AgentWorkspace(
            archive = scripts?.let { ReferenceAgent.extractScripts(it) },
            database = database?.let { ReferenceAgent.validateDatabase(it) },
        )
    }

    private fun requireString(
        json: JsonObject,
        key: String,
    ): String = assertNotNull(optionalString(json, key), "missing $key")

    private fun optionalString(
        json: JsonObject,
        key: String,
    ): String? {
        val value = json[key] ?: return null
        val primitive = assertNotNull(value as? JsonPrimitive, "$key must be a JSON string")
        assertTrue(primitive.isString, "$key must be a JSON string, not null or a number")
        return primitive.content
    }

    private fun create5000Scripts(parent: Path): Path {
        val scripts = Files.createDirectory(parent.resolve("scripts"))
        repeat(ROOT_FILE_COUNT) { index ->
            Files.createFile(scripts.resolve(rootScriptName(index)))
        }
        val nested = Files.createDirectory(scripts.resolve("nested"))
        Files.writeString(nested.resolve("inside.lic"), NESTED_SCRIPT_CONTENT)
        return scripts
    }

    private fun createLongPath5000Scripts(parent: Path): Path {
        val scripts = Files.createDirectory(parent.resolve("scripts"))
        repeat(ROOT_FILE_COUNT) { index ->
            Files.createFile(scripts.resolve(rootScriptName(index)))
        }
        val nested = Files.createDirectory(scripts.resolve(LONG_DIRECTORY))
        Files.writeString(nested.resolve(LONG_SCRIPT_NAME), NESTED_SCRIPT_CONTENT)
        return scripts
    }

    private fun rootScriptName(index: Int): String = "${index.toString().padStart(4, '0')}.lic"

    private fun sourceFiles(root: Path): Map<String, ByteArray> {
        Files.walk(root).use { paths ->
            return paths
                .filter { Files.isRegularFile(it) }
                .toList()
                .associate { path ->
                    root.relativize(path).joinToString("/") { it.toString() } to Files.readAllBytes(path)
                }
        }
    }

    private fun sourceDirectories(root: Path): Set<String> {
        Files.walk(root).use { paths ->
            return paths
                .filter { Files.isDirectory(it) && it != root }
                .toList()
                .map { path -> root.relativize(path).joinToString("/") { it.toString() } }
                .toSet()
        }
    }

    private fun fixtureDir(): Path = repoRoot().resolve("fixtures/lichvm-uploads")

    private fun repoRoot(): Path {
        var dir: Path? = Paths.get("").toAbsolutePath()
        while (dir != null) {
            if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir
            dir = dir.parent
        }
        error("Could not locate the repository root from ${Paths.get("").toAbsolutePath()}")
    }

    private class FixtureCase(
        val name: String,
        val requestId: String,
        val scripts: Path,
        val database: Path?,
    )

    private class AgentWorkspace(
        val archive: ExtractedArchive?,
        val database: ByteArray?,
    )

    private companion object {
        const val ROOT_FILE_COUNT = 4998
        const val NESTED_SCRIPT_CONTENT = "echo 'inside'\n"
        val LONG_DIRECTORY = "d".repeat(60)
        val LONG_SCRIPT_NAME = "f".repeat(80) + ".lic"
    }
}

private class ExtractedArchive(
    val files: Map<String, ByteArray>,
    val directories: Set<String>,
    val entryCount: Int,
    val paxHeaders: Int,
)

/** Reference implementation of the agent's upload extraction and database validation contract. */
private object ReferenceAgent {
    private val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()

    fun extractScripts(base64: String): ExtractedArchive {
        require(base64.isNotEmpty() && base64.none { it.isWhitespace() }) { "invalid Base64 payload" }
        val compressed = Base64.getDecoder().decode(base64)
        val bytes =
            GZIPInputStream(ByteArrayInputStream(compressed)).use {
                it.readBytes()
            }
        val files = mutableMapOf<String, ByteArray>()
        val directories = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        var offset = 0
        var entryCount = 0
        var paxHeaders = 0
        var pendingPath: String? = null
        while (offset + 512 <= bytes.size) {
            val header = bytes.copyOfRange(offset, offset + 512)
            offset += 512
            if (header.all { it == 0.toByte() }) break
            verifyChecksum(header)
            val name = field(header, 0, 100)
            val size = parseOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val prefix = field(header, 345, 155)
            val contentLength = size.toInt()
            require(contentLength >= 0 && offset + contentLength <= bytes.size) { "truncated tar entry: $name" }
            val content = bytes.copyOfRange(offset, offset + contentLength)
            offset += ((size + 511) / 512).toInt() * 512
            when (type) {
                'x' -> {
                    paxHeaders++
                    parsePax(content)["path"]?.let { pendingPath = it }
                }

                'g' -> {
                    paxHeaders++
                }

                'L' -> {
                    paxHeaders++
                    pendingPath = content.toString(Charsets.UTF_8).trimEnd('\u0000')
                }

                '0', '\u0000', '5' -> {
                    val rawName = pendingPath ?: if (prefix.isEmpty()) name else "$prefix/$name"
                    pendingPath = null
                    require(rawName.startsWith("./")) { "archive path is not normalized: $rawName" }
                    require('\u0000' !in rawName && '\\' !in rawName) { "unsafe archive path: $rawName" }
                    val body = rawName.substring(2)
                    val isDirectory = type == '5' || rawName.endsWith("/")
                    require(body.isNotEmpty()) { "empty archive path" }
                    val segments = body.trimEnd('/').split('/')
                    require(segments.none { it.isEmpty() || it == "." || it == ".." }) { "unsafe archive path: $rawName" }
                    val path = segments.joinToString("/")
                    require(seen.add(path)) { "duplicate archive path: $path" }
                    entryCount++
                    if (isDirectory) {
                        require(content.isEmpty()) { "directory entry has content: $path" }
                        directories += path
                    } else {
                        files[path] = content
                    }
                }

                else -> {
                    error("unsupported tar entry type '$type' for $name")
                }
            }
        }
        require(pendingPath == null) { "dangling PAX path" }
        require(offset == bytes.size || bytes.drop(offset).all { it == 0.toByte() }) { "trailing tar data" }
        return ExtractedArchive(files, directories, entryCount, paxHeaders)
    }

    fun validateDatabase(base64: String): ByteArray {
        require(base64.isNotEmpty() && base64.none { it.isWhitespace() }) { "invalid Base64 payload" }
        val bytes = Base64.getDecoder().decode(base64)
        require(bytes.size <= LichVmUploadLimits.MAX_DATABASE_BYTES) { "database exceeds the upload limit" }
        require(bytes.size >= SQLITE_HEADER.size && SQLITE_HEADER.indices.all { bytes[it] == SQLITE_HEADER[it] }) {
            "invalid SQLite header"
        }
        return bytes
    }

    fun validateWorkspaceOverlap(archive: ExtractedArchive) {
        val all = archive.files.keys + archive.directories
        for (path in all) {
            var current = path.substringBeforeLast('/', "")
            while (current.isNotEmpty()) {
                require(current in archive.directories || current in archive.files) { "missing parent directory: $current" }
                require(current !in archive.files) { "file and directory conflict: $current" }
                current = current.substringBeforeLast('/', "")
            }
        }
    }

    private fun verifyChecksum(header: ByteArray) {
        val expected = parseOctal(header, 148, 8)
        var sum = 0L
        for (index in header.indices) {
            sum += if (index in 148..155) 32 else (header[index].toInt() and 0xff)
        }
        require(sum == expected) { "tar header checksum mismatch: expected $expected, got $sum" }
    }

    private fun parseOctal(
        bytes: ByteArray,
        start: Int,
        length: Int,
    ): Long {
        val text = field(bytes, start, length).trim()
        if (text.isEmpty()) return 0L
        return text.toLong(8)
    }

    private fun field(
        bytes: ByteArray,
        start: Int,
        length: Int,
    ): String = String(bytes, start, length, Charsets.UTF_8).substringBefore('\u0000')

    private fun parsePax(bytes: ByteArray): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var offset = 0
        while (offset < bytes.size) {
            val space = bytes.indexOf(' '.code.toByte(), offset)
            require(space > offset) { "malformed PAX record" }
            val length = String(bytes, offset, space - offset, Charsets.UTF_8).toInt()
            val end = offset + length
            require(end <= bytes.size && bytes[end - 1] == '\n'.code.toByte()) { "malformed PAX record length" }
            val equals = bytes.indexOf('='.code.toByte(), space + 1)
            require(equals > space && equals < end - 1) { "malformed PAX key/value" }
            val key = String(bytes, space + 1, equals - space - 1, Charsets.UTF_8)
            val value = String(bytes, equals + 1, end - equals - 2, Charsets.UTF_8)
            result[key] = value
            offset = end
        }
        return result
    }

    private fun ByteArray.indexOf(
        value: Byte,
        from: Int,
    ): Int {
        for (index in from until size) {
            if (this[index] == value) return index
        }
        return -1
    }
}
