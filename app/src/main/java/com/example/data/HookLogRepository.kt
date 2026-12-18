package com.example.data

import com.example.model.HookLogEntry
import com.example.model.LogSeverity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

object HookLogRepository {
    private const val MAX_LOGS = 150
    private val nextId = AtomicLong(1L)
    private val _logs = MutableStateFlow<List<HookLogEntry>>(emptyList())
    val logs: StateFlow<List<HookLogEntry>> = _logs.asStateFlow()

    fun addLog(
        packageName: String,
        pipeline: String,
        message: String,
        severity: LogSeverity = LogSeverity.INFO
    ) {
        val entry = HookLogEntry(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            packageName = packageName,
            pipeline = pipeline,
            message = message,
            severity = severity
        )
        synchronized(this) {
            val updated = (listOf(entry) + _logs.value).take(MAX_LOGS)
            _logs.value = updated
        }
    }

    fun clear() {
        synchronized(this) {
            _logs.value = emptyList()
        }
    }
}
