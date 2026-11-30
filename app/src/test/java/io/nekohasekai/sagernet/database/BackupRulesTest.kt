package io.nekohasekai.sagernet.database

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

// 云备份与 Android 7–8.1 的全量备份不能带走任何数据（sager_net.db 存着节点凭证）。备份代理按域分别遍历，
// 排除项按规范路径精确匹配：只排除 root 挡不住 database / file / sharedpref 等域，每个域都要显式排除
class BackupRulesTest {

    private val allDomains = setOf(
        "root", "file", "database", "sharedpref", "external",
        "device_root", "device_file", "device_database", "device_sharedpref",
    )

    private fun resFile(path: String): File =
        listOf(File("src/main/res/$path"), File("app/src/main/res/$path")).firstOrNull { it.isFile }
            ?: error("找不到 $path（工作目录 ${File(".").absolutePath}）")

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resFile(path)).documentElement

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }.filter { it.parentNode == this }
    }

    private fun Element.wholeDomainExcludes(): Set<String> {
        assertEquals("不应有 include", 0, getElementsByTagName("include").length)
        return children("exclude").onEach { assertEquals(".", it.getAttribute("path")) }
            .map { it.getAttribute("domain") }.toSet()
    }

    @Test
    fun `云备份排除所有域`() {
        val cloud = parse("xml/backup_rules.xml").children("cloud-backup").single()
        assertEquals(allDomains, cloud.wholeDomainExcludes())
    }

    @Test
    fun `换机迁移只带两个数据库`() {
        val transfer = parse("xml/backup_rules.xml").children("device-transfer").single()
        assertEquals(
            setOf("database:sager_net.db", "database:configuration.db"),
            transfer.children("include").map { "${it.getAttribute("domain")}:${it.getAttribute("path")}" }.toSet(),
        )
    }

    @Test
    fun `旧版全量备份排除所有域`() {
        assertEquals(allDomains, parse("xml/backup_descriptor.xml").wholeDomainExcludes())
    }
}
