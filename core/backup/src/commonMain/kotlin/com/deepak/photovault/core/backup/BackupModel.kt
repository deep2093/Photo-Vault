package com.deepak.photovault.core.backup

import com.deepak.photovault.core.drive.ByteSource
import com.deepak.photovault.core.media.MediaItem
import kotlinx.serialization.Serializable

/** One verified file on the drive. Written to the drive's manifests and kept in this phone's index. */
@Serializable
data class BackupRecord(
    /** [BackupSelection.key] of the phone photo it came from. */
    val key: String,
    /** Inside the PhotoVault folder, e.g. users/<id>/albums/Camera/2026/10/IMG_1234.jpg (originals/... before 24 Oct). */
    val drivePath: String,
    val sha256: String,
    /** Size of the file on the drive (smaller than the phone's when Storage saver shrank it). */
    val sizeBytes: Long,
    val originalName: String,
    val takenAtMillis: Long,
    val mimeType: String,
    val isVideo: Boolean,
    val savedAtMillis: Long,
    val deviceId: String,
    val storageSaver: Boolean = false,
    /** The phone album it came from (since 24 Oct; older records leave it empty). For the Storage page. */
    val album: String? = null,
    /** True for a Private person's backup (Phase 4B): [drivePath] is an encrypted object; [sha256] is of the plain bytes. */
    val encrypted: Boolean = false,
    /**
     * Where the photo was taken (7B, 7 Nov), so Places can show it after it leaves the phone. Null when unknown or for
     * older backups. For a Private person the whole record is sealed, so this is too.
     */
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** The phone folder it came from ("DCIM/Camera/"), so a restore puts it back there (15 Nov; older ones: null). */
    val folder: String? = null,
) {
    val fileName: String get() = if (encrypted) originalName else drivePath.substringAfterLast('/')

    /** Whose folder on the drive it is in: users/<this>/... */
    val personId: String get() = drivePath.substringAfter('/').substringBefore('/')
}

/** A backup moved to the drive's Recently deleted (30 days), with the record it needs to come back. */
@Serializable
data class TrashedBackup(val record: BackupRecord, val trashPath: String, val deletedAtMillis: Long)

/** A batch of records, saved as its own file on the drive (create-new, never edited). */
@Serializable
data class Manifest(
    val formatVersion: Int = 1,
    val deviceId: String,
    val createdAtMillis: Long,
    val records: List<BackupRecord>,
    /** Drive paths deleted from the drive by their owner (23 Oct, Settings > Storage). Later manifests win. */
    val removed: List<String> = emptyList(),
)

/** A phone file ready to upload: the original, or a smaller copy made by Storage saver. */
class PreparedFile(
    val source: ByteSource,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val compressed: Boolean,
    private val cleanup: () -> Unit = {},
) : AutoCloseable {
    override fun close() {
        runCatching { source.close() }
        cleanup()
    }
}

/** Reads photos from the phone. Android: MediaStore (original bytes, location kept). */
interface MediaReader {
    suspend fun open(item: MediaItem, storageSaver: Boolean): PreparedFile

    /** A small JPEG of the photo or video for Private backups, whose files can't show a preview on the drive. Null when none can be made. */
    suspend fun thumbnail(item: MediaItem): ByteArray? = null

    /** Where the photo was taken (latitude, longitude), or null (7B). */
    suspend fun location(item: MediaItem): Pair<Double, Double>? = null
}

/** What this phone already knows is backed up. Android: a file in the app's private storage. */
interface BackupIndex {
    /**
     * Keys of what was saved in [userId]'s own folder. Nothing else counts as backed up for them (VER-001, 11 Dec 2026):
     * someone who gets a new folder, because they left and came back, the family was set up again or the drive was
     * replaced, has nothing in it yet.
     */
    suspend fun keys(userId: String): Set<String>
    suspend fun add(records: List<BackupRecord>)

