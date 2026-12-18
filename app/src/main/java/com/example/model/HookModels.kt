package com.example.model

enum class LogSeverity {
    INFO,
    SUCCESS,
    WARN
}

data class HookLogEntry(
    val id: Long,
    val timestampMs: Long,
    val packageName: String,
    val pipeline: String,
    val message: String,
    val severity: LogSeverity = LogSeverity.INFO
)
