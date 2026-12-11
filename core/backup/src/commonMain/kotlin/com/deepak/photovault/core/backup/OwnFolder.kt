package com.deepak.photovault.core.backup

import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.DriveNotFound
import com.deepak.photovault.core.drive.DrivePaths
import com.deepak.photovault.core.household.HouseholdStore
import kotlinx.coroutines.CancellationException

/**
 * The family drive as one person's backup uses it, which never makes their folder a second time (VER-001, 11 Dec 2026).
 *
 * "Delete backup" moves the whole folder to Deleted people, and that can happen while their phone is still backing up or
 * waiting for its turn. The next photo, list or "still working" note would then quietly make a new folder with the old
 * name, and the phone would count photos that are no longer in it.
 *
 * [marker] is the folder for temporary files. It is made once, in [open], and goes wherever the person's folder goes, so
 * while it is there this is still the same folder.
 */
class OwnFolder private constructor(private val drive: DriveFileSystem, private val folder: String, private val marker: String) : DriveFileSystem by drive {
    /**
     * Makes folders inside the person's own. Theirs is never made again, whenever it goes: each one is made by itself, and
     * the drive refuses that once the folder around it is gone ([DriveNotFound]).
     */
    override suspend fun mkdirs(path: String) {
        require(path.startsWith("$folder/")) { "Only inside this person's own folder" }
        if (drive.exists(path)) return
        if (!drive.exists(marker)) throw DriveNotFound(marker)
        var next = folder
        for (name in path.removePrefix("$folder/").split('/')) {
            next = DrivePaths.join(next, name)
            drive.mkdir(next)
        }
    }

    /** Whether the person's folder was moved or deleted since [open]. False when the drive can't say. */
    suspend fun gone(): Boolean = try {
        !drive.exists(marker)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        /** Call this right after checking that [userId] is in the family. Makes their folder if there is none (a new drive). */
        suspend fun open(drive: DriveFileSystem, userId: String): OwnFolder {
            val folder = HouseholdStore.userFolder(userId)
            val marker = DrivePaths.join(folder, BackupEngine.INCOMING)
            drive.mkdirs(marker)
            return OwnFolder(drive, folder, marker)
        }
    }
}
