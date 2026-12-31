# Folia Web 适配计划与验收矩阵

## v1.0.13 全仓缺陷修复与代码精简验收

`v1.0.13` 完成 340 个源文件与测试文件（116,842 行）的全量只读对抗式审计及全量修复：修复 **57 项真实缺陷**（含全部 10 项 P1：`PreflightJobService` 并发映射递归更新、`AccountPoolService` `quota=0` 绕过与 `REBIND` 失配、`QqProvider` 主页账号串号异常被吞、`MusicFrontstageRouter` 歌单卡片空标题 NPE、`haloAuthFlows` 跨号描述符守卫、`haloConfigSync` 切号同步、`haloFeaturedStore` 失败误锁 `loaded`、`ConsoleProvidersView` 批量保存半提交及假绿异步竞态测试）并清理 **161 项死代码与重复样板**（111 个文件净减 474 行）。

### 自动化校验与本机端到端实测记录（v1.0.13，2026-12-31，共 2,189 项自动化测试全部通过）

| 检查项 | 实际执行命令 / 方式 | 结果 | 明细 |
| --- | --- | --- | --- |
| 全量构建与打包 | `./gradlew check jar :ui:check --console=plain && pnpm --dir ui run lint` | 通过 | `BUILD SUCCESSFUL`：Java 单测 & `ArchitectureBoundaryTest` **884/884** 通过；Folia `replayPatch` 5/5 + typecheck + Vitest **88 文件 / 1,118 项** 通过；UI Vitest **19 文件 / 187 项** 通过；`oxlint` 0 errors / 0 warnings |
| 本机 `localhost:8090` 热重载与真机实测 | `PUT .../plugins/plugin-ncm/reload` + `ego-browser` + 多源真实接口 | 通过 | 插件原地热重载 `STARTED`、后端日志 0 报错；`/console/tools/music`、`/uc/music`、`/music` 与首页 `/`（`window.MusicPlayer` / `NcmThemePlayer v1`）均正常加载且 0 断图；网易云/QQ/酷狗/飞牛 4 个真实绑定账号及三源搜索/取链/歌词实测均通过 |

## v1.0.12 基线与上游巡检对齐（#6）

`v1.0.12` 在 `v1.0.11`（依赖与工程深度瘦身、`musicFinder` 封面票据签发与公开接口 IP 限流）的基础上，完成每周上游巡检（`#6`）收口：对齐 `qq-music-api v3.4.0`（放行 QQ 推荐偏好 30 天过期状态 `code == 1` 读写、统一清洗 QQ 专辑/歌手/歌单/榜单简介的 `<br>` 与 HTML 实体）；审计 `folia-major v0.8.4..v0.8.6` 共 175 笔提交，维持 `4bae38ec993a` 稳定隔离基线（零触碰仅授权官方版的 `FontStroke` 权重），精准移植多词封面占位符 Unicode 码点提取修复与 LRC 行首整秒/双括号/连续多时间戳兼容修复，并将 `.github/workflows/upstream-sentinel.yml` 更新至 `qq: v3.4.0`、`folia-major: 已审 v0.8.6`。

### 自动化校验与本机热重载实测记录（v1.0.12，2026-12-29，共 2,188 项自动化测试全部通过）

| 检查项 | 实际执行命令 / 方式 | 结果 | 明细 |
| --- | --- | --- | --- |
| 全量构建与打包 | `./gradlew check jar :ui:check --console=plain && pnpm --dir ui run lint` | 通过 | `BUILD SUCCESSFUL`：Java 单测 & `ArchitectureBoundaryTest` **876/876** 通过；Folia `replayPatch` 5/5 + typecheck + Vitest **88 文件 / 1,124 项** 通过（含 `coverPlaceholders.test.ts` 与 `parserCore.test.ts`）；UI Vitest **19 文件 / 188 项** 通过；`oxlint` 0 errors / 0 warnings |
| 本机 `localhost:8090` 热重载与真机实测 | `PUT /apis/api.console.halo.run/v1alpha1/plugins/plugin-ncm/reload` + `ego-browser` | 通过 | 插件原地热重载 `STARTED`、后端日志 0 报错；真实绑定 QQ 账号读取 `recommendation-preferences` 返回 `200 OK`；QQ 榜单与搜索接口 `200 OK` 且简介 0 残留 `<br>`/`&nbsp;`；`/music` 渲染正常，已核验编译后 chunk 包含封面码点与 LRC 行首规范化修复 |

## v1.0.10 基线与 Halo 2.28.1 适配验收

`v1.0.10` 在延续 `v1.0.9` 与 Folia Major 固定提交（`4bae38ec993a0164f44c5515312d8d9444e73cac`，`folia-major@0.8.2`）的基础上，完成全量安全与稳定性修复（`SafeNetworkGuard` 零阻塞解析与混淆 IP 防护、历史兼容路由限流、`config-defaults` RBAC 对齐、SPA 模板缓存、预检任务生命周期清理、Halo 2.28.1 `site.darkLogo` 适配）、Console/UC 的 Halo 2.28 深度对齐（`@layer halo-plugins.plugin-ncm` 100% 合规、`VPageShell`/`VPopover`/Reka UI 对齐、同页切 Tab 防丢脏改动、预检轮询防重入）以及前台文章卡片 CLS 修复、小播放器旧 Safari 兼容与可见状态提示、Folia 动态登录态与 `bfcache` 重连修复。

### 自动化校验与全量构建记录（v1.0.10，2026-12-25，共 2,143 项自动化测试全部通过）

| 检查项 | 实际执行命令 | 结果 | 明细 |
| --- | --- | --- | --- |
| 全量构建与打包 | `VITEST_MAX_WORKERS=3 ./gradlew check jar :ui:check --console=plain` | 通过 | `BUILD SUCCESSFUL`（1m 29s）：完成 `:buildFolia`（25 PNG + 2 JPEG 瘦身 `4244 KB -> 762 KB`）、`:checkFolia`、`:ui:assemble`（ESM）、`:ui:buildMiniPlayer`、`:ui:buildQrHelper`、`:generatePluginComponentsIdx`、`:jar`、`:test` 与 `:ui:check` |
| Java 后端单测 & ArchUnit | `./gradlew test`（含于全量构建） | 通过 | 70 个测试类 / 872 项测试全部通过（0 失败 / 0 跳过；含新增回归用例） |
| 管理端 & 个人中心 UI 类型检查 | `cd ui && pnpm type-check` | 通过 | `vue-tsc --build` 退出码 0 |
| 管理端 & 个人中心 UI 单测 | `cd ui && pnpm exec vitest run`（含于 `:ui:check`） | 通过 | 19/19 文件、187/187 测试通过 |
| UI 只读 Lint | `pnpm --dir ui run lint` | 通过 | `oxlint .`（52 files, 144 rules）+ `eslint . --cache` 0 errors / 0 warnings |
| JAR 产物与 CSS `@layer` 核查 | `build/libs/plugin-ncm-1.0.10.jar` ZIP 校验 | 通过 | 体积 **9.7 MB**；`plugin.yaml` 为 `version: "1.0.10"`、`requires: ">=2.28.1"`；`META-INF/LICENSE`、`META-INF/licenses/`（6 份）、`META-INF/plugin-components.idx`、`config-clients/folia.json`、`static/folia/source/halo-folia-source.tar.gz`、`static/mini-player/*`、`static/card.css`、`static/card.js` 齐备；UI CSS **100% 归入 `@layer halo-plugins.plugin-ncm`**（`ConsoleProvidersView.3i6bjwYj.css` 3,618 B 与 `consoleLayout.BMXNQAK9.css` 27,098 B 未分层 CSS 均为 `0 B`） |
| Mini-Player 类型检查 | `pnpm --dir ui exec tsc --noEmit --project ../frontstage/mini-player/tsconfig.json` | 通过 | 退出码 0 |
| Folia Web 补丁与单测校验 | `VITEST_MAX_WORKERS=3 node frontstage/folia/build.mjs --check` | 通过 | `replayPatch` 5/5、`folia-major@0.8.2` typecheck 通过、Vitest 86/86 文件 / 1,079/1,079 测试通过 |

