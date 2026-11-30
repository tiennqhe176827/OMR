package com.example.orm

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
fun AnswerManagementScreen(vm: ScannerViewModel, onImport: () -> Unit) {
    val context = vm.answerContextOrNull()
    var expandedOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var newCode by rememberSaveable { mutableStateOf("") }
    var showFeedback by rememberSaveable { mutableStateOf(false) }
    var keyToDelete by remember(context) { mutableStateOf<JSONObject?>(null) }
    val contextExpanded = expandedOverride ?: (context == null)
    val canEdit = vm.ready && !vm.busy && context != null
    val keys = vm.answerKeyOptions
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(context) {
        showFeedback = false
        vm.loadAnswerKeys()
    }

    fun runAnswerAction(action: () -> Unit) {
        vm.message = ""
        showFeedback = true
        action()
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
            val fontScale = LocalDensity.current.fontScale
            val columns = when {
                maxWidth >= 600.dp && fontScale < 1.3f -> 3
                maxWidth >= 320.dp && fontScale < 1.45f -> 2
                else -> 1
            }
            val groupClassWithYear = maxWidth >= 352.dp && fontScale <= 1.15f
            val rows = remember(keys, columns) { keys.chunked(columns) }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("exam") {
                    AnswerExamSelector(vm, context, contextExpanded, groupClassWithYear) {
                        expandedOverride = !contextExpanded
                    }
                }
                item("tabs") {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = tab == 0,
                            onClick = { tab = 0 },
                            shape = SegmentedButtonDefaults.itemShape(0, 3),
                        ) { Text("Mã đề") }
                        SegmentedButton(
                            selected = tab == 1,
                            onClick = { tab = 1 },
                            shape = SegmentedButtonDefaults.itemShape(1, 3),
                        ) { Text("Tạo / Nhập") }
                        SegmentedButton(
                            selected = tab == 2,
                            onClick = { tab = 2 },
                            shape = SegmentedButtonDefaults.itemShape(2, 3),
                        ) { Text("Khối / Lớp") }
                    }
                }
                if (showFeedback && vm.message.isNotBlank()) {
                    item("feedback") {
                        Surface(color = colors.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                            Text(vm.message, modifier = Modifier.fillMaxWidth().padding(12.dp),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (tab == 2) {
                    item("academic-folders") { AcademicFoldersPanel(vm) { runAnswerAction(it) } }
                } else if (tab == 1) {
                    item("new-key") {
                        NewAnswerKeyForm(
                            code = newCode,
                            onCodeChange = { newCode = it.filter(Char::isDigit).take(16) },
                            enabled = canEdit,
                            onCreate = { runAnswerAction { vm.code = newCode; vm.editKey(false) } },
                            onImport = { runAnswerAction(onImport) },
                        )
                    }
                } else {
                    item("key-list-header") {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (context == null || vm.answerKeysLoading || vm.answerKeyListError != null) "Mã đề"
                                else "${keys.size} mã đề",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            TextButton(
                                onClick = { showFeedback = false; vm.loadAnswerKeys() },
                                enabled = context != null && !vm.busy && !vm.answerKeysLoading,
                            ) { Text("Làm mới") }
                        }
                    }
                    when {
                        context == null -> item("missing-context") {
                            AnswerListNotice("Chọn lớp, môn và bài kiểm tra để xem mã đề.")
                        }
                        vm.answerKeysLoading -> item("loading") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text("Đang tải mã đề…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                        vm.answerKeyListError != null -> item("load-error") {
                            AnswerListNotice(vm.answerKeyListError.orEmpty())
                        }
                        keys.isEmpty() -> item("empty") {
                            AnswerListNotice("Bài thi này chưa có mã đề.") {
                                TextButton(onClick = { tab = 1 }) { Text("Tạo mã đề") }
                            }
                        }
                        else -> items(rows, key = { it.first().optString("_document_id") }) { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { key ->
                                    val documentId = key.optString("_document_id")
                                    Column(Modifier.weight(1f)) {
                                        AnswerKeyTile(key, documentId == vm.selectedAnswerKeyId, canEdit, Modifier.fillMaxWidth()) {
                                            runAnswerAction {
                                                vm.selectAnswerKey(documentId)
                                                vm.loadSelectedAnswerKey()
                                            }
                                        }
                                        TextButton(onClick = { keyToDelete = key }, enabled = canEdit,
                                            modifier = Modifier.align(Alignment.End)) {
                                            Text("Xóa", color = if (canEdit) colors.error else colors.onSurfaceVariant)
                                        }
                                    }
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
    keyToDelete?.let { item ->
        val code = item.optString("code")
        AlertDialog(onDismissRequest = { keyToDelete = null }, title = { Text("Xóa mã đề $code?") },
            text = { Text("Đáp án này sẽ bị xóa khỏi bài kiểm tra.") },
            confirmButton = { TextButton(onClick = {
                keyToDelete = null
                runAnswerAction { vm.deleteAnswerKey(item) }
            }) { Text("Xóa", color = colors.error) } },
            dismissButton = { TextButton(onClick = { keyToDelete = null }) { Text("Hủy") } })
    }
}

@Composable
private fun AcademicFoldersPanel(vm: ScannerViewModel, onAction: (() -> Unit) -> Unit) {
    var kind by remember { mutableStateOf(FolderKind.GRADE) }
    var editing by remember { mutableStateOf<RemoteOption?>(null) }
    var name by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<RemoteOption?>(null) }
    val options = if (kind == FolderKind.GRADE) vm.gradeOptions else vm.classOptions
    val canManage = !vm.busy && vm.canManageFolder(kind)
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface, shape = MaterialTheme.shapes.large, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = kind == FolderKind.GRADE, onClick = { kind = FolderKind.GRADE; name = null }, label = { Text("Khối") })
                FilterChip(selected = kind == FolderKind.CLASS, onClick = { kind = FolderKind.CLASS; name = null }, label = { Text("Lớp") })
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { editing = null; name = "" }, enabled = canManage) { Text("Thêm ${kind.label}") }
            }
            val scope = if (kind == FolderKind.GRADE) vm.academicYear else vm.gradeName
            if (scope.isNotBlank()) Text(scope, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            if (options.isEmpty()) {
                Text(if (vm.canManageFolder(kind)) "Chưa có ${kind.label}." else "Chọn năm học và khối ở phần Bài kiểm tra.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            options.forEach { item ->
                HorizontalDivider(color = colors.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { editing = item; name = item.name }, enabled = canManage) { Text("Sửa") }
                    TextButton(onClick = { deleting = item }, enabled = canManage) {
                        Text("Xóa", color = if (canManage) colors.error else colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
    name?.let { value ->
        AlertDialog(onDismissRequest = { name = null }, title = { Text(if (editing == null) "Thêm ${kind.label}" else "Sửa tên ${kind.label}") },
            text = { OutlinedTextField(value, { name = it }, label = { Text("Tên ${kind.label}") }, singleLine = true) },
            confirmButton = { TextButton(onClick = {
                val current = editing
                name = null
                onAction { vm.updateFolder(kind, current, value) }
            }, enabled = value.isNotBlank()) { Text("Lưu") } },
            dismissButton = { TextButton(onClick = { name = null }) { Text("Hủy") } })
    }
    deleting?.let { item ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Xóa ${item.name}?") },
            text = { Text("Thư mục cùng dữ liệu bên trong sẽ được ẩn khỏi danh sách.") },
            confirmButton = { TextButton(onClick = {
                deleting = null
                onAction { vm.updateFolder(kind, item, null) }
            }) { Text("Xóa", color = colors.error) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Hủy") } })
    }
}

@Composable
private fun AnswerExamSelector(vm: ScannerViewModel, context: AnswerContext?, expanded: Boolean,
                               groupClassWithYear: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.primaryContainer, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Bài kiểm tra", style = MaterialTheme.typography.labelMedium, color = colors.onPrimaryContainer)
                    Text(context?.examName?.ifBlank { null } ?: "Chưa chọn bài kiểm tra",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (context != null) {
                        Text(listOf(context.className, context.subject, context.yearName).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = colors.onPrimaryContainer,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (context.subject == "Tin học" && vm.track.isNotBlank()) {
                            Text(vm.track, style = MaterialTheme.typography.bodySmall, color = colors.onPrimaryContainer,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                FilledTonalButton(onClick = onToggle, enabled = !vm.busy,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                    Text(if (expanded) "Thu gọn" else "Đổi")
                }
            }
            if (expanded) {
                HorizontalDivider(color = colors.onPrimaryContainer.copy(alpha = .16f))
                ExamContextFields(vm, groupClassWithYear)
            }
        }
    }
}

@Composable
private fun AnswerKeyTile(key: JSONObject, selected: Boolean, enabled: Boolean,
                          modifier: Modifier = Modifier, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val track = key.optString("track").takeIf { key.optString("subject") == "Tin học" }.orEmpty()
    Surface(
        modifier = modifier.heightIn(min = 76.dp),
        onClick = onOpen,
        enabled = enabled,
        shape = MaterialTheme.shapes.large,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(key.optString("code"), style = MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                    color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (track.isNotBlank()) {
                    Text(track, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Text("›", modifier = Modifier.clearAndSetSemantics {}, color = colors.primary,
                style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun AnswerListNotice(message: String, action: (@Composable () -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            action?.invoke()
        }
    }
}

@Composable
private fun NewAnswerKeyForm(code: String, onCodeChange: (String) -> Unit, enabled: Boolean,
                             onCreate: () -> Unit, onImport: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(code, onCodeChange, modifier = Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text("Mã đề mới") }, placeholder = { Text("0123") }, singleLine = true,
                supportingText = { Text("Giữ nguyên số 0 ở đầu mã đề.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCreate, enabled = enabled && code.isNotBlank(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Tạo thủ công") }
                OutlinedButton(onClick = onImport, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Nhập JSON") }
            }
        }
    }
}
