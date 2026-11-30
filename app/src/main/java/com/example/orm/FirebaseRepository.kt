package com.example.orm

import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import java.time.Instant
import java.util.Locale

data class RemoteOption(val id: String, val name: String)

val teachingSubjectIds = linkedMapOf(
    "Toán" to "toan", "Ngoại ngữ" to "ngoai-ngu", "Vật lí" to "vat-li",
    "Hóa học" to "hoa-hoc", "Sinh học" to "sinh-hoc", "Lịch sử" to "lich-su",
    "Địa lí" to "dia-li", "GDKT&PL" to "gdkt-pl", "Công nghệ" to "cong-nghe", "Tin học" to "tin-hoc",
)

enum class FolderKind(val label: String) { GRADE("khối"), CLASS("lớp") }

data class AnswerContext(
    val schoolId: String,
    val yearId: String,
    val yearName: String,
    val gradeId: String,
    val gradeName: String,
    val classId: String,
    val className: String,
    val subject: String,
    val examId: String,
    val examName: String,
) {
    fun fields(): JSONObject = JSONObject()
        .put("school_id", schoolId)
        .put("academic_year_id", yearId)
        .put("academic_year", yearName)
        .put("grade_id", gradeId)
        .put("grade", gradeName)
        .put("class_id", classId)
        .put("class_name", className)
        .put("subject", subject)
        .put("exam_id", examId)
        .put("exam", examName)
}

