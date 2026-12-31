# 🎵 网抑云 · Halo 多音源音乐插件

![Halo](https://img.shields.io/badge/Halo-%E2%89%A5%202.28.1-111827?style=flat-square)
![Version](https://img.shields.io/badge/Release-v1.0.13-2563EB?style=flat-square)
![Sources](https://img.shields.io/badge/%E5%8E%9F%E7%94%9F%E9%9F%B3%E6%BA%90-5%20%E5%A4%A7%E5%B9%B3%E5%8F%B0-0EA5E9?style=flat-square)
![Package](https://img.shields.io/badge/%E5%AE%89%E8%A3%85%E5%8C%85-~11%20MB-16A34A?style=flat-square)
![License](https://img.shields.io/badge/License-MIT%20%2B%20AGPL--3.0-475569?style=flat-square)

> **后端优先 · 能力自描述 · Swup 无刷新续播** — 单 JAR 一体交付独立音乐页 `/music`、多源精选歌单、文章音乐卡片与主题悬浮播放器。

[Halo 官方应用市场](https://www.halo.run/store/apps/app-lsaaxitg) · [正式版下载](https://github.com/sky121666/halo-plugin-ncm/releases) · [GitHub Issues](https://github.com/sky121666/halo-plugin-ncm/issues) · [开发与接口文档](docs/开发与接口.md)

---

## 🎧 兼容音源与歌单能力矩阵

所有音源均为纯 `<audio>` 原生接入，凭据按用户独立加密存储，**绝不跨用户借用登录态**。

| 音源平台 | 游客浏览 / 试听 | 站点「精选歌单」 | 链接直贴解析 | 文章插歌卡片 | 个人绑定方式 | 逐字 / 歌词格式 |
| :--- | :---: | :---: | :---: | :---: | :--- | :--- |
| 🔴 **网易云音乐** (`netease`) | ✅ 支持 | ✅ 游客可播 / 默认播 | ✅ 自动识别 | ✅ 支持 | 扫码 · 短信 · 密码 · 导入 Cookie | `LRC` · `YRC` 逐字 |
| 🟢 **QQ 音乐** (`qq`) | 可浏览，部分整曲可播，片段试听需绑定 | 可展示、可设为默认，逐曲按访问者权限播放 | ✅ 自动识别 | ✅ 支持 | 微信 · 手机 QQ · QQ 音乐扫码 | `LRC` · `QRC` 逐字 |
| 🔵 **酷狗音乐** (`kugou`) | ✅ 支持 | ✅ 游客可播 / 默认播 | ✅ 自动识别 | ✅ 支持 | 酷狗 App 扫码 · 短信 | `LRC` · `KRC` 逐字 |
| 🟣 **OpenSubsonic / Navidrome** (`subsonic`) | 🛡️ 需展柜 | 🛡️ 开启 Showcase 展柜可播 | 手动选源 / ID | ✅ 支持 | 账号密码 · API Key（NAS） | `LRC` · 纯文本 |
| 🩵 **飞牛音乐 (fnOS)** (`fnmusic`) | 🔒 仅本人 | 🔒 仅本人已绑定可见 | 手动选源 / ID | 🔒 按当前查看者的绑定读取 | fnOS 账号密码（支持 FN Connect） | `Folia` · `LRC` · 纯文本 |

OpenSubsonic / Navidrome 和飞牛由 Halo 接入。站点的 `GET /music/v1/providers` 提供逐项操作 `operations`、能力分组 `capabilities`、开关 `enabled` 与当前访问权限 `effective`。

### v1.0.13 更新与升级

> **要求 Halo >=2.28.1**，兼容从 `v1.0.12` 直接平滑升级，界面功能、视觉样式与对外接口契约零变化。

- **全仓深度缺陷修复（57 项，含 10 项 P1）**　修复 `PreflightJobService` 并发映射递归更新风险、`AccountPoolService` 配额为 `0` 时的限额绕过与 `REBIND` 失配清理、`QqProvider` 主页账号串号异常被 `catch` 吞掉、`MusicFrontstageRouter` 歌单卡片空标题 NPE、`haloAuthFlows` 跨号描述符缓存守卫、`haloConfigSync` 切号状态同步、`haloFeaturedStore` 失败误锁 `loaded` 状态、`ConsoleProvidersView` 批量保存半提交，以及管理台/个人中心弹窗防重入、轮询错误退避、失败缓存毒化与小播放器监听器生命周期等 47 项 P2 稳定性问题，并补齐回归单测。
- **全仓代码精简与死代码清理（161 项）**　移除 `HierarchicalCache`、`ui/src/api/client.ts` 遗留生成包装层、`haloPrivacyScope` 死队列封装等未引用代码，合并 `MusicUcEndpoint`、`haloConfigSync` 等重复样板逻辑（111 个文件净减 474 行，2,189 项自动化测试全绿）。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.13) · [账号连接与站点管理](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.13/docs/站点管理.md) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.13/docs/Folia-Web-适配验收.md)

### v1.0.12 更新与升级

> **要求 Halo >=2.28.1**，兼容从 `v1.0.11` 直接平滑升级，界面功能与配置契约零变化。

- **QQ 音乐协议对齐（`qq-music-api v3.4.0`）**　放行 QQ 推荐偏好页满 30 天未调节时的过期状态（`code == 1`），修复久未调整偏好的 QQ 账号无法读取或保存推荐偏好的问题；统一清洗 QQ 专辑、歌手、歌单与榜单简介中的遗留 `<br>` 标签及命名/数字 HTML 实体（单遍解码防二次反转义）。
- **Folia Web 稳定性与歌词兼容（已审 `folia-major v0.8.6`）**　维持 `4bae38ec993a` AGPL-3.0 稳定隔离基线（不引入上游仅授权官方版的 `FontStroke` 权重），移植多词封面占位符按 Unicode 码点提取首字（修复含 Emoji / 扩展区汉字标题在 Navidrome / Subsonic 等页面触发 `URIError` 黑屏）及 LRC 行首整秒 `[00:01]`、双括号 `[[00:01]]` 与连续重复时间戳兼容修复；同步更新上游巡检哨兵基线（`#6`）。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.12) · [账号连接与站点管理](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.12/docs/站点管理.md) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.12/docs/Folia-Web-适配验收.md)

### v1.0.11 更新与升级

> **要求 Halo >=2.28.1**，兼容从 `v1.0.10` 直接平滑升级，界面功能与配置契约零变化。

- **依赖与工程深度瘦身**　UI 直接依赖精简至 20 项（`-44.4%`），移除 `102` 个冗余 OpenAPI 生成文件、整包图标库与重复 ESLint/Prettier 依赖，改用轻量强类型客户端、22 个内联 RemixIcon SVG 组件与 `oxlint` 单一静态检查；后端移除 `lombok`、`node-gradle` 插件与 `archunit-junit5` 依赖，核心架构边界测试改为零依赖 JDK 21 字节码常量池扫描（整包体积进一步缩减至 **9.6 MB**）。
- **主题 Finder 封面签发与接口加固**　修复 `musicFinder` 的 `featuredPlaylists()`、`track*`、`playlist*` 与 `searchTracks` 漏签同源封面票据的问题，使 NAS Showcase 等代理封面音源在 Halo 主题模板中可直接渲染封面；为 `/apis/api.music.5ee.net/v1alpha1/{branding,providers,config-defaults}` 补齐按 IP 公开限流；补齐前端 API 客户端必填路径参数校验与资料库 `/doc` 删除路由契约断言。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.11) · [账号连接与站点管理](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.11/docs/站点管理.md) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.11/docs/Folia-Web-适配验收.md)

