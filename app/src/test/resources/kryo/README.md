# Kryo 兼容样本

节点、分组、订阅和备份都用同一套 Kryo 格式存储：每一层类先写自己的版本号（int），再调用
`super.serialize`，最后写自己的字段；读取时按版本号走分支（AGENTS.md「Code contracts」里 Kryo 一条）。
本目录存放**历史提交的实现写出的真实字节**，`app/src/test/java/io/nekohasekai/sagernet/fmt/kryo/` 下的测试
用当前实现读取它们，逐字段核对。样本不是当前实现自己写出再读回的。

- `samples/<类名>.json`：每个类一份，`samples` 数组里每个样本记录：
  - `id`：`<类名>/<来源提交前 8 位>/<变体>`；
  - `class`：完整类名；`form`：`storage`（Room 列、备份里的格式）或 `share`（`ProxyGroup` 的分享链接格式，`export = true`）；
  - `source`：来源提交的完整哈希、所属版本 tag（该提交没有 tag 时是包含它的最早一个 tag；HEAD 尚未发版，为 `null`）、
    该提交元数据中的 `VERSION_NAME`（当前路径 `gradle/nb4a.properties`；历史路径为根目录 `nb4a.properties`，更早为 `sager.properties`）。部分来源提交可能已在
    仓库里查不到，tag 记的是生成样本时的状态；样本字节不受影响；
  - `versions`：字节里各层写出的版本号（`AbstractBean` 指 `serialize` 之后的 extraVersion；嵌套的 bean / 订阅也列在内）；
  - `assigned`：生成时旧对象持有的全部字段值（`initializeDefaultValues` 之后再赋样例值；`default` 变体只做前者）；
  - `expected`：当前实现读出后**每个字段**应有的值，嵌套对象写成 `{"class", "fields"}`；
  - `base64`：字节；`current`：是否为 HEAD 写出的当前版本样本。
- `registry.json`：
  - `layers`：每一层的当前版本号（`current`）、有样本的版本（`sampled`）、没有样本的版本及原因（`unsampled`）；
  - `classes`：每个类从叶子到根依次写出的版本层；`skippedClasses`：不在通用 JVM 测试中运行的类及覆盖位置；
  - `sources`：每个来源提交的 tag、版本名、日期，以及为什么选它。

样例数据全部虚构：地址只用 example.com / example.net / example.org 的子域与 192.0.2.0/24、198.51.100.0/24、
203.0.113.0/24、2001:db8::/32；UUID、密码、密钥都是固定文本编出来的假值。

## 测试做什么

- `KryoCompatTest`
  - 当前实现经 `KryoConverters.deserialize`（分享链接、备份记录、Parcel 走的严格路径；Room 列转换器在它外面多一层出错兜底）
    读每个样本，所有字段与 `expected` 一致；
  - 读进来的对象用当前实现再写出：各层版本号都是 `registry.json` 登记的当前值，再读回来字段仍与 `expected` 一致；
  - `current` 样本读进来再写出，字节完全相同；
  - 样本里登记的 `versions` 与字节里实际写入的各层版本号逐层一致（含 AbstractBean 的 extraVersion、实体里嵌的 bean、
    分组里嵌的订阅；多登记或少登记一层也失败）；
  - StandardV2Ray 层版本号 < 7 的样本读出后 bean 的 `legacyUnlabeled`（transient，不进字节、不参与字段比较）为真，
    v7 样本为假，重新写出再读回为假。
- `KryoCoverageTest`
  - 当前实现写出的每一层版本号与 `registry.json` 的 `current` 一致——升了版本号却没登记，在这里失败并指出层名；
  - 每层 0..current 的每个版本，要么有样本（且 `sampled` 与样本实际出现的版本一致），要么在 `unsampled` 里写明原因；
    当前版本必须有 `current` 样本；
  - `KryoConverters` 里每个返回具体 bean 的转换函数、加上 `ProxyEntity` / `ProxyGroup`，都已登记（或列入 `skippedClasses`），
    且各有旧实现写出的样本和当前版本样本。

