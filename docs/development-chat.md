# 开发环境聊天记录

本文记录开发环境的聊天、会话和文本任务协议。模型回复的配置与调试见[模型适配器](model-adapter.md)。

## 启动
家庭账号模式是默认入口。设置 `ABU_HOUSEHOLD_INVITE` 后运行 `go run ./cmd/abu`，家庭成员可在安卓账号入口注册或登录，客户端保存会话令牌。从空目录到两个成员聊天的完整步骤见[家庭账号](household.md)。
旧本机开发模式仍可用：通过本机环境设置 ABU_DEV_TOKEN（至少 32 字节的随机值），可选 ABU_DATA_DIR 指定私有目录，然后执行 go run ./cmd/abu；该令牌只能访问数据根目录里的旧记录，不能访问任何账号空间。
不要把令牌或密码写入仓库、命令日志或公开截图。未配置 ABU_DEV_TOKEN 时旧记录接口不开放，但家庭账号仍可用。
安卓 Debug 设置页填写服务端地址与应用令牌后即可在聊天页保存记录。
按[安卓测试设备](../AGENTS.md#安卓测试设备)规则核验模拟器后，在独占会话内执行 `avd reverse --no-rebind tcp:8080 tcp:8080` 连接本机 Go 服务。不要将此开发服务公开部署。

## 已实现约束
- 后端默认监听 `127.0.0.1:8080`，支持通过 `-listen` 参数或 `ABU_LISTEN_ADDR` 环境变量配置合法监听地址。
- 会话管理：`GET /api/chat/sessions?botId=...` 列出当前角色会话（默认会话 `default` 恒在并置顶，其余按最近活跃时间倒序）；`POST /api/chat/sessions` 新建会话；`PUT /api/chat/sessions/{id}` 重命名会话（含默认会话）；`DELETE /api/chat/sessions/{id}?botId=...` 删除非默认会话及其消息。每角色最多 50 个会话（含默认会话）。
- `GET /api/chat/sync?botId=abu&cursor=...`：沿用登录身份，每次只返回该角色的 `{cursor,directory,sessions:[{botId,sessionId,version,unread}]}`，不含正文和标题。首次不带游标，旧游标或重启立即给完整基准；与当前游标相同时最多等待 10 秒。游标、目录版本和会话版本都是不透明字符串，只比较相等性。先取基准，再按需读目录和活动会话历史，随后带基准游标续等，断线后可重新取基准。目录变化包括最新活动时间；原地回复、编辑、删除和清空也改变会话版本。
- `POST /api/chat/read`：仅在前台实际展示最新内容后提交 `{botId,sessionId,version}`；成功返回 `{"read":true}`，重复确认幂等，过期版本返回 409 `stale_version`。同账号共享一个未读标记，不按设备计数。目录、列表预览、历史读取及查询不确认已读。旧历史无标记，消息与版本同事务保存，不触发模型或系统推送。
- `GET /api/chat/messages`：支持 `?botId=...&sessionId=...&before=<msgId>&limit=1..200` 游标分页，返回 `{messages, modelConfigured, sessionId, hasMore, nextBefore?}`。
- `GET /api/chat/messages/{id}?botId=...&sessionId=...`：按精确角色和会话读取单条消息；角色、会话或消息不匹配均返回 404，不跨角色或会话定位，供检索结果直接打开原消息。
- `POST /api/chat/search`：请求体 `{query, botId?, sessionId?, from?, to?, limit?, cursor?}`，不接受查询参数。`query` 为 1–120 个 Unicode 字符的非空字面量，中文和英文大小写不敏感，`%`、`_`、引号等按普通字符匹配；省略 `sessionId` 时检索本角色全部会话，指定时只检索该会话；结果按新到旧。`from`/`to` 为 RFC3339 的半开区间 `[from,to)`；`limit` 默认 20、最大 50；`cursor` 是稳定的正整数行位置，通常直接回传上一页的 `nextCursor`，客户端续页须沿用同一 `query`、`botId`、`sessionId`、`from`、`to` 和 `limit`，服务端不会把筛选条件绑定到游标；删除消息后仍可继续翻页，已删除消息不再返回。响应 `{hits:[{messageId,sessionId,createdAt,match,excerpt}], sessionId?, hasMore, nextCursor?}`，`match` 为 `content` 或 `reply`，`excerpt` 是命中处附近短摘录，含省略号不超过 120 字符。沿用自动查询的普通消息边界：附件、引用、提醒、任务投递、记忆指令和来源衍生回合不可检索；不返回附件正文、记忆或其他私密元数据，也不记录查询内容。错误码为 400 `invalid_search`/`invalid_cursor`/`invalid_bot_id`/`invalid_session_id`、404 `bot_not_found`/`session_not_found`、401 `unauthorized`、500 `storage_failed`。
- `POST /api/chat/messages`：`{id, content, botId?, sessionId?}`；首次 201，相同 `id/content/sessionId` 重试 200，不重复保存。无累计消息条数限制；按角色/会话顺序索引分页，模型仅取该会话最近最多 20 轮，并按时间正序连续整轮纳入历史正文至多 32000 Unicode 码点（不含完整的当前问题及早期摘录、角色说明、记忆、引用、附件等独立来源；码点不是精确 Token 数）。紧邻上一完整长问答保持整轮，当前问题完整作为最后一轮，已完成且非来源的回复才纳入，重新生成不携带旧答。
- `GET /api/chat/summary?botId=...&sessionId=...`：返回与回复注入相同边界和逻辑的实时早期摘录。以边界前最早 4 条和最后 128 条早期轮次为基础，并按当前问题从两者之间查找最多 4 条相关原文。中段检索按小批释放 SQLite 连接，在账号和角色锁外排名，并随请求或登录会话取消。可选召回预算为 4 秒，超时可使用预算内取得的候选。呈现摘要或开始回复前复核会话版本，期间有消息变更时丢弃旧摘录。最终至多 8 条，每条 160 码点（含省略号），整份摘要至多 1600 码点，按时间排序并稳定去重，排除附件/引用/提醒/任务/记忆指令/忘记请求/来源衍生回合，不重复已纳入近期的行，不额外调用模型。删除或编辑来源实时生效，副本和已发请求不可撤回。
- `PUT /api/chat/messages/{id}`：`{content, botId?, sessionId?}`；允许编辑该会话最新一条消息（非生成中），保存后清空原回复状态便于重发；非最新消息返回 409 `not_latest_message`。
- `POST /api/chat/replies` 与 `POST /api/chat/replies/stream`：支持 `messageId`、`retry`、`regenerate`（允许对当前会话最新一条已完成消息重新生成）、`runId`、`botId`、`sessionId`；流式通过 SSE 推送 `delta`/`done`/`error`。单条回复上限 16000 Unicode 字符。可选召回期间当前消息或回复轮次改变，或有效模型目标变化时，返回 409 `reply_context_changed`，刷新当前会话后可重新确认生成。
- `POST /api/chat/replies/cancel`：按 `(botId, sessionId, messageId)` 及可选 `runId` 显式中止在途回复，防止迟到取消误杀新一轮重试；已生成部分以 `interrupted` 保留，可显式重试。
- `DELETE /api/chat/messages/{id}` 与 `DELETE /api/chat/messages`：支持 `?botId=...&sessionId=...`，按会话删除单条消息或清空当前会话记录（回复生成中返回 409）。
- 相同 id 不同内容返回 409；无令牌/错误令牌 401；输入无效 400。用户输入最多 4000 Unicode 字符，不接受 role 等额外字段。
- 安卓聊天详情支持多会话切换/新建/重命名/删除、顶部“加载更早消息”分页、流式渲染与停止、已完成回复重新生成、编辑最新消息并重发、会话内搜索与跳转、增强 Markdown（1~6 级标题/粗斜体/删除线/缩进列表/引用/分割线/GFM 表格/代码块复制/安全确认外部链接）、多行自适应输入、消息复制与单条删除/清空对话。
- 后端按账号/开发空间使用嵌入式 SQLite 事务；消息、会话、记忆、授权和协作各按行写入。旧数组与 v2 JSON 首次打开时迁移；禁止多个进程共享目录。升级、备份和降级见 [家庭空间数据布局](household.md#旧数据迁移备份与回退)。
- 安卓设置页支持配置服务端地址（Debug 支持 `http://`/`https://`，Release 强制 `https://`）并通过 AndroidKeyStore AES-GCM 加密持久化访问令牌（重开自动恢复，支持一键清除）；未发送草稿按服务端身份、角色和会话持久化到应用私有存储，沿用原有退出时清理草稿的行为。
- **发送回执不明**：Android 在 POST 前把原 ID、正文和草稿修订号原子保存到不参与备份的应用私有目录。每个服务端、账号、角色、会话各有一个待确认位置；家庭账号使用服务端确认的用户名，开发令牌使用身份摘要，记录中不存令牌。切换身份不会重放，切回原身份可继续核对。
- 重开聊天详情可“查历史”，较早的记录可通过“加载更早消息”核对。只有 ID、正文、角色和会话均匹配才确认；没有查到不代表发送失败。也可点“重试原消息”，按原 ID 和原文幂等保存，不自动生成回复。待确认时仍可编辑下一条草稿，但不能以新 ID 覆盖旧记录；确认不会清除后来编辑的草稿。放弃本机记录需二次确认，不删除服务端消息，此后主动发送属于新消息。
- 家庭账号支持注册、登录、会话撤销和账号隔离。长期记忆支持手动管理，普通对话的低敏感偏好可在角色显式开启后有界提炼，默认关闭。[家庭账号](household.md) · [普通聊天的自动记忆](chat-collaboration.md#普通聊天的自动记忆)
- 安卓和桌面支持导出当前会话。客户端用历史分页读取当前角色和会话，并按用户选定的本地位置保存，包含消息、回复、来源定位及仍可读取的引用文档段落。全账号自助导出仍未提供。管理员备份和恢复整个数据根目录有独立的运维流程。[备份、恢复与故障](household.md#备份恢复与故障)

聊天文档与个人知识库的 API、确认流程和整本 PDF 的限制见[文档接口](documents.md)。

## 续接、查询和监控

- 流式生成由账号空间持有，普通轮次上限 45 秒，每账号最多 8 个并发回复，同一会话仅一轮。首段及后续约每 400 毫秒有新进度时写入 SQLite，在线历史还可看到最新片段。普通回复的网络断开不等同于停止；启用自动查询的轮次在服务端发现断线时取消，避免无人订阅仍继续对外访问。使用同一消息和非空 `runId` 重放当前轮次只返回快照，包括仍为 `running` 的状态；旧轮次不能重放为新一轮付费生成。通过 GET 历史补齐，不重发生成请求。停止应原样传回该轮的 `runId`。家庭登录注销、撤销、过期和账号空间关闭会取消绑定的在途生成；重启不重新生成。
- 仅 `POST /api/chat/replies/stream` 可带 `autoLookup:true`，默认关闭。服务端只为当前普通问题规划工具。每次工具请求必须为单个 `{"tool":"search|read|history|browse|open|back","argument":"…"}` 对象（可用一层完整的 JSON 或无语言代码围栏包裹），拒绝重复字段、额外字段和混合指令；不把历史材料、角色指令或记忆注入工具规划。总时长 120 秒，普通查询至多 4 步和 5 次模型请求；进入主动浏览后本轮合计至多 8 步、9 次模型请求，同时遵守浏览器步骤上限。检索覆盖同角色全部普通消息（与 `POST /api/chat/search` 共用同一检索原语），至多返回 4 条命中附近摘录，短问答保留问题与已完成回答整体、长问答围绕命中，每条最长 500 字符（含省略号）；排除当前消息、附件/引用/提醒/任务投递/记忆指令和来源衍生回合。不得与公开网络混用。Google 查询只用当前问题中连续的原文（至多 120 字；模型额外加的一对引号可去掉后逐字核对），最多一次；至多提供 4 条白名单自然结果。阅读只接受问题原网址或搜索返回的精确 HTTPS 链接。网页视为不可信数据，不能授予权限。SSE `lookup` 及消息 `lookup` 为后端产生的步骤、结果状态和实际来源 URL，不采纳模型提供的来源。原浏览器首条和公开网页阅读任务仍不调模型。
- 最终答复与工具指令分开校验。只有成功取得资料后才接受简短中文自然语言回答（需与资料有可识别的原文片段），也兼容单字段 `{"answer":"…"}` 和旧的 `{"tool":"answer","argument":"…"}`。包含链接、工具指令或结构不明的输出不按答案展示。未能综合时明确告知，必要时只附成功读取的公开正文摘录，不直接摘出聊天历史，不额外重试模型；摘录不是综合结论。服务日志只记固定拒绝原因、步骤数及是否复查，不记问题、网址或模型正文。
- 路线 `lookup[].route`：`http` 匿名 GET、`render` HTTP 后渲染、`google` 搜索、`chromium` 主动浏览；无可执行路线时可省略。`browse` 只允许问题或搜索返回的受支持网址；后续模型只能依据本次观察的 `options` 选择 `open` 或 `back` 的单次 ID。服务端核验当前来源、目标和授权，匿名会话不跨轮。
- 登录验证或需人工处理时，最后一步为 `verification` 或 `manual`，可包含 10 分钟有效的 `handoff`。仅原账号在原角色会话的最新已完成消息上向 `POST /api/chat/replies/handoff` 发送 `{botId,sessionId,messageId,ticket,action:"open"}`，由原生端核对返回目标、角色专属身份及授权版本后再由用户打开；`action:"cancel"` 作废票据，不会替用户关闭手动浏览器。用户处理后明确确认，流式请求携新 `runId`、`autoLookup:true`、`regenerate:true`、`resumeLookup:<票据 ID>`，只向票据原网址发起一次匿名 HTTPS GET。搜索复查限定原查询端点和参数，只总结获准自然结果，不打开结果页；列表、详情或返回操作的复查只读取当时受阻的原目标，不恢复选项。取得资料后只允许一次模型总结（仅本次获准资料和原问题），任何其他工具请求均被服务器拒绝。复查不跟随重定向，不启动可能自动跳转和加载其他资源的 Chromium；需要渲染、登录或验证时可能仍无法读取。不读取人工标签页、截图或 Cookie。旧票据随轮次替换、撤权、会话删除或过期失效。
- 网页监控保持原有 Chromium 可见正文提取方式，不用混合阅读引擎重建基线。
- 家庭账号的 `POST /api/task-plans` 示例：`{"id":"news","botId":"abu","sessionId":"default","kind":"web_monitor","frequency":"daily","localTime":"09:00","timeZone":"Asia/Shanghai","targetUrl":"https://example.com/","content":"仅比较公告标题与日期","confirmed":true}`。仅支持确认后的固定目标，分析使用服务默认模型。沿用带角色和会话的计划暂停、恢复和删除，取消未完成的监控实例。查询与监控共用专属浏览器授权、匿名临时配置和 Chromium 策略，同时最多 2 个外网工具流程；域名、搜索端点及网页资源必须符合[浏览器配置](browser.md)，不复用登录态。
- 首次成功在下一计划时刻保存标题及规范化正文前 2000 字，发送基线提示。不变时仅更新计划，无模型或通知。变化时限定范围分析，成功基线、结果、现有任务事件和待交付状态同事务提交；原会话按实例 ID 幂等接收。失败或验证页保留基线，每次只尝试一次，连续失败三次暂停；授权版本或会话变更会使旧计划失效。已开始的实例重启后标为中断，错过多个时刻只处理最近一次。手机端通知沿用 WorkManager 定期同步。

## 文本后台任务协议

后端复用聊天的模型配置和 `Authorization: Bearer <ABU_DEV_TOKEN>`，仍只监听 `127.0.0.1:8080`。没有令牌配置时不注册任务路由。任务只向模型发送一条用户文本，不带聊天历史，不执行工具、脚本、邮件或定时动作。

| 请求 | 成功响应 |
| --- | --- |
| `POST /api/tasks`，JSON `{"id":"…","content":"…"}` | 首次保存后立即返回 201 和排队快照；相同 ID 和原文返回 200 和已有记录，不再次运行 |
| `GET /api/tasks` | 200，`{"tasks":[…],"modelConfigured":true,"storageAvailable":true}`，最近 200 条，页内按创建顺序；若还有更早记录，额外返回字符串 `nextBefore`，沿用相同过滤条件传 `before=<nextBefore>` 继续 |
| `GET /api/tasks/{id}` | 200，单条记录 |
| `POST /api/tasks/{id}/cancel`，不带请求体 | 200，返回实际状态；已取消可重复请求，其他终态保持原样 |

单条响应为 `{"task":{…},"modelConfigured":true,"storageAvailable":true}`。记录包含 `id`、`content`、`status`、UTC `createdAt`、`updatedAt`。状态为 `queued`、`running`、`completed`（带 `result`）、`failed`、`interrupted` 或 `cancelled`。任务失败的 `error` 可能是 `model_failed`、`model_timeout`；中断的 `error` 是 `interrupted` 或 `storage_uncertain`，不会返回模型或存储内部错误。

- ID 由客户端生成，只允许 1–128 个 ASCII 字母、数字、下划线或连字符。正文非空白且最多 4000 Unicode 码点，保留原文；结果在码点边界截到最多 4000。提交 JSON 只接受两个准确字段，禁止重复字段和多余值；写请求体最多 64 KiB。
- 错误响应为 `{"error":"代码"}`：400 `invalid_task`，401 `unauthorized`，404 `task_not_found`，409 `id_conflict` 或 `task_limit`，413 `body_too_large`，503 `model_not_configured`、`storage_unavailable` 或 `shutting_down`。无模型时仍可读取、取消和查回已有提交，但拒绝新任务。同时排队或执行的任务最多 200 条；终态记录不再占名额，保留原 ID 与结果。
- 单 worker 按队列顺序执行，45 秒模型调用超时；APP 退出或请求断开不会中止任务。取消先保存状态，再取消正在运行的调用，忽略迟到结果；取消不保证模型服务停止计算或计费。
- 任务库为各空间下的 `tasks.json.sqlite`，数据根目录由 `ABU_DATA_DIR` 指定；新建及状态变更逐条持久化。重启重新调度已保存的 `queued`，把 `running` 改为 `interrupted`，不自动补跑。受控退出取消运行中任务并保存中断状态，保留剩余队列。
- 写入故障会暂停 worker 并拒绝新写入；同进程仍可读取最后确认的记录（`storageAvailable:false`）。运行结果未能确认落盘时显示 `interrupted/storage_uncertain`，不会伪报完成。启动时如果任务快照无效或无法保存恢复状态，只禁用任务，不影响已正常初始化的聊天和健康检查。任务 API 仍要求令牌：缺少或错误令牌返回 401；令牌正确返回 503 `storage_unavailable`，不返回空列表。后端保留原快照，不启动任务 worker 或自动重试；修复快照路径和可写性后再重启。同一空间只允许一个服务进程；备份、故障恢复需使用完整一致的数据目录。
- Android 共享层提供 `TaskClient(http)` 的 `create/list/detail/cancel` 方法。使用现有禁止重定向的 `createHealthHttpClient()`，调用方负责关闭 HTTP 客户端。客户端不自动重试或持久化提交；UI 必须保留未确认提交的原 ID 和正文（即使 HTTP 请求超时也重用），确认后用户若明确选择重跑则生成新 ID，旧记录不变。

## 历史验证记录

早期模型聊天和基础文本后台任务接入阶段，在真实后端和当时获准的模拟器上进行了开发者自测。曾遇到设备离线和检查工具退出码 137，恢复后补测了发送、回复和历史恢复。该阶段的 Go race、test、vet、build 及 Android 共享层 11 项测试和构建通过。当时独立验收仍待完成。[模型适配器](model-adapter.md)
