package com.example.orm

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.util.concurrent.TimeUnit
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun ScannerApp(vm: ScannerViewModel = viewModel()) {
    val context = LocalContext.current
    var route by rememberSaveable { mutableStateOf("home") }
    var studentMode by rememberSaveable { mutableStateOf(false) }
    var permission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var requested by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it; requested = true }
    val diagnosticExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val path = vm.diagnosticPath
        if (uri != null && path != null) vm.worker.execute {
            try {
                context.contentResolver.openOutputStream(uri)?.use { output -> java.io.File(path).inputStream().use { it.copyTo(output) } }
                    ?: error("Không mở được nơi lưu")
                android.os.Handler(context.mainLooper).post { vm.message = "Đã xuất chẩn đoán gồm khung camera và vị trí marker. Bấm Quét lại để tiếp tục." }
            } catch (e: Exception) { android.os.Handler(context.mainLooper).post { vm.message = "Lỗi xuất chẩn đoán: ${e.message}" } }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val snapshot = vm.pendingExport
        if (uri != null) vm.worker.execute {
            try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) } ?: error("Không mở được nơi lưu")
                android.os.Handler(context.mainLooper).post { vm.message = "Đã xuất JSON." }
            } catch (e: Exception) { android.os.Handler(context.mainLooper).post { vm.message = "Lỗi xuất: ${e.message}" } }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.worker.execute {
            try {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: error("Không đọc được file")
                android.os.Handler(context.mainLooper).post { vm.importKey(text) }
            } catch (e: Exception) { android.os.Handler(context.mainLooper).post { vm.message = "Lỗi nhập: ${e.message}" } }
        }
    }
    if (studentMode) {
        StudentScanScreen(scanner = vm, onBack = { studentMode = false })
        return
    }
    if (!vm.firebaseConfigured) {
        FirebaseSetupScreen(vm.authMessage)
        return
    }
    if (vm.firebaseUser == null) {
        LoginScreen(vm, onStudent = { studentMode = true })
        return
    }
    if (vm.authBusy) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text("Đang tải tài khoản và lớp học…", modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    if (vm.schoolId.isBlank()) {
        RegistrationPendingScreen(vm)
        return
    }
    if (vm.allowedSubjects.isEmpty()) {
        TeachingSubjectsScreen(vm)
        return
    }
    val owner = LocalLifecycleOwner.current
    val currentRoute by rememberUpdatedState(route)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) vm.pause()
            if (event == Lifecycle.Event.ON_START) {
                permission = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (currentRoute == "grading" && vm.result == null && vm.keyText == null &&
                    vm.capturedPreview == null && !vm.busy) vm.reset()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AppHeader(vm, route, onHome = { vm.pause(); route = "home" }, onSignOut = { vm.signOut() })
            if (vm.approvalNotice != null) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Tài khoản giáo viên đã được phê duyệt.", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = vm::dismissApproval) { Text("Đóng") }
                    }
                }
            }
            val showProgress = vm.busy || !vm.ready
            if (route == "grading") {
                Box(Modifier.fillMaxWidth().height(4.dp)) {
                    if (showProgress) LinearProgressIndicator(Modifier.fillMaxSize())
                }
            } else if (showProgress) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (route) {
                "grading-setup" -> GradingSetupScreen(vm, onStart = { vm.reset(); route = "grading" })
                "grading" -> GradingScreen(vm, permission, requested, request, context,
                    onSetup = { vm.pause(); route = "grading-setup" },
                    onExport = {
                        vm.pendingExport = vm.result?.toString(2).orEmpty()
                        export.launch("omr-${System.currentTimeMillis()}.json")
                    },
                    onDiagnostic = { vm.prepareDiagnostic { diagnosticExport.launch("omr-camera-diagnostic.zip") } })
                "answers" -> AnswerManagementScreen(vm, onImport = {
                    import.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                })
                "history" -> HistoryScreen(vm, onOpen = { file -> vm.openScan(file); route = "grading" })
                else -> HomeMenu(vm, onSelect = { selection ->
                    when (selection) {
                        "grading" -> { vm.pause(); route = "grading-setup" }
                        "answers" -> { vm.pause(); route = "answers" }
                        "history" -> { vm.pause(); route = "history" }
                    }
                })
            }
        }
    }
    if (vm.keyText != null) KeyEditor(vm, onExport = { vm.pendingExport = vm.keyText!!; export.launch("dap-an-${vm.code}.json") })
}