另有一条仅覆盖 `ChainBean.deserialize` 的 v0 测试。字节由 SagerNet 提交
`706a37c01fac403f4db13cbf28a5c236d70f30a7` 的 `AbstractBean.serializeFull`、`ChainBean.serialize`
及该提交使用的 Kryo 5.1.0 写出。赋值为地址 `127.0.0.1:1080`、成员 ID `[73, 41]`、名称 `old-chain`。
该格式在成员后只写名称，缺少 NekoBox 存储格式的 extraVersion 和自定义配置字段，因此未计入注册表的完整存储样本。

`sagernet-protocol-layers.json` 另存 14 个 SagerNet 协议层样本，覆盖 Trojan v0/v1 的 TLS 布局、Shadowsocks v0、
Hysteria v0–v4、Naive v0/v1、Trojan-Go v0（WebSocket）、Tuic v0 和 WireGuard v0/v1。
每个样本记录原提交、当时使用的 Kryo 版本、原 `serialize` 输出的字节及字段期望。
写入时调用该提交中子类和 AbstractBean 的原方法。期望取自赋值，另按已知迁移规则标出 Hysteria 的协议版本、
端口及 Tuic 的协议版本。当前 `deserialize` 逐字段读取，并核对协议层末尾的位置。

这些样本没有 NekoBox 的存储尾部，完整存储样本仍以注册表为准。SagerNet 同号布局也会变化，例如
`94be3b77` 的 Trojan v1 在 XTLS 下写 flow，`5cf14e15` 的 Shadowsocks v1 在 plugin 后写旧布尔值，
`3699b486` 的 SOCKS v0 在密码后写 TLS 和 SNI。版本号相同不足以判定格式。

## 期望值的来源

`expected` 由生成脚本按下面的规则逐字段写出，规则来自阅读 HEAD 的 `deserialize` / `initializeDefaultValues`，
没有运行当前实现：

1. 旧实现**写进字节**、且当前格式仍保存的字段：取旧对象的值，再按当前 `initializeDefaultValues` 规整
   （例如空白值补默认值、Trojan-Go 的 `none` 改为 `original`、ShadowTLS 的 `security` 恒为 `tls`）。
   哪些字段写进了字节，是用旧实现逐个扰动字段值、看字节是否变化得出的。
   「当前格式仍保存」指：StandardV2Ray 系按 `type` 只保留该传输方式的字段（ws：host / path / wsMaxEarlyData /
   earlyDataHeaderName；http、httpupgrade：host / path；grpc：path；xhttp：版本号 ≥ 8 才有 host / path / xhttpMode /
   xhttpExtra，7 及以前只有 type）、`security == "tls"` 时才保留 TLS 字段；
   SSH 按 `authType` 保留 password 或 privateKey / privateKeyPassphrase；Trojan-Go 只有 `ws` 保留 host / path。
2. 旧字节里没有的字段：该版本分支的迁移值，否则是当前默认值。迁移值：
   - Hysteria `version < 7`：`protocolVersion = 1`（`uploadMbps` / `downloadMbps` 的默认值随之为 10 / 50）；
   - Hysteria `version < 6`：`serverAddress` 末尾是多端口（含 `-` 或 `,`）时拆成地址与 `serverPorts`，否则
     `serverPorts = serverPort`；
   - Tuic `version < 2`：`protocolVersion = 4`；
   - StandardV2Ray `version < 8`：`xhttpMode = "auto"`、`xhttpExtra = ""`（所有版本的样本都如此）；xhttp 节点的 host / path
     读出来是空串，即「参数已丢失」的残缺节点；旧名 `splithttp` 读出后经 `initializeDefaultValues` 归一为 `xhttp`；
   - 其余（SOCKS 的 `sUoT`、Shadowsocks 的 `sUoTVersion`（默认 2，即旧行为）、StandardV2Ray 的 ECH / mux / REALITY ML-DSA / 证书指纹、Subscription 的流量与到期、
     `nameserverFromSubscription`、ProxyEntity 的 `core`、ProxyGroup 的 nameserver / 选择器 / 前置落地等）取默认值。
