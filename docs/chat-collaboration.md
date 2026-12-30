# 聊天记忆与 BOT 协作：原生接入约定

使用现有 `ChatClient`、同一个 Bearer token、动态服务器地址和 `ChatException.code/statusCode`。以下为 `local.abu.data` 的顶层扩展方法，UI 需要 import。所有 ID 为 1–128 位 ASCII 字母、数字、下划线、连字符；客户端为新操作生成 UUID，在账号/服务器/角色/会话范围内复用同一 ID 确认收据。

| Kotlin suspend 方法（顺序即参数顺序） | HTTP，以 /api/chat/ 为前缀 |
|---|---|
| listMemories(token:String, botId:String): List<BotMemory> | GET memories?botId=，只列此角色**拥有**的记录 |
| createMemory(token:String, botId:String, id:String, text:String): BotMemory | POST memories {botId,id,text}；默认私有 |
| updateMemory(token:String, memory:BotMemory): BotMemory | PUT memories/{id} {botId,text,shared,revision}；传 copy 后的内容及旧版本 |
| deleteMemory(token:String, memory:BotMemory): Unit | DELETE memories/{id}，JSON {botId,revision} |
| autoMemory(token:String, botId:String): AutoMemoryState | GET memory-settings?botId= |
| setAutoMemory(token:String, botId:String, enabled:Boolean, revision:Long): AutoMemoryState | PUT memory-settings {botId,enabled,revision} |
| collaboration(token:String, botId:String, sessionId:String): CollaborationState | GET collaboration?botId=&sessionId= |
| setCollaboration(token:String, botId:String, sessionId:String, enabled:Boolean, revision:Long): CollaborationState | PUT collaboration {botId,sessionId,enabled,revision} |
| startCollaboration(token:String, botId:String, sessionId:String, id:String, task:String, revision:Long): CollaborationRun | POST collaboration/runs {botId,sessionId,id,task,revision} |
| cancelCollaboration(token:String, botId:String, sessionId:String, id:String): CollaborationRun | POST collaboration/runs/{id}/cancel {botId,sessionId} |

数据类（字段名即 wire 名）：BotMemory(id,botId,text:String,shared:Boolean,revision:Long,source:String)；AutoMemoryState(botId:String,enabled:Boolean,revision:Long,atCapacity:Boolean)；CollaborationState(botId,sessionId:String,enabled:Boolean,revision:Long,runs:List<CollaborationRun>)；CollaborationRun(id,botId,sessionId,task,status,result,error:String,steps:List<CollaborationStep>)；CollaborationStep(fromBotId,toBotId,instruction:String)。status 为 running/completed/failed/cancelled/interrupted。步骤按派发顺序，最后一个接收者的结果作为整条链的 result 回到原对话。结果和错误没有内容时为空串。只在此会话展示；使用角色名时以 ID 查当前账号角色清单。

授权默认 false、revision=0。只有明确操作才 PUT；冲突刷新，不自动覆盖。点“协作发送”才 POST，任务本身仅提交到协作接口，不先走普通回复。成功即返回持久化收据（201；同 ID 同任务返回当前状态 200）。超时、断开或 App 重开，先 GET 原会话；同 ID 重放不启动新任务，不换 ID 自动重试。GET 不触发模型。可在当前页面有运行项时有界刷新；离开停止，回来重新读。取消及撤权均阻断迟到结果；服务重启中断而不续跑。终态明确重做必须新 ID。不要把记录混入其他会话或塞进普通模型历史。

记忆按账号和所有者隔离；shared=true 明确授权同账号所有角色用于**普通回复**，设回 false 即撤回。选中文本保存须可见原文和目标角色并明确确认；不能把助手回复当保存命令。服务端识别用户新消息开头“记住：”“记住这个：”（含半角冒号）；单独“记住这个”没有明确对象时，界面应让用户选择/确认原文，再调用 createMemory。不要再为已由服务端处理的命令重复 POST。输入上限：记忆 512、任务/指令/结果 1600 个 Unicode 码点。

## 普通聊天的自动记忆

