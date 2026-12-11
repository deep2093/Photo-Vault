package com.deepak.photovault.core.household

import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.DriveNotFound
import com.deepak.photovault.core.drive.DrivePaths
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/**
 * Deleted people (A1, 11 Dec 2026, audit UX-201). "Delete backup", when someone leaves, is removed or closes the family,
 * moves their whole folder here in one step, as `deleted-people/<time>-<id>`, instead of deleting every file at once.
 * The owner can bring it back for [KEEP_DAYS] days; after that the owner's phone deletes it for good.
 *
 * - A note beside it (`<time>-<id>.json`, written before the move) keeps the person's name and the time. Only an entry
 *   whose note agrees with its folder is deleted by itself after 30 days; anything else waits for the owner to choose.
 * - Deleting for good first renames the folder to `<time>-<id>.purging`, in one step. Bringing it back takes the folder
 *   with the same kind of step, so only one of the two can win, even on two phones: a backup is never brought back
 *   half deleted. A stop part way leaves it listed as being deleted, to finish later.
 * - Until it goes, anyone with the drive's password can still open what is here (v1 privacy is folder separation only).
 */
class DeletedPeople(private val drive: DriveFileSystem) {

    /** One person's deleted backup. Its folder is built from a checked ID and time, so it can only be inside [ROOT]. */
    data class Entry(
        val userId: String,
        /** Their name when it was deleted; null without a note for this folder. */
        val name: String?,
        val deletedAtMillis: Long,
        /** False once deleting it for good has started: then it can only be deleted. */
        val restorable: Boolean,
        /** Its note agrees with its folder, so its 30 days can be counted and it may be deleted by itself after them. */
        val hasNote: Boolean = false,
        /** Space it takes on the drive, once counted. */
        val bytes: Long? = null,
    ) {
        /** Where it is now. */
        val folder: String get() = folderOf(userId, deletedAtMillis).let { if (restorable) it else it + PURGING }
    }

    @Serializable
    private data class Note(val userId: String, val name: String, val deletedAtMillis: Long)

    /**
     * Moves [userId]'s whole folder here. Returns null when they have no folder. Throws when it can't be moved: then
     * their folder is where it was, with everything in it.
     */
    suspend fun move(userId: String, name: String, now: Long): Entry? {
        val from = HouseholdStore.userFolder(userId)
        if (!drive.exists(from)) return null
        drive.mkdirs(ROOT)
        repeat(MAX_ATTEMPTS) { attempt ->
            val at = now + attempt
            val folder = folderOf(userId, at)
            val note = noteOf(folder)
            // The note first, so a folder that moved always has its name and its date.
            if (!drive.exists(folder) && !drive.exists(folder + PURGING) && drive.createNew(note, encode(Note(userId, name, at)))) {
                val moved = try {
                    drive.renameFolder(from, folder)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A reply can be lost after the folder moved, so the note goes only when the folder is still in place.
                    if (isThere(from)) deleteFile(note)
                    throw e
                }
                if (moved) return Entry(userId, name, at, restorable = true, hasNote = true)
                // Something else took that name meanwhile and nothing moved: try the next one.
                deleteFile(note)
            }
        }
        throw IllegalStateException("Couldn't move the backup to Deleted people")
    }

    /** What is here, newest first. Anything that isn't one of its own entries is left alone. */
    suspend fun list(): List<Entry> = read().entries

    /**
     * Puts [entry]'s folder back where it was, as it was. Not once deleting it for good has started or its 30 days are
     * up, and not over their folder if it is in use again. Asking again after a reply was lost finishes the job.
     */
    suspend fun restore(entry: Entry, now: Long) {
        val folder = folderOf(entry.userId, entry.deletedAtMillis)
        val note = noteOf(folder)
        val home = HouseholdStore.userFolder(entry.userId)
        if (drive.exists(folder + PURGING)) throw NotAllowed(BEING_DELETED)
        if (!drive.exists(folder)) {
            // Already moved back, and only the reply was lost: finish.
            if (drive.exists(note) && drive.exists(home)) {
                deleteFile(note)
                return
            }
            throw NotAllowed("This backup is no longer in Deleted people.")
        }
        if (now - entry.deletedAtMillis >= KEEP_DAYS * DAY_MILLIS) {
            throw NotAllowed("This backup has been in Deleted people for 30 days, so it is being deleted for good.")
        }
        drive.mkdirs(DrivePaths.parent(home))
        if (!drive.renameFolder(folder, home)) {
            throw NotAllowed("Their folder on the drive is in use again, so this backup can't go back there.")
        }
        deleteFile(note)
    }

