package app.ft.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import app.ft.FTApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Date

/**
 * Manages automatic and manual JSON backups of car profiles and app preferences,
 * keeping a two-generation local rotation (`latest` / `previous`) plus optional SAF folder sync.
 */
object AutoBackup {
    const val DIR_NAME = "backups"
    const val LATEST_FILE = "ft-backup-latest.json"
    const val PREV_FILE = "ft-backup-previous.json"

    /** Events that can evaluate or initiate an automatic backup. */
    enum class Trigger {
        MANUAL,
        DRIVE_ENDED,
        APP_START
    }

    /** Parsed summary metadata for a saved backup file on disk. */
    data class BackupInfo(
        val file: File,
        val timestamp: Long,
        val carCount: Int,
        val sizeBytes: Long
    ) {
        /** Formats [timestamp] using the device locale's medium date and time formats. */
        fun formattedDate(context: Context): String {
            val df = android.text.format.DateFormat.getMediumDateFormat(context)
            val tf = android.text.format.DateFormat.getTimeFormat(context)
            val d = Date(timestamp)
            return "${df.format(d)} ${tf.format(d)}"
        }
    }

    /** Returns (and creates if needed) the directory used for local backup files. */
    fun backupDir(context: Context): File {
        val dir = context.getExternalFilesDir(DIR_NAME) ?: File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Returns the [File] handle for the most recent local backup. */
    fun latestFile(context: Context): File = File(backupDir(context), LATEST_FILE)

    /** Returns the [File] handle for the rotated second-most-recent local backup. */
    fun previousFile(context: Context): File = File(backupDir(context), PREV_FILE)

    /** Resolves a user-readable folder name for a Storage Access Framework [treeUri]. */
    fun getFolderDisplayName(context: Context, treeUri: Uri?): String {
        if (treeUri == null) return "Folder"
        val fallback = runCatching { treeUri.lastPathSegment.orEmpty() }.getOrNull().orEmpty()
        return runCatching {
            val resolver = context.contentResolver ?: return fallback.ifEmpty { "Folder" }
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return fallback.ifEmpty { "Folder" }
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) ?: return fallback.ifEmpty { "Folder" }
            resolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback.ifEmpty { "Folder" }
    }

    /**
     * Writes [json] to [LATEST_FILE] inside the user-chosen SAF directory [treeUri],
     * reusing and truncating any existing file with the same name.
     */
    fun syncToSafFolder(context: Context, treeUri: Uri, json: String): Boolean {
        return runCatching {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)

            // Look up an existing backup file in the folder to overwrite in place instead of creating duplicates.
            var targetUri: Uri? = null
            resolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (name == LATEST_FILE) {
                        val docId = cursor.getString(idCol)
                        targetUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        break
                    }
                }
            }

            if (targetUri == null) {
                targetUri = DocumentsContract.createDocument(resolver, parentUri, "application/json", LATEST_FILE)
            }

