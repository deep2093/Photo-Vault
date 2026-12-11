package com.deepak.photovault.core.drive

/**
 * The PhotoVault folder on the family drive, as the rest of the app sees it. Every path is relative to that
 * folder ("system/household/v000001.json"), forward slashes, no leading slash. Implementations reject "..",
 * "." and empty segments, so nothing can reach outside the folder.
 *
 * Android: [com.deepak.photovault.core.smb] over SMB. Tests: [MemoryDrive].
 */
interface DriveFileSystem {
    /** Entries directly inside [path] ("" = the PhotoVault folder). Empty when the folder does not exist. */
    suspend fun list(path: String): List<DriveEntry>

    suspend fun exists(path: String): Boolean

    /** Creates [path] and any missing parents. Does nothing when it already exists. */
    suspend fun mkdirs(path: String)

    /**
     * Creates the one folder [path], or does nothing when it already exists. Throws [DriveNotFound] when the folder it goes
     * in isn't there: for a folder that mustn't bring its parents back (VER-001, a person's folder that was moved away).
     */
    suspend fun mkdir(path: String): Unit = throw UnsupportedOperationException("This drive can't make a single folder")

    /** Reads a small file (settings, requests). Throws [DriveNotFound] when it does not exist. */
    suspend fun read(path: String): ByteArray

    /**
     * Writes [bytes] to [path] only if nothing exists there yet, and atomically: readers either see the whole
     * file or none of it. Returns false when [path] already existed (someone else got there first).
     * This is what makes family changes safe when two phones change things at the same moment.
     */
    suspend fun createNew(path: String, bytes: ByteArray): Boolean

    /** Deletes a file. Does nothing when it is already gone. Never deletes folders. */
    suspend fun delete(path: String)

    /**
     * Removes a folder only when it is empty (10 Nov: a deleted backup left empty folders behind). Does nothing when
     * it is gone or still has something in it.
     */
    suspend fun deleteEmptyFolder(path: String) = Unit

    /**
     * Streams [source] into a new file at [path]. Fails (returns false) when anything already exists there.
     * Not atomic: only used for private temporary files, which are checked and then published with [rename].
     */
    suspend fun writeNew(path: String, source: ByteSource): Boolean

    /** Reads a file of any size from start to end, handing each chunk to [sink]. Throws [DriveNotFound]. */
    suspend fun readStream(path: String, sink: (ByteArray, Int) -> Unit)

    /**
     * Renames a file, never replacing: returns false when [to] already exists. This is how a verified backup is
     * published, so a different file on the drive can never be overwritten.
     */
    suspend fun rename(from: String, to: String): Boolean

    /**
     * Moves a folder and everything in it in one step, never replacing: returns false when [to] already exists. Throws
     * [DriveNotFound] when [from] is not a folder. A1 (11 Dec 2026): "Delete backup" moves a person's folder to Deleted
     * people this way, so it is never left half moved. A drive that can't move folders says so rather than copying.
     */
    suspend fun renameFolder(from: String, to: String): Boolean =
        throw UnsupportedOperationException("This drive can't move folders")

    /** Total size of all files under [path], 0 when it does not exist. */
    suspend fun folderSize(path: String): Long

    /** Space on the whole drive (shared by everyone and everything on it). */
    suspend fun space(): DriveSpace
}

/**
 * A file being read from the phone, chunk by chunk. [read] blocks (it is always called on a background thread)
 * and returns -1 at the end, like an input stream.
 */
interface ByteSource : AutoCloseable {
    fun read(buffer: ByteArray): Int
}

/** A [ByteSource] over bytes already in memory (tests, small files). */
class BytesSource(private val bytes: ByteArray) : ByteSource {
    private var position = 0

    override fun read(buffer: ByteArray): Int {
        if (position >= bytes.size) return -1
        val n = minOf(buffer.size, bytes.size - position)
        bytes.copyInto(buffer, 0, position, position + n)
        position += n
        return n
    }

    override fun close() = Unit
}

/**
 * One file or folder in a folder on the drive. [isLink]: it only points to a file or folder kept somewhere else, so
 * nothing that deletes or moves files goes into it.
 */
data class DriveEntry(val name: String, val isFolder: Boolean, val size: Long, val isLink: Boolean = false)

data class DriveSpace(val totalBytes: Long, val freeBytes: Long)

class DriveNotFound(path: String) : Exception("Not found: $path")

/** Path rules shared by every implementation. */
object DrivePaths {
    fun check(path: String): String {
        val p = path.replace('\\', '/').trim('/')
        require(p.split('/').none { it == "." || it == ".." } && !p.contains("//")) { "Invalid drive path" }
        return p
    }

    fun join(vararg parts: String): String = parts.map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/")

    fun parent(path: String): String = path.substringBeforeLast('/', "")
}
