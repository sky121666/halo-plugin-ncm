# 网抑云 · Halo 插件

网抑云给 Halo 站点增加一个基于 Folia Web 的独立音乐页。在 `/music` 可以搜索和播放网易云音乐、浏览公开歌单、查看动态歌词。站长还可以在博客里启用小播放器，在文章中插入歌曲、专辑和歌单卡片。

**适用 Halo 2.27.0 及以上** · [下载正式版](https://github.com/sky121666/halo-plugin-ncm/releases) · [站点管理](docs/站点管理.md) · [问题反馈](https://github.com/sky121666/halo-plugin-ncm/issues)

![独立音乐页的 Folia 动态歌词和播放控制](docs/screenshots/music-lyrics.webp)

## 安装与快速开始

1. 从 GitHub Releases 选择正式版本，下载该版本附带的 `plugin-ncm-<版本号>.jar`。[正式版下载](https://github.com/sky121666/halo-plugin-ncm/releases)
2. 打开 Halo 控制台「插件 → 安装」，本地上传 JAR，启用「网抑云」。[Halo 插件安装说明](https://docs.halo.run/guide/use/plugins#本地上传安装)
3. 访问站点的 `/music`，搜索一首歌并试听。音乐页默认开启，插件会自动建立网易云游客会话。

要使用个人曲库，先登录 Halo，在音乐页或「个人中心 → 网抑云」绑定自己的网易云账号。支持 App 扫码、短信验证码和手机号密码登录。打开 `/music/library` 可查看歌单、喜欢的歌、收藏和播放记录。解绑也在个人中心完成。

**从旧版升级**　先备份 Halo 数据和插件加密密钥。归属明确且仍有效的旧站长绑定会迁回原 Halo 账号，已有的个人绑定和解绑记录优先。迁移完成后会清除旧站长凭据，可在个人中心核对结果。[升级与回退](docs/构建与发布.md#升级与回退)

## 播放与上传流量

- **播放歌曲**　Halo 向网易云查询播放地址，浏览器拿到地址后直接从网易云加载音频。搜索、歌单和歌词等请求仍会经过 Halo。
- **上传文件**　音乐页没有歌曲上传入口。插件已停用经 Halo 中转的云盘歌曲、播客音频、网易云头像和歌单封面上传。
- **开发者接入云盘直传**　仅已绑定本人网易云账号的 Halo 超级管理员可申请直传凭证、登记上传结果或导入已有曲目。上传时由客户端把歌曲文件直接发往网易云，Halo 只处理授权和登记。

## 使用风险

- **高风险 · 账号绑定**　非官方接口接入可能触发平台限制或账号封禁。请在信任的站点绑定，遇到风控时暂停重复登录。 [网易云音乐服务条款](https://y.music.163.com/g/yida/36a81250504747a19283b29e4e9ff38c)
- **高风险 · 公开发布**　在本站或直播中公开播放音乐、展示歌词或封面前，请确认具备相应授权或适用法定例外。 [信息网络传播权保护条例](https://xzfg.moj.gov.cn/front/law/detail?LawID=167)
- **中风险 · 曲库写入**　红心、收藏和歌单增删会同步到绑定的网易云账号。
- **低风险 · 游客只读**　游客、未绑定用户以及后台精选歌单的预览和试听都使用网易云游客身份。已绑定用户在音乐页按本人权限播放。完整播放、试听和音质以网易云返回为准。

## 站点小播放器

插件提供悬浮黑胶，并开放当前标签页的播放接口。主题可自行决定是否使用该接口。主题播放器默认关闭。

1. 在「工具 → 网抑云 → 精选歌单」添加一张网易云公开歌单，试听后发布。
2. 保持「音乐页」开启。在「插件 → 网抑云 → 主题播放器」打开「启用主题播放器」，选择歌单并保存。
3. 「显示悬浮黑胶」默认开启。关闭后，插件仍提供播放接口。保存后刷新博客即可生效。
4. 「进站自动播放」默认关闭。开启后，新标签页首次显示博客时尝试播放所选歌单。浏览器拦截时，访客可以点播放键。

<p>
  <img src="docs/screenshots/mini-player-light.webp" width="316" alt="浅色主题中的黑胶入口和展开面板">
  <img src="docs/screenshots/mini-player-dark.webp" width="316" alt="深色主题中的黑胶入口和展开面板">
</p>

黑胶入口可以拖动。点击封面、歌名或歌手可打开当前歌曲的歌词页。

| 实际导航方式 | 播放行为 |
| --- | --- |
| 整页跳转或刷新 | 恢复公开队列、曲目和进度。开启自动续播后会尝试播放，浏览器要求交互时需手动点播放。 |
| Swup 或 PJAX 仅替换博客正文 | 音频继续播放。即使正文中的播放器元素被替换，界面也会自动重新挂载。 |
| 同一标签页从博客进入 `/music` 或返回 | 主题适配 **Swup 4** 后，两处共用一个 Folia 播放引擎，可无缝续播。 |

[共享播放接口](docs/开发与接口.md#共享播放接口) · [插件黑胶的位置与配色](docs/站点小播放器接入.md#指定插件播放器的位置) · [Swup 4 导航](docs/站点小播放器接入.md#swup-4-共用-folia-引擎)

## 音乐 AI

音乐 AI 默认关闭。要用模型给歌词分词、生成歌曲配色，先启用 AI Foundation（`>=1.4.0 <2.0.0`）并配置默认语言模型。模型调用可能产生费用。

在「插件 → 网抑云 → 音乐 AI」启用后，选择使用范围和调用上限。

| 设置 | 作用 |
| --- | --- |
| 使用范围 | 选择「所有已登录账号」或「仅指定角色」。选择后者且角色留空时，无人可调用。 |
| 全站每日调用上限 | 分词和配色共用，按调用模型的批次计数。默认每天 **100 次**，北京时间零点重置。填 **`0`** 取消每日上限，每分钟限流和并发保护仍然生效。 |

## 使用与开发

- **站点管理**　在「工具 → 网抑云」管理精选歌单、查看游客状态。在「插件 → 网抑云」调整音乐页、主题播放器、音乐 AI 和网络与限流。[管理入口与排障](docs/站点管理.md)
- **配置同步**　登录用户默认同步个人偏好，超级管理员可发布站点默认。歌词、封面和歌曲缓存保存在当前浏览器。[配置同步接入](docs/配置同步快速接入.md)
- **主题与 API**　主题可用 `ncmFinder` 读取公开数据。访问本站的 `GET /apis/api.ncm.5ee.net/v1alpha1/meta/apis`，可查看每项接口的用途、权限和开放状态。[主题、文章卡片与 HTTP 接口](docs/开发与接口.md)

## 本地构建

准备 JDK 21、Node.js 24 和 pnpm 10.33.0，在仓库根目录运行以下命令。

```sh
./gradlew assemble -Pversion=0.1.1
```

Windows 使用 `gradlew.bat assemble -Pversion=0.1.1`。安装包生成在 `build/libs/plugin-ncm-0.1.1.jar`。

运行 `./gradlew check` 检查后端、管理界面和播放器。需要同时打包和检查时，运行 `./gradlew build`。[开发调试与发布](docs/构建与发布.md)

## 开源来源与许可

- 音乐页、播放器和歌词界面。 [Folia Web](https://github.com/folia-ce/folia-web/tree/095e7f84738e1a366be2dc0fec3960cbac1793dd) · [AGPL-3.0](licenses/folia-web.AGPL-3.0.txt)
- 网易云请求协议与 Java 接口移植参考。 [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/tree/v4.41.1) · [MIT](licenses/api-enhanced.MIT.txt)
- 插件运行平台、开发工具和组件。 [Halo](https://github.com/halo-dev/halo) · [GPL-3.0](https://github.com/halo-dev/halo/blob/main/LICENSE)
- 扫码绑定的二维码渲染。 [node-qrcode](https://github.com/soldair/node-qrcode/tree/v1.5.4) · [MIT](licenses/node-qrcode.MIT.txt)

插件自有后端与管理端采用 MIT，Folia Web 衍生前端采用 AGPL-3.0。第三方许可证随 JAR 分发，前端适配源码和构建说明可从音乐页「设置 → 帮助 → 开源项目」获取。 [插件许可证](LICENSE)
