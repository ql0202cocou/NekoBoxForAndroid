package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.style.ForegroundColorSpan
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.Toolbar
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.databinding.LayoutLogcatBinding
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.StatusColors.semanticColor
import io.nekohasekai.sagernet.widget.hostMainScrollable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import moe.matsuri.nb4a.utils.SendLog

/**
 * 按 '\n' 切行，对每行回调它在 [text] 里的 [start, end)（不含换行符）。不用 lines()：它把 \r\n 与单独的 \r
 * 也当作行尾，按「每行长度加 1」推进偏移时，遇到 \r\n 之后各行的着色范围都会错位
 */
internal inline fun forEachLogLine(text: CharSequence, action: (start: Int, end: Int) -> Unit) {
    var start = 0
    while (start < text.length) {
        val newline = text.indexOf('\n', start)
        val end = if (newline < 0) text.length else newline
        action(start, end)
        start = end + 1
    }
}

class LogcatFragment : ToolbarFragment(R.layout.layout_logcat),
    Toolbar.OnMenuItemClickListener {

    override val opensFromSettings = true

    // 只在 onViewCreated 到 onDestroyView 之间有效；协程都挂在 viewLifecycleOwner 上，销毁时已取消
    private var _binding: LayoutLogcatBinding? = null
    private val binding get() = _binding!!

    @SuppressLint("RestrictedApi", "WrongConstant")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_log)

        toolbar.inflateMenu(R.menu.logcat_menu)
        toolbar.setOnMenuItemClickListener(this)

        _binding = LayoutLogcatBinding.bind(view)

        binding.textview.breakStrategy = 0 // simple

        hostMainScrollable(binding.scroolview, appBar = binding.appbar.root)

        reloadSession()
    }

    // 日志四色：信息 / 警告是字面色（log_info / log_warn，亮暗各一套）向主题和谐化，错误用 error 角色、
    // 其它行用 outline 角色；在主线程取好再交给 IO 上的着色
    private class LogColors(val info: Int, val warn: Int, val error: Int, val other: Int)

    private fun getColorForLine(line: String, colors: LogColors): ForegroundColorSpan {
        val color = when {
            line.contains("INFO[") || line.contains(" [Info]") -> colors.info
            line.contains("ERROR[") || line.contains(" [Error]") -> colors.error
            line.contains("WARN[") || line.contains(" [Warning]") -> colors.warn
            else -> colors.other
        }
        return ForegroundColorSpan(color)
    }

    // 读日志文件（最多 50KB）和着色放到 IO 上，只把显示留在主线程
    private fun reloadSession() = viewLifecycleOwner.lifecycleScope.launch {
        val context = requireContext()
        val colors = LogColors(
            context.semanticColor(R.color.log_info),
            context.semanticColor(R.color.log_warn),
            context.getColorAttr(androidx.appcompat.R.attr.colorError),
            context.getColorAttr(com.google.android.material.R.attr.colorOutline),
        )
        val span = withContext(Dispatchers.IO) {
            SpannableString(String(SendLog.getNekoLog(50 * 1024))).also { span ->
                forEachLogLine(span) { start, end ->
                    val color = getColorForLine(span.substring(start, end), colors)
                    span.setSpan(color, start, end, SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        binding.textview.text = span
        binding.logEmpty.setPlaceholderVisible(span.isBlank())
        binding.textview.clearFocus()
        // 等 textview 完成最终 layout 再滚动到底部
        val b = binding
        b.textview.doOnLayout {
            b.scroolview.scrollTo(0, b.textview.height)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_clear_logcat -> {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                    try {
                        Libcore.nekoLogClear()
                        // reap the child: the Process keeps its pipes open until destroyed
                        val process = Runtime.getRuntime().exec(arrayOf("/system/bin/logcat", "-c"))
                        try {
                            process.waitFor()
                        } finally {
                            process.destroy()
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main.immediate) {
                            snackbar(e.readableMessage).show()
                        }
                        return@launch
                    }
                    withContext(Dispatchers.Main.immediate) {
                        binding.textview.text = ""
                        binding.logEmpty.setPlaceholderVisible(true)
                    }
                }

            }

            R.id.action_send_logcat -> {
                val context = requireContext()
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                    // 同上：失败只提示，协程里漏出的异常会让整个应用崩溃
                    try {
                        val logFile = SendLog.prepareLog("NB4A")
                        withContext(Dispatchers.Main.immediate) {
                            SendLog.shareLog(context, logFile)
                        }
                    } catch (e: CancellationException) {
                        // 离开页面导致的取消照常传播，不当作失败记日志
                        throw e
                    } catch (e: Exception) {
                        Logs.w(e)
                        withContext(Dispatchers.Main.immediate) {
                            snackbar(e.readableMessage).show()
                        }
                    }
                }
            }

            R.id.action_refresh -> {
                reloadSession()
            }
        }
        return true
    }

}
