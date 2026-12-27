package com.github.tvbox.osc.mobile.plugins.vpm

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.fongmi.vodplus.module.CrawlerEngine
import com.fongmi.vodplus.module.HostServices
import com.fongmi.vodplus.module.ModuleEntry
import com.fongmi.vodplus.module.ModuleEnvironment
import com.fongmi.vodplus.module.ModuleSource
import com.fongmi.vodplus.module.ModuleTasks
import com.fongmi.vodplus.module.catalog.CatalogHost
import com.fongmi.vodplus.module.font.FontHost
import com.fongmi.vodplus.module.settings.ConfigHost
import com.fongmi.vodplus.module.settings.SettingsHost
import com.github.tvbox.osc.api.ApiConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 管理界面展示的模块快照。 */
data class VpmModuleInfo(
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Int,
    val kind: String,
    val description: String,
    val developer: String,
    val signer: String,
    val enabled: Boolean,
    val loaded: Boolean,
    val hasEntry: Boolean,
    val lifecycle: Boolean,
    val desktopRoute: String,
)

/** 已验签、等待用户信任确认的安装请求。 */
class VpmPendingInstall internal constructor(
    val info: VpmModuleInfo,
    val firstInstall: Boolean,
    val signerChanged: Boolean,
    internal val pack: ModulePackage,
    internal val stagedArchive: File,
    internal val previousVersionCode: Int,
)

/**
 * VodPlus VPM 模块运行时（第一批：核心运行时）。
 *
 * 与 koreplugin 插件系统并行：koreplugin 是鲸落影视自有能力拆分，VPM 是第三方
 * 签名模块包（.vpm）。第二批 2a 接入内容源引擎分发、账号站源、Catalog、
 * Config/Settings、字体服务；详情插槽、皮肤、代理/VPN 在后续批次接入，
 * 届时再扩 supports。
 */
object VpmRuntime {

    /** 本批已实现并可声明的能力（contracts.json supports 子集）。 */
    val SUPPORTED = setOf(
        "lifecycle", "lifecycle.visibility", "tasks", "network.events",
        "catalog", "catalog.live", "history", "favorites",
        "settings", "config", "config.module", "theme", "fonts",
    )

    private const val TAG = "VpmRuntime"
    private const val MAX_ARCHIVE_BYTES = 512L * 1024 * 1024
    private const val LOG_LIMIT = 200

    private lateinit var app: Context
    private val lock = Any()
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { action ->
        Thread(action, "VPM-Lifecycle").apply { isDaemon = true }
    }

    internal class Record(
        val manifest: ModuleManifest,
        val signer: String,
        val digest: String,
        var enabled: Boolean,
        var installedVersionCode: Int,
    ) {
        val id: String get() = manifest.id
        var entry: ModuleEntry? = null
        var engine: CrawlerEngine? = null
        var loader: ClassLoader? = null

        fun moduleDir(): File =
            File(app.noBackupFilesDir, "vpm/modules/$id/$digest")
        var environment: Environment? = null
        var taskScope: ModuleTaskScope? = null
        var ready: Boolean = false
        var foregroundSent: Boolean = false
    }

    internal val fonts = VpmFonts()
    internal val settings = VpmSettings()
    private val records = LinkedHashMap<String, Record>()

    /**
     * 已创建引擎的无锁快照。normalizeConfig/clearEngines 可能在配置加载线程
     * 被调用，而生命周期线程持锁等待配置激活完成，走快照避免死锁。
     */
    @Volatile
    private var engineSnapshot: List<Triple<String, CrawlerEngine, ClassLoader>> = emptyList()

    internal fun engineSnapshot(): List<Triple<String, CrawlerEngine, ClassLoader>> =
        engineSnapshot

    private fun dropEngineSnapshot(id: String) {
        engineSnapshot = engineSnapshot.filterNot { it.first == id }
    }
    private val sources = LinkedHashMap<String, ModuleSource>()
    private val logRing = ArrayDeque<String>()
    private var hostReady = false
    private var foreground = false
    private var startedActivities = 0

    private val _modules = MutableStateFlow<List<VpmModuleInfo>>(emptyList())
    val modules: StateFlow<List<VpmModuleInfo>> = _modules.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    @JvmStatic
    fun appContext(): Context = app