- 每个账号下的每个机器人独立授权，覆盖它的普通聊天会话，默认关闭（`enabled=false, revision=0`），不从其他角色或账号继承。明确操作才 PUT；成功切换增加 revision，重复写相同状态不换代，冲突重新 GET。关闭停止新提炼并取消该角色正在进行的提炼，但不删除已保存内容。
- 开启后，新发送的普通聊天在**首次正常回复成功并持久化**后，才可能增加一次有界提炼。现阶段只处理符合白名单的完整低敏感偏好句，例如“我更喜欢简洁的回复。”、“我偏好深色主题”或 “I prefer bullet points.”。未匹配的自由文本（包括身份、秘密、支付、健康和第三方信息）、助手的话和“记住”手动命令不会进入提炼。需要覆盖其他内容时，仍可按已有流程手动保存。
- 只给现有模型固定规则和这一次用户的原句；不传角色职责、普通回复、历史、共享记忆、邮件或工具。只接受严格的单字段 JSON，模型要么拒绝，要么确认完整原句。不会接受模型创作的事实或对原句的改写。
- 每账号最多同时 1 个提炼，单次 8 秒及 128 输出 token，不排队、不重试、不阻塞普通回复；忙、失败或结果不合规时可没有新记忆。回复重试、重新生成、重复请求，以及邮件、协作、小程序和后台任务不触发；取消回复、修改或撤回原消息会阻断尚未写入的结果。修改或撤回消息不自动删除已入库的记忆，用户可在记忆库管理。服务重启不回溯或恢复提炼。
- 记忆库继续使用原来的查看、编辑和删除协议。自动保存带 `source:"automatic"`，初始私有，绝不自动共享；旧记录与手动记录缺少 wire 字段时按 `source:"manual"` 读取。达到 64 条活跃记录时 `atCapacity=true`，不发起提炼也不删除旧记录。删除后刷新状态，只有随后新发送的合格消息可提炼。自动提炼收据不包含正文，防止同一消息 ID 在删除/重启/重放后再次提炼。
- 界面建议文案：“开启后，新发送的普通聊天在成功回复后，可能增加一次有界的记忆提炼。只保存少量明确、低敏感的偏好，不回溯历史。自动保存的内容默认私有，可查看、编辑和删除。”

## 限额、隐私与恢复

- 每角色最多 64 条有效记忆；创建收据独立按行保存，不设累计条数上限。删除只保留无正文、无创建摘要的 ID/版本，防止断线后的旧创建请求复活记录。原创建重放返回当前版本（可能已编辑）；同 ID 不同创建正文冲突。更新/删除须用所列版本，不进行盲写。
- 同步、SSE、重新生成和明确重试使用同一普通回复规划器。每次生成重新选择最多 8 条当前可用记忆（先本角色、再同账号已共享项，各取最近创建）；正文作为 user 级 JSON 数据，不是系统指令。撤回不会倒转已经发出的模型请求或删除以前对话中用户/助手自己写过的文字。
- 协作全程最多 3 跳、4 次模型调用（发起选择 + 至多三个接收者），总计 90 秒、单次最多 45 秒；实际 OpenAI 兼容请求另限 2400 输出 token/次。会话最多同时 1 条、账号 2 条、进程 8 条；饱和即拒绝，不排队。取消后只有底层调用实际返回才释放并发槽。终态历史不占并发名额；默认返回最新 32 条，页内按创建顺序。向前翻页时 GET 沿用同一角色、会话，传入上一页第一条 ID 作为 before；不足一页（含空页）表示结束。翻页不启动模型。
- 每次调用仅提供当前角色自己的职责、可选角色 ID/名称以及当次任务（发起者）或上一步明确指令（接收者）。不用角色指令当作公开简历，不读任何角色的历史、私有或共享记忆。发起者必须派单；接收者只能返回结果或转交一个未访问的同账号角色。严格 JSON 的重复字段、未知字段、混合意图、额外文本、未知/已访问角色、超量输出均不能驱动下一跳。
- 读权限与普通聊天相同：家庭账号只打开自己的目录，开发令牌只打开独立旧空间。记忆、授权、各跳进度、结果与原始消息同属账号的 SQLite 聊天库；多记录变更使用事务，兼容从旧裸消息数组及 v2 快照迁移。生成中退出服务不自动续跑。新数据不能用旧服务端写回；回退前保留完整备份。损坏存储不覆盖；协作写失败返回未确认/不可用，并阻止该账号继续派发，修复磁盘后重启核对收据。
- 自建会话删除会清掉该会话的协作授权/记录；角色删除还清掉该角色拥有的记忆（包括共享项和创建收据）以及自动记忆开关与提炼收据。进行中的协作引用了候选角色，暂时拒绝删除角色。其他会话中的已经完成的历史步骤保留原始 ID，不转移给后来用同 ID 新建的角色。
- 典型错误：HTTP 403 `collaboration_disabled`，404 `session_not_found/run_not_found/memory_not_found`，409 `revision_conflict/id_conflict/collaboration_busy/collaboration_limit/no_recipient/memory_limit`，503 `model_not_configured/storage_unavailable`。HTTP 201/200 的 run 收据不等于模型成功；只有 `status=completed` 且校验过的 result 才是结果。失败的 `error` 为定值代码（如 `model_failed/invalid_model_output/invalid_recipient/dispatch_cycle/hop_limit/time_limit`），不返回上游私密错误正文。

