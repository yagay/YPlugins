package com.yagay.yplugins.shared

import com.yagay.common.sdk.config.YConfigStore
import org.json.JSONObject
import kotlin.math.floor

/**
 * Versioned, host-neutral backup envelope and YConfigStore serializer shared by hosted and
 * standalone plugin builds. Plugins own their portable data; hosts only transport the file.
 */
object PluginBackup {
    const val FORMAT = "yplugins.plugin-backup"
    const val VERSION = 1
    const val MAX_BACKUP_CHARS = 32 * 1024 * 1024

    fun create(
        pluginId: String,
        store: YConfigStore?,
        extra: JSONObject? = null,
        excludeKeys: Set<String> = emptySet()
    ): String {
        val payload = JSONObject().put("config", exportConfig(store, excludeKeys))
        if (extra != null) payload.put("data", extra)
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("pluginId", pluginId)
            .put("payload", payload)
            .toString()
    }

    fun payload(backup: String, pluginId: String): JSONObject {
        require(backup.length <= MAX_BACKUP_CHARS) { "backup too large" }
        val root = try {
            JSONObject(backup)
        } catch (error: Exception) {
            throw IllegalArgumentException("invalid backup JSON", error)
        }
        require(root.optString("format") == FORMAT) { "unsupported backup format" }
        require(root.optInt("version", 0) == VERSION) { "unsupported backup version" }
        val id = root.optString("pluginId")
        require(id == pluginId) { "backup belongs to ${id.ifBlank { "unknown plugin" }}" }
        return root.optJSONObject("payload") ?: throw IllegalArgumentException("missing backup payload")
    }

    fun exportConfig(store: YConfigStore?, excludeKeys: Set<String> = emptySet()): JSONObject {
        val out = JSONObject()
        val values = store?.snapshot()?.values()?.snapshot() ?: return out
        for ((key, value) in values) {
            if (key in excludeKeys) continue
            out.put(key, value)
        }
        return out
    }

    fun restoreConfig(
        payload: JSONObject,
        store: YConfigStore?,
        excludeKeys: Set<String> = emptySet()
    ): Int {
        val config = payload.optJSONObject("config") ?: throw IllegalArgumentException("missing config")
        if (store == null) return 0
        var attempts = 0
        while (true) {
            val snapshot = if (attempts == 0) store.snapshot() else store.refresh()
            val current = snapshot.values().snapshot()
            val changes = LinkedHashMap<String, Any>()
            val keys = config.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key in excludeKeys || !config.has(key) || config.isNull(key)) continue
                val existing = current[key] ?: continue
                val value = coerce(config.get(key), existing)
                    ?: throw IllegalArgumentException("config type mismatch: $key")
                if (value != existing) changes[key] = value
            }
            if (changes.isEmpty()) return 0
            when (store.patch(snapshot.revision(), changes)) {
                YConfigStore.Result.COMMITTED -> return changes.size
                YConfigStore.Result.UNCHANGED -> return 0
                YConfigStore.Result.STALE -> {
                    attempts++
                    if (attempts >= 4) throw IllegalStateException("config busy; try again")
                }
            }
        }
    }

    fun success(configKeys: Int = 0, items: Int = 0): String =
        JSONObject().put("ok", true).put("configKeys", configKeys).put("items", items).toString()

    fun failure(message: String): String =
        JSONObject().put("ok", false).put("error", message.ifBlank { "backup failed" }).toString()

    private fun coerce(raw: Any?, existing: Any): Any? = when (existing) {
        is Boolean -> raw as? Boolean
        is Int -> when (raw) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d == floor(d) && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
            }
            else -> null
        }
        is Long -> when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d == floor(d) && d >= -9.223372036854776E18 && d <= 9.223372036854776E18) raw.toLong() else null
            }
            else -> null
        }
        is Float -> (raw as? Number)?.toFloat()?.takeIf { it.isFinite() }
        is String -> raw as? String
        else -> null
    }
}
