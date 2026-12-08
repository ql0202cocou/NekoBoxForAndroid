package io.nekohasekai.sagernet.fmt

import java.io.File

// Gradle 跑单测时工作目录是 app/，IDE 里可能是仓库根目录；找不到就失败，不跳过
internal fun repoFile(path: String): File =
    listOf(File("../$path"), File(path)).firstOrNull { it.isFile } ?: error("找不到 $path（工作目录 ${File(".").absolutePath}）")

internal fun appFile(path: String): File =
    listOf(File(path), File("app/$path")).firstOrNull { it.isFile } ?: error("找不到 app/$path")