### v1.0.10 更新与升级

> **要求 Halo >=2.28.1**（Halo `v2.28.1` [`#10974`](https://github.com/halo-dev/halo/pull/10974) 修复了 Halo 2.28.0 打开预览弹窗导致 Vue NodeView 内容丢失的问题，本插件文章音乐卡片 `ExtensionMusicCard` 受此影响）。Halo 2.27 请继续使用 [v1.0.6](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.6)。升级前请备份数据库，多实例站点请统一升级。升级后刷新个人中心、管理台和音乐页。

- **后端安全、权限与稳定性**　重构 `SafeNetworkGuard` 为零阻塞 IP 字面量解析并拦截十六进制/八进制/单整数/缩略等混淆 IP 与畸形地址；为历史卡片与歌词兼容路由补齐公开限流；对齐站点默认配置接口与 `role-templates.yaml` 的可委派 RBAC 权限；缓存 SPA 模板以消除请求期阻塞 IO，补齐预检任务停机清理与原子去重；适配 Halo 2.28.1 深色主题独立 Logo（`site.darkLogo`）。
- **Halo 2.28 管理台与个人中心深度对齐**　Console / UC 全部样式 100% 归入 `@layer halo-plugins.plugin-ncm` 并清理硬编码色值；迁移至 Halo 2.28 `VPageShell`、`VPopover` 与 Reka UI 弹层协调机制，移除遗留 `vClosePopper`；修复同页切换 Tab 丢失未保存改动的问题，补齐精选预检防重入轮询与取消控制。
- **前台播放器、文章卡片与 Folia 适配**　统一新旧文章卡片选择器与样式以消除布局抖动（CLS）；移除小播放器对旧版 Safari 不兼容的 `AbortSignal.timeout` 调用并恢复状态/错误提示条可见性；优化 MutationObserver 监听过滤；修复 Folia 跨标签动态登录态同步与 `bfcache` 恢复后的 `BroadcastChannel` 重连。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.10) · [账号连接与站点管理](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.10/docs/站点管理.md) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.10/docs/Folia-Web-适配验收.md)

