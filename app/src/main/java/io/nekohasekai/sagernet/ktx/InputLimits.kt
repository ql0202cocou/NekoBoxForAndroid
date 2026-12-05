package io.nekohasekai.sagernet.ktx

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

// Match the HTTP subscription body limit, including all entries of a ZIP import.
const val MAX_IMPORT_BYTES = 32 * 1024 * 1024

fun InputStream.readBytesLimited(limit: Int = MAX_IMPORT_BYTES): ByteArray =
    ByteArrayOutputStream().also { copyToLimited(it, limit.toLong()) }.toByteArray()

// 流式复制，超过 limit 字节即抛出 IOException；目标里已写入的部分由调用方丢弃。
fun InputStream.copyToLimited(
    output: OutputStream,
    limit: Long,
    message: String = "Import exceeds size limit",
): Long {
    require(limit >= 0)
    val buffer = ByteArray(8192)
    var copied = 0L
    while (true) {
        // 最多多读一个字节：恰好 limit 字节的输入不会误判，超出的输入读到这一字节就判定
        val remaining = limit - copied
        // remaining + 1 在 limit 接近 Long.MAX_VALUE 时会溢出，只在不满一个缓冲区时才加
        val count = read(buffer, 0, if (remaining >= buffer.size) buffer.size else (remaining + 1).toInt())
        if (count < 0) return copied
        if (count > limit - copied) throw IOException(message)
        output.write(buffer, 0, count)
        copied += count
    }
}

// 字面量（未加引号的值或键）读到这些字符为止，与 Android JSONTokener.readLiteral 一致
private const val JSON_LITERAL_DELIMITERS = "{}[]/\\:,=;# \t\u000C\r\n"

// Android 的 JSONTokener 在 parseJSON 拿到结果之前就递归解析容器，所以先按它的分词规则数层数：
// 引号只在值或键的开头起字符串，字面量中间的引号属于字面量；注释、单引号字符串、「=>」与开头的 BOM 同样处理。
fun String.checkJsonNesting(maxDepth: Int = 64): String {
    var depth = 0
    var index = if (startsWith('\uFEFF')) 1 else 0
    while (index < length) {
        val char = this[index++]
        when {
            char == '"' || char == '\'' -> {
                while (index < length) {
                    val next = this[index++]
                    if (next == '\\') index++ else if (next == char) break
                }
            }
            char == '#' || (char == '/' && index < length && this[index] == '/') -> {
                while (index < length && this[index] != '\n' && this[index] != '\r') index++
            }
            char == '/' && index < length && this[index] == '*' -> {
                val end = indexOf("*/", index + 1)
                index = if (end < 0) length else end + 2
            }
            char == '[' || char == '{' -> {
                depth++
                require(depth <= maxDepth) { "JSON nesting exceeds limit" }
            }
            char == ']' || char == '}' -> {
                depth--
                require(depth >= 0) { "Unbalanced JSON container" }
            }
            char == '=' -> if (index < length && this[index] == '>') index++
            char in JSON_LITERAL_DELIMITERS -> Unit
            else -> while (index < length && this[index] !in JSON_LITERAL_DELIMITERS) index++
        }
    }
    return this
}
