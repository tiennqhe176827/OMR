package com.example.orm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

private data class ReviewedAnswer(val value: String = "", val status: String = "ok") {
    fun toJsonValue(): Any = if (status == "ok") value else JSONObject().put("status", status)
}

@Composable
fun AnswerReviewCard(vm: ScannerViewModel, section: String, question: String, fields: List<String>,
                     expanded: Boolean, onToggle: () -> Unit, onConfirmed: () -> Unit) {
    val title = when (section) {
        "phan_1" -> "Phần I"
        "phan_2" -> "Phần II"
        else -> "Phần III"
    }
    var choices by remember(section, question, fields) { mutableStateOf(emptyMap<String, ReviewedAnswer>()) }
    var submitted by remember(section, question) { mutableStateOf(false) }
    fun choose(field: String, answer: ReviewedAnswer) { choices = choices + (field to answer) }

    Card {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("$title · Câu $question", style = MaterialTheme.typography.titleSmall)
                    if (section == "phan_2") Text("Ý ${fields.joinToString(", ")}", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(onClick = onToggle, enabled = !vm.busy) {
                    Text(if (expanded) "Thu gọn" else "Kiểm tra")
                }
            }
            if (expanded) {
                fields.forEach { field ->
                    val choice = choices[field]
                    if (section == "phan_2") Text("Ý $field", style = MaterialTheme.typography.labelMedium)
                    if (section == "phan_3") {
                        OutlinedTextField(choice?.value.orEmpty(), { choose(field, ReviewedAnswer(it)) },
                            label = { Text("Giá trị, ví dụ -1,5") }, singleLine = true, enabled = !vm.busy,
                            modifier = Modifier.fillMaxWidth())
                    } else {
                        val options = if (section == "phan_1") listOf("A", "B", "C", "D") else listOf("Dung", "Sai")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            options.forEach { value ->
                                FilterChip(selected = choice == ReviewedAnswer(value),
                                    onClick = { choose(field, ReviewedAnswer(value)) }, enabled = !vm.busy,
                                    label = { Text(if (value == "Dung") "Đúng" else value) })
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = choice?.status == "blank",
                            onClick = { choose(field, ReviewedAnswer(status = "blank")) }, enabled = !vm.busy,
                            label = { Text("Bỏ trống") })
                        val invalid = if (section == "phan_3") ReviewedAnswer(status = "invalid") else ReviewedAnswer(status = "multiple")
                        FilterChip(selected = choice == invalid, onClick = { choose(field, invalid) }, enabled = !vm.busy,
                            label = { Text(if (section == "phan_3") "Không hợp lệ" else "Tô nhiều") })
                    }
                }
                if (submitted && !vm.busy) {
                    Text(vm.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    enabled = !vm.busy && fields.all { field ->
                        choices[field]?.let { it.status != "ok" || it.value.isNotBlank() } == true
                    },
                    modifier = Modifier.align(Alignment.End),
                    onClick = {
                        submitted = true
                        val answers = JSONObject()
                        fields.forEach { field -> answers.put(field, choices.getValue(field).toJsonValue()) }
                        vm.correctAnswer(section, question, answers, onConfirmed)
                    },
                ) { Text("Xác nhận") }
            }
        }
    }
}
