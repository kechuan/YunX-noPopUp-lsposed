package com.yunx.nopopup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 定位到的目标类与方法签名。
 * - 主防线：拦截 AnnouncementViewModel 中唯一初始值为 null 的 StateFlowImpl（即 _popup）的状态写入。
 * - 副防线：拦截 AnnouncementPopupDialog 渲染方法，作为未来上游重构 ViewModel 时的 UI 层兜底。
 */
data class HookTargets(
    val readStoreClass: String? = null,
    val viewModelClass: String? = null,
    val stateFlowImplClass: String? = null,
    val stateFlowGetValueMethod: String? = null,
    val stateFlowUpdateStateMethod: String? = null,
    val stateFlowSetValueMethod: String? = null,
    val popupDialogClass: String? = null,
    val popupDialogMethod: String? = null,
    val popupDialogParamTypes: List<String> = emptyList(),
) {
    val hasPrimary: Boolean
        get() = !readStoreClass.isNullOrBlank() &&
            !viewModelClass.isNullOrBlank() &&
            !stateFlowImplClass.isNullOrBlank() &&
            !stateFlowGetValueMethod.isNullOrBlank() &&
            (!stateFlowUpdateStateMethod.isNullOrBlank() || !stateFlowSetValueMethod.isNullOrBlank())

    val hasFallbackUi: Boolean
        get() = !popupDialogClass.isNullOrBlank() &&
            !popupDialogMethod.isNullOrBlank() &&
            popupDialogParamTypes.isNotEmpty()

    val isUsable: Boolean
        get() = hasPrimary || hasFallbackUi

    fun toJson(): JSONObject = JSONObject().apply {
        put("readStoreClass", readStoreClass ?: JSONObject.NULL)
        put("viewModelClass", viewModelClass ?: JSONObject.NULL)
        put("stateFlowImplClass", stateFlowImplClass ?: JSONObject.NULL)
        put("stateFlowGetValueMethod", stateFlowGetValueMethod ?: JSONObject.NULL)
        put("stateFlowUpdateStateMethod", stateFlowUpdateStateMethod ?: JSONObject.NULL)
        put("stateFlowSetValueMethod", stateFlowSetValueMethod ?: JSONObject.NULL)
        put("popupDialogClass", popupDialogClass ?: JSONObject.NULL)
        put("popupDialogMethod", popupDialogMethod ?: JSONObject.NULL)
        put("popupDialogParamTypes", JSONArray(popupDialogParamTypes))
    }

    companion object {
        fun fromJson(json: JSONObject): HookTargets {
            fun optStr(key: String): String? =
                if (json.isNull(key)) null else json.optString(key).takeIf { it.isNotBlank() }

            val params = mutableListOf<String>()
            json.optJSONArray("popupDialogParamTypes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(params::add)
                }
            }
            return HookTargets(
                readStoreClass = optStr("readStoreClass"),
                viewModelClass = optStr("viewModelClass"),
                stateFlowImplClass = optStr("stateFlowImplClass"),
                stateFlowGetValueMethod = optStr("stateFlowGetValueMethod"),
                stateFlowUpdateStateMethod = optStr("stateFlowUpdateStateMethod"),
                stateFlowSetValueMethod = optStr("stateFlowSetValueMethod"),
                popupDialogClass = optStr("popupDialogClass"),
                popupDialogMethod = optStr("popupDialogMethod"),
                popupDialogParamTypes = params,
            )
        }
    }
}

/**
 * 持久化到目标应用私有 SharedPreferences 的定位缓存。
 * 按 versionCode + lastUpdateTime + CACHE_SCHEMA_VERSION 校验，
 * 命中后日常冷启动不加载 libdexkit.so，零扫描耗时。
 */
object TargetCache {
    private const val PREFS_NAME = "yunx_nopopup_xposed_cache"
    private const val KEY_SCHEMA = "schema_version"
    private const val KEY_VERSION_CODE = "app_version_code"
    private const val KEY_LAST_UPDATE_TIME = "app_last_update_time"
    private const val KEY_PAYLOAD = "targets_json"
    private const val CACHE_SCHEMA_VERSION = 1

    fun load(context: Context, versionCode: Long, lastUpdateTime: Long): HookTargets? {
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getInt(KEY_SCHEMA, -1) != CACHE_SCHEMA_VERSION) return null
            if (prefs.getLong(KEY_VERSION_CODE, -1L) != versionCode) return null
            if (prefs.getLong(KEY_LAST_UPDATE_TIME, -1L) != lastUpdateTime) return null
            val raw = prefs.getString(KEY_PAYLOAD, null) ?: return null
            HookTargets.fromJson(JSONObject(raw)).takeIf { it.isUsable }
        }.getOrNull()
    }

    fun save(context: Context, versionCode: Long, lastUpdateTime: Long, targets: HookTargets) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putInt(KEY_SCHEMA, CACHE_SCHEMA_VERSION)
                .putLong(KEY_VERSION_CODE, versionCode)
                .putLong(KEY_LAST_UPDATE_TIME, lastUpdateTime)
                .putString(KEY_PAYLOAD, targets.toJson().toString())
                .apply()
        }
    }

    fun clear(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        }
    }
}
