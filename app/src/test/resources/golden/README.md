# 配置输出基线（golden）

这里存的是在 Android 模拟器上采集的配置输出基线。之后的每次改动（设置注入、外核生成器改写序列化等）都重跑采集，
用比较工具与这份基线对照；JVM 黄金测试也以这里的 `input.json` 为输入。产物里的地址、凭据、密钥全部是虚构的
（见「夹具」一节）。

基线现状与沿用的约定：

- `manifest.json` 记录移除 mihomo 时（2026-11-05）的采集：sing-box 1.14.4-neko-2、Xray v26.10.21。升级核心时只做对照、
  不整体重采。
- 格式 v3：接 Xray 的本机 socks 出站带本次构建的凭据，Xray 各入站（`auth` / `accounts`，关掉 `log.access`）要求同一组
  凭据；跳实例记录 `localAuth`，凭据登记进 `dynamic.secrets`。四种插件核心的入站不认证，sing-box 接它们的 socks 出站
  也不带凭据。
- 测某个核心上的特性或合并配置的场景，夹具手动指定原来的核心（自动选核会换核时只改 `input.json` 的 `core`）。
- 选择器按分组的用户顺序输出成员，同序按节点 id，多个成员共用的标签只列一次。两个 `multi-selector-*-members` 链场景的运行基线调整了成员顺序，选中项仍作默认值。
- 局部的有意变化：按审查过的差异修改受影响的文件，再在模拟器上重采集、对照一致；不整体替换基线，`manifest.json`
  保持上一次整体采集。逐次的经过见 git 历史。
- K2（XHTTP）把 StandardV2Ray 层的 Kryo 版本号升到 8，随后在模拟器上局部重采：全部 `input.json` 的 StandardV2Ray 系 bean
  （VMess / VLESS / Trojan / HTTP / ShadowTLS）字节里只有这一层的版本号由 7 变 8，`GoldenInputTest` 恢复逐字节检查；新增
  15 个 `k2-` 场景；`sb-vmess-unknown-transport`、`xray-vless-unknown-transport` 与 `selector-bad-members` 的成员 7
  原来用 xhttp / splithttp 当「未知传输」，K2 起 xhttp 是支持的传输，三处夹具换成 kcp。`manifest.json` 只更新场景数、
  计数与校验次数，其余仍是 K1b 那次整体采集。
- AnyTLS 兼容测试接入（2026-11-04）：63 份 input.json 中的 72 个 AnyTLS 记录只更新 Kryo 字节，
  AnyTLS 层版本 2 → 3、enableECH 后追加 false。逐条核对长度只增 1、移除新增零字节后其余字节相同；
  其他输入字段、357 × 3 的所有输出和预期诊断保持原样。原 v0–v2 字节仍在 kryo 历史样本中验证，
  不涉及用户数据库迁移。采集来自全新临时 Android 37.2 ARM64 / 16 KB 模拟器。
- 导出不写 Clash API 控制接口（2026-11-30）：导出的配置不带本机 secret，sing-box 遇到空 secret 不做认证，
  `settings-clash-api` 的 `export/export.txt` 按此删去 `experimental.clash_api`，运行与测速模式不变。
- IP 字面量判断统一（2026-11-30）：`isIpAddress` / `isIpAddressV6` 的 IPv6 改为严格解析（含 IPv4 内嵌写法），
  `address/corpus.json` 只有 9 条输入的这两列与 `wrapIPV6Host` 变化（`::ffff:192.0.2.1` 等 4 条变为地址，
  `[::1]:53`、`2001:db8:::1` 等 5 条不再算地址），在全新临时 Android 37.2 ARM64 / 16 KB 模拟器上重采后替换该文件，
  其余 368 个场景三种模式的产物与基线一致（同次采集也覆盖 sing-box 1.14.6-neko-1、Xray v26.11.9）。
- 默认出口显式设置（2026-12-05）：`route.final` 由「只在出口为 endpoint 时设成 `proxy`」改为总是设成 `proxy`。
  改动前统计全部基线：没设 `final` 的配置 `proxy` 都是首个出站，sing-box 的默认出口不变。833 份产物
  （导出第 0 段 243、运行 292、测速 298）只在 `route` 里多出 `"final": "proxy"`，按此逐份插入这一行，其余字节不变；
  自定义 JSON 自带 `route.final` 的场景（`custom-node-config-json` 的 `direct` 等）照旧。在全新临时 Android 37.2
  ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致（sing-box 1.14.7-neko-2、Xray v26.11.9）。
  基线覆盖不到的自定义 JSON 行为随之改变，维护者确认保留：用 `"+outbounds"` 插到最前的出站不再顺带成为默认出口，
  要改默认出口须在自定义 JSON 里写 `route.final`；节点自定义 JSON 改掉出站 `tag` 后找不到 `proxy`，测速报错
  （这类配置运行本就不通）。
- 映射入站先于内置 DNS 劫持（2026-12-05）：映射入站把目的地改写成外核跳的服务器再路由，`port 53` / `protocol dns`
  两条 `hijack-dns` 排在映射入站规则之前时，服务端口为 53 的外核跳被当成 DNS 截走。改为两条劫持紧接在开头的映射入站
  规则之后，sniff / resolve 仍在最前，用户规则仍在劫持之后。257 份产物（运行 146、导出第 0 段 111；测速不加内置规则，
  不变）只有 `route.rules` 里这两条挪位，按此逐份改写、其余字节不变。在全新临时 Android 37.2 ARM64 / 16 KB 模拟器上
  重采后，368 个场景三种模式与修改后的基线一致（sing-box 1.14.7-neko-2、Xray v26.11.9）。
- 不能映射的外核跳只能最先拨号（2026-12-05）：faketcp 的 Hysteria 1、NekoBean 不经映射，自己直连服务器；放在链中间时
  本机 SOCKS 出站带 `detour` 到前一跳，前一跳会去连它自己的 127.0.0.1，配置不可用。改为规划时整跳拒绝。
  `chain-hy1-faketcp-middle` 三种模式由出配置改为报错；`group-dns-hy1-chain` 原本靠 faketcp 中间跳覆盖「别组不映射的跳
  带 resolver」，这一情形已不存在，中间跳改为 wechat-video（改名 `golden-gdnshy-middle`、服务器
  `hy1-middle.example.net`），改为覆盖「经映射的别组中间跳不带 resolver、不走分组 DNS」。只有这两个场景变化，在全新临时
  Android 37.2 ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致（sing-box 1.14.7-neko-2、Xray v26.11.9）。
- 选择器模式下指向选中成员的规则（2026-12-05）：以前编译成 `proxy`，即选择器本身，连接中切换成员后这条规则跟着换节点。
  改为用这个成员自己的 tag，与指向其他成员的规则一致；选「代理」的规则仍是 `proxy`。测速与导出不建选择器，不变。
  这个成员出站随之进入规则统计出站（`ruleTags`），选择器模式每轮多查它，字节记给该成员。
  只有 `selector-rule-targets/run/sing-box.json` 里这条规则的 `outbound` 由 `proxy` 改为 `golden-selr-vmess`，按此改写、
  其余字节不变。在全新临时 Android 37.2 ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致
  （sing-box 1.14.7-neko-2、Xray v26.11.9）。
- 「解析目标地址」排在映射入站之后（2026-12-05）：全局 `resolve`（策略取 IPv6 模式）以前紧跟 sniff、排在映射入站规则
  之前，外核跳的服务器地址先按 IPv6 模式解析，与内部核心跳的服务器地址策略不一致，查询失败还会直接拒绝连接。改为插在
  开头的映射入站规则之后、两条 DNS 劫持之前，sniff 仍在最前。只有 `settings-resolve-destination`、`-ipv6-prefer`、
  `-ipv6-out-of-range` 三个场景的运行产物与导出第 0 段共 6 份里这条规则后移一位，按此改写、其余字节不变。在全新临时
  Android 37.2 ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致（sing-box 1.14.7-neko-3、Xray v26.11.9）。
