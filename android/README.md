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
- 对话、任务、小程序、设置使用固定底栏；对话详情与待办内页使用各自返回入口。设置页展示当前账号身份（`@username`）、服务地址、连通检查、退出/换号和深浅外观切换。
- 聊天支持真实模型回复与历史；小程序保留内置个人待办及生成应用入口；生成应用目前仅本地模型桩闭环通过独立验收，真实 AI 生成仍未通过，后续再完善。
- 健康检查、认证、聊天、角色、任务与小程序共用 Compose 容器管理的 HTTP 客户端，不跟随重定向，连接和请求有超时。

### 布灵外观
- 设置 → 外观可选择跟随系统（默认）、浅色或深色，重开仍保留。对话列表默认只有阿布，通过标题旁的加号创建角色，行末编辑角色。五款布灵头像供选；点击搜索才展开，关闭即清除筛选。单行消息输入的键盘“完成”只收起键盘，点击发送才提交。
- 系统关闭动画时不播放布灵动效。布灵双主题、原生输入法、头像动效和待办 v3 已在指定设备 Android 16（API 36）、WebView 133 通过独立实机验收，包含断网恢复、重试保留、前后台轨迹和旧缓存兼容。其他设备与生产发布不在已验范围。批准稿不是实拍。

### 使用多角色
- 角色名称最多 40 Unicode 字符，职责说明最多 4000 字符，共 32 个角色（含阿布）。未确认的创建使用原表单重试。编辑有并发冲突时先刷新并核对远端修订，再决定是否提交原草稿。
- 家庭账号模式下，角色、对话历史、任务和小程序数据按登录账号独立隔离，切换地址/账号、退出登录或 401 失效时同步清空本地草稿与小程序缓存；兼容保留的旧开发令牌模式仅按令牌会话划分，不等同于多用户生产权限隔离。旧记录仍属于阿布。多角色改版已通过指定设备上的独立验收；固定待办不随角色切换。

### 使用任务页
- 进入任务页或返回前台会读取后台记录，也可手动刷新。可查看全部角色或按角色筛选；新建必须先选择负责角色，取消和重新执行沿用该任务原角色。单次任务最多 4000 个 Unicode 字符；最多保留 200 条任务。
- 展开任务可查看正文、结果或错误。排队中和执行中的任务可以取消；取消不保证远端停止计算或计费。失败、中断或取消后，可明确重新执行：新建一条任务，旧记录不变。
- 提交未确认时，请点“重试提交”复用原编号和原文。若放弃重试，任务仍可能已经创建，请刷新核对再新建。
- 状态切页保留。关闭 APP 不会停止已提交的任务，但 Go 后台须继续运行。家庭账号会话凭证经 `AndroidKeyStore` 加密保存，重开 APP 自动校验 `/api/auth/me` 恢复登录并读取已保存任务；未确认提交信息不跨进程保留。

### 使用个人待办
- 登录家庭账号（或调试兼容模式下应用开发令牌）后，打开“小程序 → 个人待办”。首次下载页面和读取数据需要联网；之后可离线查看带快照时间的上次已确认记录。
- 新增、编辑、勾选和删除需要与后台连接；删除需要二次确认。断线后点击“刷新数据”重新连接。提交未确认时只能显式重试，不能离线编辑或自动同步。
- 在页顶版本菜单下载或切换 v1/v2/v3。首次联网默认 v3，已有版本不会自动换，v1/v2 保持原网页外观。回退只换页面，不回退数据。重开 APP 恢复同一会话后可继续使用本地已验证缓存；退出登录、换号或 401 失效时会清除原会话本地缓存。详见 [小程序协议](../miniapps/README.md)。

## 构建
```sh
cd android
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME="$HOME/Android/Sdk"
./gradlew --no-daemon :shared:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug
python3 app/src/test/verify-ui-mode.py
```

APK：`app/build/outputs/apk/debug/app-debug.apk`（Release 未签名包位于 `app/build/outputs/apk/release/app-release-unsigned.apk`）。
Lint 仍有仓库既有警告（依赖、target SDK、图标、备份规则等），第三方 lifecycle Lint 检查因 API 不兼容而跳过。

### CI 测试包（GitHub Actions）
推送到 main 或手动运行 `CI` 工作流（`.github/workflows/ci.yml`）后，依次跑后端 build/vet/race 测试、安卓单测、Debug/Release 构建、Lint 和 `python3 app/src/test/verify-ui-mode.py` 打包清单校验；全部通过才会产出 `abu-debug-apk` 构件，下载解压即得到可直接安装的 `app-debug.apk`。Release 仅作构建门槛，不上传未签名包。

家庭账号入口与隔离切片已完成 Ktor `MockEngine` 单测、状态/隔离单测、Debug/Release 构建、Lint 与 Manifest 校验，并在指定设备 `192.168.2.138:5556`（Android 16 / API 36）使用 Debug 构建对接真实 Go 后端通过双账号注册/登录、私有机器人、真实模型回复、进程重启恢复、换号隔离及深浅双主题键盘/提示验收；正式版（Release）对接家庭正式受信 HTTPS 证书环境的实机联调尚未实测。

## 本机开发连接

后续安卓测试固定使用用户指定的 `adb connect 192.168.2.138:5556`，每条设备命令显式指定 `-s 192.168.2.138:5556`。只有用户明确要求才可更换地址；连接失败时报告，不自动选择其他在线设备。历史证据中的其他地址仅为当时记录。
在电脑运行 backend/ 下的 go run ./cmd/abu。
确认测试设备后，执行 adb -s <设备ID> reverse tcp:8080 tcp:8080，
安装 Debug APK，在登录页或设置页测试连接。已在获准测试设备安装并验证；测试后移除转发并停止临时 Go 服务，APK 保留。
Debug 构建允许本机回环与局域网 HTTP 便于开发调试；Release 构建强制 `https://` 且移除明文网络配置（家庭正式受信 HTTPS 部署与实机联调尚未实测）。

最新聊天联调：已在授权设备发送并显示真实回复，重启后恢复历史通过；详见 ../docs/model-adapter.md。
