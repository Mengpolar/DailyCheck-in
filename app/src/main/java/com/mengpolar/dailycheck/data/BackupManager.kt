package com.mengpolar.dailycheck.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 本地备份：每日首次打开自动备份到公共 Downloads（卸载 / 清除存储不随应用消失），只保留最新一份。
 * 备份内容为 zip 全量快照（dailycheck_data.json + planets 图片）。
 * 存储路径：API 29+ 用 MediaStore（无需任何权限）；API 26–28 用 SAF 目录持久授权。
 */
object BackupManager {

    const val BACKUP_NAME = "DailyCheck-in-backup.zip"
    const val DATA_ENTRY = "dailycheck_data.json"
    private const val DIR_SUB = "DailyCheck-in"
    private const val PREFS = "backup_prefs"
    private const val KEY_LAST_TIME = "last_backup_time"
    private const val KEY_LAST_DAY = "last_backup_day"
    private const val KEY_TREE_URI = "tree_uri"
    private const val REL_PATH = "Download/$DIR_SUB/"

    /** 全量快照内容（由 TaskRepository.exportSnapshot 构建） */
    data class Snapshot(
        val json: String,
        val images: Map<String, ByteArray>,
        val taskCount: Int,
    )

    fun lastBackupTimeMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_TIME, 0L)

    fun setBackupTreeUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TREE_URI, uri.toString()).apply()
    }

    /** 是否使用 SAF 目录方案（API 26–28） */
    fun needsTreeUri(): Boolean = Build.VERSION.SDK_INT < 29

    /**
     * 每天首次打开触发：当日已备份过或数据为空则跳过。
     * 成功后记录 last_backup_time（设置页展示）。
     */
    suspend fun maybeDailyBackup(context: Context, snapshot: Snapshot) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now().toEpochDay()
        if (prefs.getLong(KEY_LAST_DAY, 0L) == today) return@withContext
        if (snapshot.taskCount == 0) return@withContext
        val ok = runCatching { writeBackup(context, snapshot) }.isSuccess
        if (ok) {
            prefs.edit()
                .putLong(KEY_LAST_DAY, today)
                .putLong(KEY_LAST_TIME, System.currentTimeMillis())
                .apply()
        }
    }

    /** 立即备份（设置页手动触发） */
    suspend fun backupNow(context: Context, snapshot: Snapshot) = withContext(Dispatchers.IO) {
        writeBackup(context, snapshot)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_DAY, LocalDate.now().toEpochDay())
            .putLong(KEY_LAST_TIME, System.currentTimeMillis())
            .apply()
        Unit
    }

    /** 检测最新备份（应用内数据为空时的恢复提示用）；无备份返回 null */
    fun detectBackup(context: Context): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            queryBackupUris(context).firstOrNull()
        } else {
            val tree = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_TREE_URI, null) ?: return@runCatching null
            DocumentFile.fromTreeUri(context, Uri.parse(tree))?.findFile(BACKUP_NAME)?.uri
        }
    }.getOrNull()

    /** 读取备份 zip → 快照（解析失败返回 null） */
    fun readBackup(context: Context, uri: Uri): Snapshot? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            var json: String? = null
            val images = mutableMapOf<String, ByteArray>()
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    when {
                        entry.name == DATA_ENTRY -> json = zis.readBytes().decodeToString()
                        entry.name.startsWith("planets/") && entry.name.length > "planets/".length ->
                            images[entry.name] = zis.readBytes()
                    }
                    zis.closeEntry()
                }
            }
            json?.let { Snapshot(it, images, taskCount = -1) }
        }
    }.getOrNull()

    /** 构建备份 zip 字节（快照 → zip） */
    fun buildZip(snapshot: Snapshot): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(DATA_ENTRY))
            zos.write(snapshot.json.encodeToByteArray())
            zos.closeEntry()
            snapshot.images.forEach { (path, bytes) ->
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    // ───────────────────────── 存储实现 ─────────────────────────

    private suspend fun writeBackup(context: Context, snapshot: Snapshot) = withContext(Dispatchers.IO) {
        val bytes = buildZip(snapshot)
        if (Build.VERSION.SDK_INT >= 29) {
            // 只保留最新：先清掉自己的同名旧条目，再写入新文件
            deleteMediaStoreCopies(context)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("无法创建备份文件")
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw RuntimeException("无法写入备份")
        } else {
            val tree = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_TREE_URI, null) ?: throw RuntimeException("尚未选择备份目录")
            val dir = DocumentFile.fromTreeUri(context, Uri.parse(tree))
                ?: throw RuntimeException("备份目录不可用")
            // 只保留最新：清空目录下全部旧条目（含 SAF 自动改名的 "(1)" 变体）再写入
            dir.listFiles().forEach { runCatching { it.delete() } }
            val newFile = dir.createFile("application/zip", BACKUP_NAME)
                ?: throw RuntimeException("无法创建备份文件")
            context.contentResolver.openOutputStream(newFile.uri)?.use { it.write(bytes) }
                ?: throw RuntimeException("无法写入备份")
        }
    }

    /** Downloads/DailyCheck-in/ 下本应用创建的备份条目（该目录专用，按目录整体查询） */
    private fun queryBackupUris(context: Context): List<Uri> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val resolver = context.contentResolver
        // 只按目录匹配：覆盖同名精确条目及被系统自动改名的 "(1)" 变体，
        // 避免删除失效后每次写入都新增一个文件造成堆积
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val uris = mutableListOf<Uri>()
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            selection, arrayOf(REL_PATH), "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            while (c.moveToNext()) {
                uris.add(
                    android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(idCol)),
                )
            }
        }
        return uris
    }

    private fun deleteMediaStoreCopies(context: Context) {
        queryBackupUris(context).forEach { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }
}