- 外核 ws / httpupgrade 空 Host 补服务器地址（2026-12-05）：Xray（v26.11.9）的 ws / httpupgrade 在 host 为空时依次取
  TLS 的 serverName、拨号地址，Trojan-Go（v0.10.6）的 websocket 取 `remote_addr`；经映射时拨号地址是 127.0.0.1，发出
  `Host: 127.0.0.1`。改为 Xray 无 TLS、Trojan-Go 经映射时补上服务器地址（IPv6 带方括号），与直连时核心自己发的相同；
  Xray 加 TLS 时仍不写，由 serverName 兜底（与 xhttp 原有做法相同）。基线里只有 `xray-vmess-ws` 是无 TLS、空 Host 的
  ws 节点：运行、测速的 `ext-0.xray-plugin.json` 与导出第 1 段的 `wsSettings` 各多出 `"host": "vmess.example.com"`，
  按此改写、其余字节不变；httpupgrade 无 TLS 与 Trojan-Go ws 空 Host 没有场景，由 `XrayConfigTest`、`TrojanGoConfigTest`
  覆盖。在全新临时 Android 37.2 ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致（sing-box
  1.14.7-neko-4、Xray v26.11.9）。
- 不支持的 DNS 地址报错只给 scheme（2026-12-06）：报错原来带完整地址，用户信息、主机、路径里可能有令牌，并会进启动
  错误与日志。改为 `unsupported DNS server scheme: <scheme>`（scheme 不是可显示的短值时为 `(value not shown)`）。
  只有 `settings-dns-direct-dhcp` 三种模式与 `settings-dns-unknown-scheme` 的运行、导出共 5 份 `result.json` 的
  `error.message` 变化（测速不建远程 DNS，`settings-dns-unknown-scheme` 的测速照常出配置），按此改写、其余字节不变。
- Gson 2.14.0 → 2.15.0（2026-10-24）：解析器在读完键名后更新 JSON 路径（google/gson#3098），自定义出站 JSON 写坏时的
  报错路径由 `path $.` 变成 `path $.golden-broken`。`custom-outbound-json-invalid` 三种模式的 `result.json` 与
  `selector-bad-members` 成员 6 的预期按此修改，与早就带键名的 `custom-node-outbound-json-invalid` 一致；报错只多出键名，不含取值。
- VLESS 的 vision 流控下一律写 xudp（2026-12-09）：以前没选包编码时写空串，sing-box 按原生 UDP 命令发，这条命令不带流控，
  sing-box 服务端以 `flow mismatch` 拒绝（Xray 服务端放行）；改写 `xudp` 后两种服务端都通。显式选了 packetaddr 的也写 xudp
  （它走同一条命令，两种服务端都不通；基线里没有这种场景）。
  只有 `sb-vless-vision-mux` 的三份产物（运行、测速、导出第 0 段）里这个出站的 `"packet_encoding": ""` 改为 `"xudp"`，
  按此改写、其余字节不变。在全新临时 Android 37.2 ARM64 / 16 KB 模拟器上重采后，368 个场景三种模式与修改后的基线一致
  （sing-box 1.14.8-neko-1、Xray v26.11.9）。

采集入口只编进 debug 包（`app/src/debug/`）。采集入口与实测入口长期保留：
JVM 黄金测试（见「JVM 黄金测试」一节）不覆盖 Android 一侧的外壳（DataStore 的默认值、Room 读取事务、
PackageCache、插件探测）与内置核心对合并配置的校验，这两样只有模拟器重新采集能对照。这份基线不随入口删除。

## 重新采集

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
ANDROID_SERIAL=emulator-5554 ./run golden collect            # 写到新建的临时目录
ANDROID_SERIAL=emulator-5554 ./run golden collect --golden   # 写到本目录（保留本 README，其余整体替换）
ANDROID_SERIAL=emulator-5554 ./run golden collect --out <目录> # 写到指定的空目录
```

脚本（`buildScript/golden/collect.sh`）依次：核对 `app/executableSo/<abi>/` 下的 Xray 与
`buildScript/lib/plugins.sh` 固定的 sha256 → 构建并安装 oss debug 包（`adb install -r`，保留数据）→
核对设备 APK 与本地 APK 的 SHA-256，再执行

```bash
adb shell content call --uri content://moe.nb4a.debug.golden --method collect \
  --extra commit:s:<提交> --extra dirtyCount:i:<N> --extra dirtyTop:s:<前若干条> \
  --extra codeDirtyCount:i:<M> --extra codeDirtyTop:s:<前若干条> \
  --extra singBoxVersion:s:<工作区版本> \
  --extra xrayVersion:s:<…> --extra xrayPinnedSha256:s:<…> --extra xrayPackagedSha256:s:<…> \
  [--extra allowWipe:b:true]
