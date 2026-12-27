# 安卓客户端

按用户要求参考 /home/jimxl/projects/Daily 的框架与结构；未修改 Daily，未复制业务代码或签名配置。

## 结构
- app/src/main/kotlin/local/abu/：安卓入口与 ui/ 界面。
- shared/src/commonMain/：跨平台数据与网络逻辑（Ktor）。
- shared/src/androidMain/：平台 HTTP 引擎（OkHttp）。
- shared/src/commonTest/：共享逻辑测试。
- gradle/libs.versions.toml：集中版本管理；Gradle Wrapper 固定版本。

与 Daily 对齐：Kotlin Multiplatform 2.4.21、Compose Multiplatform 1.12.2、Material3 1.9.0、
AGP 9.5.0、Gradle 9.6.0、Ktor 3.6.1，JVM 17 字节码，构建使用 JDK 21。
compile SDK 37、target SDK 36、min SDK 26。
保留 Daily 的 AGP 兼容选项 android.builtInKotlin=false 与 android.newDsl=false。
不提前引入未使用的 Koin、SQLDelight、模型 SDK 和业务模块；需要时沿用 Daily 的分层方式。

## 已实现
- 首次启动展示布灵主题的家庭服务连接与账号登录/注册入口（沿用 `docs/assets/abu-design-dark.png` 与 `abu-design-light.png` 的角色、字阶、留白与深浅配色，支持页顶快速切换深浅主题；软键盘弹起时头部自动收紧，错误提示与主提交按钮固定在键盘上方无须滚动即可直接点击，上方表单区在小屏下仍保持完整可滚动）。
- 共享层 `AuthClient` 接入家庭账号协议：`POST /api/auth/register`（201）、`POST /api/auth/login`（200）、`GET /api/auth/me`（200）和 `POST /api/auth/logout`（204/401）。账号名客户端 trim + 小写校验（3–32 位 `[a-z0-9_-]`），密码按 8–128 UTF-8 字节校验且不 trim；密码与邀请码默认掩码输入且永不持久化到本机。
- 会话凭证通过 `AndroidKeyStore` AES-GCM 加密保存，冷启动自动调用 `/api/auth/me` 恢复会话：200 直接进入对话，401 清除失效凭证并返回登录页提示重新登录（保留服务地址和账号名），服务暂不可达时保留凭证并提供可恢复的重试/切换入口。
- 切换服务地址、切换账号、退出登录或 401 失效时，立即取消在途会话协程并清空前一位成员的机器人、聊天会话、任务、草稿及本地小程序缓存，避免异步旧结果回填。
- 正式版（Release）强制 `https://` 且不放宽明文安全策略；Debug 沿用 `debug_network_security.xml`。原有 `ABU_DEV_TOKEN` 仅保留在折叠的「开发者令牌兼容入口/选项」中，不向家庭成员主流程暴露。
- 底栏固定为「对话」「小程序」「设置」三项。家庭账号可从聊天输入框上方或右上角更多操作进入「任务与网页监控」，返回后继续原对话。设置页展示当前账号身份（`@username`）、服务地址、连通检查、退出/换号和深浅外观切换。
- 聊天前台同步当前角色的会话目录和活动会话。列表和「历史」提示未读；打开对话并看到最新消息才同步已读，翻看旧消息、搜索和列表预览不确认。回到前台重新对齐，不自动重发本机待确认消息。旧服务继续使用原历史刷新流程。
- 小程序保留内置个人待办和生成应用入口。Reading Log Final V3 曾在指定 Android 设备实测真实生成、安装、保存、更新和回退。费用记录、习惯打卡及显式修复均有合成夹具证据。改进提示后，费用记录和习惯打卡在 Go 与断网隔离的 Chromium 环境中各一次真实生成成功。首次真实修复请求因上游截断失败，Android 本轮真机验收仍待完成。详见[阅读记录实测](../docs/generated-apps.md#本轮真实验收)、[当前验证范围](../docs/roadmap.md#当前验证)及[费用记录与习惯打卡隔离验收](../docs/generated-apps.md#费用记录与习惯打卡隔离验收)。
- 健康检查、认证、聊天、角色、任务与小程序共用 Compose 容器管理的 HTTP 客户端，不跟随重定向，连接和请求有超时。

### 布灵外观
- 设置 → 外观可选择跟随系统（默认）、浅色或深色，重开仍保留。对话列表默认只有阿布，点「新建角色」可选用五款布灵头像，长按角色行可编辑。搜索支持角色、已加载的历史消息和附件名称，取消时清除筛选。点整行直接进入该角色当前对话，点顶栏名称或「历史」可切换会话、新建、改名或删除非默认会话。
- 聊天支持多行输入，点发送才提交。点输入框左侧加号可附加材料、切换定时提醒或使用其他工具。平板限制正文宽度；窄屏可横向滑动宽表格，短屏上输入框上方的提示和工具区可上下滚动。
- 系统关闭动画时不播放布灵动效。布灵双主题、原生输入法、头像动效和待办 v3 已在指定设备 Android 16（API 36）、WebView 133 通过独立实机验收，包含断网恢复、重试保留、前后台轨迹和旧缓存兼容。其他设备与生产发布不在已验范围。批准稿不是实拍。

### 使用多角色
- 角色名称最多 40 Unicode 字符，职责说明最多 4000 字符，共 32 个角色（含阿布）。未确认的创建使用原表单重试。编辑有并发冲突时先刷新并核对远端修订，再决定是否提交原草稿。
- 家庭账号模式下，角色、对话历史、任务和小程序数据按登录账号独立隔离，切换地址/账号、退出登录或 401 失效时同步清空本地草稿与小程序缓存；兼容保留的旧开发令牌模式仅按令牌会话划分，不等同于多用户生产权限隔离。旧记录仍属于阿布。多角色改版已通过指定设备上的独立验收；固定待办不随角色切换。

### 查找和导出聊天记录

- 对话右上角更多菜单 → 全历史搜索。默认查当前会话，可改为该角色全部会话或切换角色，日期使用手机时区，结束日期不计入。点结果才按身份、角色、会话及消息 ID 读取原文。已加载消息和材料名仍可用原搜索入口查找，旧服务缺少全历史端点时会明确提示。
- 更多菜单 → 查看早期摘要。默认收起，打开时读取当前会话的服务端摘录，全程只读且无需调用模型。关闭或切换会话后不会显示迟到的结果。
- 更多菜单 → 导出当前会话。确认后通过系统文件选择器选设备中的保存位置，生成从新到旧的 UTF-8 文本。导出复用服务的历史分页，包含正文、回复、时间和来源。每条消息按文档分页读取，只写入已引用的段落，来源删除或定位变化时会标明不可用。原始附件保留服务提供的材料名。导出会省略普通凭证、文档选择回执和浏览接管凭证，并遮蔽正文中出现的当前凭证。历史允许并发编辑，分页读取期间可能发生变化。

### 文档和知识库

- 文档入口支持上传 TXT、Markdown、CSV、DOCX 和可完整提取文字的整本 PDF。原有附件入口仍可选 PDF 单页。整本 PDF 无法提取时会显示服务原因，导入上限 4 MiB，每份解析正文最多 256 KiB、512 段。
- 从当前会话与个人库合选 1–4 份文档，调整顺序后选择关键词问答、全文总结或至少两份的全文比较。问答逐份匹配，每份最多 6 段。总结及比较使用各份全部解析段落，总量上限 524288 码点和 198 条材料消息。所选模型可能有更低的上下文限制，长文也可能增加费用。
- 预览按文档显示实际入选的段落和 PDF 页码。逐份确认后才发送给预览中的角色、会话和模型。更改选择、顺序、问题或目标须重新预览。历史来源按文档分组，点击按原范围回看单段。旧服务仍可通过打开单篇文档使用原问答／总结入口。

### 续接回复、自动查询和每日网页监控
- 普通回复由服务端续接，切换对话或关掉手机不会取消该轮。自动查询例外：服务端检测到断线会停止外部访问。重开原对话会按账号、角色和会话读取服务端进度，不自动重新生成。点停止会针对当前轮次请求取消；上游可能已经计费。服务端重启后保留已写入片段，需明确重试。
- 输入框上方「自动查询」默认关。开启后，普通新消息可由模型选择检索本角色近期普通对话，或用原问题中的词句搜索和匿名读取白名单公开网页。两类资料不在同一轮混用。可查看实际步骤、点来源确认后在系统浏览器中核对。该模式可能产生多次模型调用，请勿放入敏感词句。引用、附件、提醒、记忆指令不自动联网。
- 聊天步骤会区分 HTTP 直读、Chromium 渲染、Google 搜索与主动浏览。在[浏览器配置](../docs/browser.md)允许时，可试「浏览 https://go.dev/blog/ 并比较两篇文章」或「看看 https://books.toscrape.com/ 上两本书的详情」。后者是演示书店，不是真实交易报价。AI 可选择翻页、看详情和返回，不会填表、登录、下单或付款。
- 遇到验证或不支持的主动浏览，点最新消息下的「人工接管」，核对域名后点「在专属浏览器打开接管目标」。手动完成后返回同一聊天，点「已处理，确认匿名重试」，或「取消接管」。10 分钟内有效。只复查原公开目标，登录信息不会给模型；因登录或验证码仍无法匿名访问时会再次提示。取消不关闭个人浏览器，如需退出请手动关闭。
- 家庭账号：从聊天点「任务与网页监控」→「新建计划」→「每天监控公开网页变化」。填写固定 HTTPS 网址、时间、时区和分析范围，核对后点「确认并启用」。首次成功建立基线，此后不变不调用模型、不发消息；有变化才将前后页面摘录和范围交给默认模型，发回原会话。比较标题与正文开头 2000 字，动态内容也可能触发变化。
- 登录页、验证码或失败不会覆盖基线。每天仅执行一次，连续三次失败自动暂停；授权变化需核对权限并重建。可在计划里暂停、恢复或删除。手机关机不影响服务器执行。通知需开启并授予权限，由现有 WorkManager 定期拉取，受系统省电和网络影响，不是即时推送。

### 使用任务页
- 进入任务页或返回前台会读取后台记录，也可手动刷新。从聊天进入时按当前角色和会话筛选，可切换到无会话归属的历史任务；取消和重新执行沿用该任务原角色。单次任务最多 4000 个 Unicode 字符；最多保留 200 条任务。
- 展开任务可查看正文、结果或错误。排队中和执行中的任务可以取消；取消不保证远端停止计算或计费。失败、中断或取消后，可明确重新执行：新建一条任务，旧记录不变。
- 提交前将原编号与正文保存到应用私有目录。重开后在同一服务、身份、角色和会话可点“查证原任务”，或手动重试原编号及原文。查不到时保持待确认，放弃本机记录前需确认。
- 状态切页保留。关闭 APP 不会停止已提交的任务，但 Go 后台须继续运行。家庭账号会话凭证经 `AndroidKeyStore` 加密保存，重开 APP 自动校验 `/api/auth/me` 恢复登录并读取已保存任务。恢复登录和查看记录不会自动提交任务。

### 小程序生成失败后的修复

- 在失败草稿页按需查看固定中文原因。只有确认「修复生成结果（再次请求 AI）」才会提交；修复沿用原需求、角色和基版本，可能产生模型费用。随后仍需预览和确认资源。
- 回执丢失时，在原草稿重新查看原因并明确重试，复用同一个任务编号。可继续使用手动编辑原需求入口，旧服务缺少专用修复时会显示提示。

### 使用个人待办
- 登录家庭账号（或在调试兼容模式使用开发令牌），从“小程序 → 个人待办”打开。首次下载页面并读取确认快照需要联网。已有校验通过的页面资源和确认快照后，可离线查看，也可在原生兼容编辑器中新增、修改、勾选或删除，把修改留在本机草稿。
- 已安装的生成小程序也可在有确认快照时通过「原生离线编辑」维护草稿。断网冷启动时，曾验证的家庭账号可在恢复页打开同一身份缓存的小程序。明确失效的会话不会展示缓存。详见[生成小程序的离线与确认流程](../docs/generated-apps.md#android-共享与原生接入)。
- 联网并通过账号验证后，手动刷新并确认同步本机草稿。修订冲突时对照基准、本机和服务端版本，再决定保留或合并。未确认的写入须先刷新再手动重试。缓存隔离、离线续编、冷重启、显式同步和冲突合并已用本地夹具回归，当前构建的真机断网与恢复仍待验。
- 在个人待办页顶版本菜单下载或切换 v1/v2/v3。首次联网默认 v3，已有版本保留原选择。资源回退不回退数据。详见[小程序协议](../miniapps/README.md)。

## 构建
```sh
cd android
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME="$HOME/Android/Sdk"
./gradlew --no-daemon :shared:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug
python3 app/src/test/verify-ui-mode.py
```

APK：`app/build/outputs/apk/debug/app-debug.apk`（测试包，包名 `local.abu.debug`）；
未注入签名材料时的正式包为 `app/build/outputs/apk/release/app-release-unsigned.apk`；
注入签名材料后为已签名的 `app/build/outputs/apk/release/app-release.apk`。
版本号、签名与发布规则见下文“版本、签名与发布”。
Lint 仍有仓库既有警告（依赖、target SDK、图标、备份规则等），第三方 lifecycle Lint 检查因 API 不兼容而跳过。

## 版本、签名与发布

### 安装形态与包名
- 正式包：`applicationId = local.abu`，桌面名称 `Abu`，只由发布流程用固定正式证书签名。
- 测试包：Debug 构建使用 `applicationIdSuffix = ".debug"`（`local.abu.debug`），桌面名称 `Abu 测试版`，用调试证书签名。
- 两者 applicationId 不同，可同时安装、互不覆盖本地数据。此前以 `local.abu` 装过的测试包不会被新的测试包或正式包覆盖；要换成新包需先按需备份并卸载原安装（卸载会清掉该包本地数据）。这是有意隔离，不是缺陷。
- 小程序资源、WebView 白名单、分享 Intent、通知和 WorkManager 都不依赖固定 applicationId；Manifest 的 authority 与 taskAffinity 跟随 `${applicationId}`。`python3 app/src/test/verify-ui-mode.py` 会核对 Debug/Release 打包清单的包名与 Activity 约定。

### 版本号规则
- 两条渠道共用一个只增序列，由 `scripts/ci_release.py` 从 main first-parent 提交序号推导：
  `versionCode = 序号 × 2`（测试版 `commit`），同一提交的正式版再加 1（`序号 × 2 + 1`）。
  因此「同提交的正式版」高于「同提交的测试版」，且下一提交的测试版高于上一提交的正式版，不会出现降级。
- `versionName`：正式版就是 `android/app/build.gradle.kts` 里的 `MAJOR.MINOR.PATCH`（必须与 Tag 完全一致）；
  测试版由脚本生成为 `X.Y.Z-commit.<versionCode>`。本地开发不传属性时仍是 `versionCode = 1` /
  `versionName = "0.1.0-dev"`，但 `-dev` 不会被当成发布基线。
- 发布 Tag 必须严格为 `vMAJOR.MINOR.PATCH`，指向 main 历史中的提交，且与本仓库 versionName 完全一致。
- 正式版基线只读元数据，并用同一个 Release 的资产元数据对账：除 `update.json` 外，该发行还必须有且只有一个 APK 资产，
  名字等于 `apkName`、`size` 与 `sha256` 与 `update.json` 一致（用 GitHub 资产的 `digest` 字段，不下载历史 APK）；
  读不到 Release 列表、缺少或解析不了 `update.json`、缺 APK 资产/多 APK 资产/名或大小或 digest 不符、渠道标记不对，
  都直接失败，不会把错误当成空基线。
- 版本号只在构建时注入（`-PabuVersionCode` / `-PabuVersionName` / `-PabuVersionChannel`），不写回 git。

### 每次推送的只读构建与 main 投递渠道
每次分支 push（该次推送的头提交）或手动运行 [CI](../.github/workflows/ci.yml) 都执行只读构建。
Android 与后端使用 [checks.yml](../.github/workflows/checks.yml)，桌面端并行构建。各平台下载包名称、校验和及安装说明见[每次推送的构建包](../docs/ci-builds.md)。
原有内部 Artifact `abu-debug-apk` 和 `abu-backend-linux-amd64` 同时保留，供联合渠道复用。
只有 main push 且 Android 与后端检查通过后才会投递 `android-test`；签名渠道还须显式开启。手动运行不投递。

1. `test-and-package`（调用只读 `checks.yml`）：后端 build/vet/race、`python3 -m unittest discover -s scripts`（发布脚本 + 工作流静态契约 +
   合成 GitHub 链路）、安卓单测、Debug/Release 构建、Lint、`python3 app/src/test/verify-ui-mode.py`（含更新安装契约）；
   通过后上传 `abu-debug-apk`，解压即得到可安装的 `app-debug.apk`（`local.abu.debug`，名称“Abu 测试版”）。
2. `commit-build`（仅 main push 且 `ABU_COMMIT_CHANNEL_ENABLED=true`）：分配测试版 versionCode/versionName，用**同一固定正式证书**签名构建，
   校验包名/版本/非 debuggable/安装权限/单签名证书后产出 `dist/`（APK + `update.json`）。
3. `publish-commit-build`（签名渠道开启且签名构建通过）：把资产发到固定 Tag `commit-build` 的预发行，
   只升不降（候选 versionCode 低于已有最高成对版本就整次跳过），并 `--latest=false`。
   每版资产不可变：先传 `Abu-commit-<code>.apk`，再传 `update-<code>.json`，都不用 `--clobber`；
   任一上传中断时上一对资产仍然完整可用，下一次运行核对同名资产内容一致后继续收尾（不覆盖已被引用的文件），
   发布成功后只保留当前与上一版这一对资产（只动本应用命名的文件）。正式版仍用固定的 `update.json`。
   Tag 发布复用本流程时 ref 是 Tag，这两个 job 不会执行。

4. `publish-test-apk`（同样只在 push 到 refs/heads/main 且上游成功时运行）：
   下载本次 run 的 `abu-debug-apk` 与 `abu-backend-linux-amd64` 两个 Actions 工件（同一 run），
   分别严格校验 Debug 测试包和后端 ELF/`SHA256SUMS` 后，一起投到固定**公共预发行**
   `android-test`（标题「Abu 测试版」，永久预发布、不占 latest）。资产名包含 run 与提交：
   `Abu-Android-Test-b<run_number>-r<attempt>.apk`（b 是 CI 构建号，不是 App 版本号）与
   `Abu-Server-Linux-x86_64-Test-b<run_number>-r<attempt>.tar.gz`（只含 `abu-linux-amd64` 与 `SHA256SUMS`）。**首发**用一次
   `gh release create android-test <APK> <tar.gz> --repo … --target <本次 SHA> --prerelease --latest=false`
   同时创建发行、附带资产并发布（GitHub 侧内部先建草稿再发布），因此不依赖“创建后重新读到草稿”——
   Actions token 按 tag 或列表立即读取刚建的草稿可能看不到（真实 CI 曾因此失败）。
   **已存在的预发行**只追加不可覆盖的版本化资产（同名资产内容一致才跳过），上传成功后才把说明里的
   下载链接（顶部两条：APK 与后端归档）换成本次资产；任一件上传失败都不改说明，继续指向上一次的可用链接。
   **只保留最新一对资产**：两件都上传成功且说明已更新之后，脚本会重读公开的 `android-test` 逐项核对：
   公开发行 id 必须等于本次上传/编辑用的 `release.id`；`draft` 必须显式为 `false`、
   `prerelease` 必须显式为 `true`（字段缺失也算不符）；说明**顶部两条链接**必须逐字符等于
   `[下载最新测试 APK](https://github.com/…/releases/download/android-test/<资产名>)`（与生成说明同一来源）；
   两件资产各自同名且唯一，且 `state=uploaded`、`size` 精确一致、`digest` 等于 `sha256:<对应本地文件 sha256>`。
   任一字段缺失或不符、id 变了、说明仍是旧的，都保留旧包并非零退出（可幂等重跑）。
   核对通过后才用这份已验证的资产列表（不再重查同列表）删除命名符合上述两种格式、且 run/attempt 严格早于本次的旧资产
   （旧 APK-only 组也会被替换）；当前一对、更高并行构建、未知命名、其它 Release/Tag 一律不动。不使用 `--clobber`。
   首次发布没有旧资产时无需清扫；本渠道的 Releases 资产与 Actions 工件是两份独立产物（工件仍各自保留），
   清理只作用于 `android-test` 内的本渠道资产，不涉及 `commit-build` 与正式发行。
   若能看到同名草稿（例如上次中断留下的）会补传资产并发布；创建报错且本 token 看不到可恢复的预发行时
   明确失败，不假装成功。可下载：`gh release download android-test`。
   下载与校验：`gh release download android-test` 会同时取到 APK 与 `*.tar.gz`；APK 直接安装；
   后端归档 `tar -xzf` 后得到 `abu-linux-amd64` 与 `SHA256SUMS`，
   先 `sha256sum -c SHA256SUMS` 再 `chmod +x abu-linux-amd64` 才能运行（见 `docs/backend-build.md`）。
   说明页顶部两条即这两个文件的下载按钮；下面「本次更新」「文件说明」「构建记录」写清改动范围、每个文件用途和构建号/源码链接。
   改动摘要把旧说明里的源提交当作上一个成功版本，与本次提交做 `gh api compare`；查不到就回退到完整比较链接，不影响发布。
   投递前会读一次 main HEAD：只有本次提交仍是 main 时才更新入口，旧 run 重跑不会覆盖更新的测试入口；
   若同名 `android-test` 不是预发行，或 Tag 已存在却指向别的提交，直接失败，不覆盖、不移动已有 ref。
   该 job 不读任何签名秘密，也不看 `ABU_COMMIT_CHANNEL_ENABLED`。

Debug 测试包、`android-test` 公共预发行和提交构建包是三件不同的事：`android-test` 是给测试者下载的
调试签名包（`local.abu.debug`），只来自 CI 已验证产物，不参与应用内更新；`commit-build` 是正式包名、
正式证书的签名测试渠道（上面第 2、3 步）；正式渠道仍只在 `vX.Y.Z` Tag 上发布。

**当前状态与上线闸门**：设置页的“应用更新”入口还没有接线，所以签名测试渠道默认**关闭**——只有仓库变量
`ABU_COMMIT_CHANNEL_ENABLED` 设为 `true`（且是普通 main push）时，`commit-build` /
`publish-commit-build` 才会签名并发布 `commit-build` 预发行；未配置该变量时普通 CI 照常跑全量检查，
并照常上传独立的 `abu-debug-apk`（`local.abu.debug`，不参与更新渠道）。本次提交不设置该变量、不改远端，
批准上线后再由有权限的人启用。正式版本仍只由 `vX.Y.Z` Tag 触发，行为不变。

### 正式发布流程（由有权限的人操作）
1. 在 main 上把 `versionName` 改成正式版本 `MAJOR.MINOR.PATCH`（不要再手改 `versionCode`），提交推送并等 CI 通过。
2. 推严格格式的 Tag，例如 `git tag v0.1.0 && git push origin v0.1.0`。没有其它发布入口，不接受 PR 或非 Tag 触发。
3. `.github/workflows/android-release.yml` 依次执行：
   - `validate`：Tag 格式、Tag 提交 == 检出提交、Tag 提交属于 main 历史（`gh api compare`）、分配正式版 versionCode
     （`prepare --channel stable --tag "$TAG"`，versionName 必须恰好等于 Tag）、核对已发布正式版的 `update.json` 基线；
   - `checks`：复用只读 `checks.yml` 全量门槛（不传 `secrets`、不上传 Debug 包）；
   - `build`：只用固定正式证书签名构建，校验包名 `local.abu`、versionName/versionCode、非 debuggable、
     `REQUEST_INSTALL_PACKAGES` 存在、签名者恰好 1 个且证书 SHA-256 等于 `ABU_RELEASE_CERT_SHA256`（即仓库内固定证书）；
   - `publish`：用 `gh release create --verify-tag` 只认已存在的 Tag（不自动创建、不移动正式 Tag），
     先建 draft Release，再上传 APK 与 `update.json`，最后才 `--draft=false` 并决定是否 `--latest`；
     已有同名发行时：内容完全相同视为已发布（幂等重跑不写入），内容不同直接失败，绝不覆盖。
4. 两条渠道共用 `.github/actions/build-signed-apk`，签名、校验与 `update.json` 只有一份实现。

### 发布期间的一致性边界
- 流程在签名前、发布前各核一次同一提交 SHA，并给 `gh release create` 加 `--verify-tag`，只发布已存在的 Tag。
- 但“核对”与“GitHub 发布”不是原子操作：同一个 Tag 不得并发移动，也不得复用给新提交。未配置服务器侧不可移动 Tag 规则时，不保证原子性。
- 不创建、不调整 GitHub 规则集、Tag 保护或分支保护（未经授权）。需要更强保证时有权限的人另行决定，不在本仓库工作流里做。
- `concurrency` 只串行化本工作流的发布 job，不阻止其他人移动或删除 Tag。

### 签名材料与续用风险
- 仓库 Actions secrets：`ABU_RELEASE_KEYSTORE_BASE64`（PKCS12 密钥库 base64）与 `ABU_RELEASE_KEYSTORE_PASSWORD`（store 与 key 同口令，别名固定 `abu-release`），只有发布 job 读取；普通 CI 不映射。
- 仓库 Actions variable：`ABU_RELEASE_CERT_SHA256`，为正式证书的公开 SHA-256 指纹（小写、无冒号）。证书变化必须同步更新，否则发布直接失败。
- 密钥只在 runner 临时目录落盘（`umask 077`），签名后立即删除；不进仓库、不进缓存、不打印内容。
- 未注入这两个环境变量时（本地构建、普通 CI）只产出未签名包，不会用 Debug 证书兜底。
- 密钥库与口令必须离线备份。丢失后无法签发可覆盖升级的 APK：只能换新证书，用户须卸载重装并丢本地数据，同时要更新 `ABU_RELEASE_CERT_SHA256` 与本文档。
- 同一证书指纹是可升级的前提。仓库里只允许这一条应用内更新链路，不要添加第二个更新器、老密钥副本或额外签名通道；两条渠道必须使用同一证书。轮换证书属于破坏性变更：先在 Release 说明中提示卸载重装，再改 secrets/variable 与 `local/abu/update/UpdateProtocol.kt` 里的固定指纹（`scripts/test_ci_release.py` 会核对两处一致）。

### 本地带签名验证（可选）
```sh
cd android
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME="$HOME/Android/Sdk"
export ABU_RELEASE_KEYSTORE_FILE=/path/to/abu-release.p12
export ABU_RELEASE_KEYSTORE_PASSWORD=******
export ABU_RELEASE_CERT_SHA256=<正式证书的 SHA-256>
./gradlew --no-daemon :app:assembleRelease -PabuVersionCode=2301 \
  -PabuVersionName=0.1.0 -PabuVersionChannel=stable
python3 ../scripts/ci_release.py verify-apk \
  --apk app/build/outputs/apk/release/app-release.apk --folder ../dist
"$ANDROID_HOME/build-tools/37.0.0/aapt2" dump badging app/build/outputs/apk/release/app-release.apk
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
```

家庭账号入口与隔离切片已完成 Ktor `MockEngine` 单测、状态/隔离单测、Debug/Release 构建、Lint 与 Manifest 校验，并在指定设备 `192.168.2.138:5556`（Android 16 / API 36）使用 Debug 构建对接真实 Go 后端通过双账号注册/登录、私有机器人、真实模型回复、进程重启恢复、换号隔离及深浅双主题键盘/提示验收；正式版（Release）对接家庭正式受信 HTTPS 证书环境的实机联调尚未实测。

## 应用内更新

在「设置 → 应用更新」查看当前版本和安装来源，选择渠道、设置前台自动检查或手动检查。登录页也可进入。发现新版时会显示轻提示，用户自行选择下载、取消或安装。系统许可开启后，返回更新页再主动点安装并完成系统确认。详见[更新操作入口](../docs/plans/android-app-updates.md#android-操作入口)。

### 渠道
- `stable`：GitHub `SatoriTours/abu` 的最新正式发行（`releases/latest`，draft 与预发行都不算）。
- `commit`：固定 Tag `commit-build` 的滚动预发行（每次 main push 替换；只保留当前与上一版的成对资产）。
- 首发中断会留下草稿：GitHub 的“按 Tag 查发行”只返回已发布发行，草稿只能从发行列表（含草稿）里找；
  草稿还没有 Tag 时发布端只更新草稿的 `target_commitish`，已发布后才移动滚动 Tag。客户端只认已发布发行，草稿期间显示“还没有可用版本”。
- 渠道与自动检查开关持久化在 `app_updates` SharedPreferences；切换渠道立即生效，并作废在途检查/下载结果。

### 协议（update.json，schema = 1）
字段固定为 `schema`、`channel`、`versionCode`、`versionName`、`commitSha`（40 位小写 hex）、
`packageName`（`local.abu`）、`apkName`、`size`、`sha256`（64 位小写 hex）；字段集合严格相等，多一个少一个都拒绝。
`apkName` 由渠道与版本唯一决定：正式版 `Abu-vX.Y.Z.apk`、测试版 `Abu-commit-<versionCode>.apk`。
客户端走两步，都不接受任意 URL：
1. 取发行索引 `https://api.github.com/repos/SatoriTours/abu/releases/{latest|tags/commit-build}`，要求 draft=false、
   正式渠道 prerelease=false、测试渠道 prerelease=true、Tag 形如 `vX.Y.Z` / `commit-build`，
   并在资产列表中按预期文件名定位 `update.json`；
2. 元数据文件名：正式版固定 `update.json`，测试版是每版唯一的 `update-<versionCode>.json`；
   测试渠道只在 `update-<code>.json` 与 `Abu-commit-<code>.apk` 成对存在、地址都指向
   `https://github.com/SatoriTours/abu/releases/download/commit-build/<文件名>` 时才算可用版本，
   取其中 code 最高的一对（不认旧的 `update.json`、不认未配对的半成品）；没有成对资产就当作“该渠道还没有可用版本”。
   最后校验元数据里的 `versionCode` 与所选 code 一致、`apkName` 资产存在且 `size` 一致。
任何一跳重定向都要重新校验主机与路径（只允许 `api.github.com`、`github.com` 与 GitHub 资产 CDN）。

### 客户端行为（app/src/main/kotlin/local/abu/update/）
- 只在 App 前台且开关打开时自动检查：成功 6 小时节流，失败从 15 分钟起翻倍、上限 2 小时；手动检查不受节流限制。
- 检查/下载有超时与字节上限（元数据 64 KiB、APK 256 MiB，发布脚本与客户端同一上限），下载流式写入应用私有
  `cache/update`，有进度、可取消。下载分两步：先写“本次请求唯一所有”的临时文件（`File.createTempFile`）
  并核对长度与 SHA-256，再由控制器在“仍持有当前代数”的同一短临界区里原子改名成成品；失败/取消（包括卡在 EOF 读取时取消）
  只删自己的临时文件，不轮扫、不删除其它临时文件或成品，因此旧下载不会破坏新下载，也不会留下可安装的残留。
- 检查结果、下载进度/完成、失败与节流记录都在同一把锁内和代数（generation）一起提交：切换渠道或取消后，
  已经跑起来的旧请求即使迟到，也不会改写新渠道的状态、节流或待安装结果。
- 安装前核对：包名、versionCode/versionName 与 `update.json` 一致、签名者恰好 1 个且等于固定证书指纹、
  已安装包证书同样是固定证书、版本必须更高（防降级）。任一不符就拒绝，不进入系统安装。
- APK 只经 `FileProvider`（`local.abu.update.fileprovider`，仅暴露 `cache/update/`）以一次性读权限交给系统安装器；
  系统未允许“安装未知来源应用”时只打开本应用的设置页，用户回来后再主动触发安装。
- 校验失败、取消、渠道切换都会删除半成品；不使用 WebView、不持有家庭令牌、不连 Abu Go，也不在后台静默下载或安装。
- Debug 测试包（`local.abu.debug`）不声明 `REQUEST_INSTALL_PACKAGES`、不带 FileProvider、`ABU_UPDATER_ENABLED=false`，
  控制器拒绝下载与安装；`python3 app/src/test/verify-ui-mode.py` 会核对这条边界。

### 已验与未验
- 已验（本地）：`scripts/` 下 88 个用例（发布脚本、工作流静态契约、假 gh 合成链路，含两页分页、
  “元数据上传中断后旧一对仍可用、下一轮恢复”、首发中断后从草稿续发、草稿无 Tag 不 PATCH ref、
  历史 APK 资产 digest 不符拒发）、安卓更新模块单测（含 256 MiB 双边界、迟到回调、EOF 取消和调度器窗口内取消）、
  打包清单更新安装契约、真实签名 APK 的包名/版本/安装权限/单签名证书检查（临时自签证书），并确认
  `verify-apk` 会拒绝非固定证书的 APK。
- 当前接入已通过 Android 单测、Debug 与未签名 Release 构建、Lint 和安装权限清单检查。前台检查取消、权限设置打不开和系统安装器启动失败均有本地夹具覆盖。
- 现场待验：固定设备的双主题与窄屏显示、渠道切换、下载与系统安装确认，以及真实 GitHub API/CDN 和两个发布渠道。

## 本机开发连接

后续安卓测试固定使用用户指定的 `adb connect 192.168.2.138:5556`，每条设备命令显式指定 `-s 192.168.2.138:5556`。只有用户明确要求才可更换地址；连接失败时报告，不自动选择其他在线设备。历史证据中的其他地址仅为当时记录。
开发时沿用本机运行的 Abu 服务和 Debug APP 里已保存的连接。先检查该地址的 `/healthz`。已登录时，在「设置 → 服务器连接」核对地址，再打开对话确认历史消息能加载。首次连接时，在登录页点击「测试连接」。局域网直连时无需端口转发。

断线测试使用独立的本机测试连接，保留手机 Wi-Fi、无线调试和现有服务。在 `android/` 下运行 `./gradlew :app:testDebugUnitTest --tests local.abu.ChatLoopbackRecoveryTest` 可检查发送回执丢失、停止生成和失败重试。该测试在本机模拟服务端响应，不调用真实模型。

如果本机还没有服务，可在 `backend/` 运行 `go run ./cmd/abu`。默认只监听本机回环地址，此时在已授权设备上执行 `adb -s 192.168.2.138:5556 reverse tcp:8080 tcp:8080`，Debug APP 使用 `http://127.0.0.1:8080`。测试结束只移除本次创建且不再使用的转发和临时服务。
Debug 构建允许本机回环与局域网 HTTP 便于开发调试；Release 构建强制 `https://` 且移除明文网络配置（家庭正式受信 HTTPS 部署与实机联调尚未实测）。

最新聊天联调：已在授权设备发送并显示真实回复，重启后恢复历史通过；详见 ../docs/model-adapter.md。
