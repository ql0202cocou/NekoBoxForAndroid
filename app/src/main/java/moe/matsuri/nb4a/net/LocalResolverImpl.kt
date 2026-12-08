package moe.matsuri.nb4a.net

import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import libcore.ExchangeContext
import libcore.LocalDNSTransport
import java.net.UnknownHostException

object LocalResolverImpl : LocalDNSTransport {

    // new local

    private const val RCODE_NXDOMAIN = 3

    // 没有对应 errno 的本地解析失败统一报这个值；Go 侧包成 syscall.Errno，
    // 不与任何真实 errno 重合，只作「本地解析出错」的标记
    private const val ERRNO_UNKNOWN = 114514

    // API 37 deprecates getInstance() in favour of DnsResolver(Context, Looper); the old
    // entry point is the only one below 37 and still works there, so keep it until the
    // Looper semantics of the constructor are documented
    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun resolver(): DnsResolver = DnsResolver.getInstance()

    override fun raw(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    override fun networkHandle(): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return SagerNet.underlyingNetwork?.networkHandle ?: 0
        }
        return 0
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = underlyingNetworkOrFail(ctx) ?: return
        val signal = CancellationSignal()
        ctx.onCancel(signal::cancel)

        // 回调跑在 executor 线程上，逃出的异常没人接；ExchangeContext 的各方法在
        // Go 侧（settleWith）已吞掉 panic、不会抛出，这里无需再包 try
        val callback = object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                ctx.rawSuccess(answer)
            }

            override fun onError(error: DnsResolver.DnsException) {
                ctx.fail(error)
            }
        }

        resolver().rawQuery(
            network,
            message,
            DnsResolver.FLAG_NO_RETRY,
            Dispatchers.IO.asExecutor(),
            signal,
            callback
        )
    }

    // 没有物理网络时直接报错，不交给系统默认网络：VPN 激活期间默认网络是 tun 自身，而本接口是 Go 核的
    // LocalDNSTransport，重入隧道会绕回本核心直到超时（Android 10 以下的 lookup 同样拒绝，Go 侧的 raw 查询也一样）
    private fun underlyingNetworkOrFail(ctx: ExchangeContext): android.net.Network? =
        SagerNet.underlyingNetwork ?: run {
            ctx.errnoCode(ERRNO_UNKNOWN)
            null
        }

    // DnsResolver 回调报错：底层是 ErrnoException 就原样上报 errno，否则记日志报 ERRNO_UNKNOWN。
    // 参数用 Exception 而非 DnsResolver.DnsException（API 29），免得本函数也要标 @RequiresApi
    private fun ExchangeContext.fail(error: Exception) {
        val cause = error.cause
        if (cause is ErrnoException) {
            errnoCode(cause.errno)
        } else {
            Logs.w(error)
            errnoCode(ERRNO_UNKNOWN)
        }
    }

    // 只在 raw() 为 false（API 29 以下）时被调用：Go 侧唯一的调用方 platformLocalDNSTransport（libcore/dns_box.go）
    // 建实例时读一次 Raw()，为 true 时只走 raw 查询（libandroid 直查或上面的 exchange），不调 Lookup。
    // 老版本系统没有 DnsResolver，用阻塞的 InetAddress
    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        runOnIoDispatcher {
            try {
                // 物理网络解析失败同样不回退到系统默认解析
                val u = underlyingNetworkOrFail(ctx) ?: return@runOnIoDispatcher
                val answer = u.getAllByName(domain)
                ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
            } catch (e: UnknownHostException) {
                ctx.errorCode(RCODE_NXDOMAIN)
            } catch (e: Exception) {
                Logs.w(e)
                ctx.errnoCode(ERRNO_UNKNOWN)
            }
        }
    }

}