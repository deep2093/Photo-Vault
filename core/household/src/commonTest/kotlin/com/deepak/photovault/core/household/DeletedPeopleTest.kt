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

        /** Loses the reply of the folder move after this many more; null for none. */
        var loseReplyAfter: Int? = null

        /** Folders that won't move because a file in them is open. */
        var refuse: suspend (String) -> Boolean = { false }

        /** Files that can't be moved because the connection drops just then. */
        var dropAt: (String) -> Boolean = { false }

        override suspend fun rename(from: String, to: String): Boolean {
            if (dropAt(from)) throw IllegalStateException("connection dropped (test)")
            return inner.rename(from, to)
        }

        /** Folders that are only links to somewhere else on the drive. */
        var isLink: (String) -> Boolean = { false }

        override suspend fun list(path: String) =
            inner.list(path).map { if (isLink(DrivePaths.join(path, it.name))) it.copy(isLink = true) else it }

        override suspend fun delete(path: String) {
            if (failIf(path)) throw IllegalStateException("connection dropped (test)")
            deleted += path
            inner.delete(path)
        }

        override suspend fun renameFolder(from: String, to: String): Boolean {
            if (failMove || refuse(from)) throw IllegalStateException("folder in use (test)")
            val moved = inner.renameFolder(from, to)
            if (loseMoveReply || loseReplyAfter == 0) {
                loseMoveReply = false
                loseReplyAfter = null
                throw IllegalStateException("reply lost (test)")
            }
            loseReplyAfter = loseReplyAfter?.minus(1)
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
    fun aMoveWhoseReplyWasLostIsNotTakenForOneThatDidNothing() = runTest {
        backup()
        val flaky = Flaky(drive).apply { loseMoveReply = true }
        assertFailsWith<DeletedPeople.MoveUnclear> { DeletedPeople(flaky).move(ASHA, "Asha", now = 5_000L) }
        // It did move, and its note still says whose it is.
        assertFalse(drive.exists("users/$ASHA"))
        val listed = people.list().single()
        assertEquals("Asha", listed.name)
        assertTrue(listed.restorable)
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

    /** Her phone was backing up when the folder moved: it starts the folder again for its last list of photos. */
    private suspend fun lateList(at: DriveFileSystem = drive) {
        at.mkdirs("users/$ASHA/active")
        at.mkdirs("users/$ASHA/manifests/phone-1")
        at.createNew("users/$ASHA/manifests/phone-1/0002.json", byteArrayOf(9))
    }

    @Test
    fun theLastListAPhoneWroteAfterTheMoveGoesBackWithTheRest() = runTest {
        // Seen on the test drive (11 Dec): that folder blocked Bring back until the 30 days were up.
        val before = backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        lateList()
        assertEquals(0, people.restore(entry, now = 6_000L, stillInFamily = false))
        before.forEachIndexed { i, p -> assertContentEquals(byteArrayOf(i.toByte()), drive.read(p)) }
        assertContentEquals(byteArrayOf(9), drive.read("users/$ASHA/manifests/phone-1/0002.json"))
        assertTrue(drive.list(DeletedPeople.ROOT).isEmpty(), drive.list(DeletedPeople.ROOT).toString())
    }

    @Test
    fun aRefusedBringBackLeavesEverythingWhereItWas() = runTest {
        // Seen on the test drive (11 Dec) with a photo of the backup open on the PC: her last list was left here by itself.
        val before = backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        lateList()
        val flaky = Flaky(drive).apply { refuse = { it == entry.folder && !drive.exists("users/$ASHA") } }
        val all = drive.allFiles().toSet()
        assertFailsWith<IllegalStateException> { DeletedPeople(flaky).restore(entry, now = 6_000L, stillInFamily = false) }
        assertEquals(all, drive.allFiles().toSet())
        assertEquals(listOf(entry), people.list())
        people.restore(entry, now = 7_000L, stillInFamily = false)
        assertTrue(before.all { drive.exists(it) } && drive.exists("users/$ASHA/manifests/phone-1/0002.json"))
        assertTrue(drive.list(DeletedPeople.ROOT).isEmpty())
    }

    @Test
    fun aPhoneThatWritesAgainAtThatMomentChangesNothing() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        lateList()
        // Her last list is set aside, and before the backup can go back her phone starts the folder once more.
        val flaky = Flaky(drive)
        flaky.refuse = {
            if (it == entry.folder && !drive.exists("users/$ASHA")) {
                drive.mkdirs("users/$ASHA/active")
                drive.createNew("users/$ASHA/active/phone-1.json", byteArrayOf(8))
            }
            false
        }
        assertFailsWith<NotAllowed> { DeletedPeople(flaky).restore(entry, now = 6_000L, stillInFamily = false) }
        assertEquals(listOf(entry), people.list())
        assertTrue(drive.exists("users/$ASHA/manifests/phone-1/0002.json") && drive.exists("users/$ASHA/active/phone-1.json"))
    }

    @Test
    fun aListNeverGoesBackBeforeThePhotosItNames() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        lateList()
        drive.mkdirs("users/$ASHA/albums/Camera/2026/12")
        drive.createNew("users/$ASHA/albums/Camera/2026/12/LATE.jpg", byteArrayOf(5))
        val flaky = Flaky(drive).apply { dropAt = { it.endsWith("/LATE.jpg") } }
        assertEquals(2, DeletedPeople(flaky).restore(entry, now = 6_000L, stillInFamily = false))
        // The backup is back. The photo that couldn't go with it and the list that names it wait here together.
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        assertFalse(drive.exists("users/$ASHA/manifests/phone-1/0002.json"))
        val left = people.list().single()
        assertFalse(left.hasNote)
        assertTrue(drive.exists("${left.folder}/manifests/phone-1/0002.json") && drive.exists("${left.folder}/albums/Camera/2026/12/LATE.jpg"))
    }

    @Test
    fun whatCantGoBackWithTheRestIsKeptAndNeverDeletedByItself() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        drive.mkdirs("users/$ASHA/secured")
        drive.createNew("users/$ASHA/secured/recovery.pxr", byteArrayOf(9))
        assertEquals(1, people.restore(entry, now = 6_000L, stillInFamily = false))
        // Never over anything: the backup's own file is back in its place, and the other one is still here.
        assertContentEquals(byteArrayOf(3), drive.read("users/$ASHA/secured/recovery.pxr"))
        val left = people.list().single()
        assertFalse(left.hasNote)
        people.purgeExpired(now = 6_000L + 60 * DAY)
        assertContentEquals(byteArrayOf(9), drive.read("${left.folder}/secured/recovery.pxr"))
    }

    @Test
    fun aDropAtAnyStepOfPuttingItTogetherLosesNothing() = runTest {
        for (step in 0..2) {
            val disk = MemoryDrive()
            val flaky = Flaky(disk)
            val withDrops = DeletedPeople(flaky)
            val photo = "users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"
            disk.mkdirs(DrivePaths.parent(photo))
            disk.createNew(photo, byteArrayOf(1))
            val entry = withDrops.move(ASHA, "Asha", now = 5_000L)!!
            lateList(disk)
            flaky.loseReplyAfter = step
            assertFailsWith<IllegalStateException>("step $step") { withDrops.restore(entry, now = 6_000L, stillInFamily = false) }
            withDrops.restore(entry, now = 7_000L, stillInFamily = false)
            assertContentEquals(byteArrayOf(1), disk.read(photo), "step $step")
            // Her last list went back too, or it waits here for the owner.
            assertEquals(1, disk.allFiles().count { it.endsWith("manifests/phone-1/0002.json") }, "step $step")
            assertTrue(withDrops.list().none { it.hasNote }, "step $step")
        }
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

    /** A folder in her backup that someone made a link on the drive: what it shows belongs to another person. */
    private suspend fun linkTo(theirs: String, folder: String): Flaky {
        drive.mkdirs(folder)
        drive.createNew("$folder/$theirs", byteArrayOf(7))
        return Flaky(drive).apply { isLink = { it.endsWith("/albums/Linked") } }
    }

    @Test
    fun deletingForGoodNeverGoesIntoALink() = runTest {
        backup()
        val linked = linkTo("theirs.jpg", "users/$ASHA/albums/Linked")
        val withLink = DeletedPeople(linked)
        val entry = withLink.move(ASHA, "Asha", now = 5_000L)!!
        assertEquals(1, withLink.purge(entry))
        // Hers are gone, what the link shows is not, and it says it isn't finished.
        assertEquals(listOf("theirs.jpg"), drive.allFiles().filter { !it.endsWith(".json") }.map { it.substringAfterLast('/') })
        assertFalse(withLink.list().single().restorable)
    }

    @Test
    fun puttingABackupTogetherNeverGoesIntoALink() = runTest {
        backup()
        val entry = people.move(ASHA, "Asha", now = 5_000L)!!
        val linked = linkTo("theirs.jpg", "users/$ASHA/albums/Linked")
        DeletedPeople(linked).restore(entry, now = 6_000L, stillInFamily = false)
        assertTrue(drive.exists("users/$ASHA/albums/Camera/2026/10/IMG_1.jpg"))
        assertFalse(drive.exists("users/$ASHA/albums/Linked/theirs.jpg"))
        assertContentEquals(byteArrayOf(7), drive.read("${people.list().single().folder}/albums/Linked/theirs.jpg"))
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
