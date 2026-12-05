package io.nekohasekai.sagernet.database

import android.database.sqlite.SQLiteFullException
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.uitest.UiTestBase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Test

class RepositoryOrderTest : UiTestBase() {
    @Test
    fun concurrentCreatesAllocateDistinctGroupAndRuleOrders() = ui.bg {
        suspend fun createTogether(create: suspend (Int) -> Long) = coroutineScope {
            val start = CompletableDeferred<Unit>()
            val tasks = (1..12).map { i -> async(Dispatchers.IO) { start.await(); create(i) } }
            start.complete(Unit)
            tasks.awaitAll().sorted()
        }
        assertEquals((1L..12L).toList(), createTogether { GroupRepository.createGroup(ProxyGroup(name = "g$it")).userOrder })
        assertEquals((1L..12L).toList(), createTogether { RuleRepository.createRule(RuleEntity(name = "r$it")).userOrder })
    }

    @Test
    fun historicalTiesCanBeMovedAndStaleEditorCannotReintroduceThem() = ui.bg {
        DataStore.rulesFirstCreate = true
        repeat(3) {
            SagerDatabase.groupDao.createGroup(ProxyGroup(name = "g$it", userOrder = 7))
            SagerDatabase.rulesDao.createRule(RuleEntity(name = "r$it", userOrder = 7))
        }
        val stale = SagerDatabase.rulesDao.allRules().first()
        val groups = GroupRepository.getAllGroups()
        val rules = RuleRepository.getRules()
        assertEquals(listOf("g0", "g1", "g2"), groups.map { it.name })
        assertEquals(listOf("r0", "r1", "r2"), rules.map { it.name })
        assertEquals(listOf(1L, 2L, 3L), groups.map { it.userOrder })
        assertEquals(listOf(1L, 2L, 3L), rules.map { it.userOrder })
        groups.first().userOrder = 3
        groups.last().userOrder = 1
        rules.first().userOrder = 3
        rules.last().userOrder = 1
        GroupRepository.updateUserOrders(groups)
        RuleRepository.updateRuleOrders(rules)
        RuleRepository.updateRule(stale)
        assertEquals(listOf("g2", "g1", "g0"), SagerDatabase.groupDao.allGroups().map { it.name })
        assertEquals(listOf("r2", "r1", "r0"), SagerDatabase.rulesDao.allRules().map { it.name })
    }

    @Test
    fun historicalProfileTiesAreRenumberedWithinTheGroupOnly() = ui.bg {
        val group = GroupRepository.createGroup(ProxyGroup(name = "tied"))
        val other = GroupRepository.createGroup(ProxyGroup(name = "other"))
        val bean = { name: String -> SOCKSBean().apply { serverAddress = "127.0.0.1"; serverPort = 1080; this.name = name } }
        val tied = (0..2).map { ProfileRepository.createProfile(group.id, bean("p$it")) }
        val untouched = (0..1).map { ProfileRepository.createProfile(other.id, bean("o$it")) }
        tied.forEach { SagerDatabase.proxyDao.updateOrder(it.id, 7) }
        untouched.forEach { SagerDatabase.proxyDao.updateOrder(it.id, 5) }
        SagerDatabase.proxyDao.updateOrder(untouched.last().id, 9)

        // 按 userOrder、id 消除并列，库里随之重编号
        val profiles = ProfileRepository.getProfilesByGroup(group.id)
        assertEquals(tied.map { it.id }, profiles.map { it.id })
        assertEquals(listOf(1L, 2L, 3L), profiles.map { it.userOrder })
        assertEquals(listOf(1L, 2L, 3L), SagerDatabase.proxyDao.getByGroup(group.id).map { it.userOrder })
        // 没有并列的分组原样返回，不写库
        assertEquals(listOf(5L, 9L), ProfileRepository.getProfilesByGroup(other.id).map { it.userOrder })

        // 修复后拖动能落库：首尾互换，重载按新顺序
        profiles.first().userOrder = 3
        profiles.last().userOrder = 1
        ProfileRepository.updateUserOrders(listOf(profiles.first(), profiles.last()))
        assertEquals(tied.map { it.id }.reversed(), ProfileRepository.getProfilesByGroup(group.id).map { it.id })
    }

    @Test
    fun failedRenumberingStillReturnsTheTiedRows() = ui.bg {
        val group = GroupRepository.createGroup(ProxyGroup(name = "full"))
        val bean = { name: String -> SOCKSBean().apply { serverAddress = "127.0.0.1"; serverPort = 1080; this.name = name } }
        val tied = (0..2).map { ProfileRepository.createProfile(group.id, bean("p$it")) }
        tied.forEach { SagerDatabase.proxyDao.updateOrder(it.id, 7) }

        // 第一行写成功、第二行写失败：整段回滚，读取照常返回按 userOrder、id 排好的行
        val profiles = readWithDistinctOrders({ SagerDatabase.proxyDao.getByGroup(group.id) }, ProxyEntity::userOrder) { profile, order ->
            if (order == 2L) throw SQLiteFullException("database or disk is full")
            SagerDatabase.proxyDao.updateOrder(profile.id, order)
            profile.userOrder = order
        }
        assertEquals(tied.map { it.id }, profiles.map { it.id })
        assertEquals(listOf(7L, 7L, 7L), profiles.map { it.userOrder })
        assertEquals(listOf(7L, 7L, 7L), SagerDatabase.proxyDao.getByGroup(group.id).map { it.userOrder })
    }
}