## 群聊历史和已读

新版客户端首次打开群聊以 `GET /api/groups/{id}?page=latest` 读取最近 50 条可见消息。向上以 `page=before&before=<最早序号>&generation=<版本>` 取更早一页，向后以 `page=after&after=<最新序号>&generation=<版本>` 增量同步。结果均按序号升序返回。`more` 指当前请求方向还有内容。账号注销删除历史后，含旧版本的请求收到 `reset: true` 和最新页，客户端立即替换旧时间线。旧版 `?after=` 仍按原语义返回完整事件，包括静默决策。服务保留原历史，发送不再受 2000 条上限影响。

群目录仅向成员返回最新可见消息的摘要和未读数。邀请仍单独返回。升级前已有历史与入群前已有历史的未读从零起算，成员仍可翻阅它们。成员发送的消息不给自己加未读，其他成员和可见 BOT 事件各计一条，静默决策不计。前台群时间线看到最新条目时，客户端以 `POST /api/groups/{id}/read` 提交实际看到的 `seq` 和 `generation`。服务仅接受仍为最新条目的收据，同账号的其他客户端从群目录看到已读结果。如果其间有新消息，客户端先补拉，再根据实际可见位置另行确认。

群草稿按服务、账号和群保留。记住登录时使用客户端本机存储，临时登录仅保留在当前会话中。显式退出或注销清除该账号的群草稿和本机待确认记录。发送前保存原编号和提交文本。遇到结果未知，客户端以 `GET /api/groups/{id}/messages/{messageId}` 核对当前成员自己的原编号，手动重试复用同一编号和文本。确认放弃核对时保留草稿供编辑。

群设置可按账号对单个群开启免打扰。服务的 `notify` 和 `mention` 只记录可通知事件的序号，免打扰不会改变 `unread`。客户端在现有系统通知设置下后台检查，按服务、账号和群去重，只显示通用提示。`@{账号}` 特别提示该群成员，`@[角色ID]` 点名 BOT。通知点击时重新验证当前账号和群成员资格。只有前台实际看到最新消息才发送读回执。Android 受 WorkManager 调度约束，桌面窗口需保持运行。

### 引用、转发和修订

发送时可附带同群原消息的 `quote` 序号。`page=at&at=<原消息序号>` 从该条消息打开历史页。引用摘要跟随当前原文，撤回或删除后显示失效。客户端用独立的 `changes` 游标取编辑和撤回，响应含 `patches`、新的 `changes` 及 `changesMore`。两个增量游标分别推进。历史仍按原序号排序，客户端按序号替换修订。编辑和撤回必须提供所见的 `revision`，发现变更时刷新后再确认。撤回会结束原消息待执行的 BOT 工作。

转发前核对消息和目的群，最多一次选择十条。服务复验两个群的成员资格及每条消息修订。转发复制已选内容和附件，目的群独立计入附件容量。转发、编辑、撤回和下载不会新增模型请求。

### 群附件和材料问答

群附件接受 PNG、JPEG、PDF、DOCX、TXT、Markdown、CSV。文档沿用 4 MiB 文件和既有解析限额，图片限 512 KiB。一个群至多存放 128 MiB 附件原始内容与解析内容。上传需确认，暂存附件仅上传者可读，保存为群消息后才分享。上传者可移除未发送的附件，未发送记录 24 小时后失效并在后续清理。预览和保存时重新校验群成员，文件名只显示末级名称。撤回原附件后，引用该群附件的问答记录也显示失效。经确认转发的目的群文件是单独的副本。

选「文档问答」后确认文件和 BOT 模型目标。图片发送整张，要求支持视觉的模型。可提取正文的文档提供完整解析正文，确认界面显示实际解析字节数，上限 48 KiB。超限文档仍可作为普通附件分享，无可提取正文的扫描 PDF 可预览或保存。模型目标由服务提供的 `destination` 标识固定，提交和模型排队出列时各核对一次。配置变化需要重新选择并确认。无论是否已保存，原编号重试不会重复发送材料或补跑模型。

