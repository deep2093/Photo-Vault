package com.deepak.photovault.ui.shell

import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.MemoryDrive
import com.deepak.photovault.core.household.DeletedPeople
import com.deepak.photovault.core.household.HouseholdStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DAY = 24L * 60 * 60 * 1000

/**
 * "Delete backup" when someone leaves, is removed or closes the family (A1, 11 Dec 2026: audit UX-201 and VER-002).
 * It used to delete every file at once, say it worked when deletes failed, and a blank ID in the family file widened it
 * to everyone's folder. Now the folder moves to Deleted people for 30 days, failures are reported and IDs are checked.
 */
class DeleteBackupTest {
    /** One phone's way into the shared drive: records deletes; deletes or folder moves fail on demand. */
    private class Disk(val inner: MemoryDrive) : DriveFileSystem by inner {
        val deleted = mutableListOf<String>()
        var failDelete: (String) -> Boolean = { false }
        var failMove = false

        /** The next folder move happens, but its reply is lost (a dropped connection). */
        var loseMoveReply = false

        override suspend fun delete(path: String) {
            if (failDelete(path)) throw IllegalStateException("connection dropped (test)")
            deleted += path
            inner.delete(path)
        }

        override suspend fun renameFolder(from: String, to: String): Boolean {
            if (failMove) throw IllegalStateException("folder in use (test)")
            val moved = inner.renameFolder(from, to)
            if (loseMoveReply) {
                loseMoveReply = false
                throw IllegalStateException("reply lost (test)")
            }
            return moved
        }
    }

    private class Phone(private val drive: DriveFileSystem, override val deviceId: String) : DrivePlatform {
        override val deviceName = "Phone $deviceId"
        var clock = 1_000_000L
        var saved: DriveConnection? = null
        var user: String? = null

        override fun loadConnection() = saved
        override fun saveConnection(connection: DriveConnection) { saved = connection }
        override fun forgetConnection() { saved = null }
        override suspend fun open(connection: DriveConnection): DriveFileSystem = drive
        override suspend fun discover(knownHost: String) = listOf("192.168.1.1")
        override fun rememberedUserId() = user
        override fun rememberUserId(userId: String?) { user = userId }
        override fun describe(error: Throwable) = "Problem: ${error.message}"
        override fun now() = clock
    }

    private val connection = DriveConnection(host = "192.168.1.1", share = "usb", username = "admin", password = "x")
    private val disk = MemoryDrive()
    private val ownerDisk = Disk(disk)
    private val ashaDisk = Disk(disk)
    private val ownerPhone = Phone(ownerDisk, "device-owner-1")
    private val owner = DriveState(ownerPhone)
    private val asha = DriveState(Phone(ashaDisk, "device-asha-2"))
    private var ashaId = ""

    /** The owner and Asha. Asha's backup is 5 photos that may exist nowhere else. */
    private suspend fun family() {
        owner.connect(connection)
        owner.createFamily("Owner", "4821")
        owner.updateSettings { it.copy(approveNewPhones = false) }
        asha.connect(connection)
        asha.join(newName = "Asha")
        ashaId = asha.joined!!.me.userId
        disk.mkdirs("users/$ashaId/albums/Camera/2026/10")
        for (i in 1..5) disk.createNew("users/$ashaId/albums/Camera/2026/10/IMG_$i.jpg", ByteArray(100) { i.toByte() })
        owner.refresh()
    }

    private suspend fun photosOf(userId: String) = disk.allFiles().filter { it.startsWith("users/$userId/") && "IMG_" in it }

    private suspend fun deletedPhotos() = disk.allFiles().filter { it.startsWith("${DeletedPeople.ROOT}/") && "IMG_" in it }

    @Test
    fun removeAndDeleteBackupMovesTheirFolderToDeletedPeopleAndDeletesNothing() = runTest {
        family()
        assertNull(owner.removeMember(ashaId, deleteBackup = true))
        assertTrue(ownerDisk.deleted.none { "IMG_" in it }, ownerDisk.deleted.toString())
        assertTrue(photosOf(ashaId).isEmpty())
        assertEquals(5, deletedPhotos().size)
        assertFalse(owner.joined!!.household.members.any { it.userId == ashaId })
        owner.loadDeletedPeople()
        val entry = owner.deletedPeople!!.single()
        assertEquals(ashaId, entry.userId)
        assertEquals("Asha", entry.name)
    }