@Composable
fun AppHeader(vm: ScannerViewModel, route: String, onHome: () -> Unit, onSignOut: () -> Unit) {
    val titles = mapOf("home" to "Trang chủ", "grading-setup" to "Chuẩn bị chấm", "grading" to "Chấm bài", "answers" to "Quản lý đáp án", "history" to "Lịch sử kết quả")
    val accountName = vm.profileDisplayName.ifBlank { vm.firebaseUser?.email.orEmpty() }
    Surface(tonalElevation = 1.dp) {
        Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (route != "home") TextButton(onClick = onHome, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("‹  Trang chủ") }
            else {
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primary) {
                    Text("O", color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
            Column(Modifier.weight(1f).padding(start = if (route == "home") 10.dp else 8.dp)) {
                Text(if (route == "home") "OMR Suite" else titles[route].orEmpty(), style = MaterialTheme.typography.titleMedium)
                if (route == "home") Text("Quản lý chấm thi", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (route == "answers" && accountName.isNotBlank()) {
                    Text(accountName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (route != "answers") Text(accountName, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            TextButton(onClick = onSignOut) { Text("Thoát") }
        }
    }
}

@Composable
fun HomeMenu(vm: ScannerViewModel, onSelect: (String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Xin chào, ${vm.profileDisplayName.ifBlank { "giáo viên" }}", style = MaterialTheme.typography.headlineSmall)
            Text("Bạn muốn thực hiện việc gì?", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f).padding(start = 11.dp)) {
                    Text("Đã đăng nhập", style = MaterialTheme.typography.titleSmall)
                    Text(if (vm.syncMessage.isBlank()) "Tài khoản đã kết nối với Firebase" else vm.syncMessage,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        HomeActionCard("01", "Chấm bài", "Quét phiếu, xem điểm và rà soát câu trả lời.", onClick = { onSelect("grading") }, primary = true)
        HomeActionCard("02", "Quản lý đáp án", "Chọn lớp, môn, bài kiểm tra rồi nhập tay hoặc tải JSON.", onClick = { onSelect("answers") })
        HomeActionCard("03", "Lịch sử kết quả", "Mở lại các phiếu đã quét trên thiết bị.", onClick = { onSelect("history") })
    }
}

@Composable
fun HomeActionCard(number: String, title: String, description: String, onClick: () -> Unit, primary: Boolean = false) {
    Card(onClick = onClick, colors = CardDefaults.cardColors(
        containerColor = if (primary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    )) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = MaterialTheme.shapes.medium,
                color = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant) {
                Text(number, color = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), style = MaterialTheme.typography.labelLarge)
            }
            Column(Modifier.weight(1f).padding(horizontal = 13.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("›", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
fun FirebaseSetupScreen(message: String) {
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text("OMR Suite", style = MaterialTheme.typography.headlineMedium)
        Text("Cần cấu hình Firebase", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 16.dp))
        Text("Đặt google-services.json của Firebase vào thư mục app/ rồi đồng bộ Gradle.",
            modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
fun LoginScreen(vm: ScannerViewModel, onStudent: () -> Unit) {
    var registering by rememberSaveable { mutableStateOf(false) }
    var displayName by rememberSaveable { mutableStateOf("") }
    var schoolCode by rememberSaveable { mutableStateOf("") }
    var selectedSubjects by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var confirmPassword by rememberSaveable { mutableStateOf("") }
    var localError by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
            Text("O", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp), style = MaterialTheme.typography.headlineSmall)
        }
        Text(if (registering) "Tạo tài khoản" else "Đăng nhập", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 18.dp))
        Text(if (registering) "Đăng ký tài khoản giáo viên để gửi yêu cầu cấp quyền." else "Đăng nhập để chấm bài và quản lý đáp án.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 5.dp, bottom = 20.dp))
        if (registering) OutlinedTextField(displayName, { displayName = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Họ và tên") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Next), singleLine = true)
        if (registering) OutlinedTextField(schoolCode, { schoolCode = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Mã trường") },
            singleLine = true)
        OutlinedTextField(email, { email = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Email") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next), singleLine = true)
        OutlinedTextField(password, { password = it }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), label = { Text("Mật khẩu") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), singleLine = true)
        if (registering) OutlinedTextField(confirmPassword, { confirmPassword = it }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), label = { Text("Nhập lại mật khẩu") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), singleLine = true)
        if (registering) TeachingSubjectPicker(selectedSubjects, { selectedSubjects = it }, !vm.authBusy)
        val message = localError.ifBlank { vm.authMessage }
        if (message.isNotBlank()) Text(message, color = if (message.startsWith("Tài khoản") || message.startsWith("Quyền truy cập chưa") || message.startsWith("Đã gửi")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
        Button(onClick = {
            localError = ""
            if (registering && password != confirmPassword) localError = "Mật khẩu xác nhận chưa khớp."
            else if (registering) vm.register(displayName, email, password, schoolCode, selectedSubjects)
            else vm.signIn(email, password)
        }, enabled = !vm.authBusy && email.isNotBlank() && password.isNotBlank() &&
            (!registering || (displayName.isNotBlank() && schoolCode.isNotBlank() && selectedSubjects.isNotEmpty())),
            modifier = Modifier.fillMaxWidth().padding(top = 18.dp)) {
            Text(if (vm.authBusy) "Đang xử lý…" else if (registering) "Gửi yêu cầu tham gia" else "Đăng nhập")
        }
        if (!registering) TextButton(onClick = { vm.resetPassword(email) }, enabled = !vm.authBusy && email.isNotBlank(), modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Quên mật khẩu?")
        }
        TextButton(onClick = { registering = !registering; localError = ""; vm.clearAuthMessage() }, enabled = !vm.authBusy,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 5.dp)) {
            Text(if (registering) "Đã có tài khoản? Đăng nhập" else "Chưa có tài khoản? Đăng ký")
        }
        if (!registering) OutlinedButton(onClick = onStudent, enabled = !vm.authBusy,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp)) {
            Text("Chấm phiếu cho học sinh")
        }
        if (registering) Text("Tài khoản mới cần được quản trị viên gán trường và vai trò trước khi truy cập dữ liệu.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun RegistrationPendingScreen(vm: ScannerViewModel) {
    var schoolCode by rememberSaveable(vm.pendingSchoolId) { mutableStateOf(vm.pendingSchoolId) }
    var selectedSubjects by rememberSaveable(vm.pendingSubjects) { mutableStateOf(vm.pendingSubjects) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (vm.accessBlocked.isBlank()) "Đang chờ cấp quyền" else "Quyền truy cập", style = MaterialTheme.typography.headlineMedium)
        Text(vm.profileDisplayName.ifBlank { vm.firebaseUser?.email.orEmpty() },
            style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        Text(vm.accessBlocked.ifBlank { vm.authMessage.ifBlank { "Gửi yêu cầu đến quản trị viên để truy cập dữ liệu trường." } },
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        if (vm.accessBlocked.isBlank()) {
            OutlinedTextField(schoolCode, { schoolCode = it }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                label = { Text("Mã trường") }, singleLine = true, enabled = !vm.accessRequestBusy)
            TeachingSubjectPicker(selectedSubjects, { selectedSubjects = it }, !vm.accessRequestBusy)
            Button(onClick = { vm.sendAccessRequest(schoolCode, selectedSubjects) },
                enabled = !vm.accessRequestBusy && schoolCode.isNotBlank() && selectedSubjects.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Text(if (vm.accessRequestBusy) "Đang gửi…" else "Gửi yêu cầu tham gia")
            }
            TextButton(onClick = vm::refreshAccess, enabled = !vm.accessRequestBusy) { Text("Kiểm tra quyền truy cập") }
        }
        TextButton(onClick = vm::signOut, enabled = !vm.accessRequestBusy) { Text("Đăng xuất") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeachingSubjectPicker(selected: List<String>, onChange: (List<String>) -> Unit, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Môn bạn dạy", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            teachingSubjectIds.keys.forEach { subject ->
                val checked = subject in selected
                FilterChip(selected = checked, enabled = enabled,
                    onClick = { onChange(if (checked) selected - subject else selected + subject) },
                    label = { Text(subject) })
            }
        }
    }
}

@Composable
private fun TeachingSubjectsScreen(vm: ScannerViewModel) {
    var selected by rememberSaveable { mutableStateOf(vm.pendingSubjects) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Chọn môn bạn dạy", style = MaterialTheme.typography.headlineMedium)
        if (vm.approvalNotice != null) Text("Tài khoản giáo viên đã được phê duyệt.",
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
        TeachingSubjectPicker(selected, { selected = it }, !vm.accessRequestBusy)
        if (vm.authMessage.isNotBlank()) Text(vm.authMessage, color = MaterialTheme.colorScheme.error)
        Button(onClick = { vm.saveTeachingSubjects(selected) }, enabled = !vm.accessRequestBusy && selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("Lưu môn học") }
        TextButton(onClick = vm::signOut, enabled = !vm.accessRequestBusy) { Text("Đăng xuất") }
    }
}

@Composable
fun ContextSelector(vm: ScannerViewModel, title: String = "Ngữ cảnh bài thi") {
    Card {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (vm.syncMessage.isNotBlank()) Text(vm.syncMessage, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            ExamContextFields(vm)
        }
    }
}

@Composable
internal fun ExamContextFields(vm: ScannerViewModel, groupClassWithYear: Boolean = false) {
    val enabled = !vm.busy
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteChoiceMenu("Năm học", vm.academicYearId, vm.yearOptions, enabled, vm::selectYear,
                Modifier.weight(if (groupClassWithYear) 1.3f else 1f))
            RemoteChoiceMenu("Khối", vm.gradeId, vm.gradeOptions, enabled, vm::selectGrade,
                Modifier.weight(if (groupClassWithYear) .72f else 1f))
            if (groupClassWithYear) {
                RemoteChoiceMenu("Lớp", vm.classId, vm.classOptions, enabled, vm::selectClass, Modifier.weight(1f))
            }
        }
        if (!groupClassWithYear) {
            RemoteChoiceMenu("Lớp", vm.classId, vm.classOptions, enabled, vm::selectClass, Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StringChoiceMenu("Môn", vm.subject, vm.allowedSubjects, enabled && vm.allowedSubjects.isNotEmpty(), vm::selectSubject, Modifier.weight(1f))
            RemoteChoiceMenu("Bài kiểm tra", vm.examId, vm.examOptions, enabled, vm::selectExam, Modifier.weight(1.35f))
        }
        if (vm.subject == "Tin học") {
            StringChoiceMenu("Định hướng", vm.track, listOf("Khoa học máy tính", "Tin học ứng dụng"),
                enabled, { vm.track = it }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun RemoteChoiceMenu(label: String, selectedId: String, options: List<RemoteOption>, enabled: Boolean, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val selected = options.find { it.id == selectedId }?.name
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().padding(top = 3.dp)) {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled && options.isNotEmpty(), modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                Text(selected ?: "Chưa có dữ liệu", modifier = Modifier.weight(1f), maxLines = 1, style = MaterialTheme.typography.labelMedium)
                Text("⌄", style = MaterialTheme.typography.labelLarge)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { item -> DropdownMenuItem(text = { Text(item.name) }, onClick = { expanded = false; onSelect(item.id) }) }
            }
        }
    }
}

@Composable
fun StringChoiceMenu(label: String, value: String, options: List<String>, enabled: Boolean, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().padding(top = 3.dp)) {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                Text(value, modifier = Modifier.weight(1f), maxLines = 1, style = MaterialTheme.typography.labelMedium)
                Text("⌄", style = MaterialTheme.typography.labelLarge)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { item -> DropdownMenuItem(text = { Text(item) }, onClick = { expanded = false; onSelect(item) }) }
            }
        }
    }
}

@Composable
fun GradingSetupScreen(vm: ScannerViewModel, onStart: () -> Unit) {
    LaunchedEffect(vm.schoolId, vm.academicYearId, vm.gradeId, vm.classId, vm.subject, vm.examId) {
        vm.loadAnswerKeys()
    }
    val selected = vm.answerKeyOptions.firstOrNull { it.optString("_document_id") == vm.selectedAnswerKeyId }
    val options = vm.answerKeyOptions.map(::answerKeyOptionLabel)
    val canStart = vm.ready && !vm.busy && vm.answerContextOrNull() != null && selected != null

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Chuẩn bị phiên chấm", style = MaterialTheme.typography.headlineSmall)
            Text("Chọn đúng lớp và mã đề trên phiếu trước khi mở camera.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ContextSelector(vm, title = "01  Ngữ cảnh bài thi")
        Card {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primaryContainer) {
                        Text("02", modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f).padding(start = 11.dp)) {
                        Text("Mã đề cần chấm", style = MaterialTheme.typography.titleMedium)
                        Text("Danh sách lấy từ các mã đề đã tạo và đồng bộ lên hệ thống.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = vm::loadAnswerKeys, enabled = !vm.busy && !vm.answerKeysLoading && vm.answerContextOrNull() != null,
                        contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(if (vm.answerKeysLoading) "Đang tải" else "Tải lại")
                    }
                }
                var expanded by remember { mutableStateOf(false) }
                val selectedLabel = selected?.let(::answerKeyOptionLabel)
                Box {
                    OutlinedButton(onClick = { expanded = true },
                        enabled = !vm.busy && !vm.answerKeysLoading && options.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(selectedLabel ?: when {
                            vm.answerKeysLoading -> "Đang tải mã đề…"
                            options.isEmpty() -> "Chưa có mã đề trong bài thi này"
                            else -> "Chọn mã đề"
                        }, modifier = Modifier.weight(1f), maxLines = 1)
                        Text("⌄", style = MaterialTheme.typography.titleMedium)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        vm.answerKeyOptions.forEach { key ->
                            DropdownMenuItem(text = { Text(answerKeyOptionLabel(key)) }, onClick = {
                                expanded = false
                                vm.selectAnswerKey(key.optString("_document_id"))
                            })
                        }
                    }
                }
                if (vm.answerKeysLoading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (options.isEmpty()) {
                    Text("Không tìm thấy đáp án. Hãy kiểm tra lại khối, lớp, môn và bài kiểm tra hoặc tạo mã đề trong mục Quản lý đáp án.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (selected != null) {
                    Text("Phiếu được quét phải có mã ${selected.optString("code")}. App sẽ đối chiếu mã này trước khi tính điểm.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text("Mở camera chấm bài")
                }
                if (!canStart && !vm.answerKeysLoading && options.isNotEmpty() && selected == null) {
                    Text("Chọn mã đề để tiếp tục.", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
fun GradingScreen(vm: ScannerViewModel, permission: Boolean, requested: Boolean,
                  request: androidx.activity.result.ActivityResultLauncher<String>, context: android.content.Context,
                  onSetup: () -> Unit, onExport: () -> Unit, onDiagnostic: () -> Unit) {
    val screenModifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 4.dp)
    if (vm.result != null) {
        BoxWithConstraints(screenModifier) {
            val imageHeight = maxHeight * .66f
            ResultPanel(vm, imageHeight, onSetup, onExport)
        }
        return
    }

    val selectedKey = vm.answerKeyOptions.firstOrNull { it.optString("_document_id") == vm.selectedAnswerKeyId }
    val selectedLabel = selectedKey?.let(::answerKeyOptionLabel) ?: "Mã đề chưa chọn"
    val contextLine = listOf(selectedLabel, vm.gradeName, vm.className, vm.subject, vm.exam)
        .filter { it.isNotBlank() }.joinToString(" · ")
    val sheetNames = mapOf("current" to "Mẫu phiếu hiện tại", "cv1239" to "THPT CV 1239 · 4 số")
    val cameraReady = vm.ready && !vm.busy
    val frozen = vm.capturedPreview

    Column(screenModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(contextLine, modifier = Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (frozen != null) {
            Image(frozen.asImageBitmap(), contentDescription = "Ảnh phiếu đã giữ", contentScale = ContentScale.Fit,
                modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black))
        } else if (permission && vm.ready) {
            CameraPanel(vm, Modifier.weight(1f).fillMaxWidth())
        } else {
            Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Cho phép camera để đọc trực tiếp phiếu trả lời.")
                Button(onClick = { request.launch(Manifest.permission.CAMERA) }) { Text("Cho phép camera") }
                if (requested) TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }) { Text("Mở cài đặt quyền") }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (frozen == null) vm.message.ifBlank { "A4 • Đưa phiếu vào khung — tự động chụp khi ổn định." } else "Ảnh đã cố định.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onDiagnostic, enabled = cameraReady && permission,
                contentPadding = PaddingValues(horizontal = 6.dp)) { Text("Chẩn đoán") }
        }
        if (vm.diagnosticStatus.isNotEmpty()) Text(vm.diagnosticStatus, modifier = Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.bodySmall, maxLines = 2)
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = vm::readNow, enabled = cameraReady && !vm.manualPending && permission && frozen == null && vm.answerContextOrNull() != null && selectedKey != null,
                modifier = Modifier.weight(1f).heightIn(min = 50.dp)) { Text(if (vm.manualPending) "Đang giữ ảnh…" else "Chụp phiếu") }
            OutlinedButton(onClick = vm::reset, enabled = cameraReady) { Text("Quét lại") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                ChoiceMenu(sheetNames[vm.sheetTemplate] ?: sheetNames.getValue("current"), sheetNames.values.toList(), cameraReady) { name ->
                    vm.selectSheetTemplate(sheetNames.entries.first { it.value == name }.key)
                }
            }
            TextButton(onClick = onSetup, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (selectedKey == null) "Chọn mã đề" else "Đổi lựa chọn")
            }
        }
    }
}

private fun answerKeyOptionLabel(key: JSONObject): String {
    val code = key.optString("code")
    val track = key.optString("track")
    return if (key.optString("subject") == "Tin học" && track.isNotBlank()) "Mã $code • $track" else "Mã $code"
}

@Composable
fun HistoryScreen(vm: ScannerViewModel, onOpen: (java.io.File) -> Unit) {
    val files = remember(vm.result) { vm.history() }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Text("Phiếu đã quét", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 8.dp)) }
        if (files.isEmpty()) item { Text("Chưa có phiếu đã quét.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(files, key = { it.name }) { file ->
            Card {
                TextButton(onClick = { onOpen(file) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Phiếu • ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(file.lastModified()))}", modifier = Modifier.weight(1f))
                    Text("Mở")
                }
            }
        }
    }
}

@Composable
fun ChoiceMenu(value: String, options: List<String>, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text("$value ▾") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; onSelect(option) }) }
        }
    }
}

@OptIn(ExperimentalCamera2Interop::class)
@Suppress("DEPRECATION")
@Composable
fun CameraPanel(vm: ScannerViewModel, modifier: Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FIT_CENTER
    } }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torch by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(owner, previewView) {
        vm.setCameraActive(true)
        val motionLifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) vm.setCameraActive(true)
            if (event == Lifecycle.Event.ON_STOP) vm.setCameraActive(false)
        }
        owner.lifecycle.addObserver(motionLifecycle)
        val future = ProcessCameraProvider.getInstance(context)
        var disposed = false
        var provider: ProcessCameraProvider? = null
        val previewBuilder = Preview.Builder()
        Camera2Interop.Extender(previewBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        val preview = previewBuilder.build().also { it.surfaceProvider = previewView.surfaceProvider }
        val analysis = CameraScanConfig.analysis()
        analysis.setAnalyzer(vm.worker, vm::analyze)
        future.addListener({
            previewView.post {
                if (!disposed) try {
                    provider = future.get()
                    val viewPort = previewView.viewPort
                        ?: error("Camera chưa đo được khung xem")
                    val group = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .setViewPort(viewPort)
                        .build()
                    val bound = provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group)
                    camera = bound
                    bound.cameraControl.setZoomRatio(1f)
                    if (previewView.width > 0 && previewView.height > 0) {
                        val center = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
                        bound.cameraControl.startFocusAndMetering(
                            FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                        )
                    }
                    android.util.Log.i("OMRCapture", "analysis_resolution=${analysis.resolutionInfo?.resolution}; zoom=1.0")
                    previewView.setOnTouchListener { view, event ->
                        if (event.action == MotionEvent.ACTION_UP) {
                            view.performClick()
                            val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                            camera?.cameraControl?.startFocusAndMetering(
                                FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                    .build()
                            )
                        }
                        true
                    }
                } catch (e: Exception) { vm.message = "Không mở được camera sau: ${e.message}" }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(motionLifecycle)
            vm.setCameraActive(false)
            analysis.clearAnalyzer()
            camera?.cameraControl?.enableTorch(false)
            provider?.unbind(preview, analysis)
            camera = null
        }
    }
    LaunchedEffect(camera, torch) { camera?.cameraControl?.enableTorch(torch) }
    LaunchedEffect(camera, vm.focusRequestTrigger) {
        val cam = camera ?: return@LaunchedEffect
        val target = vm.focusTargetNorm ?: return@LaunchedEffect
        if (vm.focusRequestTrigger > 0 && previewView.width > 0 && previewView.height > 0) {
            val pt = previewView.meteringPointFactory.createPoint(
                target.first * previewView.width,
                target.second * previewView.height,
            )
            cam.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
            )
        }
    }
    Column(modifier) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
            val cameraWidth = minOf(maxWidth, maxHeight * CameraScanConfig.PREVIEW_ASPECT)
            Box(Modifier.width(cameraWidth).height(cameraWidth / CameraScanConfig.PREVIEW_ASPECT)
                .align(Alignment.Center).clipToBounds()) {
                AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                A4GuideFrame(vm)
            }
        }
        if (camera?.cameraInfo?.hasFlashUnit() == true) FilterChip(selected = torch, onClick = { torch = !torch }, label = { Text(if (torch) "Tắt đèn" else "Bật đèn") })
    }
}