## 会话整理与历史操作

在会话管理中可以置顶、收藏、归档和恢复。默认对话也支持这些操作。归档保留历史和草稿，恢复后可继续发送。消息收藏夹可跨本账号的角色查看，全文历史搜索也可以选择所有角色。搜索和收藏以原消息为准，删除会话、消息或角色后，相应结果从服务端查询中移除。材料、文档、任务结果和受限来源内容不进入消息收藏及统一检索。

消息菜单可以从提问或所选回答建立独立分支。分支复制截至该位置的普通文字和已选回答，受限来源的位置用提示占位。附件、协作和工具权限需在分支中重新确认。原会话和分支之后分别更新。最新一轮可重新生成，成功后保留旧回答，失败时继续使用原回答。历史回答可在消息详情选择版本，其后发送的消息使用当前所选版本。每轮最多保存 32 个成功回答版本。

切换模型需要确认，之后新发的消息使用该模型。新版客户端在确认时校验目录中的目标标识。已有普通文字继续提供上下文，附件和文档需要重新预览，先前已保存的提问不会自动换模型重试。服务端为新回答记录实际运行的模型，旧数据中缺少此信息的显示为「模型未记录」。

AI 标题按会话开启，默认关闭。开启后，一次成功的普通文字回复可触发一项额外请求，将该提问的前 240 字发给当前模型生成标题，可能计费。可关闭该选项，手动改名优先。

合并转发支持在私聊历史中选择 1–10 条普通文字消息或问答，预览按历史顺序合成的一条消息和目标，再确认发送到其他机器人的会话或已加入的群。预览和确认都校验当前来源及目标权限；原文、回答版本或目标变化时需要重新预览。发送本身无需模型调用，合并消息不进入目标模型的自动上下文。跨会话转发使用目标的消息长度限制。

### 第三阶段接口

- `PATCH /api/chat/sessions/{id}` 接收 `pinned`、`favorite`、`archived`、`aiTitle` 中的一项或多项。
- `POST /api/chat/sessions/{id}/branch` 接收新会话 `id`、源 `messageId`、`part`（`question` / `answer`）以及所选回答的 `answerId`（有版本时）。重复同一操作键可核对已创建分支。
- `PUT /api/chat/messages/{id}/bookmark` 接收 `bookmarked`，`PUT /api/chat/messages/{id}/answer` 接收 `answerId`。两条路由接受 `botId` 和 `sessionId`。历史中的 `answers` 提供版本标识及模型，`reply` 是当前选中的正文。
- `POST /api/chat/search` 可用 `allRoles: true` 查询已授权角色，结果带 `botId`。`bookmarked: true` 支持空查询词，继续使用游标分页。
- `PUT /api/chat/sessions/{id}/model` 接受 `confirm: true`、调用方看到的 `routingRevision` 及目录中的 `destinationId`。旧客户端的首次设置协议继续适用。客户端通过 `Abu-Chat-Organization: 1` 获取会话整理字段，切换后在发送和请求回复时携带对应修订。
- `POST /api/chat/forward` 第一请求提交操作 `id`、来源、消息 ID 和目标，返回合并正文、目标和确认值。再次提交同样参数并附上 `confirm` 方可投递。

## 模型测试、调用用量和对比

管理员在「配置模型」可对当前草稿目标明确发起连接测试，或读取该兼容接口的模型列表并挑选条目加入草稿。连接测试发送 API Key、目标模型和固定英文测试问题 `Reply with the single word OK.`，输出上限 16 令牌，可能计费。列表请求发送 API Key 并读取 `/models`，费用由提供商决定。测试和拉取均不会保存模型配置。目标地址变化时需输入新的对应密钥，界面和接口均不显示已有密钥。管理员配置仍使用已有的账号绑定和版本检查。

每个角色可设置温度、最大输出令牌及推理强度。未填写时沿用原有行为。管理员可按模型指明温度、推理强度、SSE 末帧用量和 `max_completion_tokens` 字段支持情况。任务自身有更低输出上限时仍沿用该上限。会话使用其他模型须核对目录目标与能力并确认切换。历史回答、旧材料及部分回复保留原路由，重新发送须由用户确认。

