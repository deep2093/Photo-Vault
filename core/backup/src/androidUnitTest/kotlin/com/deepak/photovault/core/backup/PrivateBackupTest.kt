package com.deepak.photovault.core.backup

import com.deepak.photovault.core.crypto.KeyContext
import com.deepak.photovault.core.crypto.MemberKeys
import com.deepak.photovault.core.drive.BytesSource
import com.deepak.photovault.core.drive.MemoryDrive
import com.deepak.photovault.core.media.MediaItem
import com.deepak.photovault.core.media.MediaType
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val USER = "user-0001"
private const val PHONE = "phone-0000001"
private const val OCT_15 = 1_792_058_400_000L

class PrivateBackupTest {
    private val drive = MemoryDrive()
    private var clock = OCT_15
    private val files = mutableMapOf<Long, ByteArray>()
    private val context = KeyContext("house-1", USER)
    private val vault = TinkVault(MemberKeys.generate(), context)

    /** Each note gets its own time, as in real use (notes with the same time have no fixed order). */
    private fun tick(): Long { clock += 1000; return clock }

    private val reader = object : MediaReader {
        override suspend fun open(item: MediaItem, storageSaver: Boolean): PreparedFile {
            val bytes = files.getValue(item.id)
            return PreparedFile(BytesSource(bytes), item.displayName, item.mimeType, bytes.size.toLong(), compressed = false)
        }

        override suspend fun thumbnail(item: MediaItem) = "thumb-${item.id}".encodeToByteArray()
    }

    private fun photo(id: Long, name: String, size: Int): MediaItem {
        files[id] = ByteArray(size) { ((it * 7 + id) % 251).toByte() }
        return MediaItem(
            id = id, uri = "content://$id", type = MediaType.PHOTO, displayName = name, takenAtMillis = OCT_15,
            sizeBytes = size.toLong(), width = 10, height = 10, albumId = "camera", albumName = "Camera", mimeType = "image/jpeg",
        )
    }

    private fun engine(v: PrivateVault? = vault, index: BackupIndex = MemoryBackupIndex()) =
        BackupEngine(drive, USER, PHONE, reader, index, { clock++ }, TimeZone.UTC, vault = v)

    private suspend fun backUp(vararg items: MediaItem) =
        engine().run(items.toList(), BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)

    @Test
    fun nothingReadableLandsOnTheDrive() = runTest {
        val result = backUp(photo(1, "SECRET_NAME.jpg", 2_500_000))
        assertTrue(result.succeeded, result.failureMessage)
        val all = drive.allFiles()
        assertTrue(all.none { "SECRET_NAME" in it }, all.toString())
        assertTrue(all.none { it.endsWith(".part") })
        assertTrue(all.any { it.startsWith("users/$USER/objects/") && it.endsWith(".pxo") })
        assertTrue(all.any { it.startsWith("users/$USER/thumbs/") && it.endsWith(".pxt") })
        assertTrue(all.any { it.startsWith("users/$USER/manifests/$PHONE/") && it.endsWith(".pxm") })
        val raw = drive.read(all.first { it.endsWith(".pxm") }).decodeToString()
        assertFalse("SECRET_NAME" in raw)
    }

    @Test
    fun catalogAndRestoreWorkWithTheKeyAndNotWithout() = runTest {
        backUp(photo(1, "IMG_1.jpg", 3_000_000), photo(2, "IMG_2.jpg", 10))
        val records = BackupCatalog(drive, USER, vault).records()
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg"), records.map { it.originalName }.toSet())
        assertTrue(records.all { it.encrypted })
        // Without the key nothing in the manifests can be read.
        assertTrue(BackupCatalog(drive, USER).records().isEmpty())
        assertTrue(BackupCatalog(drive, USER, TinkVault(MemberKeys.generate(), context)).records().isEmpty())

        val wanted = records.single { it.originalName == "IMG_1.jpg" }
        val got = java.io.ByteArrayOutputStream()
        val writer = object : MediaWriter {
            override fun begin(record: BackupRecord) = object : RestoreTarget {
                override fun write(bytes: ByteArray, length: Int) = got.write(bytes, 0, length)
                override fun commit() = Unit
                override fun abort() = Unit
            }
        }
        val result = RestoreEngine(drive, USER, vault = vault).restore(listOf(wanted), writer)
        assertEquals(1, result.restored)
        assertTrue(files[1]!!.contentEquals(got.toByteArray()))
    }

    @Test
    fun aChangedFileIsNeverRestored() = runTest {
        backUp(photo(1, "IMG_1.jpg", 1_200_000))
        val record = BackupCatalog(drive, USER, vault).records().single()
        val bytes = drive.read(record.drivePath)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()
        drive.delete(record.drivePath)
        drive.createNew(record.drivePath, bytes)
        var committed = 0
        val writer = object : MediaWriter {
            override fun begin(record: BackupRecord) = object : RestoreTarget {
                override fun write(bytes: ByteArray, length: Int) = Unit
                override fun commit() { committed++ }
                override fun abort() = Unit
            }
        }
        val result = RestoreEngine(drive, USER, vault = vault).restore(listOf(record), writer)
        assertEquals(0, committed)
        assertEquals(1, result.failed)
    }

