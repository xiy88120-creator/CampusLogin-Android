package com.campus.autologin.data

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class QualityStatsSnapshot(
    val todayAttempts: Int,
    val todaySuccesses: Int,
    val totalAttempts: Int,
    val totalSuccesses: Int,
    val averageSuccessCostMs: Long,
    val mostUsedMethod: AuthStrategyMode?,
    val trackedNetworks: Int
) {
    val todaySuccessRate: Int
        get() = if (todayAttempts > 0) (todaySuccesses * 100 / todayAttempts) else 0

    val totalSuccessRate: Int
        get() = if (totalAttempts > 0) (totalSuccesses * 100 / totalAttempts) else 0
}

/**
 * 完全保存在本机的连接质量与策略学习数据。
 * 每个 SSID 独立评分：成功率优先，成功平均耗时用于同成功率下的排序。
 */
class ConnectionStatsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun orderedMethods(ssid: String): List<AuthStrategyMode> = synchronized(LOCK) {
        val network = readRoot().optJSONObject(KEY_NETWORKS)?.optJSONObject(networkKey(ssid))
        AuthStrategyMode.orderedConcreteMethods.sortedWith(
            compareByDescending<AuthStrategyMode> { methodScore(network?.optJSONObject(it.id)) }
                .thenBy { it.stepIndex }
        )
    }

    fun recordMethodAttempt(ssid: String, method: AuthStrategyMode) = synchronized(LOCK) {
        if (method == AuthStrategyMode.AUTO) return@synchronized
        val root = readRoot()
        val methodJson = methodJson(root, ssid, method)
        methodJson.put("a", methodJson.optInt("a") + 1)
        writeRoot(root)
    }

    fun recordMethodSuccess(ssid: String, method: AuthStrategyMode, costMs: Long) = synchronized(LOCK) {
        if (method == AuthStrategyMode.AUTO) return@synchronized
        val root = readRoot()
        val methodJson = methodJson(root, ssid, method)
        methodJson.put("s", methodJson.optInt("s") + 1)
        methodJson.put("c", methodJson.optLong("c") + costMs.coerceAtLeast(1L))
        writeRoot(root)
    }

    fun recordLoginResult(success: Boolean, costMs: Long) = synchronized(LOCK) {
        val root = readRoot()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        if (root.optString("day") != today) {
            root.put("day", today)
            root.put("todayAttempts", 0)
            root.put("todaySuccesses", 0)
        }
        root.put("todayAttempts", root.optInt("todayAttempts") + 1)
        root.put("totalAttempts", root.optInt("totalAttempts") + 1)
        if (success) {
            root.put("todaySuccesses", root.optInt("todaySuccesses") + 1)
            root.put("totalSuccesses", root.optInt("totalSuccesses") + 1)
            root.put("totalSuccessCostMs", root.optLong("totalSuccessCostMs") + costMs.coerceAtLeast(0L))
        }
        writeRoot(root)
    }

    fun snapshot(): QualityStatsSnapshot = synchronized(LOCK) {
        val root = readRoot()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val isToday = root.optString("day") == today
        val totalSuccesses = root.optInt("totalSuccesses")
        var mostUsedMethod: AuthStrategyMode? = null
        var mostAttempts = 0
        val networks = root.optJSONObject(KEY_NETWORKS)
        if (networks != null) {
            val keys = networks.keys()
            while (keys.hasNext()) {
                val network = networks.optJSONObject(keys.next()) ?: continue
                AuthStrategyMode.orderedConcreteMethods.forEach { method ->
                    val attempts = network.optJSONObject(method.id)?.optInt("a") ?: 0
                    if (attempts > mostAttempts) {
                        mostAttempts = attempts
                        mostUsedMethod = method
                    }
                }
            }
        }
        QualityStatsSnapshot(
            todayAttempts = if (isToday) root.optInt("todayAttempts") else 0,
            todaySuccesses = if (isToday) root.optInt("todaySuccesses") else 0,
            totalAttempts = root.optInt("totalAttempts"),
            totalSuccesses = totalSuccesses,
            averageSuccessCostMs = if (totalSuccesses > 0) {
                root.optLong("totalSuccessCostMs") / totalSuccesses
            } else 0L,
            mostUsedMethod = mostUsedMethod,
            trackedNetworks = networks?.length() ?: 0
        )
    }

    private fun methodScore(json: JSONObject?): Double {
        val attempts = json?.optInt("a") ?: 0
        val successes = json?.optInt("s") ?: 0
        if (attempts == 0) return 0.35
        if (successes == 0) return 0.0
        val successRate = successes.toDouble() / attempts.toDouble()
        val averageCost = json?.optLong("c")?.takeIf { it > 0L }?.div(successes) ?: 10_000L
        val speedScore = (1_800.0 / averageCost.toDouble()).coerceIn(0.0, 1.0)
        return successRate * 0.8 + speedScore * 0.2
    }

    private fun methodJson(root: JSONObject, ssid: String, method: AuthStrategyMode): JSONObject {
        val networks = root.optJSONObject(KEY_NETWORKS) ?: JSONObject().also { root.put(KEY_NETWORKS, it) }
        val network = networks.optJSONObject(networkKey(ssid)) ?: JSONObject().also {
            networks.put(networkKey(ssid), it)
        }
        return network.optJSONObject(method.id) ?: JSONObject().also { network.put(method.id, it) }
    }

    private fun readRoot(): JSONObject = runCatching {
        JSONObject(prefs.getString(KEY_DATA, "{}").orEmpty())
    }.getOrElse { JSONObject() }

    private fun writeRoot(root: JSONObject) {
        // 与 LogStore 同样的问题：每个组件各 new 一个实例，实例锁管不住并发，
        // apply 又是异步写，前后两次读改写会互相覆盖，策略学习数据会莫名倒退。
        prefs.edit().putString(KEY_DATA, root.toString()).commit()
    }

    private fun networkKey(ssid: String): String = ssid.trim().ifEmpty { "unknown" }

    companion object {
        private val LOCK = Any()
        private const val PREFS_NAME = "campus_connection_quality"
        private const val KEY_DATA = "stats"
        private const val KEY_NETWORKS = "networks"
    }
}
