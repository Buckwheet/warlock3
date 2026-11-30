package warlockfe.warlock3.app

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsSizeCapTest {
    private fun makeBundle(
        dir: java.io.File,
        name: String,
        bytes: Int,
    ): java.io.File {
        val bundle = java.io.File(dir, name)
        bundle.mkdirs()
        java.io.File(bundle, "file.bin").writeBytes(ByteArray(bytes))
        return bundle
    }

    @Test
    fun `a diag directory at exactly the cap keeps every bundle`() {
        val dir = Files.createTempDirectory("diagnostics-size-cap-test").toFile()
        try {
            makeBundle(dir, "0001-a", 10)
            makeBundle(dir, "0002-b", 10)
            val deleted = enforceDiagnosticsCap(dir, maxBytes = 20)
            assertTrue(deleted.isEmpty())
            assertTrue(java.io.File(dir, "0001-a").exists())
            assertTrue(java.io.File(dir, "0002-b").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `one byte over the cap deletes the oldest bundle first`() {
        val dir = Files.createTempDirectory("diagnostics-size-cap-test").toFile()
        try {
            makeBundle(dir, "0001-a", 10)
            makeBundle(dir, "0002-b", 10)
            makeBundle(dir, "0003-c", 10)
            val deleted = enforceDiagnosticsCap(dir, maxBytes = 20)
            assertEquals(listOf("0001-a"), deleted)
            assertFalse(java.io.File(dir, "0001-a").exists())
            assertTrue(java.io.File(dir, "0002-b").exists())
            assertTrue(java.io.File(dir, "0003-c").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the oldest bundle is chosen by name, not by modification time`() {
        val dir = Files.createTempDirectory("diagnostics-size-cap-test").toFile()
        try {
            makeBundle(dir, "0003-c", 10)
            makeBundle(dir, "0001-a", 10)
            makeBundle(dir, "0002-b", 10)
            val deleted = enforceDiagnosticsCap(dir, maxBytes = 20)
            assertEquals(listOf("0001-a"), deleted)
            assertFalse(java.io.File(dir, "0001-a").exists())
            assertTrue(java.io.File(dir, "0002-b").exists())
            assertTrue(java.io.File(dir, "0003-c").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the newest bundle is deleted too when it alone exceeds the cap`() {
        val dir = Files.createTempDirectory("diagnostics-size-cap-test").toFile()
        try {
            makeBundle(dir, "0001-a", 10)
            val deleted = enforceDiagnosticsCap(dir, maxBytes = 5)
            assertEquals(listOf("0001-a"), deleted)
            assertFalse(java.io.File(dir, "0001-a").exists())
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a loose file in diag is neither counted nor deleted`() {
        val dir = Files.createTempDirectory("diagnostics-size-cap-test").toFile()
        try {
            makeBundle(dir, "0001-a", 10)
            makeBundle(dir, "0002-b", 10)
            java.io.File(dir, "notes.txt").writeText("keep me")
            val deleted = enforceDiagnosticsCap(dir, maxBytes = 10)
            assertEquals(listOf("0001-a"), deleted)
            assertTrue(java.io.File(dir, "notes.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a missing diag directory is not an error`() {
        val dir = java.io.File(Files.createTempDirectory("diagnostics-size-cap-test").toFile(), "nope")
        assertEquals(emptyList(), enforceDiagnosticsCap(dir, maxBytes = 20))
    }
}
