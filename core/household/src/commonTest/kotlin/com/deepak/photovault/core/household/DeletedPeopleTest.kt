package com.deepak.photovault.core.household

import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.DrivePaths
import com.deepak.photovault.core.drive.MemoryDrive
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ASHA = "asha-1a2b3c4d"
private const val SAM = "sam-5e6f7a8b"
private const val DAY = 24L * 60 * 60 * 1000

/**
 * "Delete backup" moves the person's whole folder to Deleted people, where it stays 30 days (A1, 11 Dec 2026: audit
 * UX-201 and VER-002). Before, every file was deleted at once and a failure was never reported.
 */
class DeletedPeopleTest {
    private val drive = MemoryDrive()
    private val people = DeletedPeople(drive)

    /**
     * Records every delete in order; deletes of paths matching [failIf] fail like a dropped connection. A folder move
     * can fail before it happens ([failMove]) or lose its reply after it happened ([loseMoveReply], once).
     */
    private class Flaky(val inner: MemoryDrive, var failIf: (String) -> Boolean = { false }) : DriveFileSystem by inner {
        val deleted = mutableListOf<String>()
        var failMove = false
        var loseMoveReply = false

        override suspend fun delete(path: String) {
            if (failIf(path)) throw IllegalStateException("connection dropped (test)")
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

    /** A backup with photos, the list of what was backed up, and the Secured folder's recovery file. */
    private suspend fun backup(userId: String = ASHA): List<String> {
        val paths = listOf(
            "users/$userId/albums/Camera/2026/10/IMG_1.jpg",
            "users/$userId/albums/Camera/2026/10/IMG_2.jpg",
            "users/$userId/manifests/phone-1/0001.json",
            "users/$userId/secured/recovery.pxr",
        )
        paths.forEachIndexed { i, p ->
            drive.mkdirs(DrivePaths.parent(p))
            assertTrue(drive.createNew(p, byteArrayOf(i.toByte())))
        }
        return paths
    }

    @Test
    fun deleteBackupMovesTheWholeFolderInOneStepAndKeepsTheirName() = runTest {
        val before = backup()
        val entry = assertNotNull(people.move(ASHA, "Asha", now = 5_000L))
        assertEquals("${DeletedPeople.ROOT}/5000-$ASHA", entry.folder)
        assertFalse(drive.exists("users/$ASHA"))
        // Every file is still there, byte for byte, in Deleted people.
        before.forEachIndexed { i, p -> assertContentEquals(byteArrayOf(i.toByte()), drive.read(p.replace("users/$ASHA", entry.folder))) }
        val listed = people.list().single()
        assertEquals(ASHA, listed.userId)
        assertEquals("Asha", listed.name)
        assertEquals(5_000L, listed.deletedAtMillis)
        assertTrue(listed.restorable)
        assertTrue(listed.hasNote)
    }

    @Test
    fun someoneWithNoBackupHasNothingToMove() = runTest {
        assertNull(people.move(ASHA, "Asha", now = 5_000L))
        assertTrue(people.list().isEmpty())
    }

    @Test
    fun onlyOneSafeMemberIdCanBeMoved() = runTest {
        backup()
        for (bad in listOf("", ".", "..", "../system", "a/b", "Asha", "-asha", "users/$ASHA")) {
            assertFailsWith<IllegalArgumentException>("'$bad'") { people.move(bad, "Bad", now = 5_000L) }
        }
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        assertTrue(people.list().isEmpty())
    }

    @Test
    fun aFolderThatCantMoveStaysWhereItWasAndLeavesNoNoteBehind() = runTest {
        backup()
        val flaky = Flaky(drive).apply { failMove = true }
        assertFailsWith<IllegalStateException> { DeletedPeople(flaky).move(ASHA, "Asha", now = 5_000L) }
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        assertTrue(drive.allFiles().none { it.startsWith("${DeletedPeople.ROOT}/") }, drive.allFiles().toString())
    }

    @Test
    fun theOwnerCanBringItBackExactlyAsItWas() = runTest {
        val before = backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        people.restore(entry, now = 6_000L)
        before.forEachIndexed { i, p -> assertContentEquals(byteArrayOf(i.toByte()), drive.read(p)) }
        assertTrue(people.list().isEmpty())
        assertFalse(drive.exists(entry.folder))
        assertFalse(drive.exists("${entry.folder}.json"))
    }

    @Test
    fun aRestoreWhoseReplyWasLostIsFinishedWhenAskedAgain() = runTest {
        backup()
        val flaky = Flaky(drive)
        val withDrops = DeletedPeople(flaky)
        val entry = withDrops.move(ASHA, "Asha", now = 5_000L)!!
        flaky.loseMoveReply = true
        assertFailsWith<IllegalStateException> { withDrops.restore(entry, now = 6_000L) }
        withDrops.restore(entry, now = 6_000L)
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        assertTrue(drive.allFiles().none { it.startsWith("${DeletedPeople.ROOT}/") })
    }

    @Test
    fun itCantComeBackOverAFolderThatIsInUseAgain() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        drive.mkdirs("users/$ASHA/albums")
        drive.createNew("users/$ASHA/albums/new.jpg", byteArrayOf(9))
        assertFailsWith<NotAllowed> { people.restore(entry, now = 6_000L) }
        assertTrue(people.list().single().restorable)
        assertContentEquals(byteArrayOf(9), drive.read("users/$ASHA/albums/new.jpg"))
    }

