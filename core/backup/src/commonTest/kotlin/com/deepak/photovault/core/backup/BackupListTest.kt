package com.deepak.photovault.core.backup

import com.deepak.photovault.core.drive.ByteSource
import com.deepak.photovault.core.drive.BytesSource
import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.DriveNotFound
import com.deepak.photovault.core.drive.DriveOffline
import com.deepak.photovault.core.drive.MemoryDrive
import com.deepak.photovault.core.media.MediaItem
import com.deepak.photovault.core.media.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val MIA = "mia-11111111"

/** The same person after leaving and coming back: everyone who joins gets a new, empty folder. */
private const val MIA_AGAIN = "mia-22222222"
private const val MIAS_PHONE = "phone-0000001"
private const val OTHER_PHONE = "phone-0000002"
private const val PLENTY = 100_000_000_000L

/** 15 Oct 2026, 10:00 UTC. */
private const val MID_OCTOBER = 1_792_058_400_000L
private const val A_MONTH = 31L * 24 * 60 * 60 * 1000

/**
 * VER-001 (11 Dec 2026): the phone's list of backed-up photos outlived the backup it was about, so photos counted as
 * backed up that were on no drive, and were never sent. What counts is what is in the person's own folder, and what the
 * drive's own lists name.
 */
class BackupListTest {
    private val drive = MemoryDrive()
    private val index = MemoryBackupIndex()
    private val files = mutableMapOf<Long, ByteArray>()
    private var clock = MID_OCTOBER

    private val reader = object : MediaReader {
        override suspend fun open(item: MediaItem, storageSaver: Boolean) =
            PreparedFile(BytesSource(files.getValue(item.id)), item.displayName, item.mimeType, item.sizeBytes, compressed = false)
    }

    private fun photo(id: Long, name: String = "IMG_$id.jpg", taken: Long = MID_OCTOBER + id, bytes: ByteArray = ByteArray(2000) { ((it + id) % 251).toByte() }): MediaItem {
        files[id] = bytes
        return MediaItem(
            id = id, uri = "content://$id", type = MediaType.PHOTO, displayName = name, takenAtMillis = taken, sizeBytes = bytes.size.toLong(),
            width = 10, height = 10, albumId = "camera", albumName = "Camera", mimeType = "image/jpeg",
        )
    }

    private fun photos(count: Int) = (1L..count).map { photo(it) }

    /** One backup of this phone's photos into [who]'s folder. The phone and its list stay the same throughout. */
    private suspend fun backUp(
        who: String, items: List<MediaItem>, on: DriveFileSystem = drive, checkList: Boolean = true, saved: SavedLists? = null,
        list: BackupIndex = index, phone: String = MIAS_PHONE,
    ): BackupRun =
        BackupEngine(on, who, phone, reader, list, { clock++ }, TimeZone.UTC, checkList = checkList, catalog = { BackupCatalog(on, who, saved = saved) })
            .run(items, BackupSettings(), PLENTY, BackupTrigger.MANUAL)

    private suspend fun listed(who: String, on: DriveFileSystem = drive) = BackupCatalog(on, who).records().map { it.originalName }.toSet()

    private suspend fun lists(who: String) = drive.allFiles().filter { it.startsWith("users/$who/manifests/") }

    private suspend fun pictures(who: String) = drive.allFiles().filter { it.startsWith("users/$who/albums/") }

    /** "Delete backup" on another phone: the whole folder goes to Deleted people in one step. */
    private suspend fun moveAway(who: String) {
        drive.mkdirs("deleted-people")
        assertTrue(drive.renameFolder("users/$who", "deleted-people/1-$who"))
    }

    // ---- What counts: only what is in this person's own folder ----

