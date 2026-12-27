package com.github.tvbox.osc.mobile.plugins.vpm

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import coil3.ImageLoader
import coil3.request.ImageRequest
import com.fongmi.vodplus.module.ExternalResult
import com.fongmi.vodplus.module.ModuleEnvironment
import com.fongmi.vodplus.module.ModulePage
import com.fongmi.vodplus.module.PageHost
import com.fongmi.vodplus.module.PageWidgets
import com.fongmi.vodplus.module.VpnControl
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.function.Consumer

/**
 * 模块独立页面的最小宿主（第一批）。
 *
 * 只实现页面渲染、返回、消息、对话框、选择、异步请求、图片与同模块页面跳转；
 * 详情/播放/插槽/控件库/VPN 等未接入能力抛 UnsupportedOperationException，
 * 且 supports() 不声明对应能力。完整 PageHost 在后续批次补齐。
 */
class VpmPageActivity : ComponentActivity() {

    private var page: ModulePage? = null
    private var shown = false
    private val executor = Executors.newCachedThreadPool { action ->
        Thread(action, "VPM-Page").apply { isDaemon = true }
    }
    private var externalCallback: Consumer<ExternalResult>? = null
    private var permissionCallback: Consumer<Map<String, Boolean>>? = null

    private val externalLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            externalCallback?.accept(ExternalResult(result.resultCode, result.data))
            externalCallback = null
        }
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            permissionCallback?.accept(result)
            permissionCallback = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val moduleId = intent.getStringExtra(EXTRA_MODULE).orEmpty()
        val route = intent.getStringExtra(EXTRA_ROUTE).orEmpty()
        val instance = intent.getStringExtra(EXTRA_INSTANCE).orEmpty()
        val entry = VpmRuntime.entryFor(moduleId)
        val environment = VpmRuntime.environmentFor(moduleId)
        val provider = entry?.pages()
        if (entry == null || environment == null || provider == null) {
            Toast.makeText(this, "模块页面不可用", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val created = try {
            provider.create(route.ifEmpty { provider.settingsRoute() }, instance)
        } catch (error: Exception) {
            VpmRuntime.log(moduleId, "页面创建失败：${error.javaClass.simpleName}")
            null
        } catch (error: LinkageError) {
            VpmRuntime.log(moduleId, "页面创建失败：${error.javaClass.simpleName}")
            null
        }
        if (created == null) {
            Toast.makeText(this, "模块页面创建失败", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        page = created
        title = created.title().ifEmpty { route }
        val view = try {
            created.createView(PageHostImpl(moduleId, instance, environment), savedInstanceState)
        } catch (error: Exception) {
            VpmRuntime.log(moduleId, "页面渲染失败：${error.javaClass.simpleName}")
            null
        } catch (error: LinkageError) {
            VpmRuntime.log(moduleId, "页面渲染失败：${error.javaClass.simpleName}")
            null
        }
        if (view == null) {
            Toast.makeText(this, "模块页面渲染失败", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(view)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (page?.onBack() != true) finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (page != null && !shown) {
            shown = true
            ModuleCalls.run(intent.getStringExtra(EXTRA_MODULE).orEmpty(), "page.onVisible") {
                page?.onVisible()
            }
        }
    }

    override fun onPause() {
        if (shown) {
            shown = false
            ModuleCalls.run(intent.getStringExtra(EXTRA_MODULE).orEmpty(), "page.onHidden") {
                page?.onHidden()
            }
        }
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        page?.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        ModuleCalls.run(intent.getStringExtra(EXTRA_MODULE).orEmpty(), "page.destroy") {
            page?.destroy()
        }
        page = null
        executor.shutdownNow()
        super.onDestroy()
    }

    private inner class PageHostImpl(
        private val moduleId: String,
        private val instance: String,
        private val environment: ModuleEnvironment,
    ) : PageHost {
        override fun context(): Context = this@VpmPageActivity
        override fun environment(): ModuleEnvironment = environment
        override fun instanceId(): String = instance

        override fun openPage(route: String, instanceId: String) {
            startActivity(intent(this@VpmPageActivity, moduleId, route, instanceId))
        }

        override fun openSheet(route: String, instanceId: String) = openPage(route, instanceId)

        override fun back() = finish()

        override fun openDetail(sourceKey: String, mediaId: String, title: String, poster: String) {
            throw UnsupportedOperationException("宿主尚未接入模块详情跳转")
        }

        override fun play(url: String, title: String) {
            throw UnsupportedOperationException("宿主尚未接入模块播放跳转")
        }

        override fun message(message: String) {
            runOnUiThread { Toast.makeText(this@VpmPageActivity, message, Toast.LENGTH_SHORT).show() }
        }

        override fun image(url: String, target: ImageView) {
            val loader = ImageLoader(this@VpmPageActivity)
            loader.enqueue(
                ImageRequest.Builder(this@VpmPageActivity).data(url).target(target).build()
            )
        }

        override fun style(view: View) {
            // 最小宿主使用系统主题，不注入宿主配色。
        }

        override fun widgets(): PageWidgets {
            throw UnsupportedOperationException("宿主尚未接入模块控件库")
        }

        override fun vpn(): VpnControl {
            throw UnsupportedOperationException("宿主尚未接入模块 VPN")
        }

        override fun launch(intent: Intent, result: Consumer<ExternalResult>) {
            externalCallback = result
            externalLauncher.launch(intent)
        }

        override fun permissions(
            permissions: Array<String>,
            result: Consumer<Map<String, Boolean>>,
        ) {
            permissionCallback = result
            permissionLauncher.launch(permissions)
        }

        override fun dialog(title: String, content: View, action: String, confirm: Runnable?) {
            runOnUiThread {
                val builder = AlertDialog.Builder(this@VpmPageActivity)
                    .setTitle(title)
                    .setView(content)
                if (confirm != null) {
                    builder.setPositiveButton(action.ifEmpty { "确定" }) { _, _ -> confirm.run() }
                    builder.setNegativeButton("取消", null)
                } else {
                    builder.setPositiveButton(action.ifEmpty { "关闭" }, null)
                }
                builder.show()
            }
        }

        override fun choose(title: String, items: Array<String>, selected: java.util.function.IntConsumer) {
            runOnUiThread {
                AlertDialog.Builder(this@VpmPageActivity)
                    .setTitle(title)
                    .setItems(items) { _, which -> selected.accept(which) }
                    .show()
            }
        }

        override fun <T> request(
            action: Callable<T>,
            success: Consumer<T>,
            failure: Consumer<Throwable>,
        ) {
            executor.execute {
                try {
                    val value = action.call()
                    runOnUiThread { if (!isDestroyed) success.accept(value) }
                } catch (error: Exception) {
                    runOnUiThread { if (!isDestroyed) failure.accept(error) }
                } catch (error: LinkageError) {
                    runOnUiThread { if (!isDestroyed) failure.accept(error) }
                }
            }
        }
    }

    companion object {
        private const val EXTRA_MODULE = "vpm_module"
        private const val EXTRA_ROUTE = "vpm_route"
        private const val EXTRA_INSTANCE = "vpm_instance"

        fun intent(context: Context, moduleId: String, route: String, instance: String): Intent =
            Intent(context, VpmPageActivity::class.java)
                .putExtra(EXTRA_MODULE, moduleId)
                .putExtra(EXTRA_ROUTE, route)
                .putExtra(EXTRA_INSTANCE, instance)

        fun open(context: Context, moduleId: String, route: String = "", instance: String = "") {
            context.startActivity(intent(context, moduleId, route, instance))
        }
    }
}
