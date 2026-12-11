package com.deepak.photovault.core.backup

import com.deepak.photovault.core.drive.ByteSource
import com.deepak.photovault.core.drive.BytesSource
import com.deepak.photovault.core.drive.DriveFileSystem
import com.deepak.photovault.core.drive.DriveNotFound
import com.deepak.photovault.core.drive.DrivePaths
import com.deepak.photovault.core.household.HouseholdStore
import com.deepak.photovault.core.media.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid

/**
 * Backs up one person's phone photos into their own folder on the drive (docs/BACKUP_ENGINE.md).
 *
 * For every photo:
 * 1. Stream it to a private temporary file in users/<id>/.incoming, working out its SHA-256 on the way.
 * 2. Read the temporary file back from the drive and work out its SHA-256 again.
 * 3. Only if both match, publish it with a rename that never replaces anything (albums/<album>/YYYY/MM/name).
 *    If the name is taken by the very same file it counts as already there; a different file gets "name (2)".
 * 4. Only then is it recorded as backed up: in this phone's index and in a manifest file on the drive.
 *
 * Nothing is ever deleted from the phone here, and the only things deleted on the drive are this phone's own
 * temporary files.
 */
class BackupEngine(
    private val drive: DriveFileSystem,
    private val userId: String,
    private val deviceId: String,
    private val reader: MediaReader,
    private val index: BackupIndex,
    private val now: () -> Long,
    private val zone: TimeZone = TimeZone.currentSystemDefault(),
    /** Turns a platform error (SMB) into a reason a person can act on. */
    private val classify: (Throwable) -> BackupFailure = { BackupFailure(FailureReason.OTHER, it.message) },
    /** Set for a Private person: everything uploaded is encrypted with their key first. */
    private val vault: PrivateVault? = null,
    /**
     * Whether the phone's list is compared with the drive's own lists before each backup. Not for Google yet: its folder
     * listings can be cut short (audit CLOUD-001), and then photos that are there would look missing.
     */
    private val checkList: Boolean = true,
    /** Reads the drive's lists. A new one each time, so what was read isn't kept in memory for the whole backup. */
    private val catalog: () -> BackupCatalog = { BackupCatalog(drive, userId, vault) },
) {
    private val userFolder = HouseholdStore.userFolder(userId)
    private val incoming = DrivePaths.join(userFolder, INCOMING)

    /**
     * Backs up whichever of [items] aren't backed up yet, newest first, staying within [limitBytes] of space.
     * Never throws except for cancellation (after saving what was finished); problems end up in the result.
     */
    suspend fun run(
        items: List<MediaItem>,
        settings: BackupSettings,
        limitBytes: Long,
        trigger: BackupTrigger,
        onProgress: (BackupProgress) -> Unit = {},
    ): BackupRun {
        val started = now()
        var uploaded = 0
        var failed = 0
        var bytes = 0L
        var already = 0
        var processed = 0
        var failure: BackupFailure? = null
        val pending = mutableListOf<BackupRecord>()
        try {
            matchListWithDrive()
            val done = index.keys(userId)
            val todo = items.filter { BackupSelection.key(it) !in done }.sortedByDescending { it.takenAtMillis }
            already = items.size - todo.size
            onProgress(BackupProgress(todo.size, 0, 0, 0, 0))
            if (todo.isNotEmpty()) {
                drive.mkdirs(incoming)
                cleanUpOwnTemporaryFiles()
                var used = drive.folderSize(userFolder)
                var free = drive.space().freeBytes
                for (item in todo) {
                    currentCoroutineContext().ensureActive()
                    onProgress(BackupProgress(todo.size, processed, uploaded, failed, bytes, item.displayName))
                    val opened = try {
                        reader.open(item, settings.storageSaver && !item.isVideo)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Deleted or moved on the phone since the list was made: nothing to back up.
                        processed++
                        continue
                    }
                    val outcome = opened.use { prepared ->
                        when {
                            used + prepared.sizeBytes > limitBytes -> Outcome.Stop(FailureReason.SPACE_LIMIT_FULL)
                            free - prepared.sizeBytes < DRIVE_MARGIN_BYTES -> Outcome.Stop(FailureReason.DRIVE_FULL)
                            else -> backUpOne(item, prepared).let { o ->
                                // Where it was taken goes with it (7B), for Places once it leaves the phone.
                                if (o is Outcome.Saved) {
                                    val at = runCatching { reader.location(item) }.getOrNull()
                                    if (at != null) Outcome.Saved(o.record.copy(latitude = at.first, longitude = at.second)) else o
                                } else o
                            }
                        }
                    }
                    if (outcome !is Outcome.Stop) processed++
                    when (outcome) {
                        is Outcome.Saved -> {
                            index.add(listOf(outcome.record))
                            pending += outcome.record
                            uploaded++
                            bytes += outcome.record.sizeBytes
                            used += outcome.record.sizeBytes
                            free -= outcome.record.sizeBytes
                            if (pending.size >= MANIFEST_BATCH) flush(pending)
                        }
                        Outcome.Mismatch -> failed++
                        is Outcome.Stop -> {
                            failure = BackupFailure(outcome.reason)
                            break
                        }
                    }
                }
                onProgress(BackupProgress(todo.size, processed, uploaded, failed, bytes))
            }
            if (failure == null && failed > 0) failure = BackupFailure(FailureReason.CHECK_FAILED)
            // Previews for older backups (28 Oct). Best effort; never changes the result of the backup.
            if (failure == null) runCatching { addMissingThumbnails(items) }.onFailure { if (it is CancellationException) throw it }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { flushOrForget(pending) }
            throw e
        } catch (e: Throwable) {
            failure = classify(e)
        } finally {
            withContext(NonCancellable) {
                val waiting = pending.toList()
                val problem = flushOrForget(pending)
                if (problem != null) {
                    uploaded -= waiting.size
                    bytes -= waiting.sumOf { it.sizeBytes }
                    if (failure == null) failure = classify(problem)
                }
            }
        }
        // Nothing in a folder that was moved or deleted counts any more. If it is put back, its lists are read again.
        if (failure != null && drive is OwnFolder && drive.gone()) {
            failure = BackupFailure(FailureReason.FOLDER_GONE)
            withContext(NonCancellable) { runCatching { index.remove(index.keys(userId)) } }
        }
        return BackupRun(
            trigger = trigger,
            startedAtMillis = started,
            finishedAtMillis = now(),
            eligible = items.size,
            alreadyBackedUp = already,
            uploaded = uploaded,
            failedItems = failed,
            bytes = bytes,
            failure = failure?.reason,
            failureDetail = failure?.detail,
        )
    }

    private sealed interface Outcome {
        data class Saved(val record: BackupRecord) : Outcome
        data object Mismatch : Outcome
        data class Stop(val reason: FailureReason) : Outcome
    }

    private suspend fun backUpOne(item: MediaItem, prepared: PreparedFile): Outcome =
        if (vault != null) backUpPrivate(vault, item, prepared) else backUpNormal(item, prepared)

    /**
     * Private: the same safety as Normal, with encryption in between. The photo is encrypted as it streams, the
     * stored copy is read back, decrypted and checked against the plain SHA-256, and only then published under a
     * random name. A thumbnail is stored encrypted beside it.
     */
    private suspend fun backUpPrivate(vault: PrivateVault, item: MediaItem, prepared: PreparedFile): Outcome {
        val temp = DrivePaths.join(incoming, "$deviceId-${Uuid.random()}$TEMP_SUFFIX")
        val hasher = newSha256()
        var size = 0L
        val hashing = object : ByteSource {
            override fun read(buffer: ByteArray): Int {
                val n = prepared.source.read(buffer)
                if (n > 0) {
                    hasher.update(buffer, 0, n)
                    size += n
                }
                return n
            }

            override fun close() = Unit
        }
        val id = vault.newObjectId()
        try {
            check(drive.writeNew(temp, vault.encrypt(hashing, ObjectKind.MEDIA, id))) { "Temporary name already in use" }
            val local = hasher.hex()
            val checker = newSha256()
            var checkedSize = 0L
            try {
                vault.decrypt(ObjectKind.MEDIA, id, { sink -> drive.readStream(temp, sink) }) { b, n ->
                    checker.update(b, 0, n)
                    checkedSize += n
                }
            } catch (_: ObjectAuthenticationFailed) {
                drive.delete(temp)
                return Outcome.Mismatch
            }
            if (checker.hex() != local || checkedSize != size) {
                drive.delete(temp)
                return Outcome.Mismatch
            }
            val path = PrivatePaths.path(userFolder, ObjectKind.MEDIA, id)
            drive.mkdirs(DrivePaths.parent(path))
            check(drive.rename(temp, path)) { "Encrypted name already in use" }
            writeThumbnail(vault, item, id)
            return Outcome.Saved(
                BackupRecord(
                    key = BackupSelection.key(item),
                    drivePath = path,
                    sha256 = local,
                    sizeBytes = size,
                    originalName = safeName(prepared.name),
                    takenAtMillis = item.takenAtMillis,
                    mimeType = prepared.mimeType,
                    isVideo = item.isVideo,
                    savedAtMillis = now(),
                    deviceId = deviceId,
                    storageSaver = prepared.compressed,
                    album = item.albumName.ifBlank { null },
                    folder = item.folder,
                    encrypted = true,
                ),
            )
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { drive.delete(temp) } }
            throw e
        }
    }

    /** Best effort: a photo without a thumbnail still backs up, and shows as a plain tile until it is opened. */
    private suspend fun writeThumbnail(vault: PrivateVault, item: MediaItem, id: String) {
        val bytes = try {
            reader.thumbnail(item)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        val path = PrivatePaths.path(userFolder, ObjectKind.THUMB, id)
        try {
            drive.mkdirs(DrivePaths.parent(path))
            drive.writeNew(path, vault.encrypt(BytesSource(bytes), ObjectKind.THUMB, id))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            runCatching { drive.delete(path) }
        }
    }

    private suspend fun backUpNormal(item: MediaItem, prepared: PreparedFile): Outcome {
        val temp = DrivePaths.join(incoming, "$deviceId-${Uuid.random()}$TEMP_SUFFIX")
        val hasher = newSha256()
        var size = 0L
        val hashing = object : ByteSource {
            override fun read(buffer: ByteArray): Int {
                val n = prepared.source.read(buffer)
                if (n > 0) {
                    hasher.update(buffer, 0, n)
                    size += n
                }
                return n
            }

            override fun close() = Unit
        }
        try {
            check(drive.writeNew(temp, hashing)) { "Temporary name already in use" }
            val local = hasher.hex()
            val (remote, remoteSize) = checksumOnDrive(temp)
            if (remote != local || remoteSize != size) {
                drive.delete(temp)
                return Outcome.Mismatch
            }
            val folder = folderFor(item)
            drive.mkdirs(folder)
            val path = publish(temp, folder, safeName(prepared.name), local, size)
            writeNormalThumbnail(item, path)
            val record = BackupRecord(
                key = BackupSelection.key(item),
                drivePath = path,
                sha256 = local,
                sizeBytes = size,
                originalName = item.displayName,
                takenAtMillis = item.takenAtMillis,
                mimeType = prepared.mimeType,
                isVideo = item.isVideo,
                savedAtMillis = now(),
                deviceId = deviceId,
                storageSaver = prepared.compressed,
                album = item.albumName.ifBlank { null },
                folder = item.folder,
            )
            return Outcome.Saved(record)
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { drive.delete(temp) } }
            throw e
        }
    }

    /**
     * Free up space (29 Oct): reads every backup in [ready] back from the drive and compares it with what was written
     * (same size, same checksum), and makes sure the drive has a preview so the photo still shows after the phone copy
     * goes. Returns the ones that passed and how many didn't. Nothing is deleted here. A Private person's files are
     * decrypted and checked the same way (8B): every part must authenticate, and the plain size and checksum must match
     * the phone's original, and the small private preview must be on the drive.
     */
    suspend fun verifyForRemoval(ready: List<FreeUpSpace.Ready>, onProgress: (Int, Int) -> Unit = { _, _ -> }): Pair<List<FreeUpSpace.Ready>, Int> {
        val passed = mutableListOf<FreeUpSpace.Ready>()
        var failed = 0
        val listings = HashMap<String, Map<String, Long>>()
        ready.forEachIndexed { i, r ->
            currentCoroutineContext().ensureActive()
            onProgress(i, ready.size)
            val ok = try {
                if (r.record.encrypted) {
                    verifyPrivate(r)
                } else {
                val folder = DrivePaths.parent(r.record.drivePath)
                val sizes = listings.getOrPut(folder) { drive.list(folder).filter { !it.isFolder }.associate { it.name to it.size } }
                val size = sizes[r.record.drivePath.substringAfterLast('/')]
                size == r.record.sizeBytes && checksumOnDrive(r.record.drivePath).first == r.record.sha256 && ensurePreview(r)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (ok) passed += r else failed++
        }
        onProgress(ready.size, ready.size)
        return passed to failed
    }

    /** Private backup: the stored file must decrypt (every part checked) to the same bytes that were backed up. */
    private suspend fun verifyPrivate(r: FreeUpSpace.Ready): Boolean {
        val vault = vault ?: return false
        val path = r.record.drivePath
        if (!r.record.encrypted || !path.endsWith(".${ObjectKind.MEDIA.extension}")) return false
        val id = path.substringAfterLast('/').substringBeforeLast('.')
        if (!drive.exists(path)) return false
        val checker = newSha256()
        var size = 0L
        try {
            vault.decrypt(ObjectKind.MEDIA, id, { sink -> drive.readStream(path, sink) }) { b, n ->
                checker.update(b, 0, n)
                size += n
            }
        } catch (_: ObjectAuthenticationFailed) {
            return false
        }
        if (size != r.record.sizeBytes || checker.hex() != r.record.sha256) return false
        val thumb = PrivatePaths.path(userFolder, ObjectKind.THUMB, id)
        if (drive.exists(thumb)) return true
        writeThumbnail(vault, r.item, id)
        return drive.exists(thumb)
    }

    private suspend fun ensurePreview(r: FreeUpSpace.Ready): Boolean {
        val thumb = NormalThumbs.pathFor(r.record.drivePath) ?: return false
        if (drive.exists(thumb)) return true
        writeNormalThumbnail(r.item, r.record.drivePath)
        return drive.exists(thumb)
    }

    /** Best effort: a small preview beside the photo (28 Oct), so drive-only photos show quickly. Never fails a backup. */
    private suspend fun writeNormalThumbnail(item: MediaItem, photoPath: String) {
        val thumb = NormalThumbs.pathFor(photoPath) ?: return
        try {
            val bytes = reader.thumbnail(item) ?: return
            drive.mkdirs(DrivePaths.parent(thumb))
            drive.createNew(thumb, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Previews for photos backed up before 28 Oct: for each backup of this person that has none and whose photo is
     * still on this phone, make and save one. Does up to [limit] per run; leaves a marker on the drive when there is
     * nothing left to do, so later runs skip all of this. Photos only on the drive can't be done from here.
     */
    suspend fun addMissingThumbnails(items: List<MediaItem>, limit: Int = CATCH_UP_PER_RUN): Int {
        if (vault != null) return 0
        val marker = DrivePaths.join(userFolder, NormalThumbs.FOLDER, "$CAUGHT_UP-$deviceId")
        if (drive.exists(marker)) return 0
        val byKey = items.associateBy { BackupSelection.key(it) }
        val records = catalog().records().filter { it.key in byKey && !it.encrypted }
        var made = 0
        var left = false
        val existing = HashMap<String, Set<String>>()
        for (record in records) {
            currentCoroutineContext().ensureActive()
            val thumb = NormalThumbs.pathFor(record.drivePath) ?: continue
            val folder = DrivePaths.parent(thumb)
            val names = existing.getOrPut(folder) { drive.list(folder).filter { !it.isFolder }.map { it.name }.toSet() }
            if (thumb.substringAfterLast('/') in names) continue
            if (made >= limit) {
                left = true
                break
            }
            val item = byKey[record.key] ?: continue
            try {
                val bytes = reader.thumbnail(item) ?: continue
                drive.mkdirs(folder)
                if (drive.createNew(thumb, bytes)) made++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        if (!left) {
            runCatching {
                drive.mkdirs(DrivePaths.parent(marker))
                drive.createNew(marker, ByteArray(1))
            }
        }
        return made
    }

    /** Renames [temp] to [name] in [folder] without replacing; "name (2).jpg" and so on when taken. */
    private suspend fun publish(temp: String, folder: String, name: String, sha256: String, size: Long): String =
        DrivePublish.publish(drive, temp, folder, name, sha256, size)

    private suspend fun checksumOnDrive(path: String): Pair<String, Long> = DrivePublish.checksum(drive, path)

    /** users/<id>/albums/<phone album>/YYYY/MM (24 Oct: the drive mirrors the phone's albums). */
    private fun folderFor(item: MediaItem): String {
        val date = Instant.fromEpochMilliseconds(item.takenAtMillis).toLocalDateTime(zone).date
        return DrivePaths.join(userFolder, ALBUMS, albumFolder(item.albumName), date.year.toString(), date.monthNumber.toString().padStart(2, '0'))
    }

    /** Leftovers from a backup that was cut off (this phone's only; another phone may be uploading now). */
    private suspend fun cleanUpOwnTemporaryFiles() = DrivePublish.clearOwnTemporaryFiles(drive, incoming, deviceId)

    /**
     * E5 (18 Nov): the last list of new backups must reach the drive. If it can't be saved, this phone forgets those
     * photos so the next backup sends them again, rather than counting them as safe when the drive doesn't list them.
     */
    private suspend fun flushOrForget(pending: MutableList<BackupRecord>): Throwable? {
        if (pending.isEmpty()) return null
        val problem = runCatching { flush(pending) }.exceptionOrNull() ?: return null
        runCatching { index.remove(pending.map { it.key }.toSet()) }
        pending.clear()
        return problem
    }

    /** Saves finished records as a new manifest file on the drive. */
    private suspend fun flush(pending: MutableList<BackupRecord>) {
        if (pending.isEmpty()) return
        val manifest = Manifest(deviceId = deviceId, createdAtMillis = now(), records = pending.toList())
        val folder = DrivePaths.join(userFolder, MANIFESTS, deviceId)
        drive.mkdirs(folder)
        val bytes = encodeManifest(vault, manifest)
        while (!drive.createNew(DrivePaths.join(folder, manifestName(manifest.createdAtMillis, vault != null)), bytes)) Unit
        pending.clear()
    }

    /**
     * VER-001 (11 Dec 2026): only what the drive's own lists name counts as backed up. A new phone, or the app reinstalled,
     * learns that here. Otherwise this phone forgets whatever they don't name, so it is sent again: a photo deleted from
     * the drive on another phone, one whose list was never saved because Android stopped the app (DATA-002), or all of
     * them after the drive was replaced. It waits and looks again before forgetting anything, in case the folder was only
     * away for a moment: sending everything again takes hours, and a Private person would get a second copy of it all.
     */
    private suspend fun matchListWithDrive() {
        val known = index.keys(userId)
        if (known.isEmpty()) {
            val listed = catalog().records()
            if (listed.isNotEmpty()) index.add(listed)
        } else if (checkList) {
            try {
                var missing = notListed(known)
                if (missing.isNotEmpty()) {
                    delay(LOOK_AGAIN_MS)
                    missing = notListed(missing)
                }
                if (missing.isNotEmpty()) index.remove(missing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The check never stops a backup. What couldn't be read or corrected now is tried again next time.
            }
        }
    }

    /** The photos in [known] that no list on the drive names. None when a list can't be opened this time: it may name them. */
    private suspend fun notListed(known: Set<String>): Set<String> = catalog().keys()?.let { known - it }.orEmpty()

    companion object {
        const val INCOMING = ".incoming"
        const val MANIFESTS = "manifests"

        /** Each phone album gets its own folder under this one (24 Oct). */
        const val ALBUMS = "albums"

        /** A phone album's name made safe as a folder name on any drive. */
        fun albumFolder(name: String): String {
            val clean = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.').trim().take(60)
            return clean.ifEmpty { "No album" }
        }
        const val TEMP_SUFFIX = ".part"
        const val CAUGHT_UP = ".previews-done"
        const val CATCH_UP_PER_RUN = 150
        /** Stop before the drive is completely full, so the router and other phones still work. */
        const val DRIVE_MARGIN_BYTES = 1_000_000_000L
        const val MANIFEST_BATCH = 25

        /** Before photos that seem gone from the drive are forgotten. Long enough for a router to bring its disk back. */
        const val LOOK_AGAIN_MS = 15_000L

        internal val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** A Private person's manifests are sealed and end in .pxm; Normal ones are readable .json. */
        fun manifestName(millis: Long, sealed: Boolean = false) =
            "m-${millis.toString().padStart(14, '0')}-${Uuid.random().toString().take(8)}.${if (sealed) "pxm" else "json"}"

        fun manifestTime(name: String): Long? = Regex("""m-(\d{14})-[0-9a-f]{8}\.(json|pxm)""").matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()

        internal const val MANIFEST_PURPOSE = "manifest"
        internal const val NOTE_PURPOSE = "trash-note"

        internal fun encodeManifest(vault: PrivateVault?, manifest: Manifest): ByteArray {
            val plain = json.encodeToString(Manifest.serializer(), manifest).encodeToByteArray()
            return vault?.sealRecord(plain, MANIFEST_PURPOSE) ?: plain
        }

        /** Characters that SMB drives refuse, replaced; empty names get a stand-in. */
        fun safeName(name: String): String {
            val cleaned = name.map { c -> if (c < ' ' || c in "\\/:*?\"<>|") '_' else c }.joinToString("").trim().trimEnd('.')
            val limited = if (cleaned.length > 120) cleaned.take(100) + cleaned.takeLast(20) else cleaned
            return limited.ifEmpty { "photo" }.let { if (it.startsWith('.')) "_$it" else it }
        }
    }
}

/**
 * What a [BackupCatalog] has already read from the drive, kept between reads (21 Nov, Deepak: "manual refresh takes too
 * long"). A list file (manifest) and a trash note never change once written, so each is read once; one that has gone
 * from the drive is dropped from here too. Used from one thread at a time (the app's main thread).
 */
class CatalogCache {
    internal val manifests = HashMap<String, Manifest>()
    internal val notes = HashMap<String, TrashedBackup>()

    fun clear() {
        manifests.clear()
        notes.clear()
    }
}

/**
 * This phone's copies of the drive's list files, so each is fetched only once (VER-001: all of them are checked before
 * every backup, one per 25 photos). They never change once written. Losing the copies is fine: they are fetched again, so
 * neither call throws when the phone can't read or keep one.
 */
interface SavedLists {
    /** The copy of [path], or null when there is none or the file on the drive, of [size] bytes, isn't what was copied. */
    suspend fun get(path: String, size: Long): ByteArray?

    suspend fun put(path: String, bytes: ByteArray)
}

/** Reads what a person has on the drive: every manifest from every one of their phones. */
class BackupCatalog(
    private val drive: DriveFileSystem,
    userId: String,
    private val vault: PrivateVault? = null,
    private val cache: CatalogCache? = null,
    private val saved: SavedLists? = null,
) {
    private val userFolder = HouseholdStore.userFolder(userId)
    private val manifests = DrivePaths.join(userFolder, BackupEngine.MANIFESTS)

    /** From the last [records]: lists found, and how many of them couldn't be read (locked or damaged). */
    var listsFound = 0
        private set
    var listsUnreadable = 0
        private set

    suspend fun records(): List<BackupRecord> {
        val out = LinkedHashMap<String, BackupRecord>()
        readLists { manifest ->
            manifest.records.forEach { out[it.drivePath] = it }
            manifest.removed.forEach { out.remove(it) }
        }
        return out.values.toList()
    }

    /**
     * The key of every photo that is backed up, or null when a list couldn't be opened this time: it may name more. A
     * picture that is on the phone twice, with two dates, is one file and one of [records], but both of its keys are here.
     */
    suspend fun keys(): Set<String>? {
        val keysByFile = HashMap<String, Set<String>>()
        val allOpened = readLists { manifest ->
            manifest.records.forEach { keysByFile[it.drivePath] = keysByFile[it.drivePath].orEmpty() + it.key }
            manifest.removed.forEach { keysByFile.remove(it) }
        }
        return if (allOpened) keysByFile.values.flatMapTo(HashSet()) { it } else null
    }

    /** Hands every list to [onList], oldest first. Returns whether all of them could be opened. */
    private suspend fun readLists(onList: (Manifest) -> Unit): Boolean {
        listsFound = 0
        listsUnreadable = 0
        var allOpened = true
        // Every phone's manifests in time order (their names start with the time), so a deletion only hides
        // what was saved before it, and a photo backed up again afterwards shows again.
        val files = drive.list(manifests).filter { it.isFolder }.flatMap { device ->
            val folder = DrivePaths.join(manifests, device.name)
            drive.list(folder).filter { !it.isFolder && (it.name.endsWith(".json") || it.name.endsWith(".pxm")) }.map { DrivePaths.join(folder, it.name) to it.size }
        }.sortedBy { (path, _) -> path.substringAfterLast('/') }
        listsFound = files.size
        cache?.manifests?.keys?.retainAll(files.map { it.first }.toSet())
        for ((path, size) in files) {
            val manifest = cache?.manifests?.get(path) ?: try {
                // A list that can't be opened yet (a Private key not ready) isn't kept, so it is tried again next time.
                readManifest(path, size)?.also { cache?.manifests?.put(path, it) } ?: run { listsUnreadable++; allOpened = false; null } ?: continue
            } catch (_: DriveNotFound) {
                allOpened = false
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (_: SerializationException) {
                // Broken for good (a power cut, for example): nobody can use what it named, so it counts as an empty list
                // and those photos go into a new one.
                listsUnreadable++
                continue // A damaged manifest never stops a backup.
            } catch (_: Exception) {
                listsUnreadable++
                allOpened = false
                continue
            }
            onList(manifest)
        }
        return allOpened
    }

    private suspend fun readManifest(path: String, size: Long): Manifest? {
        // A copy on the phone that doesn't open says nothing about the drive, so the real one is read then.
        saved?.get(path, size)?.let { copy -> runCatching { openManifest(path, copy) }.getOrNull() }?.let { return it }
        val raw = drive.read(path)
        return openManifest(path, raw)?.also { saved?.put(path, raw) }
    }

    /**
     * Null when this phone can't open it: it is private and the key isn't here, or a newer version of the app wrote it.
     * Throws [SerializationException] when it is broken.
     */
    private fun openManifest(path: String, raw: ByteArray): Manifest? {
        // What a power cut leaves of a file that was just written. No key opens that either.
        if (raw.all { it == 0.toByte() }) throw SerializationException("The list is blank")
        val plain = if (path.endsWith(".pxm")) (vault?.openRecord(raw, BackupEngine.MANIFEST_PURPOSE) ?: return null) else raw
        val text = plain.decodeToString()
        return try {
            BackupEngine.json.decodeFromString(Manifest.serializer(), text)
        } catch (e: SerializationException) {
            if (BackupEngine.json.parseToJsonElement(text) is JsonObject) null else throw e
        }
    }

    /**
     * Deletes backups from the drive (23 Oct, Settings > Storage, after a warning). Only files inside this
     * person's own folder. The deletion is written down first, then the files go, so the list never shows a
     * file that is gone. The phone itself is never touched.
     */
    suspend fun remove(records: List<BackupRecord>, deviceId: String, now: Long) {
        if (records.isEmpty()) return
        val own = records.filter { it.drivePath.startsWith("$userFolder/") && !it.drivePath.contains("..") }
        require(own.size == records.size) { "Only your own backups can be deleted" }
        val folder = DrivePaths.join(manifests, deviceId)
        drive.mkdirs(folder)
        val note = Manifest(deviceId = deviceId, createdAtMillis = now, records = emptyList(), removed = own.map { it.drivePath })
        val bytes = BackupEngine.encodeManifest(vault, note)
        var path = DrivePaths.join(folder, BackupEngine.manifestName(now, vault != null))
        while (!drive.createNew(path, bytes)) path = DrivePaths.join(folder, BackupEngine.manifestName(now, vault != null))
        cache?.manifests?.put(path, note)
        for (r in own) {
            try {
                drive.delete(r.drivePath)
            } catch (_: DriveNotFound) {
                // Already gone.
            }
            deleteThumb(r.drivePath)
        }
    }

    // ---- Recently deleted on the drive (Phase 5A, 25 Oct): 30 days to change your mind ----

    private val trashFolder = DrivePaths.join(userFolder, "trash")
    private val trashFiles = DrivePaths.join(trashFolder, "files")

    private fun own(records: List<BackupRecord>): List<BackupRecord> {
        val own = records.filter { it.drivePath.startsWith("$userFolder/") && !it.drivePath.contains("..") }
        require(own.size == records.size) { "Only your own backups can be changed" }
        return own
    }

    /**
     * A1 (11 Dec 2026, audit DATA-007): a note in the trash is only believed when its file is directly in this person's
     * trash and its photo was in their own folder. Anyone can write to the drive, so a note pointing anywhere else is
     * never shown, put back or deleted.
     */
    private fun isOwnNote(t: TrashedBackup): Boolean {
        val path = runCatching { DrivePaths.check(t.trashPath) }.getOrNull() ?: return false
        val photo = runCatching { DrivePaths.check(t.record.drivePath) }.getOrNull() ?: return false
        return path == t.trashPath && DrivePaths.parent(path) == trashFiles && path.length > trashFiles.length + 1 &&
            photo == t.record.drivePath && photo.startsWith("$userFolder/") && !photo.contains("..")
    }

    private fun requireOwnNotes(items: List<TrashedBackup>) = require(items.all(::isOwnNote)) { "Only your own backups can be changed" }

    private suspend fun writeManifest(deviceId: String, now: Long, records: List<BackupRecord>, removed: List<String>) {
        val folder = DrivePaths.join(manifests, deviceId)
        drive.mkdirs(folder)
        val note = Manifest(deviceId = deviceId, createdAtMillis = now, records = records, removed = removed)
        val bytes = BackupEngine.encodeManifest(vault, note)
        var at = now
        // Manifest names start with the time; a clash means another note landed in the same millisecond.
        var path = DrivePaths.join(folder, BackupEngine.manifestName(at, vault != null))
        while (!drive.createNew(path, bytes)) {
            at++
            path = DrivePaths.join(folder, BackupEngine.manifestName(at, vault != null))
        }
        cache?.manifests?.put(path, note)
    }

    /**
     * Moves backups into the drive's Recently deleted instead of deleting them. A small note beside each file keeps
     * its record, so it can come back exactly as it was. The photo leaves the list at once. Returns the notes of what
     * went (21 Nov: the app shows them in Recently deleted straight away, without reading the drive again).
     */
    suspend fun trash(records: List<BackupRecord>, deviceId: String, now: Long): List<TrashedBackup> {
        val chosen = own(records)
        if (chosen.isEmpty()) return emptyList()
        drive.mkdirs(trashFiles)
        val moved = mutableListOf<BackupRecord>()
        val notes = mutableListOf<TrashedBackup>()
        for ((i, r) in chosen.withIndex()) {
            // An encrypted file keeps its random ID in the trash, so nothing about the photo is readable there.
            val target = DrivePaths.join(trashFiles, if (r.encrypted) "$now-$i-${PrivatePaths.idOf(r.drivePath)}.pxo" else "$now-$i-${r.fileName}")
            val note = TrashedBackup(r, target, now)
            val noteBytes = BackupEngine.json.encodeToString(TrashedBackup.serializer(), note).encodeToByteArray()
            val noteFile = DrivePaths.join(trashFolder, "$now-$i.${if (vault != null) "pxn" else "json"}")
            // The note first, so a file in the trash can never be without its record.
            if (!drive.createNew(noteFile, vault?.sealRecord(noteBytes, BackupEngine.NOTE_PURPOSE) ?: noteBytes)) continue
            try {
                if (drive.rename(r.drivePath, target)) {
                    moved += r
                    notes += note
                    cache?.notes?.put(noteFile, note)
                } else {
                    drive.delete(noteFile)
                }
            } catch (_: DriveNotFound) {
                drive.delete(noteFile)
            }
        }
        if (moved.isNotEmpty()) writeManifest(deviceId, now, emptyList(), moved.map { it.drivePath })
        return notes
    }

    /** What is in the drive's Recently deleted, newest first. Notes already read are not read again ([cache]). */
    suspend fun trashed(): List<TrashedBackup> {
        val names = drive.list(trashFolder).filter { !it.isFolder && (it.name.endsWith(".json") || it.name.endsWith(".pxn")) }.map { it.name }
        cache?.notes?.keys?.retainAll(names.map { DrivePaths.join(trashFolder, it) }.toSet())
        return names.mapNotNull { name ->
            val path = DrivePaths.join(trashFolder, name)
            cache?.notes?.get(path) ?: try {
                val raw = drive.read(path)
                val plain = if (name.endsWith(".pxn")) (vault?.openRecord(raw, BackupEngine.NOTE_PURPOSE) ?: return@mapNotNull null) else raw
                BackupEngine.json.decodeFromString(TrashedBackup.serializer(), plain.decodeToString()).also { cache?.notes?.put(path, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }.filter(::isOwnNote).sortedByDescending { it.deletedAtMillis }
    }

    /**
     * Puts backups back where they were. A file whose old place is taken stays in the trash. Returns the ones that went
     * back (21 Nov: the app shows them again straight away).
     */
    suspend fun restore(items: List<TrashedBackup>, deviceId: String, now: Long): List<TrashedBackup> {
        requireOwnNotes(items)
        val restored = mutableListOf<TrashedBackup>()
        val back = mutableListOf<BackupRecord>()
        for (t in items) {
            val ok = try {
                drive.mkdirs(t.record.drivePath.substringBeforeLast('/'))
                drive.rename(t.trashPath, t.record.drivePath)
            } catch (_: DriveNotFound) {
                false
            }
            if (ok) {
                back += t.record
                restored += t
                forgetNote(t)
            }
        }
        if (back.isNotEmpty()) writeManifest(deviceId, now, back, emptyList())
        return restored
    }

    /** Deletes backups from the trash for good. */
    suspend fun deleteForever(items: List<TrashedBackup>) {
        requireOwnNotes(items)
        for (t in items) {
            try {
                drive.delete(t.trashPath)
            } catch (_: DriveNotFound) {
            }
            deleteThumb(t.record.drivePath)
            forgetNote(t)
        }
    }

    /** Clears what has been in the trash for [TRASH_DAYS] days or more. Returns what is left. */
    suspend fun purgeExpired(now: Long): List<TrashedBackup> {
        val all = trashed()
        val (old, fresh) = all.partition { now - it.deletedAtMillis >= TRASH_DAYS * DAY_MILLIS }
        deleteForever(old)
        return fresh
    }

    private suspend fun forgetNote(t: TrashedBackup) {
        // The note is named after the file in the trash: "<time>-<n>-<name>" -> "<time>-<n>.json".
        val stem = t.trashPath.substringAfterLast('/').split('-', limit = 3).take(2).joinToString("-")
        for (ext in listOf("json", "pxn")) {
            val path = DrivePaths.join(trashFolder, "$stem.$ext")
            cache?.notes?.remove(path)
            try {
                drive.delete(path)
            } catch (_: DriveNotFound) {
            }
        }
    }

    private suspend fun deleteThumb(objectPath: String) {
        val thumb = PrivatePaths.thumbFor(objectPath) ?: return
        try {
            drive.delete(thumb)
        } catch (_: DriveNotFound) {
        }
    }

    companion object {
        const val TRASH_DAYS = 30
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }

    /** When each of the person's phones last saved something: deviceId to time. */
    suspend fun lastBackups(): Map<String, Long> =
        drive.list(manifests).filter { it.isFolder }.mapNotNull { device ->
            val latest = drive.list(DrivePaths.join(manifests, device.name)).mapNotNull { BackupEngine.manifestTime(it.name) }.maxOrNull()
            latest?.let { device.name to it }
        }.toMap()
}
