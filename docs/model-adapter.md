# 模型接入

## 当前配置
- 服务：https://magpie.home.jimxl.com/v1
- 模型：group/deepseek-flash-4.1
- 密钥：用户授权的 ~/.config/abu/model.env，仅后端读取，不进入仓库或安卓。
- 已验证 /v1/models 包含模型，真实 /v1/chat/completions 返回 assistant 文本及 stop。
- 用户也可用 ABU_MODEL_BASE_URL、ABU_MODEL_NAME、ABU_MODEL_API_KEY 环境变量覆盖文件配置。

## 启动
在 backend/ 目录运行：
```sh
go run ./cmd/abu -model-env "$HOME/.config/abu/model.env"
```
安卓访问本机 API 需要家庭账号的会话令牌（注册/登录见 household.md）；旧开发空间则使用独立的 ABU_DEV_TOKEN（至少 32 字节随机值）。两者都不是模型 API Key。
记录目录由 ABU_DATA_DIR 指定，默认当前工作目录 data，家庭账号的空间位于其 household/<账号>/ 子目录。正式部署必须 HTTPS，不要公开明文开发服务。
一份模型配置由服务端所有账号共用；未配置模型时角色、会话、消息与数据仍可用，只有回复和任务返回 503 model_not_configured。
-model-env 默认不读取任何文件；没有模型密钥时仍可使用记录模式。
文件权限须仅当前用户可读写（600），解析器只接收已知 KEY=value，不执行 shell，不展开变量。
模型文件可包含 API_KEY 对应变量及上述 Base URL/Name 变量；不接受未知或重复条目。
请不要把模型 API Key 填入安卓的“开发令牌”。

## 接口与回复
Go backend/internal/model/ 包提供 `Completer` 与 `StreamCompleter` 接口以及 OpenAI Chat Completions 同步/SSE 流式实现。
Go 回复 API 与安卓发送流程已接通：
1. 保存用户消息（支持按 `botId` 与 `sessionId` 隔离）。
2. `POST /api/chat/replies`（同步）或 `POST /api/chat/replies/stream`（SSE 流式推送 `delta`/`done`/`error`），支持 `messageId`、`retry`、`regenerate`、`runId`、`botId`、`sessionId`。
3. 先保存 `running`，再调用模型；成功保存 `completed`/`reply`；失败保存 `failed`；通过 `POST /api/chat/replies/cancel` 显式中止则保留已输出部分并记为 `interrupted`。
4. 已完成请求默认重取缓存，不再调用模型；传 `regenerate: true` 允许对当前会话最新一条消息重新生成；失败或重启遗留 `interrupted` 须显式 `retry=true` 或 `regenerate=true`。
5. 同角色同一会话同时只生成一个回复；同角色不同会话互不阻塞；只有该会话最新用户消息允许新增或重新生成回复，旧的已完成回复仍可取回。

上下文最多取当前角色当前会话最近 20 条用户记录及其已完成回复：从最新轮次向前连续整轮纳入，再按时间正序提交；已发送历史正文合计至多 32000 Unicode 码点（不含完整当前问题，也不含早期摘录、角色说明、记忆、引用和附件等独立来源；码点不是精确 Token 数）。紧邻上一完整合法长问答保留整轮，不切半轮、不单独发送回复；当前问题始终完整作为最后一轮，已完成且非来源衍生的回复才纳入，重新生成不带旧答。用户输入限制 4000 Unicode 字符，单条模型回复上限放宽至 16000 Unicode 字符。
聊天接口已支持流式输出与多角色/多会话上下文隔离，暂不支持工具调用。独立的持久后台任务接口见 development-chat.md。
取消/网络错误可能发生在供应商已执行之后，因此明确重试仍可能再次计费，不承诺计费上的 exactly-once。
APP 切页或进程退出可能取消请求；刷新历史后查看结果，不能把该同步流程视作持久后台任务。

## 草稿 SSE 的已实测请求差异（thinking disabled）

- 已核实组合：规范化后的基础地址 `https://magpie.home.jimxl.com/v1` 与模型 `group/deepseek-flash-4.1`。第 5 次对照使用同一模型、同一阅读记录需求、同一 90 秒期限，唯一差异是草稿流请求体增加顶层 `thinking:{"type":"disabled"}`；该次首次得到 ready 的 V1，三文件哈希以 `2ee22aef…` 开头，业务代码含 SDK 保存。
- 代码只在这一个组合的三文件草稿流（`CompleteStreamBounded`）加该字段；选择依据是服务地址与模型名，不是是否存在 `onDelta` 回调。聊天共用的 stream 路径、普通文本、数据建议、其他服务或其他模型都保持原有请求字节。
- 仍是一次流式请求、仍受 90 秒草稿期限约束，没有自动回退、没有第二次请求；用户配置和模型选择不变。改变服务地址或模型名后不会自动加字段。
- 证据局限：只有这一次真实成功观察，不能证明该字段对其他模型、其他服务或其他需求同样有效，也不能证明它是唯一原因；服务端若忽略或拒绝该字段，仍按原失败分类报告，不重试。

## 安全与限制
HTTPS 强制（本机回环测试例外），拒绝 URL 凭据/查询参数，禁止重定向。
45 秒模型超时，1 MiB 上游响应上限；Go 写超时65秒、安卓请求超时60秒。
不会自动重试或把上游错误正文、密钥、用户内容写入错误日志。
返回截断、工具调用、空回复、无效结构或超长回复时明确失败，不冒充完成。
失败后的用户消息保留；回复落盘失败返回错误，可刷新确认，不能保证断电级耐久性。
本地 JSON 是单进程开发存储，生产仍计划使用 PostgreSQL。