```

（`<提交>` 是 `git rev-parse HEAD`；`<N>` 是 `git status` 列出的有改动路径（含未跟踪文件）总数，`<前若干条>`
是排序后前 50 条换行分隔再整体 Base64（没有时为 `-`）；`<M>` 与其后一项是同样的统计，只算不在
`app/src/debug/`、`app/src/test/`、`buildScript/golden/`、`doc/` 之下的路径。路径可能多达数千条，全部放进
命令行会超出长度上限，所以只传总数与前若干条；`PackagedSha256` 取自本次安装的 APK。call 同步返回，`status=ok` 才算成功，失败时 `message`
给出原因）→ 用
`adb exec-out run-as moe.nb4a.debug tar -cf - -C files golden-out` 取回 → 写到目标目录。
其它选项：`--no-build`（不构建，直接装上一次构建的 APK）、`--no-install`（用设备上已装的包）、`--allow-wipe`。

APK 只按 `app/build/outputs/apk/oss/debug/output-metadata.json`（Gradle 每次构建写出的清单）选：取设备 ABI 对应的
那一项，没有就取 universal，文件名以清单为准，不按目录里的文件名猜（目录里常留着旧版本的 APK）。`--no-build` 与
`--no-install` 同样按清单选择 APK。脚本在调用采集入口前核对 versionCode、设备上单个 APK 的 SHA-256
与本地文件。新采集入口写入夹具前，还核对运行中的 sing-box 版本与工作区 `libcore/sing-box/constant/version.go`。
新采集入口也在清单中写入进程所用 APK 的实算摘要。主机用 Python 3 标准库复核该摘要及运行版本后才写入目标目录；旧采集入口沿用调用前核对的整包摘要，主机仍会复核运行版本。版本不符时需用
对应工作区重新编译 libcore 和 APK。历史产物仍可直接用 `golden compare` 对照。

选包、安装及 versionCode 检查与 `measure.sh` 共用；整包摘要和运行版本检查用于 `collect.sh`。

采集入口的约束：

- 只接受 adb shell（uid 2000）与 root 的调用；不启动 VPN / 代理服务，不发起网络连接。唯一启动的外部进程是内置
  Xray 的校验入口（`run -test`，只加载配置、不监听不连接，见「三种模式」），不启动外核本身。
- 防误伤：数据库里有不是采集入口建的节点 / 分组 / 规则时拒绝运行，除非带 `--allow-wipe`。采集结束后清空
  节点 / 分组 / 规则三张表，并把 `configuration.db` 的设置恢复成采集前的样子。
- 已准备或中断的实测持有数据库时，先执行 `measureFinish` 恢复设置，再采集。`--allow-wipe` 只授权替换未知夹具。
- 环境检查：Xray / Trojan-Go / Naive / Mieru / Hysteria 任一插件解析到可信外部提供方时拒绝。Xray 须选中 APK 内可执行的
  `libxray.so`，文件哈希须与脚本使用的 APK 相符。安装前脚本会按当前 ABI 核对包内 Xray 的上游 SHA-256；
  复用曾经剥离符号的旧 APK 时，用项目固定的 NDK 对已核验的上游原件执行相同的 strip，再核对摘要。

## 比较

`./run golden compare` 遇到未使用的动态值或格式外文件会报告警告并返回失败。格式外文件仍逐字节比较。

```bash
./run golden compare <新采集目录> [基线目录]                  # 全部产物，基线默认本目录
./run golden compare --sing-box-only <新采集目录> [基线目录]  # 只比 sing-box 一侧
./run golden compare --ignore-local-auth <新采集目录> [基线目录]  # 全部产物，但先去掉本机 socks 认证
```

比较逻辑在测试源集的 `GoldenCompareTree`（由 `GoldenCompareBaselineTest` 调用），规则见 `GoldenCompare.kt` 开头。
`--sing-box-only` 只比 `input.json`（不含 `formatVersion`）、`sing-box.json`、`export.txt` 的第 0 段、`result.json`
里除 `external` 之外的部分（含 `dynamic` 的个数）；外核配置（`ext-*`、`export.txt` 第 1 段起、`external`）与带格式
版本号的 `address/corpus.json` 不比较，外核一侧的动态值不出现也不给警告。它用来证明只改外核一侧的改动（含产物格式
升级）没有动到 sing-box 一侧：两侧可以是不同格式版本的产物。

`--ignore-local-auth` 比较全部产物，但比较前从两侧去掉本机 socks 认证，去掉的正好是这些位置（实现在
`GoldenCompareTree.kt` 的 `GoldenLocalAuth`，别处同名的键照常比较）：sing-box 配置（`sing-box.json` 与 `export.txt`
第 0 段）里指向 127.0.0.1 且端口经外核确认的 socks 出站的 `username` / `password`：运行 / 测速按
`result.json` 的 `external[].hops[].port`，导出按外核段中 Xray 的本机 SOCKS 入站端口；同一端口对应多个
本机 SOCKS 出站或缺少有效记录时不忽略凭据，用户自己的本机节点照常比较。Xray 配置里各入站 `settings` 的 `auth` 与
`accounts`、`log` 的 `access`（`export.txt` 的外核段按结构认核心）；`result.json`
里 `external[].hops[]` 的 `localAuth`，以及 `dynamic.secrets` 里这些凭据的值（取自跳实例的记录与 sing-box 配置里本机
socks 出站中经上述规则确认的凭据）。`input.json` 与 `address/corpus.json` 顶层的 `formatVersion` 不比较。它用来证明加认证的改动只多出
了认证：两侧可以一侧带认证（v3）、一侧不带（v2）。

## 内置核心初始化检查

JVM 黄金测试与模拟器采集都只比对产物、逐个试建出站，不会让 sing-box 初始化整份配置，DNS 路由、路由规则这一层的拒绝
它们都报「一致」（2026-12-05 `9e0cbb21` 给 fakeip 规则加 `query_type`，与其余规则的旧 `strategy` 冲突，开 FakeDNS 时
服务起不来，两者都没发现）。libcore 的 `TestGoldenConfigsInitialize`（`libcore/golden_config_init_test.go`）补这一层：
本目录每个场景运行与测速模式的 `sing-box.json` 都用应用的入口 `NewSingBoxInstance` 建一遍再关掉，不启动、不监听、不拨号，
任何一份被拒即失败。导出给原版 sing-box 的 `export.txt` 不在其中。geo rule-set 要真实数据库：

```bash
NEKO_TEST_GEOIP_DB=$PWD/app/src/main/assets/sing-box/geoip.db \
NEKO_TEST_GEOSITE_DB=$PWD/app/src/main/assets/sing-box/geosite.db ./run lib test
```

没设这两个变量时跳过用到 geo rule-set 的配置；CI 的 Go Test 步骤会设。改了生成器的 DNS、路由等非出站部分，基线更新后
要跑这一项，它只说明内置核心接受配置，连接是否正常仍要在模拟器上实测。

## JVM 黄金测试

```bash
./gradlew app:testOssDebugUnitTest --tests '*GoldenJvm*' --tests '*GoldenAddressCorpusTest'
```

配置构建只消费注入的输入（`fmt/ConfigInput.kt`）之后，整条构建能在普通 JVM 上跑。`GoldenJvmBuildTest` 对本目录
每个场景的每种模式（368 × 3）：用 `input.json` 的 `groups` / `profiles` / `rules` 建内存数据源（查询语义同 DAO），
设置取 `effectiveSettings`（Clash API secret 只在运行模式且开了 Clash API 时取，同生产外壳），包名 UID 取
`packageUids`，插件状态按 `plugins` 回答（`missing` 即「plugin X is not installed」）；再走
「采集引用闭包（`ConfigSnapshot.collect`）→ 纯构建入口 `buildConfig(input)` → `ExternalRunPlan.from` →
`assemble`（运行 / 测速）或 `exportConfigText`（导出）」，按采集入口的格式写成一棵产物树（`GoldenJvmModes.kt`），
用 `GoldenCompareTree` 与本目录做全量比较。失败信息就是比较报告：场景、模式、文件、JSON 路径与两侧的值。

与模拟器采集的差别：

- 不经过 Android 外壳（`captureConfigInput`：DataStore、Room 读取事务、PackageCache）：输入由 `GoldenJvmModes.kt`
  按 `input.json` 拼出，与外壳共用的只有两处模式判断（要解析的包名 `packagesToResolve`、是否取 Clash API secret
  `needsClashApiSecret`）。
- 组装时不做插件安装确认（`BoxInstance` 传给 `assemble` 的 `beforeHop`），也没有内置 Xray 的启动前校验
  （只进 `manifest.json`）。
- 平台换成假实现（`FakeConfigPlatform`）。端口从 50001 起递增、本机 socks 凭据用固定种子：
  都是 `dynamic` 里按出现次序替换的值。
- 数字地址解析（生产走 `Os.inet_pton`）先查 `address/corpus.json`，语料之外的输入走 `StrictNumericAddress`
  （按 bionic `inet_pton` 的规则：IPv4 四段十进制、前导零按十进制，IPv6 每组至多 4 位十六进制、不接受 zone）。
  `GoldenAddressCorpusTest` 要求它在全部语料上与设备结果一致。基线构建会查到的语料之外的输入只列在
  `GoldenAddressCorpus.KNOWN_OUTSIDE`（连同回退实现应给的结果）：`GoldenAddressCorpusTest` 按它核对回退实现，
  `GoldenJvmBuildTest` 跑完全部场景后核对查到的正好是这些。多出新输入时测试失败，要么把它补进语料（重新采集），
  要么核对回退实现在它上的结果后加进名单。

放宽只能按名单（`GoldenJvmBuildTest` 的 `RELAXATIONS`，写明原因），目前名单为空。名单上的放宽没有用到时测试同样失败，
平台差异消失后要删掉。不许为放宽改生产代码或整场景跳过。

诊断与警告基线里没有，另按 `app/src/test/resources/golden-jvm/expected-diagnostics.json` 断言（放在本目录之外：
`./run golden collect --golden` 会整体替换本目录；同目录的 `singbox-trial-corpus.json` 是 sing-box 逐出站试建的语料，见「场景与夹具」）：只列有诊断（`ConfigBuildDiagnostic`，类型与字段）或警告
（`ConfigPlatform.warn` 的文本，带异常时接「: 异常类全名: 消息」）的场景与模式，每个场景的 `note` 写明依据；其余
场景与模式都断言为空。新增或改动场景后，期望要按代码逻辑逐条写，不能拿测试的实际输出回填。

另有几组针对性的 JVM 测试，同样取本目录的输入：`GoldenJvmIsolationTest`（采集之后清空数据源、改调用方对象，
构建产物不变；构建不改写调用方对象的 bean）、`GoldenJvmPluginStateTest`（基线采集条件之外的插件状态：插件都已安装
时选择器成员全部保留；外部插件 app 的 authority 是 Matsuri exe 前缀时 Hysteria 1 免映射、不是时报插件不受支持）。

流量统计有两组测试也依赖本目录，重新采集或改动场景时要一起看：

- `GoldenTrafficBindingsTest`：全部场景 run / test 两种模式的统计关联。tag → 节点 id 与 `result.json` 的
  `build.trafficMap` 逐项相等，初始累计取自 `input.json`，放行 root uid 的判断与旧表达式一致；规则出站按测试里手写的
  `EXPECTED_RULE_TAGS` 核对（每项写明理由）。新增或改动带启用规则的场景（`settings-*` 共用一组规则，另有统一的期望）
  要在名单里按规则写出期望；名单里的场景不再存在或没核对到、放行 root uid 的场景 × 模式少于 3 个，测试同样失败。
  `trafficMap` 变了先确认是有意的输出变化，再随基线一起审。
- `TrafficScenarioTest`：流量聚合跑在若干场景的构建结果上（`sb-vmess-tcp`、`chain-2-internal`、`group-front`、
  `group-landing`、`group-front-landing`、`selector-front-landing`、`selector-chain-members`、`selector-rule-targets`、
  `chain-shared-node`、`multi-rules-front-groups`、`rules-two-to-same-node`，另借 `rules-to-main` 的那条规则改目标），
  写死了场景 id、节点 id 与分组 id（例如 `selector-front-landing` 的成员 1、2，前置 10，落地 11）。这些场景的节点、
  分组或规则变了，要跟着改测试；期望按注入的字节手算，不拿实际输出回填。

两者各管一段：JVM 黄金测试覆盖纯构建、运行计划、组装与导出文本的全部产物和诊断，跑一遍约 3 秒，改配置生成时先跑它；
模拟器采集（`./run golden collect` + `./run golden compare`）还覆盖 Android 一侧的外壳（DataStore、Room 读取事务与
排序、PackageCache、插件探测与组装前的插件安装确认、`Os.inet_pton`、Conscrypt）与内置核心对每份合并配置的校验
（`externalChecks`），动到外壳、平台实现或外核配置时仍要重新采集比较。

## 目录结构（格式 v3）

```
manifest.json                                              采集元数据，不参与比较
scenarios/<场景 id>/input.json                              输入：设置、分组、节点、规则
scenarios/<场景 id>/<mode>/result.json                      mode 为 run、test、export
scenarios/<场景 id>/<mode>/sing-box.json                    run / test 成功时：sing-box 配置原文
scenarios/<场景 id>/<mode>/ext-<n>.<pluginId>.json          run / test 成功时：第 n 组外核的配置原文（n 从 0 起，按组的顺序）
scenarios/<场景 id>/export/export.txt                       export 成功时：exportConfig() 返回的整段原文
address/corpus.json                                        地址解析语料与旧实现的结果
```

「组」来自外核运行计划（`fmt/ExternalRunPlan.kt`）：一次构建里每个走外核的跳实例（某条链上的一个外核节点；同一个
节点在不同链里是不同的跳实例）按构建登记的顺序（`ConfigBuildResult.externalChains`：链的顺序，链内按跳的顺序）编号，Xray 的全部跳实例一组，
插件核心每个跳实例一组；组的顺序按各组第一个跳实例。一组一份配置、一个进程。v1 是一个跳实例一份配置（`ext-<n>`
的 n 是跳实例序号），`result.json` 的 `external` 逐跳实例记录；其余布局与 v2 相同。v3（K0b）的布局与 v2 相同，
只是跳实例记录多了 `localAuth`、`dynamic.secrets` 多了本机 socks 凭据，配置里多了认证（见文首）。

场景 id 只用小写字母、数字和连字符。配置原文按 UTF-8 原样写入，一个字节都不改；其余 JSON 由采集入口
用 Gson 输出（缩进两格，末尾一个换行）。外核配置都是 JSON。

## 三种模式

| mode | 走的路径 | 说明 |
| --- | --- | --- |
| `run` | 真实的 `BoxInstance.init()` | `buildConfig(profile)`，再由构建结果建外核运行计划，经运行 / 测速 / 导出共用的组装入口 `ExternalRunPlan.assemble` 逐个跳实例 `initPlugin`、生成每组的配置，最后做启动前校验：用内置 Xray 的校验入口把每组合并配置加载一遍（与真实启动同一段代码；插件核心不校验）。只把 `loadConfig` 换成空操作（不建会启动的 libcore box），不调 `launch` |
| `test` | 同上，`buildConfig` 经反射调用一个真实 `TestInstance` 的实现 | 即 `buildConfig(profile, true)` |
| `export` | 直接调 `ProxyEntity.exportConfig()` | sing-box 配置后接每组一段外核配置（同一个组装入口），段间一个空行 |

与真实运行的差别只有两处：不建会启动的 libcore box（构建里的逐出站试建会在进程里建一个从不启动的 sing-box 实例，只解析与构造，不监听、不拨号）；Trojan-Go / Naive / Mieru / Hysteria 插件在模拟器上都没装，
`initPlugin` 会对它们抛「插件未安装」，run / test 预先往 `pluginPath` 填占位结果绕过（生成配置本身
用不到插件路径；占位结果不算内置二进制，与真实运行一样不校验）。每种模式都从数据库重新取实体，互不影响。

启动前校验没过时 `init()` 抛出带节点名的错误，这个场景的这种模式就记成 `error`，与真实启动时用户看到的一样；
基线里原来成功的场景若因此失败，说明有合并配置被内置核心拒绝，是要报告的发现，不能改场景绕过。每次校验的
结论记进 `manifest.json` 的 `externalChecks`，不进 `result.json`。

## 依赖模拟器条件的结果

基线在只有内置 Xray、没有任何外部插件 app 的模拟器上采集（`manifest.json` 的 `plugins` 记录了
实际状态），以下结果随这个条件而定：

- 选择器成员的规划检查（`ConfigBuild.checkMemberHop` 确认插件可用）会跳过需要插件 app 的成员，路由规则指向这类
  节点时同样被跳过（规则落入「出站不存在」）；导出模式不查插件，照常构建。这是旧行为，照实记录。
- Hysteria 1 插件节点作为链上最先拨号的一跳时免映射：判断依据是外部插件 app 是否存在及其来源。
- 按应用分流的规则只用 UID 由平台固定的系统包（`android` 与 `com.android.providers.settings` 为 1000、
  `com.android.phone` 为 1001、`com.android.shell` 为 2000）和一个不存在的包名；实际解析结果记在
  `input.json` 的 `packageUids`。
- 临时文件路径（`/data/user/0/moe.nb4a.debug/cache/…`）带应用的数据目录。
- 设备语言只影响 Toast 文案，不进任何产物；`manifest.json` 记下了 `system.locale`。

## manifest.json

| 字段 | 内容 |
| --- | --- |
| `formatVersion` | 3（K0b 起；v1、v2 见「目录结构」一节末尾） |
| `collectorWorkspace.commit` | 脚本采集时主机的 Git 提交。旧清单用顶层 `commit`。 |
| `apk.buildRevision` | 调试 APK 构建时的完整 Git HEAD。后缀 `-dirty` 表示当时有已跟踪文件改动。旧 APK 或无 Git 信息的构建，此值缺失或为空。未跟踪文件与预构建核心的内容以产物摘要为准。 |
| `apk` | `sha256` 是设备与本地选中 APK 核对一致的整包摘要。`mode` 为本次 Gradle 构建并安装（`built`）、安装已有文件（`prebuilt`）或复用已安装文件（`installed`）。旧清单没有此字段。 |
| `collectorWorkspace.dirty` | 采集时主机工作区的改动（旧清单用顶层 `dirty` 或 `dirtyPaths`）：`count` 是有改动的路径总数（含未跟踪文件，0 即干净），`top` 是排序后的前 50 条；`codeCount` / `codeTop` 是其中不在 `app/src/debug/`、`app/src/test/`、`buildScript/golden/`、`doc/` 之下的路径，`codeCount` 非 0 说明有可能影响配置输出的代码改动。 |
| `app` | applicationId、versionName、versionCode、flavor、buildType |
| `cores.sing-box` | `Libcore.versionBox()` 的原文（逐行）与其中的版本号 |
| `cores.xray` | `version`、`pinnedSha256` 取自 `plugins.sh`（上游二进制）；`installedSha256` 是设备文件的实算值。当前包保留上游字节，旧包可能记录 strip 后的摘要。 |
| `plugins` | 五个外核插件 id 的状态：`builtin`、`missing` 或 `external:<包名>` |
| `system` | API 级别（`sdkInt`、`sdkIntFull`）、系统版本、build fingerprint、ABI、页大小、语言 |
| `scenarios` / `counts` | 场景数与各模式成功 / 失败的数量 |
| `externalChecks` | run / test 模式里启动前校验的次数（每组 Xray 合并配置一次）：`checked`、`failed`、`inconclusive`（超时、被信号杀掉、进程起不来，照常继续）的总数，`byPlugin` 按插件 id 分开计（另有 `passed`），`problems` 逐条列出没过与没有结论的场景、模式、插件与原因。基线全部场景的合并配置（Xray 217 份）都应被校验且全部通过 |
| `collectedAt` | 采集时间（UTC） |

## input.json

| 字段 | 内容 |
| --- | --- |
| `formatVersion`、`id`、`description` | |
| `mainProfileId` | 被选中运行的节点 id |
| `settings` | 构建前 `KeyValuePair` 表的原样内容（按键排序，`{key, type, value}`）。每个场景先清空整张表，只写场景声明的键，外加进程启动时会写回的 `legacyAssetsMigrated` |
| `effectiveSettings` | 构建实际读到的值（未写的键取 `DataStore` 默认值），含 `SingBoxOptionsUtil.domainStrategy` 对 `dns-remote` / `dns-direct` / `server` 的结果 |
| `groups` | 分组的全部字段（按 id） |
| `profiles` | 节点实体的标量字段，加 `beanColumn`（存 bean 的列）、`beanClass` 与 `beanKryoBase64`：从表里直接读出的 bean 字节（与写进数据库的字节相同），标准 Base64、不换行 |
| `rules` | 规则的全部字段（按 id；`packages` 保持存储顺序） |
| `packageUids` | 规则里出现的包名 → `PackageCache` 解析出的 UID（未安装为 null） |
| `plugins` | 同 `manifest.json` |

`GoldenInputTest` 遍历本目录的 `input.json`，用生产代码（`ProxyEntity.putByteArray`）把每个 bean 反序列化，
核对类型，并核对重新序列化得到同样的字节。

外核配置的 JVM 黄金测试也从这里取输入：`GoldenBaseline` 列出某个 pluginId 在 run / test 下的全部外核配置（一组一个
用例），每个用例按 `result.json` 的 `external` 重建这个模式的完整运行计划（bean 每个用例新建一份；拨号目标按记录的
`finalAddress` / `finalPort` 还原：本机地址是经映射、端口即映射端口，其余是不映射，记录的必须正是节点的
`serverAddress` / `serverPort`，服务器地址本身是本机的节点分不清两者，重建时直接报错；本机 socks 凭据用跳实例记录的 `localAuth`，计划自己检查 Xray 的跳实例必须有、
插件核心的不能有；解析服务器用记录的 `resolver`；核对计划分出的组与标识和记录的一致；设置取 `effectiveSettings` 的 `logLevel`、
`ipv6Mode`、`globalAllowInsecure`），`GoldenExternalCoreCheck.assertMatchesBaseline(pluginId)` 经组装入口
`assemble` 重新生成，取这一组的配置与原文做结构比较。端口直接用记录的值；`tempFiles` 与本次 `cacheFile` 分到的路径
按动态路径比较。每个核心一个测试类（如 `GoldenXrayTest`）。

`GoldenExternalWiringTest` 直接在基线上核对两端接得上：每个场景每种模式里，sing-box 配置中每个指向本机的 socks
出站端口都恰好是某份外核配置里一个入站的端口（反过来每个外核入站也恰好被一个 socks 出站用到）；该入站绑定的出站拨向
的地址端口等于跳实例的映射目标（hysteria 1 免映射时按 `serverPorts` 拨号，只核对地址）；映射目标是本机时，sing-box
配置里有监听这个端口的映射入站。Xray 另核对第一个出站是 blackhole、每个入站恰有一条规则且指向存在的出站。认证上两端也要一致：接 Xray 的 socks 出站与
对应的入站都有凭据且相同、非空，入站的 `auth` 是 `"password"`、`accounts` 恰好一项、`udp` 仍为 true；接插件核心的
socks 出站与入站都没有；同一份 sing-box 配置里本机凭据只有一组；运行 / 测速另核对跳实例记录的 `localAuth` 就是入站要求
的。导出模式没有 `external` 记录，外核配置从 `export.txt` 的各段里取，并核对 Xray 最多一段。

`GoldenExternalInvariantsTest` 在同一批合并配置上核对外核的「哑管道」不变量：Xray 只承担节点拨号
与本机端口绑定，不启用 tun、sniffing、DNS 或用户分流规则。检查在测试源集的 `ExternalCoreInvariants`：一张键集白名单加
取值约束（各级键的必填 / 可选 / 点名禁用，出站按协议），以后加协议只改表。范围是全部场景 run / test 的 `ext-*` 配置与
`export.txt` 里的 Xray 段。这是独立于基线的一层：
重新采集基线时新增的键会被一起接受，却过不了这里。生成器侧的同一套检查与反例在 `ExternalCoreInvariantsTest`。

## result.json

```
{
  "status": "ok" | "error",
  "error": { "class", "message", "causes": [ { "class", "message" } ] },     仅 error
  "exportName": "…",                                                          仅 export 且 ok
  "build": { "mainEntId", "selectorGroupId", "profileTagMap": { "节点 id": tag },
             "trafficMap": { tag: [节点 id] }, "boxIndexNames": {}, "boxTagNames": {} },   仅 run / test 且 ok
  "external": [ { "file", "pluginId", "controller": { "port", "secret" } | null, "tempFiles": [],
                  "hops": [ { "index", "chainIndex", "profileId", "port", "finalAddress", "finalPort",
                              "inboundTag", "outboundTag",
                              "localAuth": { "username", "password" } | null,
                              "resolver": { "network", "address", "port" } } ] } ],    仅 run / test 且 ok，一组一项，按组的顺序；resolver 只在有时出现
  "dynamic": { "ports": [], "paths": [], "secrets": [] }
}
```

- `error`：构建路径抛出的异常就是这个场景的旧行为，记异常类全名、`message`（不取本地化消息）与 cause 链。
- `build` 里的映射按键排序输出；`trafficMap` 的值保持原列表顺序。
- `external[]` 一组一项：`file` 是这组的配置原文，`hops` 是组里的跳实例（`index` 是计划内序号，`chainIndex` 是
  所在链在构建登记的全部链里的序号（没有外核节点的链也占一个），`port` 是本机 socks 端口，`finalAddress` /
  `finalPort` 记跳实例的拨号目标：经映射时是 `127.0.0.1` 与映射入站的端口；不映射时是节点的 `serverAddress` 与
  `serverPort`，其中 hysteria 1（免映射的最先拨号的一跳）实际按 `serverPorts` 拨号，`finalPort` 只是节点的
  `serverPort` 字段，不参与拨号）。
  `inboundTag` / `outboundTag` 是跳实例在 Xray 配置里的入站 / 出站 tag
  （`in-<index>` / `out-<index>`）；插件核心的配置沿用单节点格式，不带标识，记为 null。`localAuth` 是这个跳实例的
  外核入站要求的本机 socks 凭据（与 sing-box 里接它的 socks 出站带的是同一组），入站不认证的（插件核心）记为 null。
  `resolver` 是不映射的跳实例自己解析服务器域名用的 DNS（`ExternalServerResolver`：sing-box 的本机 DNS 入站
  `plugin-dns-in`，udp、127.0.0.1、本次构建分的端口；只给服务器写域名、核心接受它的跳实例，导出不带；目前只有
  hysteria 1 插件写进配置的 `resolver`）；没有时不写这个键，加它之前采集的记录都没有（7 个 hysteria 1 场景有：
  `ext-hy1-`、`chain-hy1-`、`group-dns-hy1-` 开头且有不映射的域名节点的）。
- `external[].controller` 是 mihomo 测速控制器留下的字段，现在恒为 null，等下一次审查过的重采再去掉；`tempFiles` 是组装期间经
  `cacheFile` 领到、且出现在这份外核配置里的文件（hysteria 1 的 CA），采集结束即删除。
- `dynamic` 列出本模式这一次构建里每次运行都可能不同的全部取值，比较工具只按它替换：
  - `ports`：`mkPort()` 分到的端口。先按 sing-box 配置的结构找——指向 127.0.0.1 的 socks 出站的
    `server_port`（按 outbounds 顺序），再是 tag 含 `-mapping-` 的映射入站与 tag 为 `plugin-dns-in` 的本机 DNS
    入站的 `listen_port`（按 inbounds 顺序）；run / test 再补上运行计划里各跳实例的本机端口。
    两次采集同一位置一一对应。
  - `paths`：临时文件的绝对路径（run / test 来自 `tempFiles`，export 按外核配置目录前缀从原文里找）。
  - `secrets`：本次构建随机生成的本机 socks 凭据（用户名、密码各一项）。
    run / test 取自构建结果与运行计划，export 按 sing-box 配置的结构找（指向 127.0.0.1 的 socks 出站的 `username` /
    `password`）。比较时按出现次序换成 `SECRET#n`。
  - 夹具与设置固定下来的值（mixed 端口、预先写好的 Clash API secret、节点的服务器端口等）不算动态值。

