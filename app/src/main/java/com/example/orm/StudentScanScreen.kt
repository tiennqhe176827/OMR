package com.example.orm

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Size
import android.view.Surface as AndroidSurface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import com.chaquo.python.Python
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private val omrQr = Regex("OMR1:([a-f0-9]{32})")

data class StudentRound(val id: String, val title: String, val className: String, val template: String, val open: Boolean)

private class SubmissionError(message: String, val status: Int) : IOException(message)

class StudentScanViewModel(app: Application) : AndroidViewModel(app) {
    private val receipts = app.getSharedPreferences("student_submission_receipts", 0)
    private var generation = 0
    private var draft: JSONObject? = null
    var round by mutableStateOf<StudentRound?>(null); private set
    var score by mutableStateOf<Double?>(null); private set
    var status by mutableStateOf("not_submitted"); private set
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf(""); private set
    var canResend by mutableStateOf(false); private set
    var triedPhoto by mutableStateOf(false); private set

    private fun receipt(roundId: String): String = receipts.getString(roundId, null) ?: ByteArray(24)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
        .also { receipts.edit().putString(roundId, it).apply() }

    fun reset() {
        generation++
        round = null; score = null; status = "not_submitted"
        busy = false; error = ""; draft = null; canResend = false; triedPhoto = false
    }

    fun join(qr: String) {
        val roundId = omrQr.matchEntire(qr)?.groupValues?.get(1) ?: return
        if (busy || round != null) return
        refresh(roundId)
    }

    fun refreshScore() { round?.id?.let(::refresh) }

    private fun refresh(roundId: String) {
        if (busy) return
        val token = generation
        val payload = JSONObject().put("receipt", receipt(roundId))
        busy = true; error = ""
        viewModelScope.launch {
            try {
                val reply = withContext(Dispatchers.IO) { request(roundId, "status", payload) }
                if (token != generation) return@launch
                val template = reply.getString("template")
                if (template !in setOf("current", "cv1239")) throw IOException("Mẫu phiếu chưa được hỗ trợ.")
                round = StudentRound(roundId, reply.getString("exam"), reply.getString("className"), template, reply.getBoolean("open"))
                updateOutcome(reply)
            } catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { if (generation == token) error = friendly(failure) }
            finally { if (generation == token) busy = false }
        }
    }