    /**
     * Deletes [entry] for good: it is taken out of reach in one step, then every file goes (the lists of what was
     * backed up last), then the emptied folders, then its note. Returns how many things couldn't be deleted; when that
     * isn't 0 it stays here as being deleted, to finish later. [onDeleted] is told how many files have gone so far.
     */
    suspend fun purge(entry: Entry, onDeleted: (Int) -> Unit = {}): Int {
        val named = folderOf(entry.userId, entry.deletedAtMillis)
        val folder = named + PURGING
        // Nothing is deleted until it can no longer be brought back.
        if (drive.exists(named) && !drive.renameFolder(named, folder)) return 1
        var failed = 0
        if (drive.exists(folder)) {
            var deleted = 0
            val folders = mutableListOf(folder)
            val lists = mutableListOf<String>()
            val todo = ArrayDeque(listOf(folder))
            while (todo.isNotEmpty()) {
                val dir = todo.removeFirst()
                val entries = try {
                    drive.list(dir)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed++
                    continue
                }
                for (e in entries) {
                    if (e.name.isEmpty() || e.name == "." || e.name == ".." || '/' in e.name || '\\' in e.name) continue
                    val path = DrivePaths.join(dir, e.name)
                    when {
                        e.isFolder -> {
                            todo.addLast(path)
                            folders += path
                        }
                        path.startsWith("$folder/$MANIFESTS/") -> lists += path
                        deleteFile(path) -> onDeleted(++deleted)
                        else -> failed++
                    }
                }
            }
            // The lists of what was backed up go last, so a stop part way never leaves photos that nothing lists.
            for (path in lists) if (deleteFile(path)) onDeleted(++deleted) else failed++
            for (path in folders.asReversed()) {
                try {
                    drive.deleteEmptyFolder(path)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            // Anything still there (a name that can't be a path, a folder that wouldn't go) means it isn't finished.
            if (failed == 0 && drive.exists(folder)) failed = 1
        }
        // The note last, so one stopped part way still says whose backup it was.
        if (failed == 0) deleteFile(noteOf(named))
        return failed
    }

    /**
     * Deletes for good what has been here [KEEP_DAYS] days or more, going by its own note; and notes left over from a
     * move that never happened. Returns what is left; one that can't be deleted now stays, to try again next time.
     */
    suspend fun purgeExpired(now: Long): List<Entry> {
        val listing = read()
        for ((file, at) in listing.strayNotes) if (now - at >= KEEP_DAYS * DAY_MILLIS) deleteFile(DrivePaths.join(ROOT, file))
        // A folder renamed in here by hand, or one whose note doesn't match, waits for the owner.
        val due = listing.entries.filter { it.hasNote && now - it.deletedAtMillis >= KEEP_DAYS * DAY_MILLIS }
        for (entry in due) {
            try {
                purge(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return if (due.isEmpty()) listing.entries else list()
    }

    private class Listing(val entries: List<Entry>, val strayNotes: List<Pair<String, Long>>)

    private suspend fun read(): Listing {
        if (!drive.exists(ROOT)) return Listing(emptyList(), emptyList())
        val all = drive.list(ROOT)
        val folders = all.filter { it.isFolder }.map { it.name }.toSet()
        val files = all.filter { !it.isFolder }.map { it.name }.toSet()
        val entries = folders.mapNotNull { name ->
            val purging = name.endsWith(PURGING)
            val (at, id) = parse(name.removeSuffix(PURGING)) ?: return@mapNotNull null
            val noteName = "$at-$id.json"
            val note = if (noteName in files) readNote(DrivePaths.join(ROOT, noteName))?.takeIf { it.userId == id } else null
            Entry(id, note?.name, at, restorable = !purging, hasNote = note?.deletedAtMillis == at)
        }
        val strays = files.mapNotNull { file ->
            val stem = file.takeIf { it.endsWith(".json") }?.removeSuffix(".json") ?: return@mapNotNull null
            val (at, _) = parse(stem) ?: return@mapNotNull null
            if (stem in folders || stem + PURGING in folders) null else file to at
        }
        return Listing(entries.sortedByDescending { it.deletedAtMillis }, strays)
    }

    private suspend fun isThere(path: String): Boolean = try {
        drive.exists(path)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun deleteFile(path: String): Boolean = try {
        drive.delete(path)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: DriveNotFound) {
        true
    } catch (_: Exception) {
        false
    }

    private suspend fun readNote(path: String): Note? = try {
        HouseholdStore.json.decodeFromString(Note.serializer(), drive.read(path).decodeToString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun encode(note: Note): ByteArray = HouseholdStore.json.encodeToString(Note.serializer(), note).encodeToByteArray()

    companion object {
        /** Beside users/ and system/, so closing the family (which deletes system/) leaves it. */
        const val ROOT = "deleted-people"
        const val KEEP_DAYS = 30
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
        private const val MAX_ATTEMPTS = 8

        /** Added to a folder's name while it is being deleted for good ("." is never in an ID, so it can't clash). */
        private const val PURGING = ".purging"

        /** The latest time a name of its own can hold (1 Jan 2100): anything later wasn't made here. */
        private const val LATEST = 4_102_444_800_000L

        /** Inside a person's folder: the lists of what was backed up (BackupEngine's manifests). */
        private const val MANIFESTS = "manifests"

        private const val BEING_DELETED = "This backup is being deleted for good, so it can only be deleted now."

        private val FOLDER_NAME = Regex("""(\d{1,19})-(.+)""")

        internal fun folderOf(userId: String, at: Long): String {
            require(HouseholdStore.isMemberId(userId)) { "Invalid member ID" }
            require(at in 0..LATEST) { "Invalid time" }
            return DrivePaths.join(ROOT, "$at-$userId")
        }

        private fun noteOf(folder: String) = "$folder.json"

        /** Only names made here: a time in range written without leading zeros, then a safe ID. */
        private fun parse(name: String): Pair<Long, String>? {
            val m = FOLDER_NAME.matchEntire(name) ?: return null
            val at = m.groupValues[1].toLongOrNull() ?: return null
            val id = m.groupValues[2]
            if (at !in 1..LATEST || "$at-$id" != name || !HouseholdStore.isMemberId(id)) return null
            return at to id
        }
    }
}
