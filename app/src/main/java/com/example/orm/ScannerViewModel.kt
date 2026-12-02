package com.example.orm

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ScannerViewModel(app: Application) : AndroidViewModel(app) {
    val worker = Executors.newSingleThreadExecutor()
    private val firebaseWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger()
    private lateinit var bridge: PyObject
    private lateinit var scanner: PyObject
    val directory = File(app.filesDir, "omr").apply { mkdirs() }
    var ready by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var message by mutableStateOf("Đang khởi tạo bộ đọc OMR…")
    var result by mutableStateOf<JSONObject?>(null); private set
    var gridPath by mutableStateOf<String?>(null); private set
    var capturedPreview by mutableStateOf<Bitmap?>(null); private set
    var exam by mutableStateOf("")
    var subject by mutableStateOf("Toán")
    var track by mutableStateOf("Khoa học máy tính")
    var code by mutableStateOf("")
    var keyText by mutableStateOf<String?>(null)
    var keyRevision = -1
    private var openedKey: JSONObject? = null
    var pendingExport = ""
    var diagnosticPath: String? = null; private set
    var diagnosticStatus by mutableStateOf(""); private set
    @Volatile var scanning = false
    @Volatile private var manualRequested = false
    @Volatile private var studentCaptureHandler: ((JSONObject) -> Unit)? = null
    private var studentSheetTemplate: String? = null
    var studentScanReady by mutableStateOf(false); private set
    var manualPending by mutableStateOf(false); private set
    private val isProcessing = java.util.concurrent.atomic.AtomicBoolean(false)
    private var yBuffer: ByteArray? = null
    private var previewYBuffer: ByteArray? = null
    private var previewRowScratch: ByteArray? = null
    private val motionMonitor = HandMotionMonitor(app)
    private var autoRetryCount = 0
    private val maxAutoRetries = 2
    private var lastFocusNudgeNs = 0L
    private var hadSheetInFrame = false
    var focusRequestTrigger by mutableStateOf(0); private set
    var focusTargetNorm by mutableStateOf<Pair<Float, Float>?>(null); private set
    var overlayCorners by mutableStateOf<List<Float>?>(null); private set
    var overlayHits by mutableStateOf<List<Float?>>(emptyList()); private set
    var overlayState by mutableStateOf(""); private set
    var overlayAspect by mutableStateOf(0f); private set
    private val prefs = app.getSharedPreferences("scan", 0)
    var sheetTemplate by mutableStateOf(prefs.getString("sheet_template", "current") ?: "current"); private set

    private var firebaseRepository: FirebaseRepository? = null
    private var profileListener: ListenerRegistration? = null
    var firebaseConfigured by mutableStateOf(false); private set
    var firebaseUser by mutableStateOf<FirebaseUser?>(null); private set
    var profileDisplayName by mutableStateOf(""); private set
    var schoolId by mutableStateOf(""); private set
    var authMessage by mutableStateOf(""); private set
    var authBusy by mutableStateOf(false); private set
    var accessRequestBusy by mutableStateOf(false); private set
    var accessBlocked by mutableStateOf(""); private set
    var pendingSchoolId by mutableStateOf(""); private set
    var pendingSubjects by mutableStateOf<List<String>>(emptyList()); private set
    var allowedSubjects by mutableStateOf<List<String>>(emptyList()); private set
    var approvalNotice by mutableStateOf<String?>(null); private set
    var yearOptions by mutableStateOf<List<RemoteOption>>(emptyList()); private set
    var gradeOptions by mutableStateOf<List<RemoteOption>>(emptyList()); private set
    var classOptions by mutableStateOf<List<RemoteOption>>(emptyList()); private set
    var examOptions by mutableStateOf<List<RemoteOption>>(emptyList()); private set
    var folderOptionsLoading by mutableStateOf(false); private set
    var answerKeyOptions by mutableStateOf<List<JSONObject>>(emptyList()); private set
    var selectedAnswerKeyId by mutableStateOf(""); private set
    var answerKeysLoading by mutableStateOf(false); private set
    var answerKeyListError by mutableStateOf<String?>(null); private set
    var academicYearId by mutableStateOf(prefs.getString("year_id", "") ?: ""); private set
    var academicYear by mutableStateOf(prefs.getString("year_name", "") ?: ""); private set
    var gradeId by mutableStateOf(prefs.getString("grade_id", "") ?: ""); private set
    var gradeName by mutableStateOf(prefs.getString("grade_name", "") ?: ""); private set
    var classId by mutableStateOf(prefs.getString("class_id", "") ?: ""); private set
    var className by mutableStateOf(prefs.getString("class_name", "") ?: ""); private set
    var examId by mutableStateOf(prefs.getString("exam_id", "") ?: ""); private set
    var syncMessage by mutableStateOf("")

    init {
        exam = prefs.getString("exam", "Bài kiểm tra 1")!!
        subject = prefs.getString("subject", "Toán")!!
        track = prefs.getString("track", "Khoa học máy tính")!!
        try {
            firebaseConfigured = FirebaseApp.getApps(app).isNotEmpty()
            if (firebaseConfigured) {
                val auth = FirebaseAuth.getInstance()
                firebaseRepository = FirebaseRepository(auth, FirebaseFirestore.getInstance())
                firebaseUser = auth.currentUser
                firebaseUser?.let { connectAccount(it) }
            }
        } catch (e: Exception) {
            firebaseConfigured = false
            authMessage = "Không khởi tạo được Firebase: ${e.message}"
        }
        worker.execute {
            try {
                bridge = Python.getInstance().getModule("android_bridge")
                scanner = bridge.callAttr("Scanner", directory.absolutePath)
                scanner.callAttr("set_template", sheetTemplate)
                main.post { ready = true; scanning = true; message = "Đưa toàn bộ phiếu vào camera." }
            } catch (e: Exception) { main.post { message = "Không khởi tạo được OMR: ${e.message}" } }
        }
    }

fun signIn(email: String, password: String) {
        val auth = if (firebaseConfigured) FirebaseAuth.getInstance() else null
        if (auth == null) { authMessage = "App chưa được cấu hình Firebase."; return }
        if (email.isBlank() || password.isBlank()) { authMessage = "Nhập email và mật khẩu."; return }
        authBusy = true
        authMessage = ""
        firebaseWorker.execute {
            try {
                val user = Tasks.await(auth.signInWithEmailAndPassword(email.trim(), password), 25, TimeUnit.SECONDS)
                    .user ?: error("Không nhận được tài khoản sau khi đăng nhập.")
                main.post { connectAccount(user) }
            } catch (e: Exception) {
                main.post { authBusy = false; authMessage = friendlyAuthError(e) }
            }
        }
    }

    fun register(displayName: String, email: String, password: String, school: String, subjects: List<String>) {
        val auth = if (firebaseConfigured) FirebaseAuth.getInstance() else null
        if (auth == null) { authMessage = "App chưa được cấu hình Firebase."; return }
        if (displayName.isBlank() || email.isBlank() || password.length < 6) {
            authMessage = "Nhập họ tên, email và mật khẩu có ít nhất 6 ký tự."
            return
        }
        val requestedSchool = school.trim()
        val selected = teachingSubjectIds.keys.filter(subjects::contains)
        if (requestedSchool.isBlank() || '/' in requestedSchool || selected.isEmpty()) {
            authMessage = "Nhập mã trường hợp lệ và chọn ít nhất một môn bạn dạy."
            return
        }
        authBusy = true
        authMessage = ""
        firebaseWorker.execute {
            try {
                val user = Tasks.await(auth.createUserWithEmailAndPassword(email.trim(), password), 25, TimeUnit.SECONDS)
                    .user ?: error("Không nhận được tài khoản sau khi đăng ký.")
                val request = UserProfileChangeRequest.Builder().setDisplayName(displayName.trim()).build()
                Tasks.await(user.updateProfile(request), 25, TimeUnit.SECONDS)
                main.post {
                    connectAccount(user)
                    sendAccessRequest(requestedSchool, selected)
                }
            } catch (e: Exception) {
                val created = auth.currentUser
                main.post {
                    if (created != null) {
                        connectAccount(created)
                        rememberPendingRequest(created.uid, requestedSchool, selected)
                    } else authBusy = false
                    authMessage = friendlyAuthError(e)
                }
            }
        }
    }

    private fun rememberPendingRequest(uid: String, school: String, subjects: List<String>) {
        pendingSchoolId = school
        pendingSubjects = subjects
        prefs.edit().putString("pending-school:$uid", school)
            .putStringSet("pending-subjects:$uid", subjects.toSet()).apply()
    }

    fun sendAccessRequest(school: String, subjects: List<String>) {
        val user = firebaseUser ?: return
        val repository = firebaseRepository ?: return
        val requestedSchool = school.trim()
        val selected = teachingSubjectIds.keys.filter(subjects::contains)
        if (requestedSchool.isBlank() || '/' in requestedSchool || selected.isEmpty()) {
            authMessage = "Nhập mã trường hợp lệ và chọn ít nhất một môn bạn dạy."
            return
        }
        rememberPendingRequest(user.uid, requestedSchool, selected)
        accessRequestBusy = true
        authMessage = ""
        firebaseWorker.execute {
            val outcome = runCatching {
                repository.requestAccess(user, requestedSchool, selected.map(teachingSubjectIds::getValue))
            }
            main.post {
                if (firebaseUser?.uid != user.uid) return@post
                accessRequestBusy = false
                authMessage = outcome.fold(
                    onSuccess = { "Đã gửi yêu cầu. Ứng dụng sẽ báo khi quản trị viên duyệt." },
                    onFailure = { it.cause?.message ?: it.message ?: "Không gửi được yêu cầu." },
                )
            }
        }
    }

    fun saveTeachingSubjects(subjects: List<String>) {
        val user = firebaseUser ?: return
        val repository = firebaseRepository ?: return
        val selected = teachingSubjectIds.keys.filter(subjects::contains)
        if (selected.isEmpty()) return
        accessRequestBusy = true
        authMessage = ""
        firebaseWorker.execute {
            val outcome = runCatching { repository.saveTeachingSubjects(user.uid, selected.map(teachingSubjectIds::getValue)) }
            main.post {
                if (firebaseUser?.uid != user.uid) return@post
                accessRequestBusy = false
                outcome.exceptionOrNull()?.let { authMessage = it.cause?.message ?: "Không lưu được môn học." }
            }
        }
    }

    fun refreshAccess() {
        firebaseUser?.let { observeProfile(it) }
    }

    fun dismissApproval() {
        val uid = firebaseUser?.uid ?: return
        approvalNotice?.let { prefs.edit().putString("approval-seen:$uid", it).apply() }
        approvalNotice = null
    }


    fun resetPassword(email: String) {
        val auth = if (firebaseConfigured) FirebaseAuth.getInstance() else null
        if (auth == null || email.isBlank()) { authMessage = "Nhập email để đặt lại mật khẩu."; return }
        authBusy = true
        firebaseWorker.execute {
            try {
                Tasks.await(auth.sendPasswordResetEmail(email.trim()), 25, TimeUnit.SECONDS)
                main.post { authBusy = false; authMessage = "Đã gửi email đặt lại mật khẩu." }
            } catch (e: Exception) { main.post { authBusy = false; authMessage = friendlyAuthError(e) } }
        }
    }

    fun clearAuthMessage() { authMessage = "" }

    fun signOut() {
        profileListener?.remove()
        profileListener = null
        firebaseRepository?.signOut()
        firebaseUser = null
        schoolId = ""
        profileDisplayName = ""
        allowedSubjects = emptyList()
        approvalNotice = null
        accessBlocked = ""
        accessRequestBusy = false
        yearOptions = emptyList(); gradeOptions = emptyList(); classOptions = emptyList(); examOptions = emptyList()
        folderOptionsLoading = false
        authMessage = ""
        reset()
    }

private fun connectAccount(user: FirebaseUser) {
        firebaseUser = user
        schoolId = ""
        profileDisplayName = user.displayName ?: user.email.orEmpty()
        accessBlocked = ""
        allowedSubjects = emptyList()
        pendingSchoolId = prefs.getString("pending-school:${user.uid}", "").orEmpty()
        pendingSubjects = teachingSubjectIds.keys.filter { it in prefs.getStringSet("pending-subjects:${user.uid}", emptySet()).orEmpty() }
        authMessage = ""
        observeProfile(user)
    }

    private fun observeProfile(user: FirebaseUser) {
        profileListener?.remove()
        authBusy = true
        var deletionStarted = false
        profileListener = firebaseRepository?.watchProfile(user.uid) { profile, error ->
            if (firebaseUser?.uid != user.uid) return@watchProfile
            authBusy = false
            if (error != null) {
                schoolId = ""
                authMessage = friendlyAuthError(error)
                return@watchProfile
            }
            profileDisplayName = profile?.get("displayName") as? String ?: user.displayName ?: user.email.orEmpty()
            val school = profile?.get("schoolId") as? String
            val role = profile?.get("role") as? String
            val status = profile?.get("status") as? String
            deletionStarted = deletionStarted || status == "deleting"
            if (profile == null && deletionStarted) {
                prefs.edit().remove("approval-seen:${user.uid}").remove("pending-school:${user.uid}")
                    .remove("pending-subjects:${user.uid}").apply()
                signOut()
                authMessage = "Quản trị viên đã xóa tài khoản này."
                return@watchProfile
            }
            accessBlocked = when {
                status == "deleting" -> "Quản trị viên đang xóa tài khoản này."
                role == "suspended" || status == "revoked" -> "Quyền truy cập đã bị thu hồi. Hãy liên hệ quản trị viên."
                role == "admin" -> "Tài khoản quản trị dùng trang web OMR để duyệt giáo viên."
                else -> ""
            }
            if (school.isNullOrBlank() || role != "teacher" || status != "active") {
                schoolId = ""
                allowedSubjects = emptyList()
                approvalNotice = null
                return@watchProfile
            }
            val subjectIds = (profile?.get("subjects") as? List<*>).orEmpty()
            val choices = teachingSubjectIds.filterValues { it in subjectIds }.keys.toList()
            val reload = schoolId != school || allowedSubjects != choices
            schoolId = school
            allowedSubjects = choices
            if (choices.isNotEmpty() && subject !in choices) subject = choices.first()
            val approvedAt = profile?.get("approved_at") as? String
            approvalNotice = approvedAt?.takeUnless { it == prefs.getString("approval-seen:${user.uid}", "") }
            if (reload && choices.isNotEmpty()) loadYears()
        }
    }


    private fun friendlyAuthError(error: Exception): String {
        val text = error.cause?.message ?: error.message.orEmpty()
        return when {
            "email_already_in_use" in text.lowercase() -> "Email này đã có tài khoản. Hãy đăng nhập hoặc đặt lại mật khẩu."
            "weak_password" in text.lowercase() -> "Mật khẩu cần có ít nhất 6 ký tự."
            "invalid_email" in text.lowercase() -> "Email chưa đúng định dạng."
            "network" in text.lowercase() || "unavailable" in text.lowercase() -> "Không kết nối được Firebase. Kiểm tra mạng rồi thử lại."
            "credential" in text.lowercase() || "password" in text.lowercase() || "user" in text.lowercase() -> "Email hoặc mật khẩu chưa chính xác."
            else -> text.ifBlank { "Không xử lý được yêu cầu đăng nhập." }
        }
    }

    private fun loadYears() {
        val school = schoolId
        if (school.isBlank()) return
        folderOptionsLoading = true
        firebaseWorker.execute {
            try {
                val options = firebaseRepository?.years(school).orEmpty()
                main.post {
                    folderOptionsLoading = false
                    yearOptions = options
                    val preferred = options.find { it.id == academicYearId } ?: options.firstOrNull()
                    if (preferred == null) {
                        academicYearId = ""; academicYear = ""
                        gradeOptions = emptyList(); classOptions = emptyList(); examOptions = emptyList()
                        syncMessage = "Chưa có năm học. Hãy tạo dữ liệu lớp học trên web trước."
                    } else selectYear(preferred.id)
                }
            } catch (e: Exception) { main.post { folderOptionsLoading = false; syncMessage = friendlyAuthError(e) } }
        }
    }

    fun selectYear(id: String) {
        val selected = yearOptions.find { it.id == id } ?: return
        academicYearId = selected.id; academicYear = selected.name
        gradeId = ""; gradeName = ""; classId = ""; className = ""; examId = ""; exam = ""
        gradeOptions = emptyList(); classOptions = emptyList(); examOptions = emptyList()
        folderOptionsLoading = true
        saveContextPreferences()
        val school = schoolId
        firebaseWorker.execute {
            try {
                val options = firebaseRepository?.grades(school, selected.id).orEmpty()
                main.post {
                    if (academicYearId != selected.id) return@post
                    folderOptionsLoading = false
                    gradeOptions = options
                    val preferred = options.find { it.id == prefs.getString("grade_id", "") } ?: options.firstOrNull()
                    if (preferred != null) selectGrade(preferred.id)
                    else syncMessage = "Chưa có khối trong năm học này."
                }
            } catch (e: Exception) { main.post { folderOptionsLoading = false; syncMessage = friendlyAuthError(e) } }
        }
    }

    fun selectGrade(id: String) {
        val selected = gradeOptions.find { it.id == id } ?: return
        gradeId = selected.id; gradeName = selected.name
        classId = ""; className = ""; examId = ""; exam = ""
        classOptions = emptyList(); examOptions = emptyList()
        folderOptionsLoading = true
        saveContextPreferences()
        val school = schoolId; val year = academicYearId
        firebaseWorker.execute {
            try {
                val options = firebaseRepository?.classes(school, year, selected.id).orEmpty()
                main.post {
                    if (gradeId != selected.id || academicYearId != year) return@post
                    folderOptionsLoading = false
                    classOptions = options
                    val preferred = options.find { it.id == prefs.getString("class_id", "") } ?: options.firstOrNull()
                    if (preferred != null) selectClass(preferred.id)
                    else syncMessage = "Chưa có lớp trong khối này."
                }
            } catch (e: Exception) { main.post { folderOptionsLoading = false; syncMessage = friendlyAuthError(e) } }
        }
    }

    fun selectClass(id: String) {
        val selected = classOptions.find { it.id == id } ?: return
        classId = selected.id; className = selected.name
        examId = ""; exam = ""; examOptions = emptyList()
        saveContextPreferences()
        loadExams()
    }

    fun selectSubject(value: String) {
        if (subject == value || value !in allowedSubjects) return
        subject = value
        examId = ""; exam = ""; examOptions = emptyList()
        prefs.edit().putString("subject", subject).apply()
        loadExams()
    }

    private fun loadExams() {
        if (schoolId.isBlank() || academicYearId.isBlank() || gradeId.isBlank() || classId.isBlank()) {
            folderOptionsLoading = false
            return
        }
        val context = AnswerContext(schoolId, academicYearId, academicYear, gradeId, gradeName,
            classId, className, subject, "", "")
        folderOptionsLoading = true
        firebaseWorker.execute {
            try {
                val options = firebaseRepository?.exams(context).orEmpty()
                main.post {
                    if (classId != context.classId || subject != context.subject) return@post
                    folderOptionsLoading = false
                    examOptions = options
                    val preferred = options.find { it.id == prefs.getString("exam_id", "") } ?: options.firstOrNull()
                    if (preferred != null) selectExam(preferred.id)
                    else syncMessage = "Chưa có bài kiểm tra môn $subject trong lớp $className."
                }
            } catch (e: Exception) {
                main.post {
                    if (classId == context.classId && subject == context.subject) folderOptionsLoading = false
                    syncMessage = friendlyAuthError(e)
                }
            }
        }
    }

    fun selectExam(id: String) {
        val selected = examOptions.find { it.id == id } ?: return
        examId = selected.id; exam = selected.name
        saveContextPreferences()
    }

    fun createExam(requestedName: String, onCreated: (RemoteOption) -> Unit = {}) {
        val name = requestedName.trim()
        if (name.isBlank()) { message = "Nhập tên bài kiểm tra."; return }
        if (schoolId.isBlank() || academicYearId.isBlank() || gradeId.isBlank() || classId.isBlank() || subject !in allowedSubjects) {
            message = "Chọn năm học, khối, lớp và môn trước khi thêm bài kiểm tra."
            return
        }
        if (examOptions.any { it.name.equals(name, ignoreCase = true) }) {
            message = "Bài kiểm tra này đã có trong thư mục."
            return
        }
        val repository = firebaseRepository ?: run { message = "Firebase chưa sẵn sàng."; return }
        val uid = firebaseUser?.uid ?: run { message = "Đăng nhập trước khi thêm bài kiểm tra."; return }
        val context = AnswerContext(
            schoolId, academicYearId, academicYear, gradeId, gradeName, classId, className, subject, "", "",
        )
        busy = true
        message = ""
        firebaseWorker.execute {
            try {
                val created = repository.createExam(context, name, uid)
                main.post {
                    busy = false
                    if (schoolId != context.schoolId || academicYearId != context.yearId ||
                        gradeId != context.gradeId || classId != context.classId || subject != context.subject) return@post
                    examOptions = (examOptions.filterNot { it.id == created.id } + created)
                        .sortedBy { it.name.lowercase(Locale.ROOT) }
                    selectExam(created.id)
                    message = "Đã thêm bài kiểm tra “${created.name}”. Bạn có thể tạo mã đề bên dưới."
                    onCreated(created)
                }
            } catch (error: Exception) {
                main.post {
                    busy = false
                    message = error.cause?.message ?: error.message ?: "Không thêm được bài kiểm tra."
                }
            }
        }
    }

    private fun saveContextPreferences() {
        prefs.edit().putString("year_id", academicYearId).putString("year_name", academicYear)
            .putString("grade_id", gradeId).putString("grade_name", gradeName)
            .putString("class_id", classId).putString("class_name", className)
            .putString("exam_id", examId).putString("exam", exam)
            .putString("subject", subject).putString("track", track).apply()
    }

    fun answerContextOrNull(): AnswerContext? {
        if (schoolId.isBlank() || academicYearId.isBlank() || gradeId.isBlank() || classId.isBlank() || examId.isBlank() || subject !in allowedSubjects) return null
        return AnswerContext(schoolId, academicYearId, academicYear, gradeId, gradeName, classId, className, subject, examId, exam)
    }

    fun canManageFolder(kind: FolderKind) = schoolId.isNotBlank() && academicYearId.isNotBlank() &&
        (kind == FolderKind.GRADE || gradeId.isNotBlank())

    fun updateFolder(kind: FolderKind, entry: RemoteOption?, requestedName: String?) {
        if (busy || !canManageFolder(kind) || (entry == null && requestedName == null)) return
        val repository = firebaseRepository ?: return
        val uid = firebaseUser?.uid ?: return
        val name = requestedName?.trim()
        val options = if (kind == FolderKind.GRADE) gradeOptions else classOptions
        if (name != null && (!name.any(Char::isLetterOrDigit) || options.any {
                it.id != entry?.id && it.name.equals(name, ignoreCase = true)
            })) {
            message = "Nhập tên hợp lệ, chưa được sử dụng ở cấp này."
            return
        }
        val school = schoolId
        val year = academicYearId
        val grade = gradeId
        val gradePath = "schools/$school/academicYears/$year/grades"
        val path = if (kind == FolderKind.GRADE) gradePath else "$gradePath/$grade/classes"
        busy = true
        firebaseWorker.execute {
            try {
                val saved = if (name != null) repository.saveFolder(path, entry?.id, name, uid) else {
                    repository.removeFolder(path, requireNotNull(entry).id, uid)
                    null
                }
                main.post {
                    busy = false
                    if (schoolId != school || academicYearId != year || (kind == FolderKind.CLASS && gradeId != grade)) return@post
                    val updated = (options.filterNot { it.id == entry?.id } + listOfNotNull(saved)).sortedBy { it.name.lowercase() }
                    if (kind == FolderKind.GRADE) {
                        gradeOptions = updated
                        if (entry == null && saved != null) selectGrade(saved.id)
                        else if (gradeId == entry?.id) {
                            if (saved == null) selectYear(year)
                            else { gradeName = saved.name; saveContextPreferences() }
                        }
                    } else {
                        classOptions = updated
                        if (entry == null && saved != null) selectClass(saved.id)
                        else if (classId == entry?.id) {
                            if (saved == null) selectGrade(grade)
                            else { className = saved.name; saveContextPreferences() }
                        }
                    }
                    message = if (saved == null) "Đã xóa ${entry?.name} khỏi danh sách." else "Đã lưu ${saved.name}."
                }
            } catch (error: Exception) {
                main.post { busy = false; message = error.cause?.message ?: error.message ?: "Không cập nhật được thư mục." }
            }
        }
    }

    fun loadAnswerKeys() {
        answerKeyListError = null
        val context = answerContextOrNull() ?: run {
            answerKeyOptions = emptyList()
            selectedAnswerKeyId = ""
            answerKeysLoading = false
            return
        }
        answerKeyOptions = emptyList()
        selectedAnswerKeyId = ""
        answerKeysLoading = true
        firebaseWorker.execute {
            try {
                val remote = firebaseRepository?.answerKeys(context).orEmpty()
                    .sortedWith(compareBy<JSONObject>({ it.optString("code") }, { it.optString("track") }))
                main.post {
                    if (answerContextOrNull() != context) return@post
                    answerKeyOptions = remote
                    answerKeysLoading = false
                    syncMessage = if (remote.isEmpty()) "Chưa có mã đề cho ngữ cảnh đang chọn."
                    else "Đã tải ${remote.size} mã đề đã tạo."
                }
            } catch (e: Exception) {
                main.post {
                    if (answerContextOrNull() != context) return@post
                    answerKeyOptions = emptyList()
                    answerKeysLoading = false
                    val errorMessage = "Không tải được danh sách mã đề: ${friendlyAuthError(e)}"
                    answerKeyListError = errorMessage
                    syncMessage = errorMessage
                }
            }
        }
    }

    fun selectAnswerKey(documentId: String) {
        selectedAnswerKeyId = documentId
        val selected = answerKeyOptions.firstOrNull { it.optString("_document_id") == documentId }
        if (subject == "Tin học" && selected?.optString("track").orEmpty().isNotBlank()) {
            track = selected!!.optString("track")
        }
    }

    fun loadSelectedAnswerKey() {
        val context = answerContextOrNull() ?: run { message = "Chọn năm học, khối, lớp và bài kiểm tra trước."; return }
        val selected = answerKeyOptions.firstOrNull { it.optString("_document_id") == selectedAnswerKeyId }
            ?: run { message = "Chọn một mã đề đã tạo trước khi tải."; return }
        val selectedCode = selected.optString("code")
        val selectedTrack = selected.optString("track", track)
        busy = true
        firebaseWorker.execute {
            try {
                val raw = firebaseRepository?.fetchAnswerKey(context, selectedCode, selectedTrack)
                    ?: error("Không tìm thấy đáp án mã $selectedCode trong bài kiểm tra đang chọn.")
                val validated = bridge.callAttr("validate_key_json", raw.toString()).toString()
                val key = JSONObject(validated)
                if (key.has("revision")) bridge.callAttr("cache_key", directory.absolutePath, validated)
                main.post {
                    busy = false
                    code = key.getString("code")
                    if (subject == "Tin học") track = key.optString("track", selectedTrack)
                    keyRevision = key.optInt("revision", 0)
                    openedKey = JSONObject(key.toString()).put("_document_id", selected.optString("_document_id"))
                    keyText = validated
                    message = "Đã tải đáp án mã $selectedCode. Kiểm tra rồi lưu nếu cần thay đổi."
                }
            } catch (e: Exception) {
                main.post { busy = false; message = e.cause?.message ?: e.message ?: "Không tải được đáp án đã chọn." }
            }
        }
    }

    fun deleteAnswerKey(item: JSONObject) {
        val context = answerContextOrNull() ?: return
        val repository = firebaseRepository ?: return
        val id = item.optString("_document_id")
        val code = item.optString("code")
        val track = item.optString("track")
        if (busy || id.isBlank()) return
        busy = true
        firebaseWorker.execute {
            try {
                repository.removeAnswerKey(context, id, item.optInt("revision", 0), item.optString("updated_at"))
                runCatching { clearCachedKey(context, code, track) }
                main.post {
                    busy = false
                    message = "Đã xóa đáp án mã $code."
                    if (answerContextOrNull() == context) loadAnswerKeys()
                }
            } catch (error: Exception) {
                main.post { busy = false; message = error.cause?.message ?: error.message ?: "Không xóa được mã đề." }
            }
        }
    }

    private fun clearCachedKey(context: AnswerContext, code: String, track: String) {
        bridge.callAttr("clear_cached_key", directory.absolutePath, context.examName, context.subject,
            code, track, context.fields().toString())
    }

    fun pause() {
        scanning = false; manualRequested = false; manualPending = false
        worker.execute { if (ready) scanner.callAttr("cancel_pending_capture") }
        // A frozen photo can finish processing after the user lowers/locks the phone.
        if (capturedPreview == null) generation.incrementAndGet()
    }

    fun readNow() {
        if (!ready || busy || manualPending || capturedPreview != null) return
        if (studentSheetTemplate != null && !studentScanReady) return
        manualRequested = true
        manualPending = true
        scanning = true
        diagnosticStatus = ""
        message = "Đang lấy khung camera để đọc phiếu…"
    }

    fun selectSheetTemplate(id: String) {
        if (!ready || busy || id == sheetTemplate || id !in listOf("current", "cv1239")) return
        pause()
        busy = true
        worker.execute {
            try {
                scanner.callAttr("set_template", id)
                main.post {
                    sheetTemplate = id
                    prefs.edit().putString("sheet_template", id).apply()
                    reset()
                }
            } catch (e: Exception) {
                main.post { busy = false; message = "Không tải được mẫu phiếu: ${e.message}" }
            }
        }
    }

    fun reset() {
        pause()
        val token = generation.incrementAndGet()
        clearScanState()
        val studentTemplate = studentSheetTemplate
        busy = studentTemplate != null
        worker.execute {
            try {
                if (ready) {
                    if (studentTemplate == null) scanner.callAttr("reset")
                    else scanner.callAttr("set_template", studentTemplate)
                }
                main.post { if (generation.get() == token) {
                    busy = false
                    scanning = ready
                    studentScanReady = ready && studentTemplate != null
                } }
            } catch (e: Exception) {
                main.post { if (generation.get() == token) {
                    busy = false
                    message = "Không mở được mẫu phiếu. Hãy bấm Quét lại."
                } }
            }
        }
    }

    fun startStudentScan(template: String, onCapture: (JSONObject) -> Unit) {
        if (!ready) return
        studentCaptureHandler = onCapture
        studentSheetTemplate = template
        reset()
    }

    fun stopStudentScan() {
        if (studentCaptureHandler == null) return
        pause()
        generation.incrementAndGet()
        studentCaptureHandler = null
        studentSheetTemplate = null
        clearScanState()
        val teacherTemplate = sheetTemplate
        worker.execute { if (ready) scanner.callAttr("set_template", teacherTemplate) }
    }

    fun setCameraActive(active: Boolean) {
        if (active) motionMonitor.start() else motionMonitor.stop()
    }

    private fun maybeNudgeFocus(cx: Float, cy: Float, force: Boolean = false) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (!force && now - lastFocusNudgeNs < 2_200_000_000L) return
        lastFocusNudgeNs = now
        focusTargetNorm = cx.coerceIn(0.1f, 0.9f) to cy.coerceIn(0.1f, 0.9f)
        focusRequestTrigger++
    }

    private fun clearScanState() {
        busy = false
        studentScanReady = false
        result = null; gridPath = null
        capturedPreview = null
        diagnosticStatus = ""
        overlayCorners = null
        overlayHits = emptyList()
        overlayState = ""
        overlayAspect = 0f
        captureTriggered = false
        autoRetryCount = 0
        hadSheetInFrame = false
        message = "Đưa toàn bộ phiếu vào camera."
    }

    @Volatile private var captureTriggered = false

    /** Runs on CameraX's single analysis executor. Always releases its ImageProxy. */
    fun analyze(frame: ImageProxy) {
        if (!isProcessing.compareAndSet(false, true)) {
            frame.close()
            return
        }
        try {
            if (!scanning || !ready) return
            val began = SystemClock.elapsedRealtimeNanos()
            val token = generation.get()
            val manual = manualRequested
            if (manual) manualRequested = false

            val crop = frame.cropRect
            val cropWidth = crop.width()
            val cropHeight = crop.height()
            val motion = motionMonitor.currentMotion().toDouble()

            // Fast path: send downsampled Y preview (~768px) for tracking and copy full-res only when needed.
            val (preview, scratch) = CameraScanConfig.downsampleYPlane(
                frame, CameraScanConfig.PREVIEW_DETECT_MAX_DIM, previewYBuffer, previewRowScratch)
            previewYBuffer = preview.bytes
            previewRowScratch = scratch

            val previewResponse = JSONObject(scanner.callAttr(
                "observe_preview", preview.bytes, preview.width, preview.height,
                frame.imageInfo.rotationDegrees, frame.imageInfo.timestamp, manual, motion,
            ).toString())

            val response = if (previewResponse.optBoolean("want_full_frame", false)) {
                val packed = CameraScanConfig.packFullYPlane(frame, yBuffer)
                yBuffer = packed
                JSONObject(scanner.callAttr(
                    "submit_full_frame", packed, cropWidth, cropHeight,
                    frame.imageInfo.rotationDegrees, frame.imageInfo.timestamp, manual, motion,
                ).toString())
            } else {
                previewResponse
            }

            val state = response.optString("state", "")
            val shouldCapture = state == "captured" && !captureTriggered
            val triggerManual = manual || response.optJSONObject("capture")?.optString("trigger") == "manual"
            val frozenPreview = if (shouldCapture) {
                BitmapFactory.decodeFile(response.getString("preview_path"))
                    ?: error("Không mở được ảnh vừa giữ.")
            } else null
            if (shouldCapture) {
                captureTriggered = true
                scanning = false
            }
            val frameAspect = if (frame.imageInfo.rotationDegrees % 180 == 0)
                cropWidth.toFloat() / cropHeight else cropHeight.toFloat() / cropWidth

            main.post {
                if (token != generation.get()) return@post
                message = response.optString("message", message)
                overlayState = state
                overlayAspect = frameAspect
                val cornersOpt = response.optJSONArray("corners")
                val hitsOpt = response.optJSONArray("corner_hits")
                overlayHits = if (hitsOpt != null && hitsOpt.length() == 4) {
                    buildList {
                        for (i in 0 until 4) {
                            val point = hitsOpt.optJSONArray(i)
                            add(point?.optDouble(0)?.toFloat())
                            add(point?.optDouble(1)?.toFloat())
                        }
                    }
                } else emptyList()
                if (cornersOpt != null && cornersOpt.length() == 4) {
                    val list = mutableListOf<Float>()
                    for (i in 0 until 4) {
                        val pt = cornersOpt.optJSONArray(i)
                        if (pt != null && pt.length() == 2) {
                            list.add(pt.optDouble(0).toFloat())
                            list.add(pt.optDouble(1).toFloat())
                        }
                    }
                    if (list.size == 8) overlayCorners = list else overlayCorners = null
                } else {
                    overlayCorners = null
                }
                val sheetVisible = state in listOf("locked", "page_detected", "stabilizing")
                if (sheetVisible && !hadSheetInFrame && !shouldCapture) {
                    val c = overlayCorners
                    if (c != null && c.size == 8) {
                        maybeNudgeFocus((c[0] + c[2] + c[4] + c[6]) / 4f, (c[1] + c[3] + c[5] + c[7]) / 4f)
                    } else {
                        maybeNudgeFocus(0.5f, 0.5f)
                    }
                }
                hadSheetInFrame = sheetVisible
                if (shouldCapture) {
                    overlayState = "captured"
                    diagnosticStatus = ""
                    busy = true
                    manualPending = false
                    capturedPreview = frozenPreview
                    message = "Đã giữ ảnh nét nhất — đang đọc phiếu…"
                    val latency = (SystemClock.elapsedRealtimeNanos() - began) / 1_000_000.0
                    android.util.Log.i("OMRCapture", "frozen_ui_ms=$latency size=${cropWidth}x${cropHeight}")
                }
            }
            if (shouldCapture) worker.execute {
                if (token == generation.get()) processCaptured(token, triggerManual)
            }
        } catch (e: Exception) {
            scanning = false
            main.post { manualPending = false; message = "Gặp lỗi: ${e.message}. Bấm Quét lại để thử lại." }
        } finally {
            frame.close()
            isProcessing.set(false)
        }
    }

    /** Process only the retained candidate frames; camera movement cannot change these pixels. */
    private fun processCaptured(token: Int, wasManual: Boolean) {
        try {
            val studentHandler = studentCaptureHandler
            val response = JSONObject(scanner.callAttr("analyze_captured", studentHandler != null).toString())
            main.post {
                if (token != generation.get()) return@post
                busy = false
                manualPending = false; scanning = false
                message = response.optString("message", message)
                val error = response.opt("error")
                val errorCode = (error as? JSONObject)?.optString("code", "").orEmpty()
                diagnosticStatus = when (error) {
                    is JSONObject -> error.optString("code") + ": " + error.optString("message")
                    is String -> error
                    else -> ""
                }
                if (response.optString("state") == "result") {
                    autoRetryCount = 0
                    if (studentHandler != null) {
                        message = "Đã đọc phiếu. Đang gửi kết quả…"
                        studentHandler(response.getJSONObject("submission"))
                        return@post
                    }
                    scanning = false
                    result = response.getJSONObject("result")
                    gridPath = response.getString("grid_path")
                    message = "Đã đọc phiếu. Kiểm tra các ô chưa rõ trước khi dùng kết quả."
                    grade()
                } else if (!wasManual && response.optBoolean("retryable", false) && autoRetryCount < maxAutoRetries) {
                    autoRetryCount++
                    captureTriggered = false
                    capturedPreview = null
                    overlayState = "searching"
                    overlayCorners = null
                    overlayHits = emptyList()
                    hadSheetInFrame = false
                    message = if (errorCode == "image_too_blurry") {
                        maybeNudgeFocus(0.5f, 0.5f, force = true)
                        "Ảnh vừa mờ — đang tự lấy nét lại…"
                    } else {
                        "Ảnh hơi rung — đang tự chụp lại…"
                    }
                    worker.execute {
                        if (token == generation.get()) {
                            scanner.callAttr("continue_scanning")
                            main.post {
                                if (token == generation.get() && capturedPreview == null && result == null && !busy) {
                                    scanning = true
                                }
                            }
                        }
                    }
                } else {
                    autoRetryCount = 0
                    captureTriggered = false
                    overlayState = "searching"
                    overlayCorners = null
                    overlayHits = emptyList()
                    scanning = false
                    message += " Căn lại rồi bấm Quét lại."
                }
            }
        } catch (e: Exception) {
            main.post {
                if (token == generation.get()) {
                    autoRetryCount = 0
                    captureTriggered = false
                    manualPending = false
                    busy = false
                    scanning = false
                    message = "Không đọc được ảnh đã giữ: ${e.message}. Bấm Quét lại để chụp lại."
                }
            }
        }
    }

    fun grade() {
        val snapshot = result ?: return
        saveContextPreferences()
        val text = JSONObject(snapshot.toString()).apply { remove("grading") }.toString()
        val context = answerContextOrNull()
        val contextJson = context?.fields()?.toString() ?: "{}"
        val decision = snapshot.optJSONObject("student")?.optJSONObject("ma_de")
        val answerCode = decision?.takeIf { it.optString("status") == "ok" }?.optString("value").orEmpty()
        val selectedKey = answerKeyOptions.firstOrNull { it.optString("_document_id") == selectedAnswerKeyId }
        val selectedCode = selectedKey?.optString("code").orEmpty()
        if (selectedKey != null && answerCode != selectedCode) {
            val reason = if (answerCode.isBlank()) {
                "Không đọc rõ mã đề trên phiếu. Mã đã chọn là $selectedCode; hãy kiểm tra phiếu rồi quét lại."
            } else {
                "Phiếu có mã $answerCode nhưng phiên chấm đang chọn mã $selectedCode. Hãy đổi mã đề hoặc quét lại đúng phiếu."
            }
            result = JSONObject(text).put("grading", JSONObject()
                .put("status", "unavailable")
                .put("message", reason))
            syncMessage = reason
            return
        }
        val gradingTrack = selectedKey?.optString("track")?.takeIf { it.isNotBlank() } ?: track
        result = JSONObject(text)
        busy = true
        syncMessage = if (context == null) "Chọn lớp và bài kiểm tra để tải đáp án." else "Đang đồng bộ đáp án…"
        firebaseWorker.execute {
            try {
                if (context != null && answerCode.isNotBlank()) {
                    try {
                        val remote = firebaseRepository?.fetchAnswerKey(context, answerCode, gradingTrack)
                        if (remote != null) {
                            val validated = bridge.callAttr("validate_key_json", remote.toString()).toString()
                            bridge.callAttr("cache_key", directory.absolutePath, validated)
                            syncMessage = "Đã tải đáp án mã $answerCode từ Firebase."
                        } else {
                            clearCachedKey(context, answerCode, gradingTrack)
                            syncMessage = "Chưa có đáp án mã $answerCode cho lớp và bài kiểm tra này."
                        }
                    } catch (networkError: Exception) {
                        if (firebaseRepository?.isPermissionDenied(networkError) == true) {
                            clearCachedKey(context, answerCode, gradingTrack)
                            syncMessage = "Không còn quyền truy cập bài kiểm tra này."
                        } else syncMessage = "Đang dùng đáp án đã lưu trên thiết bị."
                    }
                }
                val graded = bridge.callAttr("grade_result", directory.absolutePath, text, exam, subject, gradingTrack, contextJson).toString()
                main.post {
                    busy = false
                    result = JSONObject(graded)
                    if (result?.optJSONObject("grading")?.optString("status") == "unavailable" && context == null) {
                        syncMessage = "Chọn năm học, khối, lớp và bài kiểm tra trước khi chấm."
                    }
                }
            } catch (e: Exception) {
                main.post { busy = false; syncMessage = "Không thể chấm bài: ${e.message}" }
            }
        }
    }

    fun correctAnswer(section: String, question: String, answers: JSONObject, onSaved: () -> Unit) {
        val snapshot = result ?: return
        val gradingTrack = snapshot.optJSONObject("grading")?.optJSONObject("answer_key")?.optString("track")
            ?.takeIf { it.isNotBlank() } ?: track
        call("correct_result", directory.absolutePath, snapshot.toString(), section, question,
            answers.toString(), exam, subject, gradingTrack, answerContextOrNull()?.fields()?.toString() ?: "{}") {
            result = JSONObject(it)
            message = "Đã lưu bài làm nhập tay và chấm lại."
            onSaved()
        }
    }

    fun prepareDiagnostic(onReady: () -> Unit) {
        if (!ready || busy) return
        pause()
        busy = true
        val device = JSONObject().put("model", android.os.Build.MODEL)
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("sdk", android.os.Build.VERSION.SDK_INT).toString()
        worker.execute {
            try {
                val path = scanner.callAttr("diagnostic", device).toString()
                main.post { diagnosticPath = path; busy = false; onReady() }
            } catch (e: Exception) {
                main.post { busy = false; message = "Không xuất được chẩn đoán: ${e.message}. Bấm Quét lại để tiếp tục." }
            }
        }
    }

    fun editKey(load: Boolean) {
        pause()
        val context = answerContextOrNull()
        if (context == null) { message = "Chọn năm học, khối, lớp, môn và bài kiểm tra trước."; return }
        val contextJson = context.fields().toString()
        if (code.isBlank()) { message = "Nhập mã đề riêng trước khi tải hoặc tạo đáp án."; return }
        busy = true
        firebaseWorker.execute {
            try {
                val raw = if (load) {
                    firebaseRepository?.fetchAnswerKey(context, code, track)?.toString()
                        ?: bridge.callAttr("load_key", directory.absolutePath, exam, subject, code, track, contextJson)
                            .toString().takeIf { it != "null" }
                } else {
                    bridge.callAttr("key_skeleton", exam, subject, code, track, contextJson).toString()
                }
                if (raw == null) {
                    main.post { busy = false; message = "Chưa có đáp án mã $code trong lớp này. Bấm Tạo đáp án." }
                } else {
                    val key = if (load) {
                        JSONObject(bridge.callAttr("validate_key_json", raw).toString())
                    } else {
                        JSONObject(raw)
                    }
                    val prepared = key.toString()
                    if (load && firebaseRepository != null && key.has("revision")) {
                        bridge.callAttr("cache_key", directory.absolutePath, prepared)
                    }
                    main.post {
                        busy = false
                        keyRevision = if (key.has("revision")) key.optInt("revision", -1) else -1
                        openedKey = null
                        keyText = prepared
                        if (load) message = "Đáp án đã tải về. Kiểm tra rồi lưu nếu cần thay đổi."
                    }
                }
            } catch (e: Exception) {
                main.post { busy = false; message = e.message ?: "Không tải được đáp án." }
            }
        }
    }

    fun saveKey() {
        val text = keyText ?: return
        val user = firebaseUser ?: run { message = "Đăng nhập trước khi lưu đáp án."; return }
        val context = answerContextOrNull() ?: run { message = "Chọn năm học, khối, lớp và bài kiểm tra trước."; return }
        val original = openedKey
        busy = true
        firebaseWorker.execute {
            try {
                val key = JSONObject(text)
                context.fields().keys().asSequence().forEach { field -> key.put(field, context.fields().get(field)) }
                val validated = JSONObject(bridge.callAttr("validate_key_json", key.toString()).toString())
                val saved = firebaseRepository?.saveAnswerKey(validated, keyRevision.takeIf { it >= 0 }, original, user.uid)
                    ?: error("Firebase chưa sẵn sàng.")
                if (original != null && (original.optString("code") != saved.optString("code") ||
                        original.optString("track") != saved.optString("track"))) {
                    runCatching { clearCachedKey(context, original.optString("code"), original.optString("track")) }
                }
                runCatching { bridge.callAttr("cache_key", directory.absolutePath, saved.toString()) }
                main.post {
                    busy = false
                    keyRevision = saved.optInt("revision", -1)
                    openedKey = null
                    keyText = null
                    message = "Đã lưu và đồng bộ đáp án mã ${saved.getString("code")}."
                    loadAnswerKeys()
                    if (result != null) grade()
                }
            } catch (e: Exception) {
                main.post { busy = false; message = e.cause?.message ?: e.message ?: "Không lưu được đáp án." }
            }
        }
    }

    private fun normalizeImportedAnswerKey(key: JSONObject) {
        val partOne = key.optJSONObject("phan_1")
        partOne?.keys()?.asSequence()?.toList()?.forEach { question ->
            partOne.put(question, normalizeImportedAnswer(partOne.opt(question), "choice"))
        }

        val partTwo = key.optJSONObject("phan_2")
        partTwo?.keys()?.asSequence()?.toList()?.forEach { question ->
            val answers = partTwo.optJSONObject(question) ?: return@forEach
            answers.keys().asSequence().toList().forEach { letter ->
                answers.put(letter, normalizeImportedAnswer(answers.opt(letter), "truth"))
            }
        }

        val partThree = key.optJSONObject("phan_3")
        partThree?.keys()?.asSequence()?.toList()?.forEach { question ->
            partThree.put(question, normalizeImportedAnswer(partThree.opt(question), "short"))
        }
    }

    private fun normalizeImportedAnswer(value: Any?, kind: String): Any? {
        val text = value as? String ?: return value
        val cleaned = text.replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "").trim()
        return when (kind) {
            "choice" -> cleaned.uppercase(Locale.ROOT)
            "truth" -> when (cleaned.lowercase(Locale.ROOT)) {
                "đ", "đúng", "d", "dung" -> "Dung"
                "s", "sai" -> "Sai"
                else -> cleaned
            }
            else -> cleaned
        }
    }

    fun importKey(text: String) {
        pause()
        val context = answerContextOrNull() ?: run { message = "Chọn lớp và bài kiểm tra trước khi nhập JSON."; return }
        busy = true
        firebaseWorker.execute {
            try {
                val root = JSONObject(text.removePrefix("\uFEFF").trim())
                val imported = root.optJSONObject("answer_key")
                    ?: root.optJSONObject("answerKey")
                    ?: root.optJSONObject("grading")?.optJSONObject("answer_key")
                    ?: root
                val sourceSubject = imported.optString("subject")
                if (sourceSubject.isNotBlank() && sourceSubject != subject) {
                    error("JSON thuộc môn $sourceSubject, còn môn đang chọn là $subject.")
                }
                val sourceExam = imported.optString("exam")
                val contextChanged = sourceExam.isNotBlank() && sourceExam != exam
                val sourceCode = imported.opt("code")
                if (sourceCode is Number && sourceCode.toString().matches(Regex("\\d{1,16}"))) {
                    imported.put("code", sourceCode.toString())
                }
                context.fields().keys().asSequence().forEach { field -> imported.put(field, context.fields().get(field)) }
                normalizeImportedAnswerKey(imported)
                val validated = bridge.callAttr("validate_key_json", imported.toString()).toString()
                main.post {
                    busy = false
                    val key = JSONObject(validated)
                    code = key.getString("code")
                    if (subject == "Tin học") track = key.getString("track")
                    keyRevision = -1; keyText = validated
                    openedKey = null
                    message = when {
                        imported !== root && contextChanged -> "Đã lấy đáp án từ JSON kết quả vào bài kiểm tra đang chọn. Kiểm tra rồi bấm Lưu."
                        imported !== root -> "Đã tìm thấy đáp án trong JSON kết quả. Kiểm tra rồi bấm Lưu để đồng bộ."
                        contextChanged -> "JSON hợp lệ. Đã nạp cho bài kiểm tra đang chọn; kiểm tra rồi bấm Lưu."
                        else -> "JSON hợp lệ. Kiểm tra đáp án rồi bấm Lưu để đồng bộ."
                    }
                }
            } catch (e: Exception) {
                main.post { busy = false; message = e.message ?: "JSON chưa đúng định dạng." }
            }
        }
    }

    fun history(): List<File> = File(directory, "scans").listFiles()
        ?.filter { it.extension == "json" }?.sortedByDescending { it.name } ?: emptyList()

    fun openScan(file: File) {
        pause()
        // A history item uses the code printed on its own sheet, not the active camera session selection.
        selectedAnswerKeyId = ""
        busy = true
        worker.execute {
            try {
                val json = JSONObject(file.readText())
                val grid = File(file.parentFile, "${file.nameWithoutExtension}_grid.png")
                main.post { result = json; gridPath = grid.absolutePath; busy = false; grade() }
            } catch (e: Exception) { main.post { busy = false; message = "Không đọc được phiếu: ${e.message}" } }
        }
    }

    private fun call(name: String, vararg args: Any, onSuccess: (String) -> Unit) {
        if (!ready || busy) return
        busy = true
        worker.execute {
            try {
                val value = bridge.callAttr(name, *args).toString()
                main.post { busy = false; onSuccess(value) }
            } catch (e: Exception) { main.post { busy = false; message = e.message ?: "Không xử lý được yêu cầu." } }
        }
    }

    override fun onCleared() {
        profileListener?.remove()
        motionMonitor.stop()
        pause()
        worker.shutdown()
        firebaseWorker.shutdown()
    }
}
