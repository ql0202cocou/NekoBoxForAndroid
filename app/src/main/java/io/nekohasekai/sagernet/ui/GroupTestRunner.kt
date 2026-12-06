package io.nekohasekai.sagernet.ui

import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.proto.TestInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.displayName
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.lookupServerAddress
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ktx.onIoDispatcher
import io.nekohasekai.sagernet.plugin.PluginManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.matsuri.nb4a.ui.ConnectionTestNotification
import moe.matsuri.nb4a.utils.Util
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

// runGroupTest 在主线程置位；测试结束、读库失败或 fragment 已销毁时清除（主线程
// 与后台都有）。CAS 防止连点两下起两个测试。放在进程级而不是 fragment 字段：
// 重建后的 fragment 不能再起第二个
private val runningTest = AtomicBoolean(false)

/**
 * 配置页的 TCP ping / URL 测试调度（从 ConfigurationFragment 拆出，逻辑与协程作用域不变）。
 * 由 ConfigurationFragment 的字段持有，只存 fragment 引用，生命周期与原先这些方法写在 fragment 里一致；
 * 测试任务（startGroupTest）跑在 appScope，设计上可比界面活得久，捕获的仍是同一个 fragment；
 * 入口处读当前分组的 runGroupTest 是页面内的读取，跑在 fragment 的视图作用域里
 */
class GroupTestRunner(private val fragment: ConfigurationFragment) {

    fun pingTest() {
        val addresses = PingAddressCache()
        runGroupTest({ it.requireBean().canTCPing() }) { group, profile ->
            val address = addresses.resolve(profile.requireBean().serverAddress) { domain ->
                // 测速与测速配置都启用双栈，IPv4 优先。
                lookupServerAddress(domain, group.proxyServerNameserver, SagerNet.underlyingNetwork, IPv6Mode.ENABLE).firstOrNull()
            }
            if (!isActive) return@runGroupTest false
            // 在后台线程运行，fragment 可能已分离，getString() 会抛异常，所以用 app
            if (address == null) {
                profile.status = 2
                profile.error = app.getString(R.string.connection_test_domain_not_found)
                return@runGroupTest true
            }
            try {
                val socket =
                    SagerNet.underlyingNetwork?.socketFactory?.createSocket() ?: Socket()
                try {
                    socket.soTimeout = 3000
                    socket.bind(InetSocketAddress(0))
                    val start = SystemClock.elapsedRealtime()
                    socket.connect(
                        InetSocketAddress(address, profile.requireBean().serverPort), 3000
                    )
                    if (!isActive) return@runGroupTest false
                    profile.status = 1
                    profile.ping = (SystemClock.elapsedRealtime() - start).toInt()
                    profile.error = null
                } finally {
                    // OkHttp 5 的 okhttp3.internal.closeQuietly 不是公开 API
                    runCatching { socket.close() }
                }
            } catch (e: Exception) {
                if (!isActive) return@runGroupTest false
                // 按异常类型与 errno 归类，不匹配报错文字：超时是 SocketTimeoutException；连接被拒、网络不可达时
                // Android 的 IoBridge 抛 ConnectException，cause 是带 errno 的 ErrnoException
                val errno = generateSequence<Throwable>(e) { it.cause }
                    .firstNotNullOfOrNull { (it as? ErrnoException)?.errno }
                profile.status = 2
                profile.error = when {
                    e is SocketTimeoutException -> app.getString(R.string.connection_test_timeout)
                    errno == OsConstants.ECONNREFUSED -> app.getString(R.string.connection_test_refused)
                    errno == OsConstants.ENETUNREACH -> app.getString(R.string.connection_test_unreachable)
                    // 报错原文会存库并显示在卡片上，按键名脱敏后再存
                    else -> {
                        profile.status = 3
                        Util.redactSecrets(e.readableMessage)
                    }
                }
            }
            true
        }
    }

    fun urlTest() {
        // 整轮测试用同一个地址：中途改设置不影响剩下的节点，也不必每个节点读一次库。
        // lazy 让第一次读发生在测试的后台线程上
        val testURL by lazy { DataStore.connectionTestURL }
        runGroupTest({ true }) { _, profile ->
            try {
                // 注意：这里不在 bg 进程
                val result = TestInstance(profile, testURL, 5000).doTest()
                profile.status = 1
                profile.ping = result
                profile.error = null
            } catch (e: PluginManager.PluginNotFoundException) {
                profile.status = 2
                profile.error = e.readableMessage
            } catch (e: Exception) {
                // TestInstance 抛出前已按本次构建的凭据脱敏
                profile.status = 3
                profile.error = e.readableMessage
            }
            true
        }
    }

