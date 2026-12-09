package io.nekohasekai.sagernet.bg

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.os.*
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.RunGeneration
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RestoreJournal
import io.nekohasekai.sagernet.database.ServiceRestoreLock
import io.nekohasekai.sagernet.fmt.selectorGroupIdOf
import io.nekohasekai.sagernet.fmt.withRealityHint
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.plugin.PluginManager
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.Util
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

class BaseService {

    // 警告：ordinal 即跨进程 IPC 线格式——Binder.getState() 返回 ordinal，
    // 主进程用 State.fromOrdinal 还原。
    // 顺序即 IPC 契约：新值只准追加在末尾，不准插入/重排既有值。
    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        // Idle 不由 BaseService 主动上报：Binder.getState() 在 data == null
        //（服务正在退出）时返回它，UI（如 TileService）按 Stopped 处理
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped;

        companion object {
            // 唯一的跨进程解码点：:bg 版本更新后可发来本版本不存在的 ordinal
            //（State 只准追加新值），越界回落 Stopped 而不是在 binder 线程上 AIOOBE
            fun fromOrdinal(ordinal: Int) = values().getOrElse(ordinal) { Stopped }
        }
    }

    class Data internal constructor(private val service: Interface) {
        // written on the main thread, read on binder threads and by gomobile
        // Go threads (NativeInterface selector_OnProxySelected)
        @Volatile
        var state = State.Stopped

        @Volatile
        var proxy: ProxyInstance? = null

        @Volatile
        var notification: ServiceNotification? = null

        // main thread only: lateInit acquires, killProcesses releases
        var wakeLock: PowerManager.WakeLock? = null

        // serial dispatcher only, see Interface.preInit
        var upstreamInterfaceName: String? = null

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> service.reload(intent.getBooleanExtra(Action.EXTRA_FULL_RESTART, false))
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    // box is lateinit: during Connecting data.proxy is
                    // already set while proxy.init() has not finished
                    val p = proxy
                    if (p != null && p.isInitialized()) {
                        // sleep/wake 与 resetAllConnections 都是取 Go 侧锁的阻塞
                        // JNI，同 CLEAR_TRAFFIC_STATISTICS 分支一样移下 :bg 主线程；
                        // 排队期间 box 可能已关闭，Go 侧 lockIfOpen 会拦成 no-op
                        runOnDefaultDispatcher {
                            if (SagerNet.power.isDeviceIdleMode) {
                                p.box.sleep()
                            } else {
                                p.box.wake()
                                if (DataStore.wakeResetConnections) {
                                    Libcore.resetAllConnections()
                                }
                            }
                        }
                    }
                }

                Action.CLEAR_TRAFFIC_STATISTICS -> {
                    val ids = intent.getLongArrayExtra(Action.EXTRA_PROFILE_IDS)
                    // 不在接收器的主线程上做：clearStats 与循环的统计扫描争记账的锁，
                    // 扫描持锁做 JNI queryStats
                    val looper = proxy?.looper
                    if (ids != null && looper != null) runOnDefaultDispatcher {
                        try {
                            looper.clearStats(ids)
                        } catch (e: android.database.SQLException) {
                            // 下一次带旧版本的增量落库时也会重新同步。
                            Logs.w(e)
                        }
                    }
                }

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    Libcore.resetAllConnections()
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, "Reset upstream connections done", Toast.LENGTH_SHORT)
                            .show()
                    }
                }

                // 通知栏按钮 / 快捷开关 / 界面发出的关闭：记一条日志，否则导出的
                // 日志里只看到一次干净的停止，查不出原因
                Action.CLOSE -> {
                    Logs.i("Broadcast ${intent.action}: stopping service")
                    service.stopRunner()
                }

                // IntentFilter 新增 action 却忘了在上面加分支时落到这里，只记日志
                else -> Logs.w("Unhandled broadcast ${intent.action}")
            }
        }
        var closeReceiverRegistered = false

        val binder = Binder(this)
        var connectingJob: Job? = null

        // 停止完成后要重放的启动意图：stopRunner(restart) 的显式重启，以及
        // Stopping 窗口（killProcesses 挂起等待 looper/box/插件进程池，可达数百
        // 毫秒）内到达的 onStartCommand / reload——以前后者被静默丢弃，用户只能
        // 再点一次。只在主线程读写（onStartCommand、stopRunner 及其尾部的
        // runOnMainDispatcher 块都在主线程），无需 volatile
        var pendingStart = false

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            state = s
            ServiceRegistry.setState(service, s)
            binder.stateChanged(s, msg)
        }
    }

    class Binder(@Volatile private var data: Data? = null) : ISagerNetService.Stub(), CoroutineScope,
        AutoCloseable {
        private val callbacks = object : RemoteCallbackList<ISagerNetServiceCallback>() {
            override fun onCallbackDied(callback: ISagerNetServiceCallback?, cookie: Any?) {
                super.onCallbackDied(callback, cookie)
                if (callback != null) callbackIdMap.remove(callback.asBinder())
            }
        }

        // Keyed by the binder, not the interface: every registerCallback transaction
        // deserializes a fresh Stub.Proxy and the generated proxy has no equals(), so
        // an object-keyed map would never dedup and never remove — it would just grow
        // one stale entry per foreground/background switch.
        // written on binder threads, read by TrafficLooper on Dispatchers.Default
        val callbackIdMap = ConcurrentHashMap<IBinder, Int>()

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"

        override fun registerCallback(cb: ISagerNetServiceCallback, id: Int) {
            if (id == SagerConnection.CONNECTION_ID_RESTART_BG) {
                Runtime.getRuntime().exit(0)
                return
            }
            val key = cb.asBinder()
            if (!callbackIdMap.containsKey(key)) {
                callbacks.register(cb)
            }
            callbackIdMap[key] = id
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (ISagerNetServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (e: Exception) {
                            // a bug in the callback body, not a dead client: keep it visible
                            Logs.w(e)
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: ISagerNetServiceCallback) {
            callbackIdMap.remove(cb.asBinder())
            callbacks.unregister(cb)
        }

        override fun urlTest(): Int {
            // close() nulls data on the main thread while this runs on a binder
            // thread; box is lateinit, and a restart in progress has data.proxy
            // set before loadConfig() assigns it
            val proxy = data?.proxy?.takeIf { it.isInitialized() }
                ?: error("core not started")
            try {
                return Libcore.urlTest(
                    proxy.box, DataStore.connectionTestURL, 3000
                )
            } catch (e: Exception) {
                // Binder 的错误会进状态栏和界面日志，按本次运行的配置脱敏。
                val message = proxy.config.withRealityHint(e).readableMessage
                error(Protocols.genFriendlyMsg(proxy.redactErrorText(message)))
            }
        }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        fun missingPlugin(pluginName: String) = launch {
            val profileName = profileName
            broadcast { it.missingPlugin(profileName, pluginName) }
        }

        override fun close() {
            callbacks.kill()
            callbackIdMap.clear()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data

        // Every implementer is a Service; an interface cannot say so in its
        // type, so the defaults below reach the Context through this instead
        // of casting `this`.
        val service: Service
        val wakeLockTag: String
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        // fullRestart：设置改了，要按新设置重新生成配置，跳过下面选择器只切出站的快速路径
        fun reload(fullRestart: Boolean = false) {
            if (DataStore.selectedProxy == 0L) {
                stopRunner(false, service.getString(R.string.profile_empty))
                return
            }
            // 下面有数据库读取和阻塞的 JNI 调用，而 reload() 在 :bg 主线程的
            // onReceive 里被调用，所以放到后台执行。放到后台后 data.proxy 可能被
            // 并发的停止置空，要防御性地读
            runOnDefaultDispatcher {
                if (!fullRestart) try {
                    val ent = ProfileManager.getProfile(DataStore.selectedProxy)
                    if (ent != null && canReloadSelector(ent)) {
                        val tag = data.proxy?.config?.selectorMemberTags?.get(ent.id) ?: ""
                        if (tag.isNotBlank()) {
                            // 界面选择走这里；webui 上的选择走 selector_OnProxySelected。
                            // 返回 false 是选择器里没有这个 tag，同样回落重启，不能静默
                            // 丢掉；null 是服务已被并发停止，照旧直接返回
                            if (data.proxy?.box?.selectOutbound(tag) != false) return@runOnDefaultDispatcher
                            Logs.w("Selector rejected profile ${ent.id}, restarting")
                        } else {
                            // no outbound of its own (e.g. only a middle hop of another
                            // member's chain): fall through to a full restart, which
                            // rebuilds the config around it, instead of doing nothing
                            Logs.w("No outbound tag for profile ${ent.id}, restarting")
                        }
                    }
                } catch (e: Throwable) {
                    // bad profile data (e.g. a chain loop) or a JNI error must not
                    // crash :bg from an uncaught coroutine exception;
                    // fall back to a full restart below
                    Logs.w(e)
                }
                onMainDispatcher {
                    val s = data.state
                    when {
                        s == State.Stopped -> startRunner()
                        // Stopping：stopRunner 只把重启意图记入 pendingStart
                        s.canStop || s == State.Stopping -> stopRunner(true)
                        else -> Logs.w("Illegal state $s when invoking use")
                    }
                }
            }
        }

        // 运行中的是选择器分组，且新选中的节点属于同一个选择器分组时可原地切换。
        // 只在 Connected 时成立：Connecting 期间 box.start() 还没跑完，Selector 的
        // 出站表要到 Start 里才填，此时选择必然失败，还会与 Start 并发读写那张 map
        fun canReloadSelector(ent: ProxyEntity): Boolean {
            if (data.state != State.Connected) return false
            val running = data.proxy?.config?.selectorGroupId ?: -1L
            return running >= 0 && selectorGroupIdOf(ent) == running
        }

        // box.start() 在 IO 上跑，见 startConnecting；子类覆盖时在主线程做完
        // 自己的登记再调 super
        suspend fun startProcesses() {
            val proxy = data.proxy!!
            onIoDispatcher { proxy.launch() }
        }

        // 与 SagerNet.startService 同一层防御：Android 12+ 在后台抛
        // ForegroundServiceStartNotAllowedException（IllegalStateException
        // 子类，单个 catch 即可覆盖，无需按 API 引用该类），8-11 抛普通
        // IllegalStateException。丢掉这次启动好过让进程崩溃；返回是否发出了启动
        //
        // 重放的目标按当前运行模式取（SagerConnection.serviceClass，界面启动服务用的同一个），不是 this 的类：
        // 停止期间用户可能已把模式改了（VPN 运行中改成仅代理，设置页先 stopService），重放到旧模式的类
        // 会被它的模式守卫拒绝、静默停在 Stopped，用户点的重载什么都没起来。目标不是自己时，本实例已
        // 停完，启动成功后自行 stopSelf，否则会作为已启动的空服务残留
        fun startRunner(): Boolean {
            val target = SagerConnection.serviceClass
            val intent = Intent(service, target)
            return try {
                ContextCompat.startForegroundService(service, intent)
                if (target != service.javaClass) service.stopSelf()
                true
            } catch (e: IllegalStateException) {
                Logs.w(e)
                false
            }
        }

        // 子类私有的运行期资源（VpnService 的 tun fd）。运行期资源有两条释放
        // 路径——正常停止走 killProcesses，框架直接 destroy 走 destroyRunner
        // ——两条都在最前面调这个钩子（destroyRunner 在后台 close 之后再调一次），
        // 子类因此只需覆盖这一处；实现须幂等、可在非主线程调用
        fun releaseSubclassResources() {}

        // 两条释放路径共用 wakeLock 与网络监听的清理。
        // release() 包 runCatching：teardown 中途抛异常会让服务卡在
        // Stopping，wakeLock 与前台通知一直握着
        fun releaseWakeLockAndNetworkListener() {
            runCatching { data.wakeLock?.release() }.onFailure { Logs.w(it) }
            data.wakeLock = null
            // post from the main queue like the preInit start send, so on a
            // restart the Stop always reaches the listener actor before the
            // new Start (a Default-dispatcher send could overtake it)
            runOnMainDispatcher {
                DefaultNetworkListener.stop(this)
            }
        }

        suspend fun killProcesses() {
            releaseSubclassResources()
            data.proxy?.closeWithTraffic()
            // wakeLock 撑到这里再放：上面的等待期间设备不应休眠
            releaseWakeLockAndNetworkListener()
        }

        fun stopRunner(restart: Boolean = false, msg: String? = null) {
            // 只清自己登记的：旧实例在停止期间，新模式的服务可能已经接管了注册表（见 ServiceRegistry 的属主规则）
            ServiceRegistry.releaseBase(this)
            ServiceRegistry.releaseVpn(service)

            // 记在 pendingStart 上再判重：已在 Stopping 时本次调用只留下重启意图
            if (restart) data.pendingStart = true
            if (data.state == State.Stopping) return

            data.changeState(State.Stopping)

            runOnMainDispatcher {
                data.connectingJob?.cancelAndJoin() // ensure stop connecting first
                killProcesses()
                unregisterCloseReceiver()
                data.proxy = null
                // 前台状态一直保持到这里才解除：Stopping 期间到达的
                // startForegroundService 记入 pendingStart 待重放，若通知提前销毁，
                // 那次启动就没有 startForeground() 与之配对——平台会因此在下面的
                // stopSelf() 处杀死 :bg
                destroyNotification()

                // change the state
                data.changeState(State.Stopped, msg)
                // 重放停止期间记下的启动意图，否则停掉服务（没有谁绑定着它）。
                // 重放被系统拒绝时同样 stopSelf，否则服务停在已启动、非前台的
                // Stopped 状态
                val start = data.pendingStart
                data.pendingStart = false
                if (!start || !startRunner()) service.stopSelf()
            }
        }

        // onDestroy：正常路径 stopRunner 已跑过（它最后 stopSelf），运行期资源
        // 由 killProcesses 释放完毕，下面全是幂等 no-op；框架直接 destroy 时
        // stopRunner 没跑过，receiver、notification 和 box / 插件进程 / wakeLock
        // 都会残留，这里 best-effort 兜底释放。子类私有的资源由
        // releaseSubclassResources 钩子覆盖，与 killProcesses 共用
        // Job.cancel() 的成员与同名扩展在本文件（CoroutineScope.cancel 扩展被
        // Binder.close 使用，通配 import 引入）同时可见：编译期恒解析到成员，
        // lint 的跨环境歧义警告在此不适用
        @Suppress("MemberExtensionConflict")
        fun destroyRunner() {
            val data = data
            releaseSubclassResources()
            // stopRunner 之外的另一条出口：注册表同样要清，否则
            // NativeInterface.selector_OnProxySelected 会拿到已销毁的服务；只清自己登记的，
            // 已被新实例接管的不动
            ServiceRegistry.releaseBase(this)
            // 框架 destroy 可能落在 connectingJob 的挂起点之间：不取消的话它
            // 恢复后会在已关闭的实例上 init 出无人回收的 box
            data.connectingJob?.cancel()
            unregisterCloseReceiver()
            destroyNotification()
            // onDestroy 不能阻塞主线程。先捕获本次运行，再在后台结算流量并关闭核心。
            val proxy = data.proxy
            data.proxy = null
            // 框架直接 destroy 时没走 stopRunner，状态停在 Connected：:bg 内
            // SubscriptionUpdater / GroupUpdater 读 ServiceRegistry.state 会拿到陈旧值，
            // 已连接的前台也收不到停止。box 还要在后台关一阵，先报 Stopping（端口仍被
            // 占着，不能让人以为可以立刻重启），关完再置 Stopped。正常路径已是 Stopped，
            // 两步都直接跳过
            val alreadyStopped = data.state == State.Stopped
            if (proxy != null) {
                if (!alreadyStopped) data.changeState(State.Stopping)
                runOnIoDispatcher {
                    proxy.closeWithTraffic()
                    // 开头那次释放可能早于 box.start() 里的 startVpn：state 仍是 Connecting，
                    // startVpn 的守卫拦不住，新建的 tun fd 无人关闭（Go 侧只关自己 dup 的
                    // 副本）。close 返回时 startVpn 必已结束，这里再收一次
                    releaseSubclassResources()
                    // binder 已关，只更新进程内状态；关闭期间新服务若已起来
                    //（onStartCommand 先 claimBase），不覆盖它的状态
                    if (!alreadyStopped) ServiceRegistry.settleStoppedIfUnclaimed()
                }
            } else {
                data.changeState(State.Stopped)
            }
            releaseWakeLockAndNetworkListener()
            data.binder.close()
        }

        fun persistStats() {
            // ACTION_SHUTDOWN 直接杀进程，等本次已建立的记账写完。
            val looper = data.proxy?.looper ?: return
            // 该广播在主线程上处理，DB 极端慢时无限阻塞会拖出广播 ANR；超时即放弃
            // ——丢最后一笔统计好过关机时 ANR。写库放到 appScope 上、只对等待加
            // 超时：persistStats 里的事务是阻塞调用，超时取消不了它，直接包在
            // withTimeoutOrNull 里仍要等它跑完才返回
            val write = appScope.async(Dispatchers.IO) { looper.persistStats() }
            runBlocking {
                // 写库失败同样只丢这笔统计（增量已退回、进程随即被杀），不能让主线程崩溃
                try {
                    withTimeoutOrNull(3000) { write.await() }
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
        }

        suspend fun preInit() {
            val owner = data.proxy
            DefaultNetworkListener.start(this) { network ->
                // 重置连接是阻塞 JNI，按顺序在监听 actor 之外处理。忽略上次运行排队的回调。
                runOnSerialDispatcher {
                    if (data.proxy === owner && ServiceRegistry.baseService === this@Interface) {
                        onDefaultNetworkChanged(network)
                    }
                }
            }
        }

        fun onDefaultNetworkChanged(network: Network?) {
            SagerNet.underlyingNetwork = network
            if (network == null) {
                data.upstreamInterfaceName = null
                return
            }
            val link = SagerNet.connectivity.getLinkProperties(network) ?: return
            val oldName = data.upstreamInterfaceName
            val newName = link.interfaceName
            data.upstreamInterfaceName = newName
            if (oldName != null && newName != null && oldName != newName) {
                Logs.d("Network changed: $oldName -> $newName")
                if (DataStore.networkChangeResetConnections) Libcore.resetAllConnections()
            }
        }

        // stopRunner 与 destroyRunner 共用的释放步骤，均幂等
        private fun unregisterCloseReceiver() {
            val data = data
            if (data.closeReceiverRegistered) {
                service.unregisterReceiver(data.receiver)
                data.closeReceiverRegistered = false
            }
        }

        private fun destroyNotification() {
            data.notification?.destroy()
            data.notification = null
        }

        // 与 release() 分开放：同一方法里同时 acquire / release，lint 的 Wakelock 检查会误报
        @SuppressLint("WakelockTimeout")
        fun acquireWakeLock() {
            data.wakeLock = SagerNet.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, wakeLockTag)
                .apply { acquire() }
        }

        suspend fun lateInit() {
            data.wakeLock?.apply {
                release()
                data.wakeLock = null
            }

            val keepAwake = DataStore.acquireWakeLock
            if (keepAwake) acquireWakeLock()
            data.notification?.postNotificationWakeLockStatus(keepAwake)
        }

        // 模式守卫拒绝启动时调用。startForegroundService() 启动的服务不 startForeground() 会在下面
        // stopRunner() 的 stopSelf() 处被系统杀掉（连带 :bg），仍绑定着的界面也挡不住：先把 notification
        // 挂成前台通知再解除前台。keep 时保留通知（如 VPN 授权请求），否则当占位立即摘掉；
        // startForeground 失败时要保留的通知改用普通 notify 发出。类型用 specialUse，不用
        // systemExempted：此时 VPN 的 app-op 可能不在。
        // POST_NOTIFICATIONS 在 MainActivity 申请；被拒时 notify() 由系统静默丢弃，没有 SecurityException
        @SuppressLint("MissingPermission")
        fun refuseStart(id: Int, notification: Notification, keep: Boolean): Int {
            try {
                service.startForegroundCompat(id, notification)
                ServiceCompat.stopForeground(
                    service,
                    if (keep) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE
                )
            } catch (e: Exception) {
                Logs.w(e)
                if (keep) NotificationManagerCompat.from(service).notify(id, notification)
            }
            stopRunner()
            return Service.START_NOT_STICKY
        }

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            ServiceRegistry.claimBase(this)

            val data = data
            // connectingJob 非空而状态仍是 Stopped：上一次启动还在后台读节点，同 Connecting 不重复启动
            if (data.state != State.Stopped || data.connectingJob != null) {
                // Stopping 期间的启动意图记下来，由 stopRunner 尾部重放
                if (data.state == State.Stopping) data.pendingStart = true
                return Service.START_NOT_STICKY
            }
            // 要启动的节点与通知标题（可能带分组名）都要查库，:bg 的主线程同样不能查：整个启动放进 connectingJob，
            // 先到 IO 上读完再回主线程接着走。读库期间的停止 / 销毁照常经 connectingJob 取消（stopRunner、destroyRunner）
            data.connectingJob = runOnMainDispatcher {
                // 启动前就要停止的几种情况：先挂上空标题的前台通知再停（gracefully shutdown:
                // https://stackoverflow.com/q/47337857/2245107）
                fun stopEarly(msg: String) {
                    data.notification = createNotification("")
                    stopRunner(false, msg)
                }
                try {
                    val loaded = try {
                        onIoDispatcher {
                            ProfileManager.selectedProfileForRun()?.let { (profile, generation) ->
                                Triple(profile, ServiceNotification.genTitle(profile), generation)
                            }
                        }
                    } catch (e: IOException) {
                        // 数据库打不开时 getProfile 抛 IOException（见 ProfileManager 的
                        // guardedRead 契约）。与下方空 profile 路径一样优雅停止：未捕获异常
                        // 会杀死 :bg 进程，而崩溃后的重启兜底会再次走到这里，形成崩溃循环
                        Logs.w(e)
                        return@runOnMainDispatcher stopEarly(service.serviceFailedMessage(e.readableMessage))
                    }
                    val restoreBlocked = onIoDispatcher { restoreBlockReason(RestoreJournal.default, ServiceRestoreLock.default) }
                    // 恢复日志还在：节点与设置可能只恢复了一半，不能启动
                    if (restoreBlocked != null) return@runOnMainDispatcher stopEarly(service.getString(restoreBlocked))
                    if (loaded == null) return@runOnMainDispatcher stopEarly(service.getString(R.string.profile_empty))
                    val (profile, title, generation) = loaded
                    startConnecting(data, profile, title, generation)
                } finally {
                    data.connectingJob = null
                }
            }
            return Service.START_NOT_STICKY
        }

        // onStartCommand 读到节点之后的启动流程，在 connectingJob 里（主线程）运行
        private suspend fun startConnecting(data: Data, profile: ProxyEntity, title: String, generation: RunGeneration) {
            val proxy = ProxyInstance(profile, this, title, generation)
            data.proxy = proxy
            BootReceiver.enabled = DataStore.persistAcrossReboot
            if (!data.closeReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                    addAction(Action.CLEAR_TRAFFIC_STATISTICS)
                }
                ContextCompat.registerReceiver(
                    service,
                    data.receiver,
                    filter,
                    "${service.packageName}.SERVICE",
                    null,
                    ContextCompat.RECEIVER_EXPORTED
                )
                data.closeReceiverRegistered = true
            }

            data.changeState(State.Connecting)
            try {
                data.notification = createNotification(title)

                onIoDispatcher { Executable.killAll() }    // clean up old processes (/proc IO off the main thread)
                preInit()
                // 建配置、newSingBoxInstance（首启还要等资产解压）和 box.start()
                // （startProcesses）都是长时间阻塞调用，放到 IO 上免得卡住 :bg
                // 主线程（ANR）。stopRunner 先 cancelAndJoin 本协程，会等它们跑完
                // 再 close；destroyRunner 不等，init 期间的 close 由
                // ProxyInstance.init 补收，Go 侧 Start / Close 互斥
                onIoDispatcher { proxy.init() }
                val recorded = onIoDispatcher {
                    if (!proxy.acquireRunLease()) return@onIoDispatcher null
                    ProfileManager.recordRunningProfile(profile.id, generation, selectorChange = false) {
                        data.proxy === proxy && proxy.acceptsSelectorCallback()
                    }
                }
                if (recorded == null) {
                    // 期间暂存了恢复日志（多半是备份页的恢复拿走了锁）时说明原因；
                    // 其余情况（实例已换代、恢复尚未暂存日志）静默停止
                    val reason = onIoDispatcher { restoreBlockReason(RestoreJournal.default, ServiceRestoreLock.default) }
                        ?.let { service.getString(it) }
                    if (data.proxy === proxy) stopRunner(false, reason)
                    return
                }

                proxy.processes = GuardedProcessPool {
                    val reason = proxy.reportServiceError(it)
                    if (data.proxy === proxy) stopRunner(false, reason)
                }

                startProcesses()
                data.changeState(State.Connected)

                lateInit()
            } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
            } catch (_: UnknownHostException) {
                stopRunner(false, service.getString(R.string.invalid_server))
            } catch (e: PluginManager.PluginNotFoundException) {
                Toast.makeText(service, proxy.reportServiceError(e), Toast.LENGTH_SHORT).show()
                data.binder.missingPlugin(e.plugin)
                stopRunner(false, null)
            } catch (exc: Throwable) {
                stopRunner(false, service.serviceFailedMessage(proxy.reportServiceError(exc)))
            }
        }
    }

}

// 备份恢复挡住启动时的提示，没有挡住返回 null。备份页的恢复正在进行（独占 ServiceRestoreLock）时等它完成即可：
// 日志已清、还在等用户看完「有记录被跳过」的告知时锁也没放，同样提示。没有恢复在进行而日志还在，
// 是启动重放没能完成的，要到备份页重试
internal fun restoreBlockReason(journal: RestoreJournal, lock: ServiceRestoreLock): Int? = when {
    lock.restoreRunning() -> R.string.restore_pending
    journal.isPending() -> R.string.restore_replay_failed
    else -> null
}

// 启动失败提示的前缀取 service_failed（各语言的值都以冒号结尾，Android 已去掉首尾空白）。
// 全角冒号后直接接原因，半角冒号后加一个空格；按标点区分，不按语言分支
internal fun Context.serviceFailedMessage(reason: String): String {
    val prefix = getString(R.string.service_failed).trimEnd()
    return if (prefix.endsWith('：')) "$prefix$reason" else "$prefix $reason"
}