### v1.0.9 更新与升级

> **要求 Halo >=2.28.1**（Halo `v2.28.1` [`#10974`](https://github.com/halo-dev/halo/pull/10974) 修复了 Halo 2.28.0 打开预览弹窗导致 Vue NodeView 内容丢失的问题，本插件文章音乐卡片 `ExtensionMusicCard` 受此影响）。Halo 2.27 请继续使用 [v1.0.6](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.6)。升级前请备份数据库，多实例站点请统一升级。升级后刷新个人中心和音乐页。

- **更新网易云 Cookie**　在个人中心的网易云音乐卡片中选择「账号操作」→「更新 Cookie」，无需先解绑。只接受当前账号的新凭据，验证失败保留原绑定。
- **账号验证**　恢复中、已解绑和访问受限时会分别提示对应状态。跳过验证或暂时无法读取资料时，不再显示「登录有效」。
- **失效重连**　优先选中上次的登录方式，减少重复扫码。手机端增大输入字号和按钮触控区域。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.9) · [账号连接与站点管理](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.9/docs/站点管理.md) · [账号失效通知与巡检](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.9/docs/站点管理.md#账号失效通知与巡检)

### v1.0.8 更新与升级

> **本版本要求 Halo >=2.28.1。** 升级前请备份 Halo 数据库，升级后刷新已打开的音乐页和文章页。

- **网易云 Cookie 登录**　个人中心 `/uc/music` 与音乐页 `/music` 新增网易云单行 Cookie（`MUSIC_U` / 可选 `__csrf`）手动导入，作为扫码 `429` 限流备选；验证通过后再加密保存，失败保留原绑定，并修复扫码同意态切换隔离。
- **多音源失效检测与 Halo 原生通知**　全 5 大音源（网易云、QQ 音乐、酷狗、飞牛、OpenSubsonic）接入 Halo 原生通知事件 `plugin-ncm-binding-expired`（支持站内消息 / 邮件等通道与个人通知配置），新增绑定登录方式与上次验活时间展示；管理员可在「运行状态」发送测试通知或在音源抽屉对单条绑定「立即验活」；后台定时巡检默认关闭，避免 VPS 固定 IP 触发上游 `429` 风控。
- **Halo 2.28 界面与明暗色细节**　全量对齐 Halo 2.28 明暗与主题色语义令牌，收敛状态页、账号卡片、抽屉列表与弹窗的文字噪点，复用 Halo 原生 `<VTag>`、`<InfoTip>` 与 SPA 路由跳转。
- **开发模式组件索引修复**　修复开发热载下 `META-INF/plugin-components.idx` 未同步导致的 Halo 通知组件发现问题。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.8) · [账号失效通知与巡检](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.8/docs/站点管理.md#账号失效通知与巡检) · [流量统计](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.8/docs/站点管理.md#转发流量) · [同步与恢复](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.8/docs/配置同步快速接入.md) · [歌单与播放排障](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.8/docs/站点管理.md#歌单加载与播放排障)

### v1.0.7 更新与升级

> **本版本要求 Halo >=2.28.1。** Halo 2.28.0 存在宿主编辑器节点清空回归，请先升级 Halo 再安装本插件。升级前请备份 Halo 数据库，升级后刷新已打开的音乐页和文章页。

- **Halo 2.28.1 适配**　后台、个人中心、编辑器扩展全面切换 Halo 2.28 组件、设计令牌和 FormKit 2.10，适配深色模式、受控弹窗、表单间距与悬停说明气泡。
- **OpenAPI 客户端**　按 Halo 2.28.1 实际 OpenAPI 文档重新生成管理端客户端，补齐品牌接口和多语言参数，并修复音源列表请求的取消信号传递。
- **兼容性门禁**　最低版本提升至 Halo 2.28.1，保留 Halo 2.27 站点使用 v1.0.6 的升级路径。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.7) · [流量统计](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.7/docs/站点管理.md#转发流量) · [同步与恢复](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.7/docs/配置同步快速接入.md) · [歌单与播放排障](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.7/docs/站点管理.md#歌单加载与播放排障) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.7/docs/Folia-Web-适配验收.md)

### v1.0.6 更新与升级

> **升级前请备份 Halo 数据库，升级后刷新已打开的音乐页和文章页。** 从 v1.0.3 或更早版本升级时，请先阅读[个人资料库升级与回退说明](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.6/docs/构建与发布.md#个人资料库升级与回退)。多实例站点请统一升级，避免新旧版本同时写入。

- **多音源与协议**　对齐网易云 XEAPI 设备密钥缓存与扫码/歌单风控分类、QQ 音乐公开歌单补读/防丢曲/音质退避、酷狗多字段错误码/多账号识别与歌单写校验、OpenSubsonic 歌词偏移/原始音流与认证提示、飞牛无总页数续读与非法 ID 400 归类，并将网易云上游哨兵切换至 `MFC-Creations/NeteaseCloudMusicApi`。
- **播放、歌词与前台**　同步上游音频启动/并发防重入、在线歌词匹配默认优先可用音源并隔离切换竞态、移动触控速记簿长按呼出、按键取消延迟提示框，修复 `/music` 英文界面精选标签与 SSR 重复描述。
- **编辑器、卡片与后台**　修复富文本编辑器关键词搜索无候选、防抖切歌误插、取消/撤销表单错位与 NAS 服务器列表串写，保存的歌单/专辑卡片可正确还原；精选歌单快速添加清空旧预览并隔离曲目串显；新格式文章卡片同步暗色主题并在禁用音乐页时安全降级。
- **安全与媒体代理**　音频与可撤销封面在长流和代理期间实时复核 Halo 用户禁用状态与最新角色权限并补齐超时/空信号保护，修复大小写 `Range` / `Content-Range` 单位兼容问题。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.6) · [流量统计](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.6/docs/站点管理.md#转发流量) · [同步与恢复](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.6/docs/配置同步快速接入.md) · [歌单与播放排障](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.6/docs/站点管理.md#歌单加载与播放排障) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.6/docs/Folia-Web-适配验收.md)

### 📀 歌单可用范围速览

| 歌单场景 | 可用音源 | 核心能力 |
| :--- | :--- | :--- |
| **⭐ 站点精选歌单**（游客可浏览） | **网易云 · QQ 音乐 · 酷狗音乐** + 开启只读 Showcase 的 **Navidrome / OpenSubsonic** | 分享链接解析、排序、默认歌单和游客可播率预检。整曲或试听取决于该访问者获得的播放权限。 |
| **📂 我的歌单**（个人跨源聚合） | **以上全部 5 个在线音源混编** | 跨平台建单/收藏/速记簿/`#` 标签/歌曲笔记、Halo 个人资料库云端同步、游客本地暂存一键导入 |
| **💾 本地音乐**（本机目录） | 浏览器本地音频文件夹 | 设备本地隔离读取与播放，不上传服务器 |

---

## ✨ 四大核心体验

| 模块 | 入口 | 关键亮点 |
| :--- | :--- | :--- |
| **🎼 独立音乐页** | `/music` | 顶栏多已登录音源直切胶囊 · 3D 精选歌单 · 后台自定义品牌标题/图标（SSR Favicon）与默认首屏 · 手机端纯图标极简栏与横向触控滑动 · 三层隐私隔离（`owner::` / `prov::` / 本机）与跨标签页独占音频锁 |
| **🫧 主题小播放器 & 卡片** | 全站页面 / 文章 | 独立 MIT Shadow DOM 液态玻璃悬浮条 · Swup 无刷新换页续播 · 跟随站点明暗色 · 新版多源 `data-music-card` 与旧版 `data-ncm-card` 双兼容 |
| **👤 个人中心** | `/uc/music` | 浏览器本地同源渲染二维码（零外链泄露）· 多方式绑定与非等价通道显式切换 · 昵称/同源代理头像自动自愈 · 防误删解绑与设备标识重置 |
| **🛠️ 后台工作台** | `/console/tools/music` | 低噪点音源矩阵与名额配额 · 账号池审计/强退/黑名单 · NAS 不可变地址与 SPKI 公钥双指纹轮换 · Showcase 只读展柜 · AI 配色与歌词分段增强（可选 `ai-foundation`） |

---

## 🏗️ 架构与安全隔离

```text
┌───────────────────────────────────────────────────────────────────────────┐
│  访问入口层                                                               │
│  /music 独立页(AGPL)  ·  悬浮小播放器(MIT)  ·  文章卡片  ·  Console / UC  │
└────────────────────────────────────┬──────────────────────────────────────┘
                                     ▼
┌───────────────────────────────────────────────────────────────────────────┐
│  统一后端内核 (Halo 2.28 · Java 21 · MIT)                                 │
│  • 统一契约: /music/v1/**  |  api / uc / console.api.music.5ee.net        │
│  • 安全防线: SecretBox (AES-256-GCM + HKDF 密钥环) · 同源短票据媒体代理   │
│  • 合规隔离: 游客匿名零借号 · SSRF 禁私网/元数据 · 单 Range 音频 · 限流   │
└────────────────────────────────────┬──────────────────────────────────────┘
                                     ▼
┌───────────────────────────────────────────────────────────────────────────┐
│  5 原生音源适配器 & 持久化                                                │
│  网易云 · QQ(MQTT 5.0) · 酷狗 · OpenSubsonic/Navidrome · 飞牛(fnOS)       │
│  Halo Extension v1 隔离代际 · 个人资料库云同步 · 可选 ai-foundation 增强   │
└───────────────────────────────────────────────────────────────────────────┘
```

---

## ⚠️ v1.0.0 破坏性更新（从 v0.1.x 升级必读）

> **升级前请先备份 Halo 数据库与插件加密密钥。** `v1.0.0` 采用全新配置与对象代际（`plugin-ncm-v1-settings` / `generation: v1`），**绝不覆盖或删除旧版数据**，也不做自动迁移。

| 变更项 | v0.1.x 旧版 | v1.0.0 正式版 | 升级动作 |
| :--- | :--- | :--- | :--- |
| **设置与账号绑定** | 旧设置 / 单网易云绑定 | 独立 `v1` 代际，不自动迁移 | 升级后在「设置」「工具 → 网抑云」「个人中心」重配并重绑 |
| **加密密钥变量** | `NCM_SECRET_KEY` | `MUSIC_SECRET_KEYRING` / `MUSIC_SECRET_KEY` / `MUSIC_SECRET_FILE` | 如自定义过环境变量请切换新变量名 |
| **API 与写校验头** | 旧网易云 API（`v0.1.1` 注册表共 459 项）· `X-NCM-Request` | 统一 `/music/v1/**` & `v1alpha1` · `X-Music-Request: 1` | 自定义调用方按新 OpenAPI 契约适配 |
| **主题 Finder / RBAC** | `ncmFinder` · 旧角色模板 | `musicFinder` · `plugin-music-v1-role-*` | 自定义主题改用 `musicFinder`；非超管按需重授角色 |
| **默认权限策略** | 较宽松 | 绑号 / AI / 云同步默认 `ADMIN_ONLY`；悬浮播放器默认关闭 | 升级后按站点需求在「设置」中开启 |
| **运行环境** | Halo 2.22+ | **Halo >= 2.28.1**（Halo `v2.28.1` `#10974` 修复 2.28.0 编辑器 Vue NodeView 预览弹窗内容丢失问题；Halo 2.27 站点请安装 v1.0.6；JDK 21）；AI 需可选 `ai-foundation >=1.4.0 & <2.0.0` | 升级前确认 Halo 版本达标 |

**✅ 向下兼容保留**：历史文章 `<div data-ncm-card>` 继续只读渲染；旧链接 `/music/{song|playlist|album}/{id}` 自动 `301` 跳转；兼容主题侧 `window.NcmThemePlayer` 旧控制接口。

---

## ⚡ 主题快速接入（无需单独打包 Folia）

主题菜单使用 `/music`，绑定音源使用 `/uc/music`，资料库使用 `/music/library`。自绘控件、歌词胶囊与文章换页见[主题接入示例](docs/站点小播放器接入.md)。与未发布开发版联调时可[从 JAR 隔离验证](docs/构建与发布.md#主题隔离联调)。

| 能力 | 接入方式 |
| :--- | :--- |
| **Thymeleaf Finder** | `${musicFinder.featuredPlaylists()}`（只读、6s 超时优雅降级） |
| **全站悬浮播放器** | 开启「独立音乐页」和「主题播放器」后通过 `window.MusicPlayer.playPlaylist(ref, startIndex)` / `playTrack(ref)` / `toggle()` / `getState()` 控制 |
| **前台统一 API** | `GET /music/v1/providers` · `featured` · `explore/{p}` · `search/{p}` · `catalog/{ref}` · `play/{ref}` · `lyrics/{ref}` |

---

## 📦 本地构建与许可隔离

环境要求：**JDK 21** · **Node.js >= 24** · **pnpm 10.33.0**

```bash
# 全量测试、资源瘦身与单 JAR 打包（产出 build/libs/plugin-ncm-<version>.jar，约 11 MB）
./gradlew check jar :ui:check --console=plain
```

- **MIT**：Java 后端（含 5 大音源实现）、Console / UC / 编辑器 Vue UI、`mini-player` 与 `card.js`（见 [LICENSE](LICENSE) 与 [licenses/](licenses/)）。
- **AGPL-3.0**　`/music` 独立页基于固定提交的 `chthollyphile/folia-major`。插件内置的 `/plugins/plugin-ncm/assets/static/folia/source/halo-folia-source.tar.gz` 包含适配器、补丁、构建脚本和上游源码的 SHA-256。GitHub Release 另提供含上游源码的完整离线归档 `halo-folia-source-full-<tag>.tar.gz`。

## 📚 进阶文档

[开发与接口](docs/开发与接口.md) · [站点管理与排障](docs/站点管理.md) · [小播放器主题接入](docs/站点小播放器接入.md) · [配置与资料库同步](docs/配置同步快速接入.md) · [构建与发版指南](docs/构建与发布.md)
