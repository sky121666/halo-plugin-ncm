# 网抑云 · Halo 多音源音乐插件 (`plugin-ncm` v1.0.0)

为 **Halo 2.27.0+** 提供**后端优先、能力自描述、统一 OpenAPI** 的多音源音乐插件，单 JAR 一体交付：

- **5 个纯 `<audio>` 原生音源**：网易云音乐（`netease`）、OpenSubsonic / Navidrome（`subsonic`）、飞牛音乐（`fnmusic`，MIT 洁净室实现）、QQ 音乐（`qq`，`musicu.fcg` + 零依赖 JDK 21 MQTT 5.0-over-WS）、酷狗音乐（`kugou`）。
- **独立音乐页 `/music`**：基于钉死版本的 `folia-major`（Folium 2.0，AGPL-3.0）最小补丁与 `adapter/` 适配层，动态发现已启用音源与顶栏多已登录音源直切胶囊，支持后台自定义品牌标题/副标题/图标（含 SSR Favicon）、默认首屏落点与页签显示开关，自适应窄桌面紧凑收起及手机端（`< 640px`）纯图标模式 + 触控横向滚动优化；内置按 `owner::` / `prov::` / 设备本地三层隔离的缓存与离线队列、个人资料库云端同步、游客本地数据一键导入、`精选` 3D 封面页与跨标签页独占音频锁。
- **任意 Halo 主题直接复用（不依赖 Folia）**：
  - 统一前台 API：`/music/v1/**`（纳入 OpenAPI `musicApis` 分组）
  - Thymeleaf Finder：`musicFinder`（只读、6s 超时优雅降级）
  - 主题无关悬浮播放器：`window.MusicPlayer` / `window.NcmThemePlayer`（MIT Shadow DOM 液态玻璃 `<ncm-mini-player>` + 按需内嵌 `<dialog><iframe>` Swup 无刷新续播宿主，共享跨标签页独占音频锁）
  - 双格式文章插歌卡片：新版多源 `data-music-card`（`data-ref` 规范二进制无填充 Base64URL）+ 旧版 `v0.1.1` `data-ncm-card`（固定 `netease` 只读兼容）
- **可选 AI 能力**：支持可选依赖 `ai-foundation`（`>=1.4.0 & <2.0.0`），默认仅管理员可用（`ADMIN_ONLY`），内置 24h 去重缓存与 12 RPM 限流，未安装或未开启时静默降级为 HTTP 503。

