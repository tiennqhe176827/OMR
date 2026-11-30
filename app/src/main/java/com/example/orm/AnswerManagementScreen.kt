package com.example.orm

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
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
    var level by rememberSaveable { mutableIntStateOf(0) }
    var newCode by rememberSaveable { mutableStateOf("") }
    var showNewKeyForm by rememberSaveable { mutableStateOf(false) }
    var showFeedback by rememberSaveable { mutableStateOf(false) }
    var folderDialogKind by remember { mutableStateOf<FolderKind?>(null) }
    var folderEditing by remember { mutableStateOf<RemoteOption?>(null) }
    var folderDraft by rememberSaveable { mutableStateOf("") }
    var folderToDelete by remember { mutableStateOf<Pair<FolderKind, RemoteOption>?>(null) }
    var showExamDialog by rememberSaveable { mutableStateOf(false) }
    var examDraft by rememberSaveable { mutableStateOf("") }
    var keyToDelete by remember { mutableStateOf<JSONObject?>(null) }
    val colors = MaterialTheme.colorScheme
    val keys = vm.answerKeyOptions
    val subjects = vm.allowedSubjects.mapNotNull { name ->
        teachingSubjectIds[name]?.let { RemoteOption(it, name) }
    }
    val folders = when (level) {
        0 -> vm.yearOptions
        1 -> vm.gradeOptions
        2 -> vm.classOptions
        3 -> subjects
        4 -> vm.examOptions
        else -> emptyList()
    }
    val titles = listOf("Năm học", "Khối", "Lớp", "Môn học", "Bài kiểm tra", "Mã đề")
    val breadcrumb = buildList {
        if (level >= 1) add(vm.academicYear.ifBlank { "Năm học" })
        if (level >= 2) add(vm.gradeName.ifBlank { "Khối" })
        if (level >= 3) add(vm.className.ifBlank { "Lớp" })
        if (level >= 4) add(vm.subject.ifBlank { "Môn học" })
        if (level >= 5) add(vm.exam.ifBlank { "Bài kiểm tra" })
    }

    fun runAnswerAction(action: () -> Unit) {
        vm.message = ""
        showFeedback = true
        action()
    }

    LaunchedEffect(level, context) {
        showFeedback = false
        if (level == 5) vm.loadAnswerKeys()
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
            val columns = if (maxWidth >= 600.dp) 2 else 1
            val keyRows = remember(keys, columns) { keys.chunked(columns) }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("breadcrumbs") {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { level = 0; showNewKeyForm = false },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text("Thư mục") }
                        breadcrumb.forEachIndexed { index, name ->
                            Text("›", color = colors.onSurfaceVariant)
                            TextButton(
                                onClick = { level = index + 1; showNewKeyForm = false },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
                item("heading") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(titles[level], style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (level == 5) {
                                        if (vm.answerKeysLoading) "Đang tải mã đề…" else keys.size.toString() + " mã đề"
                                    } else folders.size.toString() + " thư mục",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            if (level == 5 && context != null) {
                                TextButton(
                                    onClick = { showFeedback = false; vm.loadAnswerKeys() },
                                    enabled = !vm.busy && !vm.answerKeysLoading,
                                ) { Text("Làm mới") }
                            }
                        }
                        when (level) {
                            1 -> if (!vm.busy && vm.canManageFolder(FolderKind.GRADE)) {
                                FilledTonalButton(onClick = {
                                    folderEditing = null
                                    folderDraft = ""
                                    folderDialogKind = FolderKind.GRADE
                                }) { Text("+  Thêm khối") }
                            }
                            2 -> if (!vm.busy && vm.canManageFolder(FolderKind.CLASS)) {
                                FilledTonalButton(onClick = {
                                    folderEditing = null
                                    folderDraft = ""
                                    folderDialogKind = FolderKind.CLASS
                                }) { Text("+  Thêm lớp") }
                            }
                            4 -> FilledTonalButton(
                                onClick = { examDraft = ""; showExamDialog = true },
                                enabled = !vm.busy && vm.classId.isNotBlank() && vm.subject in vm.allowedSubjects,
                            ) { Text("+  Thêm bài kiểm tra") }
                            5 -> Button(
                                onClick = { showNewKeyForm = !showNewKeyForm },
                                enabled = context != null && vm.ready && !vm.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(if (showNewKeyForm) "Đóng tạo mã đề" else "+  Tạo mã đề / nhập JSON") }
                        }
                    }
                }
                if (showFeedback && vm.message.isNotBlank()) {
                    item("feedback") {
                        Surface(color = colors.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                            Text(vm.message, modifier = Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (level == 5 && showNewKeyForm) {
                    item("new-key-form") {
                        NewAnswerKeyForm(
                            code = newCode,
                            onCodeChange = { newCode = it.filter(Char::isDigit).take(16) },
                            enabled = vm.ready && !vm.busy && context != null,
                            onCreate = { runAnswerAction { vm.code = newCode; vm.editKey(false) } },
                            onImport = { runAnswerAction(onImport) },
                        )
                    }
                }
                if (level == 5) {
                    when {
                        context == null -> item("missing-context") {
                            AnswerListNotice("Hãy đi lần lượt qua năm học, khối, lớp, môn và bài kiểm tra.")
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
                        keys.isEmpty() -> item("empty-keys") {
                            AnswerListNotice("Chưa có mã đề. Dùng nút phía trên để tạo mã đề hoặc nhập JSON.")
                        }
                        else -> items(keyRows, key = { row -> row.first().optString("_document_id") }) { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { key ->
                                    val documentId = key.optString("_document_id")
                                    Column(Modifier.weight(1f)) {
                                        AnswerKeyTile(key, documentId == vm.selectedAnswerKeyId, !vm.busy, Modifier.fillMaxWidth()) {
                                            runAnswerAction {
                                                vm.selectAnswerKey(documentId)
                                                vm.loadSelectedAnswerKey()
                                            }
                                        }
                                        TextButton(
                                            onClick = { keyToDelete = key },
                                            enabled = !vm.busy,
                                            modifier = Modifier.align(Alignment.End),
                                        ) {
                                            Text("Xóa", color = if (!vm.busy) colors.error else colors.onSurfaceVariant)
                                        }
                                    }
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                } else if (folders.isEmpty() && vm.folderOptionsLoading) {
                    item("folder-loading") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Đang tải thư mục " + titles[level].lowercase() + "…",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                } else if (folders.isEmpty()) {
                    item("empty-folders") {
                        val message = when (level) {
                            0 -> "Chưa có năm học. Hãy thêm năm học trên web để bắt đầu."
                            1 -> "Năm học này chưa có khối. Dùng nút Thêm khối ở trên."
                            2 -> "Khối này chưa có lớp. Dùng nút Thêm lớp ở trên."
                            3 -> "Tài khoản chưa có môn học được cấp quyền."
                            else -> "Chưa có bài kiểm tra. Tạo thư mục bài kiểm tra để bắt đầu thêm mã đề."
                        }
                        AnswerListNotice(message)
                    }
                } else {
                    items(folders, key = { it.id }) { folder ->
                        val folderKind = when (level) {
                            1 -> FolderKind.GRADE
                            2 -> FolderKind.CLASS
                            else -> null
                        }
                        val selected = when (level) {
                            0 -> folder.id == vm.academicYearId
                            1 -> folder.id == vm.gradeId
                            2 -> folder.id == vm.classId
                            3 -> folder.name == vm.subject
                            4 -> folder.id == vm.examId
                            else -> false
                        }
                        FolderListItem(
                            folder = folder,
                            selected = selected,
                            subtitle = titles[level],
                            enabled = !vm.busy,
                            onOpen = {
                                vm.message = ""
                                showFeedback = false
                                showNewKeyForm = false
                                when (level) {
                                    0 -> { vm.selectYear(folder.id); level = 1 }
                                    1 -> { vm.selectGrade(folder.id); level = 2 }
                                    2 -> { vm.selectClass(folder.id); level = 3 }
                                    3 -> { vm.selectSubject(folder.name); level = 4 }
                                    4 -> { vm.selectExam(folder.id); level = 5 }
                                }
                            },
                            onRename = folderKind?.let { kind -> {
                                folderEditing = folder
                                folderDraft = folder.name
                                folderDialogKind = kind
                            } },
                            onDelete = folderKind?.let { kind -> { folderToDelete = kind to folder } },
                        )
                    }
                }
            }
        }
    }

    folderDialogKind?.let { kind ->
        AlertDialog(
            onDismissRequest = { if (!vm.busy) folderDialogKind = null },
            title = { Text(if (folderEditing == null) "Thêm " + kind.label else "Đổi tên " + kind.label) },
            text = {
                OutlinedTextField(
                    value = folderDraft,
                    onValueChange = { folderDraft = it },
                    label = { Text("Tên " + kind.label) },
                    singleLine = true,
                    enabled = !vm.busy,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = folderDraft
                        val editing = folderEditing
                        folderDialogKind = null
                        runAnswerAction { vm.updateFolder(kind, editing, name) }
                    },
                    enabled = !vm.busy && folderDraft.isNotBlank(),
                ) { Text("Lưu") }
            },
            dismissButton = {
                TextButton(onClick = { folderDialogKind = null }, enabled = !vm.busy) { Text("Hủy") }
            },
        )
    }

    folderToDelete?.let { (kind, item) ->
        AlertDialog(
            onDismissRequest = { folderToDelete = null },
            title = { Text("Xóa " + item.name + "?") },
            text = { Text("Thư mục và dữ liệu bên trong sẽ được ẩn khỏi danh sách.") },
            confirmButton = {
                TextButton(onClick = {
                    folderToDelete = null
                    runAnswerAction { vm.updateFolder(kind, item, null) }
                }) { Text("Xóa", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { folderToDelete = null }) { Text("Hủy") } },
        )
    }

    if (showExamDialog) {
        AlertDialog(
            onDismissRequest = { if (!vm.busy) showExamDialog = false },
            title = { Text("Thêm bài kiểm tra") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tạo thư mục bài kiểm tra trong lớp và môn hiện chọn.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = examDraft,
                        onValueChange = { examDraft = it },
                        label = { Text("Tên loại bài kiểm tra") },
                        placeholder = { Text("Ví dụ: Cuối kì 1") },
                        singleLine = true,
                        enabled = !vm.busy,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = examDraft
                        examDraft = ""
                        showExamDialog = false
                        runAnswerAction {
                            vm.createExam(name) {
                                level = 5
                                showNewKeyForm = false
                            }
                        }
                    },
                    enabled = !vm.busy && examDraft.isNotBlank(),
                ) { Text(if (vm.busy) "Đang tạo…" else "Tạo thư mục") }
            },
            dismissButton = { TextButton(onClick = { showExamDialog = false }, enabled = !vm.busy) { Text("Hủy") } },
        )
    }

    keyToDelete?.let { item ->
        val code = item.optString("code")
        AlertDialog(
            onDismissRequest = { keyToDelete = null },
            title = { Text("Xóa mã đề " + code + "?") },
            text = { Text("Đáp án này sẽ bị xóa khỏi bài kiểm tra.") },
            confirmButton = {
                TextButton(onClick = {
                    keyToDelete = null
                    runAnswerAction { vm.deleteAnswerKey(item) }
                }) { Text("Xóa", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { keyToDelete = null }) { Text("Hủy") } },
        )
    }
}
@Composable
private fun FolderListItem(
    folder: RemoteOption,
    selected: Boolean,
    subtitle: String,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRename: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            modifier = Modifier.weight(1f).heightIn(min = 72.dp),
            onClick = onOpen,
            enabled = enabled,
            shape = MaterialTheme.shapes.large,
            color = if (selected) colors.primaryContainer else colors.surface,
            border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    modifier = Modifier.size(44.dp),
                    color = if (selected) colors.surface else colors.secondaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Box(contentAlignment = Alignment.Center) { FolderGlyph() }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        folder.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Text(
                    "›",
                    color = colors.primary,
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
        val rename = onRename
        val delete = onDelete
        if (rename != null && delete != null) {
            var expanded by remember(folder.id) { mutableStateOf(false) }
            Box {
                TextButton(onClick = { expanded = true }, enabled = enabled) { Text("⋮") }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Đổi tên") },
                        onClick = { expanded = false; rename() },
                    )
                    DropdownMenuItem(
                        text = { Text("Xóa") },
                        onClick = { expanded = false; delete() },
                    )
                }
            }
        }
    }
}

@Composable
private fun FolderGlyph() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(25.dp)) {
        val w = size.width
        val h = size.height
        val folder = Path().apply {
            moveTo(w * .08f, h * .2f)
            lineTo(w * .42f, h * .2f)
            lineTo(w * .54f, h * .36f)
            lineTo(w * .92f, h * .36f)
            lineTo(w * .92f, h * .8f)
            lineTo(w * .08f, h * .8f)
            close()
        }
        drawPath(folder, color)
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
