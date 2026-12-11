package com.deepak.photovault.core.drive

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The in-memory drive behaves like the real ones (A1, 11 Dec 2026: a whole folder moves; empty folders can go). */
class MemoryDriveTest {
    private val drive = MemoryDrive()

    private suspend fun file(path: String, vararg bytes: Byte) {
        drive.mkdirs(DrivePaths.parent(path))
        assertTrue(drive.createNew(path, bytes))
    }

    @Test
    fun aFolderMovesWithEverythingInItInOneStep() = runTest {
        file("users/asha/albums/Camera/a.jpg", 1)
        file("users/asha/manifests/p1/m.json", 2)
        drive.mkdirs("users/asha/thumbnails")
        file("users/sam/albums/Camera/b.jpg", 3)
        drive.mkdirs("deleted")
        assertTrue(drive.renameFolder("users/asha", "deleted/1-asha"))
        assertFalse(drive.exists("users/asha"))
        assertEquals(
            listOf("deleted/1-asha/albums/Camera/a.jpg", "deleted/1-asha/manifests/p1/m.json", "users/sam/albums/Camera/b.jpg"),
            drive.allFiles(),
        )
        assertContentEquals(byteArrayOf(1), drive.read("deleted/1-asha/albums/Camera/a.jpg"))
        assertTrue(drive.exists("deleted/1-asha/thumbnails"))
        assertEquals(listOf("sam"), drive.list("users").map { it.name })
    }

    @Test
    fun aFolderMoveNeverReplacesWhatIsThere() = runTest {
        file("users/asha/a.jpg", 1)
        file("deleted/taken/x.jpg", 2)
        file("deleted/file", 3)
        assertFalse(drive.renameFolder("users/asha", "deleted/taken"))
        assertFalse(drive.renameFolder("users/asha", "deleted/file"))
        assertEquals(listOf("deleted/file", "deleted/taken/x.jpg", "users/asha/a.jpg"), drive.allFiles())
    }

    @Test
    fun aMissingFolderIsNotFoundAndAFolderCantMoveIntoItself() = runTest {
        file("users/asha/a.jpg", 1)
        assertFailsWith<DriveNotFound> { drive.renameFolder("users/nobody", "users/somebody") }
        assertFailsWith<DriveNotFound> { drive.renameFolder("users/asha/a.jpg", "users/b.jpg") }
        assertFailsWith<IllegalArgumentException> { drive.renameFolder("users/asha", "users/asha/inside") }
        assertEquals(listOf("users/asha/a.jpg"), drive.allFiles())
    }

    @Test
    fun onlyAnEmptyFolderIsDeleted() = runTest {
        file("users/asha/albums/a.jpg", 1)
        drive.deleteEmptyFolder("users/asha/albums")
        assertTrue(drive.exists("users/asha/albums/a.jpg"))
        drive.delete("users/asha/albums/a.jpg")
        drive.deleteEmptyFolder("users/asha/albums")
        assertFalse(drive.exists("users/asha/albums"))
        assertTrue(drive.exists("users/asha"))
    }
}