    @Test
    fun someoneWithANewFolderGetsEveryPhotoBackedUpAgain() = runTest {
        val photos = photos(3)
        assertEquals(3, backUp(MIA, photos).uploaded)
        val again = backUp(MIA_AGAIN, photos)
        assertEquals(0, again.alreadyBackedUp)
        assertEquals(3, again.uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA_AGAIN))
        assertEquals(3, pictures(MIA).size, "Their old folder is left alone")
    }

    @Test
    fun aPhotoThatIsOnlyOnTheDriveIsNeverWaitingForABackup() {
        // Their other phone sent it, or it was removed from this one: either way there is nothing here to send.
        val here = photo(1)
        val onlyOnTheDrive = here.copy(id = -5, uri = DriveTimeline.uriOf("users/$MIA/albums/Camera/2026/10/IMG_5.jpg"), displayName = "IMG_5.jpg")
        assertEquals(listOf(here), BackupSelection.eligible(listOf(here, onlyOnTheDrive), BackupSettings()))
    }

    // ---- The list is compared with the drive's own lists before each backup ----

    @Test
    fun anEmptyReplacementDriveGetsEveryPhoto() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val replacement = MemoryDrive()
        assertEquals(3, backUp(MIA, photos, on = replacement).uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA, on = replacement))
    }

    @Test
    fun aPhotoDeletedFromTheDriveOnAnotherPhoneIsSentAgain() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val catalog = BackupCatalog(drive, MIA)
        catalog.trash(catalog.records().filter { it.originalName == "IMG_2.jpg" }, OTHER_PHONE, clock++)
        val again = backUp(MIA, photos)
        assertEquals(1, again.uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA))
    }

    @Test
    fun photosThatNoListNamesAreListedAgainWithoutASecondCopy() = runTest {
        // Android stopped the app after the photos were saved and before the list of them was (DATA-002).
        val photos = photos(3)
        backUp(MIA, photos)
        val saved = pictures(MIA)
        lists(MIA).forEach { drive.delete(it) }
        assertEquals(3, backUp(MIA, photos).uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA))
        assertEquals(saved, pictures(MIA))
    }

    @Test
    fun photosInABrokenListAreListedAgainWithoutASecondCopy() = runTest {
        // A list ruined by a power cut never opens again. The other lists still count.
        val first = photos(2)
        backUp(MIA, first)
        val broken = lists(MIA).single()
        val all = first + photo(3)
        backUp(MIA, all)
        val saved = pictures(MIA)
        drive.delete(broken)
        drive.createNew(broken, ByteArray(400))
        val again = backUp(MIA, all)
        assertEquals(2, again.uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA))
        assertEquals(saved, pictures(MIA))
        assertEquals(0, backUp(MIA, all).uploaded, "Once is enough")
    }

    @Test
    fun aListThatCantBeReadThisTimeChangesNothing() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val flaky = Eventful(drive) { call, path -> if (call == "read" && "/manifests/" in path) throw DriveOffline() }
        val again = backUp(MIA, photos, on = flaky)
        assertEquals(0, again.uploaded)
        assertEquals(3, again.alreadyBackedUp)
        assertNull(again.failure)
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun listsThatCantBeFoundThisTimeChangeNothing() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val flaky = Eventful(drive) { call, path -> if (call == "list" && path.endsWith("/manifests")) throw DriveOffline() }
        assertEquals(0, backUp(MIA, photos, on = flaky).uploaded)
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun aListThatVanishesWhileItIsReadChangesNothing() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val flaky = Eventful(drive) { call, path -> if (call == "read" && "/manifests/" in path) throw DriveNotFound(path) }
        assertEquals(0, backUp(MIA, photos, on = flaky).uploaded)
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun aFolderThatWasAwayForAFewSecondsChangesNothing() = runTest {
        // A router brings its disk back, or the folder was moved to Deleted people and put back because the family couldn't be changed.
        val photos = photos(3)
        backUp(MIA, photos)
        var looks = 0
        val blinking = Eventful(drive) { call, path ->
            if (call == "list" && path.endsWith("/manifests") && ++looks == 1) {
                moveAway(MIA)
                launch {
                    delay(8_000)
                    assertTrue(drive.renameFolder("deleted-people/1-$MIA", "users/$MIA"))
                }
            }
        }
        val result = backUp(MIA, photos, on = OwnFolder.open(blinking, MIA))
        assertNull(result.failure)
        assertEquals(0, result.uploaded)
        assertEquals(3, index.keys(MIA).size)
        assertEquals(2, looks, "It looked twice")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aHealthyPhoneIsNotKeptWaiting() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val before = testScheduler.currentTime
        assertEquals(0, backUp(MIA, photos).uploaded)
        assertEquals(before, testScheduler.currentTime)
    }

    @Test
    fun aListFromANewerAppThatThisOneCantReadChangesNothing() = runTest {
        // Their other phone has a later version, which keeps its lists another way. Nothing is broken, this phone is just behind.
        val photos = photos(3)
        backUp(MIA, photos)
        val list = lists(MIA).single()
        drive.delete(list)
        drive.createNew(list, "{\"formatVersion\":2,\"deviceId\":\"$MIAS_PHONE\",\"photos\":[\"IMG_1.jpg\",\"IMG_2.jpg\",\"IMG_3.jpg\"]}".encodeToByteArray())
        assertEquals(0, backUp(MIA, photos).uploaded)
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun stoppingDuringTheCheckForgetsNothing() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        lists(MIA).forEach { drive.delete(it) }
        backUp(MIA, listOf(photo(4)), list = MemoryBackupIndex())
        val stopped = Eventful(drive) { call, path -> if (call == "read" && "/manifests/" in path) throw CancellationException("Stop") }
        assertFailsWith<CancellationException> { backUp(MIA, photos, on = stopped) }
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun onePersonsTwoPhonesNeverSendAnythingTwice() = runTest {
        val here = photos(3)
        val there = listOf(photo(11), photo(12))
        val otherIndex = MemoryBackupIndex()
        assertEquals(3, backUp(MIA, here).uploaded)
        assertEquals(2, backUp(MIA, there, list = otherIndex, phone = OTHER_PHONE).uploaded)
        repeat(2) {
            assertEquals(0, backUp(MIA, here).uploaded)
            assertEquals(0, backUp(MIA, there, list = otherIndex, phone = OTHER_PHONE).uploaded)
        }
        assertEquals(5, pictures(MIA).size)
    }

    @Test
    fun aPrivateListWithoutItsKeyChangesNothing() = runTest {
        // Someone who went back to Normal still has private lists, and the key isn't on this phone.
        val photos = photos(3)
        backUp(MIA, photos)
        lists(MIA).forEach {
            drive.delete(it)
            drive.createNew(it.removeSuffix(".json") + ".pxm", ByteArray(400) { i -> (i * 7 + 1).toByte() })
        }
        assertEquals(0, backUp(MIA, photos).uploaded)
        assertEquals(3, index.keys(MIA).size)
    }

    @Test
    fun aPrivateListLeftBlankByAPowerCutCountsAsEmpty() = runTest {
        // Nobody has a key for it, so waiting for one would switch the check off for good.
        val photos = photos(3)
        backUp(MIA, photos)
        val list = lists(MIA).single()
        drive.delete(list)
        drive.createNew(list.removeSuffix(".json") + ".pxm", ByteArray(400))
        assertEquals(3, backUp(MIA, photos).uploaded)
        assertEquals(0, backUp(MIA, photos).uploaded, "Once is enough")
    }

    @Test
    fun aPhoneWithNoRoomToCorrectItsListStillBacksUp() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        lists(MIA).forEach { drive.delete(it) }
        val full = object : BackupIndex by index {
            override suspend fun remove(keys: Set<String>) = throw IllegalStateException("No space left on this phone")
        }
        val result = backUp(MIA, photos + photo(4), list = full)
        assertNull(result.failure)
        assertEquals(1, result.uploaded)
    }

    @Test
    fun twoPhotosThatShareAFileAreNotSentAgainEachTime() = runTest {
        // A picture copied on the phone: the same name and contents with another date. The drive keeps it once.
        val original = photo(1, "Screenshot.jpg")
        val copy = photo(2, "Screenshot.jpg", bytes = files.getValue(1))
        assertEquals(2, backUp(MIA, listOf(original, copy)).uploaded)
        assertEquals(1, pictures(MIA).size)
        repeat(3) { assertEquals(0, backUp(MIA, listOf(original, copy)).uploaded) }
        // Deleted from the drive, neither is backed up any more.
        val catalog = BackupCatalog(drive, MIA)
        catalog.trash(catalog.records(), OTHER_PHONE, clock++)
        assertEquals(2, backUp(MIA, listOf(original, copy)).uploaded)
    }

    @Test
    fun googlesListIsNotComparedYet() = runTest {
        val photos = photos(3)
        backUp(MIA, photos, checkList = false)
        lists(MIA).forEach { drive.delete(it) }
        assertEquals(0, backUp(MIA, photos, checkList = false).uploaded)
        assertEquals(3, index.keys(MIA).size)
    }

    // ---- Each list is fetched once: with 50,000 photos there are 2,000 of them, which took a minute every time ----

    @Test
    fun aListIsFetchedFromTheDriveOnlyOnce() = runTest {
        val saved = CopiesInMemory()
        var fetched = 0
        val counted = Eventful(drive) { call, path -> if (call == "read" && "/manifests/" in path) fetched++ }
        val photos = photos(60)
        backUp(MIA, photos, on = counted, saved = saved)
        repeat(3) { assertEquals(0, backUp(MIA, photos, on = counted, saved = saved).uploaded) }
        assertEquals(3, fetched)
        backUp(MIA, photos + photo(61), on = counted, saved = saved)
        backUp(MIA, photos + photo(61), on = counted, saved = saved)
        assertEquals(4, fetched, "Only the new one")
    }

    @Test
    fun theCheckStillSeesADeletionWhenItHasCopies() = runTest {
        val saved = CopiesInMemory()
        val photos = photos(3)
        repeat(2) { backUp(MIA, photos, saved = saved) }
        val catalog = BackupCatalog(drive, MIA)
        catalog.trash(catalog.records().filter { it.originalName == "IMG_2.jpg" }, OTHER_PHONE, clock++)
        assertEquals(1, backUp(MIA, photos, saved = saved).uploaded)
    }

    @Test
    fun aDamagedCopyIsFetchedAgain() = runTest {
        val saved = CopiesInMemory()
        val photos = photos(3)
        repeat(2) { backUp(MIA, photos, saved = saved) }
        saved.copies.replaceAll { _, bytes -> ByteArray(bytes.size) }
        assertEquals(0, backUp(MIA, photos, saved = saved).uploaded)
    }

    @Test
    fun aCopyDoesNotHideAListThatWasRuinedOnTheDrive() = runTest {
        val saved = CopiesInMemory()
        val photos = photos(3)
        repeat(2) { backUp(MIA, photos, saved = saved) }
        val ruined = lists(MIA).single()
        drive.delete(ruined)
        drive.createNew(ruined, ByteArray(0))
        assertEquals(3, backUp(MIA, photos, saved = saved).uploaded)
        assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_3.jpg"), listed(MIA))
    }

    // ---- A folder moved away while the phone is still backing up ----

    @Test
    fun aBackupStopsWhenItsFolderIsMovedAway() = runTest {
        val photos = photos(40)
        var saved = 0
        val busy = Eventful(drive) { call, path -> if (call == "rename" && "/albums/" in path && ++saved == 31) moveAway(MIA) }
        val result = backUp(MIA, photos, on = OwnFolder.open(busy, MIA))
        assertEquals(FailureReason.FOLDER_GONE, result.failure)
        assertEquals(25, result.uploaded, "The five that no list names don't count")
        assertFalse(drive.exists("users/$MIA"), "Nothing made the folder again: ${drive.allFiles()}")
        assertEquals(emptySet(), index.keys(MIA), "Nothing is in their folder any more, so nothing counts")
    }

    @Test
    fun aFolderMovedAwayWhileAMonthIsBeingMadeIsNotMadeAgain() = runTest {
        // The worst moment: after looking for the folder, just before the new month is made in it.
        val photos = (1L..5L).map { photo(it, taken = MID_OCTOBER - it * A_MONTH) }
        var moved = false
        val busy = Eventful(drive) { call, path ->
            if (call.startsWith("mkdir") && path.endsWith("/albums/Camera/2026/08") && !moved) {
                moved = true
                moveAway(MIA)
            }
        }
        val result = backUp(MIA, photos, on = OwnFolder.open(busy, MIA))
        assertTrue(moved)
        assertEquals(FailureReason.FOLDER_GONE, result.failure)
        assertFalse(drive.exists("users/$MIA"), "Not even an empty one: it would be in the way when the old one is brought back")
        assertEquals(emptySet(), index.keys(MIA))
    }

    @Test
    fun publishingABackupTimeDoesNotMakeAFolderAgain() = runTest {
        // The Backup page does this when it opens, perhaps before the phone knows that its person was removed.
        runCatching { BackupCoordinator(drive, MIA, MIAS_PHONE, "Pixel 9", { clock }).publish(BackupSchedule(), "Mia", "Australia/Melbourne") }
        assertFalse(drive.exists("users/$MIA"), drive.allFiles().toString())
    }

    @Test
    fun nothingIsMadeOutsideThePersonsOwnFolder() = runTest {
        val mine = OwnFolder.open(drive, MIA)
        assertFailsWith<IllegalArgumentException> { mine.mkdirs("users/$MIA_AGAIN/albums") }
        assertFalse(drive.exists("users/$MIA_AGAIN"))
        mine.mkdirs("users/$MIA/albums/Camera/2026/10")
        assertTrue(drive.exists("users/$MIA/albums/Camera/2026/10"))
    }

    @Test
    fun aFolderMovedAwayWhileItsListsAreReadStopsTheBackup() = runTest {
        val photos = photos(3)
        backUp(MIA, photos)
        val busy = Eventful(drive) { call, path -> if (call == "list" && path.endsWith("/manifests/$MIAS_PHONE")) moveAway(MIA) }
        val result = backUp(MIA, photos, on = OwnFolder.open(busy, MIA))
        assertEquals(FailureReason.FOLDER_GONE, result.failure)
        assertFalse(drive.exists("users/$MIA"))
    }

    @Test
    fun aPhoneWaitingItsTurnDoesNotMakeItsFolderAgain() = runTest {
        val mine = OwnFolder.open(drive, MIA)
        val turn = BackupCoordinator(mine, MIA, MIAS_PHONE, "Pixel 9", { clock })
        turn.joinQueue()
        assertTrue(turn.tryStart(listOf(MIA)))
        moveAway(MIA)
        turn.refreshTicket()
        turn.heartbeat()
        turn.leaveQueue()
        turn.finish()
        assertFalse(drive.exists("users/$MIA"), drive.allFiles().toString())
    }

    @Test
    fun aBackupThatFailsForAnotherReasonSaysThatReason() = runTest {
        val mine = OwnFolder.open(drive, MIA)
        drive.failAfterWrites = 1
        val result = BackupEngine(mine, MIA, MIAS_PHONE, reader, index, { clock++ }, TimeZone.UTC, classify = { BackupFailure(FailureReason.DRIVE_UNREACHABLE) })
            .run(photos(3), BackupSettings(), PLENTY, BackupTrigger.MANUAL)
        assertEquals(FailureReason.DRIVE_UNREACHABLE, result.failure)
    }

    @Test
    fun everythingIsLearnedAgainWhenTheFolderComesBack() = runTest {
        // The owner brought it back, or the family could not be changed and it was put back at once.
        val photos = photos(3)
        backUp(MIA, photos)
        val mine = OwnFolder.open(drive, MIA)
        moveAway(MIA)
        assertEquals(FailureReason.FOLDER_GONE, backUp(MIA, photos, on = mine).failure)
        assertTrue(drive.renameFolder("deleted-people/1-$MIA", "users/$MIA"))
        val back = backUp(MIA, photos, on = OwnFolder.open(drive, MIA))
        assertEquals(0, back.uploaded)
        assertEquals(3, back.alreadyBackedUp)
    }

    private class CopiesInMemory : SavedLists {
        val copies = mutableMapOf<String, ByteArray>()
        override suspend fun get(path: String, size: Long) = copies[path]?.takeIf { it.size.toLong() == size }
        override suspend fun put(path: String, bytes: ByteArray) {
            copies[path] = bytes
        }
    }

    /** The drive with something happening at a chosen moment: [before] runs just before each call that reads or changes it. */
    private class Eventful(val inner: MemoryDrive, private val before: suspend (call: String, path: String) -> Unit) : DriveFileSystem by inner {
        override suspend fun list(path: String) = before("list", path).let { inner.list(path) }
        override suspend fun mkdirs(path: String) = before("mkdirs", path).let { inner.mkdirs(path) }
        override suspend fun mkdir(path: String) = before("mkdir", path).let { inner.mkdir(path) }
        override suspend fun read(path: String) = before("read", path).let { inner.read(path) }
        override suspend fun writeNew(path: String, source: ByteSource) = before("writeNew", path).let { inner.writeNew(path, source) }
        override suspend fun rename(from: String, to: String) = before("rename", to).let { inner.rename(from, to) }
    }
}