3. 已经不存在的旧字段（StandardV2Ray v0–v2 的 `enablePqSignature`、`disabledDRS`）被读取分支跳过，不出现在 `expected`。

StandardV2Ray 从 7 升到 8（K2）时，`type` 为 xhttp 的节点多写 host、path、mode、extra 四个字符串；其余传输方式的字节布局只有
版本号变。7 及以前的字节里 xhttp / splithttp 节点只写了 type，读取分支对它们什么也不多读。`9d46aca1` 的 xhttp / splithttp
样本就是升版本号之前、用当时的实现写出的这种字节。

StandardV2Ray 从 6 升到 7（K1）时字节布局只有版本号变，读取分支也只多了一句「版本号 < 7 时置
`legacyUnlabeled`」：这是 transient 标记，表示 K1 之前写下、mux 协议族等还没标注的数据。标注（`LegacyProfileUpgrade.kt`）
在 bean 之外进行（数据库迁移、备份恢复、通用链接导入），bean 层读 v6 及以前的字节时不改任何公开字段，所以 v0–v6 样本的
`expected` 照旧，不需要改写。

## 样本怎么来的

工具不进仓库（一次性），步骤如下，照做可以重新生成同样的字节：

1. **选提交。** 对每一层，用 `git log --follow` 找出写出版本号（`serialize` 里的 `writeInt(<字面量>)`）每次变化的提交 B，
   取 `B^`（该版本最后一次被写出的提交）。同一版本号内布局变过的也单独取（见覆盖表的说明）。另取最早的
   `9d78e4f2`（全部类）与 HEAD（全部类，当前版本样本）。所有提交都在一条首父链上（这些提交本身不是合并提交）。
2. **导出并编译那个提交的实现。** 用 `git show <提交>:<路径>` 导出：`fmt/` 与 `moe/matsuri/nb4a/proxy/` 下全部
   `*Bean.java`、`fmt/Serializable.kt`、`fmt/KryoConverters.java`、`ktx/Kryos.kt`、`database/SubscriptionBean.java`。
   序列化路径全部用原文件；只给与写出字节无关的依赖写最小的桩，凡是可能被序列化路径调用的桩一律抛异常，
   保证桩不会悄悄改变字节：
   - `JavaUtil`：只含从该提交 `JavaUtil.java` **原样抽出**的 `isNullOrBlank` / `isNotBlank` / `isEmpty`，`gson` 只用于 `toString`；
   - `NetsKt.wrapIPV6Host` / `unwrapIPV6Host`、`HysteriaFmtKt.isMultiPort`（只在显示地址与旧版本读取分支里用到）、
     `android.os.Parcel` 的方法：抛异常；`Logs` 出错时重新抛出；`android.os.Parcelable`、`androidx.annotation.NonNull`、
     `androidx.room.TypeConverter`：空声明；`GroupType`（历史上从未变过）、`applyDefaultValues`（与 `ktx/Formats.kt` 相同）；
   - 生成普通 JVM 样本时，`NekoBean` 用空壳编译。它自己的样本在 Android 上运行原始写入器生成，见下表；
   - `ProxyEntity` / `ProxyGroup` 是 Room 实体，依赖面太大：把该提交里 `serializeToBuffer` 方法**原样抽出**，放进一个字段声明
     相同的宿主类，`requireBean()` 直接返回样本 bean。
   编译用 Kotlin 2.4.20 编译器（`kotlin-compiler-embeddable`，Gradle 缓存里有）和 JDK 17 的 `javac --release 11`，
   依赖 kryo 5.6.2、gson、jetbrains annotations、kotlin-stdlib。
3. **写样本。** 一个只用反射的生成程序在该提交的类上运行：`new` 出对象，`initializeDefaultValues()`，再给每个字段赋上
   能互相区分的非默认值（该提交没有的字段跳过）；`default` 变体只做 `initializeDefaultValues()`。字节一律经该提交的
   `KryoConverters.serialize` 写出——即当时 Room 写 bean 列、备份 / Parcel 写实体走的同一个入口。随后逐个扰动字段值、
   重新序列化，记录哪些字段进入了字节；从 `serialize()` 写出部分的长度定位 extraVersion。
