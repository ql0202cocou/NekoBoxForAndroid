package moe.matsuri.nb4a.utils

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import libcore.StringBox
import org.yaml.snakeyaml.Yaml
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

object Util {

    // Universal links are intended to carry one profile or one portable group,
    // not arbitrary archives. Bound inflation before a small link can exhaust the heap.
    private const val MAX_UNIVERSAL_PAYLOAD_SIZE = 8 * 1024 * 1024

    // Base64 for all

    fun b64EncodeUrlSafe(s: String): String {
        return b64EncodeUrlSafe(s.toByteArray())
    }

    fun b64EncodeUrlSafe(b: ByteArray): String {
        return String(Base64.encode(b, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE))
    }

    fun b64Decode(b: String): ByteArray {
        // padding 自动处理，不用理
        // URLSafe 需要替换这两个，不要用 URL_SAFE 否则处理非 Safe 的时候会乱码
        val str = b.replace("-", "+").replace("_", "/")

        // android.util.Base64 解码只看 URL_SAFE 一个标志，单行 / 多行都由 DEFAULT 处理
        try {
            return Base64.decode(str, Base64.DEFAULT)
        } catch (_: Exception) {
        }

        throw IllegalStateException("Cannot decode base64")
    }

    fun zlibCompress(input: ByteArray, level: Int): ByteArray {
        val compressor = Deflater(level).apply {
            setInput(input)
            finish()
        }
        // end() in a finally: Deflater holds a native buffer that only the
        // finalizer would reclaim if deflate() threw
        try {
            // 一直压到 finished()：输出可能比输入大（很短的输入加上 zlib 头尾），一次 deflate 会截断
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!compressor.finished()) {
                output.write(buffer, 0, compressor.deflate(buffer))
            }
            return output.toByteArray()
        } finally {
            compressor.end()
        }
    }

    fun zlibDecompress(input: ByteArray): ByteArray {
        val inflater = Inflater()
        val outputStream = ByteArrayOutputStream()

        // end() in a finally: a corrupt link throws below, and the native
        // buffer would otherwise leak until the finalizer runs
        try {
            return outputStream.use {
                val buffer = ByteArray(1024)

                inflater.setInput(input)

                // 0 means no progress possible (truncated or corrupt input);
                // don't silently return partial data
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count == 0) throw DataFormatException("invalid or truncated zlib data")
                    if (outputStream.size() > MAX_UNIVERSAL_PAYLOAD_SIZE - count) {
                        throw DataFormatException(
                            "decompressed data exceeds $MAX_UNIVERSAL_PAYLOAD_SIZE bytes"
                        )
                    }
                    outputStream.write(buffer, 0, count)
                }

                outputStream.toByteArray()
            }
        } finally {
            inflater.end()
        }
    }

    fun map2StringMap(m: Map<*, *>): MutableMap<String, Any?> {
        val o = mutableMapOf<String, Any?>()
        m.forEach {
            if (it.key is String) {
                // value stays nullable: a JSON null must pass through so
                // mergeMap can overwrite with it instead of crashing
                o[it.key as String] = it.value
            }
        }
        return o
    }

    fun mergeMap(dst: MutableMap<String, Any?>, src: Map<String, Any?>): MutableMap<String, Any?> {
        src.forEach { (k, v) ->
            if (v is Map<*, *> && dst[k] is Map<*, *>) {
                val currentMap = (dst[k] as Map<*, *>).toMutableMap()
                dst[k] = mergeMap(map2StringMap(currentMap), map2StringMap(v))
            } else if (v is List<*>) {
                if (k.startsWith("+")) {  // prepend
                    val dstKey = k.removePrefix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (v + currentList).toMutableList()
                    dst[dstKey] = currentList
                } else if (k.endsWith("+")) {  // append
                    val dstKey = k.removeSuffix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (currentList + v).toMutableList()
                    dst[dstKey] = currentList
                } else {
                    dst[k] = v
                }
            } else {
                dst[k] = v
            }
        }
        return dst
    }

    fun mergeJSON(dst: MutableMap<String, Any?>, j: String) {
        if (j.isBlank()) return
        val element = JavaUtil.gson.fromJson(j, JsonElement::class.java)
        // "null" parses to JsonNull and a scalar/array to a non-object;
        // both must not reach mergeMap (NPE / opaque JsonSyntaxException)
        if (element !is JsonObject) {
            throw IllegalArgumentException("custom JSON must be an object")
        }
        val src = JavaUtil.gson.fromJson(element, dst.javaClass)
        mergeMap(dst, src)
    }

    // Format Time

    @SuppressLint("SimpleDateFormat")
    val sdf1 = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")

    fun timeStamp2Text(t: Long): String {
        return sdf1.format(Date(t))
    }

    @SuppressLint("WrongConstant")
    fun collapseStatusBar(context: Context) {
        try {
            val statusBarManager = context.getSystemService("statusbar")
            val collapse = statusBarManager.javaClass.getMethod("collapsePanels")
            collapse.invoke(statusBarManager)
        } catch (_: Exception) {
        }
    }

    fun getStringBox(b: StringBox?): String {
        if (b != null && b.value != null) {
            return b.value
        }
        return ""
    }

    fun decodeFilename(headerValue: String): String {
        // 只取到下一个参数分隔符为止；贪婪匹配会把后续参数一并吞掉
        val regex = Regex("filename\\*=[^']*''([^;]+)")
        val match = regex.find(headerValue)
        val encoded = match?.groupValues?.get(1) ?: ""
        // 畸形 % 序列会让 decode 抛 IllegalArgumentException，
        // 拿不到文件名不能拖垮整个订阅更新
        return try {
            URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
        } catch (e: IllegalArgumentException) {
            ""
        }
    }

    // 值是凭据的键：JSON 里用下划线，YAML（如 Clash 配置）里同名换连字符。
    // obfs 是 hysteria1 的混淆密码（hysteria2 的 obfs 是对象，其中 password 已覆盖）。
    // username / user / pass：socks / http 入站与出站的用户名和密码（Xray 的 accounts 用 user / pass）
    // short_id / shortId：REALITY 的 shortId（sing-box 出站 / Xray realitySettings），private_key_passphrase：SSH 私钥口令。
    // obfs_password：Clash hysteria2 的混淆密码（YAML 里是 obfs-password）。
    // 键名整词匹配，后缀不同的键（private_key_passphrase 之于 private_key）要单列；GoldenLogRedactionTest 按基线对账
    private val SENSITIVE_KEYS = listOf(
        "password", "uuid", "id", "private_key", "pre_shared_key", "auth", "auth_str",
        "token", "secret", "key", "authorization", "cookie", "obfs",
        "username", "user", "pass",
        "short_id", "shortId", "private_key_passphrase", "extra-headers", "obfs_password",
    )

    // 一个 JSON 字符串字面量（结尾的 ["] 就是引号：raw string 不能以 " 结尾）。
    // 用占有型量词：两个分支首字符互斥，本来就只有一种切分，不回溯；回溯式的 (?:a|b)* 按字符递归，长值会 StackOverflowError
    private const val JSON_STRING = """"(?:[^"\\]++|\\.)*+["]"""

    // JSON 的一个标量值：字符串，或数字 / true / false / null
    private const val JSON_SCALAR = """(?:$JSON_STRING|[^\s,{}\[\]"]+)"""

    // mieru 的用户名写在 "user": {"name": …} 里（MieruFmt）。name 太常见（Clash 的 listener / proxy 靠它对应），
    // 不进名单，只遮 user 对象里的；name 前面有别的标量成员时也能找到
    private val USER_OBJECT_NAME = Regex(
        """("user"\s*:\s*\{(?:\s*$JSON_STRING\s*:\s*$JSON_SCALAR\s*,)*\s*"name"\s*:\s*)$JSON_STRING""",
        RegexOption.IGNORE_CASE
    )

    // JSON "key": "value"；值也可以是字符串数组（trojan-go 的 "password": [...]），
    // 整个数组遮蔽，第 2 组非空即数组
    private val SENSITIVE_JSON_VALUE = Regex(
        """("(?:${SENSITIVE_KEYS.joinToString("|")})"\s*:\s*)(?:$JSON_STRING|(\[\s*$JSON_STRING(?:\s*,\s*$JSON_STRING)*\s*\]))""",
        RegexOption.IGNORE_CASE
    )

    // JSON 的 "headers": {名字: 值, …}：XHTTP 的 extra.headers（以及 ws 等传输的自定义头）的值可能是凭据，
    // 名字却是任意的（X-Api-Token 之类），按键名的名单盖不住，所以整个 headers 对象的值都遮，只有 Host 不遮
    // （它是服务器域名，排查 Host 头问题要用，XHTTP 的校验器也不许 headers 里写 Host）。
    // 成员的值是字符串，或字符串数组（tcp 的伪 HTTP 头）；成员的写法有别的形态（嵌套对象）时整个对象不处理。
    // 第 1 组是 "headers": {，第 2 组是成员，第 3 组是 }
    private const val JSON_HEADER_VALUE = """(?:$JSON_STRING|\[(?:\s*+$JSON_STRING\s*+,?+)*+\s*+\])"""
    private val JSON_HEADERS_OBJECT = Regex(
        """("headers"\s*+:\s*+\{)((?:\s*+$JSON_STRING\s*+:\s*+$JSON_HEADER_VALUE\s*+,?+)*+)(\s*+\})""",
        RegexOption.IGNORE_CASE
    )
    private val JSON_HEADER_MEMBER = Regex("""($JSON_STRING)(\s*+:\s*+)$JSON_HEADER_VALUE""")

    private fun redactHeaderMembers(members: String): String = JSON_HEADER_MEMBER.replace(members) {
        val name = it.groupValues[1].removeSurrounding("\"")
        if (name.equals("host", ignoreCase = true)) it.value
        else it.groupValues[1] + it.groupValues[2] + if (it.value.trimEnd().endsWith("]")) "[\"***\"]" else "\"***\""
    }

    // YAML 里敏感键的位置：行首（可带块序列项的「- 」），或行内映射 {k: v, …} 里 { 与 , 之后。
    // 正则只负责找到键，值的范围由 yamlValueEnd 按 YAML 写法逐字符确定。
    // 第 1 组非空即行首键（组内是缩进与「- 」）
    private val SENSITIVE_YAML_KEY = Regex(
        """(?:^([ \t]*(?:-[ \t]+)*)|[\{,][ \t]*)(?:${SENSITIVE_KEYS.joinToString("|") { it.replace('_', '-') }})[ \t]*:(?=[ \t]|$)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    // 行内映射里普通标量的结束符（, } ]）之后应有的样子：行尾，或「, 下一个键:」。
    // 不符合时说明值本身含这些字符（块写法的普通标量可以带逗号），改为遮到行尾
    private val FLOW_VALUE_TERMINATOR = Regex(
        """[\}\]]*+[ \t]*+(?:$|,[ \t]*+(?:$|[^\s,:\{\}\[\]'"][^,:\{\}\[\]\r\n]*+:(?=[ \t]|$)|'[^'\r\n]*+':|"[^"\r\n]*+":))""",
        RegexOption.MULTILINE
    )

    // 字符串值里的 scheme://user:password@host（如 naive 的 "proxy"）：用户名与密码都遮，同 socks / http 的 username
    private val URL_USERINFO_PASSWORD = Regex("""://[^"\s:@/]+:[^"\s@/]*@""")

    // scheme://password@host where the whole userinfo is the credential
    // (trojan/vless style, no colon); runs after URL_USERINFO_PASSWORD, whose
    // replacement contains a colon and therefore cannot be re-matched here
    private val URL_USERINFO_BARE = Regex("""(://)[^"\s:@/]+@""")

    // 分享链接里带凭据的参数：hysteria 的 obfs-password / obfsParam、REALITY 的 sid（shortId）、
    // 自定义请求头 extra-headers / eh
    private val URL_QUERY_SECRET = Regex(
        """([?&](?:password|token|secret|auth|key|access_token|obfs-password|obfsParam|sid|extra-headers|eh)=)[^&#\s"']*""",
        RegexOption.IGNORE_CASE
    )

    // keep credentials out of the exportable log / crash report
    fun redactSecrets(text: String): String {
        var result = SENSITIVE_JSON_VALUE.replace(text) {
            it.groupValues[1] + if (it.groupValues[2].isEmpty()) "\"***\"" else "[\"***\"]"
        }
        result = JSON_HEADERS_OBJECT.replace(result) {
            it.groupValues[1] + redactHeaderMembers(it.groupValues[2]) + it.groupValues[3]
        }
        result = USER_OBJECT_NAME.replace(result) { it.groupValues[1] + "\"***\"" }
        result = redactYamlValues(result)
        result = URL_USERINFO_PASSWORD.replace(result, "://***:***@")
        result = URL_USERINFO_BARE.replace(result) { it.groupValues[1] + "***@" }
        result = URL_QUERY_SECRET.replace(result) { it.groupValues[1] + "***" }
        return result
    }

    // 短于这个长度的值只按完整片段遮蔽：子串替换会撞上端口、地址、时间等普通片段，整段诊断就没法读了。
    private const val SECRET_VALUE_MIN_LENGTH = 4

    // 单个字符的值不按值遮蔽：它本身谈不上保密，按完整片段遮也会把日志里每个独立的 1、a 都换掉
    //（TLS 1.3、exit code 1）。写成「键: 值」时仍由 redactSecrets 按键名遮蔽
    private const val SECRET_VALUE_MASK_MIN_LENGTH = 2

    // Xray socks 入站 settings.auth 的取值是认证方式，由生成器写出，不是凭据
    private val SOCKS_AUTH_METHODS = setOf("password", "noauth")

    // 仅在完整外核配置中区分 SOCKS 入站的认证方式和凭据。自由文本仍按键名遮蔽。
    fun redactExternalConfig(config: String): String {
        if ("\"inbounds\"" !in config || "\"auth\"" !in config) return redactSecrets(config)
        fun parse(text: String) = runCatching {
            JavaUtil.gson.fromJson(text, JsonElement::class.java)
        }.getOrNull() as? JsonObject
        val root = parse(config)
        val inbounds = root?.get("inbounds") as? JsonArray ?: return redactSecrets(config)
        val modes = inbounds.mapIndexedNotNull { i, entry ->
            val inbound = entry as? JsonObject ?: return@mapIndexedNotNull null
            if (inbound["protocol"] != JsonPrimitive("socks")) return@mapIndexedNotNull null
            val settings = inbound["settings"] as? JsonObject ?: return@mapIndexedNotNull null
            val auth = settings["auth"] as? JsonPrimitive ?: return@mapIndexedNotNull null
            auth.asString.takeIf { it in SOCKS_AUTH_METHODS }?.let { i to it }
        }
        if (modes.isEmpty()) return redactSecrets(config)
        // 先规范化转义键，再整份脱敏。只将已确认的两个枚举值写回对应位置。
        val masked = redactSecrets(JavaUtil.gson.toJson(root))
        val safe = parse(masked) ?: return masked
        val safeInbounds = safe["inbounds"] as? JsonArray ?: return masked
        if (safeInbounds.size() != inbounds.size()) return masked
        for ((i, mode) in modes) {
            val entry = safeInbounds[i] as? JsonObject ?: return masked
            val settings = entry["settings"] as? JsonObject ?: return masked
            settings.addProperty("auth", mode)
        }
        return JavaUtil.gson.toJson(safe)
    }

    private val SENSITIVE_KEY_NAMES = SENSITIVE_KEYS.mapTo(HashSet()) { it.lowercase() }

    // URI 解码，但保留字面加号（不当作空格）
    private fun decodeKeepingPlus(text: String): String = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")

    // 单次遮蔽，等同 secretValueRedactor(sources)(text)
    fun redactSecretValues(text: String, sources: List<String>): String = secretValueRedactor(sources)(text)

    // 按值遮蔽：sources（本次生成的配置原文，JSON 或 YAML）里敏感键（SENSITIVE_KEYS，连字符当下划线）下的字符串值，
    // 在 text 里出现就换成 ***；敏感键下的映射与列表整个算进去。给没有键名可依的自由文本用（核心的报错原文），
    // redactSecrets 只认「键: 值」的写法。长的值先换，免得短值先截断它；解析不了的原文跳过。
    // 外核的两个输出流以及重启后的进程复用同一份只读表，不逐行解析配置或编译正则。
    fun secretValueRedactor(sources: List<String>): (String) -> String {
        val values = HashSet<String>()
        for (source in sources) {
            val root = runCatching {
                if (source.trimStart().startsWith("{")) JavaUtil.gson.fromJson(source, Any::class.java)
                else Yaml().load<Any?>(source)
            }.getOrNull()
            collectSecretValues(root, false, values)
            // DoH 路径可含用户标识，也可能出现在没有字段名的核心报错中。
            val dns = (root as? Map<*, *>)?.get("dns") as? Map<*, *>
            val servers = dns?.get("servers") as? List<*> ?: continue
            for (server in servers) {
                val path = (server as? Map<*, *>)?.get("path") as? String ?: continue
                if (path.isNotBlank() && path != "/") {
                    values.add(path)
                    // 进程日志先遮 URL 查询参数，仍需识别留在日志里的路径。
                    values.add(redactSecrets(path))
                    // HTTP 请求错误也可能使用 URI 编码后的路径，保留字面加号。
                    runCatching {
                        val decoded = decodeKeepingPlus(path)
                        URI(null, null, decoded, null).toASCIIString()
                    }.getOrNull()?.takeIf { it.length > 1 }?.let(values::add)
                }
            }
        }
        // 外核可逐行回显多行值，也可能回显配置中的 JSON 转义写法。
        val forms = mutableSetOf<String>()
        for (value in values) {
            forms.add(value)
            value.lineSequence().filter { it.isNotBlank() }.forEach(forms::add)
            forms.add(JsonPrimitive(value).toString().removeSurrounding("\""))
        }
        val (long, short) = forms.filter { it.length >= SECRET_VALUE_MASK_MIN_LENGTH }.sortedByDescending { it.length }
            .partition { it.length >= SECRET_VALUE_MIN_LENGTH }
        // 短值两侧不能是字母或数字：「192.0.2.123:443」里的 123 会遮蔽，「41234」里的不会
        val shortPatterns = short.map { Regex("(?<![A-Za-z0-9])${Regex.escape(it)}(?![A-Za-z0-9])") }
        return { text ->
            val masked = long.fold(text) { result, value -> result.replace(value, "***") }
            shortPatterns.fold(masked) { result, pattern -> pattern.replace(result, "***") }
        }
    }

    // socksSettings：node 是 protocol 为 socks 的入站 / 出站的 settings，按结构豁免其中的认证方式
    private fun collectSecretValues(node: Any?, sensitive: Boolean, out: MutableSet<String>, socksSettings: Boolean = false) {
        when (node) {
            is Map<*, *> -> {
                val socks = (node["protocol"] as? String).equals("socks", ignoreCase = true)
                node.forEach { (key, value) ->
                    val name = (key as? String)?.lowercase()?.replace('-', '_')
                    if (name == "headers" && value is Map<*, *>) {
                        // HTTP 头的值都算（见 JSON_HEADERS_OBJECT），Host 除外
                        value.forEach { (headerName, headerValue) ->
                            if ((headerName as? String)?.lowercase() != "host") collectSecretValues(headerValue, true, out)
                        }
                    } else if (!sensitive && name == "proxy" && value is String) {
                        // Naive 的用户名和密码位于上游 URI 中，日志可能显示解码后的单个字段。
                        val userInfo = runCatching { URI(value).rawUserInfo }.getOrNull()
                        userInfo?.split(':', limit = 2)?.forEach {
                            out += it
                            out += decodeKeepingPlus(it)
                        }
                    } else if (!sensitive && name == "extra_headers" && value is String) {
                        value.lineSequence().filter { ':' in it && !it.substringBefore(':').trim().equals("Host", true) }
                            .forEach { out += it.substringAfter(':').trim() }
                    } else if (!(socksSettings && name == "auth" && value in SOCKS_AUTH_METHODS)) {
                        collectSecretValues(value, sensitive || name in SENSITIVE_KEY_NAMES, out, socks && name == "settings")
                    }
                }
            }

            is List<*> -> node.forEach { collectSecretValues(it, sensitive, out) }
            is String -> if (sensitive) out += node
        }
    }

    // 把 YAML 里敏感键的值换成 ***，同一映射里的其它键值不动。
    // 值可以跨行（snakeyaml 把长标量在空格处折到下一行），但只沿着缩进比参照列更深的续行延伸：
    // 碰到同级或更浅的行、或以制表符开头的行（YAML 缩进只用空格）就停，
    // 所以普通日志里偶然出现的「, password: …」最多影响它所在的那一行。
    // 整体只扫一遍，每个值只往后看到它的结尾，几 MB 的日志也是线性耗时
    private fun redactYamlValues(text: String): String {
        var m = SENSITIVE_YAML_KEY.find(text) ?: return text
        val out = StringBuilder(text.length)
        var copied = 0

        // 当前行的行首，以及它之前最近一个缩进更浅的非空行的缩进（没有则为 0）。
        // 行内映射的各行（含折行的续行）都比 { 所在行缩进更深，后者就是这个「上一级」。
        // 用单调栈随扫描推进维护，整体线性
        var lineStart = 0
        var parentIndent = 0
        val indents = ArrayList<Int>()
        fun enterLine(start: Int) {
            lineStart = start
            val indent = leadingSpaces(text, start)
            val first = start + indent
            if (first >= text.length || text[first] == '\n' || text[first] == '\r') return
            while (indents.isNotEmpty() && indents.last() >= indent) indents.removeAt(indents.lastIndex)
            parentIndent = indents.lastOrNull() ?: 0
            indents.add(indent)
        }
        enterLine(0)
        var scanned = 0

        while (true) {
            val matchStart = m.range.first
            for (i in scanned until matchStart) if (text[i] == '\n') enterLine(i + 1)
            scanned = matchStart

            // flowRef：按行内映射解析时的参照列，null 表示块写法；blockRef：按块写法遮到行尾时的参照列
            val linePrefix = m.groups[1]?.value
            val flowRef: Int?
            val blockRef: Int
            if (linePrefix != null) {
                // 行首键：块写法时参照列是键所在的列，同级的下一个键不算续行。
                // 行内映射在逗号后折行时键也会落在行首（上一行以逗号结尾）；块序列项「- 键:」一定是块写法
                blockRef = linePrefix.length
                flowRef = if ('-' !in linePrefix && previousLineEndsWithComma(text, lineStart)) parentIndent else null
            } else {
                // { 或 , 之后的键：所在行本身可能就是上一个值的续行，参照列取上一级的缩进
                flowRef = parentIndent
                blockRef = parentIndent
            }

            val keyEnd = m.range.last + 1
            var valueStart = keyEnd
            while (valueStart < text.length && (text[valueStart] == ' ' || text[valueStart] == '\t')) valueStart++
            val valueEnd = yamlValueEnd(text, valueStart, flowRef, blockRef)
            if (valueEnd > valueStart) {
                // 冒号后直接换行（值在后面的续行里）时补一个空格
                out.append(text, copied, valueStart).append(if (valueStart == keyEnd) " ***" else "***")
                copied = valueEnd
            }
            m = SENSITIVE_YAML_KEY.find(text, maxOf(valueEnd, keyEnd)) ?: break
        }
        out.append(text, copied, text.length)
        return out.toString()
    }

    // 值从 start 开始，返回它的结束位置（不含）
    private fun yamlValueEnd(text: String, start: Int, flowRef: Int?, blockRef: Int): Int {
        if (start >= text.length) return start
        val c = text[start]
        if (c == '\'' || c == '"') {
            val end = yamlQuotedEnd(text, start, flowRef ?: blockRef)
            if (end >= 0 && yamlQuotedFollowOk(text, end)) return end
        } else if (flowRef != null && c != '{' && c != '[' && c != '\r' && c != '\n') {
            val end = yamlFlowPlainEnd(text, start, flowRef)
            if (end >= 0) return end
        }
        // 块写法的值、值是嵌套集合、或引号 / 行内映射的形状对不上：遮到行尾，并带上续行
        return yamlBlockEnd(text, start, blockRef)
    }

    // 单引号（'' 是转义）或双引号（反斜杠转义）标量，可以跨续行；没闭合返回 -1
    private fun yamlQuotedEnd(text: String, start: Int, ref: Int): Int {
        val quote = text[start]
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            when {
                c == quote -> {
                    if (quote == '\'' && i + 1 < text.length && text[i + 1] == '\'') i += 2 else return i + 1
                }
                c == '\\' && quote == '"' && i + 1 < text.length && text[i + 1] != '\r' && text[i + 1] != '\n' -> i += 2
                c == '\n' -> {
                    i = yamlContinuation(text, i + 1, ref)
                    if (i < 0) return -1
                }
                else -> i++
            }
        }
        return -1
    }

    // 引号标量结束后只能是行尾、注释，或行内映射 / 序列的 , } ]
    private fun yamlQuotedFollowOk(text: String, end: Int): Boolean {
        var i = end
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
        return i >= text.length || text[i] in ",}]#\r\n"
    }

    // 行内映射里的普通标量：到 , { } [ ] 为止，行尾之后可以接续行。
    // 结束符之后的形状不像行内映射时返回 -1
    private fun yamlFlowPlainEnd(text: String, start: Int, ref: Int): Int {
        var i = start
        while (i < text.length) {
            when (text[i]) {
                ',', '{', '}', '[', ']' ->
                    return if (FLOW_VALUE_TERMINATOR.matchAt(text, i) != null) i else -1
                '\n' -> {
                    val next = yamlContinuation(text, i + 1, ref)
                    if (next < 0) return if (i > start && text[i - 1] == '\r') i - 1 else i
                    i = next
                }
                else -> i++
            }
        }
        return i
    }

    // 从 start 遮到行尾，再带上后面的续行
    private fun yamlBlockEnd(text: String, start: Int, ref: Int): Int {
        var end = start
        while (true) {
            val nl = text.indexOf('\n', end)
            if (nl < 0) return text.length
            end = if (nl > end && text[nl - 1] == '\r') nl - 1 else nl
            val next = yamlContinuation(text, nl + 1, ref)
            if (next < 0) return end
            end = next
        }
    }

    // from 是某一行的行首。跳过空白行后，下一行的缩进（只数空格）比 ref 深就是续行，
    // 返回它第一个非空格字符的位置；否则返回 -1
    private fun yamlContinuation(text: String, from: Int, ref: Int): Int {
        var lineStart = from
        while (lineStart < text.length) {
            var i = lineStart
            while (i < text.length && text[i] == ' ') i++
            if (i >= text.length) return -1
            lineStart = when {
                text[i] == '\n' -> i + 1
                text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n' -> i + 2
                else -> return if (i - lineStart > ref) i else -1
            }
        }
        return -1
    }

    private fun leadingSpaces(text: String, lineStart: Int): Int {
        var i = lineStart
        while (i < text.length && text[i] == ' ') i++
        return i - lineStart
    }

    private fun previousLineEndsWithComma(text: String, lineStart: Int): Boolean {
        var i = lineStart - 2
        if (i >= 0 && text[i] == '\r') i--
        return i >= 0 && text[i] == ','
    }

    // scheme://authority 及其后的路径、查询串、片段
    private val DNS_URL = Regex("""([A-Za-z][A-Za-z0-9+.-]*://)([^/?#\s]*)(\S*)""")
    private val IPV4_HOST = Regex("""^[0-9.]+$""")

    // DNS 地址只留 scheme 与主机：每用户 id / 令牌可能在路径里（NextDNS、ControlD、AdGuard 私有 DoH）、
    // 用户信息或查询串里，NextDNS 的 DoT / DoQ 则放在最左一级域名（abc123.dns.nextdns.io）。
    // 三级及以上的域名遮掉最左一级；IP 与两级域名原样保留，排障时仍看得出用的哪家
    fun redactDnsAddresses(text: String): String = DNS_URL.replace(text) { match ->
        val (scheme, authority, rest) = match.destructured
        val hostPort = authority.substringAfterLast('@')
        val host: String
        val port: String
        if (hostPort.startsWith("[")) {
            host = hostPort.substringBefore("]") + "]"
            port = hostPort.substringAfter("]", "")
        } else {
            host = hostPort.substringBefore(":")
            port = hostPort.substring(host.length)
        }
        val labels = host.split('.')
        val shownHost = if (host.startsWith("[") || IPV4_HOST.matches(host) || labels.size < 3) host
        else "***." + labels.drop(1).joinToString(".")
        scheme + (if ('@' in authority) "***@" else "") + shownHost + port + (if (rest.isEmpty()) "" else "/***")
    }

    // 整份 sing-box 配置写日志前的脱敏
    fun redactConfig(config: String) = redactSecrets(redactDnsServerPaths(config))

    // sing-box 配置里 DoH / DoH3 服务器的 path 同样带 per-user id（见 redactUrlPath），
    // 整份配置写日志前遮蔽。只动 dns.servers：ws 等传输层的 path 留着排障用。
    // 没有可遮蔽的 path、或不是 JSON 对象时原样返回（不重排格式）
    fun redactDnsServerPaths(config: String): String {
        val root = runCatching {
            JavaUtil.gson.fromJson(config, JsonElement::class.java)
        }.getOrNull() as? JsonObject ?: return config
        val servers = (root.get("dns") as? JsonObject)?.get("servers") as? JsonArray ?: return config
        var changed = false
        for (server in servers) {
            if (server is JsonObject && server.has("path")) {
                server.addProperty("path", "/***")
                changed = true
            }
        }
        return if (changed) JavaUtil.gson.toJson(root) else config
    }
}