    fun takePhoto(capture: ImageCapture) {
        val session = round ?: return
        if (busy || !session.open || status != "not_submitted") return
        val app = getApplication<Application>()
        val photo = try { File.createTempFile("student-sheet-", ".jpg", app.cacheDir) }
        catch (failure: IOException) { error = "Không tạo được ảnh chụp. Hãy thử lại."; return }
        val token = generation
        busy = true; triedPhoto = true; error = ""; draft = null; canResend = false
        try {
            capture.takePicture(ImageCapture.OutputFileOptions.Builder(photo).build(), app.mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onError(exception: ImageCaptureException) {
                        photo.delete()
                        if (generation == token) { busy = false; error = "Không chụp được ảnh. Hãy thử lại." }
                    }

                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        if (generation != token) { photo.delete(); return }
                        viewModelScope.launch {
                            try {
                                val recognized = withContext(Dispatchers.IO) {
                                    val module = Python.getInstance().getModule("student_bridge")
                                    JSONObject(module.callAttr("recognize", photo.absolutePath, session.template).toString())
                                }
                                if (generation != token) return@launch
                                val issue = recognized.optString("error")
                                if (issue.isNotBlank()) throw SubmissionError(issue, 422)
                                draft = recognized.put("receipt", receipt(session.id))
                                deliver(session.id, token, recognized)
                            } catch (failure: CancellationException) { throw failure }
                            catch (failure: Exception) { if (generation == token) error = friendly(failure) }
                            finally { photo.delete(); if (generation == token) busy = false }
                        }
                    }
                })
        } catch (failure: RuntimeException) {
            photo.delete(); busy = false; error = "Không chụp được ảnh. Hãy thử lại."
        }
    }

    fun resend() {
        val session = round ?: return
        val payload = draft ?: return
        if (busy) return
        val token = generation
        busy = true; error = ""; canResend = false
        viewModelScope.launch {
            try { deliver(session.id, token, payload) }
            catch (failure: CancellationException) { throw failure }
            finally { if (generation == token) busy = false }
        }
    }

    private suspend fun deliver(roundId: String, token: Int, payload: JSONObject) {
        try {
            val result = withContext(Dispatchers.IO) { request(roundId, "submit", payload) }
            if (generation != token) return
            draft = null; canResend = false
            updateOutcome(result)
        } catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) {
            if (generation != token) return
            canResend = failure !is SubmissionError || failure.status >= 500
            if (!canResend) draft = null
            if (failure is SubmissionError && failure.status == 409 && failure.message?.contains("ngừng nhận") == true) {
                round = round?.copy(open = false)
            }
            error = friendly(failure)
        }
    }

    private fun updateOutcome(reply: JSONObject) {
        val state = reply.getString("status")
        if (state !in setOf("not_submitted", "graded", "review")) throw IOException("Trạng thái nộp không hợp lệ.")
        val total = if (state == "graded") reply.getDouble("score") else null
        if (total != null && !(total in 0.0..10.0)) throw IOException("Điểm không hợp lệ.")
        score = total
        status = state
    }

    private fun request(roundId: String, action: String, payload: JSONObject): JSONObject {
        val origin = BuildConfig.STUDENT_WEB_ORIGIN
        if (origin.isBlank()) throw SubmissionError("Bản cài đặt này chưa có địa chỉ web OMR.", 503)
        val connection = URL("$origin/api/student-grading?route=%2Fstudent%2F$roundId%2F$action").openConnection() as HttpURLConnection
        try {
            val data = payload.toString().toByteArray(Charsets.UTF_8)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 40_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (code !in 200..299 || json == null) {
                throw SubmissionError(json?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "Chưa kết nối được nơi nhận phiếu.", code)
            }
            return json
        } finally { connection.disconnect() }
    }

    private fun friendly(failure: Exception): String = when (failure) {
        is SubmissionError -> failure.message.orEmpty()
        is IOException -> "Đường truyền bị gián đoạn. Hãy thử lại."
        else -> "Chưa xử lý được phiếu. Hãy thử lại."
    }
}

@Composable
fun StudentScanScreen(onBack: () -> Unit, vm: StudentScanViewModel = viewModel()) {
    val context = LocalContext.current
    val session = vm.round
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var permission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var cameraError by remember { mutableStateOf("") }
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it }
    val leave = { vm.reset(); onBack() }
    BackHandler(onBack = leave)

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = leave) { Text("‹  Đăng nhập") }
        Text(session?.title ?: "Chấm phiếu cho học sinh", style = MaterialTheme.typography.headlineSmall)
        if (session != null) Text(session.className, style = MaterialTheme.typography.bodyMedium)
        if (vm.error.isNotBlank()) Text(vm.error, color = MaterialTheme.colorScheme.error)
        if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())

        when {
            vm.status == "graded" -> Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Đã nộp bài", style = MaterialTheme.typography.titleMedium)
                    val formatted = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).apply { maximumFractionDigits = 2 }
                    Text("${formatted.format(vm.score ?: 0.0)} / 10", style = MaterialTheme.typography.displaySmall)
                }
            }
            vm.status == "review" -> {
                Text("Đã nộp phiếu. Đang chờ giáo viên xác nhận điểm.")
                Text("Có thể quét lại cùng mã QR trên điện thoại này để xem điểm.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = vm::refreshScore, enabled = !vm.busy) { Text("Kiểm tra điểm") }
            }
            BuildConfig.STUDENT_WEB_ORIGIN.isBlank() -> Text("Bản cài đặt này chưa có địa chỉ web OMR. Hãy liên hệ giáo viên.")
            session != null && !session.open -> {
                Text("Đợt này đã ngừng nhận phiếu.")
                OutlinedButton(onClick = vm::reset) { Text("Quét mã QR khác") }
            }
            !permission -> {
                Text("Cho phép camera để quét QR và chụp phiếu.")
                Button(onClick = { permissionRequest.launch(Manifest.permission.CAMERA) }) { Text("Cho phép camera") }
            }
            cameraError.isNotBlank() -> Text(cameraError, color = MaterialTheme.colorScheme.error)
            session == null && vm.busy -> Text("Đang mở bài kiểm tra…")
            session == null && vm.error.isNotBlank() -> OutlinedButton(onClick = vm::reset) { Text("Quét lại mã QR") }
            else -> {
                val scanningQr = session == null
                Text(if (scanningQr) "Đưa mã QR giáo viên chiếu vào khung." else "Đưa cả bốn góc phiếu vào khung rồi chụp.")
                key(scanningQr) {
                    StudentCamera(scanningQr, Modifier.weight(1f).fillMaxWidth(), vm::join,
                        onCapture = { capture = it }, onError = { cameraError = it })
                }
                if (!scanningQr) {
                    if (vm.canResend) Button(onClick = vm::resend, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Gửi lại phiếu") }
                    Button(onClick = { capture?.let(vm::takePhoto) }, enabled = capture != null && !vm.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(if (vm.busy) "Đang đọc và gửi phiếu…" else if (vm.triedPhoto) "Chụp lại" else "Chụp phiếu")
                    }
                }
            }
        }
    }
}

