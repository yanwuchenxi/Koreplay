package com.github.tvbox.osc.mobile.plugins.manager

import java.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/** Compatibility is signed by the issuer; APK build numbers are informational. */
object PluginCompatibility {
    /** Inputs are digests of the exact signed manifests, never filenames or version numbers. */
    @JvmStatic
    fun contractFingerprint(hostDigest: String, abi: String, plugins: Map<String, String>): String =
        buildString {
            append("contracts-v1|").append(abi).append('|').append(hostDigest)
            for ((id, digest) in plugins.toSortedMap()) append('|').append(id).append('=').append(digest)
        }

    /** Check peers only against plugins accepted by the host, preserving independent failures. */
    @JvmStatic
    fun checkInstalled(candidates: Map<String, JSONObject>, catalog: JSONObject): Map<String, String> {
        val failures = linkedMapOf<String, String>()
        for ((id, plugin) in candidates) {
            try { check(plugin, catalog) } catch (error: Exception) {
                failures[id] = error.message ?: "插件与本体不兼容"
            }
        }
        val accepted = candidates.filterKeys { it !in failures }
        for ((id, consumer) in accepted) {
            for ((other, provider) in accepted) {
                if (id == other) continue
                try { checkPair(consumer, provider) } catch (error: Exception) {
                    failures[id] = error.message ?: "插件接口不兼容"
                }
            }
        }
        return failures
    }

    @JvmStatic
    fun check(plugin: JSONObject, catalog: JSONObject) {
        require(plugin.getInt("schema") == 2) { "此插件为旧测试格式，请更新一次插件；新版支持保留插件升级本体" }
        val system = catalog.getJSONObject("pluginSystem")
        require(system.getInt("schema") == 2) { "请更新本体以支持此插件格式" }
        val compatibility = plugin.getJSONObject("compatibility")
        val minimum = compatibility.getInt("hostApiMin")
        val maximum = compatibility.getInt("hostApiMax")
        require(minimum > 0 && maximum >= minimum && system.getInt("hostApi") in minimum..maximum) {
            "插件接口与本体不兼容，请更新本体或此插件"
        }
        val id = plugin.getString("pluginId")
        if (plugin.optString("kind") == "extension") {
            // Extensions are not listed in the host catalog; they share one extension interface version.
            require(!system.getJSONObject("apis").has(id) && id.matches(Regex("[a-z][a-z0-9]{0,39}"))) { "扩展插件编号无效" }
            require(system.optInt("extensionApi", -1) == compatibility.getInt("pluginApi")) {
                "此扩展插件需要更新本体后才能使用"
            }
        } else {
            require(system.getJSONObject("apis").optInt(id, -1) == compatibility.getInt("pluginApi")) {
                "此插件接口版本不受本体支持"
            }
        }
        require(compatibility.getString("keyId") == system.getString("keyId")) { "此插件使用了不受支持的加密密钥版本" }
        checkSymbols(compatibility.getJSONObject("imports").optString("host"), system.getString("exports"), "插件需要的本体接口不可用，请更新此插件或本体")
        checkSymbols(system.getJSONObject("imports").optString(id), compatibility.getString("exports"), "插件缺少本体需要的接口，请更新此插件")
        checkSymbols(compatibility.optString("resources"), system.optString("resources"), "插件需要的界面资源不可用，请更新此插件或本体")
    }

    @JvmStatic
    fun checkPair(consumer: JSONObject, provider: JSONObject) {
        val required = consumer.getJSONObject("compatibility").getJSONObject("imports").optString(provider.getString("pluginId"))
        checkSymbols(required, provider.getJSONObject("compatibility").getString("exports"),
            "${consumer.getString("pluginId")} 与 ${provider.getString("pluginId")} 插件接口不兼容，请更新受影响的插件")
    }

    private fun checkSymbols(required: String?, provided: String, message: String) {
        if (required.isNullOrEmpty()) return
        val offered = symbols(provided)
        // A class that gains interfaces stays binary compatible with callers
        // built against the older shape: R8 drops unused interfaces, so a new
        // library using one resurrects it (RecyclerView/NestedScrollingChild
        // when Material arrived). Losing an interface, changing the
        // superclass, or changing the remaining access flags still breaks.
        val offeredClasses = offered.mapNotNull { parseClassSymbol(it) }.associateBy { it.name }
        val satisfied = symbols(required).all { symbol ->
            if (symbol in offered) return@all true
            val needed = parseClassSymbol(symbol) ?: return@all false
            val candidate = offeredClasses[needed.name] ?: return@all false
            candidate.flags == needed.flags && candidate.superclass == needed.superclass &&
                candidate.interfaces.containsAll(needed.interfaces)
        }
        require(satisfied) { message }
    }

    private class ClassSymbol(val name: String, val flags: String, val superclass: String, val interfaces: Set<String>)

    private fun parseClassSymbol(symbol: String): ClassSymbol? {
        val parts = symbol.split('|')
        if (parts.size != 5 || parts[0] != "C") return null
        return ClassSymbol(parts[1], parts[2], parts[3],
            parts[4].split(',').filter { it.isNotEmpty() }.toSet())
    }

    // Startup checks every installed plugin against the host and each other, so the same ~30k-symbol
    // sets would otherwise be decompressed again for every pair. Keyed by the encoded string itself.
    private val decoded = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Set<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<String>>?) = size > 32
    })

    private fun symbols(encoded: String): Set<String> = decoded[encoded] ?: decode(encoded).also { decoded[encoded] = it }

    private fun decode(encoded: String): Set<String> {
        require(encoded.length <= 8 * 1024 * 1024) { "插件接口信息过大" }
        val result = HashSet<String>()
        var total = 0L
        GZIPInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded))).bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                total += line.length + 1
                require(total <= 64L * 1024 * 1024 && result.size < 1_000_000) { "插件接口信息过大" }
                if (line.isNotEmpty()) result.add(canonicalSymbol(line))
            }
        }
        return result
    }

    private fun canonicalSymbol(symbol: String): String {
        // R8 flips abstract/final between builds depending on which callers
        // survive; neither flag affects binary linkage for existing callers.
        if (symbol.startsWith("C|")) {
            val parts = symbol.split('|')
            if (parts.size < 4) return symbol
            val flags = parts[2].toIntOrNull() ?: return symbol
            return (parts.take(2) + (flags and 0x410.inv()).toString() + parts.drop(3)).joinToString("|")
        }
        if (!symbol.startsWith("M|")) return symbol
        val separator = symbol.lastIndexOf('|')
        if (separator <= 1) return symbol
        val flags = symbol.substring(separator + 1).toIntOrNull() ?: return symbol
        if ((flags and 0x08) == 0 || (flags and 0x10) == 0) return symbol
        return symbol.substring(0, separator + 1) + (flags and 0x10.inv())
    }
}
