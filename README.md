# NekoBox 安卓版

基于 sing-box 的 Android 通用代理客户端，内置 Xray 核心。
本项目基于 AI 驱动的工具类型应用，旨在为开发者提供一个轻量、可扩展的网络代理解决方案。

## 下载与系统要求

* Android 7.0（API 24）及以上，支持 arm64-v8a 和 x86_64。
* 前往[发布页](https://github.com/ql0202cocou/NekoBoxForAndroid/releases)下载通用 APK。
* 版本号带 `-a` 或 `-b` 后缀的是预览版。

## 界面与导航

* 底部提供配置、分组、路由、设置四个入口，支持点击或按住左右拖选；松手切换，拖出导航栏松手则取消。
* 设置分为七个分类，返回首页时恢复原滚动位置，连续切换分类后也会保留。
* 页面采用不透明的左右平移，进入分类与返回方向相反；支持从右向左布局，并遵循系统动画时长设置。

## 代理协议与订阅

支持 SOCKS（4/4a/5）、HTTP(S)、SSH、Shadowsocks、VMess、VLESS、Trojan、AnyTLS、ShadowTLS、TUIC、Hysteria 1/2 和 WireGuard。

Trojan-Go、NaïveProxy、Mieru 分别需要安装 `trojan-go-plugin`、`naive-plugin`、`mieru-plugin`；Hysteria 1 的 faketcp / wechat-video 模式也需要外部插件。

支持 Shadowsocks、ClashMeta、v2rayN 等常见订阅格式及 sing-box 出站。仅导入节点，忽略分流规则等其他配置。

## 内置核心

| 核心 | 版本 | 用途 |
| --- | --- | --- |
| [sing-box](https://github.com/SagerNet/sing-box) | v1.14.8（本仓库补丁 1.14.8-neko-1），uTLS v1.9.0-alpha.1 | 承载多数协议及全部 AnyTLS 节点 |
| [Xray-core](https://github.com/XTLS/Xray-core) | v26.11.9 | XHTTP 必需；优先承载带 REALITY 或 mldsa65Verify 的 VMess / VLESS / Trojan，并支持 Xray 特有参数 |

VMess / VLESS / Trojan 可手动指定核心；若所选核心不支持节点设置，会列出冲突字段，不自动回落到其他核心。

Mux.Cool 由 Xray 处理。对于 Trojan TCP + TLS，实测 Xray v26.11.9 对端支持 Mux.Cool。连接本项目实测的 sing-box 1.14.4-neko-4 对端时，可在节点编辑页选择 Xray 并关闭多路复用，TCP 和 UDP 均可用。

Xray handles Mux.Cool. For Trojan over TCP and TLS, an Xray v26.11.9 server supports it. With the tested sing-box 1.14.4-neko-4 server, select Xray in the profile editor and turn multiplexing off to use both TCP and UDP.

AnyTLS 支持整证书固定、独立证书信任策略、uTLS 和 ECH。升级迁移、分享链接、订阅更新及导出限制见 [AnyTLS 支持说明](libcore/anytlscompat/README.md)。

## 构建

环境要求：

* JDK 17 及以上。
* Android SDK 平台 37、构建工具 36.0.0，通过 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 指定路径。
* NDK 25.0.8775105。
* Go 1.26.x，使用该版本线的最新补丁；系统 Go 版本更高时，通过 `GOTOOLCHAIN` 指定 1.26 工具链。

```bash
./run lib core      # 构建 libcore.aar
./run lib assets    # 下载地理数据库
./run lib plugins   # 下载 Xray 核心
./gradlew app:assembleOssRelease
```

未配置签名时生成未签名的 APK。

## 致谢与许可

* 核心：[SagerNet/sing-box](https://github.com/SagerNet/sing-box)、[XTLS/Xray-core](https://github.com/XTLS/Xray-core)。
* Android 界面：[shadowsocks/shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)、[SagerNet/SagerNet](https://github.com/SagerNet/SagerNet)。
* 网页仪表板：[Yacd-meta](https://github.com/MetaCubeX/Yacd-meta)。

应用、快捷设置磁贴和通知图标取自 [Flaticon](https://www.flaticon.com/) 上 juicy_fish 的黑猫图标：[Black cat icons created by juicy_fish - Flaticon](https://www.flaticon.com/free-icons/black-cat)（应用图标用[手绘版](https://www.flaticon.com/free-icon/black-cat_8592304)，状态栏与磁贴用[线框版](https://www.flaticon.com/free-icon/black-cat_8592333)，缩放并略加粗线条）。这些图标按 [Flaticon 许可](https://www.flaticon.com/legal)使用、须署名，版权归原作者，不随本仓库的 GPL-3.0 授权；仓库其余部分按 [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0) 发布。

## 项目来源

本项目基于 [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)，上游长时间不维护后由本人 fork 后独立维护的一个小众分支，未在 GitHub 上建立派生仓库关联。

## 写在最后
* 本项目主要解决一个矛盾：自建用户更加倾向于 xray-core 和 sing-box，但是代理服务商有意规避 xray-core、sing-box 生态，导致很多客户端不能同时兼容 xray-core 和 sing-box，我创建本项目主要是给自己多了一个在手机上的备用网络加速方案。
* 本项目诞生后主要目的是：这是维护者自己使用的项目，目的是方便在手机上加速访问 GitHub、OpenRouter、Hugging Face 等开发者服务网络访问速度，维护者并不打算推广本项目做成要超过多少多少 star 的项目，维护者也不准备在本应用内加入广告。
* 当这个工具满足维护者自己的使用需求时，维护者不想在本项目中投入太多精力，这种工具能用就差不多就得了，很多事很多风险维护者并不想卷入其中。
* 想要 fork 本项目的开发者请注意：建议去上游 `MatsuriDayo/NekoBoxForAndroid` 处 fork。由于本人全程使用了 AI Coding 开发后直接推送，从不审计本仓库代码，整个仓库全凭 Agent 心情，我还是建议从上游仓库中获得源码。