    @Test
    fun itCantComeBackOnceItsThirtyDaysAreUp() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        assertFailsWith<NotAllowed> { people.restore(entry, now = 5_000L + 30 * DAY) }
        assertTrue(drive.exists("${entry.folder}/albums/Camera/2026/10/IMG_1.jpg"))
        assertFalse(drive.exists("users/$ASHA"))
    }

    @Test
    fun deleteNowDeletesEverythingAndTheEntry() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        assertEquals(0, people.purge(entry))
        assertTrue(drive.allFiles().none { it.startsWith(DeletedPeople.ROOT) }, drive.allFiles().toString())
        assertFalse(drive.exists(entry.folder))
        assertTrue(people.list().isEmpty())
    }

    @Test
    fun aDeleteThatFailsPartWayIsReportedStaysListedAndCanOnlyBeDeletedAgain() = runTest {
        backup()
        val flaky = Flaky(drive) { "IMG_2" in it }
        val withDrops = DeletedPeople(flaky)
        val entry = withDrops.move(ASHA, "Asha", now = 5_000L)!!
        assertEquals(1, withDrops.purge(entry))
        val left = withDrops.list().single()
        // Never brought back half empty, and it still says whose it was.
        assertFalse(left.restorable)
        assertEquals("Asha", left.name)
        assertFailsWith<NotAllowed> { withDrops.restore(left, now = 6_000L) }
        assertFailsWith<NotAllowed> { withDrops.restore(entry, now = 6_000L) }
        assertFalse(drive.exists("users/$ASHA"))
        flaky.failIf = { false }
        assertEquals(0, withDrops.purge(left))
        assertTrue(withDrops.list().isEmpty())
        assertTrue(drive.allFiles().none { it.startsWith(DeletedPeople.ROOT) })
    }

    @Test
    fun theListOfWhatWasBackedUpIsDeletedLast() = runTest {
        backup()
        val flaky = Flaky(drive)
        val entry = DeletedPeople(flaky).move(ASHA, "Asha", now = 5_000L)!!
        DeletedPeople(flaky).purge(entry)
        val files = flaky.deleted.filter { it.startsWith("${DeletedPeople.ROOT}/") && !it.endsWith(".json") || "/manifests/" in it }
        val firstManifest = files.indexOfFirst { "/manifests/" in it }
        assertTrue(firstManifest > 0, files.toString())
        assertTrue(files.drop(firstManifest).all { "/manifests/" in it }, files.toString())
    }

    @Test
    fun whatHasBeenThere30DaysIsDeletedForGood() = runTest {
        backup(ASHA)
        backup(SAM)
        people.move(ASHA, "Asha", now = 5_000L)
        people.move(SAM, "Sam", now = 5_000L + 10 * DAY)
        val left = people.purgeExpired(now = 5_000L + 30 * DAY)
        assertEquals(listOf(SAM), left.map { it.userId })
        assertTrue(drive.allFiles().none { ASHA in it })
        assertEquals(4, drive.allFiles().count { "$SAM/" in it })
    }

    @Test
    fun aFolderPutHereWithoutItsOwnNoteWaitsForTheOwner() = runTest {
        // Anyone with the drive's password could rename a folder in here by hand, with an old date in its name.
        backup()
        drive.mkdirs(DeletedPeople.ROOT)
        assertTrue(drive.renameFolder("users/$ASHA", "${DeletedPeople.ROOT}/1-$ASHA"))
        val listed = people.list().single()
        assertFalse(listed.hasNote)
        assertEquals(listOf(listed), people.purgeExpired(now = 5_000L + 60 * DAY))
        assertTrue(drive.exists("${DeletedPeople.ROOT}/1-$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        // The owner can still bring it back or delete it.
        people.restore(listed, now = 2_000L)
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
    }

    @Test
    fun namesItDidntMakeAreLeftAlone() = runTest {
        backup()
        for (name in listOf("junk", "123-Not_An_Id", "007-$ASHA", "9223372036854775807-$ASHA", "0-$ASHA")) {
            drive.mkdirs("${DeletedPeople.ROOT}/$name")
            drive.createNew("${DeletedPeople.ROOT}/$name/keep.txt", byteArrayOf(1))
        }
        assertTrue(people.list().isEmpty())
        assertTrue(people.purgeExpired(now = 5_000L + 60 * DAY).isEmpty())
        assertEquals(5, drive.allFiles().count { it.endsWith("/keep.txt") })
        // A made-up entry can't point anywhere else: its folder is built from a checked ID, inside Deleted people.
        for (bad in listOf("..", "", "../users")) {
            assertFailsWith<IllegalArgumentException>("'$bad'") { people.purge(DeletedPeople.Entry(userId = bad, name = null, deletedAtMillis = 1, restorable = true)) }
        }
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
    }
}
