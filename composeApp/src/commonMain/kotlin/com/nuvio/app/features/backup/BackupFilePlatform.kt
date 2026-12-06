package com.nuvio.app.features.backup

data class LocalBackupFileEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)

sealed interface BackupFileResult {
    data class Success(val displayPath: String, val content: String = "") : BackupFileResult
    data object Cancelled : BackupFileResult
    data class Error(val message: String) : BackupFileResult
}

internal expect object BackupFilePlatform {
    val supportsSystemFilePicker: Boolean
    fun localBackupDirectoryPath(): String
    suspend fun listLocalBackups(): List<LocalBackupFileEntry>
    suspend fun exportToLocalFolder(suggestedFileName: String, content: String): BackupFileResult
    suspend fun readLocalBackup(path: String): BackupFileResult
    suspend fun exportWithFilePicker(suggestedFileName: String, content: String): BackupFileResult
    suspend fun importWithFilePicker(): BackupFileResult
}