[应用市场 (`app-lsaaxitg`)](https://www.halo.run/store/apps/app-lsaaxitg) · [正式版下载](https://github.com/sky121666/halo-plugin-ncm/releases) · [问题反馈](https://github.com/sky121666/halo-plugin-ncm/issues)

---

## ⚠️ v1.0.0 破坏性升级须知（从 v0.1.x 升级必读）

1. **升级前请先备份 Halo 数据库与插件加密密钥。**
2. **不做 `v0.1.1` 账号与设置自动迁移**：`v1.0.0` 使用完全隔离的配置与对象代际（`plugin-ncm-v1-settings` / `plugin-ncm-v1-configmap` / `music.5ee.net/generation: v1`），绝不覆盖或删除旧版对象。升级后请在「插件详情 → 设置」与「工具 → 网抑云」重新配置策略并重新绑定个人账号。
3. **旧文章卡片与分享链接保持只读兼容**：
   - 历史文章中的 `<div data-ncm-card data-type="song|playlist|album" data-id="数字ID">` 继续由 `/music/card/{type}/{id}`（固定 `netease`）渲染；
   - 历史分享链接 `/music/{song|playlist|album}/{numericId}` 自动 `301` 跳转至 `/music/netease/{kind}/{numericId}`；
   - 新插入的卡片统一使用 `<div data-music-card data-ref="..." data-provider="...">`。
4. **移除 970 项原始透传网关**：`v1.0.0` 采用统一产品级 SPI 与规范化 DTO，不再暴露 `/public/{name}`、`/personal/{name}` 原始透传接口。

---

## 安全与合规红线

- **绝不跨用户借用登录态**：游客浏览、搜索、精选歌单预检严格以匿名游客身份执行；不存在共享 VIP Cookie 池，不提供跨源 Unblock / 灰歌代播。
- **按源独立加密账号池**：个人凭据采用 AES-256-GCM + HKDF-SHA256 + 长度前缀 AAD 加密落库，支持密钥轮换与双边 PAT 权限交集校验。
- **受控 NAS 托管与 SSRF 防护**：`subsonic` 与 `fnmusic` 仅允许管理员注册不可变 `baseUrl`（支持双 SHA-256 SPKI pin 轮换），永久禁止回环/链路本地/云元数据/CGNAT 网段，私网访问必须显式配置 CIDR 白名单。
- **独立只读 Showcase 展柜（默认关闭）**：仅 `subsonic` 支持可选的独立只读 Showcase 账号，与个人绑定互斥、禁止任意搜索、必须显式勾选版权与带宽风险确认；停用后下一次 `Range` 请求立即返回 `403`。
- **同源短票据媒体代理**：NAS 音频与封面全部经 `/music/v1/media/{ref}?ticket=...` 代理，严格单 Range（RFC 9110 §14.4）+ 封面栅格魔数校验（拒绝 SVG XSS）。

---

## 管理入口与默认权限

| 入口 | 路径 | 职责 |
| --- | --- | --- |
| 常规设置（Halo 原生 FormKit） | 插件详情 → 设置 | 音乐页开关与品牌图标/标题/副标题、默认首屏与页签显隐、游客搜索受众（`ALL`/`AUTHENTICATED`）、悬浮播放器位置与行为、出站代理与密钥分离/可信反代/限流/缓存、可选 AI 开关与日额度、个人资料库存储策略与配额 |
| 运行状态 | 插件详情 → 运行状态 | 查看 AI 就绪与用量、已启用音源统计、Folia 站点默认配置快照与回滚、个人资料库云存储活跃人数与总占用 |
| 后台管理 | 工具 → 网抑云 (`/console/tools/music`) | 音源矩阵开关与受众策略、账号池名额与审计/强退/黑名单、NAS 服务器列表与注册/编辑/退役、Showcase 展柜、多源精选歌单分享链接解析/元信息同步/排序与纯游客可播率预检 |
| 个人中心 | 个人中心 → 网抑云 (`/uc/music`) | 扫码（浏览器本地生成二维码）/短信/密码/NAS 绑定、非等价通道显式切换、真实昵称与同源代理头像自愈、解绑（`expectedBindingId` 防误删）、设备标识重置 |

默认策略：精选卡片与公开搜索 `ALL`（可一键收紧为 `AUTHENTICATED`）；个人绑号 `ADMIN_ONLY`（默认 `effectiveMaxBindings = 1`）；个人曲库写操作策略 `INHERIT_BIND`（可收紧为 `ADMIN_ONLY` 或 `DISABLED`）；个人资料库云存储默认 `ADMIN_ONLY`（配额 `50` 歌单 / `500` 曲 / `1024 KiB`）。

---

## 主题独立接入（无需 Folia）

### 1. Thymeleaf `musicFinder`

```html
<ul>
  <li th:each="pl : ${musicFinder.featuredPlaylists()}">
    <a th:href="@{'/music/r/' + ${pl.encodedRef}}" th:text="${pl.title}"></a>
  </li>
</ul>
```

### 2. 前台 JavaScript `window.MusicPlayer`

在设置中开启「主题播放器」后，站点页面暴露 `window.MusicPlayer`：

- `playTrack(ref, meta?)` / `playQueue(items, startIndex?)` / `playPlaylist(playlistRef, startIndex?)`
- `toggle()` / `pause()` / `next()` / `prev()` / `seek(seconds)` / `setVolume(0..1)`
- `setExpanded(boolean)` / `clear()` / `getState()` / `subscribe(listener)`

### 3. 前台统一 HTTP API（`/music/v1/**`）

- `GET /music/v1/providers` — 列出音源描述符与当前访问者运行时有效能力
- `GET /music/v1/featured` — 已发布多源精选歌单
- `GET /music/v1/explore/{provider}` / `search/{provider}` / `suggest/{provider}`
- `GET /music/v1/catalog/{ref}` / `play/{ref}` / `lyrics/{ref}` / `media/{ref}` / `cards/{ref}`

---

## 本地构建与测试

环境要求：**JDK 21**、**Node.js >= 24**、**pnpm 10.33.0**。

```bash
# 完整构建与测试（含 Java 单测、ArchUnit 边界校验、Vue UI、mini-player、folia-major 适配构建、AGPL 源码归档与打包 JAR）
./gradlew check jar --console=plain

# 仅跑后端快速迭代
./gradlew test jar -PskipUi -PskipFolia

# 单独校验/生成 folia-major AGPL 源码归档
node frontstage/folia/build.mjs --check
node frontstage/folia/build.mjs --archive
```

最终单文件插件包输出至 `build/libs/plugin-ncm-<version>.jar`。

---

## 开源许可与源码隔离

- **MIT**：全部 Java 后端（含 `netease`/`subsonic`/`fnmusic`/`qq`/`kugou` 实现与 `LegacyNcmCardAdapter`）、Console/UC/编辑器 Vue UI、`mini-player` 与 `card.js`。见 [LICENSE](LICENSE)。
- **AGPL-3.0**：`/music` 独立音乐页前端，基于钉死版本的 `chthollyphile/folia-major` 构建，全部适配隔离于 `frontstage/folia/`。随插件 JAR 同路径分发轻量对应源码与构建归档：`/plugins/plugin-ncm/assets/static/folia/source/halo-folia-source.tar.gz`（含 `LICENSE.txt`、`SOURCE.txt`、`build-manifest.json`、`build.mjs`、`optimizeAssets.mjs`、`upstream.patch`、`adapter/` 与 `upstream-package-lock.json`，构建时自动拉取并按 SHA-256 校验钉死上游源码）；含上游源码压缩包的完整离线镜像 `halo-folia-source-full-<tag>.tar.gz` 随每次 GitHub Release 同步附件分发。
- 第三方 MIT 协议参考与许可证全文见 [licenses/](licenses/)。

## 相关文档

- [docs/开发与接口.md](docs/开发与接口.md) — `ResourceRef` 编码、5 音源能力矩阵、`musicFinder`、Head 注入与全部 HTTP / 扩展 API 契约
- [docs/站点管理.md](docs/站点管理.md) — 控制台各入口、6 组 FormKit 设置、RBAC 角色权限、三层隔离与故障排查
- [docs/站点小播放器接入.md](docs/站点小播放器接入.md) — 独立 MIT 小播放器 `window.MusicPlayer`、样式变量、Swup 适配与跨页续播
- [docs/配置同步快速接入.md](docs/配置同步快速接入.md) — `api.music.5ee.net` 扁平偏好同步与 `library/**` 个人资料库云存储接入
- [docs/构建与发布.md](docs/构建与发布.md) — JDK 21 / Node 24 / pnpm 构建、AGPL 源码归档、`SecretBox` 密钥与发版清单