「模型用量与上下文」显示本账号按模型、角色、群和结果汇总的 UTC 当月调用。群调用记在群主账号，主持人作为单独调用统计。普通与 SSE 的用量取自兼容接口返回的数字；失败、取消和重试各按实际调用登记。缺用量或费率的调用标明未知，服务重启时未结算的记录标记结果未知。用量账本记录标识、时间、状态、计量和费率快照，不保存提示词、回答内容或密钥。最近一轮的已用上下文优先取服务端输入令牌，纯文本缺数据时按字符及消息开销估算，图片缺数据时显示未知。剩余量以配置容量减去已用输入为口径。

管理员为全家配置同一币种的每百万输入、输出令牌单价和模型上下文容量。金额使用百万分之一币种单位，估算费用按每次调用向上取整到该单位，费用以提供商账单为准。历史账目保留调用开始时的费率，不随设置变化重算。日预算和月预算按 UTC 的调用开始日期归属，当前币种的已知估算费用超过预算时在用量页提醒。预算设置为 0 时关闭该周期提醒。未配置单价与显式配置零价为两种状态。未知金额不计入已知费用，超限提醒不会中断调用。

对比在当前会话的详情中打开。填写同一个问题，选 2–4 个目录模型，核对目标和问题后确认。每个模型各收到一次该独立问题，可能分别计费。对比按模型分段展示，成功回答保留，单个失败和取消分别标记。对比结果不写入普通对话上下文。客户端可使用本次请求编号核对结果，同一编号的重复请求不会发起额外模型调用。

- `POST /api/admin/model-config/probe` 接收 `revision`、`providerId`、`baseUrl`、`model`、`apiKey`、`operation`（`test` 或 `discover`）和 `confirm: true`。
- `GET/PUT /api/admin/model-finance` 读取或配置 `revision`、`currency`、`daily`、`monthly` 和 `rates`。每个费率有 `modelId`、可选成对的 `input` / `output`、`context` 和兼容性开关。费率输入和预算使用整数百万分之一币种单位。管理员总览为 `GET /api/admin/model-finance/usage`。
- `GET /api/model-usage` 读取本账号统计和全家预算提醒。附当前 `botId`、`sessionId` 可取得最近一轮上下文。
- `GET/PUT /api/bots/{id}/inference` 支持可选的 `temperature`、`maxOutput`、`reasoning`。
- `POST /api/chat/model-comparison` 接收会话范围、请求 `id`、`question`、带目录路由标识的 `targets` 及 `confirm: true`。重试核对使用相同请求。

### 失败后用备用模型重试

最新一条普通文本提问失败且服务端确认没有输出部分回复时，Android 和桌面可从该消息旁选择「用备用模型重试」。先选其他目录模型，核对原失败模型、重发问题、目标模型和文字／图文能力，再确认一次调用及可能费用。备用模型仅收到原提问的文本。历史、角色说明、记忆、引用、材料和联网操作都在本次发送范围之外。材料轮、引用轮、来源受限轮、曾输出部分回复的失败、取消及无法判定有无部分回复的旧失败记录均无法使用此入口。

重试仅影响此轮，后续仍用当前会话选择的模型。原模型的失败记账保留，历史标注原失败模型和实际回答模型，重试独立记为 `fallback_retry`。取消预览不调用模型。确认后失联可刷新历史核对结果。重放同一 `runId` 不产生第二次调用，也不会触发 AI 标题或自动记忆。

- `POST /api/chat/replies/fallback` 接收 `messageId`、新的 `runId`、当前会话 `routingRevision`、可选的 `botId` 与 `sessionId`。先传 `fallback: {}` 获取 `original` 和可用 `models`，再传所选模型的 `fallback: {modelId, destinationId}` 获取 `question`、`model`、`vision`、`scope: "question_only"` 和确认值 `confirm`。两个请求均只读取和校验数据。
- 用户确认后，将同一请求交给 `POST /api/chat/replies/stream` 或 `POST /api/chat/replies`，增加 `retry: true` 和 `fallback.confirm`。消息、权限、会话修订或目录目标变化会使旧确认失效。旧客户端的原模型重试规则继续适用。

## 第五阶段的资料和记忆操作

文件夹、批量导入和扫描 PDF 见[文档与个人知识库](documents.md)。群知识库、临时聊天、长期记忆管理、本地语音和常用提示词见[知识库、记忆和本地语音](chat-knowledge-and-voice.md)。