    @JvmStatic
    fun log(moduleId: String, message: String) {
        // 日志不记录令牌、订阅与播放地址；模块自报内容只进环形缓冲与 logcat。
        val line = "[$moduleId] ${message.take(500)}"
        Log.i(TAG, line)
        synchronized(logRing) {
            logRing.addLast(line)
            while (logRing.size > LOG_LIMIT) logRing.removeFirst()
            _logs.value = logRing.toList()
        }
    }

    private fun root(): File = File(app.noBackupFilesDir, "vpm").apply { mkdirs() }
    private fun registryFile(): File = File(root(), "registry.json")
    private fun moduleDir(record: Record): File = File(root(), "modules/${record.id}/${record.digest}")
    private fun dataDir(id: String): File = File(root(), "data/$id").apply { mkdirs() }
    private fun processAbi(): String =
        (if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) Build.SUPPORTED_64_BIT_ABIS
        else Build.SUPPORTED_ABIS).firstOrNull() ?: "arm64-v8a"

    /** Application.onCreate 调用：读注册表、挂前后台计数。模块入口不在此主动加载。 */
    fun init(application: Application) {
        synchronized(lock) {
            if (::app.isInitialized) return
            app = application.applicationContext
            loadRegistry()
            publish()
            runCatching { VpmEngines.register() }
            runCatching { fonts.restoreCurrent() }
        }
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                synchronized(lock) {
                    startedActivities++
                    if (startedActivities == 1) {
                        foreground = true
                        dispatchVisibilityLocked(foreground = true)
                    }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                synchronized(lock) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    if (startedActivities == 0) {
                        foreground = false
                        dispatchVisibilityLocked(foreground = false)
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** 主功能就绪后调用：仅主动加载声明 lifecycle 的已启用模块并派发 onHostReady。 */
    fun onHostReady() {
        val targets: List<Record>
        synchronized(lock) {
            if (hostReady) return
            hostReady = true
            targets = records.values.filter { it.enabled && it.manifest.lifecycle }
        }
        lifecycleExecutor.execute {
            for (record in targets) {
                synchronized(lock) {
                    if (!record.enabled || records[record.id] !== record) continue
                    if (ensureLoadedLocked(record)) dispatchReadyLocked(record)
                }
            }
            publish()
        }
    }

    fun onTrimMemory(level: Int) {
        val targets: List<Record>
        synchronized(lock) { targets = records.values.filter { it.ready } }
        for (record in targets) {
            ModuleCalls.run(record.id, "onTrimMemory") { record.entry?.onTrimMemory(level) }
        }
    }

    private fun dispatchVisibilityLocked(foreground: Boolean) {
        if (!hostReady) return
        val targets = records.values.filter { it.ready }
        lifecycleExecutor.execute {
            for (record in targets) {
                synchronized(lock) {
                    if (!record.ready) return@synchronized
                    if (foreground && !record.foregroundSent) {
                        record.foregroundSent = true
                        ModuleCalls.run(record.id, "onHostForeground") { record.entry?.onHostForeground() }
                    } else if (!foreground && record.foregroundSent) {
                        record.foregroundSent = false
                        ModuleCalls.run(record.id, "onHostBackground") { record.entry?.onHostBackground() }
                    }
                }
            }
        }
    }

    // ---- 注册表 ----

    private fun loadRegistry() {
        val file = registryFile()
        if (!file.isFile) return
        runCatching {
            val array = JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("modules") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.getString("id")
                val digest = item.getString("digest")
                val archive = File(root(), "modules/$id/$digest/module.vpm")
                if (!archive.isFile) continue
                val pack = ModulePackage(archive)
                if (pack.manifest.id != id || pack.digest != digest) continue
                records[id] = Record(
                    manifest = pack.manifest,
                    signer = pack.signer,
                    digest = digest,
                    enabled = item.optBoolean("enabled", true),
                    installedVersionCode = item.optInt("installedVersionCode", pack.manifest.versionCode),
                )
            }
        }.onFailure { log("host", "注册表读取失败：${it.javaClass.simpleName}") }
    }

    private fun saveRegistryLocked() {
        val array = JSONArray()
        for (record in records.values) {
            array.put(
                JSONObject()
                    .put("id", record.id)
                    .put("digest", record.digest)
                    .put("enabled", record.enabled)
                    .put("installedVersionCode", record.installedVersionCode)
            )
        }
        val file = registryFile()
        val temp = File(file.parentFile, "registry.json.tmp")
        temp.writeText(JSONObject().put("modules", array).toString(), Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.writeText(temp.readText(Charsets.UTF_8), Charsets.UTF_8)
            temp.delete()
        }
    }

    private fun publish() {
        synchronized(lock) {
            _modules.value = records.values.map { record ->
                VpmModuleInfo(
                    id = record.id,
                    name = record.manifest.name,
                    version = record.manifest.version,
                    versionCode = record.manifest.versionCode,
                    kind = record.manifest.kind,
                    description = record.manifest.description,
                    developer = record.manifest.developer,
                    signer = record.signer,
                    enabled = record.enabled,
                    loaded = record.entry != null,
                    hasEntry = record.manifest.entry.isNotEmpty(),
                    lifecycle = record.manifest.lifecycle,
                    desktopRoute = record.manifest.desktopRoute,
                )
            }.sortedBy { it.name.lowercase() }
        }
    }

    // ---- 安装事务 ----

    /**
     * 复制并验签待安装包，不改变已安装状态。调用方在 IO 线程执行；
     * 首次安装或发布者迁移需经用户信任确认后再 [commitInstall]。
     */
    fun prepareInstall(uri: Uri): VpmPendingInstall {
        val staging = File(app.cacheDir, "vpm-install").apply { mkdirs() }
        val staged = File(staging, "pending-${System.nanoTime()}.vpm")
        try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_ARCHIVE_BYTES) throw IOException("模块包超过 512 MiB 限制")
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IOException("无法读取所选文件")
            staged.setReadOnly()
            val pack = ModulePackage(staged)
            val manifest = pack.manifest
            manifest.requireCurrentSdk()
            if (manifest.abi != "any" && manifest.abi != processAbi()) {
                throw IllegalArgumentException("模块架构 ${manifest.abi} 与当前进程 ${processAbi()} 不匹配")
            }
            synchronized(lock) {
                val existing = records[manifest.id]
                if (existing != null) {
                    if (manifest.versionCode < existing.manifest.versionCode) {
                        throw IllegalArgumentException("拒绝降级安装（已装 ${existing.manifest.version}）")
                    }
                    val sameSigner = pack.signer == existing.signer
                    val transition = pack.previousSigner == existing.signer
                    if (!sameSigner && !transition) {
                        throw SecurityException("模块发布者与已安装版本不一致")
                    }
                }
                val info = VpmModuleInfo(
                    id = manifest.id, name = manifest.name, version = manifest.version,
                    versionCode = manifest.versionCode, kind = manifest.kind,
                    description = manifest.description, developer = manifest.developer,
                    signer = pack.signer, enabled = existing?.enabled ?: true,
                    loaded = false, hasEntry = manifest.entry.isNotEmpty(),
                    lifecycle = manifest.lifecycle, desktopRoute = manifest.desktopRoute,
                )
                return VpmPendingInstall(
                    info = info,
                    firstInstall = existing == null,
                    signerChanged = existing != null && pack.signer != existing.signer,
                    pack = pack,
                    stagedArchive = staged,
                    previousVersionCode = existing?.manifest?.versionCode ?: 0,
                )
            }
        } catch (error: Exception) {
            staged.delete()
            throw error
        }
    }

    fun discardInstall(pending: VpmPendingInstall) {
        pending.stagedArchive.delete()
    }

    /**
     * 原子切换到新版本：staging 解包完成后按 ID+摘要改名落位，失败保留旧版。
     * 含原生库且旧实例已加载时，新版在下次启动生效（旧实例不强行替换）。
     */
    fun commitInstall(pending: VpmPendingInstall) {
        val manifest = pending.pack.manifest
        val target = File(root(), "modules/${manifest.id}/${pending.pack.digest}")
        synchronized(lock) {
                try {
                    val existing = records[manifest.id]
                    if (!target.isDirectory) {
                        val stagingDir = File(root(), "modules/${manifest.id}/.staging-${pending.pack.digest}")
                        stagingDir.deleteRecursively()
                        pending.pack.extract(stagingDir)
                        val archiveCopy = File(stagingDir, "module.vpm")
                        pending.stagedArchive.copyTo(archiveCopy, overwrite = true)
                        archiveCopy.setReadOnly()
                        target.parentFile?.mkdirs()
                        if (!stagingDir.renameTo(target)) throw IOException("模块目录切换失败")
                    }
                    val wasLoaded = existing?.entry != null
                    val nativeSwap = wasLoaded && manifest.files.keys.any { it.endsWith(".so") }
                    if (existing != null && !nativeSwap) stopRecordLocked(existing, uninstall = false)
                    val record = Record(
                        manifest = manifest,
                        signer = pending.pack.signer,
                        digest = pending.pack.digest,
                        enabled = existing?.enabled ?: true,
                        installedVersionCode = existing?.installedVersionCode ?: 0,
                    )
                    records[manifest.id] = record
                    saveRegistryLocked()
                    log(manifest.id, "已安装 ${manifest.version}")
                    if (record.enabled && manifest.lifecycle && hostReady && !nativeSwap) {
                        if (ensureLoadedLocked(record)) {
                            dispatchInstallLocked(record, pending.previousVersionCode)
                            dispatchReadyLocked(record)
                        }
                    }
                    publish()
                } catch (error: Exception) {
                    log(manifest.id, "安装失败：${error.message ?: error.javaClass.simpleName}")
                    throw error
                } finally {
                    pending.stagedArchive.delete()
                }
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        lifecycleExecutor.execute {
            synchronized(lock) {
                val record = records[id] ?: return@synchronized
                if (record.enabled == enabled) return@synchronized
                record.enabled = enabled
                saveRegistryLocked()
                if (!enabled) {
                    if (record.entry != null) {
                        ModuleCalls.run(id, "onDisable") { record.entry?.onDisable() }
                    }
                    record.ready = false
                    record.foregroundSent = false
                    record.taskScope?.close()
                    record.taskScope = null
                    removeSourcesLocked(id)
                    dropEngineSnapshot(id)
                    VpmEngines.releaseModule(id)
                    VpmConfigStore.restore(id)
                    fonts.onModuleGone(id)
                } else if (record.manifest.lifecycle && hostReady) {
                    if (ensureLoadedLocked(record)) {
                        dispatchInstallLocked(record, record.installedVersionCode)
                        dispatchReadyLocked(record)
                    }
                }
                publish()
            }
        }
    }

    /** 卸载保留模块数据目录，仅移除包与注册表项。 */
    fun uninstall(id: String) {
        lifecycleExecutor.execute {
            synchronized(lock) {
                val record = records.remove(id) ?: return@synchronized
                stopRecordLocked(record, uninstall = true)
                saveRegistryLocked()
                File(root(), "modules/$id").deleteRecursively()
                log(id, "已卸载（数据保留）")
                publish()
            }
        }
    }

    private fun stopRecordLocked(record: Record, uninstall: Boolean) {
        val entry = record.entry
        if (entry != null) {
            if (record.ready || record.enabled) {
                ModuleCalls.run(record.id, "onDisable") { entry.onDisable() }
            }
            if (uninstall) ModuleCalls.run(record.id, "onUninstall") { entry.onUninstall() }
            ModuleCalls.run(record.id, "close") { entry.close() }
        }
        record.taskScope?.close()
        record.taskScope = null
        dropEngineSnapshot(record.id)
        VpmEngines.releaseModule(record.id)
        if (uninstall) {
            VpmConfigStore.restore(record.id)
            fonts.onModuleGone(record.id)
        }
        record.entry = null
        record.engine = null
        record.loader = null
        record.environment = null
        record.ready = false
        record.foregroundSent = false
        removeSourcesLocked(record.id)
    }

    private fun removeSourcesLocked(moduleId: String) {
        sources.keys.removeAll { it.startsWith("$moduleId/") }
        runCatching {
            ApiConfig.get().removeModuleSources(VpmEngines.sourceKeyPrefix(moduleId))
        }
    }

    // ---- 引擎与记录访问（供 VpmEngines/VpmFonts/VpmConfig） ----

    internal fun recordOf(id: String): Record? = synchronized(lock) { records[id] }

    internal fun enabledRecords(): List<Record> =
        synchronized(lock) { records.values.filter { it.enabled } }

    /** 已启用模块的引擎（按注册顺序，入口按需加载）。 */
    internal fun enabledEngines(): List<Triple<String, CrawlerEngine, ClassLoader>> {
        val targets = synchronized(lock) { records.values.filter { it.enabled } }
        val result = mutableListOf<Triple<String, CrawlerEngine, ClassLoader>>()
        for (record in targets) {
            engineTriple(record)?.let { result += it }
        }
        return result
    }

    /** 已加载模块的引擎（不触发新加载），供 clear/release。 */
    internal fun loadedEngines(): List<Triple<String, CrawlerEngine, ClassLoader>> {
        val targets = synchronized(lock) { records.values.filter { it.entry != null } }
        return targets.mapNotNull { record ->
            val engine = record.engine
            val loader = record.loader
            if (engine != null && loader != null) Triple(record.id, engine, loader) else null
        }
    }

    internal fun engineOf(id: String): Pair<CrawlerEngine, ClassLoader>? {
        val record = synchronized(lock) { records[id] } ?: return null
        val engine = record.engine
        val loader = record.loader
        return if (engine != null && loader != null) engine to loader else null
    }

    private fun engineTriple(record: Record): Triple<String, CrawlerEngine, ClassLoader>? {
        synchronized(lock) {
            if (!record.enabled || records[record.id] !== record) return null
            if (!ensureLoadedLocked(record)) return null
            val loader = record.loader ?: return null
            val cached = record.engine
            if (cached != null) return Triple(record.id, cached, loader)
            val engine = runCatching {
                ModuleCalls.call(loader) { record.entry?.engine() }
            }.onFailure { log(record.id, "engine() 异常：${it.javaClass.simpleName}") }
                .getOrNull() ?: return null
            record.engine = engine
            engineSnapshot = engineSnapshot.filterNot { it.first == record.id } +
                Triple(record.id, engine, loader)
            VpmEngines.noteProxyEngine(record.id, engine)
            return Triple(record.id, engine, loader)
        }
    }

    // ---- 加载与生命周期 ----

    /** 实际使用时按需加载入口（页面打开等），不要求声明 lifecycle。 */
    fun entryFor(id: String): ModuleEntry? {
        synchronized(lock) {
            val record = records[id] ?: return null
            if (!record.enabled) return null
            return if (ensureLoadedLocked(record)) record.entry else null
        }
    }

    fun environmentFor(id: String): ModuleEnvironment? {
        synchronized(lock) {
            val record = records[id] ?: return null
            if (!record.enabled) return null
            return if (ensureLoadedLocked(record)) record.environment else null
        }
    }

    private fun ensureLoadedLocked(record: Record): Boolean {
        if (record.entry != null) return true
        val manifest = record.manifest
        if (manifest.entry.isEmpty()) return false
        return try {
            val dir = moduleDir(record)
            val archive = File(dir, "module.vpm")
            val nativeDir = File(dir, "lib/${processAbi()}")
            val loader = ModuleClassLoader(
                archive.path,
                File(app.codeCacheDir, "vpm/${record.id}").apply { mkdirs() }.path,
                if (nativeDir.isDirectory) nativeDir.path else null,
                ModuleEntry::class.java.classLoader,
                manifest.skin.bundled(),
            )
            val entryClass = loader.loadClass(manifest.entry)
            val entry = entryClass.getDeclaredConstructor().newInstance() as ModuleEntry
            val environment = Environment(record, loader)
            ModuleCalls.call(loader) { entry.attach(environment) }
            record.entry = entry
            record.loader = loader
            record.environment = environment
            true
        } catch (error: Exception) {
            log(record.id, "入口加载失败：${error.javaClass.simpleName}")
            false
        } catch (error: LinkageError) {
            log(record.id, "入口加载失败：${error.javaClass.simpleName}")
            false
        }
    }

    private fun dispatchInstallLocked(record: Record, previousVersionCode: Int) {
        val entry = record.entry ?: return
        if (record.installedVersionCode == 0) {
            ModuleCalls.run(record.id, "onInstall") { entry.onInstall() }
            ModuleCalls.run(record.id, "onEnable") { entry.onEnable() }
        } else if (record.installedVersionCode != record.manifest.versionCode) {
            ModuleCalls.run(record.id, "onUpdate") { entry.onUpdate(previousVersionCode) }
            ModuleCalls.run(record.id, "onEnable") { entry.onEnable() }
        } else {
            ModuleCalls.run(record.id, "onEnable") { entry.onEnable() }
        }
        record.installedVersionCode = record.manifest.versionCode
        saveRegistryLocked()
    }

    private fun dispatchReadyLocked(record: Record) {
        val entry = record.entry ?: return
        if (record.ready) return
        record.ready = true
        ModuleCalls.run(record.id, "onHostReady") { entry.onHostReady() }
        if (foreground && !record.foregroundSent) {
            record.foregroundSent = true
            ModuleCalls.run(record.id, "onHostForeground") { entry.onHostForeground() }
        }
    }

    // ---- 模块环境 ----

    private class Environment(
        private val record: Record,
        private val loader: ClassLoader,
    ) : ModuleEnvironment, HostServices {

        private val moduleContext: Context by lazy {
            val dir = File(VpmRuntime.root(), "modules/${record.id}/${record.digest}")
            runCatching {
                ModuleContext(app, record.id, File(dir, "module.vpm"), VpmRuntime.dataDir(record.id), loader)
            }.getOrElse { app }
        }

        override fun moduleId(): String = record.id
        override fun abi(): String = VpmRuntime.processAbi()
        override fun context(): Context = moduleContext
        override fun assetsDirectory(): File =
            File(VpmRuntime.root(), "modules/${record.id}/${record.digest}/assets")
        override fun nativeDirectory(): File =
            File(VpmRuntime.root(), "modules/${record.id}/${record.digest}/lib/${VpmRuntime.processAbi()}")
        override fun dataDirectory(): File = VpmRuntime.dataDir(record.id)
        override fun archive(): File =
            File(VpmRuntime.root(), "modules/${record.id}/${record.digest}/module.vpm")
        override fun host(): HostServices = this
        override fun supports(capability: String): Boolean = capability in SUPPORTED
        override fun catalog(): CatalogHost = VpmCatalog(record.id)
        override fun settings(): SettingsHost = VpmRuntime.settings
        override fun config(): ConfigHost = VpmConfig(record.id)
        override fun fonts(): FontHost = VpmRuntime.fonts

        override fun tasks(): ModuleTasks {
            synchronized(VpmRuntime.lock) {
                val scope = record.taskScope
                if (scope != null && scope.isActive) return scope
                val created = ModuleTaskScope(
                    { record.enabled && VpmRuntime.records[record.id] === record },
                    loader,
                ) { error -> log(record.id, "任务异常：${error.javaClass.simpleName}") }
                record.taskScope = created
                return created
            }
        }

        override fun log(moduleId: String, message: String) = VpmRuntime.log(moduleId, message)

        override fun request(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
        ): String {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method.uppercase()
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                if (!body.isNullOrEmpty()) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val stream = if (connection.responseCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream ?: connection.inputStream
                }
                return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }

        override fun registerSource(source: ModuleSource) {
            synchronized(VpmRuntime.lock) {
                VpmRuntime.sources["${source.moduleId}/${source.instanceId}"] = source
            }
            runCatching { ApiConfig.get().putModuleSource(VpmEngines.toSourceBean(source)) }
                .onFailure { log(record.id, "站源注册失败：${it.javaClass.simpleName}") }
        }

        override fun removeSource(moduleId: String, instanceId: String) {
            synchronized(VpmRuntime.lock) { VpmRuntime.sources.remove("$moduleId/$instanceId") }
            val key = VpmEngines.sourceKey(
                ModuleSource(moduleId, instanceId, "", "", "")
            )
            runCatching { ApiConfig.get().removeModuleSource(key) }
            VpmEngines.releaseKey(key)
        }
    }
}
