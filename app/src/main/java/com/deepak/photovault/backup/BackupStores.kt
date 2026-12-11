package com.deepak.photovault.backup

import android.content.Context
import com.deepak.photovault.core.backup.BackupIndex
import com.deepak.photovault.core.backup.BackupRecord
import com.deepak.photovault.core.backup.BackupRun
import com.deepak.photovault.core.backup.BackupSettings
import com.deepak.photovault.core.backup.SavedLists
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

internal val backupJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** This phone's backup choices (not secret, so plain SharedPreferences). */
class BackupSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("backup", Context.MODE_PRIVATE)

    fun load(): BackupSettings = prefs.getString(KEY, null)
        ?.let { runCatching { backupJson.decodeFromString(BackupSettings.serializer(), it) }.getOrNull() }
        ?: BackupSettings()

    fun save(settings: BackupSettings) {
        prefs.edit().putString(KEY, backupJson.encodeToString(BackupSettings.serializer(), settings)).apply()
    }

    private companion object {
        const val KEY = "settings"
    }
}

/** The last backups, newest first, in the app's private storage. */
class BackupHistoryStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "backup/history.json")
    private val serializer = ListSerializer(BackupRun.serializer())

    @Synchronized
    fun load(): List<BackupRun> = runCatching { backupJson.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())

    @Synchronized
    fun add(run: BackupRun, keep: Int) {
        val all = (listOf(run) + load()).take(keep)
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "history.tmp")
        temp.writeText(backupJson.encodeToString(serializer, all))
        temp.renameTo(file)
    }
}

/**
 * This phone's copies of [userId]'s backup lists on the drive, so a backup only fetches the new ones. In the cache folder:
 * Android may clear that at any time, and then they are fetched again.
 */
class FileSavedLists internal constructor(private val root: File, private val userId: String) : SavedLists {
    constructor(context: Context, userId: String) : this(File(context.applicationContext.cacheDir, "backup-lists"), userId)

    /** Copies of someone else's lists, from before this person joined, are no use any more. */
    private val folder: File by lazy {
        root.listFiles()?.forEach { if (it.name != userId) it.deleteRecursively() }
        File(root, userId)
    }

    override suspend fun get(path: String, size: Long): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { copyOf(path).takeIf { it.length() == size }?.readBytes() }.getOrNull()
    }

    override suspend fun put(path: String, bytes: ByteArray) {
        withContext(Dispatchers.IO) {
            runCatching {
                folder.mkdirs()
                copyOf(path).writeBytes(bytes)
            }
        }
    }

    private fun copyOf(path: String) = File(folder, path.replace('/', '_'))
}

/**
 * What this phone knows is backed up: one JSON line per verified file, in the app's private storage. Before each
 * backup the engine compares it with the drive's manifests (VER-001), and rebuilds it from them if it is lost (app
 * data cleared).
 */
class FileBackupIndex internal constructor(private val file: File) : BackupIndex {
    /** One list per place backed up to: the family drive's is index.jsonl, each Google account has its own (13 Nov). */
    constructor(context: Context, name: String = "index.jsonl") : this(File(context.applicationContext.filesDir, "backup/$name"))

    private val lock = Mutex()

    /** Keys by the person whose folder they are in. Someone who left and came back has a new folder, so a new list. */
    private var cache: MutableMap<String, MutableSet<String>>? = null

    override suspend fun keys(userId: String): Set<String> = lock.withLock { loaded()[userId].orEmpty().toSet() }

    override suspend fun add(records: List<BackupRecord>) = lock.withLock {
        if (records.isEmpty()) return@withLock
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.appendText(records.joinToString("") { backupJson.encodeToString(BackupRecord.serializer(), it) + "\n" })
        }
        records.forEach { loaded().count(it) }
    }

    override suspend fun remove(keys: Set<String>) = lock.withLock {
        if (keys.isEmpty() || !file.exists()) return@withLock
        withContext(Dispatchers.IO) {
            val kept = file.readLines().filter { line ->
                val key = runCatching { backupJson.decodeFromString(BackupRecord.serializer(), line).key }.getOrNull()
                key != null && key !in keys
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(kept.joinToString("") { it + "\n" })
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
        loaded().values.forEach { it.removeAll(keys) }
    }

    private suspend fun loaded(): MutableMap<String, MutableSet<String>> {
        cache?.let { return it }
        val keys = HashMap<String, MutableSet<String>>()
        withContext(Dispatchers.IO) {
            if (file.exists()) {
                file.forEachLine { line ->
                    runCatching { backupJson.decodeFromString(BackupRecord.serializer(), line) }.getOrNull()?.let { keys.count(it) }
                }
            }
        }
        cache = keys
        return keys
    }

    private fun MutableMap<String, MutableSet<String>>.count(record: BackupRecord) {
        getOrPut(record.personId) { HashSet() } += record.key
    }
}