@Composable
fun A4GuideFrame(vm: ScannerViewModel) {
    val hits = vm.overlayHits
    val state = vm.overlayState
    androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        // PreviewView uses FIT_CENTER. Draw the target inside its visible area,
        // not the whole Compose box (the old A4 brackets spilled outside it).
        val aspect = vm.overlayAspect.takeIf { it > 0f } ?: (w / h)
        val contentW = minOf(w, h * aspect)
        val contentH = minOf(h, w / aspect)
        val offsetX = (w - contentW) / 2f
        val offsetY = (h - contentH) / 2f
        val guideW = minOf(contentW * CameraScanConfig.GUIDE_FILL,
            contentH * CameraScanConfig.GUIDE_FILL * CameraScanConfig.A4_ASPECT)
        val guideH = guideW / CameraScanConfig.A4_ASPECT
        val left = offsetX + (contentW - guideW) / 2f
        val top = offsetY + (contentH - guideH) / 2f
        val right = left + guideW
        val bottom = top + guideH
        val guide = androidx.compose.ui.graphics.Path().apply {
            moveTo(left, top)
            lineTo(right, top)
            lineTo(right, bottom)
            lineTo(left, bottom)
            close()
        }
        val guideColor = Color(0xFF00E676)
        drawPath(guide, guideColor.copy(alpha = if (state == "capturing") 1f else .8f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx()))
        listOf(
            androidx.compose.ui.geometry.Offset(left, top),
            androidx.compose.ui.geometry.Offset(right, top),
            androidx.compose.ui.geometry.Offset(right, bottom),
            androidx.compose.ui.geometry.Offset(left, bottom)
        ).forEach {
            drawCircle(guideColor, radius = 7.dp.toPx(), center = it,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
        }
        // A marker lights up as soon as it is seen. A detected paper outline
        // or four accepted markers starts the short burst stabilization window.
        if (hits.size == 8) for (i in 0 until 4) {
            val x = hits[i * 2]
            val y = hits[i * 2 + 1]
            if (x != null && y != null) {
                drawCircle(guideColor, radius = 6.dp.toPx(),
                    center = androidx.compose.ui.geometry.Offset(
                        offsetX + x * contentW, offsetY + y * contentH))
            }
        }
    }
}


