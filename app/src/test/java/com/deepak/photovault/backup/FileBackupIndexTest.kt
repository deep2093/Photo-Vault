package com.deepak.photovault.backup

import com.deepak.photovault.core.backup.BackupRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** VER-001 (11 Dec 2026): a photo counts only for the person whose folder on the drive it is in. */
class FileBackupIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = File(folder.root, "backup/index.jsonl")

    private fun record(key: String, path: String) = BackupRecord(
        key = key, drivePath = path, sha256 = "0".repeat(64), sizeBytes = 1, originalName = "$key.jpg", takenAtMillis = 1,
        mimeType = "image/jpeg", isVideo = false, savedAtMillis = 1, deviceId = "phone",
    )

    @Test
    fun onlyPhotosInThePersonsOwnFolderCount() = runBlocking {
        val index = FileBackupIndex(file)
        index.add(listOf(record("a", "users/mia-11111111/albums/Camera/2026/10/a.jpg"), record("b", "users/mia-11111111/originals/2026/10/b.jpg")))
        index.add(listOf(record("b", "users/mia-22222222/albums/Camera/2026/10/b.jpg"), record("c", "users/mia-22222222/objects/ab/abc.pxo")))
        assertEquals(setOf("a", "b"), index.keys("mia-11111111"))
        assertEquals(setOf("b", "c"), index.keys("mia-22222222"))
        assertEquals(emptySet<String>(), index.keys("mia-1111111"))
    }

    @Test
    fun aListSavedBeforeTheUpdateIsReadTheSameWay() = runBlocking {
        val before = FileBackupIndex(file)
        before.add(listOf(record("a", "users/mia-11111111/albums/Camera/2026/10/a.jpg"), record("b", "users/mia-22222222/albums/Camera/2026/10/b.jpg")))
        file.appendText("not a record\n")
        val afterRestart = FileBackupIndex(file)
        assertEquals(setOf("a"), afterRestart.keys("mia-11111111"))
        assertEquals(setOf("b"), afterRestart.keys("mia-22222222"))
    }

    @Test
    fun forgettingAPhotoLastsAfterARestart() = runBlocking {
        val index = FileBackupIndex(file)
        index.add(listOf(record("a", "users/mia-11111111/albums/Camera/2026/10/a.jpg"), record("b", "users/mia-11111111/albums/Camera/2026/10/b.jpg")))
        index.remove(setOf("a"))
        assertEquals(setOf("b"), index.keys("mia-11111111"))
        assertEquals(setOf("b"), FileBackupIndex(file).keys("mia-11111111"))
    }

    @Test
    fun aCopyOfAListIsKeptUntilTheOneOnTheDriveIsDifferent() = runBlocking {
        val path = "users/mia-11111111/manifests/phone/m-00000000000001-abcdef01.json"
        FileSavedLists(folder.root, "mia-11111111").put(path, byteArrayOf(1, 2, 3))
        val afterRestart = FileSavedLists(folder.root, "mia-11111111")
        assertArrayEquals(byteArrayOf(1, 2, 3), afterRestart.get(path, 3))
        assertNull(afterRestart.get(path, 0))
        assertNull(afterRestart.get(path.replace("phone", "tablet"), 3))
    }

    @Test
    fun copiesOfAnEarlierPersonsListsAreCleared() = runBlocking {
        val path = "users/mia-11111111/manifests/phone/m-00000000000001-abcdef01.json"
        FileSavedLists(folder.root, "mia-11111111").put(path, byteArrayOf(1, 2, 3))
        FileSavedLists(folder.root, "mia-22222222").put(path.replace("11111111", "22222222"), byteArrayOf(4))
        assertEquals(listOf("mia-22222222"), folder.root.list()!!.toList())
    }
}