文档问答与全文总结使用同一聊天回复接口；冻结文档片段和目标模型的规则见[文档接口](documents.md)。

## 验证
Go 全量 race/test/vet/build 通过，覆盖配置、鉴权、回复持久化、幂等、显式重试、并发与中断恢复。
Android 11 项共享层测试、Debug 构建、Lint 命令通过；已有 Lint 警告仍保留。
真实 Go → 模型 → 回复保存 → 重复取回 → 服务重启读取验证通过。
获准模拟器 192.168.2.138:5556 实测发送、真实回复展示、Go/APP 重启后重新输入开发令牌恢复历史通过。
已查看发送及恢复截图；测试服务、临时数据和转发已清理，APK 保留。
独立验收仍未完成；旋转、多屏幕、离线发送恢复、流式输出不在本轮已验证范围。
真实验证只发送无敏感内容的 OK 请求；首次直接探测21 token，其他调用 usage 未采集，记为未知。

## 可选的角色模型与聊天工作流

服务管理员可以在原来的私有配置文件（或同名环境变量）增加单行 `ABU_MODEL_CATALOG`。例子只说明格式，不代表这些模型已部署：

```ini
ABU_MODEL_CATALOG=[{"id":"read-image","name":"读图助手","model":"vision-model-on-your-server","vision":true},{"id":"fast","name":"快速文字","model":"text-model-on-your-server","vision":false}]
```

目录最多 16 项，id 唯一；只允许同一已配置 OpenAI 兼容服务、同一凭据上的模型名，不允许角色自行指定网址/密钥。空 id 表示原默认文字模型。选项被移除时仍保留角色设置；需要手动重选，不自动换模型。能力标记由管理员按照实际服务填写，服务不探测或下载模型。目录只影响聊天与协作（含自动记忆提取），不改计划任务、草稿等后台路由。

- 新客户端发送 `Abu-Chat-Workflows: 1`。角色目录 `GET /api/bots/models` 返回 id、name、vision 与不展示的 destinationId（绑定当前服务配置实例的预览回执，不含上游名称或凭据）；角色 POST/PUT 的 `modelId` 选择目录项。旧客户端继续看到原角色/协作列表形状，旧版的普通角色编辑保留原模型。
- 对话中保存提醒：`POST /api/chat/messages` 增加 `reminder:true`，原消息持久返回 `reminderPlanId`。保存/预览不会调模型或创建计划。`POST /api/chat/reminder-draft` 的 `botId,sessionId,id,timeZone` 必须指向该消息，日期以原消息创建时间和所给 IANA 时区解释；含糊处不填，由人编辑并确认。确认时以此计划 ID 调原任务计划创建 API（家庭账号）。未知回执用 `GET /api/task-plans/{id}?botId=...` 对账：200 真实计划，404 plan_not_found 未创建，410 plan_deleted 已取消，不换 ID 重建。
- 消息可附一份 `material:{name,mime,data,modelId,destinationId}`，或 `quoteId` 引用同会话消息。仅在原生预览确认后上传；消息列表只返回材料名称/来源 ID。文本上限 3600 码点；JPEG/PNG 严格内联 base64，解码 ≤512 KiB、边长 ≤4096、总像素 ≤400 万。PDF 在安卓本地预览并发送**明确选择的一页渲染图**（非全本、非 OCR），不接收 PDF 或远程 URL。每账号最多保留 128 份材料，删除源消息、会话、角色时一并删除。在同会话追问使用最近一份材料；显式引用优先取引用消息的材料。材料和明确交接都必须带回**预览时**冻结的目录 destinationId，缺失、变更或服务重启后的旧预览会拒发，需重新预览。已保存材料的私有目标校验独立于预览回执：正常服务重启仍能追问；配置的上游、真实模型或凭据变更时拒绝继续外发，需要重新确认。网关背后未体现在本地配置中的供应商内部变化不在客户端可验证范围内。
- `GET /api/chat/summary?botId=...&sessionId=...` 返回早于近期预算边界的有界早期摘录：只取已有普通历史允许的用户原文（排除附件、引用、提醒、任务投递、记忆指令、忘记请求和来源衍生回合），按时间顺序稳定去重最多 8 条、每条最多 160 码点（含省略号）。查询只读现有作用域索引的最早 4 条与边界前最近 128 条早期轮次候选，不做全库扫描；最新用户提问含中文连续短语或英文数字关键词时优先补充相关中段记录，长内容在命中附近摘录，同时保留开头和近期锚点；无匹配时尽量兼容原先首尾各四条。查看和注入共用同一实时边界与逻辑，不重复注入已纳入近期的轮次，不生成永久记忆、不复制附件，不额外调用模型。修改或删除来源立即反映在下次查询/回复；已发送给模型的请求无法撤回。字符预算按 Unicode 码点计，不等同精确 Token 数。
- `POST /api/chat/collaboration/runs` 的指定交接额外要求 `targetBotId,targetModelId,targetDestinationId,sourceMessageId`；使用会话授权、revision 与稳定 run id，仅向选定接手者的配置发一笔限时请求。输入是选中来源、任务及接手角色职责，不给工具、不读接手方私聊或记忆。回执带接手者和消息 ID；回执不明可带原 run id 和原参数重取，不能换 id 自动重跑。