@Composable
private fun StudentCamera(scanningQr: Boolean, modifier: Modifier, onQr: (String) -> Unit,
                          onCapture: (ImageCapture?) -> Unit, onError: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val qrCallback by rememberUpdatedState(onQr)
    val captureCallback by rememberUpdatedState(onCapture)
    val errorCallback by rememberUpdatedState(onError)
    val view = remember { PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FIT_CENTER
    } }
    DisposableEffect(view, owner, scanningQr) {
        val executor = Executors.newSingleThreadExecutor()
        val finder = QRCodeReader()
        val accepted = AtomicBoolean()
        var lastScan = 0L
        val camera = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var disposed = false
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
        val analysis = if (scanningQr) ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build() else null
        val capture = if (scanningQr) null else ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(2560, 1920), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build())
            .build()
        analysis?.setAnalyzer(executor) { frame ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (!accepted.get() && now - lastScan >= 120) {
                    lastScan = now
                    val value = qrText(frame, finder)
                    if (value != null && omrQr.matches(value) && accepted.compareAndSet(false, true)) {
                        view.post { if (!disposed) qrCallback(value) }
                    }
                }
            } finally { frame.close() }
        }
        camera.addListener({
            view.post {
                if (!disposed) try {
                    provider = camera.get()
                    val rotation = view.display?.rotation ?: AndroidSurface.ROTATION_0
                    capture?.targetRotation = rotation
                    val group = UseCaseGroup.Builder().addUseCase(preview)
                    if (analysis != null) group.addUseCase(analysis)
                    if (capture != null) group.addUseCase(capture)
                    view.viewPort?.let { group.setViewPort(it) }
                    provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group.build())
                    captureCallback(capture)
                } catch (error: Exception) { errorCallback("Không mở được camera sau. Hãy mở lại màn hình chấm phiếu.") }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            captureCallback(null)
            analysis?.clearAnalyzer()
            provider?.unbind(*listOfNotNull(preview, analysis, capture).toTypedArray())
            executor.shutdown()
        }
    }
    BoxWithConstraints(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * CameraScanConfig.PREVIEW_ASPECT)
        Box(Modifier.width(width).height(width / CameraScanConfig.PREVIEW_ASPECT).clipToBounds(), contentAlignment = Alignment.Center) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
            Box(Modifier.fillMaxWidth(if (scanningQr) .70f else .88f)
                .aspectRatio(if (scanningQr) 1f else CameraScanConfig.A4_ASPECT)
                .border(2.dp, if (scanningQr) Color.White else Color(0xFF00E676), MaterialTheme.shapes.small))
        }
    }
}

private fun qrText(frame: ImageProxy, reader: QRCodeReader): String? {
    val luminance = frame.planes.first()
    val width = frame.width
    val height = frame.height
    val bytes = ByteArray(width * height)
    val buffer = luminance.buffer.duplicate()
    val start = buffer.position()
    return try {
        for (row in 0 until height) {
            val offset = start + row * luminance.rowStride
            if (luminance.pixelStride == 1) {
                buffer.position(offset)
                buffer.get(bytes, row * width, width)
            } else for (column in 0 until width) {
                bytes[row * width + column] = buffer.get(offset + column * luminance.pixelStride)
            }
        }
        val source = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (failure: ReaderException) { null }
    catch (failure: RuntimeException) { null }
}
