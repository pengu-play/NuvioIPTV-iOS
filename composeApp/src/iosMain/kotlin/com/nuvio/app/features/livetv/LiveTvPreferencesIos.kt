package com.nuvio.app.features.livetv

// Nuvio iOS Live TV preferences: JSON blobs in NSUserDefaults, loaded at app startup.
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.PrefValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import platform.Foundation.NSUserDefaults

internal object LiveTvPreferencesIos {
    private const val dataKey = "livetv_prefs_json_v1"
    private const val deviceKey = "livetv_device_prefs_json_v1"
    private var installed = false

    fun initialize() {
        if (installed) return
        installed = true
        val defaults = NSUserDefaults.standardUserDefaults
        LiveTvPreferences.installPersistence(
            load = { decode(defaults.stringForKey(dataKey)) },
            save = { data ->
                defaults.setObject(encode(data), forKey = dataKey)
                defaults.synchronize()
            },
            loadDevice = { decode(defaults.stringForKey(deviceKey)) },
            saveDevice = { data ->
                defaults.setObject(encode(data), forKey = deviceKey)
                defaults.synchronize()
            },
            saveAcknowledged = { data, current ->
                if (!current()) {
                    false
                } else {
                    val text = encode(data)
                    defaults.setObject(text, forKey = dataKey)
                    defaults.synchronize()
                    defaults.stringForKey(dataKey) == text
                }
            },
        )
    }

    private fun encode(data: Map<String, PrefValue>): String = buildJsonObject {
        for ((key, value) in data) {
            when (value) {
                is PrefValue.Bool -> put(key, buildJsonObject {
                    put("t", "b"); put("v", value.value)
                })
                is PrefValue.Int -> put(key, buildJsonObject {
                    put("t", "i"); put("v", value.value)
                })
                is PrefValue.Long -> put(key, buildJsonObject {
                    put("t", "l"); put("v", value.value)
                })
                is PrefValue.Str -> put(key, buildJsonObject {
                    put("t", "s"); put("v", value.value)
                })
                is PrefValue.StringSet -> put(key, buildJsonObject {
                    put("t", "set")
                    put("v", buildJsonArray { value.value.forEach { add(it) } })
                })
                is PrefValue.UnavailableBackupSecret -> put(key, buildJsonObject {
                    put("t", "u"); put("v", value.stored)
                })
            }
        }
    }.toString()

    private fun decode(text: String?): Map<String, PrefValue>? {
        if (text.isNullOrBlank()) return null
        return runCatching {
            val root = Json.parseToJsonElement(text).jsonObject
            val out = LinkedHashMap<String, PrefValue>()
            for ((key, element) in root) {
                val objectValue = element.jsonObject
                val type = objectValue["t"]?.jsonPrimitive?.contentOrNull ?: continue
                val value = objectValue["v"]
                val parsed = when (type) {
                    "b" -> value?.jsonPrimitive?.booleanOrNull?.let { PrefValue.Bool(it) }
                    "i" -> value?.jsonPrimitive?.intOrNull?.let { PrefValue.Int(it) }
                    "l" -> value?.jsonPrimitive?.longOrNull?.let { PrefValue.Long(it) }
                    "s" -> value?.jsonPrimitive?.contentOrNull?.let { PrefValue.Str(it) }
                    "u" -> value?.jsonPrimitive?.contentOrNull?.let { PrefValue.UnavailableBackupSecret(it) }
                    "set" -> (value as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.let { PrefValue.StringSet(it.toSet()) }
                    else -> null
                }
                if (parsed != null) out[key] = parsed
            }
            out
        }.getOrNull()
    }
}