## address/corpus.json

`ktx/Nets.kt` 等处的地址判断 / 解析函数在一组语料上的旧结果：`functions` 说明每个函数用在哪里，`entries`
逐条给出输入与各函数的返回值（抛异常时记 `{exception, message}`）。`parseNumericAddress` 走
`Os.inet_pton`、`isWireGuardLocalAddressList` 走 `InetAddress.getByName`，普通 JVM 上不能当对照；
以后换成纯 Kotlin 实现时，拿这份结果在 JVM 上逐条比对。语料含普通 / 越界 / 缺段 / 多段的 IPv4、带前导零
的 IPv4、各种写法的 IPv6（含 zone、IPv4 映射、方括号）、host:port、CIDR、域名、空白与非法输入。
另含 `auto`、DNS 域名及 IPv6 DNS 的裸地址、方括号与 UDP / TLS / HTTPS URI；URI 在这些底层地址助手中
按原字符串检查，DNS 生成器会另外解析协议，不把这里的 `isServerAddress=false` 当作 DNS 配置无效。

## 场景与夹具

场景表在 `app/src/debug/java/io/nekohasekai/sagernet/golden/collect/GoldenScenarios.kt`，按类别分组：
单节点（sing-box、Xray、AnyTLS、插件核心）、自定义配置、链、分组前置 / 落地、选择器、路由规则、设置变体、
分组 DNS、同核心多节点（`multi-` 前缀）、K1 选核（`k1-` 前缀）、BUG-001 短期预检（`bug001-` 前缀）、K2 XHTTP（`k2-` 前缀）。新增场景只往
表里加；场景 id 入库后不要改名：id 与节点名里的 mihomo 是历史命名，这些 AnyTLS 节点现在走 sing-box。目前 368 个场景（292 个按
单项特性分类的，加 14 个 `multi-` 场景、33 个 `k1-` 场景、14 个 `bug001-` 场景、15 个 `k2-` 场景）。

