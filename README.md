# 网抑云 · Halo 音乐插件

为 Halo 站点提供独立音乐页、网易云个人曲库和可选的博客播放器。访客可在 `/music` 搜歌、试听、浏览精选歌单和查看动态歌词。文章支持插入歌曲、专辑和歌单卡片。

**适用 Halo 2.27.0 及以上** · [应用市场](https://www.halo.run/store/apps/app-lsaaxitg) · [正式版下载](https://github.com/sky121666/halo-plugin-ncm/releases) · [问题反馈](https://github.com/sky121666/halo-plugin-ncm/issues)

![独立音乐页中的动态歌词与播放控件](docs/screenshots/music-lyrics.webp)

## 安装与快速开始

1. 在 Halo 控制台的应用市场搜索「网抑云」，安装并启用。手动安装可下载正式版 JAR，在「插件 → 安装」中本地上传。
2. 打开站点的 `/music`，搜索一首歌并试听。音乐页默认开启，插件会自动建立游客会话。
3. 如需个人曲库，登录 Halo，在音乐页或「个人中心 → 网抑云」绑定自己的网易云账号，再打开 `/music/library`。支持扫码、短信验证码和手机号密码登录。

从旧版升级前，请备份 Halo 数据和插件加密密钥。[升级与回退](docs/构建与发布.md#升级与回退)

## 主题播放器

保持音乐页开启，在「插件 → 网抑云 → 主题播放器」启用播放器。要为游客播放音乐，在「工具 → 网抑云 → 精选歌单」发布任意作者的公开歌单，再将它选为「游客默认歌单」。已绑定网易云的用户优先听本人上次播放的个人歌单，首次优先选择「我喜欢的音乐」。

| 设置 | 默认 | 作用 |
| --- | --- | --- |
| 启用主题播放器 | 关 | 为博客页面加载播放器和共享播放接口。 |
| 显示悬浮黑胶 | 开 | 显示可拖动的黑胶入口。关闭后，主题和其他插件仍可控制播放。 |
| 进站自动播放 | 关 | 首次进站按身份尝试播放。同站已有页面在播时保持安静。浏览器要求交互时，点播放键即可。 |
| 跨页自动续播 | 开 | 刷新或整页跳转时仅续播本标签页刚才在听的音乐。手动暂停后保持暂停。 |

### 前台 JavaScript API

网抑云在启用播放器的主题页面公开 `window.NcmThemePlayer`。主题和第三方插件的前端脚本可以在同一页面读取状态、控制当前标签页的播放。

| 用途 | 公开方法 |
| --- | --- |
| 读取与订阅状态 | `getSnapshot()`、`subscribe(listener)` |
| 准备与控制播放 | `prepare()`、`play()`、`toggle()`、`step(-1)`、`step(1)`、`seek(seconds)` |
| 读取队列与选曲 | `getQueue()`、`playAt(index)` |
| 音量、循环与红心 | `setVolume(value)`、`setLoopMode(mode)`、`setLiked(boolean)` |

自 `0.1.1` 起提供上表接口。兼容旧版插件时，可按方法名检测支持情况。[接口说明与接入示例](docs/开发与接口.md#共享播放接口)

<p>
  <img src="docs/screenshots/mini-player-light.webp" width="316" alt="浅色主题下的悬浮黑胶与播放面板">
  <img src="docs/screenshots/mini-player-dark.webp" width="316" alt="深色主题下的悬浮黑胶与播放面板">
</p>

## 账号与流量

- **播放权限**　游客可试听，已绑定用户按本人网易云账号权限播放。完整播放、音质和试听时长以网易云返回为准。红心、收藏和歌单编辑会同步到本人账号。
- **音频流量**　Halo 查询播放地址，访客浏览器直接从网易云加载音频。搜索、歌单和歌词请求经过 Halo。
- **文件上传**　音乐页不提供歌曲上传入口，经 Halo 中转的上传接口已停用。云盘直传接口仅供已绑定本人网易云账号的 Halo 超级管理员使用，歌曲由客户端直接上传至网易云。
- **账号与版权**　非官方接入可能触发平台风控或封禁，请仅在信任的站点绑定账号。公开播放音乐、展示歌词或封面前，请确认具备相应授权或适用法定例外。[网易云音乐服务条款](https://y.music.163.com/g/yida/36a81250504747a19283b29e4e9ff38c) · [信息网络传播权保护条例](https://xzfg.moj.gov.cn/front/law/detail?LawID=167)

## 文档与开发

| 我想做什么 | 参考文档 |
| --- | --- |
| 管理精选歌单、游客身份、网络与限流 | [站点管理与排障](docs/站点管理.md) |
| 启用默认关闭的音乐 AI，设置歌词分词与配色的模型额度 | [音乐 AI](docs/站点管理.md#音乐-ai)（需 AI Foundation。每日上限默认 100 次，填 `0` 表示不限） |
| 调整黑胶位置，接入 Swup 4 跨页播放 | [站点小播放器接入](docs/站点小播放器接入.md) |
| 在主题中读取公开数据，使用文章卡片或 HTTP API | [开发与接口](docs/开发与接口.md) |
| 接入个人偏好与站点默认配置 | [配置同步](docs/配置同步快速接入.md) |
| 从源码构建、测试或升级 | [构建与发布](docs/构建与发布.md) |

本地构建使用 JDK 21、Node.js 24 和 pnpm 10.33.0。在仓库根目录运行 `./gradlew build`（Windows 使用 `gradlew.bat build`），安装包生成在 `build/libs/`。

## 开源许可

插件自有后端和管理端采用 MIT，基于 Folia Web 的音乐前端采用 AGPL-3.0。对应版本的前端适配源码可在音乐页「设置 → 帮助 → 开源项目」获取。[插件许可证](LICENSE) · [第三方许可证](licenses)

上游项目分别提供音乐前端、网易云请求协议参考和扫码登录的二维码渲染。[Folia Web](https://github.com/folia-ce/folia-web/tree/095e7f84738e1a366be2dc0fec3960cbac1793dd) · [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/tree/v4.41.1) · [node-qrcode](https://github.com/soldair/node-qrcode)
