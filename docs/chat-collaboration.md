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