    /** Forgets photos whose backup was deleted from the drive, so a copy still on the phone is backed up again. */
    suspend fun remove(keys: Set<String>) = Unit
}

class MemoryBackupIndex : BackupIndex {
    val records = mutableListOf<BackupRecord>()
    override suspend fun keys(userId: String): Set<String> = records.filter { it.personId == userId }.map { it.key }.toSet()
    override suspend fun add(records: List<BackupRecord>) {
        this.records += records
    }

    override suspend fun remove(keys: Set<String>) {
        records.removeAll { it.key in keys }
    }
}

/** Why a backup stopped or didn't finish, in words a person can act on (feedback 24 Oct). */
enum class FailureReason(val plain: String) {
    NO_DRIVE("No drive is connected on this phone. Connect it in Settings > Drive."),
    NO_PASSWORD("The drive password isn't saved on this phone, so automatic backup can't sign in. Turn on Remember password in Settings > Drive."),
    NOT_JOINED("This phone isn't in the family on the drive yet. Open Family to join."),
    NO_PHOTO_ACCESS("Pixallery can't see your photos. Open the app and allow access."),
    DRIVE_UNREACHABLE("Couldn't reach the drive. Check that the router and its USB drive are on and that this phone is on the home Wi-Fi."),
    WRONG_PASSWORD("The drive refused the password. It may have been changed: enter it again in Settings > Drive."),
    SPACE_LIMIT_FULL("Your space on the drive is full. Ask the owner for more space."),
    DRIVE_FULL("The drive itself is full. Make room on it, then back up again."),
    CHECK_FAILED("Some files didn't match after uploading, so they weren't counted as backed up. They'll be tried again next time."),
    STOPPED("Backup was stopped. It carries on from where it stopped next time."),
    VPN_PERMISSION("Away-from-home backup needs the VPN permission. Open Settings > Remote access and tap Connect once."),
    VPN_FAILED("The VPN couldn't start for the away-from-home backup. Open Settings > Remote access to see why."),
    PRIVACY_NOT_CHOSEN("Choose how your backup is kept first: open Settings > Backup and pick Normal or Private."),
    PRIVATE_NOT_READY("Private backup is set up, but encrypted uploading isn't switched on yet in this version, so nothing was uploaded. Your photos stay safe on the phone."),
    NO_PRIVATE_KEY("This phone doesn't have your private key. Open Settings > Backup and restore it with your 24 words."),
    BUSY("Another phone in the family is backing up. This one takes its turn in about half an hour."),
    FOLDER_GONE("Your folder on the drive was moved or deleted while this backup ran, so it stopped. Open Family to check that you're still in the family."),
    OTHER("Something went wrong while backing up."),
}

data class BackupFailure(val reason: FailureReason, val detail: String? = null) {
    val message: String get() = if (reason == FailureReason.OTHER && detail != null) detail else reason.plain
}

data class BackupProgress(
    val total: Int,
    val done: Int,
    val uploaded: Int,
    val failed: Int,
    val bytes: Long,
    val current: String? = null,
) {
    val fraction: Float get() = if (total == 0) 1f else done / total.toFloat()
}

@Serializable
enum class BackupTrigger(val label: String) { SCHEDULED("Scheduled"), MANUAL("Back up now"), RETRY("Retry") }

/** One finished backup, kept in this phone's history. */
@Serializable
data class BackupRun(
    val trigger: BackupTrigger,
    val startedAtMillis: Long,
    val finishedAtMillis: Long,
    /** Photos and videos chosen for backup on this phone. */
    val eligible: Int,
    val alreadyBackedUp: Int,
    val uploaded: Int,
    val failedItems: Int,
    val bytes: Long,
    val failure: FailureReason? = null,
    val failureDetail: String? = null,
) {
    val succeeded: Boolean get() = failure == null && failedItems == 0
    val failureMessage: String? get() = failure?.let { BackupFailure(it, failureDetail).message }
}
