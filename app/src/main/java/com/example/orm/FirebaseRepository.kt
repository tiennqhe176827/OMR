package com.example.orm

import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class RemoteOption(val id: String, val name: String)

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
    fun profile(uid: String): Map<String, Any?>? =
        Tasks.await(firestore.document("users/$uid").get(), 25, TimeUnit.SECONDS)
            .takeIf { it.exists() }?.data

    fun options(path: String): List<RemoteOption> = Tasks.await(
        firestore.collection(path).get(), 25, TimeUnit.SECONDS,
    ).documents.mapNotNull { document ->
        document.getString("name")?.let { RemoteOption(document.id, it) }
    }

    fun years(schoolId: String) = options("schools/$schoolId/academicYears")
    fun grades(schoolId: String, yearId: String) = options("schools/$schoolId/academicYears/$yearId/grades")
    fun classes(schoolId: String, yearId: String, gradeId: String) = options(
        "schools/$schoolId/academicYears/$yearId/grades/$gradeId/classes",
    )

    fun exams(context: AnswerContext): List<RemoteOption> {
        val parent = context.classPath()
        val subject = subjectId(context.subject)
        return options("$parent/subjects/$subject/exams")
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
            Tasks.await(reference.get(Source.CACHE), 8, TimeUnit.SECONDS)
        }
        if (!snapshot.exists()) return null
        return snapshot.data?.let { JSONObject(it) }
    }

    fun saveAnswerKey(key: JSONObject, expectedRevision: Int?, uid: String): JSONObject {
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
        return Tasks.await(firestore.runTransaction { transaction ->
            val current = transaction.get(reference)
            val revision = current.getLong("revision")?.toInt() ?: 0
            if (expectedRevision == null && current.exists()) {
                throw IllegalStateException("Mã đề đã có. Hãy tải đáp án hiện tại trước khi sửa.")
            }
            if (expectedRevision != null && (!current.exists() || revision != expectedRevision)) {
                throw IllegalStateException("Đáp án vừa được cập nhật trên web. Tải lại trước khi lưu.")
            }
            val saved = JSONObject(key.toString())
                .put("revision", revision + 1)
                .put("updated_at", java.time.Instant.now().toString())
                .put("updated_by", uid)
            transaction.set(reference, jsonMap(saved))
            saved
        }, 25, TimeUnit.SECONDS)
    }

    fun signOut() = auth.signOut()

    private fun AnswerContext.classPath() =
        "schools/$schoolId/academicYears/$yearId/grades/$gradeId/classes/$classId"

    private fun AnswerContext.examPath() =
        "${classPath()}/subjects/${subjectId(subject)}/exams/$examId"

    private fun subjectId(subject: String) = when (subject) {
        "Toán" -> "toan"
        "Ngoại ngữ" -> "ngoai-ngu"
        "Vật lí" -> "vat-li"
        "Hóa học" -> "hoa-hoc"
        "Sinh học" -> "sinh-hoc"
        "Lịch sử" -> "lich-su"
        "Địa lí" -> "dia-li"
        "GDKT&PL" -> "gdkt-pl"
        "Công nghệ" -> "cong-nghe"
        "Tin học" -> "tin-hoc"
        else -> subject.lowercase().replace(" ", "-")
    }

    private fun answerKeyId(code: String, subject: String, track: String) = when {
        subject != "Tin học" -> code
        track == "Tin học ứng dụng" -> "${code}__tin-hoc-ung-dung"
        else -> "${code}__khoa-hoc-may-tinh"
    }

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