`chain-2-internal-mux` 与 `chain-internal-mux-xray-internal-mux` 覆盖两个内部节点都开 mux 的链，分别直接相连与中间夹
一个 Xray 节点。入口 VMess 配 smux / 并发 2，出口 Trojan 配 h2mux / 并发 4 / padding，内部节点固定 sing-box。
RUN / TEST / EXPORT 都只能在出口输出后一组 mux 参数；入口与中间的本机 SOCKS 出站不能带 multiplex，Xray 也不启用 mux。
`GoldenJvmBuildTest` 除全树比较外，独立检查输入确实有两个 mux 跳、链顺序及上述输出约束，防止重采基线掩盖回归。

`rules-reused-global` 和 `selector-rule-reused-global` 覆盖规则目标复用内部前置，且 Xray 映射回流指向同一出站。
RUN 的 `g-2` 必须登记节点 2，TEST 不带该规则；普通模式与选择器的主链仍关联 3、2、1。
`GoldenTrafficBindingsTest` 从外核映射端口独立核对被统计排除的入站，Go tracker 测试覆盖 TCP / UDP / flow。

`xray-reality-psk-1` 至 `-4` 分别覆盖 Chrome 100 PSK、112 PSK Shuffle、114 Padding PSK Shuffle、115 PQ PSK
与 REALITY 的组合。固定 Xray v26.11.9 的 `run -test` 接受配置，但首次真实拨号会 panic；三种构建模式均须先拒绝，
不分配端口或凭据。普通 TLS 保持原能力，成员 / 规则目标的跳过行为另由 `ConfigPrecheckTest` 验证。

