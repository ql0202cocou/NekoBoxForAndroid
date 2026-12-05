package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

// 强制解析的改写入口要在改地址之前把空着的传输 Host 补成原域名（规则见 fillHostFromServerAddress）
class ForceResolveRewriteTest {

    private object Updater : GroupUpdater() {
        override suspend fun doUpdate(
            proxyGroup: ProxyGroup,
            subscription: SubscriptionBean,
            userInterface: GroupManager.Interface?,
            byUser: Boolean,
            startedGeneration: Long,
        ) = error("not used")

        fun rewrite(bean: VMessBean, address: String) = rewriteAddress(bean, listOf(InetAddress.getByName(address)))
    }

    @Test
    fun `ws 无 TLS：改成 IP 后 Host 仍是原域名`() {
        val bean = VMessBean().apply {
            serverAddress = "node.example.com"
            serverPort = 80
            uuid = "00000000-0000-0000-0000-000000000001"
            initializeDefaultValues()
            type = "ws"
            path = "/ws"
        }
        Updater.rewrite(bean, "192.0.2.10")
        assertEquals("192.0.2.10", bean.serverAddress)
        assertEquals("node.example.com", bean.host)
    }
}