4. **生成 JSON。** 按「期望值的来源」写出 `expected`，并汇总 `registry.json`。JSON 缩进两格、末尾一个换行。

样例覆盖：StandardV2Ray 系每个来源提交都有 VMess 的 tcp / ws / http / grpc / quic（以及有 httpupgrade 之后的 httpupgrade）、
TLS 与非 TLS、ECH 开与关（有 ECH 之后）、VLESS、Trojan、HTTP、ShadowTLS 及各自的默认值样本；SSH 三种认证方式；
Mieru TCP / UDP；Trojan-Go ws / original；Hysteria 1 / 2 与 v5 的「多端口写在地址里」；订阅 lastUpdated / expiryDate
超过 int 的取值；实体里嵌 VMess / Shadowsocks / 链；分组的订阅型、基本型与分享格式。另有 grpc 两种布局判别的边界样本，见下文。

**Kryo 版本：** 5526bf0（1.6.0）之前 app 依赖的是 kryo 5.2.1。最初的样本统一用 5.6.2 写出；之后对当时依赖 5.2.1 的
12 个来源提交（`9d78e4f2`、`34a30127`、`814025e9`、`eab03deb`、`a82e5b4f`、`8e976675`、`680b362b`、`607afa8c`、`2c3a6164`、
`110f3b21`、`aa275d5e`、`bbbdf577`），用核对过校验值的 kryo 5.2.1 重新生成了它们的全部 175 个样本，与入库字节逐个相同。
grpc 边界样本（来源提交都在这 12 个之内）直接用 5.2.1 写出，再用 5.6.2 写一遍，字节也逐个相同。

## 覆盖表

「层」是写版本号的那一级；VMessBean、InternalBean 没有自己的版本号。来源提交见 `registry.json` 的 `sources`。