`k2-` 场景钉住 XHTTP 传输（只走 Xray，手动选 sing-box 拒绝），成功的场景在采集时同样经 Xray 的 `run -test` 校验：
`k2-vless-xhttp-none-empty-host`（无 TLS、host 为空：`xhttpSettings.host` 用服务器地址补上）、`k2-xhttp-ipv6-none`（同，IPv6
服务器补成带方括号的地址）、`k2-vless-xhttp-tls-extra`（显式 host 与 mode，`extra` 带 headers、xPaddingBytes、xmux）、
`k2-vless-xhttp-reality-auto`、`k2-vmess-xhttp-none`、`k2-trojan-xhttp-tls`、`k2-xhttp-alpn-h3`（ALPN 恰为 h3）；
拒绝类（三种模式都整次失败）有 `k2-xhttp-parameters-lost`（path 为空的存量节点，`XHTTP_PARAMETERS_LOST`）、
`k2-xhttp-manual-sing-box`、`k2-xhttp-vision`（Xray 不能在 XHTTP 上跑 Vision）、`k2-xhttp-mux-cool`（Xray 不能同开
Mux.Cool）；选择器与链各两个：`k2-selector-xhttp-members`（xhttp 成员正常构建，参数已丢失的成员被跳过，期望见
`golden-jvm/expected-diagnostics.json`）、`k2-selector-main-xhttp`、`k2-chain-xhttp-first`、`k2-chain-xhttp-exit`。

`k1-` 场景的描述写明预期（选中的核心或拒绝），「对照表 N」指 K1 选核变更对照表的第 N 行（第 14 行「mihomo 握手必败的
uTLS 指纹」是 K1b 加的，对应 `k1-anytls-psk-fingerprint-certificates` 与 `k1-anytls-randomized-mihomo-manual` 两个场景）；
夹具都是 K1 写出的数据，手动核心值照原样生效（存量数据的升级标注不经过这里，由 `LegacyProfileUpgradeTest` 等单测覆盖）。

`bug001-` 场景钉住 BUG-001 短期预检（`fmt/SingBoxValueSets.kt`：内部核心跳的枚举取值不在 sing-box 名单里时构建前
报错）的两种语义：`bug001-selector-bad-ss-member` 的选择器里没选中的 Shadowsocks 成员 method 是 `not-a-cipher`，
运行模式下被 `planOrSkip` 跳过、留一条 `ProfileSkipped` 诊断（期望见 `golden-jvm/expected-diagnostics.json`），
测速与导出只构建选中的节点；`bug001-main-bad-ss` 的主节点本身是这样的节点，三种模式都整次失败。

另外 12 个 `bug001-` 场景钉住逐出站试建（`fmt/SingBoxTrial.kt`、`libcore/outbound_trial.go`：内部核心跳的出站 / 端点在规划
时交给 sing-box 只解析与构造一次，把证书 PEM、ECH 配置、SSH 密钥、SS2022 与 WireGuard 密钥、未知选项这类加载期才报的格式错误
提前到规划）。夹具都过得了 Kotlin 一侧的预检，每个坏节点用独立、唯一的服务器域名：`bug001-selector-bad-*`
（ss2022-key、certificate、ech、ssh、wireguard、custom-json）的选择器里没选中的坏成员在运行模式下被跳过，诊断带类别说明
（期望与理由见 `golden-jvm/expected-diagnostics.json`），测速与导出只构建选中的节点；`bug001-selector-custom-resolver`
的成员自定义出站 JSON 写了 `domain_resolver`，不被跳过（libcore 把它改指占位 DNS 再试建，防误杀）；`bug001-chain-member-bad`
的成员是链，出口那一跳坏，整条链被跳过（`reasonNamesProfile` 为 false）；`bug001-rule-target-bad` 的规则目标坏，运行与导出模式
跳过目标、规则按出站不存在处理；`bug001-front-proxy-bad` 的分组前置坏，前置在每个成员的链里，选中的节点也起不来，三种模式都整次
失败；`bug001-main-bad-certificate`、`bug001-main-bad-wireguard` 的主节点本身坏，三种模式都整次失败。整次失败的场景
（含 `bug001-main-bad-ss`）没有诊断与警告，不在 `expected-diagnostics.json` 里。

JVM 黄金测试靠试建语料 `golden-jvm/singbox-trial-corpus.json` 让这些节点失败：语料只记失败的输入，每条是（种类，构建实际发出的
试建 JSON）→（类别，字段路径），`GoldenJvmModes` 的平台假实现按 JSON 结构查表，查不到的一律通过。类别与路径是手写的，由 libcore 的
Go 测试 `TestTrialCorpus` 用真实的 vendored sing-box 逐条核对，不从 JVM 输出回填；`kind` / `json` 由
`GoldenTrialCorpusRegenerateTest`（设了环境变量才跑）按 `server` 从构建发出的试建 JSON 里回填，生成器改了试建 JSON 时重新回填。
`GoldenJvmBuildTest` 跑完全部场景后核对语料的每一条都被查中过（「正好是这些」）；`TestTrialGoldenOutbounds` 另在主机上核对基线里
每个出站 / 端点都能通过试建，等于验证「语料之外一律通过」的回退。这 12 个场景的产物取自 JVM 黄金管线，待模拟器重采确认。

