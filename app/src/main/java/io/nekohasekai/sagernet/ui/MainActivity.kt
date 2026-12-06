package io.nekohasekai.sagernet.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.RemoteException
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import androidx.activity.addCallback
import androidx.annotation.IdRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.transition.Slide
import androidx.transition.Transition
import androidx.transition.TransitionListenerAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.databinding.LayoutMainBinding
import io.nekohasekai.sagernet.fmt.PluginEntry
import io.nekohasekai.sagernet.group.GroupInterfaceAdapter
import io.nekohasekai.sagernet.ktx.motionDuration
import io.nekohasekai.sagernet.ktx.motionEasingStandard
import io.nekohasekai.sagernet.ktx.onIoDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.widget.MainContentHost
import io.nekohasekai.sagernet.widget.MainContentHostOwner
import io.nekohasekai.sagernet.widget.safeDrawingTypes
import io.nekohasekai.sagernet.widget.systemBarMargins
import io.nekohasekai.sagernet.bg.ServiceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ThemedActivity(),
    MainContentHostOwner,
    SagerConnection.Callback,
    OnPreferenceDataStoreChangeListener,
    PreferenceFragmentCompat.OnPreferenceStartScreenCallback {

    lateinit var binding: LayoutMainBinding

    /**
     * 页面的滚动视图经 hostMainScrollable 登记在这里：底部留白取 [bottomControlsClearance]，
     * 滚动与结构变化汇到同一个订阅点。其它宿主（选节点、通知里的切换对话框）没有 Dock，不实现这个接口
     */
    override val contentHost = MainContentHost { bottomControlsClearance() }

    // 挂在窗口上的 Snackbar（含入场 / 退场动画期间）：状态卡片滑入 / 滑出时，它要跟着换锚点（followSnackbarAnchor）
    private var shownSnackbar: Snackbar? = null

    // 本实例登记的订阅更新回调。销毁时只清自己登记的那个：重建或另一个实例先登记了，不能把它的清掉
    private var groupInterface: GroupInterfaceAdapter? = null

    // 设置一级页的滚动状态等页面外状态。第一次取要在 super.onCreate() 之后（SavedStateHandle）
    private val mainModel: MainViewModel by viewModels()

    // Fragment 提交是异步的；连续点击时按最近的目标页判断，避免把返回原页误当作重复点击。
    private var pendingFragment: ToolbarFragment? = null

    // 提交完成不等于转场完成；动画期间只保留最后一个请求，不提前移除仍在滑动的页面。
    private var queuedPage: ToolbarFragment? = null
    private var activePageTransition: Transition.TransitionListener? = null
    private val canCommitPage get() = activePageTransition == null && !supportFragmentManager.isStateSaved
    private val continueNavigation = Runnable {
        if (!canCommitPage || isFinishing) return@Runnable
        val next = queuedPage ?: return@Runnable
        queuedPage = null
        if (!isSamePage(currentFragment(), next)) displayFragment(next)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutMainBinding.inflate(layoutInflater)
        binding.fab.initProgress(binding.fabProgress)
        binding.dock.onItemSelected = { id ->
            // 已在该页时不重建页面；二级页面（含设置的分类页）上点「设置」回到设置一级页
            val current = navigationFragment() as? ToolbarFragment
            if (current == null || current.opensFromSettings || dockItemOf(current) != id) displayFragmentWithId(id)
        }

        // Dock、连接按钮、状态卡片悬浮在导航栏上方，横屏时也避开侧边的导航栏与刘海。插入区在
        // 外层 coordinator 上统一取：它先于所有子视图收到，API 30 以下某个页面（仪表板的 WebView
        // 容器）把插入区清零后，排在后面的兄弟视图就只能收到清零后的值
        val floatingMargins = listOf(binding.dock, binding.fab, binding.stats).map { it.systemBarMargins() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinator) { _, insets ->
            val safeDrawing = insets.getInsets(safeDrawingTypes)
            for (apply in floatingMargins) apply(safeDrawing)
            insets
        }
        // 卡片到位后才更新列表目标留白；宿主会冻结滚动中的列表，并安全回收接近底部的留白。
        // Snackbar 仍逐帧跟随卡片，不重新分发整棵树的插入区。
        binding.stats.onClearanceChanged = { settled ->
            if (settled) contentHost.refreshClearance()
            followSnackbarAnchor()
        }
        binding.stats.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) contentHost.refreshClearance()
        }

        if (savedInstanceState == null) {
            displayFragmentWithId(R.id.nav_configuration)
        } else {
            // 转场中旋转或进程重建时，保留尚未提交的最后目标及设置分类参数。
            savedInstanceState.getBundle("queuedPage")?.let { state ->
                val fragment = supportFragmentManager.fragmentFactory.instantiate(
                    classLoader, state.getString("class")!!
                ) as ToolbarFragment
                fragment.arguments = state.getBundle("arguments")
                queuedPage = fragment
            }
            // 重建时 FragmentManager 已自行恢复了当前页面，不经过 displayFragment()，
            // Dock 的选中项在这里按最终目标页设置（二级页面选中「设置」）
            binding.dock.select(dockItemOf(navigationFragment()))
        }
        // 返回：二级页面回设置页，其它一级页面回配置页，配置页退到后台
        onBackPressedDispatcher.addCallback {
            val fragment = navigationFragment()
            when {
                fragment is ConfigurationFragment -> moveTaskToBack(true)
                (fragment as? ToolbarFragment)?.opensFromSettings == true -> backToSettings()

                else -> displayFragmentWithId(R.id.nav_configuration)
            }
        }

        binding.fab.setOnClickListener {
            if (ServiceRegistry.state.canStop) SagerNet.stopService() else connect.launch(
                null
            )
        }
        binding.stats.setOnClickListener { if (ServiceRegistry.state.connected) binding.stats.testConnection() }

        setContentView(binding.root)
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        groupInterface = GroupInterfaceAdapter(this).also { GroupRepository.userInterface = it }

        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) {
            onNewIntent(intent)
        }

        // sdk 33 notification
        if (Build.VERSION.SDK_INT >= 33) {
            val checkPermission =
                ContextCompat.checkSelfPermission(this@MainActivity, POST_NOTIFICATIONS)
            if (checkPermission != PackageManager.PERMISSION_GRANTED) {
                //动态申请
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(POST_NOTIFICATIONS), 0
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // 只认 VIEW 深链：exported 状态下其它 action 带 data 也会走到这里
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return

        // 进程级：深链导入链要在页面离开后继续，界面收尾由 MainImporter 的 onLiveActivity 统一守卫
        runOnDefaultDispatcher {
            if (uri.scheme == "sn" && uri.host == "subscription" || uri.scheme == "clash") {
                importSubscription(uri)
            } else {
                importProfile(uri)
            }
        }
    }

    fun urlTest(): Int {
        // binderDied 会在 binder 线程把 service 置空：只读一次，判空和调用用同一个引用
        val service = connection.service
        if (!ServiceRegistry.state.connected || service == null) {
            error("not started")
        }
        return service.urlTest()
    }

    // 导入流程（深链、配置页的剪贴板 / 文件导入）在 MainImporter 里
    private val importer = MainImporter(this)

    suspend fun importSubscription(uri: Uri) = importer.importSubscription(uri)

    suspend fun importProfile(uri: Uri) = importer.importProfile(uri)

    override fun missingPlugin(profileName: String, pluginName: String) {
        val pluginEntity = PluginEntry.find(pluginName)

        // unknown exe or neko plugin
        if (pluginEntity == null) {
            snackbar(getString(R.string.plugin_unknown, pluginName)).show()
            return
        }

        // official exe

        MaterialAlertDialogBuilder(this).setTitle(R.string.missing_plugin)
            .setMessage(
                getString(
                    R.string.profile_requiring_plugin, profileName, pluginEntity.displayName
                )
            )
            .setPositiveButton(R.string.action_download) { _, _ ->
                showPluginDownloadDialog(pluginEntity)
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 主界面列表底部在导航栏插入区之外要让出的高度（px）：Dock 区（底边距、Dock、8dp 间隔），
     * 再加展开状态卡片的高度与 8dp 间隔。这是目标值，实际留白由 contentHost 按滚动状态和
     * 当前可见内容安全更新，不能把卡片每一帧的位移变成列表滚动范围的变化。
     */
    fun bottomControlsClearance(): Int {
        val stats = binding.stats
        return navDockClearance + if (stats.isExpanded) stats.height + statsBarGap else 0
    }

    // 逐帧调用，尺寸只查一次（配置变化时 Activity 重建）
    private val statsBarGap by lazy { resources.getDimensionPixelSize(R.dimen.stats_bar_gap) }
    private val navDockClearance by lazy { resources.getDimensionPixelSize(R.dimen.nav_dock_clearance) }

    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        if (!canCommitPage) {
            queuedPage = fragment
            binding.dock.select(dockItemOf(fragment))
            return
        }
        queuedPage = null
        // 多次提交合并时，中间目标可能根本没显示；转场从实际页面出发。
        val previous = currentFragment()
        // 冷启动第一次显示没有旧页面，不做转场
        if (previous != null) applyPageTransition(previous, fragment)
        pendingFragment = fragment
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.fragment_holder, fragment)
            .runOnCommit {
                if (pendingFragment === fragment) pendingFragment = null
            }
            .commitAllowingStateLoss()
        // 必须在提交之后：Dock 请求重绘会插入同步屏障，先选中会把页面提交推迟到下一帧。
        binding.dock.select(dockItemOf(fragment))
        if (fragment.opensFromSettings) {
            // 从设置页进二级页面：记下设置列表的滚动位置（替换是异步提交的，此时设置页还在）
            // 连续请求可能从一个分类直接进入另一个分类，不能用分类页的空状态覆盖首页位置。
            if (previous is SettingsFragment && previous.sectionKey == null) {
                mainModel.settingsListState = previous.listState()
            }
        } else if (fragment !is SettingsFragment) {
            // 回到设置一级页时留着，交给新的设置列表恢复（takeSettingsListState）；去别的页就作废
            mainModel.settingsListState = null
        }
    }

    /**
     * 页面替换统一为不透明的同步左右平移：一级页面按 Dock 顺序；设置进入二级页向前，返回向后。
     * 二级页切换到其它一级页时，按所属的「设置」入口计算方向；RTL 由 START / END 自动镜像。
     * Dock、状态卡片、连接按钮在 Activity 布局里，不参与。
     */
    private fun applyPageTransition(previous: Fragment, next: ToolbarFragment) {
        // 同一帧回到原页时不再滑入。
        if (isSamePage(previous, next)) {
            previous.exitTransition = null
            next.enterTransition = null
            return
        }
        val fromIndex = binding.dock.indexOf(dockItemOf(previous))
        val toIndex = binding.dock.indexOf(dockItemOf(next))
        // 同属「设置」入口时，进入二级页向前，回一级页（返回箭头或点 Dock）向后。
        val forward = if (fromIndex != toIndex) toIndex > fromIndex else next.opensFromSettings
        previous.exitTransition = pageSlide(if (forward) Gravity.START else Gravity.END)
        val enter = pageSlide(if (forward) Gravity.END else Gravity.START)
        next.enterTransition = enter
        enter.addListener(object : TransitionListenerAdapter() {
            override fun onTransitionStart(transition: Transition) {
                activePageTransition = this
            }

            override fun onTransitionEnd(transition: Transition) = finished()

            override fun onTransitionCancel(transition: Transition) = finished()

            private fun finished() {
                if (activePageTransition !== this) return
                activePageTransition = null
                // 下一轮消息才提交，让 FragmentManager 先清理本轮转场的视图和覆盖层。
                binding.root.post(continueNavigation)
            }
        })
    }

    private fun pageSlide(edge: Int): Slide = Slide(edge).apply {
        duration = motionDuration(com.google.android.material.R.attr.motionDurationMedium1, 250)
        interpolator = motionEasingStandard()
        propagation = null
    }

    /** 二级页返回设置一级页，页面反向平移 */
    fun backToSettings() {
        displayFragment(SettingsFragment.hub())
    }

    /** 新的设置列表取走进入二级页面前保存的滚动状态，只取一次（状态在 [MainViewModel] 里，旋转与进程重建后仍在） */
    fun takeSettingsListState(): Parcelable? = mainModel.takeSettingsListState()

    /** 设置一级页上点分类入口（嵌套的 PreferenceScreen）：打开对应的二级页 */
    override fun onPreferenceStartScreen(
        caller: PreferenceFragmentCompat, pref: PreferenceScreen
    ): Boolean {
        displayFragment(SettingsFragment.section(pref.key))
        return true
    }

    private fun currentFragment(): Fragment? =
        supportFragmentManager.findFragmentById(R.id.fragment_holder)

    private fun navigationFragment(): Fragment? = queuedPage ?: pendingFragment ?: currentFragment()

    // 页面在 Dock 上对应的项：二级页面（分类页、日志、工具、关于、仪表板）都从设置页进入，选中「设置」
    @IdRes
    private fun dockItemOf(fragment: Fragment?): Int = when (fragment) {
        is ConfigurationFragment -> R.id.nav_configuration
        is GroupFragment -> R.id.nav_group
        is RouteFragment -> R.id.nav_route
        else -> R.id.nav_settings
    }

    // 设置首页与分类页虽是同一类，仍是不同页面。
    private fun isSamePage(a: Fragment?, b: Fragment): Boolean = a?.javaClass == b.javaClass &&
        (a as? SettingsFragment)?.sectionKey == (b as? SettingsFragment)?.sectionKey

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_configuration -> {
                displayFragment(ConfigurationFragment())
            }

            R.id.nav_group -> displayFragment(GroupFragment())
            R.id.nav_route -> displayFragment(RouteFragment())
            R.id.nav_settings -> displayFragment(SettingsFragment.hub())
            R.id.nav_traffic -> displayFragment(WebviewFragment())
            R.id.nav_tools -> displayFragment(ToolsFragment())
            R.id.nav_logcat -> displayFragment(LogcatFragment())

            R.id.nav_about -> displayFragment(AboutFragment())

            else -> return false
        }
        return true
    }

    private fun changeState(
        state: BaseService.State,
        msg: String? = null,
        animate: Boolean = false,
    ) {
        ServiceRegistry.state = state
        // 停止时终值已随 postFinalTraffic 落库，缓存的实时流量不再需要
        if (state == BaseService.State.Stopped) ProfileRepository.liveTraffic.clear()

        binding.fab.changeState(state, animate)
        binding.stats.changeState(state, animate)
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
        (supportFragmentManager.findFragmentById(R.id.fragment_holder) as? WebviewFragment)
            ?.onCoreStateChanged(state)
    }

    // callers show() the returned Snackbar
    @SuppressLint("ShowToast")
    override fun snackbarInternal(text: CharSequence): Snackbar {
        // 显示在 Dock 之上（Dock 在所有页面常驻）；状态卡片露出时在卡片之上，不盖住它。
        // 显示期间卡片滑入 / 滑出，由 followSnackbarAnchor 跟着换锚点、重算位置
        return Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).apply {
            anchorView = snackbarAnchor()
            // 默认关闭：打开后锚点所在窗口每次全局布局，Snackbar 都按锚点当前位置重算底部间距
            isAnchorViewLayoutListenerEnabled = true
            // 从视图挂上窗口起就跟随，不等入场动画播完：出错断开时提示和卡片收起几乎同时发生
            val snackbar = this
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    shownSnackbar = snackbar
                    followSnackbarAnchor()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    if (shownSnackbar === snackbar) shownSnackbar = null
                }
            })
        }
    }

    // 卡片顶边高过 Dock 顶边时锚卡片，否则锚 Dock：卡片从 Dock 后面进出屏幕，那一段不能带着 Snackbar 盖住 Dock。
    // Snackbar 按锚点在屏幕上的实际位置（含滑动中的平移）算底部间距，所以锚卡片时会跟着卡片的位置走
    private fun snackbarAnchor(): View =
        if (binding.stats.risesAbove(binding.dock)) binding.stats else binding.dock

    // 状态卡片逐帧变化时调用：换到当前该锚的控件，并请求一次布局。卡片滑动只改平移、不触发布局，
    // Snackbar 的锚点监听要等下一次全局布局才按当前位置重算底部间距
    private fun followSnackbarAnchor() {
        val snackbar = shownSnackbar ?: return
        val anchor = snackbarAnchor()
        if (snackbar.anchorView !== anchor) snackbar.anchorView = anchor
        snackbar.view.requestLayout()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg, true)
    }

    val connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: ISagerNetService) = changeState(
        try {
            BaseService.State.fromOrdinal(service.state)
        } catch (_: RemoteException) {
            BaseService.State.Idle
        }
    )

    override fun onServiceDisconnected() = changeState(BaseService.State.Idle)
    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        binding.stats.updateSpeed(stats.txRateProxy, stats.rxRateProxy)
    }

    override fun cbTrafficUpdate(data: TrafficData) {
        // 进程级：只把 :bg 推来的流量增量转给监听器，不碰 View，页面离开也不必取消
        runOnDefaultDispatcher {
            ProfileRepository.postUpdate(data)
        }
    }

    override fun cbSelectorUpdate(previousId: Long, id: Long) {
        // 后台已保存选择；晚到的通知只刷新行，不能覆盖恢复或下一次选择。
        runOnDefaultDispatcher { ProfileRepository.postSelectionChanged(previousId, id) }
    }

    // 监听器在写入线程里同步回调（DataStore 可能由 binder 线程或后台协程写入），下面的 snackbar 与重连都要在主线程做：
    // 切到页面作用域的主线程（已在主线程时立即执行），页面销毁后协程随之取消，不会碰已销毁的 Activity
    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        val action: () -> Unit = when (key) {
            Key.SERVICE_MODE -> ::onBinderDied
            Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL -> {
                {
                    if (ServiceRegistry.state.canStop) {
                        // 分应用代理的设置改动，同 needReload 要整个重启
                        snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
                            SagerNet.reloadService(fullRestart = true)
                        }.show()
                    }
                }
            }

            else -> return
        }
        lifecycleScope.launch(Dispatchers.Main.immediate) { action() }
    }

    // 页面停下时选中的节点。快捷方式（QuickToggleShortcut 跑在 :bg 进程）改选中节点时，本进程的列表收不到行通知，
    // 选中标记会停在旧行；回到前台时与库里的值比一次，变了就刷新新旧两行
    private var selectedWhenStopped: Long? = null

    override fun onStart() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
        val before = selectedWhenStopped ?: return
        selectedWhenStopped = null
        // 读库与重读两行都在 IO 线程
        lifecycleScope.launch {
            onIoDispatcher {
                val now = DataStore.selectedProxy
                if (now != before) ProfileRepository.postSelectionChanged(before, now)
            }
        }
    }

    override fun onStop() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
        lifecycleScope.launch { selectedWhenStopped = onIoDispatcher { DataStore.selectedProxy } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        queuedPage?.let { page ->
            outState.putBundle("queuedPage", Bundle().apply {
                putString("class", page.javaClass.name)
                putBundle("arguments", page.arguments)
            })
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResumeFragments() {
        super.onResumeFragments()
        binding.root.post(continueNavigation)
    }

    override fun onDestroy() {
        binding.root.removeCallbacks(continueNavigation)
        super.onDestroy()
        if (GroupRepository.userInterface === groupInterface) GroupRepository.userInterface = null
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 焦点在 Dock 上时方向键只走系统的焦点移动，不转给页面：配置页会把焦点抢回节点列表，
        // 遥控器用户就没法在 Dock 里左右移动
        if (binding.dock.hasFocus()) return super.onKeyDown(keyCode, event)
        if (super.onKeyDown(keyCode, event)) return true
        val fragment = currentFragment() as? ToolbarFragment
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }

}