| 层 | 当前 | 有样本的版本（来源提交） | 没有样本的版本及原因 |
| --- | --- | --- | --- |
| AbstractBean（extraVersion） | 1 | v1（所有 bean 样本） | v0：早于本仓库历史；读取时不参与分支 |
| StandardV2RayBean | 8 | v0 布局 A `9d78e4f2`、`a82e5b4f`；v0 布局 B `8e976675`；v0 布局 C `680b362b`；v1 `607afa8c`；v2 `2c3a6164`；v3 布局 a `110f3b21`；v3 布局 b `aa275d5e`；v4 `04da8864`（另有 `bbbdf577` 实体内嵌）；v5 `329572d1`；v6 `dd8f56d3`（含实体内嵌）；v7 `90134fb5`（VMess / Trojan / HTTP / ShadowTLS 各一个全字段与默认值样本，另有 muxType = 3 的 VLESS 与 core = 2、Mux.Cool 的实体内嵌 VMess）、`9d46aca1`（VLESS / VMess / Trojan 的 xhttp 与 splithttp 各一个，旧实现只写 type，host / path 不落库）；v8 HEAD（同 v7 的那一组，另有 VLESS / VMess / Trojan 的 xhttp，带 host / path / mode / extra） | — |
| TrojanBean | 2 | v2（每个 StandardV2Ray 来源提交、HEAD） | v0、v1：早于本仓库历史（读取分支是 StandardV2Ray 之前的旧布局） |
| HttpBean | 0 | v0（同上） | — |
| ShadowTLSBean | 0 | v0（同上） | — |
| ShadowsocksBean | 3 | v2 `9d78e4f2`、`bbbdf577`（实体内嵌）、`dd8f56d3`（含实体内嵌）；v3 HEAD（Shadowsocks 加 `sUoTVersion`，全字段与默认值各一个） | v0、v1：早于本仓库历史 |
| SOCKSBean | 2 | v1 `9d78e4f2`；v2 HEAD | v0：早于本仓库历史 |
| HysteriaBean | 8 | v5 `9d78e4f2`、`814025e9`（含多端口地址）；v6 `eab03deb`；v7 `329572d1`；v8 HEAD | v0–v4：早于本仓库历史 |
| MieruBean | 1 | v0 `19cb130f`（TCP 不写 mtu、UDP 写）；v1 HEAD | — |
| NaiveBean | 3 | v2 `9d78e4f2`；v3 HEAD | v0、v1：早于本仓库历史 |
| SSHBean | 0 | v0 `9d78e4f2`、HEAD | — |
| TrojanGoBean | 1 | v1 `9d78e4f2`、HEAD | v0：早于本仓库历史 |
| TuicBean | 4 | v1 `9d78e4f2`、`34a30127`；v2 `329572d1`；v4 HEAD | v0：早于本仓库历史；v3：历史上从未写出（d72b889 由 2 直接改为 4） |
| WireGuardBean | 3 | v2 `9d78e4f2`、`329572d1`；v3 HEAD | v0、v1：早于本仓库历史 |
| AnyTLSBean | 5 | v0 `5d74526b`；v1 `329572d1`；v2 `dd8f56d3`；v3 兼容测试接入样本；v4 证书固定、信任与默认值样本；v5 策略来源与本地 SOCKS 覆写样本（1.9.0-a9，工作基点 `0211f811`） | — |
| ChainBean | 1 | v1 `9d78e4f2`、`bbbdf577`（实体内嵌）、HEAD | v0：早于本仓库历史 |
| ConfigBean | 0 | v0 `9d78e4f2`、HEAD | — |
| NekoBean | 0 | v0 `7d9798cc` | Android API 36 上使用该提交的 NekoBean、AbstractBean、KryoConverters 写入方法与 Kryo 5.2.1 生成 `android/NekoBean-v0.bin`。字段赋值见 `NekoBeanKryoTest`，由 Robolectric SDK 35 核对字段与逐字节往返。 |
| SubscriptionBean | 5 | v1 `9d78e4f2`、`3fac5afe`、`19cb130f`、`629cdae1`；v2 `9220b316`；v4 `3bd39b94`；v5 HEAD | v0：早于本仓库历史；v3：历史上从未写出（57f4507 由 2 直接改为 4） |
| SubscriptionBean（分享格式） | 0 | v0（每个分组分享格式样本） | — |
| ProxyEntity | 1 | v0 `9d78e4f2`、`bbbdf577`；v1 `dd8f56d3`（内嵌 Shadowsocks 的是 ShadowsocksBean v2 的旧样本，内嵌链的仍是当前版本样本）、HEAD（内嵌 VMess）；内嵌 Shadowsocks v3 由 ShadowsocksBean 层的当前版本样本覆盖，ProxyEntity 层本身的格式没变 | — |
| ProxyGroup（存储格式） | 2 | v0 `9d78e4f2`、`3fac5afe`；v1 `19cb130f`；v2 `629cdae1`、`9220b316`、`3bd39b94`、HEAD | — |
| ProxyGroup（分享格式） | 2 | v0 `9d78e4f2`、`3fac5afe`、`19cb130f`、`629cdae1`；v1 `329572d1`；v2 HEAD | — |

「早于本仓库历史」：本仓库的 git 历史从 NekoBox 的首个提交 `7d9798c`（2023-03-15）开始，那时这一层已经写出更高的版本号；
这些低版本分支是为上游 SagerNet / Matsuri 的旧数据保留的，本仓库里没有写它们的实现，不伪造样本。

同一版本号内布局变过的地方：

- StandardV2Ray v0：布局 A（`7d9798c`–`e805fe7^`）没有 ECH 块、grpc 只写 path；布局 B（`e805fe7`–`fb55430^`）grpc 没有
  `break`，落入新加的 httpupgrade 分支，写 path、host、path；布局 C（`fb55430`–`b34c012^`）加了 ECH 块，版本号仍是 0。
  当前读取结合完整子类尾部区分有无 ECH 块。A / B / C 均有样本。另用 Kryo 5.2.1 和原提交的写入代码，从默认对象分别设置 ShadowTLS version 为 256、Trojan packetEncoding 为 1 且 password 以 U+0000 开头（`9d78e4f2`），以及 VMess 开启 ECH 并让其配置以 U+0000 开头（`680b362b`）。三者的前五字节均会误导旧的布局判断。
  同一组默认字段下，两个原写入器分别将 Trojan 的 packetEncoding 设为 0、password 设为 U+0000 后接 `xy`（无 ECH 块），以及保持 ECH 关闭、password 设为 `xy`（有 ECH 块），输出的完整字节相同。两种布局都能读通时沿用原读法。