            if (targetUri != null) {
                // Use "wt" (write + truncate) so shorter backups never leave trailing bytes from prior writes.
                resolver.openOutputStream(targetUri, "wt")?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                DiagLog.i("Backup", "Synced auto-backup to chosen SAF folder | file=$LATEST_FILE uri=$treeUri")
                true
            } else {
                DiagLog.w("Backup", "Could not create backup file in SAF folder; SAF sync skipped | file=$LATEST_FILE uri=$treeUri")
                false
            }
        }.onFailure {
            val detail = it.message?.takeIf { m -> m.isNotBlank() }?.let { m -> " detail=$m" } ?: ""
            DiagLog.w("Backup", "Failed to sync auto-backup to SAF folder; local backup remains intact | uri=$treeUri error=${it.javaClass.simpleName}$detail")
        }.getOrDefault(false)
    }

    /** Reads summary metadata from [file], or returns `null` if missing, empty, or invalid JSON. */
    fun info(context: Context, file: File = latestFile(context)): BackupInfo? {
        if (!file.exists() || file.length() == 0L) return null
        return runCatching {
            val text = file.readText()
            val json = JSONObject(text)
            val ts = json.optLong("timestamp", file.lastModified())
            val cars = json.optJSONArray("profiles")?.length() ?: 1
            BackupInfo(file, ts, cars, file.length())
        }.getOrNull()
    }

    /**
     * Serializes all car profiles and preferences, atomically rotates `latest` -> `previous`
     * via a temporary file, updates `lastAutoBackupTime`, and optionally mirrors to SAF.
     */
    fun performBackup(
        context: Context,
        profiles: CarProfiles = FTApp.instance.cars,
        prefs: Prefs = FTApp.instance.prefs
    ): File? = synchronized(this) {
        val json = Backup.everythingAllCars(profiles, prefs)
        val dir = backupDir(context)
        val latest = File(dir, LATEST_FILE)
        val prev = File(dir, PREV_FILE)
        val tmp = File(dir, "ft-backup-tmp.json")

        return runCatching {
            // Write to a temp file first so a crash mid-write never corrupts the existing latest backup.
            FileOutputStream(tmp).use { it.write(json.toByteArray(Charsets.UTF_8)) }
            if (latest.exists()) {
                if (prev.exists()) prev.delete()
                latest.renameTo(prev)
            }
            if (tmp.renameTo(latest)) {
                prefs.lastAutoBackupTime = System.currentTimeMillis()
                DiagLog.i("Backup", "Saved local auto-backup | cars=${profiles.state.value.profiles.size} bytes=${latest.length()} path=${latest.absolutePath}")
                val folderUriStr = prefs.autoBackupFolderUri
                if (folderUriStr.isNotEmpty()) {
                    runCatching {
                        syncToSafFolder(context, Uri.parse(folderUriStr), json)
                    }
                }
                latest
            } else {
                DiagLog.w("Backup", "Could not replace local auto-backup file; backup aborted | tmp=${tmp.absolutePath} target=${latest.absolutePath}")
                null
            }
        }.onFailure {
            DiagLog.e("Backup", "Local auto-backup failed; previous backup left unchanged | path=${latest.absolutePath}", it)
        }.getOrNull()
    }

    /**
     * Evaluates whether [trigger] satisfies the user's configured backup schedule and, if so,
     * launches [performBackup] asynchronously on [Dispatchers.IO].
     */
    fun trigger(context: Context, trigger: Trigger) {
        val prefs = runCatching { FTApp.instance.prefs }.getOrNull() ?: return
        val interval = prefs.autoBackupInterval
        if (interval == Prefs.AUTO_BACKUP_OFF && trigger != Trigger.MANUAL) return

        val now = System.currentTimeMillis()
        val last = prefs.lastAutoBackupTime

        val shouldRun = when (trigger) {
            Trigger.MANUAL -> true
            Trigger.DRIVE_ENDED -> {
                when (interval) {
                    Prefs.AUTO_BACKUP_AFTER_DRIVE -> true
                    Prefs.AUTO_BACKUP_DAILY -> now - last >= 24 * 3600 * 1000L
                    Prefs.AUTO_BACKUP_WEEKLY -> now - last >= 7 * 24 * 3600 * 1000L
                    else -> false
                }
            }
            Trigger.APP_START -> {
                when (interval) {
                    Prefs.AUTO_BACKUP_DAILY -> now - last >= 24 * 3600 * 1000L
                    Prefs.AUTO_BACKUP_WEEKLY -> now - last >= 7 * 24 * 3600 * 1000L
                    else -> false
                }
            }
        }

        if (shouldRun) {
            val app = context.applicationContext as? FTApp ?: FTApp.instance
            app.scope.launch(Dispatchers.IO) {
                performBackup(app)
            }
        }
    }

    /** Restores preferences and car profiles from the latest local backup, returning restored count. */
    fun restoreLatest(
        context: Context,
        profiles: CarProfiles = FTApp.instance.cars,
        prefs: Prefs = FTApp.instance.prefs
    ): Int {
        val file = latestFile(context)
        if (!file.exists()) return 0
        val text = runCatching { file.readText() }.getOrNull() ?: return 0
        return Backup.restore(prefs, text, profiles = profiles)
    }
}