### Halo 2.28.1 本地 8090 热重载与真机实测（2026-12-25）

- **官方热重载与容器日志**：宿主机与本机容器 `halo`（`halo-pro:2.28.1`，源码直挂 `file:///data/plugins/plugin-ncm/`）的 `build/resources/main/plugin.yaml` SHA-256 校验一致（`98aa2170c9229d6a6a40ffc560b201b1d037cb93f801ddec167c25d222ba55ed`）。经由 Halo Console 插件详情页（`/console/plugins/plugin-ncm`）执行官方「更多 → 重载 → 确定」，`plugin-ncm` 由 `1.0.9` 平滑升级至 **`1.0.10`**，状态 **`STARTED`**（`lastStartTime: 2026-12-25T12:27:17.228168808Z`），完整保留开发挂载及全部 8 个 Extension 索引快照；`docker logs --since 2026-12-25T12:26:59Z halo` 全程 **0 条 `WARN` / 0 条 `ERROR`**。

#### 8 个 HTTP 接口实测

| 接口 | 状态码 | 实测结果 |
| --- | :---: | --- |
| `GET /apis/api.music.5ee.net/v1alpha1/branding` | `200` | 返回正常品牌配置 JSON（`title: "网抑云"`、`pageEnabled: true`） |
| `GET /music/v1/providers` | `200` | 返回全部 5 大音源（`netease`/`subsonic`/`fnmusic`/`qq`/`kugou`），`ownerKey: "guest"` |
| `GET /music/v1/featured` | `200` | 返回 2 张精选歌单 |
| `GET /music` | `200` | `#halo-music-config` 中 `version: "1.0.10"`、`<title>网抑云</title>`、`icons: 2` |
| `GET /music/lyric/186016` | `200` | 返回 4,239 B 合法歌词 JSON（无 500，已接入公开限流） |
| `GET /music/card/song/186016` | `200` | 返回 615 B 合法卡片 JSON（无 500，已接入公开限流） |
| `GET /plugins/plugin-ncm/assets/static/card.css` | `200` | 已生效 `:is(.ncm-card, .music-card)[data-music-card]`，已清空废弃 `.ncm-pc__` 规则 |
| `GET /` | `200` | 注入静态资源版本均更新为 `?v=1.0.10-25dce415`（`appearance.js` / `theme.css` / `index.js`） |

#### 4 端页面 `ego-browser` 真机验收

| 页面 | 视口与交互实测 | `console.error` / `pageerror` |
| --- | --- | :---: |
| `/console/tools/music` | `VPageShell`（`.v-page`）与页头正常；`VPopover` 问号提示点击可见；「音源 ↔ 精选歌单」Tab 切换正常；点击「网易云音乐」打开抽屉且具备 `aria-modal="true"` 与 `data-halo-overlay`（ESC 关闭）；暗色主题（`data-theme="dark"`）令牌生效 | **0 / 0** |
| `/uc/music` | `VPageShell` 渲染正常，5 大音源卡片全部就绪 | **0 / 0** |
| `/music`（桌面 `1280×800` / 手机 `390×844`） | `cfgVersion: "1.0.10"`，桌面 `scrollWidth: 1280` 与手机 `scrollWidth: 390` 均无横向溢出，主应用挂载正常 | **0 / 0** |
| `/`（博客首页） | `<script data-ncm-mini-player>` 指向 `index.js?v=1.0.10-25dce415`，`<ncm-mini-player>`、`window.MusicPlayer` 与 `window.NcmThemePlayer` 全部就绪 | **0 / 0** |

### 未执行与未覆盖场景说明

1. **离线播放器浏览器验收脚本未执行**：`build.mjs --check --player-resources build/resources/main` 的前置校验（`replayPatch` 5/5、`folia-major@0.8.2` typecheck、Vitest 86/86 文件 / 1,079 项）已全部通过，但 `verifyPlayer.mjs` 启动阶段依赖上游 Playwright 锁定的浏览器版本 `chromium_headless_shell-1243`，本机缓存缺失该版本而跳过（补齐对应缓存后可复跑）。
2. **本次 8090 实测未覆盖场景**：可选依赖 `ai-foundation` 缺省态（未安装时的启停及 `aiModelSelector` 降级渲染）、Halo 2.28.1 默认编辑器（Tiptap）`ExtensionMusicCard` 打开预览弹窗不丢内容回归（`#10974`）、多主题下 `site.darkLogo` 切换、真实账号网易云 Cookie 更新与 Halo 原生失效通知投递，以及独立停用/卸载时的 8 个 Scheme 注销与 MQTT 连接释放。

## v1.0.9 基线与 Halo 2.28.1 适配验收

`v1.0.6 ~ v1.0.9` 在锁定 Folia Major 固定提交（`4bae38ec993a0164f44c5515312d8d9444e73cac`，`folia-major@0.8.2`）的基础上，持续推进多音源协议对齐（v1.0.6）、Halo `2.28.1` 最低版本门禁与组件/令牌升级（v1.0.7）、网易云 Cookie 手动导入与 5 音源 Halo 原生失效通知（v1.0.8）、以及网易云 Cookie 原地更新与失效重连体验优化（v1.0.9）。

### 自动化校验记录（v1.0.9，2026-12-25）

| 检查项 | 实际执行命令 | 结果 | 明细 |
| --- | --- | --- | --- |
| Java 后端单测 & ArchUnit | `./gradlew test -PskipUi -PskipFolia --console=plain` | 通过 | 69 个测试类 / 862 项测试全部通过（0 失败 / 0 跳过） |
| 管理端 & 个人中心 UI 类型检查 | `cd ui && pnpm type-check` | 通过 | `vue-tsc --build` 退出码 0 |
| 管理端 & 个人中心 UI 单测 | `cd ui && pnpm exec vitest run` | 通过 | 18/18 文件、182/182 测试通过 |
| UI 只读 Lint | `cd ui && pnpm exec oxlint . && pnpm exec eslint .` | 通过 | 0 errors / 0 warnings |
| Mini-Player 类型检查 | `pnpm --dir ui exec tsc --noEmit --project ../frontstage/mini-player/tsconfig.json` | 通过 | 退出码 0 |
| Folia Web 补丁与单测校验 | `VITEST_MAX_WORKERS=3 node frontstage/folia/build.mjs --check` | 通过 | `replayPatch` 5/5、`folia-major@0.8.2` typecheck 通过、Vitest 86/86 文件 / 1,079/1,079 测试通过 |

### Halo 2.28.1 适配基线与待真机验收项

- **版本基线**：`plugin.yaml` 要求 `requires: ">=2.28.1"`（Halo `v2.28.1` `#10974` 修复了 Halo 2.28.0 编辑器打开预览弹窗导致无 `NodeViewContent` 的 Vue NodeView 内容丢失问题，本插件文章音乐卡片 `ExtensionMusicCard` 为 `atom: true` Vue NodeView，受此问题影响）。
- **待真机验收项**（以下场景尚未在 Halo `2.28.1` 真实运行实例完成端到端实测，后续发布前需补齐）：
  1. **插件全生命周期**：在 Halo `2.28.1` 实例完成安装、启用（确认 `STARTED`）、停用、热重载与卸载，验证 8 个 Scheme 注销及定时/MQTT 资源释放。
  2. **明暗色与多主题外观**：浏览器实测 `data-theme="light"/"dark"`、多套 Console/UC 主题预设及 390px 窄屏下的布局、对比度与 CSS 层级隔离。
  3. **Reka UI 弹层与下拉交互**：实测 `VModal`/`VDialog`/`VDropdown` 的开关、ESC、遮罩点击隔离与抽屉内弹窗叠加。
  4. **编辑器与 FormKit 2.10.0**：在 Halo 2.28.1 默认编辑器（Tiptap）验证 `ExtensionMusicCard` 打开预览弹窗后内容不丢失（`#10974`），验证 ByteMD 兼容以及 `settings.yaml`（含 `notifications` 分组）与 `MusicCornerPicker` 排版。
  5. **可选依赖 `ai-foundation` 缺省态与真实账号流程**：未安装 `ai-foundation` 时验证启动无报错及 `aiModelSelector` 降级渲染；真实账号验证网易云 Cookie 导入/原地更新与 Halo 原生失效通知（`plugin-ncm-binding-expired`）投递。

