package com.xiaomi.airremote

import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent in-app error/event report (Settings -> «تقرير الأخطاء»).
 *
 * Records the important connection events the user actually hits --
 * Bluetooth/Wi-Fi connect and drop, HID registration, pairing and
 * companion failures -- each with its time and a clear Arabic reason,
 * so a failure can be copied/shared instead of described from memory.
 *
 * Privacy: messages are sanitized before storage. Pairing tokens,
 * codes, IP/MAC addresses and long secret-looking strings are masked,
 * so the report is safe to copy or share as-is.
 */
object ErrorLog {

    data class Entry(val timeMs: Long, val category: String, val message: String)

    private const val PREFS = "mi_remote_error_log"
    private const val KEY_ENTRIES = "entries"
    const val MAX_ENTRIES = 100

    /** Same category+message repeated inside this window is one event. */
    private const val DEDUPE_WINDOW_MS = 60_000L

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Record from anywhere after [init]; silently no-ops before it. */
    fun record(category: String, message: String) {
        val context = appContext ?: return
        record(context, category, message)
    }

    @Synchronized
    fun record(context: Context, category: String, message: String) {
        init(context)
        val now = System.currentTimeMillis()
        val cleanCategory = sanitize(category).take(40)
        val cleanMessage = sanitize(message).take(300)
        if (cleanMessage.isBlank()) return
        val current = readEntries(context)
        val last = current.lastOrNull()
        if (last != null &&
            last.category == cleanCategory &&
            last.message == cleanMessage &&
            now - last.timeMs < DEDUPE_WINDOW_MS
        ) {
            return
        }
        val updated = (current + Entry(now, cleanCategory, cleanMessage))
            .takeLast(MAX_ENTRIES)
        writeEntries(context, updated)
    }

    /**
     * Record a crash synchronously (commit, not apply) so the entry
     * survives the process death that follows.
     */
    @Synchronized
    fun recordCrash(context: Context, error: Throwable) {
        init(context)
        runCatching {
            val where = error.stackTrace.firstOrNull {
                it.className.startsWith("com.xiaomi.airremote")
            }
            val detail = buildString {
                append(error.javaClass.simpleName)
                error.message?.let { append(": ").append(it) }
                where?.let {
                    append(" @ ").append(it.fileName ?: "?")
                    append(":").append(it.lineNumber)
                }
            }
            val updated = (readEntries(context) + Entry(
                System.currentTimeMillis(), "انهيار", sanitize(detail).take(300)
            )).takeLast(MAX_ENTRIES)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_ENTRIES, encode(updated)).commit()
        }
    }

    @Synchronized
    fun entries(context: Context): List<Entry> {
        init(context)
        return readEntries(context)
    }

    @Synchronized
    fun clear(context: Context) {
        init(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ENTRIES).apply()
    }

    /** Newest first, one line per event, for the settings preview. */
    fun previewText(context: Context, limit: Int = 8): String {
        val all = entries(context)
        if (all.isEmpty()) return "لا أخطاء أو أحداث مسجلة بعد."
        return all.takeLast(limit).asReversed().joinToString("\n") {
            "${formatTime(it.timeMs)} • ${it.category}: ${it.message}"
        }
    }

    /**
     * Full shareable report: app/device basics plus every recorded
     * event newest first. Contains no tokens, codes or addresses --
     * [sanitize] already masked them at record time.
     */
    fun reportText(context: Context, extraState: String = ""): String {
        init(context)
        val version = runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "غير معروف"
        val all = entries(context)
        val body = if (all.isEmpty()) {
            "لا أخطاء أو أحداث مسجلة بعد."
        } else {
            all.asReversed().joinToString("\n") {
                "${formatTime(it.timeMs)} • ${it.category}: ${it.message}"
            }
        }
        return buildString {
            appendLine("تقرير أخطاء Mi Remote")
            appendLine("وقت إنشاء التقرير: ${formatTime(System.currentTimeMillis())}")
            appendLine("إصدار التطبيق: $version")
            appendLine(
                "الجوال: ${Build.MANUFACTURER} ${Build.MODEL} • " +
                    "أندرويد ${Build.VERSION.RELEASE}"
            )
            if (extraState.isNotBlank()) {
                appendLine(extraState.lineSequence().joinToString("\n") { sanitize(it) })
            }
            appendLine("الأحداث (الأحدث أولاً):")
            append(body)
        }
    }

    fun formatTime(timeMs: Long): String =
        SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date(timeMs))

    /**
     * Mask anything secret-shaped: IPv4/MAC addresses, pairing codes,
     * token/key assignments and long hex/base64 strings. Also flattens
     * tabs/newlines so one entry always stays one stored line.
     */
    fun sanitize(raw: String): String {
        var text = raw.replace(Regex("[\\t\\r\\n]+"), " ").trim()
        text = text.replace(
            Regex("(?i)(token|رمز|code|key|secret|password)\\s*[:=]\\s*\\S+"),
            "$1: •••"
        )
        text = text.replace(
            Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b"),
            "•••"
        )
        text = text.replace(
            Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b"),
            "•••"
        )
        text = text.replace(Regex("\\b\\d{6}\\b"), "••••••")
        text = text.replace(Regex("[A-Za-z0-9+/=_-]{24,}"), "•••")
        return text.replace(Regex(" {2,}"), " ").trim()
    }

    /** Pure encode/decode so the storage format is unit-testable. */
    fun encode(entries: List<Entry>): String =
        entries.joinToString("\n") {
            "${it.timeMs}\t${sanitize(it.category)}\t${sanitize(it.message)}"
        }

    fun decode(stored: String?): List<Entry> {
        if (stored.isNullOrBlank()) return emptyList()
        return stored.lineSequence().mapNotNull { line ->
            val parts = line.split("\t", limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val time = parts[0].toLongOrNull() ?: return@mapNotNull null
            Entry(time, parts[1], parts[2])
        }.toList().takeLast(MAX_ENTRIES)
    }

    private fun readEntries(context: Context): List<Entry> = decode(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null)
    )

    private fun writeEntries(context: Context, entries: List<Entry>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENTRIES, encode(entries)).apply()
    }
}