- StandardV2Ray v3：布局 a（`912a066`–`4326aab^`）grpc 仍落入 httpupgrade 分支；布局 b（`4326aab`–`b39ac9a^`）grpc 已加
  `break`，只写 path，版本号仍是 3。
- StandardV2Ray v1、v2 的 grpc 一律多写（`e805fe7`–`4326aab^` 之间），v4 起一律只写 path。
- 其余带条件写出的字段（Mieru v0 的 mtu、SSH 的认证字段、Trojan-Go 的 ws 字段、StandardV2Ray v0–v2 的 ECH 子字段）
  都有取不同分支的样本。

## grpc 的两种布局

v0 与 v3 下 grpc 节点有「只写 path」（布局 A、b）和「path 之后多写 host、path」（布局 B、C、a）两种字节。当前读取在这两个
版本号上预读：把 path 之后的字节按两种布局各读到末尾，只有只写 path 读得通、多写读不通时才按只写 path 读，其余情况维持
多写读法（规则、依据与残留歧义写在 `StandardV2RayBean.grpcPathRepeated` 的注释里）。v1、v2 与 v4 起的读取路径不变。

样本：每个来源提交原有的 `vmess-grpc-tls(-ech)` 之外，布局 A（`a82e5b4f`）、B（`8e976675`）、C（`680b362b`）、a（`110f3b21`）、
b（`aa275d5e`）各有同一组 5 个边界样本，覆盖判别时两种读法各自在哪一步读不通：

| 变体 | 类 | security | path | sni | host |
| --- | --- | --- | --- | --- | --- |
| `vmess-grpc-tls-empty-path-sni` | VMess | tls | 空 | 空（与 path 相同） | `tls` |
| `vless-grpc-tls-sni-eq-path` | VLESS | tls | `grpc-svc` | 与 path 相同 | 空 |
| `trojan-grpc-none-empty-path` | Trojan | none | 空 | — | `none` |
| `trojan-grpc-none-host-tls` | Trojan | none | `trojan-svc` | — | `tls` |
| `vmess-grpc-tls-sni-empty` | VMess | tls | `/vmess-svc` | 空 | 非空 |

只写 path 的布局里 host 不进字节；多写的布局里 host 为 `tls` 时，按只写 path 读会把它当作 security 并去读 TLS 字段。
ECH 开与关在变体间交替（布局 C 覆盖 ECH 块的两种写法）。

另有 8 个样本各自钉住判别规则里的一个条件：取值都是寻常的配置，但撤掉对应条件后就会判错（用历史实现写出后逐个确认过）。

| 样本 | 布局 | 钉住的条件 |
| --- | --- | --- |
| `TrojanBean/8e976675/trojan-grpc-security-empty` | B | 两种读法都读得通时按多写读（security 为未规整的空串、path 为空） |
| `VMessBean/680b362b/vmess-grpc-security-empty` | C | 版本号 0 的多写要同时试有 ECH 块的写法（只试无 ECH 块时会落到只写 path） |
| `VMessBean/a82e5b4f/vmess-grpc-tls-short-id` | A | 多写时第二个字符串与 path 逐字节相同（sni 为空、path 与 realityShortId 的长度恰好对齐） |
| `VMessBean/aa275d5e/vmess-grpc-tls-sni-differs` | b | 同上（sni 与 path 不同） |
| `VMessBean/aa275d5e/vmess-grpc-tls-sni-eq-path-cert` | b | 版本号 3 的 enableECH 必须是 0 / 1 |
| `TrojanBean/a82e5b4f/trojan-grpc-tls-sni-eq-path-h2` | A | 布局 C 的 ECH 块里 boolean 必须是 0 / 1 |
| `VMessBean/a82e5b4f/vmess-grpc-tls-sni-eq-path-short` | A | extraVersion 必须是 1 |
| `TrojanBean/a82e5b4f/trojan-grpc-tls-sni-eq-path-sid` | A | 必须恰好读到字节末尾 |