    @Test
    fun removeAndDeleteBackupSaysSoWhenTheFolderCouldNotBeMoved() = runTest {
        family()
        ownerDisk.failMove = true
        assertNotNull(owner.removeMember(ashaId, deleteBackup = true))
        assertEquals(5, photosOf(ashaId).size)
        assertFalse(owner.joined!!.household.members.any { it.userId == ashaId })
    }

    @Test
    fun theOwnerCanBringADeletedBackupBack() = runTest {
        family()
        owner.removeMember(ashaId, deleteBackup = true)
        owner.loadDeletedPeople()
        assertNull(owner.restoreDeletedPerson(owner.deletedPeople!!.single()))
        assertEquals(5, photosOf(ashaId).size)
        assertTrue(deletedPhotos().isEmpty())
        assertTrue(owner.deletedPeople!!.isEmpty())
    }

    @Test
    fun bringingBackIsDoneEvenWhenTheFirstReplyIsLost() = runTest {
        family()
        owner.removeMember(ashaId, deleteBackup = true)
        owner.loadDeletedPeople()
        ownerDisk.loseMoveReply = true
        // Was told it failed although it worked (review, 11 Dec): the retry now finishes it.
        assertNull(owner.restoreDeletedPerson(owner.deletedPeople!!.single()))
        assertEquals(5, photosOf(ashaId).size)
        assertTrue(disk.allFiles().none { it.startsWith("${DeletedPeople.ROOT}/") })
    }

    @Test
    fun deleteNowNeedsTheOwnerPinAndSaysWhenFilesCouldNotBeDeleted() = runTest {
        family()
        owner.removeMember(ashaId, deleteBackup = true)
        owner.loadDeletedPeople()
        val entry = owner.deletedPeople!!.single()
        owner.lockOwner()
        assertNotNull(owner.deleteDeletedPersonNow(entry))
        assertEquals(5, deletedPhotos().size)
        assertNull(owner.unlockOwner("4821"))
        ownerDisk.failDelete = { "IMG_3" in it }
        assertNotNull(owner.deleteDeletedPersonNow(entry))
        assertEquals(listOf("IMG_3.jpg"), deletedPhotos().map { it.substringAfterLast('/') })
        // Part way through: it can only be deleted again, never brought back half empty.
        val left = owner.deletedPeople!!.single()
        assertFalse(left.restorable)
        ownerDisk.failDelete = { false }
        assertNull(owner.deleteDeletedPersonNow(left))
        assertTrue(disk.allFiles().none { it.startsWith("${DeletedPeople.ROOT}/") })
        assertTrue(owner.deletedPeople!!.isEmpty())
    }

    @Test
    fun deletedBackupsAreDeletedForGoodAfter30Days() = runTest {
        family()
        owner.removeMember(ashaId, deleteBackup = true)
        ownerPhone.clock += 29 * DAY
        owner.loadDeletedPeople()
        assertEquals(1, owner.deletedPeople!!.size)
        ownerPhone.clock += DAY
        owner.loadDeletedPeople()
        assertTrue(owner.deletedPeople!!.isEmpty())
        assertTrue(disk.allFiles().none { "IMG_" in it })
    }

    @Test
    fun leaveAndDeleteBackupMovesItWhereOnlyTheOwnerCanBringItBack() = runTest {
        family()
        assertNull(asha.leaveFamily(deleteBackup = true))
        assertTrue(photosOf(ashaId).isEmpty())
        assertEquals(5, deletedPhotos().size)
        asha.loadDeletedPeople()
        assertNull(asha.deletedPeople)
        owner.refresh()
        owner.loadDeletedPeople()
        assertEquals("Asha", owner.deletedPeople!!.single().name)
    }

    @Test
    fun leaveAndDeleteBackupSaysSoWhenTheFolderCouldNotBeMoved() = runTest {
        family()
        ashaDisk.failMove = true
        // Reported as success before (audit UX-201).
        assertNotNull(asha.leaveFamily(deleteBackup = true))
        assertEquals(5, photosOf(ashaId).size)
        owner.refresh()
        assertFalse(owner.joined!!.household.members.any { it.userId == ashaId })
    }

