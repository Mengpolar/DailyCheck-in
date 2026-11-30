@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.mengpolar.dailycheck

import android.graphics.BitmapFactory
import android.widget.Toast
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mengpolar.dailycheck.data.CheckRecord
import com.mengpolar.dailycheck.data.TaskUi
import com.mengpolar.dailycheck.data.TaskViewModel
import com.mengpolar.dailycheck.ui.CropScreen
import com.mengpolar.dailycheck.ui.GalleryPickerDialog
import com.mengpolar.dailycheck.ui.OrbitScreen
import com.mengpolar.dailycheck.ui.SettingsScreen
import com.mengpolar.dailycheck.ui.TaskDetailScreen
import com.mengpolar.dailycheck.ui.TaskEditSheet
import com.mengpolar.dailycheck.ui.TermBlue
import com.mengpolar.dailycheck.ui.TermBlueDim
import com.mengpolar.dailycheck.ui.TermInk
import com.mengpolar.dailycheck.ui.UpdateDialogs
import com.mengpolar.dailycheck.ui.theme.DailyCheckTheme
import com.mengpolar.dailycheck.update.UpdateViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            // 星空语言：全局锁定深色
            DailyCheckTheme(darkTheme = true) {
                App()
            }
        }
    }
}

@Composable
private fun App() {
    val taskVm: TaskViewModel = viewModel()
    val updateVm: UpdateViewModel = viewModel()

    val orbitState by taskVm.orbitState.collectAsState()
    val detailState by taskVm.detailState.collectAsState()
    val showPlanetNames by taskVm.showPlanetNames.collectAsState()

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showEditSheet by rememberSaveable { mutableStateOf(false) }
    var editTaskId by rememberSaveable { mutableStateOf<Long?>(null) }
    // 新建流程暂存的行星图（存于 VM，屏幕旋转后不丢失）
    val pendingImage by taskVm.pendingImageState.collectAsState()
    var cropUri by remember { mutableStateOf<Uri?>(null) }
    var showGallery by remember { mutableStateOf(false) }

    val pickImage: () -> Unit = { showGallery = true }

    // 启动时静默检查更新
    LaunchedEffect(Unit) { updateVm.autoCheckOnLaunch() }

    // 每天首次打开触发本地备份（当天已备份或无数据则自动跳过）
    LaunchedEffect(Unit) { taskVm.maybeDailyBackup() }

    // 空数据 + 检测到本地备份 → 一键恢复提示（卸载重装 / 清存储后的自动恢复）
    var restoreOffer by remember { mutableStateOf<Uri?>(null) }
    var restoreChecked by remember { mutableStateOf(false) }
    LaunchedEffect(orbitState.items.isEmpty()) {
        if (!restoreChecked && orbitState.items.isEmpty()) {
            restoreChecked = true
            restoreOffer = taskVm.detectBackupUri()
        }
    }

    BackHandler(enabled = cropUri != null) { cropUri = null }
    BackHandler(enabled = showSettings) { showSettings = false }
    BackHandler(enabled = !showSettings && detailState != null) { taskVm.openDetail(null) }

    val openEdit: (Long?) -> Unit = { id ->
        editTaskId = id
        showEditSheet = true
    }
    val checkIn: (Long) -> CheckRecord = { taskVm.checkIn(it) }

    // 星空页常驻；设置 / 任务详情 以底部弹窗呈现
    OrbitScreen(
        state = orbitState,
        showPlanetNames = showPlanetNames,
        onAdd = { openEdit(null) },
        onOpenSettings = { showSettings = true },
        onOpenRecords = { taskVm.openDetail(it) },
        onCheck = checkIn,
        onRetroScan = { taskVm.retroScan(it) },
        onEdit = { id -> openEdit(id) },
        onDeleteTask = { taskVm.deleteTask(it) },
        onReconstruct = { taskVm.reconstruct(it) },
        onReorderTasks = { taskVm.reorderTasks(it) },
    )

    // 一键恢复提示：应用内无数据但存在本地备份（卸载重装 / 清存储后首次启动）
    restoreOffer?.let { offerUri ->
        val toastCtx = LocalContext.current
        AlertDialog(
            onDismissRequest = { restoreOffer = null },
            containerColor = Color(0xFF161A1E),
            titleContentColor = TermInk,
            textContentColor = TermBlueDim,
            title = {
                Text(
                    "检测到本地备份",
                    fontFamily = FontFamily.Monospace,
                )
            },
            text = {
                Text(
                    "当前星图为空，但在公共备份目录中发现了之前的数据。\n是否立即恢复？（备份不会随卸载或清除数据消失）",
                    fontFamily = FontFamily.Monospace,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    restoreOffer = null
                    taskVm.restoreFrom(offerUri) { _, msg ->
                        Toast.makeText(toastCtx, msg, Toast.LENGTH_LONG).show()
                    }
                }) {
                    Text("[ 恢复数据 ]", color = TermBlue, fontFamily = FontFamily.Monospace)
                }
            },
            dismissButton = {
                TextButton(onClick = { restoreOffer = null }) {
                    Text("本次忽略", color = TermBlueDim, fontFamily = FontFamily.Monospace)
                }
            },
        )
    }

    if (showSettings) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            sheetState = sheetState,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            dragHandle = null,
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        ) {
            SettingsScreen(
                vm = updateVm,
                taskVm = taskVm,
                onBack = { showSettings = false },
            )
        }
    }

    detailState?.let { ds ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { taskVm.openDetail(null) },
            sheetState = sheetState,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            dragHandle = null,
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        ) {
            TaskDetailScreen(
                state = ds,
                onDeleteRecord = { taskVm.deleteRecord(it.id) },
            )
        }
    }

    val context = LocalContext.current
    val imageKey = orbitState.items.joinToString("|") { it.imagePath ?: "-" }
    val existingPreview = remember(imageKey, editTaskId) {
        val path = orbitState.items.firstOrNull { it.id == editTaskId }?.imagePath
        path?.let { p ->
            val f = java.io.File(context.filesDir, p)
            if (f.exists()) {
                runCatching {
                    BitmapFactory.decodeFile(
                        f.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = 4 },
                    )?.asImageBitmap()
                }.getOrNull()
            } else {
                null
            }
        }
    }

    if (showEditSheet) {
        val initial = editTaskId?.let { id ->
            orbitState.items.firstOrNull { it.id == id }?.let { o ->
                TaskUi(
                    id = o.id,
                    name = o.name,
                    note = o.note,
                    intervalDays = o.intervalDays,
                    anchorMin = o.anchorMin,
                    hasImage = o.hasImage,
                    onceDays = o.onceDays,
                    cycleDayX = o.cycleDayX,
                )
            }
        }
        TaskEditSheet(
            initial = initial,
            pendingImage = pendingImage,
            imageSet = initial?.hasImage == true,
            existingPreview = existingPreview,
            onPickImage = pickImage,
            onRemoveImage = {
                val id = editTaskId
                if (id != null) taskVm.setPlanetImage(id, null) else taskVm.pendingImage = null
            },
            onDismiss = { showEditSheet = false },
            onSave = { id, name, note, intervalDays, anchorMin, image, cycleDayX, onceDays ->
                if (id == null) {
                    taskVm.addTask(name, note, intervalDays, anchorMin, image, cycleDayX, onceDays)
                } else {
                    taskVm.editTask(id, name, note, intervalDays, anchorMin, cycleDayX, onceDays)
                }
                taskVm.pendingImage = null
                showEditSheet = false
            },
        )
    }

    if (showGallery) {
        GalleryPickerDialog(
            onPick = { uri ->
                showGallery = false
                cropUri = uri
            },
            onDismiss = { showGallery = false },
        )
    }

    cropUri?.let { uri ->
        // 全屏 Dialog：盖在底部信息面板之上，选图后无需先关闭面板
        Dialog(
            onDismissRequest = { cropUri = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            CropScreen(
                uri = uri,
                onConfirm = { bmp ->
                    val id = editTaskId
                    if (id != null) taskVm.setPlanetImage(id, bmp) else taskVm.pendingImage = bmp
                    cropUri = null
                },
                onCancel = { cropUri = null },
            )
        }
    }

    UpdateDialogs(updateVm)
}
