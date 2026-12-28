package com.github.tvbox.osc.mobile.ext.adblock

import com.orhanobut.hawk.Hawk
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 去广告插件的开关、用户规则与清洗统计（Hawk 持久化）。 */
object AdblockStore {
    private const val KEY_ENABLED = "adblock_enabled"
    private const val KEY_DEEP = "adblock_deep_clean"
    private const val KEY_RULES = "adblock_user_rules"
    private const val KEY_HITS = "adblock_stat_hits"
    private const val KEY_SEGMENTS = "adblock_stat_segments"
    private const val KEY_SAVED_SECONDS = "adblock_stat_saved_seconds"
    private const val KEY_LOG = "adblock_log"

    var enabled: Boolean
        get() = Hawk.get(KEY_ENABLED, true)
        set(value) { Hawk.put(KEY_ENABLED, value) }

    /** 深度清洗（PTS 探针）：默认关，开启后起播可能多等数秒并产生探测流量。 */
    var deepClean: Boolean
        get() = Hawk.get(KEY_DEEP, false)
        set(value) { Hawk.put(KEY_DEEP, value) }

    /** 用户规则：一行一条，`host:域名片段` 按域名拦截，其余按正则匹配分片 URL（# 开头为注释）。 */
    var userRules: String
        get() = Hawk.get(KEY_RULES, "")
        set(value) { Hawk.put(KEY_RULES, value) }

    val hits: Int get() = Hawk.get(KEY_HITS, 0)
    val removedSegments: Int get() = Hawk.get(KEY_SEGMENTS, 0)
    val savedSeconds: Long get() = Hawk.get(KEY_SAVED_SECONDS, 0L)

    val log: List<String>
        get() = Hawk.get(KEY_LOG, "").split('\n').filter { it.isNotBlank() }

    @Synchronized
    fun record(host: String, segments: Int, savedSec: Double, detail: String = "") {
        Hawk.put(KEY_HITS, hits + 1)
        Hawk.put(KEY_SEGMENTS, removedSegments + segments)
        Hawk.put(KEY_SAVED_SECONDS, savedSeconds + savedSec.toLong())
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
        val line = "$time $host 删 $segments 段 · 省 ${"%.0f".format(savedSec)} 秒" +
            if (detail.isNotEmpty()) "（$detail）" else ""
        val lines = (listOf(line) + log).take(30)
        Hawk.put(KEY_LOG, lines.joinToString("\n"))
    }

    /** 30% 总阀回滚只记日志，不计清洗统计。 */
    @Synchronized
    fun recordAbort(host: String, removed: Int, total: Int) {
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
        val line = "$time $host 总阀回滚：拟删 $removed/$total 段超 30%，用原地址"
        Hawk.put(KEY_LOG, (listOf(line) + log).take(30).joinToString("\n"))
    }

    fun clearStats() {
        Hawk.put(KEY_HITS, 0)
        Hawk.put(KEY_SEGMENTS, 0)
        Hawk.put(KEY_SAVED_SECONDS, 0L)
        Hawk.put(KEY_LOG, "")
    }
}
