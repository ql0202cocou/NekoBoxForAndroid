package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.os.Process
import android.text.format.DateFormat
import android.util.Base64
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isInvisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutAssetItemBinding
import io.nekohasekai.sagernet.databinding.LayoutAssetsBinding
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import io.nekohasekai.sagernet.widget.insertClamped
import io.nekohasekai.sagernet.widget.liftOnScrollOf
import io.nekohasekai.sagernet.widget.padForSystemBars
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.util.*
import java.util.concurrent.atomic.AtomicInteger

class AssetsActivity : ThemedActivity() {

    // 适配器与撤销管理器在 onCreate 里按固定顺序建（见下，先适配器、后撤销管理器、再首次列目录），
    // onResume 还靠 isInitialized 判断：保留 lateinit
    lateinit var adapter: AssetAdapter
    val layout by lazy(LazyThreadSafetyMode.NONE) { LayoutAssetsBinding.inflate(layoutInflater) }
    lateinit var undoManager: UndoSnackbarManager<File>

    // same file libcore locks around its extraction (assets_lock.go)
    private val assetsLock get() = File(app.filesDir, "assets.lock")

    // 导入与在线更新共用的发布步骤：在 libcore 解压同一文件时持有的锁下
    // 把临时文件 rename 就位并写版本文件
    private fun publishAsset(tmpFile: File, target: File, version: String) {
        lockFile(assetsLock) {
            if (!tmpFile.renameTo(target)) throw IOException("cannot replace ${target.name}")
            File(target.parentFile, target.nameWithoutExtension + ".version.txt").writeText(version)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val binding = layout
        setContentView(binding.root)

        setSupportActionBar(binding.appbar.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.route_assets)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        binding.recyclerView.layoutManager = FixedLinearLayoutManager(binding.recyclerView)
        binding.recyclerView.padForSystemBars()
        binding.appbar.root.liftOnScrollOf(binding.recyclerView)
        adapter = AssetAdapter()
        binding.recyclerView.adapter = adapter

        binding.refreshLayout.setOnRefreshListener {
            adapter.reloadAssets()
            binding.refreshLayout.isRefreshing = false
        }
        binding.refreshLayout.setColorSchemeColors(getColorAttr(R.attr.primaryOrTextPrimary))

        undoManager = UndoSnackbarManager(this, adapter)
        // 首次列目录放在 undoManager 建好之后：回填时要先 flush 撤销窗口。不放进适配器的 init：
        // 那里早于 reloadJob 等属性的初始化，也早于 undoManager 赋值
        adapter.reloadAssets()

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.START
        ) {

            override fun getSwipeDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val index = viewHolder.bindingAdapterPosition
                if (index < 2) return 0
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                // 滑出动画期间列表可能已重新列目录，这一行已不在列表里
                if (index == RecyclerView.NO_POSITION) return
                adapter.remove(index)
                undoManager.remove(index to (viewHolder as AssetHolder).file)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

        }).attachToRecyclerView(binding.recyclerView)
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(layout.coordinator, text, Snackbar.LENGTH_LONG)
    }

    val assetNames = arrayOf("geoip.db", "geosite.db")

    companion object {
        private val CA_EXTENSIONS = listOf(".pem", ".crt", ".cer")
    }

    // both processes read ca.pem in SagerNet.onCreate only
    // 进程级协程写完之后才调用，一律经 onLiveActivity：页面已销毁时整段丢弃
    private fun needRestart() {
        snackbar(R.string.need_restart).setAction(R.string.apply) { triggerFullRestart(this) }.show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.import_asset_menu, menu)
        return true
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            // displayName 只留最后一段路径，File(assetsDir, fileName) 逃不出目录
            val fileName = contentResolver.displayName(file)

            val isCertificate = CA_EXTENSIONS.any { fileName.lowercase().endsWith(it) }
            if (fileName.isBlank() || fileName == ".." ||
                !(fileName.endsWith(".db") || isCertificate)
            ) {
                alert(getString(R.string.route_not_asset, fileName)).show()
                return@registerForActivityResult
            }
            val assetsDir = app.assetsDir

            // 进程级：把选中的规则资源 / 证书拷进 assets 目录，页面退出也要写完；界面收尾走 onLiveActivity
            runOnDefaultDispatcher {
                // a custom CA always lands in ca.pem, whatever the picked file was called
                val outFile = File(
                    assetsDir, if (isCertificate) SagerNet.CA_FILE_NAME else fileName
                ).apply {
                    parentFile?.mkdirs()
                }
                // copy aside and rename: a failed copy must not leave a truncated
                // db where the previous, working one was. The pid keeps the name
                // apart from libcore's own extraction temp file in :bg.
                val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp.${Process.myPid()}")
                // appScope: an escaping IOException (unreadable document, revoked
                // permission, full disk) would take the whole app down
                try {
                    if (isCertificate) {
                        // parse, then re-encode as PEM: Go's AppendCertsFromPEM reads PEM
                        // blocks only, while the picker also yields DER (.cer) files
                        val certificates = contentResolver.openInputStream(file)?.use {
                            CertificateFactory.getInstance("X.509").generateCertificates(it)
                        } ?: error("cannot open $fileName")
                        if (certificates.isEmpty()) {
                            error(getString(R.string.route_not_asset, fileName))
                        }
                        tmpFile.writeText(certificates.joinToString("") { it.toPem() })
                    } else {
                        contentResolver.openInputStream(file)?.use(tmpFile.outputStream())
                            ?: error("cannot open $fileName")
                    }
                    publishAsset(tmpFile, outFile, "Custom")

                    // reloadAssets 只能在主线程调用（它读写 reloadJob）；页面已销毁时不必刷新
                    onLiveActivity {
                        adapter.reloadAssets()
                        if (isCertificate) needRestart()
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    // tryToShow, not show: this runs on appScope and the
                    // activity may be gone by now (BadTokenException)
                    onMainDispatcher { alert(e.readableMessage).tryToShow() }
                } finally {
                    // no-op after a successful rename; drops a half-copied db otherwise
                    tmpFile.delete()
                }
            }

        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_import_file -> {
                startFilesForResult(importFile, "*/*")
                return true
            }
        }
        return false
    }

    inner class AssetAdapter : RecyclerView.Adapter<AssetHolder>(),
        UndoSnackbarManager.Interface<File> {

        val assets = ArrayList<File>()

        // 各文件的本地版本，reloadAssets 在后台读好，bind 直接取，免得主线程读文件
        var versions = emptyMap<String, String>()

        // 列目录和读版本文件放到后台，结果在 Activity 的作用域里回填：页面销毁即取消，销毁后不再碰列表。
        // 重复触发时取消上一次，旧结果不会盖掉新结果；调用方都在主线程
        private var reloadJob: Job? = null

        fun reloadAssets() {
            reloadJob?.cancel()
            reloadJob = lifecycleScope.launch {
                val (list, newVersions) = withContext(Dispatchers.Default) {
                    val assetsDir = app.assetsDir
                    val files = assetsDir.listFiles()?.filter {
                        it.isFile && (it.name.endsWith(".db") || it.name == SagerNet.CA_FILE_NAME) &&
                                it.name !in assetNames
                    }.orEmpty()
                    val list = listOf(File(assetsDir, "geoip.db"), File(assetsDir, "geosite.db")) + files
                    list to list.associate { it.absolutePath to localVersion(it) }
                }
                // 待删的文件在撤销窗口内还在盘上，重新列目录会把它读回来：先提交掉，否则撤销会按旧位置再插一份
                undoManager.mutate {
                    val oldAssets = assets.toList()
                    val oldVersions = versions
                    assets.clear()
                    assets.addAll(list)
                    versions = newVersions
                    if (oldAssets.isEmpty()) {
                        // 首次载入没有旧行可比，整表绑定即可（保持无入场动画）
                        notifyDataSetChanged()
                    } else {
                        diffAssets(oldAssets, oldVersions, list, newVersions).dispatchUpdatesTo(this@AssetAdapter)
                    }
                }
            }
        }

        private fun localVersion(file: File): String {
            if (!file.isFile) return "<unknown>"
            val versionFile = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")
            if (!versionFile.isFile) {
                return "Unknown-" + DateFormat.getDateFormat(app).format(Date(file.lastModified()))
            }
            return try {
                versionFile.readText().trim()
            } catch (e: Exception) {
                Logs.w(e)
                "<unknown>"
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AssetHolder {
            return AssetHolder(LayoutAssetItemBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: AssetHolder, position: Int) {
            holder.bind(assets[position])
        }

        override fun getItemCount(): Int {
            return assets.size
        }

        fun remove(index: Int) {
            assets.removeAt(index)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, File>>) {
            for ((index, item) in actions) {
                notifyItemInserted(assets.insertClamped(index, item))
            }
        }

        override fun commit(actions: List<Pair<Int, File>>) {
            val files = actions.map { it.second }
            // 进程级：撤销窗口到期后删文件，页面已关闭也要删完；界面收尾走 onLiveActivity
            runOnDefaultDispatcher {
                files.forEach { it.deleteRecursively() }
                // the root store keeps a removed ca.pem until the next process start
                if (files.any { it.name == SagerNet.CA_FILE_NAME }) {
                    onLiveActivity { needRestart() }
                }
            }
        }

    }

    val updating = AtomicInteger()
    private val updatingAssets = Collections.synchronizedSet(mutableSetOf<String>())

    inner class AssetHolder(val binding: LayoutAssetItemBinding) :
        RecyclerView.ViewHolder(binding.root) {
        lateinit var file: File

        fun bind(file: File) {
            this.file = file

            binding.assetName.text = file.name
            val localVersion = adapter.versions[file.absolutePath] ?: "<unknown>"

            binding.assetStatus.text = getString(R.string.route_asset_status, localVersion)

            val isUpdating = file.absolutePath in updatingAssets
            binding.subscriptionUpdateProgress.isInvisible = !isUpdating
            binding.rulesUpdate.isInvisible = file.name !in assetNames || isUpdating
            binding.rulesUpdate.setOnClickListener {
                val targetFile = file
                if (!updatingAssets.add(targetFile.absolutePath)) return@setOnClickListener
                updating.incrementAndGet()
                layout.refreshLayout.isEnabled = false
                binding.subscriptionUpdateProgress.isInvisible = false
                binding.rulesUpdate.isInvisible = true
                lifecycleScope.launch(Dispatchers.Default) {
                    runCatching {
                        updateAsset(targetFile, localVersion)
                    }.onFailure {
                        onMainDispatcher {
                            if (!isFinishing && !isDestroyed) {
                                alert(it.readableMessage).tryToShow()
                            }
                        }
                    }

                    onMainDispatcher {
                        updatingAssets.remove(targetFile.absolutePath)
                        adapter.reloadAssets()
                        // This holder may now represent another file.
                        if (this@AssetHolder.file == targetFile) {
                            binding.rulesUpdate.isInvisible = targetFile.name !in assetNames
                            binding.subscriptionUpdateProgress.isInvisible = true
                        }
                        if (updating.decrementAndGet() == 0) {
                            layout.refreshLayout.isEnabled = true
                        }
                    }
                }
            }

        }

    }

    private val rulesProviders = listOf(
        RuleAssetsProvider(
            "SagerNet/sing-geoip",
            "SagerNet/sing-geosite",
        ),
        RuleAssetsProvider(
            "soffchen/sing-geoip",
            "soffchen/sing-geosite",
        ),
        RuleAssetsProvider(
            "Chocolate4U/Iran-sing-box-rules"
        ),
        RuleAssetsProvider(
            "L11R/antizapret-sing-box-geo"
        ),
    )

    suspend fun updateAsset(file: File, localVersion: String) {
        val fileName = file.name

        // a settings backup from another build can carry an out-of-range index
        val ruleProvider = rulesProviders.getOrNull(DataStore.rulesProvider)
            ?: rulesProviders.first()
        val repo = ruleProvider.repoByFileName[fileName]
            ?: error("No rules repository for $fileName")

        val client = Libcore.newHttpClient().apply {
            modernTLS()
            keepAlive()
            useLocalProxy()
        }

        try {
            var response = client.newRequest().apply {
                setURL("https://api.github.com/repos/$repo/releases/latest")
            }.execute()

            val browserDownloadUrl: String?
            val tagName: String
            try {
                val release = JSONObject(Util.getStringBox(response.contentString))
                tagName = release.optString("tag_name")

                if (tagName == localVersion) {
                    onMainDispatcher {
                        snackbar(R.string.route_asset_no_update).show()
                    }
                    return
                }

                val releaseAssets = release.getJSONArray("assets").filterIsInstance<JSONObject>()
                val assetToDownload = releaseAssets.find { it.getStr("name") == fileName }
                    ?: error("File $fileName not found in release ${release["url"]}")
                browserDownloadUrl = assetToDownload.getStr("browser_download_url")
            } finally {
                response.close()
            }

            response = client.newRequest().apply {
                setURL(browserDownloadUrl)
            }.execute()

            // download aside and rename: a truncated download must not leave a
            // corrupted db behind (box may mmap it). The release assets are plain
            // .db files, so there is nothing to decompress here. The pid keeps the
            // name apart from libcore's own extraction temp file in :bg.
            val cacheFile = File(file.parentFile, "${file.name}.tmp.${Process.myPid()}")
            cacheFile.parentFile?.mkdirs()

            try {
                response.writeTo(cacheFile.canonicalPath)
                // 只有发布在锁内：下载期间持锁会卡住等着解压同一文件的 :bg 启动
                publishAsset(cacheFile, file, tagName)
            } finally {
                response.close()
                // no-op after a successful rename; drops a truncated download otherwise
                cacheFile.delete()
            }

            onMainDispatcher {
                snackbar(R.string.route_asset_updated).show()
            }
        } finally {
            client.close()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()

        if (::adapter.isInitialized) {
            adapter.reloadAssets()
        }
    }

    private fun Certificate.toPem(): String =
        "-----BEGIN CERTIFICATE-----\n" +
                Base64.encodeToString(encoded, Base64.NO_WRAP).chunked(64).joinToString("\n") +
                "\n-----END CERTIFICATE-----\n"

    private data class RuleAssetsProvider(
        val repoByFileName: Map<String, String>
    ) {
        constructor(
            geoipRepo: String,
            geositeRepo: String = geoipRepo,
        ) : this(
            mapOf(
                "geoip.db" to geoipRepo,
                "geosite.db" to geositeRepo,
            )
        )
    }
}

/**
 * 资源列表重读前后的差量：以路径为身份，本地版本变了才算内容变化（版本文字是行里唯一随重读变化的内容）。
 * 其余行不重绑，更新中的进度状态由持有者自己维护
 */
internal fun diffAssets(
    old: List<File>, oldVersions: Map<String, String>,
    new: List<File>, newVersions: Map<String, String>,
): DiffUtil.DiffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
    override fun getOldListSize() = old.size
    override fun getNewListSize() = new.size
    override fun areItemsTheSame(o: Int, n: Int) = old[o].absolutePath == new[n].absolutePath
    override fun areContentsTheSame(o: Int, n: Int) =
        oldVersions[old[o].absolutePath] == newVersions[new[n].absolutePath]
}, false)
