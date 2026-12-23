package com.gernalix.personalhub.core.database.capsules.backup

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupPrivateStagingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val id = "d023cbbb-14ac-48b7-8ec7-4cda0c74e688"
    private fun file(root: File, name: String) = File(root, name).apply { parentFile.mkdirs(); writeText("synthetic staging") }

    @Test fun removesOnlyKnownAbandonedBackupArtifactsRegardlessOfTimestamp() {
        val cache = temporary.newFolder("cache")
        val files = listOf("personalhub-bundle-123.zip", "complete-backup-import-456.tmp", "backup-readback-789.tmp",
            "retention-probe-42.tmp", "committed-archive-$id.sqlite", "backup-protection/transfer-456.age",
            "backup-protection/transfer-789.plain", "backup-protection/transfer-42.restored")
        val directories = listOf("bundle-$id", "database-bundle-$id", "restore-profiles-$id")
        files.forEach { file(cache, it).setLastModified(Long.MAX_VALUE / 2) }
        directories.forEach { file(cache, "$it/nested/data.db") }
        assertTrue(BackupPrivateStaging.cleanCache(cache))
        (files + directories).forEach { assertFalse(it, File(cache, it).exists()) }
        assertTrue(BackupPrivateStaging.cleanCache(cache))
    }

    @Test fun preservesUnrelatedCacheAndNamesThatDoNotProveOwnership() {
        val cache = temporary.newFolder("cache")
        val preserved = listOf("bundle-not-a-uuid/data.db", "bundle-$id-extra/data.db", "personalhub-bundle-user.zip",
            "complete-backup-import-user.tmp", "personalhub.db", "backup-protection/recovery-key.txt",
            "backup-protection/transfer-user.restored", "backup-protection/user-123.plain")
        preserved.forEach { file(cache, it) }
        assertTrue(BackupPrivateStaging.cleanCache(cache))
        preserved.forEach { assertEquals(it, "synthetic staging", File(cache, it).readText()) }
    }

    @Test fun neverTouchesDurableRecoveryPreimagesOrAcquiredFiles() {
        val app = temporary.newFolder("app")
        val cache = File(app, "cache").apply { mkdir() }
        val preserved = listOf("no_backup/bundle-restore/pending.json", "no_backup/bundle-restore/$id/before-main.db",
            "files/restored-attachments/$id/photo.bin", "files/personalhub-import.pending",
            "files/bundle-$id/data.db", "databases/personalhub.db")
        preserved.forEach { file(app, it) }
        file(cache, "bundle-$id/detached.db")
        assertTrue(BackupPrivateStaging.cleanCache(cache))
        preserved.forEach { assertEquals(it, "synthetic staging", File(app, it).readText()) }
    }

    @Test fun doesNotFollowLinksInsideOrInsteadOfOwnedStagingDirectories() {
        val cache = temporary.newFolder("cache")
        val outside = temporary.newFolder("outside")
        val kept = file(outside, "personalhub-bundle-123.zip")
        val nested = File(cache, "database-bundle-$id").apply { mkdir() }
        Files.createSymbolicLink(File(nested, "linked").toPath(), outside.toPath())
        Files.createSymbolicLink(File(cache, "bundle-$id").toPath(), outside.toPath())
        Files.createSymbolicLink(File(cache, "backup-protection").toPath(), outside.toPath())
        assertTrue(BackupPrivateStaging.cleanCache(cache))
        assertEquals("synthetic staging", kept.readText())
        assertFalse(nested.exists())
        assertFalse(Files.exists(File(cache, "bundle-$id").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun missingCacheIsAlreadyCleanAndDoesNotCreateIt() {
        val absent = File(temporary.root, "absent")
        assertTrue(BackupPrivateStaging.cleanCache(absent))
        assertFalse(absent.exists())
    }
}