    @Test
    fun aBlankMemberIdInTheFamilyFileNeverWidensDeleteBackup() = runTest {
        family()
        val ownerId = owner.joined!!.me.userId
        disk.mkdirs("users/$ownerId/albums/Camera/2026/10")
        for (i in 1..3) disk.createNew("users/$ownerId/albums/Camera/2026/10/OWN_$i.jpg", ByteArray(50) { i.toByte() })
        // Someone edits the family file on the drive: Asha's ID becomes blank (audit VER-002).
        val dir = HouseholdStore.HOUSEHOLD_DIR
        val (rev, name) = disk.list(dir).mapNotNull { e -> HouseholdStore.versionOf(e.name)?.let { it to e.name } }.maxBy { it.first }
        val text = disk.read("$dir/$name").decodeToString()
        val tampered = text.replace("\"$ashaId\"", "\"\"").replace(Regex("\"revision\"\\s*:\\s*$rev\\b"), "\"revision\":${rev + 1}")
        disk.createNew(HouseholdStore.versionPath(rev + 1), tampered.encodeToByteArray())
        owner.refresh()
        assertTrue(owner.joined!!.household.members.none { it.userId.isEmpty() })
        assertNotNull(owner.removeMember("", deleteBackup = true))
        assertEquals(3, disk.allFiles().count { it.startsWith("users/$ownerId/") && "OWN_" in it })
        assertEquals(5, photosOf(ashaId).size)
        assertTrue(disk.allFiles().none { it.startsWith("${DeletedPeople.ROOT}/") })
    }

    @Test
    fun closingTheFamilyWithBackupMovesTheBackupAndDeletesTheFamilyFiles() = runTest {
        owner.connect(connection)
        owner.createFamily("Owner", "4821")
        val ownerId = owner.joined!!.me.userId
        disk.mkdirs("users/$ownerId/albums/Camera/2026/10")
        disk.createNew("users/$ownerId/albums/Camera/2026/10/IMG_1.jpg", byteArrayOf(1))
        assertNull(owner.deleteFamily(deleteBackup = true))
        assertTrue(disk.allFiles().none { it.startsWith("system/") || it.startsWith("users/") }, disk.allFiles().toString())
        assertEquals(1, deletedPhotos().size)
    }

    @Test
    fun closingTheFamilyDeletesNothingWhenTheBackupCantBeMoved() = runTest {
        owner.connect(connection)
        owner.createFamily("Owner", "4821")
        val ownerId = owner.joined!!.me.userId
        disk.mkdirs("users/$ownerId/albums/Camera/2026/10")
        disk.createNew("users/$ownerId/albums/Camera/2026/10/IMG_1.jpg", byteArrayOf(1))
        ownerDisk.failMove = true
        assertNotNull(owner.deleteFamily(deleteBackup = true))
        assertTrue(disk.allFiles().any { it.startsWith("${HouseholdStore.HOUSEHOLD_DIR}/") })
        assertTrue(disk.exists("users/$ownerId/albums/Camera/2026/10/IMG_1.jpg"))
    }

    @Test
    fun closingTheFamilySaysSoWhenItsFilesCouldNotBeDeleted() = runTest {
        owner.connect(connection)
        owner.createFamily("Owner", "4821")
        ownerDisk.failDelete = { it.startsWith("${HouseholdStore.HOUSEHOLD_DIR}/") }
        val error = assertNotNull(owner.deleteFamily(deleteBackup = false))
        // The family is still there, and this phone is still in it, so it can simply be tried again.
        assertTrue("Try again" in error, error)
        assertNotNull(owner.joined)
    }

    @Test
    fun closingTheFamilyDoesntAskToTryAgainWhenOnlyLeftoversCouldNotBeDeleted() = runTest {
        owner.connect(connection)
        owner.createFamily("Owner", "4821")
        disk.mkdirs("system/requests")
        disk.createNew("system/requests/old-request.json", byteArrayOf(1))
        ownerDisk.failDelete = { it.startsWith("system/requests/") }
        val error = assertNotNull(owner.deleteFamily(deleteBackup = false))
        // The family itself is gone, so there is nothing to try again from; the leftover is said plainly.
        assertFalse("Try again" in error, error)
        assertNull(owner.joined)
        assertTrue(disk.allFiles().none { it.startsWith("${HouseholdStore.HOUSEHOLD_DIR}/") })
    }
}