    @Test
    fun decryptingSomeoneElsesFileFailsTheCheck() = runTest {
        backUp(photo(1, "IMG_1.jpg", 50_000))
        val record = BackupCatalog(drive, USER, vault).records().single()
        val other = TinkVault(MemberKeys.generate(), context)
        assertFailsWith<ObjectAuthenticationFailed> { other.decryptFile(drive, record.drivePath) { _, _ -> } }
    }

    @Test
    fun goingBackToNormalStillCountsPrivateBackupsWhileTheKeyIsHere() = runTest {
        val index = MemoryBackupIndex()
        val items = listOf(photo(1, "IMG_1.jpg", 4_000), photo(2, "IMG_2.jpg", 4_000))
        suspend fun normal() = BackupEngine(drive, USER, PHONE, reader, index, { clock++ }, TimeZone.UTC, catalog = { BackupCatalog(drive, USER, vault) })
            .run(items, BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)
        engine(index = index).run(items, BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)
        assertEquals(0, normal().uploaded)
        // Deleted from the drive on their other phone: this one notices, and sends it again as a normal picture.
        val catalog = BackupCatalog(drive, USER, vault)
        catalog.trash(catalog.records().filter { it.originalName == "IMG_2.jpg" }, "phone-2", tick())
        assertEquals(1, normal().uploaded)
        assertEquals(setOf("IMG_1.jpg" to true, "IMG_2.jpg" to false), catalog.records().map { it.originalName to it.encrypted }.toSet())
    }

    @Test
    fun sameBackupIsNotRepeatedAndTrashKeepsNamesHidden() = runTest {
        val index = MemoryBackupIndex()
        val item = photo(1, "IMG_1.jpg", 40_000)
        engine(index = index).run(listOf(item), BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)
        val second = engine(index = index).run(listOf(item), BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)
        assertEquals(0, second.uploaded)

        val catalog = BackupCatalog(drive, USER, vault)
        val record = catalog.records().single()
        catalog.trash(listOf(record), PHONE, tick())
        assertTrue(catalog.records().isEmpty())
        val trashed = catalog.trashed().single()
        assertTrue(drive.allFiles().none { "IMG_1" in it })
        assertNotNull(PrivatePaths.thumbFor(trashed.trashPath))
        assertTrue(drive.exists(PrivatePaths.thumbFor(trashed.trashPath)!!))
        // Nobody without the key sees the trash notes.
        assertTrue(BackupCatalog(drive, USER).trashed().isEmpty())

        catalog.restore(listOf(trashed), PHONE, tick())
        assertEquals(1, catalog.records().size)
        assertTrue(drive.exists(record.drivePath))
        assertTrue(catalog.trashed().isEmpty())

        catalog.trash(catalog.records(), PHONE, tick())
        catalog.deleteForever(catalog.trashed())
        assertTrue(drive.allFiles().none { it.endsWith(".pxo") || it.endsWith(".pxt") || it.contains("/trash/") }, drive.allFiles().toString())
    }

    @Test
    fun freeUpSpaceChecksPrivateCopiesByDecrypting() = runTest {
        val item = photo(1, "IMG_1.jpg", 40_000)
        val index = MemoryBackupIndex()
        val e = engine(index = index)
        e.run(listOf(item), BackupSettings(), 100_000_000_000L, BackupTrigger.MANUAL)
        val rec = index.records.single()
        assertTrue(rec.encrypted)
        val ready = listOf(FreeUpSpace.Ready(item, rec))
        assertEquals(1, e.verifyForRemoval(ready).first.size)
        // A record that doesn't match the decrypted bytes fails.
        assertEquals(1, e.verifyForRemoval(listOf(FreeUpSpace.Ready(item, rec.copy(sha256 = "0".repeat(64))))).second)
        // A damaged drive file fails.
        val stored = drive.allFiles().first { it.endsWith(".pxo") }
        drive.delete(stored)
        assertEquals(1, e.verifyForRemoval(ready).second)
    }

    // ---- Private made normal (Phase 10A, 16 Nov) ----

    private fun converter() = PrivateToNormal(drive, USER, PHONE, vault, { tick() }, TimeZone.UTC)

