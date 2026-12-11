package com.deepak.photovault.core.backup

import com.deepak.photovault.core.media.MediaItem
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class Frequency(val label: String) { DAILY("Daily"), WEEKLY("Weekly"), MONTHLY("Monthly") }

/**
 * When scheduled backups run. Default (Deepak, 24 Oct 2026): every Sunday at 2 am.
 * Android starts it at or after this time, once the conditions are met (see [BackupSettings.chargingOnly]):
 * a phone not on charge at 2 am backs up as soon as it is charging on Wi-Fi.
 */
@Serializable
data class BackupSchedule(
    val enabled: Boolean = true,
    val frequency: Frequency = Frequency.WEEKLY,
    val hour: Int = 2,
    val minute: Int = 0,
    /** ISO day: 1 = Monday ... 7 = Sunday. Kept for settings saved before several days could be chosen. */
    val dayOfWeek: Int = 7,
    /** Weekly: every chosen day (24 Oct: several days a week). Null means just [dayOfWeek]. */
    val daysOfWeek: Set<Int>? = null,
    /** 1 to 28, so every month has it. */
    val dayOfMonth: Int = 1,
) {
    /** The first scheduled time strictly after [afterMillis]. */
    fun nextRun(afterMillis: Long, zone: TimeZone): Long {
        val after = Instant.fromEpochMilliseconds(afterMillis)
        var date = after.toLocalDateTime(zone).date
        repeat(70) {
            val matches = when (frequency) {
                Frequency.DAILY -> true
                Frequency.WEEKLY -> date.dayOfWeek.isoDayNumber in weekDays
                Frequency.MONTHLY -> date.dayOfMonth == dayOfMonth.coerceIn(1, 28)
            }
            if (matches) {
                val at = LocalDateTime(date, LocalTime(hour.coerceIn(0, 23), minute.coerceIn(0, 59))).toInstant(zone)
                if (at > after) return at.toEpochMilliseconds()
            }
            date = date.plus(1, DateTimeUnit.DAY)
        }
        error("No scheduled time found")
    }

    /** The weekdays a weekly backup runs on (never empty). */
    val weekDays: Set<Int> get() = daysOfWeek?.filter { it in 1..7 }?.toSet()?.ifEmpty { null } ?: setOf(dayOfWeek)

    /** "Sun", or "Mon, Wed, Sun"; "Every day" when all seven are chosen. */
    fun daysLabel(): String = if (weekDays.size == 7) "Every day" else weekDays.sorted().joinToString(", ") { DAY_NAMES[it - 1].take(3) }

    fun describe(): String {
        val time = timeLabel(hour, minute)
        return when (frequency) {
            Frequency.DAILY -> "Every day at $time"
            Frequency.WEEKLY -> if (weekDays.size == 1) "Every ${DAY_NAMES[weekDays.first() - 1]} at $time" else "${daysLabel()} at $time"
            Frequency.MONTHLY -> "On day $dayOfMonth of every month at $time"
        }
    }

    companion object {
        val DAY_NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

        /**
         * Each phone in the family gets its own start time (25 Oct): 2:00, 2:30, 3:00 ... so they don't all start at once
         * and wait for one another. [index] is this phone's place among all phones, in the order they joined.
         */
        fun slotTime(index: Int): Pair<Int, Int> {
            val minutes = 2 * 60 + (index.coerceAtLeast(0) % 12) * 30
            return minutes / 60 to minutes % 60
        }

        fun timeLabel(hour: Int, minute: Int): String = com.deepak.photovault.core.media.Timeline.clockTime(hour, minute)
    }
}

/** How this person's backup is kept (Phase 4A, 25 Oct). Chosen once, on purpose; nothing is pre-selected. */
@Serializable
enum class BackupPrivacy { UNSET, NORMAL, PRIVATE }