    // 两种测试共用的入口：currentGroup 有读库兜底，先在 IO 线程取好分组再回主线程
    // 建对话框。读库跑在 fragment 的视图作用域里（页面内的读取），页面销毁就取消；
    // 取消、读库失败、对话框没建成时都要复位 runningTest，否则此后所有测试都被静默拒绝
    private fun runGroupTest(
        filter: (ProxyEntity) -> Boolean,
        testOne: suspend CoroutineScope.(ProxyGroup, ProxyEntity) -> Boolean,
    ) {
        if (!runningTest.compareAndSet(false, true)) return
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            var started = false
            try {
                val group = try {
                    onIoDispatcher { GroupRepository.currentGroup() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w(e)
                    return@launch
                }
                startGroupTest(group, filter, testOne)
                started = true
            } finally {
                // 交给 startGroupTest 之后，复位由测试的 cancel 路径负责
                if (!started) runningTest.set(false)
            }
        }
    }

    // 按并发数起 worker 逐个测组里 filter 通过的节点，结束或取消时把状态写回
    // 数据库。testOne 填好 profile 的测试结果，返回 false 表示已被取消、不要
    // 上报这一条
    private fun startGroupTest(
        group: ProxyGroup,
        filter: (ProxyEntity) -> Boolean,
        testOne: suspend CoroutineScope.(ProxyGroup, ProxyEntity) -> Boolean,
    ) {
        val test = TestDialog(fragment)

        // 进程级：测试任务设计成可比界面活得久（最小化、旋转），结果由 test.cancel 路径写库
        val mainJob = runOnDefaultDispatcher {
            // 这里抛异常会直达 appScope 的默认 handler 崩溃，且 test.cancel()
            // 不再执行、runningTest 永久卡 true；走与取消相同的复位路径
            try {
                val profilesList = ProfileRepository.getProfilesByGroup(group.id).filter(filter)
                test.proxyN = profilesList.size
                val profiles = ConcurrentLinkedQueue(profilesList)
                coroutineScope {
                    repeat(DataStore.groupTestWorkerCount(profilesList.size)) {
                        launch(Dispatchers.IO) {
                            while (isActive) {
                                val profile = profiles.poll() ?: break
                                profile.status = 0
                                if (!testOne(group, profile)) break
                                test.update(profile)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }

            // 进程级：测试结束的收尾回到主线程，经 TestDialog 的弱引用与 isAdded 判界面，不直接碰 View
            runOnMainDispatcher {
                test.cancel()
            }
        }
        test.cancel = cancel@{
            if (test.dialogStatus.getAndSet(2) == 2) return@cancel
            test.dismiss()
            // 进程级：取消 / 结束后把测试结果写库，页面已销毁也必须完成
            runOnDefaultDispatcher {
                mainJob.cancelAndJoin()
                // 只写状态：快照是测试开始时读的，整行更新会把 :bg 之后
                // 写入的 tx/rx 回滚；测试期间配置已变的行不写（旧结果对不上新配置）。
                // 整批一个事务，随后整组重读一次刷新列表。
                // 重读被测的分组而不是当前分组：最小化后用户可能已翻到别的组，
                // 批量写不像逐行写那样发 onUpdated，读错组被测组就停在旧结果
                try {
                    ProfileRepository.updateTestResults(test.results.toList())
                } catch (e: Exception) {
                    Logs.w(e)
                }
                GroupRepository.postReload(group.id)
                runningTest.set(false)
            }
        }
        test.minimize = {
            test.dialogStatus.set(1)
            // 通知用 application context：测试任务可能比当前 Activity 活得久
            test.notification = ConnectionTestNotification(
                app,
                "[${group.displayName()}] ${app.getString(R.string.connection_test)}"
            )
            test.hide()
        }
    }
}

// 每轮共用进行中的查询，保留解析结果的 IPv6 接口标识直到 socket.connect。
internal class PingAddressCache {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<InetAddress?>>()

    suspend fun resolve(host: String, lookup: suspend (String) -> InetAddress?): InetAddress? {
        if (host.isIpAddress()) {
            return try {
                InetAddress.getByName(host)
            } catch (_: UnknownHostException) {
                null
            }
        }
        val mine = CompletableDeferred<InetAddress?>()
        pending.putIfAbsent(host, mine)?.let { return it.await() }
        return try {
            lookup(host).also { mine.complete(it) }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        }
    }
}
