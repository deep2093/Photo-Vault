package com.deepak.photovault.ui.shell

import com.deepak.photovault.core.backup.DriveTimeline
import com.deepak.photovault.core.media.MediaItem
import com.deepak.photovault.core.media.MediaType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Nothing is deleted without asking (A1, 11 Dec 2026, found on the emulator). Android's own pop-up only covers photos on
 * the phone, so a backup that is only on the drive was deleted for good on a single tap.
 */
class DeletePromptTest {
    private class Actions(private val offered: Boolean) : MediaActions by NoMediaActions {
        val deleted = mutableListOf<Long>()
        val binned = mutableListOf<Long>()

        override fun canDeleteWithoutAsking() = false
        override fun deletePermissionOffered() = offered

        override fun moveToRecentlyDeleted(items: List<MediaItem>, onDone: (Boolean) -> Unit) {
            binned += items.map { it.id }
            onDone(true)
        }

        override fun deleteForever(items: List<MediaItem>, onDone: (Boolean) -> Unit) {
            deleted += items.map { it.id }
            onDone(true)
        }
    }

    private fun photo(id: Long, uri: String) = MediaItem(
        id = id, uri = uri, type = MediaType.PHOTO, displayName = "f$id", takenAtMillis = 0, sizeBytes = 1,
        width = 1, height = 1, albumId = "a", albumName = "A", mimeType = "image/jpeg",
    )

    private fun onPhone(id: Long) = photo(id, "content://$id")

    private fun onDrive(id: Long) = photo(id, DriveTimeline.SCHEME + "users/asha-1a2b3c4d/trash/files/$id.jpg")

    @Test
    fun aBackupOnlyOnTheDriveIsNeverDeletedForGoodWithoutAsking() {
        for (offered in listOf(true, false)) {
            val actions = Actions(offered)
            val prompt = DeletePrompt()
            var agreed: Boolean? = null
            prompt.deleteForever(actions, listOf(onDrive(1))) { agreed = it }
            assertTrue(actions.deleted.isEmpty(), "deleted without asking, offered=$offered")
            assertEquals("Delete this photo for good?", prompt.request?.title)
            prompt.answer(false)
            assertEquals(false, agreed)
            assertTrue(actions.deleted.isEmpty())
            prompt.deleteForever(actions, listOf(onDrive(1))) { agreed = it }
            prompt.answer(true)
            assertEquals(true, agreed)
            assertEquals(listOf(1L), actions.deleted)
        }
    }

    @Test
    fun phoneAndDrivePhotosTogetherAreAskedAboutBeforeAnyGo() {
        val actions = Actions(offered = true)
        val prompt = DeletePrompt()
        prompt.deleteForever(actions, listOf(onPhone(1), onDrive(2))) {}
        assertTrue(actions.deleted.isEmpty())
        assertEquals("Delete these 2 photos for good?", prompt.request?.title)
        prompt.answer(true)
        assertEquals(listOf(1L, 2L), actions.deleted)
    }

    @Test
    fun drivePhotosAreAskedAboutBeforeTheyGoToTheBin() {
        val actions = Actions(offered = true)
        val prompt = DeletePrompt()
        prompt.trash(actions, listOf(onDrive(1))) {}
        assertTrue(actions.binned.isEmpty())
        assertEquals("Move this photo to the bin?", prompt.request?.title)
        prompt.answer(true)
        assertEquals(listOf(1L), actions.binned)
    }

    @Test
    fun photosOnThePhoneAreStillLeftToAndroidsOwnPopUp() {
        val actions = Actions(offered = true)
        val prompt = DeletePrompt()
        prompt.deleteForever(actions, listOf(onPhone(1))) {}
        assertNull(prompt.request)
        assertEquals(listOf(1L), actions.deleted)
    }
}