/** This phone's backup choices. Saved on the phone (each phone chooses its own). */
@Serializable
data class BackupSettings(
    val schedule: BackupSchedule = BackupSchedule(),
    val photos: Boolean = true,
    /** Off by default (Deepak, 24 Oct): only photos back up until videos are switched on. */
    val videos: Boolean = false,
    /** Phone folders (album IDs) to back up. Null means the default: Camera only (24 Oct). */
    val folders: Set<String>? = null,
    /** Scheduled backups wait for a charger (default on). "Back up now" never waits. */
    val chargingOnly: Boolean = true,
    /** Off: Wi-Fi only (any Wi-Fi). On: mobile data too, after a warning. */
    val mobileData: Boolean = false,
    val videosOnMobile: Boolean = false,
    /** Photos are compressed to 16 MP JPEG before upload (24 Oct). Videos are never compressed. */
    val storageSaver: Boolean = false,
    /** A scheduled backup may turn the VPN on by itself when away from home, and off right after (Phase 5B-1; off by default). */
    val awayBackup: Boolean = false,
    /** This phone's backup time was moved to its own slot when it joined the family (25 Oct), so it only happens once. */
    val staggered: Boolean = false,
    /** Normal or Private (encrypted) backup. UNSET until the person picks; backup does not run before that. */
    val privacy: BackupPrivacy = BackupPrivacy.UNSET,
    /** Free up space (29 Oct): 0 = Off (default); otherwise a phone copy may go to Recently deleted this many days after its backup, once checked again. */
    val freeUpDays: Int = 0,
    /**
     * Switched from Private to Normal and asked for the private backups to become normal pictures too (7 Nov). Since
     * 16 Nov [PrivateToNormal] does it after a family drive backup and clears this when nothing private is left.
     */
    val convertPrivateToNormal: Boolean = false,
    /** The first-time questions (privacy, quality, videos) were answered after joining (10 Nov). */
    val firstSetupDone: Boolean = false,
    /** This phone just started or asked to join a family and hasn't answered the first-time questions yet (10 Nov). */
    val askSetup: Boolean = false,
    /** Where this phone backs up (Phase 10, 13 Nov): the family drive, Google Drive, or both. */
    val destination: BackupDestination = BackupDestination.DRIVE,
    /** Google Drive backup only on Wi-Fi (its own setting: it runs on its own, not in the family drive's slot). */
    val googleWifiOnly: Boolean = true,
    /** Google Drive backup only while charging. */
    val googleChargingOnly: Boolean = false,
    /**
     * Google Drive's own choices (14 Nov): its days and time, folders, photos and videos, quality, charging and mobile
     * data. Null until something is changed for Google; until then it follows the family drive's choices
     * ([googleOptions]).
     */
    val google: GoogleOptions? = null,
) {
    /** Google's choices; before any were made: what to back up as for the family drive, every day at 3 am. */
    val googleOptions: GoogleOptions
        get() = google ?: GoogleOptions(
            photos = photos,
            videos = videos,
            folders = folders,
            chargingOnly = googleChargingOnly,
            mobileData = !googleWifiOnly,
            storageSaver = storageSaver,
        )

    /** These settings as the Google backup sees them: Google's own schedule, folders and switches, the rest shared. */
    fun forGoogle(): BackupSettings = googleOptions.let { g ->
        copy(
            schedule = g.schedule,
            photos = g.photos,
            videos = g.videos,
            folders = g.folders,
            chargingOnly = g.chargingOnly,
            mobileData = g.mobileData,
            videosOnMobile = g.videosOnMobile,
            storageSaver = g.storageSaver,
        )
    }

    /** Keeps Google's part of [view] (settings as [forGoogle] gives them, then changed) and nothing else. */
    fun withGoogleFrom(view: BackupSettings): BackupSettings = copy(
        google = GoogleOptions(
            schedule = view.schedule,
            photos = view.photos,
            videos = view.videos,
            folders = view.folders,
            chargingOnly = view.chargingOnly,
            mobileData = view.mobileData,
            videosOnMobile = view.videosOnMobile,
            storageSaver = view.storageSaver,
        ),
    )
}

/** What Google Drive backup does differently from the family drive's (14 Nov). Privacy is shared: one key per person. */
@Serializable
data class GoogleOptions(
    /** Every day at 3 am by default: Google can't crowd the home drive, so it needs no slot of its own. */
    val schedule: BackupSchedule = BackupSchedule(frequency = Frequency.DAILY, hour = 3, minute = 0),
    val photos: Boolean = true,
    val videos: Boolean = false,
    val folders: Set<String>? = null,
    val chargingOnly: Boolean = false,
    val mobileData: Boolean = false,
    val videosOnMobile: Boolean = false,
    val storageSaver: Boolean = false,
)

/**
 * Where photos are backed up (Phase 10). With [BOTH] a photo counts as backed up only once it is in both places
 * (Deepak, 13 Nov).
 */
@kotlinx.serialization.Serializable
enum class BackupDestination { DRIVE, GOOGLE, BOTH;
    val usesDrive: Boolean get() = this != GOOGLE
    val usesGoogle: Boolean get() = this != DRIVE
}

/** Which phone photos are backed up, and how a photo is recognised again later. */
object BackupSelection {
    fun isCamera(albumName: String) = albumName.equals("Camera", ignoreCase = true)

    fun includesFolder(settings: BackupSettings, albumId: String, albumName: String): Boolean =
        settings.folders?.contains(albumId) ?: isCamera(albumName)

    /**
     * The photos on this phone that these settings back up. One that is only on the drive has nothing to send (11 Dec 2026:
     * the Backup page counted those from a person's other phone as waiting).
     */
    fun eligible(items: List<MediaItem>, settings: BackupSettings, onMobileData: Boolean = false): List<MediaItem> =
        items.filter { item ->
            val typeOn = if (item.isVideo) settings.videos && (!onMobileData || settings.videosOnMobile) else settings.photos
            typeOn && !item.isDriveOnly && includesFolder(settings, item.albumId, item.albumName)
        }

    /**
     * Identity of a photo across app reinstalls and Android re-indexing: name, size and capture time. An edited
     * photo changes size, so it is backed up again as a new version.
     */
    fun key(item: MediaItem): String = keyOf(item.displayName, item.sizeBytes, item.takenAtMillis)

    fun keyOf(name: String, size: Long, takenAtMillis: Long) = "$name|$size|$takenAtMillis"
}