`multi-` 场景专门覆盖「一次构建里同一种外核（Xray）有多个节点」，也就是 K0 把同核心节点合进一份配置、
一个进程时要改变的情形；在 K0 之前采集，记下每个节点各占一个进程、各有一份配置的旧输出。来路包括：选择器分组里
多个 Xray 成员（分别选中内核、Xray 成员）、路由规则指向多个外核节点、一条链里有多个同核心节点、
同一个外核节点出现在两条链里（都不是最先拨号的一跳；顺序相同与相反各一个）、选择器的前置与落地各是外核节点（落地在
每个成员的链里各出现一次）、选择器成员本身是链、外核节点与 Trojan-Go / Naive / Mieru 混在同一条链里（含选择器成员
是这类链）、分组前置是外核链、规则目标所在分组带外核前置。节点用各自的服务器域名与 SNI，便于在合并后的配置里分辨。

夹具（`GoldenFixtures.kt`）完全虚构且确定：地址只用 example.com / example.net / example.org 的子域与
192.0.2.0/24、198.51.100.0/24、203.0.113.0/24、2001:db8::/32；服务器端口都在 30000 以下（避开系统分配的
临时端口）；UUID、密码、REALITY / WireGuard 密钥、ECH 配置等由固定文本编码而来，证书是自签的虚构证书
（CN=golden.example.com）。节点、分组、规则都按显式 id 写入；每个场景开始前把构建会读到的设置全部显式写好
（含 Clash API secret 的固定假值）。采集入口在每种模式后核对设置表、每个场景结束时核对数据库，发现被构建
改写就让整次采集失败。

## K0 实测（measure）

K0（每种核心一个进程）动手前后的对照数据：用一个外核节点很多的选择器分组启动服务，记录外核进程数随时间的变化、
系统对 phantom process 的清理、应用重启外核的日志、内存与冷启动耗时。只测量，不改变任何运行行为；结果不进仓库。

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
ANDROID_SERIAL=emulator-5554 ./run golden measure --out <空目录>            # 默认：38 Xray + 2 sing-box，取样 120 秒
ANDROID_SERIAL=emulator-5554 ./run golden measure --xray 8 --out <空目录>   # 低于 32 个上限的对照
```

选项：`--xray` / `--singbox <N>`（各类节点个数，默认 38 / 2，两类合计 1 至 600 个）、`--duration <秒>`（默认 120）、
`--interval <秒>`（取样间隔，默认 3）、`--mem-at <秒>`（第一次记内存，默认 30，结束前再记一次）、
`--mode vpn|proxy`（默认 vpn）、`--log-level <N>`（默认 1，见下）、`--settle <秒>`（拉起界面后等多久再启动，默认 5）、
`--out`、`--allow-wipe`、`--no-build`、`--no-install`（与采集相同）。`./run golden measure --help` 列出全部选项。
汇总要用 `python3`（只用标准库）。

### 脚本做了什么

1. 构建、按清单选 APK、安装、核对 `versionCode`（同采集）。
2. 只读地记下设备条件：系统版本与 API 级别、内存、CPU 数、`device_config get activity_manager max_phantom_processes`
   （`null` 为默认 32，全系统合计）、`settings get global settings_enable_monitor_phantom_procs`（`false` 时系统不杀）。
   VPN 模式下把本应用的 `ACTIVATE_VPN` appop 设为 `allow`（等同用户在授权框点了确定），结束时恢复原值。
3. 若有上次实测的标记，先 `am force-stop`。随后 `content call … --method measurePrepare`：防误伤检查，记下原有设置，写入夹具与实测设置 →
   再 `am force-stop`，清空应用日志 `cache/neko.log`：主进程与 `:bg` 都按实测设置重新起来（日志等级在进程启动时读）。
4. `am start -W` 拉起主界面，等 `--settle` 秒，记下启动前全系统进程数，开始在后台收 logcat（main / system / events /
   crash，`-v epoch`）。
5. `measureStart`：与界面启动按钮同一路径（`VpnRequestActivity.StartService`）——VPN 模式先确认
   `VpnService.prepare()` 为空（已授权），再 `SagerNet.startService()`，记下发出请求的时刻后立即返回。
   从后台启动前台服务在 Android 12 起受限，这里有两重保证：请求由主界面在前台的主进程发出（与用户点按钮时相同的
   进程状态），VPN 模式另有系统对持有 `ACTIVATE_VPN` 的应用的豁免。被拒时 `startService()` 返回空，入口报错。
6. 每 `--interval` 秒一次：同一条 `adb shell` 里取设备 uptime 与 `ps -A`，再调 `measureStatus` 取服务状态，直到
   `--duration`。到 `--mem-at` 秒与结束前各记一次内存：经 `run-as` 读主进程、`:bg` 与全部外核子进程的
   `/proc/<pid>/smaps_rollup`。取样结束后读一次 `dumpsys activity processes` 里系统登记的 phantom process。
7. `measureFinish`：发 `Action.CLOSE` 广播停止服务（与通知栏停止按钮同一路径），等到 `Stopped`（30 秒），移除本次实测标记的主界面任务，再清空节点 /
   分组 / 规则三张表、按标记文件恢复设置。没停下来时不清夹具，脚本 `am force-stop` 后再调一次。脚本退出（含失败、
   Ctrl-C）时总会走这一步。之后再取一次进程表核对外核残留，取回 `neko.log`，汇总。

### 实测入口的约束

- 与采集入口同一个 provider（`GoldenCollectProvider` 的 `measure*` 方法，实现在 `GoldenMeasure.kt`），只编进 debug 包，
  只接受 adb shell 与 root 的调用；与采集互斥。provider 串行处理调用，准备和结束之间的持久标记在进程重启后继续生效。
- 防误伤：数据库里有不是实测入口建的节点 / 分组 / 规则时拒绝，除非带 `--allow-wipe`；服务正在运行、或采集被打断留下了
  标记文件时也拒绝。夹具写入前建标记文件 `files/golden-measure.owned`（内容是原有设置表），清理完删除；中途被打断时，
  下次运行据它认出夹具并按它恢复设置。两个工具都先同步临时文件再原子发布标记，重试沿用首份快照；标记损坏即拒绝清理，设置在同一事务内恢复成功后才删除标记。
- 设置：整表清空后只写实测需要的键——`serviceMode`、`logLevel`、选中的分组与节点、两个 DNS（`https://dns.example.net/dns-query`
  与 `https://192.0.2.53/dns-query`，连不上，不向真实服务器发查询）——外加进程启动时会写回的 `legacyAssetsMigrated`；
  其余取代码默认值。
- 日志等级默认 1（warn）：0 会让 `Logs` 整体关闭，看不到 `GuardedProcessPool` 的「was killed / restart process」。
  这也会让 Xray 以 warning 级别输出日志，与等级 0 的用户略有不同。
- 夹具：一个选择器分组（id 1），成员依次是 VLESS + REALITY（`xtls-rprx-vision`，uTLS chrome，自动选核走 Xray）、sing-box 内核节点（Shadowsocks 与 VMess + WS + TLS
  交替），选中第一个成员。服务器地址按顺序取
  192.0.2.0/24、198.51.100.0/24、203.0.113.0/24 的 IP 字面量，凭据沿用采集夹具的虚构值。`measurePrepare` 会用生产代码
  构建一次选中节点的配置，核对外核数量与参数一致，否则报错（并照常清理）。

### 结果目录

```
result.json      汇总（字段见下）
raw/             原始数据：device.txt、host.txt、prepare/start/finish(.txt|.json)、samples.txt、mem-*.txt、
                 phantom-table.txt、ps-before.txt、ps-after.txt、logcat.txt、neko.log、am-start.txt、top-activity.txt
```

`result.json`（格式 v1，时间 `tMs` 都是相对发出启动请求的毫秒数，负数为请求之前）：

