package io.nekohasekai.sagernet.bg

/**
 * 第三次被强杀就停止守护；慢循环不能因时间窗口过期而无限拉起。
 * 例外：一次强杀前已稳定运行 [HEALTHY_UPTIME_MS]，说明不是循环（例如长时间运行中被系统回收），从这次重新计数。
 * 普通退出另行计数：连续 [MAX_CRASHES] 次运行不足 [CRASH_HEALTHY_UPTIME_MS] 就退出，视为崩溃循环，停止守护；
 * 一次运行满 [CRASH_HEALTHY_UPTIME_MS] 的普通退出从这次重新计数。普通退出不重置强杀的计数。
 * 每个守护独占。
 */
internal class ProcessRestartBudget {
    private var kills = 0
    private var crashes = 0

    fun allowRestart(killed: Boolean, uptimeMillis: Long): Boolean {
        if (killed) {
            if (uptimeMillis >= HEALTHY_UPTIME_MS && kills < MAX_KILLS) kills = 0
            kills++
        } else if (crashes < MAX_CRASHES) {
            crashes = if (uptimeMillis >= CRASH_HEALTHY_UPTIME_MS) 0 else crashes + 1
        }
        return kills < MAX_KILLS && crashes < MAX_CRASHES
    }

    companion object {
        const val MAX_KILLS = 3
        const val HEALTHY_UPTIME_MS = 30 * 60 * 1000L
        const val MAX_CRASHES = 5
        const val CRASH_HEALTHY_UPTIME_MS = 60 * 1000L
    }
}
