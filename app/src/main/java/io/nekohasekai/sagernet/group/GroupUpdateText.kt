package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R

// 订阅更新「Diff」对话框的正文：新增 / 更新 / 删除 / 重复四类名单（改名节点显示 旧名 => 新名）。
// 纯函数，文案由 getString 取（运行时即 Context.getString(id, arg)）。没有任何内容时返回空串。
// 每类名单只列前 GROUP_DIFF_LINES 条，超出的折成一行剩余条数：数万节点的订阅首更全量拼进单个对话框
// 会让主线程渲染卡死。先 take 再格式化，不为只显示几十条而把全量名单都格式化一遍
internal const val GROUP_DIFF_LINES = 50

// 单个名字也限长：订阅里的名字可长达数 MB，只限行数挡不住
internal const val GROUP_DIFF_NAME_CHARS = 200

private fun String.clipped() = if (length > GROUP_DIFF_NAME_CHARS) take(GROUP_DIFF_NAME_CHARS) + "…" else this

internal fun groupUpdateDialogText(
    added: List<String>,
    updated: Map<String, String>,
    deleted: List<String>,
    duplicate: List<String>,
    getString: (resId: Int, arg: Any) -> String,
): String {
    // 名单块：shown 之外还有的折成一行剩余条数，块尾空一行
    fun joinNames(total: Int, shown: List<String>): String {
        val lines = if (total > shown.size) shown + getString(R.string.group_diff_more, total - shown.size) else shown
        return lines.joinToString("\n", postfix = "\n\n")
    }

    var status = ""
    if (added.isNotEmpty()) {
        status += getString(R.string.group_added, joinNames(added.size, added.take(GROUP_DIFF_LINES).map { it.clipped() }))
    }
    if (updated.isNotEmpty()) {
        status += getString(R.string.group_changed,
            joinNames(updated.size, updated.entries.take(GROUP_DIFF_LINES).map {
                if (it.key == it.value) it.key.clipped() else "${it.key.clipped()} => ${it.value.clipped()}"
            }))
    }
    if (deleted.isNotEmpty()) {
        status += getString(R.string.group_deleted, joinNames(deleted.size, deleted.take(GROUP_DIFF_LINES).map { it.clipped() }))
    }
    if (duplicate.isNotEmpty()) {
        status += getString(R.string.group_duplicate, joinNames(duplicate.size, duplicate.take(GROUP_DIFF_LINES).map { it.clipped() }))
    }
    return status.trim()
}
