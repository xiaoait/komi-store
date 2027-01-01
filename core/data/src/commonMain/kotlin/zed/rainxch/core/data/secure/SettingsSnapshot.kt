package zed.rainxch.core.data.secure

import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal enum class SettingType {
    STRING,
    BOOLEAN,
    LONG,
    INT,
    STRING_LIST,
}

internal data class SettingKey(
    val key: String,
    val type: SettingType,
)

// Settings live in the keystore-backed secure store, which is bound to one
// install, so migration carries them as typed JSON instead of raw files.
// Absent keys stay absent in the snapshot; importing replaces the known key
// set exactly, deleting local keys the snapshot does not carry.
internal suspend fun KSafe.exportSettings(keys: List<SettingKey>): Map<String, JsonElement> {
    val snapshot = linkedMapOf<String, JsonElement>()
    for (setting in keys) {
        val value: JsonElement? =
            when (setting.type) {
                SettingType.STRING -> {
                    safeGet<String?>(setting.key, null)?.let { JsonPrimitive(it) }
                }

                SettingType.BOOLEAN -> {
                    safeGet<Boolean?>(setting.key, null)?.let { JsonPrimitive(it) }
                }

                SettingType.LONG -> {
                    safeGet<Long?>(setting.key, null)?.let { JsonPrimitive(it) }
                }

                SettingType.INT -> {
                    safeGet<Int?>(setting.key, null)?.let { JsonPrimitive(it) }
                }

                SettingType.STRING_LIST -> {
                    safeGet<List<String>?>(setting.key, null)?.let { list ->
                        JsonArray(list.map { JsonPrimitive(it) })
                    }
                }
            }
        if (value != null) {
            snapshot[setting.key] = value
        }
    }
    return snapshot
}

internal suspend fun KSafe.importSettings(
    keys: List<SettingKey>,
    settings: Map<String, JsonElement>,
) {
    for (setting in keys) {
        val element = settings[setting.key]
        if (element == null) {
            safeDelete(setting.key)
            continue
        }
        when (setting.type) {
            SettingType.STRING -> {
                val value = (element as? JsonPrimitive)?.contentOrNull
                if (value != null) safePut(setting.key, value) else safeDelete(setting.key)
            }

            SettingType.BOOLEAN -> {
                val value = (element as? JsonPrimitive)?.booleanOrNull
                if (value != null) safePut(setting.key, value) else safeDelete(setting.key)
            }

            SettingType.LONG -> {
                val value = (element as? JsonPrimitive)?.longOrNull
                if (value != null) safePut(setting.key, value) else safeDelete(setting.key)
            }

            SettingType.INT -> {
                val value = (element as? JsonPrimitive)?.intOrNull
                if (value != null) safePut(setting.key, value) else safeDelete(setting.key)
            }

            SettingType.STRING_LIST -> {
                val value =
                    (element as? JsonArray)?.mapNotNull {
                        (it as? JsonPrimitive)?.contentOrNull
                    }
                if (value != null) safePut(setting.key, value) else safeDelete(setting.key)
            }
        }
    }
}
