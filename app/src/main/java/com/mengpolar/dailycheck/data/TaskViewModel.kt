package com.mengpolar.dailycheck.data

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val ZONE: ZoneId = ZoneId.systemDefault()

/** 首页轨道盘的渲染模型 */
data class OrbitTask(
    val id: Long,
    val name: String,
    val note: String,
    val intervalDays: Int,
    val anchorMin: Int,
    val cycleLabel: String,
    val state: PlanetState,
    /** 周期进度 0..1 */
    val frac: Float,
    /** 彗尾长度 0..1（打卡后随时间淡出） */
    val tail: Float,
    val hue: Int,
    /** 轨道序号 = 创建顺序（每个任务一条独立轨道，由内向外） */
    val ring: Int,
    val recordCount: Int,
    /** 当前周期窗口结束时刻（epoch ms），聚焦页倒计时用 */
    val periodEndMs: Long,
    /** 一次性任务的有效天数（0 = 非一次性） */
    val onceDays: Int,
    /** 当前处于周期的第 X 天（编辑表单回填用） */
    val cycleDayX: Int,
    val hasImage: Boolean,
    val imagePath: String?,
    /** 上一周期未扫描 → 聚焦页可回溯扫描（一次性任务恒为 false） */
    val retroAvailable: Boolean = false,
    /** 过期一次性任务化作暗星：无轨道，停靠在盘外空白区 */
    val darkStar: Boolean = false,
    /** 暗星序位（按 id 排序后的稳定下标，驱动停靠位与错位偏移） */
    val darkIndex: Int = 0,
    /** 暗星已过期天数（非暗星为 0） */
    val expiredDays: Int = 0,
    /** 已完成的一次性任务过期后安息于星海：固定位置、不随轨道转动 */
    val seaStar: Boolean = false,
    /** 星海序位（按 id 排序后的稳定下标，驱动安息位散布） */
    val seaIndex: Int = 0,
)

data class OrbitUiState(
    val today: LocalDate,
    val items: List<OrbitTask> = emptyList(),
)

/** 编辑表单回填用（详情页仅展示 records，不再复用） */
data class TaskUi(
    val id: Long,
    val name: String,
    val note: String,
    val intervalDays: Int,
    val anchorMin: Int,
    val hasImage: Boolean,
    val onceDays: Int = 0,
    val cycleDayX: Int = 1,
)

/** 历史页状态：仅打卡记录列表 */
data class DetailUiState(
    val records: List<CheckRecord>,
)

class TaskViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repo = TaskRepository.get(application)
    private val dataFlow = MutableStateFlow(repo.snapshot())
    private val refreshTick = MutableStateFlow(System.currentTimeMillis())
    private val detailTaskId = MutableStateFlow<Long?>(null)

    // 界面设置：主页行星下方任务名称的显示（持久化）
    private val prefs = application.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
    private val _showPlanetNames = MutableStateFlow(prefs.getBoolean("show_planet_names", true))
    val showPlanetNames: StateFlow<Boolean> = _showPlanetNames
    fun setShowPlanetNames(enabled: Boolean) {
        _showPlanetNames.value = enabled
        prefs.edit().putBoolean("show_planet_names", enabled).apply()
    }

    // ───────────────────────── 本地备份 / 导出导入 ─────────────────────────

    data class BackupUiState(
        val lastTimeMs: Long = 0L,
        val busy: Boolean = false,
        val message: String? = null,
    )

    private val _backupState = MutableStateFlow(BackupUiState())
    val backupState: StateFlow<BackupUiState> = _backupState

    init {
        _backupState.value = BackupUiState(lastTimeMs = BackupManager.lastBackupTimeMs(appContext))
    }

    private fun snapshotContent(): BackupManager.Snapshot {
        val (json, images) = repo.exportSnapshot()
        return BackupManager.Snapshot(json, images, repo.snapshot().tasks.size)
    }

    /** 每天首次打开 app 时触发（内部判断当日是否已备份 / 数据是否为空） */
    fun maybeDailyBackup() {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) { snapshotContent() }
            BackupManager.maybeDailyBackup(appContext, snap)
            _backupState.value = _backupState.value.copy(
                lastTimeMs = BackupManager.lastBackupTimeMs(appContext),
            )
        }
    }

    /** 立即备份（设置页手动触发） */
    fun backupNow() {
        if (_backupState.value.busy) return
        _backupState.value = _backupState.value.copy(busy = true, message = null)
        viewModelScope.launch {
            val msg = runCatching {
                val snap = withContext(Dispatchers.IO) { snapshotContent() }
                BackupManager.backupNow(appContext, snap)
                "备份成功 · ${snap.taskCount} 个任务"
            }.getOrElse { "备份失败：${it.message ?: "存储异常"}" }
            _backupState.value = _backupState.value.copy(
                busy = false,
                message = msg,
                lastTimeMs = BackupManager.lastBackupTimeMs(appContext),
            )
        }
    }

    /** 设置 SAF 备份目录（API 26–28 才需要） */
    fun setBackupTreeUri(uri: Uri) {
        BackupManager.setBackupTreeUri(appContext, uri)
        _backupState.value = _backupState.value.copy(message = "备份目录已设置")
    }

    /** 检测最新备份（应用内数据为空时的启动提示用） */
    fun detectBackupUri(): Uri? = BackupManager.detectBackup(appContext)

    /** 从备份 zip 整体恢复（替换当前数据），结果经 onDone 回调 */
    fun restoreFrom(uri: Uri, onDone: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val snap = BackupManager.readBackup(appContext, uri)
                        ?: throw RuntimeException("无法读取备份文件")
                    repo.restoreSnapshot(snap.json, snap.images)
                    true
                }.getOrDefault(false)
            }
            refresh()
            val n = repo.snapshot().tasks.size
            onDone(ok, if (ok) "已恢复 $n 个任务" else "恢复失败：备份无法解析")
        }
    }

    /** 导出全量 zip 到用户所选位置（SAF） */
    fun exportTo(uri: Uri, onDone: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val snap = snapshotContent()
                    appContext.contentResolver.openOutputStream(uri)?.use { it.write(BackupManager.buildZip(snap)) }
                        ?: throw RuntimeException("无法写入所选位置")
                    "导出成功 · ${snap.taskCount} 个任务"
                }.getOrElse { "导出失败：${it.message ?: "存储异常"}" }
            }
            onDone(msg.startsWith("导出成功"), msg)
        }
    }

    /** 从用户所选 zip 导入（整体替换当前数据） */
    fun importFrom(uri: Uri, onDone: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val snap = BackupManager.readBackup(appContext, uri)
                        ?: throw RuntimeException("无法读取所选文件（需为本应用导出的 zip）")
                    repo.restoreSnapshot(snap.json, snap.images)
                    true
                }.getOrDefault(false)
            }
            refresh()
            val n = repo.snapshot().tasks.size
            onDone(ok, if (ok) "导入成功 · $n 个任务" else "导入失败：文件无法解析")
        }
    }

    /** 新建流程暂存的行星图（放在 VM 中以在屏幕旋转后保留，变更可观察） */
    private val _pendingImage = MutableStateFlow<Bitmap?>(null)

    /** 可观察读取：Composable 用 collectAsState 订阅 */
    val pendingImageState: StateFlow<Bitmap?> = _pendingImage
    var pendingImage: Bitmap?
        get() = _pendingImage.value
        set(value) { _pendingImage.value = value }

    init {
        // 定期刷新：跨周期边界时自动更新行星状态
        viewModelScope.launch {
            while (true) {
                delay(30_000)
                refreshTick.value = System.currentTimeMillis()
            }
        }
    }

    private fun lastCheckMs(d: AppData, taskId: Long?): Long? =
        taskId?.let { id -> d.records.filter { it.taskId == id }.maxOfOrNull { it.createdAtEpochMs } }

    private fun hueOf(name: String): Int {
        val palette = listOf(42, 205, 160, 268, 8, 330, 190, 95, 65, 285)
        return palette[(name.hashCode().let { if (it < 0) it * -1 else it }) % palette.size]
    }

    private fun computeOrbit(d: AppData, nowMs: Long): OrbitUiState {
        val today = Instant.ofEpochMilli(nowMs).atZone(ZONE).toLocalDate()
        val todayEpochDay = today.toEpochDay()
        // 先构建全部任务，再分配序位：普通行星按序占轨道环；过期一次性任务化作暗星（不占环）
        val built = d.tasks.map { task ->
            val lastMs = lastCheckMs(d, task.id)
            val state = task.planetState(nowMs, lastMs)
            val done = state == PlanetState.DONE
            val window = task.periodWindow(nowMs)
            val records = d.records.filter { it.taskId == task.id }
            // 一次性任务过期：已扫描 → 安息于星海（固定位置）；从未扫描 → 暗星（盘外停靠）
            val sea = task.intervalDays <= 0 && done && window.endMs < nowMs
            val dark = task.intervalDays <= 0 && !done && window.endMs < nowMs
            val tail = if (!dark && !sea && done && lastMs != null) {
                (1f - ((nowMs - lastMs).toFloat() / window.durMs).coerceIn(0f, 1f)) * 0.3f + 0.05f
            } else 0f
            val cycleDayX = if (task.intervalDays <= 0) 0
            else (((todayEpochDay - task.createdEpochDay).coerceAtLeast(0) % task.intervalDays.coerceAtLeast(1)) + 1).toInt()
            val prevWin = task.previousPeriodWindow(nowMs)
            val retroAvailable = prevWin != null && !records.anyInWindow(prevWin)
            OrbitTask(
                id = task.id,
                name = task.name,
                note = task.note,
                intervalDays = task.intervalDays,
                anchorMin = task.anchorMin,
                cycleLabel = task.cycleLabel(),
                state = state,
                frac = task.periodFraction(nowMs),
                tail = tail,
                hue = hueOf(task.name),
                ring = 0,
                recordCount = records.size,
                periodEndMs = window.endMs,
                onceDays = task.onceDays,
                cycleDayX = cycleDayX,
                hasImage = task.imagePath != null,
                imagePath = task.imagePath,
                retroAvailable = retroAvailable,
                darkStar = dark,
                expiredDays = if (dark) (((nowMs - window.endMs) / 86_400_000L) + 1).toInt() else 0,
                seaStar = sea,
            )
        }
        var ring = 0
        var darkIdx = 0
        var seaIdx = 0
        val items = built.map { t ->
            when {
                t.darkStar -> t.copy(darkIndex = darkIdx++)
                t.seaStar -> t.copy(seaIndex = seaIdx++)
                else -> t.copy(ring = ring++)
            }
        }
        return OrbitUiState(today = today, items = items)
    }

    val orbitState: StateFlow<OrbitUiState> =
        combine(dataFlow, refreshTick) { d, now -> computeOrbit(d, now) }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                computeOrbit(repo.snapshot(), System.currentTimeMillis()),
            )

    /** 历史页状态：detailTaskId 为 null 时保持 null（不弹出历史面板） */
    val detailState: StateFlow<DetailUiState?> =
        combine(dataFlow, detailTaskId) { d, id ->
            if (id == null) return@combine null
            DetailUiState(
                records = d.records.filter { it.taskId == id }.sortedByDescending { it.createdAtEpochMs },
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun openDetail(id: Long?) {
        detailTaskId.value = id
    }

    private fun refresh() {
        dataFlow.value = repo.snapshot()
        refreshTick.value = System.currentTimeMillis()
    }

    fun addTask(
        name: String, note: String,
        intervalDays: Int, anchorMin: Int, image: Bitmap?,
        cycleDayX: Int = 1, onceDays: Int = 0,
    ) {
        repo.addTask(name, note, intervalDays, anchorMin, image, cycleDayX, onceDays)
        refresh()
    }

    fun editTask(
        id: Long, name: String, note: String,
        intervalDays: Int, anchorMin: Int,
        cycleDayX: Int = 1, onceDays: Int = 0,
    ) {
        val existing = dataFlow.value.tasks.firstOrNull { it.id == id } ?: return
        val today = LocalDate.now().toEpochDay()
        val once = intervalDays <= 0
        val interval = if (once) 0 else intervalDays.coerceIn(1, 9999)
        val x = if (once) 0 else cycleDayX.coerceIn(1, interval)
        repo.updateTask(
            existing.copy(
                name = name.trim(),
                note = note.trim(),
                intervalDays = interval,
                anchorMin = anchorMin.coerceIn(0, 1439),
                // 同新建：今天已是周期第 X 天 → 周期始于 X-1 天前
                createdEpochDay = if (once) today else today - (x - 1),
                onceDays = if (once) onceDays.coerceIn(0, 36500) else 0,
            )
        )
        refresh()
    }

    /** 行星列表拖动排序：新顺序持久化，轨道环序随之重排 */
    fun reorderTasks(orderedIds: List<Long>) {
        repo.reorderTasks(orderedIds)
        refresh()
    }

    fun setPlanetImage(id: Long, image: Bitmap?) {
        repo.setPlanetImage(id, image)
        refresh()
    }

    fun deleteTask(id: Long) {
        repo.deleteTask(id)
        refresh()
        if (detailTaskId.value == id) openDetail(null)
    }

    fun checkIn(taskId: Long): CheckRecord {
        val record = repo.checkIn(taskId, LocalDate.now())
        refresh()
        return record
    }

    /** 回溯扫描：为上一周期补录（一次性任务无上一周期，调用方保证不触发） */
    fun retroScan(taskId: Long) {
        val task = dataFlow.value.tasks.firstOrNull { it.id == taskId } ?: return
        val window = task.previousPeriodWindow(System.currentTimeMillis()) ?: return
        repo.retroCheckIn(taskId, window)
        refresh()
    }

    /** 重构暗星：恢复为正常有轨行星（窗口从今天重新起算） */
    fun reconstruct(taskId: Long) {
        repo.reviveTask(taskId)
        refresh()
    }

    fun undoCheck(recordId: Long) {
        repo.undoCheck(recordId)
        refresh()
    }

    /** 删除一条打卡记录（同撤销逻辑：移除记录并回退任务最近打卡日） */
    fun deleteRecord(recordId: Long) {
        repo.undoCheck(recordId)
        refresh()
    }
}
