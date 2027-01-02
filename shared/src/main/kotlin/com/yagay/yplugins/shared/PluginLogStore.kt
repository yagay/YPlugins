package com.yagay.yplugins.shared

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Per-plugin append-only runtime log shared by hosted and standalone modes.
 * Hosted plugins write under the host app's filesDir/plugin-logs/<pluginId>.log, so YPlugs can
 * list, view, clear and export each plugin's log independently.
 */
class PluginLogStore(private val context: Context?, private val pluginId: String) {
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private fun file(): File? {
        val app = context ?: return null
        val dir = File(app.filesDir, DIR)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        return File(dir, "$pluginId.log")
    }

    @Synchronized
    fun append(level: String, message: String) {
        val target = file() ?: return
        try {
            if (target.length() > MAX_BYTES) trim(target)
            val clean = message.replace('\n', ' ').replace('\r', ' ').take(8000)
            val line = "${format.format(Date())} [$level] $clean\n"
            target.appendText(line, Charsets.UTF_8)
        } catch (_: Exception) { }
    }

    @Synchronized
    fun read(maxBytes: Int = 1024 * 1024): String {
        val target = file() ?: return ""
        if (!target.isFile) return ""
        return try {
            val length = target.length()
            if (length <= maxBytes) target.readText(Charsets.UTF_8)
            else {
                val bytes = target.readBytes()
                String(bytes, bytes.size - maxBytes, maxBytes, Charsets.UTF_8)
            }
        } catch (_: Exception) { "" }
    }

    @Synchronized
    fun clear() {
        try { file()?.delete() } catch (_: Exception) { }
    }

    private fun trim(target: File) {
        val lines = target.readLines(Charsets.UTF_8)
        val kept = ArrayList<String>()
        var bytes = 0
        for (line in lines.asReversed()) {
            if (kept.size >= MAX_LINES) break
            val size = line.toByteArray(Charsets.UTF_8).size + 1
            if (kept.isNotEmpty() && bytes + size > MAX_BYTES) break
            kept.add(line)
            bytes += size
        }
        kept.reverse()
        target.writeText(kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n", Charsets.UTF_8)
    }

    companion object {
        const val DIR = "plugin-logs"
        private const val MAX_BYTES = 16L * 1024 * 1024
        private const val MAX_LINES = 100_000

        fun file(context: Context, pluginId: String): File = File(File(context.filesDir, DIR), "$pluginId.log")
    }
}
