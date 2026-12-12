# 🎵 网抑云 · Halo 多音源音乐插件

![Halo](https://img.shields.io/badge/Halo-%E2%89%A5%202.27.0-111827?style=flat-square)
![Version](https://img.shields.io/badge/Release-v1.0.4-2563EB?style=flat-square)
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
| 🔴 **网易云音乐** (`netease`) | ✅ 支持 | ✅ 游客可播 / 默认播 | ✅ 自动识别 | ✅ 支持 | 扫码 · 短信 · 密码 | `LRC` · `YRC` 逐字 |
| 🟢 **QQ 音乐** (`qq`) | 可浏览，部分整曲可播，片段试听需绑定 | 可展示、可设为默认，逐曲按访问者权限播放 | ✅ 自动识别 | ✅ 支持 | 微信 · 手机 QQ · QQ 音乐扫码 | `LRC` · `QRC` 逐字 |
| 🔵 **酷狗音乐** (`kugou`) | ✅ 支持 | ✅ 游客可播 / 默认播 | ✅ 自动识别 | ✅ 支持 | 酷狗 App 扫码 · 短信 | `LRC` · `KRC` 逐字 |
| 🟣 **OpenSubsonic / Navidrome** (`subsonic`) | 🛡️ 需展柜 | 🛡️ 开启 Showcase 展柜可播 | 手动选源 / ID | ✅ 支持 | 账号密码 · API Key（NAS） | `LRC` · 纯文本 |
| 🩵 **飞牛音乐 (fnOS)** (`fnmusic`) | 🔒 仅本人 | 🔒 仅本人已绑定可见 | 手动选源 / ID | 🔒 按当前查看者的绑定读取 | fnOS 账号密码（支持 FN Connect） | `Folia` · `LRC` · 纯文本 |

OpenSubsonic / Navidrome 和飞牛由 Halo 接入。站点的 `GET /music/v1/providers` 提供逐项操作 `operations`、能力分组 `capabilities`、开关 `enabled` 与当前访问权限 `effective`。

### v1.0.4 更新与升级

> **升级前请备份 Halo 数据库。** 本版调整了个人资料库的存储方式。多实例站点请统一升级，避免新旧版本同时写入。建立新索引后，回退需同时恢复升级前的数据库和插件。[升级与回退说明](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.4/docs/构建与发布.md#个人资料库升级与回退)

- **站点流量**　在「工具 → 网抑云 → 音源」展开「转发流量」，查看实时速率、近 60 秒趋势及今日、本月用量。直连不计。悬停或点按音源旁的标签可查看传输方式。网易云和酷狗可单独关闭云盘播放，保留浏览和歌词。
- **播放体验**　长歌单读到目标曲目就起播，其余曲目在后台追加。暂停换页保留进度，队列区分重复曲目和同 ID 的公开、云盘歌曲。文章卡片支持键盘操作，起播失败时可重试或打开详情。
- **同步与恢复**　合并前能核对歌单、笔记和速记簿差异。修改偏好后再撤销，刷新页面也会保留最终选择。清空备份、清除偏好和回退站点默认均需确认。旧页面请刷新后再操作。
- **音源与账号**　修复网易云游客首次打开歌单偶发的 400 错误。QQ 登录失效时会先尝试续期，必要时可直接重新连接。切换音源后，迟到的响应不会覆盖当前列表。

[版本说明](https://github.com/sky121666/halo-plugin-ncm/releases/tag/v1.0.4) · [流量统计](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.4/docs/站点管理.md#转发流量) · [同步与恢复](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.4/docs/配置同步快速接入.md) · [歌单与播放排障](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.4/docs/站点管理.md#歌单加载与播放排障) · [Folia Web 适配与验收](https://github.com/sky121666/halo-plugin-ncm/blob/v1.0.4/docs/Folia-Web-适配验收.md)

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
│  统一后端内核 (Halo 2.27 · Java 21 · MIT)                                 │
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
| **运行环境** | Halo 2.22+ | **Halo >= 2.27.0**（JDK 21）；AI 需可选 `ai-foundation >=1.4.0 & <2.0.0` | 升级前确认 Halo 版本达标 |

**✅ 向下兼容保留**：历史文章 `<div data-ncm-card>` 继续只读渲染；旧链接 `/music/{song|playlist|album}/{id}` 自动 `301` 跳转；兼容主题侧 `window.NcmThemePlayer` 旧控制接口。

---

## ⚡ 主题快速接入（无需单独打包 Folia）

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