## v1.0.5 正式包验收

2026-12-13 使用正式版本号在隔离目录重新构建。Java 754 项、管理端与小播放器 127 项、Folia 1,009 项全部通过，补丁重放 5 项通过。从正式包中提取资源，复验五种语言、九个播放场景和按需加载失败后的恢复。九个场景均有播放进度，未记录中断。

本地正式包与 `1.0.5-rc.2` 的 Java 类、前端运行资源逐字节一致。差异仅有两处版本元数据和压缩后的源码归档，解压后的源码文件一致。下述站点与主题联调使用候选版。

## 1.0.5 候选版验收

2026-12-13，本机 Halo 2.27 从 `1.0.5-dev.6` 热重载到 `1.0.5-rc.2`。插件状态为 `STARTED`，容器启动时间未变。41 个在线资源与候选包逐字节一致。5 个音源的公开传输策略、2 张精选歌单引用及默认标记保持不变。

- **偏好同步**　`rc.1` 在离线重启后可能用旧草稿重建其他设备已清空的个人偏好，未部署该包。`rc.2` 先读取云端版本。草稿基于第 7 版时，云端清空或更新至第 8 版均不自动写入，仍为第 7 版则只上传一次。测试包括重复联网、再次读取失败、核对期间编辑和关闭同步。
- **自动化**　Java 754 项、管理端与小播放器 127 项、Folia 1,009 项全部通过。另通过补丁重放 5 项。包内脚本覆盖五种语言和九个播放场景。
- **公开接口**　游客歌单 224 首，三页分别返回 100、100、24 首，文章预览前 20 首一致。首曲 HTTPS 直连返回 206，抽样在内存中解码 3 秒。抽查四首歌词，原始正文和逐行时间轴与重载前一致。
- **浏览器**　Chromium 和 WebKit 使用本机实际播放器资源、模拟音源和静音 PCM，覆盖暂停定位至 17.8 秒、刷新后手动继续、准备队列后定位。未使用真实账号修改绑定或同步设置，未验证物理扬声器。
- **主题联调**　Sky Blog 3 在 8090 严格检查通过 23/25。友链与搜索两项记录到第三方 AMLL 歌词未命中，另有一次整页导航取消请求。每个播放帧只请求一次，未出现同源歌词 502 或页面脚本异常。保留播放器、仅模拟该接口成功返回空结果，两项均通过。Chromium 和 WebKit 模拟 404 时仍可切歌、续播和换页。排查时请区分第三方未收录、当前曲歌词失败和音频中断。

## 1.0.5 开发版主题联调

2026-12-13 在本地对照 `1.0.5-dev.3`、`dev.4`、`dev.5`。当时开发站运行 `dev.2`，仅匿名读取公开目录。进入候选阶段前，开发站运行 `dev.6`，`dev.7` 和 `dev.8` 仅在隔离环境验收。本轮联调以 `1.0.4` 为升级基线。以下播放器结果使用候选包解出的资源和静音 PCM。Java 歌词转换通过自动化测试验证。

| 场景 | 核对结果 |
| --- | --- |
| 注入、主题控件与卡片 | Chromium 运行[接入示例](站点小播放器接入.md)，覆盖插件先加载、主题先加载、关闭播放器。两次替换正文，每次相同引用只取一次，新旧卡片均完成渲染 |
| 进站播放与暂停预览 | 关闭进站播放且没有续播快照时只读音源。暂停后刷新可显示队列、进度、音量与循环状态，不加载播放帧。另一标签播放时不自动接管 |
| 主题拖动 | `dev.3` 在暂停后拖动会重新播放。自 `dev.4` 起，Chromium 和 WebKit 暂停拖到 17.8 秒后保留暂停，刷新再播放从该位置继续。只准备队列时拖动不取链 |
| 歌词胶囊 | 增强 LRC 两种字级时间标记和单独 YRC 主轨均能得到逐行毫秒时间轴。普通 LRC 多时间标签、QRC 和 KRC 保持兼容 |
| 相邻歌曲 | 模拟当前歌词 502，当前音频时间持续前进。相邻曲目取链返回不可用后，`dev.4` 起不为该次预取再请求歌词 |
| 跨源歌词 | 网易云默认歌单第二首的逐行歌词触发跨源匹配。回放相同的 10 条 QQ 公开结果，明确下架的同名曲歌词请求由 `dev.4` 的 1 次降到 `dev.5` 的 0 次。手动匹配和普通搜索保持可用 |
| 偏好、身份与触控 | 保留暂停同步期间的草稿。切换绑定音源或托管服务器后，旧响应不再覆盖新操作。中断拖拽后可以正常点击，多标签同时起播只保留一个播放者 |

`dev.5` 的独立构建通过 Java 751 项、管理端与小播放器 115 项、Folia 1,002 项以及补丁重放 5 项。另从随包源码复验五种语言、延迟加载和播放。Chromium 连续 25 次刷新续播，首次定位完成后均保持时间推进。浏览器在首次定位中提前派发的 `playing` 单独记录，手动注入一次播放中断能触发验收失败。

**Sky Blog 3 独立复验**　主题侧核对了 `dev.5` 包的 SHA-256 前缀 `2dc390228162` 和入口 `main-QACXygGf.js`。Chromium 和 WebKit 各通过 10 组，覆盖顶栏暂停拖动、刷新后手动续播，以及连续访问含新旧卡片的文章时保留同一播放器实例。另用 8090 的原有后端和匿名默认歌单（225 首）复验，仅将音频替换为静音 PCM。QQ 搜索仍返回下架同名曲，`dev.4` 对该曲发起一次歌词请求并收到 502，`dev.5` 未发起该请求，当前曲目继续播放。

