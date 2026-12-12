package com.nodeseek.app.data.local

import android.content.Context
import android.content.ContextWrapper
import com.nodeseek.app.data.backup.BackupRestoreJournalEntry
import com.nodeseek.app.data.backup.FileBackupRestoreJournalStore
import com.nodeseek.app.domain.backup.AppSettingsBackupDto
import com.nodeseek.app.domain.backup.BlocklistBackupDto
import com.nodeseek.app.domain.backup.NodePulseBackupBundle
import com.nodeseek.app.domain.backup.RadarBackupDto
import com.nodeseek.app.domain.backup.RestoreStrategy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

class SettingsSecretCipherAndJournalTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("cipher_and_journal_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun testContextWithDirs(baseDir: File): Context {
        val noBackupDir = File(baseDir, "no_backup").apply { mkdirs() }
        val filesDir = File(baseDir, "files").apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = noBackupDir
            override fun getFilesDir(): File = filesDir
        }
    }

    @Test
    fun `SettingsSecretCipherFactory returns shared singleton per app directory`() {
        val ctx = testContextWithDirs(File(tempDir, "app_singleton"))
        val first = SettingsSecretCipherFactory.createDefault(ctx)
        val second = SettingsSecretCipherFactory.createDefault(ctx)
        assertSame("Expected shared cipher singleton for the same app directory", first, second)
    }

    @Test
    fun `CompositeSettingsSecretCipher retries Keystore lazily after transient failure`() {
        val keystoreAvailable = AtomicBoolean(false)
        val keyFile = File(tempDir, ".anode_settings_secret_sw.key")
        val simulatedKeystoreDelegate = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val flakyKeystore = object : SettingsSecretCipher {
            override fun encrypt(plainText: String): String {
                if (!keystoreAvailable.get()) {
                    throw IllegalStateException("Transient AndroidKeyStore unavailable")
                }
                val sw = simulatedKeystoreDelegate.encrypt(plainText)
                return SettingsSecretCipher.PREFIX_AKS + sw.removePrefix(SettingsSecretCipher.PREFIX_SW)
            }

            override fun decrypt(storedValue: String): String {
                if (!keystoreAvailable.get()) return ""
                if (!storedValue.startsWith(SettingsSecretCipher.PREFIX_AKS)) return ""
                val sw = SettingsSecretCipher.PREFIX_SW + storedValue.removePrefix(SettingsSecretCipher.PREFIX_AKS)
                return simulatedKeystoreDelegate.decrypt(sw)
            }
        }

        val composite = SettingsSecretCipherFactory.createForFallbackKeyFile(
            keyFile = keyFile,
            keystoreCipher = flakyKeystore,
        )

        // Call 1: Keystore transiently unavailable -> falls back to persistent file key (v1:sw:)
        val swCiphertext = composite.encrypt("secret_during_boot_outage")
        assertTrue(swCiphertext.startsWith(SettingsSecretCipher.PREFIX_SW))
        assertTrue("Fallback key file must be persisted on disk", keyFile.isFile)
        assertEquals("secret_during_boot_outage", composite.decrypt(swCiphertext))

        // Call 2: Keystore recovers -> MUST lazily retry and use Keystore (v1:aks:) instead of staying locked to null!
        keystoreAvailable.set(true)
        val aksCiphertext = composite.encrypt("secret_after_recovery")
        assertTrue(
            "Expected Keystore lazy recovery to emit v1:aks: ciphertext, got $aksCiphertext",
            aksCiphertext.startsWith(SettingsSecretCipher.PREFIX_AKS),
        )
        assertEquals("secret_after_recovery", composite.decrypt(aksCiphertext))
        // Previously encrypted v1:sw: ciphertext remains decryptable too
        assertEquals("secret_during_boot_outage", composite.decrypt(swCiphertext))
    }

    @Test
    fun `loadOrCreateFromFile never overwrites an existing corrupted key file and never falls back to volatile key`() {
        val keyFile = File(tempDir, ".anode_settings_secret_sw.key")
        val corruptedPayload = "NOT_VALID_BASE64_!!!_CORRUPTED"
        keyFile.writeText(corruptedPayload, Charsets.UTF_8)

        try {
            SoftwareSettingsSecretCipher.loadOrCreateFromFile(keyFile)
            fail("Expected IOException when existing key file cannot be decoded")
        } catch (_: IOException) {
            // Expected
        }
        assertEquals(
            "Existing key file MUST NOT be overwritten when read/decode fails",
            corruptedPayload,
            keyFile.readText(Charsets.UTF_8),
        )

        // Wrong byte length (16 bytes instead of 32 bytes) must also fail without overwriting
        val shortKeyBase64 = Base64.getEncoder().encodeToString(ByteArray(16) { 7 })
        keyFile.writeText(shortKeyBase64, Charsets.UTF_8)
        try {
            SoftwareSettingsSecretCipher.loadOrCreateFromFile(keyFile)
            fail("Expected IOException for truncated key file")
        } catch (_: IOException) {
            // Expected
        }
        assertEquals(shortKeyBase64, keyFile.readText(Charsets.UTF_8))

        // CompositeSettingsSecretCipher must NOT silently fall back to volatile random in-memory key!
        val failingKeystore = object : SettingsSecretCipher {
            override fun encrypt(plainText: String): String = throw IllegalStateException("Keystore down")
            override fun decrypt(storedValue: String): String = ""
        }
        val composite = SettingsSecretCipherFactory.createForFallbackKeyFile(
            keyFile = keyFile,
            keystoreCipher = failingKeystore,
        )
        try {
            composite.encrypt("do_not_lose_me")
            fail("Expected IllegalStateException instead of silent volatile-key fallback")
        } catch (_: IllegalStateException) {
            // Expected
        }
        assertEquals(shortKeyBase64, keyFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `FileBackupRestoreJournalStore preserves encrypted WAL journal when decryption fails and recovers once key returns`() =
        runBlocking {
            val journalFile = File(tempDir, FileBackupRestoreJournalStore.DEFAULT_JOURNAL_FILE_NAME)
            val realCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
            val writerStore = FileBackupRestoreJournalStore(
                journalFile = journalFile,
                journalCipher = realCipher,
            )
            val entry = BackupRestoreJournalEntry(
                journalId = "wal-preserve-001",
                createdAtEpochMillis = 1_765_000_000_000L,
                strategy = RestoreStrategy.OVERWRITE,
                preRestoreSnapshot = NodePulseBackupBundle(
                    schemaVersion = 1,
                    appVersion = "3.2.0",
                    exportedAtEpochMillis = 1_765_000_000_000L,
                    settings = AppSettingsBackupDto(),
                    radar = RadarBackupDto(),
                    blocklist = BlocklistBackupDto(),
                    bookmarks = emptyList(),
                    drafts = emptyList(),
                ),
                blocklistTargetUid = 101L,
            )
            writerStore.writePending(entry)
            assertTrue(journalFile.isFile)
            val persistedRaw = journalFile.readText(Charsets.UTF_8)
            assertTrue(persistedRaw.startsWith(SettingsSecretCipher.PREFIX_SW))

            // 1. Transient decryption failure (returns empty string) MUST throw IOException AND preserve journalFile!
            val brokenCipher = object : SettingsSecretCipher {
                override fun encrypt(plainText: String): String = throw UnsupportedOperationException()
                override fun decrypt(storedValue: String): String = ""
            }
            val brokenReader = FileBackupRestoreJournalStore(
                journalFile = journalFile,
                journalCipher = brokenCipher,
            )
            try {
                brokenReader.readPending()
                fail("Expected IOException when encrypted WAL journal fails to decrypt")
            } catch (_: IOException) {
                // Expected
            }
            assertTrue("WAL journal file MUST NOT be deleted on decryption failure", journalFile.isFile)
            assertEquals(persistedRaw, journalFile.readText(Charsets.UTF_8))

            // 2. Missing cipher on encrypted WAL journal MUST also throw IOException AND preserve journalFile!
            val noCipherReader = FileBackupRestoreJournalStore(
                journalFile = journalFile,
                journalCipher = null,
            )
            try {
                noCipherReader.readPending()
                fail("Expected IOException when cipher is null for encrypted WAL journal")
            } catch (_: IOException) {
                // Expected
            }
            assertTrue("WAL journal file MUST remain on disk when cipher is missing", journalFile.isFile)

            // 3. Once the real cipher recovers, readPending() succeeds cleanly!
            val recovered = writerStore.readPending()
            assertNotNull(recovered)
            assertEquals("wal-preserve-001", recovered!!.journalId)
            assertEquals(101L, recovered.blocklistTargetUid)
        }
}
