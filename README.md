# Abu · 个人智能助手

安卓优先、Go 后端的个人助手，目标支持多个机器人、长期记忆、后台任务及 AI 创建的 APP 内小程序。

## 产品设计

这是已确认的目标视觉设计稿，不是 APP 实拍。布灵是 Abu 原创折布角色；图中的角色与消息是概念示例。实际使用默认只有主助手阿布；其他角色由用户选择头像预设后创建。

[![Abu 布灵 · 深色设计稿](docs/assets/abu-design-dark.png)](docs/assets/abu-design-dark.png)

<details>
<summary>查看浅色设计稿</summary>

[![Abu 布灵 · 浅色设计稿](docs/assets/abu-design-light.png)](docs/assets/abu-design-light.png)

</details>

## 当前进展
- 安卓采用与 Daily 一致的 Kotlin Multiplatform + Compose、app/shared 分层。
- 原生 Compose 采用布灵深浅主题，设置可跟随系统或固定浅色／深色。对话、任务、小程序、设置使用四项底栏。新版视觉已实现，设备验证状态见安卓文档。
- 已实现单会话文字保存、历史读取、开发令牌鉴权与幂等提交。
- 已接通 group/deepseek-flash-4.1 的真实文本回复、回复持久化、失败状态及明确重试。
- 已在获准模拟器验证实际发送/回复展示，以及 Go 和 APP 重启后的历史恢复。
- 安卓任务页可创建单次文本任务、刷新记录、查看结果、取消或重新执行。关闭 APP 后由仍在运行的 Go 后台继续处理，重开后重新应用开发令牌即可读取已保存任务。
- 后台任务端到端已通过独立验收。安卓小程序目录已接入内置个人待办：联网可新增、编辑、勾选和删除，离线可查看上次确认的快照，也可切换已缓存的页面版本。旧版固定待办（v1/v2）已在 Android 16（API 36）通过独立验收。v3 随原生主题切换深浅，v1/v2 保留原资源与数据；本次布灵界面与 v3 已在 Android 16（API 36）、WebView 133 通过独立设备和视觉验收；结论仅涵盖固定可信待办，不代表任意生成脚本或生产发布能力。
- 多角色已支持创建、编辑、删除（保护主助手阿布并具备跨存储删除事务保护）、按最近活跃排序及跨历史消息内容搜索；对话、多会话、草稿和任务按角色归属。
- 聊天已支持单角色多会话（新建/切换/重命名/删除）、游标分页历史（单会话最多 500 条、全局最多 5000 条）、SSE 流式回复与按 `runId` 中止、16000 字符长回复、已完成回复重新生成、编辑最新消息并重发、会话内消息搜索，以及增强 Markdown 渲染（含 1~6 级标题、表格、缩进列表、分割线、删除线、代码块复制与原生确认外部链接）。
- 已实现家庭账号：用户名密码注册/登录（PBKDF2-HMAC-SHA256、随机会话令牌、登出撤销、登录限速），每个账号独占 `ABU_DATA_DIR/household/<账号>/` 下的角色、会话、消息、任务与小程序数据；默认阿布各自独立，不认领旧根目录数据。开发令牌只访问旧空间，账号令牌只访问自己的空间。启动、HTTPS 部署与模型配置见 [家庭账号与服务端接入](docs/household.md)。
- 安卓设置页已支持配置服务端地址（Debug 支持 HTTP/HTTPS，Release 强制 HTTPS）与 AndroidKeyStore AES-GCM 加密持久化访问令牌，未发送草稿按角色与会话本地持久化；后端支持 `-listen` / `ABU_LISTEN_ADDR` 配置监听地址（默认仍为 `127.0.0.1:8080`）。
- 从聊天的「沉淀讨论为小程序」可以选择问答，交给 AI 创建或更新带独立界面的工具。生成进度、资源下发、安装和数据读写都走同一个 Go 服务；不另开端口。已用真实模型和指定安卓设备验证创建、原生确认安装、直接保存、重开、资源更新/回退，以及聊天数据建议经确认后写入。同一个阅读记录示例通过聊天更新至 V3，已在真机验证暂存、原生确认保存、按书名汇总及关闭重开；资源校验不能代替业务验收。见[使用方法与验收范围](docs/generated-apps.md#本轮真实验收)。
- 长期记忆、账号连接（如 Gmail）和生产级数据库（PostgreSQL）尚未实现。

## 文档
- [产品与架构](docs/product.md)
- [开发路线](docs/roadmap.md)
- [开发记录与协议](docs/development-chat.md)
- [模型配置与运行](docs/model-adapter.md)
- [家庭账号与服务端接入](docs/household.md)
- [安卓构建与验证](android/README.md)
- [固定待办开发协议与 WebView 实验](miniapps/README.md)

## Go 开发
需要 Go 1.26 或更新版本；仅标准库。
```
cd backend
go test -race ./...
go vet ./...
```

家庭账号模式（默认，不需要 `ABU_DEV_TOKEN`）：
```
export ABU_DATA_DIR="$HOME/.local/share/abu"
export ABU_HOUSEHOLD_INVITE="$(openssl rand -base64 24)"   # 至少 12 字节
go run ./cmd/abu
```
每个账号有独立目录和独立默认阿布，两个成员用同一资源 ID 也不会互相覆盖。从空目录到两人注册、登录、聊天的完整步骤、账号接口约定、关闭注册后仍可登录、HTTPS 部署与模型配置见 [家庭账号与服务端接入](docs/household.md)。

旧本机开发模式（设置至少 32 字节的 `ABU_DEV_TOKEN`）：沿用原协议读取数据根目录中的旧快照，开发令牌不能访问任何家庭空间，账号也不会认领旧数据。启用真实模型再加上 `-model-env "$HOME/.config/abu/model.env"`；模型配置由所有账号共用，详见模型配置文档。

默认只监听 `127.0.0.1:8080`；正式部署必须全程 HTTPS，可用 `ABU_TLS_CERT` / `ABU_TLS_KEY` 直接提供 TLS，或由可信反向代理终止 TLS。本仓库尚未在实际公网环境验证证书链与部署，生产数据库尚未接入。
APK：android/app/build/outputs/apk/debug/app-debug.apk。
