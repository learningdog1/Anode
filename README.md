<div align="center">

<img src="docs/screenshots/anode-logo.svg" width="92" height="92" alt="Anode Logo" />

# Anode

面向 [NodeSeek](https://www.nodeseek.com) 主机与开发者社区的原生 Android 客户端

[![Release](https://img.shields.io/badge/Release-v3.2.2-2D637E?style=for-the-badge)](https://github.com/learningdog1/Anode/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B-0B7A75?style=for-the-badge&logo=android&logoColor=white)](https://github.com/learningdog1/Anode/releases/latest)
[![License](https://img.shields.io/badge/License-MIT-C86D00?style=for-the-badge)](LICENSE)

[下载安装](#下载与安装) · [功能总览](#功能总览) · [核心功能](#核心功能) · [本地构建](#本地构建与开发) · [隐私与声明](#隐私安全与免责声明)

</div>

<p align="center">
  <img src="docs/screenshots/01-explore-paper-light.png" width="23%" alt="脉冲首页" />
  &nbsp;
  <img src="docs/screenshots/06-topic-reader.png" width="23%" alt="帖子阅读器" />
  &nbsp;
  <img src="docs/screenshots/27-my-servers-probes.png" width="23%" alt="探针监控" />
  &nbsp;
  <img src="docs/screenshots/25-restock-monitor.png" width="23%" alt="补货监控" />
</p>

---

## 下载与安装

> [!TIP]
> 前往 [**GitHub Releases (`v3.2.2`)**](https://github.com/learningdog1/Anode/releases/latest) 下载已签名正式版 `Anode-v3.2.2-release.apk` 直接安装，后续支持在应用内检查与更新。

- **包名与版本**：`com.nodeseek.app` · 当前正式版 `v3.2.2`（`versionCode = 41`）
- **近期更新（`v3.2.2`）**：海外情报服务端迁移至全新高可用节点并升级 RSS 条件轮询与防限流熔断架构，恢复实时海外促销同步与历史情报覆盖（同步更新客户端内置 TLS 证书绑定）。
- **系统要求**：Android 8.0+（`minSdk = 26`，`targetSdk = 36`），适配手机、平板与折叠屏双栏浏览

---

## 功能总览

| 模块 | 核心能力 |
| :--- | :--- |
| **社区浏览与创作** | 脉冲信息流（已读帖 `+N 新` 增量徽章）、自定义首页频道排序、离开期间速览、全站统一搜索、离线收藏与续读足迹（本地瞬时搜索）、杂志级帖子阅读（ANSI / `:::: tabs` / WebM 动图贴纸、多页末页倒序连读与跳楼返回胶囊）、投票与星尘打赏、杂志长图二维码分享、Markdown 发帖与私信插图、图片隐私打码编辑与 NodeImage 云端相册 |
| **交易、拼车与风控** | 15 币种 VPS 剩余价值双向折算（总价 / 溢价）、同款市场溢价参考与高清估值参考卡片一键图卡回帖、卖家交易信誉卡（曝光初筛 + 官方交易平台成交明细）、已出结帖脱敏与交割清单、拼车分摊计算器与车位状态管理 |
| **主机监控与域名资产** | 哪吒 v0/v1 与 Komari（含 RPC2）2s 实时探针（服务器卡片一键直达测机与 SSH/探针终端）、流量耗尽预测与闲置识别、票根式多币种 VPS 资产账本与一键出机发帖、独立域名 RDAP 到期与本机 HTTPS TLS 证书临期后台巡检 |
| **手机端测机与轻量 SSH** | 物理网卡绑定 ICMP Ping / TCPing、原生并发 `iperf3`、去程与一键 VPS 反向回程 Traceroute、原生 IP 鉴定、自动出图测评报告、购入基线 `Before vs After` 对比、加密 SSH 主机保险库、探针 WebSocket 终端、SFTP 文件抽屉（单文件本地导出下载与 `.bak` 一键回滚）与 NodeQuality 官方四栏导出 |
| **邮箱、活动与雷达** | 会话隔离 Seek 邮箱（`seek.li`）、OTP 验证码守望与通知栏一键复制、VPS/域名账单邮件自动入库、社区活动聚合与 drand 链上验奖、LET 海外促销聚合、VPS 补货监控（Beta / 实验性，本机巡检 + 自有 VPS 云端 `v4` 守护 7×24 秒级托管，双端对齐解析引擎、直连 SSH 与哪吒 v1 / Komari 探针终端免密一键部署、回环 FlareSolverr 解盾加固与失联兜底）、关键词/正则脉搏雷达、Telegram Bot 独立通知中心（三步引导自动发现、14 类全站通知分项订阅与主力 VPS 7×24 云端监控守护 `anode_tg_monitord.py` 覆盖 12 类通知闭环、`/status` 自检、模块级熔断、共享按需后台云端失联探活与失联本机兜底）及 Bark / Webhook 外部告警转发（含最近投递脱敏诊断） |
| **账号、桌面与数据安全** | 多账号加密分槽隔离切换、一行签到与手气榜、鸡腿/星尘账簿、邀请码与小黑屋公示、Jetpack Glance 桌面小组件与 App Shortcuts、内容过滤屏蔽、v1 明文 JSON 与 v2 口令加密全量备份恢复 |

---

## 核心功能

### 社区阅读、搜索与创作

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/08-topic-composer.png" width="210" alt="Markdown 发帖编辑器" />
</td>
<td valign="top">

- **脉冲首页与自由定制**：悬浮三标签底栏（`首页 / 功能栏 / 我的`），支持拖拽定制首页频道排序与显隐、折叠置顶公告、已读/未读区分、`读至 #N 楼` 续读标签、已读帖 `+N 新` 增量徽章与再点底栏置顶刷新；离开应用一段时间后再打开，自动生成**离开期间速览**，未登录态支持 RSS 快速降级浏览。
- **杂志级帖子阅读**：原生解析 ANSI 终端彩色跑分块、`:::: tabs` 多标签测评卡、GFM 表格、WebM 动态贴纸与双指缩放灯箱；提供只看楼主、多页末页倒序连读、右侧震动楼层滑块、跳楼后 `↩ 返回 #原楼层` 悬浮胶囊、**帖内投票**、加鸡腿与**星尘打赏 / 收款卡**。
- **长图分享与离线沉淀**：可将主楼或单条回复导出为高清**杂志长图**（完整保留 ANSI 与贴纸、自动智能分页、可选原帖二维码）；配备全站统一搜索（找帖子 / 找用户 + Google `site:` 兜底）及支持**本地瞬时搜索**的离线收藏快照与阅读足迹。
- **发帖编辑与图床隐私**：支持版块与阅读权限分级、实时预览与草稿自动保存；图片上传前内置**隐私打码编辑**（画笔涂鸦 / 框选马赛克并自动清除 EXIF），并集成 **NodeImage 云端图库相册** 方便复用与删除。

</td>
</tr>
</table>

### 二手交易、拼车与卖家风控

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/09-vps-valuation.png" width="210" alt="VPS 剩余价值折算器" />
</td>
<td valign="top">

- **15 币种双向 VPS 估值与图卡回帖**：高精度 `BigDecimal` 计算引擎覆盖 15 种货币（13 种 ECB 实时汇率同步 + 离线兜底与手动校准），支持固定天数与闰年自然周期；支持**按总价算溢价 / 按溢价算总价**双向无损切换，从交易帖打开自动带入续费/周期/到期与报价，并支持 Push 过户费与中介费分摊；支持精简摘要、三栏核算表以及**高清 `1000px` 估值参考卡片图片**（浅/深双主题、环形周期表盘、P25~P75 市场区间箱线图）上传 NodeImage 直接图卡回帖或发帖。
- **同款市场溢价参考**：基于正向白名单与 60+ 主流商家别名精准识别机型，在搜索接口异常时自动降级至交易版兜底，分层展示同款总价 / 溢价中位数与本帖估价，并支持在交易帖内一键生成同款参考图卡回帖。
- **卖家交易信誉卡**：默认通过曝光版快照零搜索初筛风险，支持按需深度检索、多页历史交易帖统计与本机私人标签备注；可选配置 **NodeSeek 官方交易平台**（`agent.nodeseek.org`）API Key 查看官方成交场次、累计金额与分角色明细。
- **已出结帖与拼车工具**：**结帖与交割助手**可一键标题标记 `[已出]`、自动检测并脱敏正文中的 IP / 邮箱 / 密码 Token；**拼车工具**支持多人月/季/年分摊与跳车按天退费计算，以及一键更新拼车帖车位与满车状态。

</td>
</tr>
</table>

### 我的服务器与域名证书资产

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/28-my-servers-ledger.png" width="210" alt="VPS 资产账本" />
</td>
<td valign="top">

- **哪吒 / Komari 实时探针**：同时接入哪吒探针 v0/v1 与 Komari（含 RPC2）面板，前台 2 秒静默刷新在线状态、CPU / 内存 / 硬盘 / 带宽，支持紧凑卡片与高密度列表双视图切换，**服务器卡片一键直达测机与 SSH / 探针终端**；内置月流量耗尽预测、80% 流量预警与长期闲置机器识别。
- **VPS 资产账本与一键出机**：票根式多币种续费账本，支持多选预设 / 自定义标签、90 天续费时间线、到期与逾期提醒、**一键「已续费」按周期顺延**及**自动续费到期滚动**；支持一键直达测机与 SSH/探针终端，点击「不想续了 · 一键出机」直接联动估值器生成交易帖。
- **域名与 TLS 证书巡检**：功能栏独立提供**域名 / 证书资产**管理页，自动追踪 **RDAP 域名注册到期日** 并支持**本机 HTTPS TLS 证书临期后台巡检**，统一预警临期续费与证书异常。

</td>
</tr>
</table>

### 手机端测机与历史基线对比

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/29-mobile-netbench.png" width="210" alt="手机端测机" />
</td>
<td valign="top">

- **物理网卡绑定探测**：内核级 `ICMP Ping` 与 `TCPing` 支持通过系统网络绑定直连真实蜂窝 / Wi-Fi 物理网卡，绕过 VPN / 代理实测真实链路并绘制实时 RTT 波形，清晰对照本机真实出口 IP 与代理出口 IP。
- **原生并发 `iperf3` 与双向 Traceroute**：内置纯 Kotlin `iperf3` 客户端，支持 `-P` 并发流、`-O` TCP 慢启动预热剔除、1–60s 自定义时长与服务端接收侧速率对齐；支持**去程 MTR 与一键 VPS 反向回程 Traceroute**，自动识别三网骨干线路。
- **原生 IP 鉴定与自动出图报告**：联动 GeoIP 与 RIR RDAP 判定原生 / 广播 IP；支持离屏渲染适配论坛列宽的横版可视化测评卡，通过 NodeImage 自动上传并生成脱敏图文 Markdown 报告。
- **购入基线 `Before vs After` 对比**：可将测评结果保存为购入基线，日后复测自动比对吞吐、延迟、丢包、回程线路与流媒体解锁变化并一键导出对比卡。

</td>
</tr>
</table>

### 轻量 SSH、探针终端与 SFTP

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/30-lite-ssh-ansi.png" width="210" alt="轻量 SSH 与一键测机" />
</td>
<td valign="top">

- **探针同步加密保险库**：Android Keystore `AES-256-GCM` 本地加密保存主机凭据，支持从已启用的哪吒 / Komari 面板一键同步主机地区、IP 与标签；提供三级可折叠分组列表、TOFU 指纹校验、**多跳 ProxyJump 跳板机**与前台服务保活。
- **双模终端与 SFTP 文件抽屉**：按主机自由切换**哪吒 / Komari 探针 WebSocket 终端**或**直连 SSH 交互终端**；内置 **SFTP 可视化文件抽屉**，支持远程目录浏览、新建文件夹、单文件本地导出下载（SAF）、上传预览与 `.bak` 备份一键回滚。
- **一键测机与官方格式导出**：内置多套非交互测评脚本与自定义扩展，支持自动应答、终端自适应防折行缩放、独立通道一键装启远端 `iperf3`；支持 IP 自动脱敏与 **NodeQuality 官方四栏 `:::: tabs`** 测评报告导出及多轮合并。

</td>
</tr>
</table>

### Seek 邮箱、社区活动与监控雷达

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/17-seek-mail-inbox.png" width="210" alt="Seek 邮箱收件箱" />
</td>
<td valign="top">

- **隔离式 Seek 邮箱 (`seek.li`)**：网络会话与主站完全隔离，未登录社区亦可独立使用，支持页内 API Key 闭环管理、多别名收信与批量多选操作（存档 / 删除 / 本地自定义标签 / 标为已读）。
- **OTP 验证码守望与账单入库**：自动提取中英文验证码，支持后台 **OTP 验证码守望监听**并在通知栏一键复制；自动识别 VPS 开通、续费与域名账单邮件，一键导入资产账本。
- **零追踪隐私阅读器**：邮件正文经白名单 HTML 消毒并适配移动端排版，严格禁用 JavaScript、默认拦截远程追踪图片，展示 `SPF · DKIM · DMARC` 验证状态并支持附件导出。

</td>
</tr>
</table>

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/15-pulse-radar-alerts.png" width="210" alt="脉搏雷达监控" />
</td>
<td valign="top">

- **Telegram Bot 独立通知中心与主力 VPS 7×24 云端监控守护**：提供**功能栏与设置双入口**，内置三步式引导接入——支持 `getMe` 机器人校验、`t.me/<bot>?start=anode` 一键唤起、`getUpdates` 自动发现私聊 / 群组 / 频道与超级群话题 `Thread ID`（免手查 Chat ID）、自定义 Bot API 反代地址及 **14 类通知模板实时测试推送**；支持一键预设、按组全选与逐项开关订阅**全站 14 类通知**（帖子回复、`@提及`、社区私信、关键词雷达命中、关注帖追更、探针掉线/恢复、流量预警、VPS 账本与域名 RDAP / TLS 证书临期提醒、VPS 补货有货、LET 海外促销、社区新活动、Seek 邮箱验证码（默认关闭按需开启）与 SSH 测机完成）；支持在主力 VPS 一键部署独立零依赖 Python 3 守护进程（`~/.anode/tg_monitor/anode_tg_monitord.py`，兼容直连 SSH 与哪吒 v1 / Komari 探针终端免密部署及双模回退），实现 **8 模块 / 12 类全站通知 7×24 云端闭环**、三档轮询频率、`/status` 交互自检（`409` 冲突自动退避）、登录态 Cookie / 安全验证模块级精准熔断、双端防重水位静默回填、**共享按需后台云端失联探活通知**与失联本机自动兜底；网络通道无 Cookie、禁重定向并启用 DNS SSRF 防护，`Bot Token`、自定义反代地址及云端凭据均经 `AES-256-GCM` 加密落盘，排除明文 v1 备份并纳入 v2 口令加密完整备份。
- **脉搏雷达与多通道告警转发**：支持按版块配置关键词 / 正则表达式与排除词规则、任意帖子一键追更、可调前后台轮询与免打扰时段；除 Telegram Bot 外，亦可按需联动 **Bark / Webhook** 外部告警转发，并提供**外部推送最近投递脱敏诊断状态卡**直观展示各通道投递健康与脱敏错误原因。
- **VPS 补货监控与云端 7×24 秒级托管（Beta / 实验性）**：自动识别 WHMCS / SolusVM / HostBill / VirtFusion / Shopify / WooCommerce 商品链接，本机 `StockPageAnalyzer` 与云端 Python 守护 `v4` 采用**双端对齐的可见 DOM 解析与反误报引擎**（隔离隐藏节点/关联推荐与否定词、WHMCS 会话 Cookie 追踪、GBK 编码与千分位价格/余量提取），支持手机本机后台 `缺货 → 有货` 波次去重巡检，并支持通过内置主机保险库（兼容**直连 SSH 与哪吒 v1 / Komari 探针终端免密一键部署托管**）在自有 VPS 上**一键部署零依赖 Python 3 `v4` 守护进程**（`systemd` / `cron` 双栈保活与 `Linger` 校验、并发巡检、**零公网入站端口**）实现云端 7×24 秒级托管；内置 `30s` 秒级随机抖动与 `429/403` 指数退避防封，支持本地回环 `127.0.0.1:8191` 一键 Docker 部署 **FlareSolverr** 解盾、并发串行保护与借道实测；支持为灵车小鸡配置 Android Keystore 加密隔离的独立推送凭据（Telegram / Bark / Webhook 云端直推与退避重试，事务化部署与热迁移），并联动探针状态与心跳检测，托管机失联时自动切换本机 `WorkManager` 兜底巡检，点击提醒直跳下单或一键录入资产账本。*注：当前补货监控与云端托管仍处于 Beta 实验性阶段，受各商家页面模板差异与 Cloudflare / Turnstile 反爬升级影响，可能出现误判、漏报或解盾超时，建议先使用「测试检测」核验并为关键商品配置自定义关键词，请勿作为唯一抢购依据。*
- **社区活动与 drand 公平抽奖**：聚合社区抽奖与福利活动（二级状态筛选与可选新活动通知），内置 **drand 链上随机信标开奖与验奖工具**，支持一键生成抽奖链接与核验中奖结果。
- **海外情报聚合**：接入 LowEndTalk 实时促销监控（高可用节点配合 RSS 条件轮询与防限流熔断架构，支持实时促销同步与历史情报覆盖），内置可配置质量去噪过滤（屏蔽低质推广与非 VPS 帖）、后台新促销通知与一键中文搬运发帖。

</td>
</tr>
</table>

### 账号生态、桌面小组件与个性设置

<table>
<tr>
<td width="230" align="center" valign="top">
  <img src="docs/screenshots/10-pulse-hub.png" width="210" alt="个人中心" />
</td>
<td valign="top">

- **多账号与社区工具**：支持**多账号加密分槽隔离切换**（切换不注销他端会话）；个人中心集成一行紧凑签到条（固定 +5 / 手气随机）与每日手气榜、**鸡腿账簿（含升级预测）与星尘流水**、**邀请码购买管理与小黑屋裁决公示**，以及回复 / `@我` / 实时私信三栏收件箱（私信支持相册与文件传图、隐私马赛克打码、NodeImage 云端相册复用、图片外链插入、草稿缩略图预览与气泡大图缩放）。
- **桌面小组件与快捷入口**：内置两款 **Jetpack Glance 桌面小组件**（`每日签到与雷达脉冲`、`服务器状态与续费`）与 3 个 **App Shortcuts** 长按快捷方式（`一键签到`、`轻量 SSH`、`复制验证码`）。
- **克制的外观与排版定制**：提供浅色、深色与纯黑 AMOLED 外观（可选 Android 12+ Material You 壁纸动态取色），支持首页帖子卡片字号与卡片尺寸双轴独立调节（`60%–130%`）及平板 / 折叠屏双栏布局。
- **内容过滤与双模式加密备份**：支持版块静音与关键词 / 正则内容屏蔽；支持 **v1 明文 JSON** 核心备份，以及 **v2 口令加密 `.anodebackup`** 全量备份（`PBKDF2-HMAC-SHA256` + `AES-256-GCM` + 事务日志原子回滚，支持合并 / 覆盖导入）。

</td>
</tr>
</table>

<details>
<summary>查看更多界面截图（深色首页 · 全站搜索 · 卖家信誉卡 · 收件箱）</summary>
<br />
<p align="center">
  <img src="docs/screenshots/02-explore-obsidian-dark.png" width="23%" alt="深色首页" />
  &nbsp;
  <img src="docs/screenshots/05-unified-search.png" width="23%" alt="全站统一搜索" />
  &nbsp;
  <img src="docs/screenshots/26-seller-trust-card.png" width="23%" alt="卖家信誉卡" />
  &nbsp;
  <img src="docs/screenshots/12-inbox-notifications.png" width="23%" alt="聚合收件箱" />
</p>
</details>

---

## 本地构建与开发

- **技术栈与架构**：纯 Kotlin + Jetpack Compose（Material 3 Expressive），采用 `ui → domain ← data` 单向分层架构与构造器依赖注入；核心组件涵盖 Navigation Compose、OkHttp、Jsoup、Coil 3、Room、DataStore、WorkManager、Jetpack Glance 与 JSch（SSH / SFTP）。更多设计规范与协议细节请参阅 [`docs/design-spec.md`](docs/design-spec.md) 与 [`docs/nodeseek-protocol.md`](docs/nodeseek-protocol.md)。
- **环境要求**：JDK 17、Android SDK Platform 37.1（在根目录配置 `local.properties` 或 `ANDROID_HOME`）。

```bash
# 构建 Debug / Release APK（Release 支持根目录 key.properties 或 CI 环境变量签名）
./gradlew assembleDebug
./gradlew assembleRelease

# 运行单元测试与 Lint 检查
./gradlew testDebugUnitTest
./gradlew lintDebug
```

产物输出至 `app/build/outputs/apk/debug/` 与 `app/build/outputs/apk/release/`。

---

## 隐私安全与免责声明

- **非官方开源客户端**：Anode 为面向 NodeSeek 社区的第三方开源 Android 客户端，与 NodeSeek 官方无从属或背书关系，基于 [MIT License](LICENSE) 开源。
- **本地加密、会话隔离与自有 VPS 托管边界**：已禁用 Android 系统云备份（`allowBackup="false"`）；论坛会话 Cookie、雷达规则与卖家备注均保存在本机沙盒，SSH 凭据、探针 Token、Telegram Bot Token / 自定义反代地址、VPS 托管独立推送凭据及各类 API Key 均优先经 **Android Keystore `AES-256-GCM`** 加密保存（不支持 Keystore 的环境将降级为本地无备份软件加密并明确提示），绝不上传第三方中转服务器；外站邮箱、图床、情报、测机与外部告警转发均执行严格无 Cookie 隔离（外部告警转发同时禁用重定向并启用 DNS SSRF 防护）与本机 IP 脱敏，敏感凭据排除于明文 v1 备份之外；启用 VPS 云端托管补货监控（`~/.anode/restock/`）或主力 VPS Telegram 云端监控守护（`~/.anode/tg_monitor/`）时，仅在用户明示确认后通过内置直连 SSH 或哪吒 v1 / Komari 探针终端向自有 VPS 写入 `0700` / `0600` 权限配置文件（双守护严格隔离、零公网入站端口、Telegram 云端监控对 NodeSeek 严格不调用解盾工具且遇验证自动熔断模块，补货守护 FlareSolverr 仅绑定 `127.0.0.1:8191` 回环并支持灵车小鸡独立推送凭据隔离，解绑或热迁移时自动停止守护进程并彻底清除远端配置）。
- **口令加密备份**：使用「加密完整备份 (v2)」时，敏感凭据仅存于用户自设口令派生的 `AES-256-GCM` 密文包内，导入后立即由目标设备重新加密落盘。
- **合规验证**：登录、两步验证（2FA）及站点安全校验均在内置官方 WebView 中由用户手动完成，不以任何自动化脚本规避站点校验。