| 字段 | 内容 |
| --- | --- |
| `args` | 本次参数 |
| `app` | 包名、APK、versionCode、采样时的工作区提交与改动数、APK 的 `buildRevision`（与采集同义）、Xray 版本（取自 `plugins.sh`） |
| `device` | 系统版本、API 级别、build 类型、fingerprint、型号、ABI、`memTotalKb`、`cpus`；`maxPhantomProcesses` / `monitorPhantomProcs` 的原值与生效值；`processCountBeforeStart`（发出启动前 `ps -A` 的进程数）；`vpnAppopBefore`；`topActivityAtStart`（发出启动时前台的界面） |
| `fixture` | `measurePrepare` 的返回：各类成员数、选中节点、按生产代码构建出的外核跳实例分布 `externalIndex` 与按运行计划应起的进程数 `externalProcesses`（都按插件 id 计） |
| `start` | `connectedMs`：从发出启动到服务报 `Connected` 的毫秒数（主进程收到状态回调的时刻）；`transitions`：取样期间收到的全部状态变化（含消息）；没连上时 `failure` 给出状态与原因；请求本身失败时 `error` |
| `processes.xray` | `expected`（按运行计划应有的进程数，取自 `fixture.externalProcesses`；K0 起 Xray 1 个）、`nodes`（节点数）、`max` 与 `maxAtMs`、`final`（最后一个样本）、`secondHalfMin` / `secondHalfMax`（后半段的范围）、`distinctPids`（取样期间出现过的不同 pid）、`pidsBeyondExpected`、`pidsNewAfterConnected`（连接后才出现的 pid，即重启出来的）、`pidsGoneBeforeEnd`。取样间隔内生灭的进程看不到，这些数只是下限 |
| `processes.bgPids` / `mainPids` | 取样期间出现过的 `:bg` / 主进程 pid（多于一个说明进程重启过） |
| `phantom` | 取样期间 logcat 里 ActivityManager 的 `Killing PhantomProcessRecord … : <原因>`：`killCount`、其中本应用外核的 `killCountOurCores`、按进程名与原因的计数、首末次时刻、`bursts`（2 秒内的算一批，带设备 epoch 秒与被杀 pid）与 `burstIntervalsMs`；`amKillEvents`（events 缓冲区的 `am_kill`）；`knownAtEnd` / `knownAtEndOurCores`（取样结束时系统登记的 phantom process 数）；`sampleLines`（含 phantom 字样的原文，前 12 条） |
| `appLogs` | `neko.log` 里 `GuardedProcessPool` 的日志：`counts`（`startProcess`、`killed`、`unexpectedExit`、`exitsTooFast`、`restartProcess`、`stopGuard`，各给总数 `all` 与其中 Xray 的 `xray`）、`samples`（每类前 5 条原文）、`events`（时刻按 Go 日志前缀算，只精确到秒） |
| `memory` | 两次内存快照（`t<秒>` 与 `end`）：`main`、`bg`、`xray`、`externalCores`（含正在 fork 的子进程）、`total` 各给 `count`、`pids`、`pssKb`、`rssKb`、`swapPssKb`；`memAvailableKb`。PSS 已按共享页摊分，可直接相加；RSS 合计重复计入了共享的代码页，只作参考 |
| `final` | 取样结束时的服务状态、是否仍在运行、取样期间是否停过及停止消息（例如外核反复退出太快被守护放弃） |
| `stop` | 停止是否成功、停止前状态、`stopMs`、是否强行停止了应用、恢复的设置条数、三张表是否已清空、`leftoverProcesses`（停止 2 秒后残留的外核进程数） |
| `samples` | 每个样本：`tMs`、`systemProcesses`（全系统进程数）、`xray`（pid 列表）、`mainPid`、`bgPid`、`forkingChildren`（fork 之后、exec 之前仍叫「包名:bg」的子进程，即正在启动的外核）、`orphanCores`（父进程不是 `:bg` 的外核进程数）、`state` |

### 读数时注意

- 系统并不在外核进程一超过上限就清理：只在内部事件触发 CPU 统计扫描时才登记新的 phantom process 并按上限清理
  （在 API 37 模拟器上观察到大约每 5 分钟一轮，一轮里可能连续扫描几次）。120 秒的窗口可能一次扫描都没碰上，这时
  `phantom.knownAtEnd` 为 0；要看清理周期，用 `--duration` 跨过至少一轮。
- 冷启动指：主进程与 `:bg` 是本次 `am force-stop` 后新起的，服务从未启动过，外核进程不存在；`:bg` 在拉起主界面时
  已由界面绑定服务而启动，不计入 `connectedMs`。
- `connectedMs` 含外核的启动前校验与启动就绪等待（`BoxInstance.init` / `launch`）。二者各自的耗时记在 `raw/neko.log`
  的 Info 行里：`<插件 id>: config of <N> hops checked in <毫秒> ms`（每组一行）与
  `external cores: <已就绪数>/<总数> local inbounds ready in <毫秒> ms`；汇总不解析它们。K0b 起就绪等待对内置 Xray 的每个入站做带用户名 / 密码的 SOCKS5
  握手（凭据取自运行计划）；Xray 配置关掉了访问日志（`log.access` 为 `none`），探测与正常连接都不再留 accepted 行。

## 2026-11-05 AnyTLS 正式支持与默认 sing-box

普通自动 AnyTLS（包括 certificates、证书指纹与 chrome120）使用内部 `neko-anytls`，支持整证书固定与首张 PEM
固定；私有扩展配置拒绝作为通用 sing-box 配置导出，固定策略可改选 mihomo。选择器的自动 AnyTLS 成员也走内部出站。
原有 mihomo 生成器专用场景显式指定 mihomo（含选择器的坏证书成员），只改输入 core，保留原配置输出和错误校验。
`chrome_psk` 等既有兼容实现拒绝的指纹不再退回旧原生实现，未知指纹诊断隐藏取值；冲突按 sing-box 优先排列。
`sb-anytls` 原 ECH 值只是占位字节，换为结构合法的公开测试配置，确保运行/测速正例通过真实 trial。
相对 1.9.0-a9，五个既有场景的通用配置导出由成功变为明确拒绝；`k1-anytls-psk-fingerprint-certificates`
的运行、测速和导出均因不受支持的 `chrome_psk` 而拒绝，不再使用旧原生路径。`sb-anytls-certpin` 的运行和测速
从拒绝变为支持。其他协议逻辑不变，选择器的 Xray 端口按移除 AnyTLS 外核映射后的既有分配顺序前移。
未整体替换基线；`manifest.json` 保持历史整体采集记录，诊断预期只更新理由，历史 Kryo 样本未回填。

同日补充独立证书策略：63 份 input.json 中的 72 个 AnyTLS 记录由生产序列化更新为 Kryo v4，默认显式保存固定策略。
`sb-anytls-certificates` 专门覆盖旧 sing-box 的自定义信任证书，改为信任策略且 insecure=false；运行/测速输出应包含
`certificate_policy: "trust"`，不再绕过验证。其他场景的策略与配置输出不变。旧 Kryo 兼容性样本保留原字节，
上述 input 更新只用于当前配置构建场景，不代替数据库迁移与历史字节测试。

同日修复导出限制被跳过：新增 `rules-to-node-anytls`，运行配置必须保留指向内部 AnyTLS 的规则，导出必须整体失败且不生成
`export.txt`；不能将合法规则当作坏节点删除。原六个 AnyTLS 导出拒绝场景仅将原因类改为 `ConfigExportException`，状态与
消息不变。全部 358 个场景在专用 Android 37.2 ARM64 / 16 KB 模拟器重新采集并逐项核对；只更新上述文件与 manifest 的
场景数、结果计数，保留历史采集元数据，诊断预期没有回填。

`sb-anytls-native-overrides` 覆盖迁移后使用原生 JSON 的信任策略节点。运行、测速和导出均应生成 `anytls`，
保留 `idle_session_timeout`、`min_idle_session`、`tls.fragment`、`tls.min_version` 和信任证书。原有 358 个场景输出不变。

2026-11-05 的迁移复验增加 `mihomo-anytls-local-override`。旧 mihomo 节点在 AUTO 下的运行、测速与导出均将
`network: tcp` 写入本机 SOCKS 跳。已有 65 份输入中的 74 条 AnyTLS 记录升级到 Kryo v5，逐条核对只增加策略来源和覆写目标字段。

移除 mihomo 后复核：`k1-vmess-manual-mihomo`、`k1-trojan-manual-mihomo` 继续保留手动 `core=3` 的输入。
11→12 迁移只规范 AnyTLS，不会把 VMess / Trojan 的旧核心值改成自动；这两个负例的 RUN / TEST / EXPORT
必须全部以 `CORE_VALUE_UNKNOWN` 拒绝，无配置产物、无跳过诊断。只更新这两个场景及 manifest 的结果计数，
并由 `GoldenJvmBuildTest` 单独断言原核心值与失败原因，防止通过修改输入将负例变成正例。
