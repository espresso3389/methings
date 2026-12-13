package jp.espresso3389.methings.device

internal fun parseInstallFailure(log: String, attempt: Long): String? {
    if (!log.startsWith("ATTEMPT=$attempt\n")) return null
    val exit = Regex("(?m)^EXIT=(\\d+)$").find(log)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    if (exit == 0) return null
    return Regex("""\bINSTALL_(?:PARSE_)?FAILED_[A-Z_]+\b""").find(log)?.value
        ?: if (log.contains("Auto Blocker", ignoreCase = true)) "Auto Blocker"
        else "pm install failed (exit $exit)"
}