[隔离验收步骤](构建与发布.md#主题隔离联调) · [主题控件和 Swup](站点小播放器接入.md) · [歌词接口](开发与接口.md#主题逐行歌词)。模拟音频验证浏览器时钟和事件，不覆盖真实扬声器、第三方音源持续可用性或实际用户授权。

### dev.7 界面与播放回归

独立构建通过 Java 754 项、管理端与小播放器 127 项、Folia 1,002 项，另通过补丁重放 5 项。Chromium 使用解包资源复验五种语言、弱网与暂停续播。开启「减少动态效果」后，检查小播放器和新旧卡片在按住按钮时的实际样式。

Chromium 和 WebKit 使用 Halo 2.27 组件及模拟数据，验证音源传输说明的悬停、键盘聚焦、点按和 Esc 关闭。流量面板覆盖 320 到 960 像素的六种宽度，逐一检查首次加载、失败、成功、刷新、保留上次数据和零流量。行数相同时，表头、各数据行和下方音源开关保持原位。新增或移除云盘子行时，表格高度随内容变化。

### dev.8 减少动态效果与键盘焦点

开启「减少动态效果」后，在 Chromium 模拟触屏上分别按住新旧卡片播放键、悬浮唱片和小播放器播放键。浅色和深色下均观察到按住时底色改变、无缩放、松开后恢复。Chromium 和 WebKit 分别用键盘遍历这四个控件，两种配色下均显示焦点轮廓。测试使用内置样式，未覆盖主题另加的动画或实体触摸屏。

## v1.0.4 播放、同步与流量回归

2026-12-13 在 Halo 2.27 开发站点实测发布前版本，Folia Major 仍锁定在 [4bae38ec993a][commit]。升级前请先阅读[个人资料库升级与回退](构建与发布.md#个人资料库升级与回退)。

| 场景 | 验收方式与结果 |
| --- | --- |
| 站点转发 | 开发站加载一张 4,071 字节的 QQ 封面。今日和本月各增加 4,071 字节，音频增量为零。经过一个保存周期，速率回零，存储值与计量一致。未登录的管理接口 XHR 返回 401。 |
| 公开歌单 | 开发站首次读取网易云文章卡片返回 200，预览 20 首。按游标读取 100、100、25 首，与歌单标注的 225 首一致。另有两首游客歌曲返回直连地址、歌词与副歌信息。 |
| 队列恢复 | 自动化测试覆盖重复曲目、同 ID 的云盘与公开曲目、切换绑定，以及暂停在 37 秒后连续两次换页。关闭跨页续播时忽略旧预览。 |
| 多页同步 | 两个独立的测试客户端共用模拟存储，验证速记簿追加、删除、重排和离线重开。偏好测试覆盖发送前撤销、慢请求期间再次编辑和写入响应丢失。 |
| 热重载 | 开发站正常热重载通过。另用真实媒体处理器与内存写入器模拟旧流跨重载，验证保存期间及停止后到达的字节。跨节点合并采用模拟存储，未进行真实集群压测。 |

统计范围和刷新周期见[转发流量](站点管理.md#转发流量)。多标签页同时写入本机存档的限制见[同步与本地数据保护](配置同步快速接入.md)。

## v1.0.3 资料库与播放回归

2026-12-12 在 Halo 开发实例和自动化测试中复验，Folia 仍使用 [同一固定提交][commit]。以下区分站点实测和模拟场景。

| 场景 | 验收结果 |
| --- | --- |
| 长歌单和文章播放 | 开发站点的精选歌单有 224 首，卡片接口返回 20 首预览。用打包后的卡片和播放器脚本连接公开接口，按 100、100、24 首读完三页，起播索引 150 对应第 151 首。单独验证这首歌的游客试听，音频请求返回 HTTP 206。 |
| 多设备编辑 | 模拟两个客户端分别新增歌单、同时编辑同一歌单，验证更新不会移除另一端的新歌单，冲突保留两端内容供用户合并。覆盖刷新、离线重开和上传中再次编辑。 |
| 配额与清空 | 模拟单歌单上限 500 首，501 首时保留本机内容并提示超限。清空后旧写入被拒绝，刷新仍暂停上传，主动恢复后才允许重新备份。 |
| 小播放器与云盘 | 模拟红心接口返回 429 后连续读取 100 次状态，合计只请求一次。验证快速切歌、暂停、清空及换绑后旧请求不会接管队列，云盘和公开曲目的同 ID 缓存互相隔离。 |
| Swup 文章换页 | 在 jsdom 验证新卡片可加载，重复执行脚本不会重复初始化，跨页不会沿用上一页的失败结果。 |

站点联调使用脚本检查队列和音频响应。多端并发、网络中断与配额使用模拟存储及 HTTP 响应验证，未在多台物理设备上写入真实资料库。 [同步与恢复](配置同步快速接入.md) · [主题接入](站点小播放器接入.md)

## v1.0.2 多音源适配基线

**基线**　`v1.0.2` 基于固定 Folia Major `4bae38ec993a0164f44c5515312d8d9444e73cac`，用 Halo 插件 `v1.0.1`（`4a86524`）作升级对照。三个内置音源合计 182 条有 Web 运行路径的方法声明和回调，网易云 62 条、QQ 70 条、酷狗 50 条。其中包含登录界面的文案、封面尺寸选择等浏览器逻辑。按下表的用户操作验收，每项注明由 Java、浏览器或两端共同完成。 [Halo 锁定清单](../frontstage/build-manifest.json) · [Folia 固定提交][commit]

**修复前的本地对照**　游客在 `8090` 查询陈奕迅。网易云歌手详情返回 50 首热门歌曲和 0 张专辑。QQ 从歌曲上的歌手引用进入，详情返回 HTTP 200，歌曲和专辑均为空。酷狗能搜索到歌手，打开详情返回 HTTP 503。A08 复验同一歌手的详情，并分别翻到歌曲和专辑的第二页。

### v1.0.2 本地 Web 实测

2026-12-11 在 Halo 开发实例 `localhost:8090` 复验。公开目录使用修复前的同一组资源，账号功能使用原有本人绑定。下表记录已观察到的行为。

| 场景 | 观察结果 |
| --- | --- |
| 三源公开目录 | 修复前失败的 20 项均已通过，包括 QQ 专辑与歌单搜索、酷狗歌手与普通歌单第二页，以及三源的歌手曲目、歌手专辑、专辑曲目分页。 |
| 酷狗探索与推荐歌单 | `v1.0.2` 的复测中，探索返回 5 个推荐歌单，榜单返回 57 项。打开其中一张推荐歌单，前两页各读到 5 首，首个续页游标为 5，且一首曲目返回 `TRIAL` 和试听地址。 [Issue #2 处理记录](https://github.com/sky121666/halo-plugin-ncm/issues/2#issuecomment-7609258615) |
| 网易云、酷狗游客播放 | 每源各一首整曲和一首试听均返回音频字节，Chrome 解码后播放时钟推进。两首试听分别为 30 秒和 60 秒。 |
| QQ 游客与普通账号 | 《义勇军进行曲（合唱）》在游客和普通绑定账号下均返回 `FULL`，浏览器解码并推进了这份 50.628 秒音频的进度。《祝你生日快乐（经典儿歌）》和《富士山下》在游客身份均未获得播放地址，普通绑定账号在 Folia 播放器分别试听约 30 秒、60 秒。 |
| 酷狗本人曲库与日推 | 同一绑定的空云盘返回 200、零条且无续页。推荐历史返回 5 个日期，首个日期有 30 首。每日推荐从 `502 / 200103` 恢复为 200、30 首。 |
| 网易云本人歌单与云盘 | 4 个歌单按每页 2 条读取，三次返回 `2 / 2 / 0`，顺序与整页一致。云盘样本可读详情，返回 `FULL`，同源代理返回 `206` 和 1024 字节。该样本的歌词文档为空。 |
| 飞牛本人直链与取流 | 原来报 502 的曲目恢复 `FULL`，音频首段和中段均为 206。通过 `/music/r/{ref}` 打开另一首 122.436 秒的曲目，页面识别到正确曲名，跳到第 7 秒后继续播放。 |
| 手机搜索翻页 | 在 390 × 844 的 Chromium 视口打开酷狗搜索，底部播放器可见。点击「加载更多」中心，30 行增至 60 行，可以滚到第 60 行。 |
| OpenSubsonic / Navidrome | 独立的 Halo 2.27.3 连接真实 Navidrome 0.65.0，用合成 MP3 验证浏览、建单、改名、重复曲按行删除和播放。首段和中段均为 206，浏览器拖动进度条成功。 |
| 旧队列恢复与云盘焦点 | 用浏览器保存的旧票据恢复两首曲目时，向音源批量读取一次元数据，浏览器加载新封面。歌词视图打开集合时底层让出焦点，关闭后回到原滚动容器。维护者使用原账号在开发实例复测通过。 |

QQ 音乐「喜欢」歌单的回归用例验证了本人绑定读取。真实上游账号的收藏、改名、删歌和扫码确认按协议夹具验收。网易云听歌记录回传需要另行取得开放平台应用授权，当前页面会显示接入状态。 [QQ 本人歌单回归](../src/test/java/cn/sky/music/app/QqCatalogRouteTest.java) · [站点排障](站点管理.md#歌单加载与播放排障)

## 五个音源与实际运行路径

| 音源 | Folia 固定版 | Halo `/music` 的接入与验收边界 |
| --- | --- | --- |
| 网易云音乐 `netease` | **Web 内置**。`VITE_NETEASE_API_BASE` 提供 HTTP API，Cookie 会话存页面。未配 API 时请求报配置错误。桌面服务可 `subscribe / getStatus / restart`，诊断可含主进程记录。 [注册][n-web] · [传输][n-http] · [服务诊断][n-local] | Halo 同源 Java，支持站点公开访客和本人绑定。原版二维码之外，Halo 还声明短信和手机密码。单独复验已有网易云旧卡片、歌词与数值直链。 |
| QQ 音乐 `qq` | **Web 内置**。普通业务走 `VITE_QQ_API_BASE`，公开 `musicu` 歌曲详情、歌词及匿名单曲搜索有浏览器发起的中继分支。搜索方法可匿名读单曲，联搜的 `access: 'account'` 要求账号。扫码能力随后端声明，QQ 音乐 App 通道在相应部署需配置中继。 [注册][q-web] · [搜索][q-search] · [中继传输][q-http] · [通道声明][q-login] · [Cloudflare][q-worker] | Halo 按实例公告扫码通道。微信和 `ptlogin` 走 HTTP，具备 MQTT 时另提供手机 QQ 和 QQ 音乐 App。页面采用公告首选项，并按本轮二维码有效期停止轮询。 |
| 酷狗 `kugou` | **Web 内置**。主要业务走 `VITE_KUGOU_API_BASE`，匿名单曲搜索和旧播放地址走 Web 中继。联搜受 `access: 'account'` 门控。VIP 分支依赖服务返回的凭据。曲库电台有推荐卡片。 [注册][k-web] · [搜索及能力][k-songs] · [Web 传输][k-http] · [推荐][k-recs] | Halo 同源 Java，声明扫码与短信。公开榜单及推荐卡是当前 Halo 接入能力，和上游私人电台分开验。 |
| 飞牛音乐 `fnmusic` | **内置桌面源**。FN Connect 或局域网 NAS，表单选址和鉴权经 Electron main RPC。封面、音频走 `folia-mod://`，主进程带身份和 Range。 [注册][f-client] · [桌面桥][f-main] · [协议][f-proto] | Halo 的 Web 扩展，管理员预配 NAS、用户自行绑定账号。仅本人可用，含同源媒体票据。预配 URL、设备、签名和认证与桌面原版分别验收。 |
| OpenSubsonic / Navidrome `subsonic` | **有独立的浏览器直连集成**。`navidromeService.ts` 有预设／手填、测试连接、曲库、媒体等入口。`subsonic` 未注册为 Folia Web 在线 provider。要求浏览器能直达服务器，HTTPS/CORS 适配。 [启动][boot] · [直连与参数][nav-http] · [直连功能][nav-api] | Halo 的 `subsonic` provider 扩展。管理员预配服务器，本人走密码或 API Key，公开只读 Showcase 有单独账号和资源范围。仅走 Halo 的授权和媒体代理。 [Halo 直连守卫](../frontstage/folia/adapter/haloNavidromeBridge.ts) |

Folia 从 `bootstrap.tsx` 调 `registerWebSources`。构建按 `FOLIA_BUNDLED_SOURCES` 选择同时有 `sources/<id>/core` 和 `web/<id>.ts` 的源，默认结果为 **网易云、QQ、酷狗**。`env.call` 在 Web 直接拒绝 main RPC。宿主把 `FoliumSourceDef` 适配为 `OnlineMusicProvider`，页面经 `omni` 消费。Halo 构建将 `FOLIA_BUNDLED_SOURCES` 设为空，省去不会注册的上游 Web 适配器。页面检出 `halo-music-config` 后，仍由 `registerHaloOnlineProvider` 按服务端描述符注册音源，保留各家的封面适配，并关闭原版注册和 Navidrome 直连。启用既定的浏览器直连源时，由访客浏览器连官方服务。验收时检查浏览器请求及 Halo Finder、卡片、预检、任务和代理的零出站。[Web 构建入口][web-build] · [Web 环境][web-env] · [宿主注册桥][registry] · [宿主接口][contract] · [Halo 补丁](../frontstage/folia/upstream.patch) · [Halo 注册](../frontstage/folia/adapter/entry.ts#L417)

## Folia Web 方法矩阵

**N** 网易云音乐　**Q** QQ 音乐　**K** 酷狗音乐。标成“声明”的方法能在能力定义与适配器中找到。须按对应入口、账号和部署条件确认实际结果。用例号对应下节，飞牛和 OpenSubsonic 的单独基线见后两段。[方法契约][contract] · [能力生成][parts] · [运行时桥][adapter] · [调用门控][cross]

| 用例 / 单元 | 原版页面与方法 | 源、触发条件与可观察结果 |
| --- | --- | --- |
| A01 · 基础 / 注册 | 设置音源、首页、切源、启动恢复。provider `getAvailability`、`describeFailure` 与宿主 `watch`、`normalizeSong`。 | Q/K 从传输读配置，N 在请求时区分未配。`enabled`、`matching`、`disabled` 状态决定展示、播放和匿名匹配。Folia Web 注册表来自构建，Halo 来自有效描述符。 [注册][web-reg] · [适配][adapter] · [可用性][readiness] · [K 入口][k-songs] · [Q 入口][q-songs] |
| A02 · 基础 / 搜索 | 搜索、其他音源、命令面板。`searchSongs / searchAlbums / searchPlaylists`。 | N/Q/K 有单曲、专辑、歌单。Q/K 匿名单曲备用路径与联搜账号条件各验一次。集合搜索、零结果、服务失败、换词和分页各有独立结果。 [N][n-songs] · [Q][q-search] · [K][k-songs] · [搜索状态][search-page] · [联搜][cross] |
| A03 · 基础 / 曲目与元数据 | 搜索候选、曲目直链、恢复队列、笔记导入及本地元数据补全。`songs.getSong → getSongDetail`、`getSongs → getSongDetails`、`songsPerRequest`、`metadataMatch`、`getPageUrl → getSongPageUrl`。 | N/Q/K 单曲详情。N/Q 原生批查及每批限制，K 由宿主逐首补位。批查保留输入次序、重复与空位，拒绝响应保留错误。N/Q 原站页链接，QQ 用有效 mid；K 无声明。ID 兼容和同名歌曲匹配需跑真实样本。 [N][n-songs] · [Q][q-songs] · [K][k-songs] · [批量桥][omni-batch] · [导入入口][metadata-page] |
| A03、A08 · 高级 / 目录引用 | 播放器点击歌手／专辑，`canResolveSongCatalogRefs / resolveSongCatalogRefs`。 | Q/K 可用歌曲 ID 补回目录引用，N 搜索／详情 DTO 自带结构。须保留 provider、NAS 的 serverId、可导航 ID、别名、封面、歌手和专辑信息。 [Q][q-catalog] · [K][k-catalog] · [N 归一化][n-map] · [导航桥][refs] |
| A04 · 基础与高级 / 播放 | 播放器及队列，`getAudioSource`、N/Q `getAvailability / getReplacement`，及 provider `describeFailure`。 | N/Q/K 返回 URL、实际音质及可用的时效／增益数据。N 识别上游试听元数据，Q 完整音质阶梯明确未给链接且会话有效时请求试听，K 先尝试完整播放再用合法片段。下架、区域／订阅限制、瞬断、空 URL、会话过期可区分。K 保留 hash、专辑及播放上下文。 [N][n-play] · [Q][q-play] · [Q 试听][q-preview] · [K][k-play] · [预览契约][preview] · [预览提示][preview-page] |
| A05 · 基础与高级 / 歌词、图片 | 播放器、歌词匹配、时轴、封面与背景。`getLyrics / getChorusRanges / getSearchAlias / getAlternateArtistName / songIdOf`；封面回调 `sized / identity / original / requestedSize`。 | N 支持 YRC、译音轨、云盘歌词、副歌、替代艺人名和歌词 ID。Q 支持 QRC、译音轨和别名。K 支持 KRC、别名及副歌。基础 LRC／纯音乐与逐字歌词同时检查。N/Q/K 都声明跨源歌词与图片尺寸、身份规则，Q/K 图片跨域可经中继。K 的 `original` 固定返回空。 [N][n-lyrics] · [Q][q-lyrics] · [K][k-lyrics] · [共享中继][relay] · [N 封面][n-cover] · [Q 封面][q-cover] · [K 封面][k-cover] |
| A06 · 基础与高级 / 认证 | 登录窗、账号资料、退出。`getLoginTexts / getLoginStatus / startLogin / createQr / checkLogin / logout / signInRanOut / describeLoginFailure`。QQ 再有 `getLoginMethods / resolveLoginMethods / getLoginTtlMs / cancelLogin`。N/Q 有 `getLoginDiagnostics / canRunLoginSelfCheck / runLoginSelfCheck`。N/Q/K 声明 `showsKeptAccountAtStart`。 | N/Q/K 扫码：准备、待扫、已扫、确认、过期／拒绝。QR 确认后重新读实名测试账号的可公开资料字段。QQ 按 `/login/channels`／会话模式显示可用通道，UI 单通道直出码；Web 可自检，桌面主进程记录和额外诊断仅随桌面 bridge。未配、降级、限流、关闭和第二次发起都验。 [N][n-auth] · [Q][q-auth] · [K][k-auth] · [账号状态机][account-page] · [表单入口][login-page] |
| A07 · 基础 / 私人曲库 | 音源首页歌单、喜欢、收藏专辑。`getUserPlaylists / getLikedSongIds / getLikedSongCount / getUserAlbums`；另有 Q `areSongsLiked`。 | N/Q/K 本人 API。喜欢按源 ID、完整性和回读更新，QQ 做多首状态检查。歌单的自建／收藏／喜欢属性、权限、曲目数和专辑续页分别比对。 [N][n-library] · [Q][q-library] · [K][k-library] · [账号读与分页][account-read] |
| A08 · 基础与高级 / 目录 | 歌单、专辑、歌手页面。`getPlaylistTracks / getAlbumTracks / getArtistSongs / getArtistAlbums`、`getPlaylistDetail / getAlbumDetail / getArtistDetail`、`getSubscriptionStatus`。 | N/Q/K 有歌单曲目、专辑资料与曲目、歌手资料／歌曲／专辑、歌单及专辑收藏状态。上游明确 `getPlaylistDetail` 的是 Q/K，N 支持已知歌单的曲目。QQ 私有、喜欢和公开歌单路由不同。专辑与歌手分类型保持页码和总数。 [N][n-catalog] · [Q][q-catalog] · [K][k-catalog] · [合集资源][collection-page] · [歌手资源][artist-page] |
| A09 · 高级 / 探索与公开榜单 | 探索的刷新、继续滚动、栏内更多，`getFeed / getSectionItems`，含首页续游标、栏游标及重新读首屏。 | N/Q 有 `explore@1`；榜单、推荐栏、曲／单／专辑卡按实际内容打开。K 原版推荐走电台及虚拟歌单。Halo 公开拓展另验。页自身的最近播放从 Folia 本地历史来。 [N][n-explore] · [Q][q-explore] · [K][k-recs] · [探索状态][explore-page] · [探索契约][explore-contract] |
| A10 · 高级 / 云盘与听歌排行 | 个人曲库的云盘和听歌排行，`getCloudCollection / getCloudTracks / getListeningRankCollections / getListeningRankTracks`。 | N/Q/K 本人有数据才验内容。N/Q 根据账号答复建云盘卡片；K 云盘卡片可先显示再读。有与公开曲同名的云盘曲，确认曲源、私有播放、歌词与分页。分别核对上游统计周期、原排序及播放次数。QQ 的 `week` 为周榜，`all` 为年榜，页面标题和说明须保留“年榜”。 [N][n-private] · [Q 云盘][q-cloud] · [Q 排行][q-rank] · [K][k-private] · [账户入口][account-read] |
| A11 · 高级 / 每日推荐、历史和 FM | 电台、每日推荐、历史日期、下一批以及不喜欢。`getDailySongs / getHistoryDates / getHistorySongs / getPersonalFm / getRecommendedCollections / dislikeSong`。 | N/Q/K 有日推、历史日期／曲目、私人 FM、推荐卡片及日推反馈。N/K 另声明 `getHistoryEntries`，原版日期选择器调用 `getRecommendationHistoryDates → getHistoryDates`。Q 的猜你喜欢是独立入口，K 的推荐内容以电台卡片进入。核历史日期与标识，拒绝响应保留原因，账号写入可从上游回读。 [N][n-recs] · [Q][q-recs] · [K][k-recs] · [主页调用][radio-home] · [历史调用][history-page] |
| A11 · 高级 / 风格和推荐偏好 | 每日推荐样式、FM 模式／场景、探索／FM／日推偏好。`getPersonalFmCatalog / getDailyStyleGroups / getDailyStyleSongs / setDailyStyle / getRecommendationPreferences / saveRecommendationPreferences`。 | N 有 FM 模式／场景和日推风格分组、选中值及刷新。Q 有 FM 目录、`preferenceEntries` 入口以及偏好读、改、回读，猜你喜欢有单独队列。K 有基础 FM，模式和偏好按实际声明提供。用户提交后才写入源账号。 [N][n-recs] · [N FM 目录][n-fm] · [Q][q-recs] · [Q 偏好][q-prefs] · [FM UI][fm-page] · [偏好 UI][pref-page] |
| A12 · 基础与高级 / 修改曲库 | 爱心、添加到歌单、集合编辑、加入曲库。`likeSong / updatePlaylistTracks / createPlaylist / subscribePlaylist / subscribeAlbum / canAddToPlaylist / canEditPlaylistTracks / canSubscribe`。 | N/Q/K 皆有点／取消喜欢、添加／移除曲目、收藏／取消歌单与专辑。Q 有建歌单及普通自建目录可写判定，K 有可加入判断。拥有者、同源、真实确认和列表回读必须一致。订阅契约的对象为歌单与专辑。歌手收藏／关注需独立产品入口与来源证据。 [N][n-writes] · [Q][q-writes] · [K][k-writes] · [写入入口][mut-page] |
| A15 · 受限 / 听歌上报与模组 API | 设置 → 集成、真实播放结束。N `canReport / report → reportPlayback`。模组原始请求的能力含 `describeEndpoint / checkParams / request`。 | 网易云上报 Web 代码可达，账号登录后须开启开关，纯拖进度和云盘曲需排除。Halo 起点为 `playbackReports: false`，开启须保留明确同意并单独验收。能力 `raw@1` 随定义注册，调用面为桌面实验模组。 [N][n-play] · [上报门控][report-gate] · [用户开关][report-ui] · [接口声明][n-raw] · [模组调用][raw-entry] |

**飞牛桌面参照（A02–A08、A12、A14）**　单曲搜索 `searchSongs`；`getSong / getAudioSource / getLyrics`，标准音质，歌词取 preferred 的有效文本；`getLoginForm / submitLoginForm / getLoginStatus / logout / getLoginTexts / describeLoginFailure`，表单是用户入口，`startLogin / checkLogin` 分别引导填表和报告状态。`getUserPlaylists / getUserAlbums / getLikedSongIds`；歌单和专辑的详情／歌曲分页，歌手资料／歌曲分页。`likeSong / createPlaylist / updatePlaylistTracks / canAddToPlaylist / canSubscribe`，歌单收藏门控恒否。Halo 加验 `suggest`、专辑／歌单搜索、账号 NAS 选项、全部歌曲与最近播放。 [桌面定义][f-def] · [曲库和修改][f-library] · [歌词][f-lyrics] · [Halo Java](../src/main/java/cn/sky/music/provider/fnmusic/FnMusicProvider.java)

**Navidrome 直连参照（A02–A08、A12、A14、A15）**　Folia 有 `ping / getOpenSubsonicExtensions / getUser / getMusicFolders / getLicense / getServerProfile`；`search`，专辑和单曲走 `search3`，歌单读列表后在页面筛选。`getAlbumList2 / getAlbum / getArtists / getArtist / getSong / getPlaylists / getPlaylist / getRandomSongs / getStarred2`；`getStreamUrl / getCoverArtUrl / toNavidromeSong / getLyricsBySongId / getLyrics`，结构歌词优先、无数据时按歌手／曲名回退；`star / unstar / createPlaylist / updatePlaylist / deletePlaylist`；`scrobble` 另测。Halo 以 `subsonic` 验可见行为。原版直连的服务器资料、专辑库浏览、随机曲、改名、歌词回退分别检查接线，密码与 API Key 走 Halo UC。 [服务设置][nav-api] · [曲库与写入][nav-library] · [媒体、歌词与搜索][nav-media] · [首页][nav-home] · [收藏与歌单写入][nav-write] · [Halo Java](../src/main/java/cn/sky/music/provider/subsonic/SubsonicProvider.java)

## Halo 实施与现场验收

**基础 P0**　在开发实例使用测试数据。准备游客、未绑登录用户、账号 A/B、只读用户／禁止用户，以及不同 NAS 库中同 ID 的样本。配置适用的站点受众和代理票据。交付现场记录用脱敏 ID、来源、部署条件和返回状态描述，扫描二维码、短信或提交真实变更用本人自愿账号。

**高级 P1/P2**　公开与私人能力分别记录。私人样本需有云盘、收藏、至少两页的数据、可按平台 App 回查的历史／排行。播放覆盖普通完整曲、账号有权完整曲、上游明确提供试听的曲、下架或地区受限曲。NAS 现场记录 fnOS / Navidrome 版本、TLS / FN Connect 配置、服务端实际支持的扩展和媒体头。无该样本时保留“待验”及所缺条件。

| 阶段 / 用例 | 正常入口的验收条件 | 基线状态与实施落点 |
| --- | --- | --- |
| 0 · P0 · A01、A13 | `/music` 和设置显示当前授权的五源状态。开关、切源、刷新和直链不串库，保留原版定义的匿名匹配场景。A→B、A→游客、A 换绑时，另一标签终止旧轮询、播放及写入，已打开的私有路径立刻失效。拒绝绕过受众、禁用名单、写权限、同源头、授权风险确认和配额。 | Halo 描述符、`ResourceRef`、`X-Music-Access-Scope` 已有。固定同一浏览器两账号、同源多标签、绑定撤销与过期票据用例。按访问模型解析权限后才选身份、读缓存和发请求。公开／私有响应头分别确认。 [权限服务](../src/main/java/cn/sky/music/app/MusicAccessService.java) · [前端隔离](../frontstage/folia/adapter/haloPrivacyScope.ts) · [会话撤销](../frontstage/folia/adapter/haloAuthRevocation.ts) |
| 1 · P0 · A02、A03、A08 | `/music/search` 依次搜索曲／专辑／歌单，打开普通、他人公开、自建、私有歌单及歌手页。翻过至少两页，合法空页结束，过滤页仍按上游游标推进，防止停滞／重复。重试中途 429/5xx、切关键词／切源、恢复长队列。未知 ID 正确终止；同 ID 跨源或跨 NAS 保持引用。 | 起点已有同源三类搜索、歌单／专辑目录和单曲取详情。Java 的歌手详情及多 ID 取曲须核接线。工作树新增目录引用映射，仍需证实歌手歌曲／专辑分页和批量还原在页面生效。Halo 搜索联想按来源功能验入口。 [公开路由](../src/main/java/cn/sky/music/app/MusicFrontstageRouter.java) · [适配](../frontstage/folia/adapter/haloSourceAdapter.ts) · [引用映射](../frontstage/folia/adapter/haloProviderResources.ts) |
| 1 · P0 · A04、A05 | 从结果／分享／歌单按正常播放链启动、暂停、拖动、切音质，确认实际音质及续播。试听标明片段、校准歌词起点，在已知区间末端停止，并检查媒体缓存。区间未知时验证上游提供的有限片段。YRC/QRC/KRC 核词时钟、翻译与罗马音对应，LRC／纯音乐有明确结果。5xx／429 按实际退避重试。 | 工作树有 `TRIAL`、试听区间、QRC/KRC 解码及 `?view=timed`。独立验副歌、匹配别名、替代艺人名及可用性、替代曲的适用方法。播放错误区分源拒播与需重绑。小播放器、内嵌 iframe、独立页共用授权。 [试听 UI](../frontstage/folia/adapter/haloTrialPlayback.ts) · [歌词适配](../frontstage/folia/adapter/haloSourceAdapter.ts) · [时轴路由](../src/main/java/cn/sky/music/app/MusicFrontstageRouter.java#L355) |
| 2 · P0 · A06 | `/uc/music`／前台登录窗逐个启用通道验。二维码从开始到资料回读，另外验等待、取消、过期、错扫、拒绝及恢复。短信发送／验证码、密码错、表单及账号退出／换绑、设备重置。QQ MQTT 需同节点收尾及过期清理，HTTP 通道另验。NAS 先选预置服务，密码／API Key 成功与失败分别记录。 | `binding/start / poll / confirm / cancel / unbind`、风险确认、绑定状态、设备重置与 UI 已有。成功需确认个人曲库/资料可读，换绑失败时复核旧号状态，确认成功后撤回旧身份。原版 Web 自检和安全脱敏诊断的 Halo 等价入口需补证或接入。 [登录 UI](../frontstage/folia/adapter/HaloProviderLogin.tsx) · [个人路由](../src/main/java/cn/sky/music/app/MusicUcEndpoint.java#L140) · [服务端通道说明](开发与接口.md#3-内置多音源能力矩阵) |
| 2 · P0 · A07、A14 | 从音源曲库读本人资料、喜欢、歌单、专辑，翻到第二页。喜欢列表中途请求失败时保留已有快照。切号、刷新、空库可区分。N 与飞牛测上游最近播放。飞牛再测封面鉴权和全部歌曲。Subsonic 测本人及公开 Showcase、两库同 ID、实际拖动 `206` 及过期／越权票据拒绝。若测试服务器有转码，另记录音频类型与拖动行为。 | 资料、歌单、喜欢、收藏专辑沿 `/me/{view}`。账号歌单、过滤页与空库核实际续页。网易云和飞牛的上游最近播放由本人 API 提供。Folia Web 的「最近播放」读取浏览器本地历史。Subsonic 的收藏专辑和专辑库分别验证。 [曲库桥](../frontstage/folia/adapter/haloSourceAdapter.ts) · [个人路由](../src/main/java/cn/sky/music/app/MusicUcEndpoint.java) · [媒体代理](../src/main/java/cn/sky/music/app/MediaProxyHandler.java) |
| 3 · P1 · A09 | `/music/explore` 能打开来源正确的公开榜单／推荐卡片，完整显示歌单／专辑／曲目。酷狗分别打开普通歌单、榜单和推荐卡，捕获正确目录分支、标题和页码。刷新、尾页、栏内更多、旧游标失效、局部失败后仍能打开其余栏。 | N/Q/K 有公开块或榜单的 Java 实现。起点 `getFeed` 只取首批。验收时分别记录 feed 游标、栏游标与 Java 内容来源。K 问题复验先用游客普通歌单和榜单，再使用授权账号测完整曲、试听与恢复。 [探索路由](../src/main/java/cn/sky/music/app/MusicFrontstageRouter.java#L218) · [探索适配](../frontstage/folia/adapter/haloSourceAdapter.ts) · [酷狗 Java](../src/main/java/cn/sky/music/provider/kugou/KugouProvider.java) |
| 3 · P1 · A10、A11 | A/B 分别用 N/Q/K 登录打开云盘、各源听歌排行、每日推荐及过去日期。云盘私有曲可按授权播放和读词。FM 滚动取下批，N 切模式／场景和日推风格，Q 试猜你喜欢及推荐偏好。取消不产生写入，经个人同意提交后只变更该账户并回读。 | 起点关闭推荐，`/me/recommendations` 可落到 SPI 空默认。工作树有 N 的日推 Java 覆盖、个人曲库和推荐客户端接缝。N/Q/K 逐项核有效操作声明、真实 Java 覆盖、本人路由、页面消费。云盘和排行虚拟卡、上游最近播放、站点精选使用各自数据源。 [SPI](../src/main/java/cn/sky/music/spi/MusicProvider.java) · [个人适配](../frontstage/folia/adapter/haloProviderLibrary.ts) |
| 3 · P1 · A12 | 用可写本人账户在临时歌单操作，建、加／删曲、喜欢／取消、订阅／取消并在上游 App 与 Web 回读，随后恢复测试数据。自建、喜欢、订阅和 NAS 索引移除的判定分别验。检查重复加删、部分成功、重试、并发及无权用户。 | 起点为粗粒度写门控。工作树增加了 Java 的 Q 专辑订阅、Q/K 歌单订阅与个人适配方法。检查 `subscribeAlbum` 和 `getSubscriptionStatus` 的逐源启用、UC 路由与回读。Subsonic 删除曲目依赖曲目索引，校验普通／重复曲目和越界。公开精选／Showcase 只读。 [写操作路由](../src/main/java/cn/sky/music/app/MusicUcEndpoint.java) · [个人写桥](../frontstage/folia/adapter/haloProviderLibrary.ts) |
| 4 · P0/P2 · A13、A14、A15 | 桌面／手机浏览器跑整链。游客资料留本浏览器，允许后导入本人的歌单与笔记，另设备回读，并验证退出后别人的标签／缓存读不到。本地文件夹歌曲入列和播放，音频不进同步。小播放器 ↔ 独立页续播位置、队列及唯一播放所有权。旧网易云卡片、歌词、直链重定向，来源浏览器直连零 Halo 出站。听歌上报在同意和功能开关存在前保持零请求。 | 复用现有同源配置／资料库同步、媒体所有权和直链逻辑。版号、构建提交及证据分离。逐项记录用户权限、现场样本与实际负向结果。需要上报时另用可关闭、限速、按真实进度的等价路径验证。 [资料库同步](../frontstage/folia/adapter/haloLibrarySync.ts) · [共享播放](../frontstage/folia/adapter/haloDirectAndSession.ts) · [对外契约](开发与接口.md) |

## 复核与交付口径

- **源码**　原版可复核顺序为启动／`FOLIA_BUNDLED_SOURCES` → 平台 `createSource` → 能力适配 → `omni` 与页面。Halo 可复核顺序为路由／账号权限 → Java 覆盖方法 → DTO → 适配器／页面。Java 默认空列表、拒绝默认方法和未接入的方法保留“待接／待验”。`hasMore / nextOffset / total` 用上游计数或续游标核对实际翻页。 [固定注册][boot] · [对齐分页][aligned] · [当前 SPI](../src/main/java/cn/sky/music/spi/MusicProvider.java)
- **Fixture**　隔离样本覆盖拒绝、坏数据、空数组、短页、过滤后空页、过期、并发、跨账号、曲源 ID 与试听边界。现有用例可索引播放器、歌词、QQ/酷狗曲库、NAS 登录、媒体代理与账号隔离。记录 `./gradlew check` 及 `node frontstage/folia/build.mjs --check` 的实际输出和退出状态。测试替身验证协议与映射，真实环境还需下条证据。 [原版 Web 注册测试][web-test] · [Halo Folia 测试](../frontstage/folia/tests/haloAdapter.test.ts) · [Java 用例目录](../src/test/java/cn/sky/music) · [构建说明](构建与发布.md)
- **现场**　按用例、音源、入口和账号类型记录运行环境与结果。登录记录状态变化和资料回读。播放记录实际音质、试听边界、歌词轴和 Range。写操作记录结果、回读与恢复。浏览器内回调按页面行为验收，涉及上游业务的操作另列协议测试与真实请求结果。现场缺样本或缺授权的格保留“待验”，并注明所缺条件。

[commit]: https://github.com/chthollyphile/folia-major/commit/4bae38ec993a0164f44c5515312d8d9444e73cac
[web-reg]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/web/index.ts#L15-L35
[boot]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/bootstrap.tsx#L103-L137
[web-build]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/dev/sources/webSourcePlugin.mjs#L56-L85
[web-env]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/web/foliumWebSource.ts#L101-L125
[registry]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/mods/folium/registries/sources.ts#L93-L135
[contract]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/types/onlineMusic.ts#L378-L1252
[parts]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/mods/folium/registries/sourceAdapter/parts.ts#L143-L185
[adapter]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/mods/folium/registries/sourceAdapter/provider.ts#L55-L130
[cross]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/crossSource.ts#L83-L157
[readiness]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/sourceReadiness.ts#L49-L61
[n-web]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/web/netease.ts#L11-L19
[q-web]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/web/qq.ts#L13-L23
[k-web]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/web/kugou.ts#L14-L24
[n-http]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/netease.ts#L217-L305
[n-local]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseLocalService.ts#L63-L87
[q-http]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqTransport.ts#L569-L648
[q-worker]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/worker/qq.ts#L100-L116
[q-login]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L534-L648
[k-http]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouTransport.ts#L485-L550
[relay]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/lyricProxy.ts#L3-L36
[f-client]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/client/index.ts#L10-L16
[f-main]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/main/index.ts#L12-L58
[f-proto]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/PROTOCOL.md#L7-L46
[f-def]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/client/fnmusicProvider.ts#L273-L349
[f-library]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/client/fnmusicProvider.ts#L174-L242
[f-lyrics]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/fnmusic/client/fnmusicProvider.ts#L245-L269
[nav-http]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/navidromeService.ts#L122-L215
[nav-api]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/navidromeService.ts#L249-L337
[nav-library]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/navidromeService.ts#L339-L561
[nav-media]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/navidromeService.ts#L565-L701
[nav-home]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/home/navidrome/navidromeHomeLibraryDeps.service.ts#L9-L16
[nav-write]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/app/createLibraryMutationPort.ts#L112-L169
[n-songs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L491-L558
[n-map]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L215-L242
[q-search]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqSearch.ts#L75-L185
[q-songs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L1063-L1104
[k-songs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1257-L1315
[n-play]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L543-L619
[q-play]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L402-L498
[k-play]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1314-L1565
[n-lyrics]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L393-L450
[q-lyrics]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqLyricProvider.ts
[k-lyrics]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1567-L1572
[n-cover]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseCovers.ts#L20-L30
[q-cover]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqCovers.ts#L69-L95
[k-cover]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouCovers.ts#L37-L43
[n-auth]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L621-L718
[q-auth]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L1112-L1182
[k-auth]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1574-L1637
[n-library]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L720-L762
[q-library]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L1184-L1192
[k-library]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1639-L1696
[n-catalog]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L765-L858
[q-catalog]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqProvider.ts#L1193-L1207
[k-catalog]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1697-L1829
[n-private]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L740-L786
[q-cloud]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqLists.ts#L122-L157
[q-rank]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqListeningRank.ts
[k-private]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1681-L1720
[n-explore]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseExplore.ts#L499-L578
[q-explore]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqExplore.ts#L456-L499
[n-recs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L860-L927
[q-recs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqRecommendations.ts#L24-L196
[k-recs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1830-L1888
[n-fm]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseFmCatalog.ts
[q-prefs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqPreferences.ts#L90-L150
[n-writes]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseProvider.ts#L929-L950
[q-writes]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqMutations.ts#L29-L170
[k-writes]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/kugou/core/kugouProvider.ts#L1889-L2039
[search-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/stores/useSearchNavigationStore.ts
[metadata-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/components/song-notes/songNotesFileIo.ts#L160-L183
[omni-batch]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/omni.ts#L1233-L1287
[refs]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/catalogRefs.ts#L93-L174
[preview]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/types/onlineMusic.ts#L130-L148
[preview-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/components/app/playback/source/previewNotice.ts#L28-L56
[account-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/account/providerAccountController.service.ts#L385-L432
[login-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/components/login/window/FormLogin.tsx
[account-read]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/account/accountRead.ts#L328-L405
[collection-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/collection/resource/onlineCollectionResource.service.ts
[artist-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/artist/artistResource.service.ts#L108-L157
[explore-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/stores/useExploreFeedStore.ts#L94-L198
[explore-contract]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/types/onlineMusic.ts#L1069-L1134
[radio-home]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/home/online/onlineHomeFeeds.service.ts#L138-L157
[history-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/collection/mutations/collectionMutations.service.ts#L319-L339
[fm-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/hooks/usePersonalFmModeController.ts#L116-L148
[pref-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/components/recommendationPreferences/useRecommendationPreferencesStore.ts#L66-L124
[mut-page]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/library/core/collection/mutations/collectionMutations.service.ts#L286-L432
[report-gate]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/playbackReportGate.ts#L46-L112
[report-ui]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/components/modal/settings/pages/IntegrationPage.tsx#L35-L73
[raw-entry]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/mods/folium/platformRaw.ts#L94-L198
[aligned]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/src/services/onlineMusic/alignedPages.ts#L20-L55
[web-test]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/test/unit/onlineMusic/webSources.test.ts
[q-preview]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/qq/core/qqPreview.ts
[n-raw]: https://github.com/chthollyphile/folia-major/blob/4bae38ec993a0164f44c5515312d8d9444e73cac/sources/netease/core/neteaseRaw.ts#L195-L204