其余条件（allowInsecure 与 mux 的 boolean 检查、预读吞掉异常、两种读法都读不通时维持多写）在寻常取值下没有找到能单独
暴露它们的节点，只由一次性的随机差分验证覆盖。

## 升版本号时怎么补样本

给某一层（例如 `TuicBean`）升版本号、改字段时：

1. **先**在改代码之前，用升级前的实现（当前 HEAD）导出这一层旧版本的样本：照「样本怎么来的」第 2–4 步，或在 JVM 单测里
   直接用当前实现写出（此时它就是「旧实现」），把字节、`assigned`、`source`（当前提交与版本）记下来；已有的 `current`
   样本就是升级前实现写出的，可以直接把它们的 `current` 改为 `false`，作为旧版本样本保留。
2. 再改代码：新版本号、新字段的写入，以及 `deserialize` 里旧版本的分支。
3. 把 `registry.json` 里这一层的 `current` 改为新版本号，把旧版本号加进 `sampled`。
4. 给保留下来的旧样本按新的读取约定改写 `expected`（新字段写成该分支给出的默认值或迁移值），逐字段写明，不要拿读出来的
   结果回填。
5. 用新实现导出新版本的 `current` 样本（全字段与默认值各一个）。

漏了第 1 或第 3 步，`KryoCoverageTest` 会失败并指出缺的是哪一层、哪个版本；漏了第 4 步，`KryoCompatTest` 会失败。
新增一个用这套格式存储的类时，在 `registry.json` 的 `classes` / `layers` 登记并补样本。

## AnyTLS 兼容测试标记（v3）

v3 仅在 AnyTLS 层的 enableECH 后追加 compatibilityTest。v0–v2 从未保存该字段，
读取分支明确置 false，旧节点不进入兼容路径。旧样本的字节、assigned 和既有字段期望均保留，
只据此规则为 expected 添加 false；旧 v2 样本改为历史样本。
2026-11-04 的两个 v3 样本由工作区生产 KryoConverters.serialize 实际写出，分别覆盖普通节点和
显式测试节点。尚无提交，因此 source.commit 为 null，workingTreeBase 记录基点；所有字段期望按
赋值与格式手写，不从反序列化结果回填。

## AnyTLS 独立证书策略（v4）

v4 在 compatibilityTest 后追加 certificatePolicy（0 固定、1 信任）。v0–v3 读为 -1，必须在数据库迁移、旧备份恢复或
通用链接导入时，按冻结的旧选核规则解析后才能运行。历史测试标记仅在此时识别固定策略。数据库 v11 先保留策略，再将
所有 AnyTLS 的 core 一次性改为自动；旧 sing-box 的信任证书不能被解释为固定值。后续编辑与订阅更新保留独立策略。

所有旧样本的字节、assigned、source 与既有字段期望保持不变，只按读取分支为 expected 添加 -1，并取消旧 current 标记。
2026-11-05 的三个 v4 样本由生产序列化实际写出，分别覆盖固定、信任和默认值；赋值和期望手写，未从反序列化结果回填。
source.commit 为 null，workingTreeBase 指向本轮工作基点；ProxyEntity 与 AbstractBean 层版本不变。

## AnyTLS 策略来源与本地 SOCKS 覆写（v5）

v5 在证书策略之后写入策略来源（int）和覆写是否用于本地 SOCKS 跳（boolean）。旧字节读取时来源为未知、SOCKS 标记为假。
v0–v3 的数据库迁移和备份恢复会结合原核心补上这两项。v4 已保存策略但缺少来源，订阅明确改变策略时会报告冲突。
v5 样本使用生产序列化入口写出，覆盖默认节点以及用户手动选择策略、持有本地 SOCKS 覆写的节点。