@Composable
private fun ResultPanel(vm: ScannerViewModel, imageHeight: Dp, onSetup: () -> Unit, onExport: () -> Unit) {
    val result = vm.result ?: return
    var showGrid by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf<Pair<String, String>?>(null) }
    val originalPath = vm.gridPath?.removeSuffix("_grid.png")?.plus(".png")
    val gradedPath = result.optString("graded_image_path")
    val imagePath = gradedPath.ifBlank { originalPath.orEmpty() }
    val grading = result.optJSONObject("grading")
    val revision = grading?.optString("graded_at").orEmpty()
    val review = result.optJSONArray("review_questions")
    val unavailable = grading?.takeIf { it.optString("status") == "unavailable" }?.optString("message")

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GradedImageCard(imagePath, revision, gradedPath.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(imageHeight), onClick = { showGrid = true })
        LazyColumn(Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (review != null && review.length() > 0) {
                item {
                    Text("Câu cần xác nhận", style = MaterialTheme.typography.titleMedium)
                }
                items(review.length(), key = { index ->
                    val question = review.getJSONObject(index)
                    question.getString("section") + ":" + question.getString("question")
                }) { index ->
                    val item = review.getJSONObject(index)
                    val section = item.getString("section")
                    val question = item.getString("question")
                    val unclear = item.getJSONArray("fields")
                    val fields = List(unclear.length()) { unclear.getString(it) }
                    val key = section to question
                    AnswerReviewCard(vm, section, question, fields, reviewing == key,
                        onToggle = { reviewing = if (reviewing == key) null else key },
                        onConfirmed = { reviewing = null })
                }
            }
            if (!unavailable.isNullOrBlank()) item {
                Text(unavailable, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (vm.syncMessage.isNotBlank() && vm.syncMessage != unavailable) item {
                Text(vm.syncMessage, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { showGrid = true }, enabled = imagePath.isNotBlank(),
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Phóng to ảnh") }
                    TextButton(onClick = { showOriginal = true }, enabled = originalPath != null,
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Ảnh gốc") }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onExport, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("Xuất JSON") }
                    OutlinedButton(onClick = onSetup, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("Đổi lựa chọn") }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Button(onClick = vm::reset, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("Phiếu tiếp") }
            OutlinedButton(onClick = vm::grade, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("Chấm lại") }
        }
    }
    if (showGrid && imagePath.isNotBlank()) GridPreview(imagePath, revision) { showGrid = false }
    if (showOriginal && originalPath != null) GridPreview(originalPath) { showOriginal = false }
}

@Composable
private fun GradedImageCard(path: String, revision: String, isGraded: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val decoded by produceState<Pair<android.graphics.Bitmap?, Boolean>>(null to path.isNotBlank(), path, revision) {
        value = if (path.isBlank()) null to false else {
            withContext(Dispatchers.IO) { decodePreviewBitmap(path) } to false
        }
    }
    Card(onClick = onClick, enabled = path.isNotBlank(), modifier = modifier) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val bitmap = decoded.first
            if (bitmap != null) Image(bitmap.asImageBitmap(),
                if (isGraded) "Phiếu đã chấm với đáp án được đánh dấu" else "Ảnh phiếu",
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else Text(if (decoded.second) "Đang tải ảnh phiếu…" else "Chưa có ảnh phiếu để hiển thị.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun decodePreviewBitmap(path: String): android.graphics.Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 1400) sample *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable
fun GridPreview(path: String, revision: String = "", dismiss: () -> Unit) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, path, revision) {
        value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path) }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var x by remember { mutableFloatStateOf(0f) }; var y by remember { mutableFloatStateOf(0f) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column {
                TextButton(onClick = dismiss) { Text("Đóng • Chụm hai ngón để phóng to, kéo để xem") }
                bitmap?.let { image ->
                    Image(image.asImageBitmap(), "Ảnh phiếu với đáp án đã được đánh dấu", Modifier.fillMaxSize()
                        .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ -> scale = (scale * zoom).coerceIn(1f, 6f); x += pan.x; y += pan.y } }
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = x, translationY = y))
                }
            }
        }
    }
}