class FirebaseRepository(
    private val auth: FirebaseAuth,
    private val firestore: FirebaseFirestore,
) {
    fun watchProfile(uid: String, onChange: (Map<String, Any?>?, Exception?) -> Unit): ListenerRegistration =
        firestore.document("users/$uid").addSnapshotListener { snapshot, error -> onChange(snapshot?.data, error) }

    fun saveTeachingSubjects(uid: String, subjects: List<String>) {
        Tasks.await(firestore.document("users/$uid").update("subjects", subjects), 25, TimeUnit.SECONDS)
    }

    fun requestAccess(user: FirebaseUser, schoolId: String, subjects: List<String>) {
        val email = Tasks.await(user.getIdToken(false), 25, TimeUnit.SECONDS).claims["email"] as? String
            ?: error("Tài khoản chưa có email để gửi yêu cầu.")
        val reference = firestore.document("accessRequests/$schoolId/requests/${user.uid}")
        Tasks.await(firestore.runTransaction { transaction ->
            if (!transaction.get(reference).exists()) {
                transaction.set(reference, mapOf(
                    "uid" to user.uid, "schoolId" to schoolId, "email" to email,
                    "displayName" to (user.displayName?.takeIf { it.isNotBlank() } ?: "Giáo viên"),
                    "subjects" to subjects, "requested_at" to Instant.now().toString(),
                ))
            }
        }, 25, TimeUnit.SECONDS)
    }

    fun options(path: String): List<RemoteOption> = Tasks.await(
        firestore.collection(path).get(), 25, TimeUnit.SECONDS,
    ).documents.mapNotNull { document ->
        document.getString("name")?.takeUnless { document.contains("deleted_at") }?.let { RemoteOption(document.id, it) }
    }.sortedBy { it.name.lowercase() }

    fun years(schoolId: String) = options("schools/$schoolId/academicYears")
    fun grades(schoolId: String, yearId: String) = options("schools/$schoolId/academicYears/$yearId/grades")
    fun classes(schoolId: String, yearId: String, gradeId: String) = options(
        "schools/$schoolId/academicYears/$yearId/grades/$gradeId/classes",
    )

    fun saveFolder(path: String, id: String?, name: String, uid: String): RemoteOption {
        val collection = firestore.collection(path)
        val reference = if (id == null) collection.document() else collection.document(id)
        val timestamp = Instant.now().toString()
        return Tasks.await(firestore.runTransaction { transaction ->
            if (id == null) {
                transaction.set(reference, mapOf("name" to name, "created_at" to timestamp, "created_by" to uid))
            } else {
                val current = transaction.get(reference)
                check(current.exists() && !current.contains("deleted_at")) { "Thư mục đã bị xóa." }
                transaction.update(reference, mapOf("name" to name, "updated_at" to timestamp))
            }
            RemoteOption(reference.id, name)
        }, 25, TimeUnit.SECONDS)
    }

    fun removeFolder(path: String, id: String, uid: String) {
        val reference = firestore.collection(path).document(id)
        Tasks.await(firestore.runTransaction { transaction ->
            val current = transaction.get(reference)
            if (current.exists() && !current.contains("deleted_at")) {
                transaction.update(reference, mapOf("deleted_at" to Instant.now().toString(), "deleted_by" to uid))
            }
        }, 25, TimeUnit.SECONDS)
    }

    fun exams(context: AnswerContext): List<RemoteOption> {
        val parent = context.classPath()
        val subject = subjectId(context.subject)
        return options("$parent/subjects/$subject/exams")
    }

    fun createExam(context: AnswerContext, requestedName: String, uid: String): RemoteOption {
        val name = requestedName.trim()
        val id = folderSlug(name)
        check(id.isNotBlank()) { "Tên bài kiểm tra cần có chữ hoặc số." }
        val subjectId = subjectId(context.subject)
        val subjectPath = "${context.classPath()}/subjects/$subjectId"
        val subjectReference = firestore.document(subjectPath)
        val examReference = firestore.document("$subjectPath/exams/$id")
        val timestamp = Instant.now().toString()
        return Tasks.await(firestore.runTransaction { transaction ->
            val subjectSnapshot = transaction.get(subjectReference)
            val examSnapshot = transaction.get(examReference)
            check(!examSnapshot.exists()) { "Bài kiểm tra này đã có trong thư mục." }
            val subjectFields = mapOf("name" to context.subject, "subject_id" to subjectId)
            if (subjectSnapshot.exists()) {
                transaction.update(subjectReference, subjectFields)
            } else {
                transaction.set(subjectReference, subjectFields + mapOf(
                    "created_at" to timestamp, "created_by" to uid,
                ))
            }
            transaction.set(examReference, mapOf(
                "name" to name,
                "subject" to context.subject,
                "subject_id" to subjectId,
                "academic_year_id" to context.yearId,
                "grade_id" to context.gradeId,
                "class_id" to context.classId,
                "created_at" to timestamp,
                "created_by" to uid,
            ))
            RemoteOption(id, name)
        }, 25, TimeUnit.SECONDS)
    }

    fun answerKeys(context: AnswerContext): List<JSONObject> {
        val path = "${context.examPath()}/answerKeys"
        return Tasks.await(firestore.collection(path).get(), 25, TimeUnit.SECONDS)
            .documents.mapNotNull { document ->
                document.data?.let { JSONObject(it).put("_document_id", document.id) }
            }
    }

    fun fetchAnswerKey(context: AnswerContext, code: String, track: String): JSONObject? {
        val path = "${context.examPath()}/answerKeys/${answerKeyId(code, context.subject, track)}"
        val reference = firestore.document(path)
        val snapshot = try {
            Tasks.await(reference.get(Source.SERVER), 15, TimeUnit.SECONDS)
        } catch (networkError: Exception) {
            if (isPermissionDenied(networkError)) throw networkError
            Tasks.await(reference.get(Source.CACHE), 8, TimeUnit.SECONDS)
        }
        if (!snapshot.exists()) return null
        return snapshot.data?.let { JSONObject(it) }
    }

    fun saveAnswerKey(key: JSONObject, expectedRevision: Int?, originalKey: JSONObject?, uid: String): JSONObject {
        val context = AnswerContext(
            schoolId = key.getString("school_id"),
            yearId = key.getString("academic_year_id"),
            yearName = key.optString("academic_year"),
            gradeId = key.getString("grade_id"),
            gradeName = key.optString("grade"),
            classId = key.getString("class_id"),
            className = key.optString("class_name"),
            subject = key.getString("subject"),
            examId = key.getString("exam_id"),
            examName = key.getString("exam"),
        )
        val documentId = answerKeyId(key.getString("code"), key.getString("subject"), key.optString("track"))
        val reference = firestore.document("${context.examPath()}/answerKeys/$documentId")
        val originalId = originalKey?.optString("_document_id")?.takeIf { it.isNotBlank() }
        val original = if (originalId == null || originalId == documentId) reference
            else firestore.document("${context.examPath()}/answerKeys/$originalId")
        return Tasks.await(firestore.runTransaction { transaction ->
            val current = transaction.get(original)
            val revision = current.getLong("revision")?.toInt() ?: 0
            if (expectedRevision == null && current.exists()) {
                throw IllegalStateException("Mã đề đã có. Hãy tải đáp án hiện tại trước khi sửa.")
            }
            if (expectedRevision != null && (!current.exists() || revision != expectedRevision)) {
                throw IllegalStateException("Đáp án vừa được cập nhật trên web. Tải lại trước khi lưu.")
            }
            if (originalKey != null && current.getString("updated_at").orEmpty() != originalKey.optString("updated_at")) {
                error("Mã đề đã thay đổi. Hãy mở lại trước khi lưu.")
            }
            if (original.path != reference.path) {
                check(!transaction.get(reference).exists()) { "Mã đề mới đã tồn tại." }
                transaction.delete(original)
            }
            val saved = JSONObject(key.toString())
                .put("revision", revision + 1)
                .put("updated_at", Instant.now().toString())
                .put("updated_by", uid)
            val creatorId = originalKey?.optString("created_by")?.takeIf { it.isNotBlank() }
                ?: uid.takeIf { originalKey == null }
            if (creatorId != null) saved.put("created_by", creatorId)
            else saved.remove("created_by")
            transaction.set(reference, jsonMap(saved))
            saved
        }, 25, TimeUnit.SECONDS)
    }

    fun removeAnswerKey(context: AnswerContext, id: String, revision: Int, updatedAt: String) {
        val reference = firestore.document("${context.examPath()}/answerKeys/$id")
        Tasks.await(firestore.runTransaction { transaction ->
            val current = transaction.get(reference)
            if (current.exists()) {
                check((current.getLong("revision")?.toInt() ?: 0) == revision && current.getString("updated_at").orEmpty() == updatedAt) {
                    "Mã đề vừa được cập nhật. Hãy kiểm tra lại trước khi xóa."
                }
                transaction.delete(reference)
            }
        }, 25, TimeUnit.SECONDS)
    }

    fun isPermissionDenied(error: Throwable) = generateSequence(error) { it.cause }
        .filterIsInstance<FirebaseFirestoreException>().any { it.code == FirebaseFirestoreException.Code.PERMISSION_DENIED }

    fun signOut() = auth.signOut()

    private fun AnswerContext.classPath() =
        "schools/$schoolId/academicYears/$yearId/grades/$gradeId/classes/$classId"

    private fun AnswerContext.examPath() =
        "${classPath()}/subjects/${subjectId(subject)}/exams/$examId"

    private fun subjectId(subject: String) = teachingSubjectIds.getValue(subject)

    private fun answerKeyId(code: String, subject: String, track: String) = when {
        subject != "Tin học" -> code
        track == "Tin học ứng dụng" -> "${code}__tin-hoc-ung-dung"
        else -> "${code}__khoa-hoc-may-tinh"
    }

    private fun folderSlug(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase(Locale.ROOT)
        .replace("đ", "d")
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

    private fun jsonMap(value: JSONObject): Map<String, Any?> = buildMap {
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            put(key, firestoreValue(value.get(key)))
        }
    }

    private fun firestoreValue(value: Any?): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> jsonMap(value)
        is JSONArray -> (0 until value.length()).map { firestoreValue(value.get(it)) }
        else -> value
    }
}