    @Test
    fun privateBackupsBecomeNormalPicturesAnyoneCanRead() = runTest {
        backUp(photo(1, "IMG_1.jpg", 2_500_000), photo(2, "IMG_2.jpg", 10))
        val before = BackupCatalog(drive, USER, vault).records()
        val result = converter().run()
        assertEquals(PrivateToNormal.Result(converted = 2, failed = 0, left = 0), result)
        assertTrue(result.finished)
        // Readable without the key now, as ordinary files in the albums, byte for byte the same.
        val records = BackupCatalog(drive, USER).records()
        assertEquals(setOf("users/$USER/albums/Camera/2026/10/IMG_1.jpg", "users/$USER/albums/Camera/2026/10/IMG_2.jpg"), records.map { it.drivePath }.toSet())
        assertTrue(records.none { it.encrypted })
        assertTrue(files[1]!!.contentEquals(drive.read("users/$USER/albums/Camera/2026/10/IMG_1.jpg")))
        // Everything else about each backup is kept (which photo it is, checksum, date).
        assertEquals(before.map { Triple(it.key, it.sha256, it.takenAtMillis) }.toSet(), records.map { Triple(it.key, it.sha256, it.takenAtMillis) }.toSet())
        // The private files and their previews are gone; normal previews took their place.
        val all = drive.allFiles()
        assertTrue(all.none { it.endsWith(".pxo") || it.endsWith(".pxt") || it.endsWith(".part") }, all.toString())
        assertEquals("thumb-1", drive.read("users/$USER/thumbs/Camera/2026/10/IMG_1.jpg.jpg").decodeToString())
        // The key-holder sees the same two, and there is nothing left to do.
        assertEquals(2, BackupCatalog(drive, USER, vault).records().size)
        assertEquals(PrivateToNormal.Result(0, 0, 0), converter().run())
    }

    @Test
    fun aDamagedPrivateFileStaysPrivateAndTheRestStillConvert() = runTest {
        backUp(photo(1, "IMG_1.jpg", 1_200_000), photo(2, "IMG_2.jpg", 500))
        val bad = BackupCatalog(drive, USER, vault).records().single { it.originalName == "IMG_1.jpg" }
        val bytes = drive.read(bad.drivePath)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()
        drive.delete(bad.drivePath)
        drive.createNew(bad.drivePath, bytes)
        val result = converter().run()
        assertEquals(PrivateToNormal.Result(converted = 1, failed = 1, left = 0), result)
        assertFalse(result.finished)
        val records = BackupCatalog(drive, USER, vault).records()
        assertEquals(true, records.single { it.originalName == "IMG_1.jpg" }.encrypted)
        assertEquals(false, records.single { it.drivePath.endsWith("IMG_2.jpg") }.encrypted)
        assertTrue(drive.exists(bad.drivePath))
        assertTrue(drive.allFiles().none { it.endsWith(".part") })
    }

    @Test
    fun stoppingPartWayLosesNothingAndGoingOnDoesNotDoubleAnything() = runTest {
        backUp(photo(1, "IMG_1.jpg", 4000), photo(2, "IMG_2.jpg", 5000), photo(3, "IMG_3.jpg", 6000))
        val first = converter().run(limit = 1)
        assertEquals(1, first.converted)
        assertEquals(2, first.left)
        assertEquals(3, BackupCatalog(drive, USER, vault).records().size)
        val second = converter().run()
        assertEquals(PrivateToNormal.Result(2, 0, 0), second)
        val records = BackupCatalog(drive, USER).records()
        assertEquals(3, records.size)
        assertEquals(3, drive.allFiles().count { it.startsWith("users/$USER/albums/") })
    }

    @Test
    fun privateFilesLeftByAStopAfterTheListAreDeletedNextTime() = runTest {
        backUp(photo(1, "IMG_1.jpg", 3000), photo(2, "IMG_2.jpg", 4000))
        // The phone switches off after the list is written, before the private files are deleted (17 Nov, A7).
        val stopped = object : com.deepak.photovault.core.drive.DriveFileSystem by drive {
            override suspend fun delete(path: String) {
                if (path.endsWith(".pxo") || path.endsWith(".pxt")) throw java.io.IOException("switched off")
                drive.delete(path)
            }
        }
        assertEquals(2, PrivateToNormal(stopped, USER, PHONE, vault, { tick() }, TimeZone.UTC).run().converted)
        assertEquals(2, drive.allFiles().count { it.endsWith(".pxo") })
        // Nothing lists them any more; the next run deletes them and changes nothing else.
        assertEquals(PrivateToNormal.Result(0, 0, 0), converter().run())
        assertTrue(drive.allFiles().none { it.endsWith(".pxo") || it.endsWith(".pxt") }, drive.allFiles().toString())
        assertEquals(2, BackupCatalog(drive, USER).records().size)
        assertEquals(2, drive.allFiles().count { it.startsWith("users/$USER/albums/") })
    }

    @Test
    fun aRunClearsThisPhonesHalfWrittenFilesButNotAnotherPhones() = runTest {
        backUp(photo(1, "IMG_1.jpg", 3000))
        val incoming = "users/$USER/${BackupEngine.INCOMING}"
        drive.createNew("$incoming/$PHONE-left.part", ByteArray(10))
        drive.createNew("$incoming/other-phone-busy.part", ByteArray(10))
        converter().run()
        assertFalse(drive.exists("$incoming/$PHONE-left.part"))
        assertTrue(drive.exists("$incoming/other-phone-busy.part"))
    }

    @Test
    fun aPrivateFileStillListedIsNeverTouchedByTheClearUp() = runTest {
        backUp(photo(1, "IMG_1.jpg", 3000), photo(2, "IMG_2.jpg", 4000))
        // One converted, one still private: the clear-up on the next run must leave the private one alone.
        converter().run(limit = 1)
        val stillPrivate = BackupCatalog(drive, USER, vault).records().single { it.encrypted }
        converter().run(limit = 0)
        assertTrue(drive.exists(stillPrivate.drivePath))
    }
}
