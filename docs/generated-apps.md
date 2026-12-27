# 生成小程序底座协议（B）

## 安装与安全边界

只安装一个 Abu APK。用户已接受常规 WebView 的残余联网风险，不要求 OS 级彻底断网。生成页仍是不可信输入：宿主限制精确的虚拟 HTTPS 来源和三文件白名单，设置 CSP、禁止常规网络加载、外部导航、子框架、弹窗、下载、文件／内容访问、Worker 和设备权限；关闭 Cookie 和 DOM 持久化。受控端口不传令牌、系统密钥、任意 URL 或原生方法。上述设置不是绝对断网保证，不证明能覆盖 WebRTC 等浏览器能力或 WebView 漏洞。旧可信 personal-todo 协议与资源不变。

打开、刷新、读取和经原生确认的保存直接调用现有 Go API，不经过模型。只有显式生成／修改或请求 AI 数据建议才调用模型。没有生成或运行任意服务端代码，也没有另装组件。

## HTTP 入口

所有路由复用聊天所在的 Go 服务和端口；安卓使用当前设置的服务地址，`http://127.0.0.1:8080` 是本地开发示例，无需为每个小程序开端口。除两个 `/data` 端点外使用当前账号会话或兼容的开发 Bearer token；`/data` 只接受该生成应用的短期 `appToken`。不与旧 `/api/apps` 的会话密钥或目录混用。botId 必填，绑定生成角色而非授权。appId 由原生创建，格式 `gen-[a-z0-9][a-z0-9-]{0,47}`；任务 id、mutationId、激活请求 id 为 1–128 个 ASCII 字母、数字、下划线或连字符。新 appId 与 job id 分开；用随机稳定 ID，不从名称生成。

| 方法与路径 | 请求 → 响应 |
| --- | --- |
| `POST /api/app-drafts` | `{id,botId,appId,name,request,baseVersion}` → Job，首次 201，等价输入重试 200；新建 baseVersion=0，修改传已有资源版本 |
| `POST /api/generated-apps/{appId}/proposals` | `{id,botId,request,baseRevision}` → Job，同一任务 id 命名空间、同一幂等规则。绑定当前数据修订；只生成建议，不写数据 |
| `GET /api/app-drafts` | 200 `{jobs:[{id,botId,appId,kind,status,name?}],modelConfigured}`，创建顺序。列表不带正文或建议 |
| `GET /api/app-drafts/{id}` | 200 Job |
| `GET /api/app-drafts/{id}/progress` | 200 `text/event-stream`，事件只有 `data: {"phase":"queued\|waiting\|receiving\|validating\|ready\|failed\|cancelled\|interrupted"}` 加空行；仅 draft，先发当前阶段、变化才发、终态后关闭 |
| `POST /api/app-drafts/{id}/cancel` | 空 body → 200 Job；排队／运行可取消，终态原样返回，迟到模型输出不能覆盖取消 |
| `GET /api/app-drafts/{id}/repair` | 200 `{code,hint}`；读取可修复失败草稿的固定拒绝原因与修改提示 |
| `POST /api/app-drafts/{id}/repair` | `{id}`（新的任务 ID）→ Job；用户显式要求修复失败草稿时调用，首次 201，同一来源与新 ID 重发返回 200 |
| `GET /api/app-drafts/{id}/assets/{path}` | 200 原始资源，只能下载 ready 草稿；不签发草稿数据会话 |
| `POST /api/app-drafts/{id}/publish` | `{hash,expectedVersion,expectedRevision}` → 200 `{appId,version,revision}`；首次发布传 0/0，更新须与该草稿的基版本及当前激活修订一致 |
| `GET /api/generated-apps` | 200 `{apps:[{id,name,currentVersion,revision,versions:[1,...]}]}`，revision 是资源激活修订，不是数据修订 |
| `GET /api/generated-apps/{appId}/versions/{version}` | 200 Manifest |
| `GET /api/generated-apps/{appId}/versions/{version}/assets/{path}` | 200 原始资源，旧版本继续可读 |
| `PUT /api/generated-apps/{appId}/active` | `{id,version,expectedRevision}` → 200 `{appId,version,revision}`；显式切换旧资源，资源激活修订加一 |
| `POST /api/generated-apps/{appId}/session` | 空 body → 200 `{appToken,expiresAt}`；仅已发布应用，约 15 分钟，服务重启失效 |
| `GET /api/generated-apps/{appId}/data` | 200 `{revision,document}`，初始 `{"revision":0,"document":{}}` |
| `PUT /api/generated-apps/{appId}/data` | `{mutationId,baseRevision,document}` → 200 新快照；只从原生可信确认流程调用 |

Job 在 summary 字段之外返回 `request,baseVersion,error?,hash?,manifest?,proposal?,publishedVersion?`。kind 为 `draft/proposal`，状态为 `queued/running/ready/failed/cancelled/interrupted`。ready 草稿含 hash+manifest；ready 建议含 `proposal:{baseRevision,document}`。任务详细回执不返回角色系统说明、原始模型响应或令牌；旧文本任务列表不掺入生成任务。UI 聊天可保存 `botId + jobId` 链接，按 job 查询，不解析普通模型回复触发操作。

### 失败反馈与显式修复

草稿校验失败的 Job 继续返回 `status=failed`、`error=invalid_generated_output`，兼容现有客户端。原任务无资源清单，不能预览或发布。原生可读取 repair 的 `code` 并按下表显示中文反馈，`hint` 是服务端固定的英文修复提示。读取详情不会启动任务。

| `code` | 可显示的反馈 |
| --- | --- |
| `invalid_generated_output_outer` | 返回内容无法解析为一个完整 JSON 对象。可精简需求或要求完整返回一个对象。 |
| `invalid_generated_output_fields` | 需要且只允许 `index.html`、`app.css`、`app.js` 三个不同字段，值不能为 null。 |
| `invalid_generated_output_file_type` | 三份资源都必须编码成 JSON 字符串。 |
| `invalid_generated_output_file` | 需要非空 HTML、合法 UTF-8 字节、无 NUL；每份打包资源最多 64 KiB，JS 要预留包装空间。 |
| `invalid_generated_output_assets` | HTML 需引用同包 CSS 和普通 JS 脚本，各一次。 |
| `invalid_generated_output_save` | HTML 需有唯一的普通保存按钮 `<button type="button" id="abu-save">`。 |
| `invalid_generated_output_script` | JS 作者标记后缺少实现，需提供初始化、渲染和构建保存文档的逻辑。 |
| `invalid_generated_output_size`、`model_output_truncated`、`model_incomplete_output` | 返回超限或未完整结束。可缩小需求，保留最必要的交互后再生成。 |
| `invalid_generated_output`、`model_invalid_response` | 无法使用本次返回。可要求重新生成完整的三资源 JSON 对象。旧版草稿沿用通用错误码。 |

客户端接入时，在 repair 详情返回 200 的失败草稿上提供「修复生成结果（再次请求 AI）」。点击时创建一个新 ID 并 POST，继续跟踪返回的新 job；如果提交回执丢失，显式重发时复用该 ID。修复沿用原需求、应用、角色和基版本，仅附加固定校验反馈。POST 若复用了其他任务的 ID 则返回 409 `id_conflict`。GET 和 POST 对不支持修复的状态或建议任务返回 409 `draft_not_repairable`，跨账号或来源不存在返回 404。刷新原任务与观察进度只读，修复调用由用户发起，服务端不自动重试。失败产物及上游正文不会进入修复提示。原发布前置条件仍适用，激活版本已变化时可从当前版本显式新建修改。若需要改需求或修正已能安装但交互不正确的页面，沿用创建／更新表单，写明动作、实际结果和预期。当前安卓可用该表单手动提交，专用修复按钮与细类展示由客户端接入。

草稿进度流与任务查询共用同一端口和同一账号/开发令牌鉴权，`Cache-Control: no-store`，事件不返回正文、百分比、任务/应用 ID 或令牌，也不代表生成效果。它是只读观察者：`GET` 永不启动、重发或取消生成，断连或离页不影响 worker；普通聊天和建议协议不变。首次连接发该任务的实际当前阶段，之后只在阶段变化时发一次，终态（`ready/failed/cancelled/interrupted`）发出后关闭；客户端可忽略极短中间阶段。`waiting` 是已运行但还没收到非空正文，`receiving` 只在真正收到首段非空正文后出现（非流式提供方或极快阶段可能被跳过），`validating` 是模型已交回完整回复、正在做严格校验，`ready` 只在结果正规落盘后出现。每个进程最多同时保持 32 条进度流，单条流最多约 3 分钟；超出或单流到期时直接关闭连接，客户端保留原有手动刷新，不循环重连。`proposal` 任务拒绝该端点（409 `progress_unavailable`），流池已满返回 503 `progress_unavailable`；两者都在开流前按普通 HTTP 错误返回，没有任务时 404 `generated_not_found`，存储损坏 503 `storage_unavailable`。生成只把阶段状态放在内存中，不持久化正文、不按 token 写盘，也不靠后台轮询或定时器扫库。

Manifest 为 `{schemaVersion:1,appId,version,hash,entry:"index.html",assets:[{path,mime,size,sha256}]}`。草稿 version=0，发布为 1–16 的数字，资源固定顺序 `index.html,app.css,app.js`；bundle hash 是三个小写十六进制 SHA-256 顺次拼接后再做 SHA-256。清单必须与实际原始资源字节匹配，校验不证明内容可信。只允许固定路径精确读取，拒绝编码别名、查询和点路径。HTTP 资源头使直接加载不会授权脚本运行；宿主仍须核验来源、页面会话和应用数据权限，不能仅凭资源哈希放行越权请求。

发布绑定 draft hash、当前版本及单调资源激活修订；同一已发布草稿的原请求持久幂等返回历史回执，不再激活或调用模型，修改字段冲突；激活接口保留最近一次激活请求回执，过时修订冲突。数据与资源修订独立，版本发布或回退不改变数据。PUT 的最新一次 mutationId 与**完全相同的请求字节**重试不改变修订，异正文或过期修订为 409，不自动合并。服务端不会得到可信的 Android 点击证明；只向持有 appToken 的原生端开放，网页不能获取 token。不要把 receipt 当成本地缓存切换通知：下载并校验全包后，才允许切换本地已验证版本。

## 边界和错误

最多 15 个生成应用、16 版本/应用；无自动淘汰。三份资源各 ≤64 KiB、总 ≤192 KiB；HTML 非空，CSS/JS 可为空。自由生成页面，不是模板拼装。名称非空白且 ≤80 码点、需求非空白且 ≤4000 码点。数据为严格 JSON 对象、≤64 KiB（输入与规范化存储表示均校验）、最多 8 层容器；重复键、错误 Unicode、非有限或超出互通范围的数字拒绝。请求体上限 128 KiB。

每个账号/开发空间使用独立的 `generated.json.sqlite`。首次按原校验规则导入旧 `generated.json`，比对任务、包、版本、数据和回执后原子发布；原件不再写入。[备份与回退](household.md#旧数据迁移备份与回退)需要完整、同一时点的目录。日常受控 PUT 仅更新本应用当前 document、revision 和修改回执；不读取或改写生成任务/版本包。任务结果与 ready 状态按行原子保存，发布回执与应用版本指针在同一事务内更新。激活旧版本不回退应用数据。

历史终态不占用 300 个排队/运行席位。列表默认取最新 300 条摘要，页内依旧按创建顺序；满页时可用 `GET /api/app-drafts?before=<首条ID>` 显式读取更早页，短页/空页结束，不调用模型。原 GET 的字段形状不变；按 ID 详情及原提交的幂等重放不受分页影响。所有资源和保留记录仍受 **48 MiB 逻辑字节额度**（按旧快照等价编码，含未完成任务的终态预留）约束，15 个已发布应用、每应用 16 个版本及单文件大小限制不变。命中真实资源配额时拒绝超额写入，不自动删历史或提高额度。该额度不是 SQLite 索引、日志与备份的物理磁盘容量。

旧 text worker 轮流处理两类队列；仅三文件草稿生成（新建或修改，kind=draft）允许最多 90 秒，聊天、普通后台文本与数据建议仍最多 45 秒。模型 HTTP 请求遵守调用截止时间；未指定时默认 45 秒。三文件草稿使用流式 Chat Completions 单次请求（请求形状在发送前确定，失败不转发第二次），使首包更早返回；对 docs/model-adapter.md 记录的 `https://magpie.home.jimxl.com/v1` + `group/deepseek-flash-4.1` 组合，仅三文件草稿流的请求体额外带顶层 `thinking:{"type":"disabled"}`（已实测首次 ready 的唯一差异）；聊天、普通文本、建议以及其他服务或模型请求字节不变。累计回复以 768 KiB 为界，仍走同一严格解析与三文件校验，未正常结束、上游截断或超限都不会 ready。草稿流失败时另写一行服务端日志，只含失败类别、是否已见 HTTP 响应头与首段正文及对应毫秒数（`headers=none|seen@ms`、`first_text=none|seen@ms`、`frames=true|false`、`aux=true|false`、`total_ms`）。`frames` 表示是否读到至少一个完整 SSE 数据帧（注释或 keep-alive 行不算帧），`aux` 表示有完整帧但不含任何回复正文（例如只有 role、usage 或空 delta）；两者只用来区分“已出流但没有正文”与“连帧都没读到”，仍不能据此断定上游内因，不含提示、任务/应用 ID、地址、模型名、令牌、响应头值或正文；只含空白字符的 delta 不记为首段正文（与最终空回复判定一致），空白本身仍照常进入内容与回调；该日志只描述 Go 适配器看到的 HTTP 阶段，不能推断上游内因。草稿输出可以是裸 JSON 对象，也可以整段只由一个 Markdown json 围栏包裹（开头行为 ````json```、结尾为独占一行的 ````````，围栏内外只允许 JSON 空白，即空格、TAB、CR、LF，其他 Unicode 空白（如 U+00A0）一律拒绝，JSON 字符串内部的合法字符不受此限）；只剥除这一层，不改动任何文件内容，不从散文或多块中提取，也不修复截断或破损 JSON。草稿校验不通过时另写一行 `generated draft output rejected reason=size|outer|fields|file_type|file|assets|save|script`，同样只含固定类别，不含正文、键名或提示；语法或外层问题（缺括号、坏 JSON、尾随文字、非对象）归 `outer`，只有合法 JSON 对象的键集合/重复/缺键/额外才归 `fields`，类型不符归 `file_type`，文件约束归 `file`。流中第一个非空终止原因即为结论：带终止原因的帧可以携带最后的正文，其后任何新增正文或第二个终止原因都是非法响应（`model_invalid_response`），只允许 usage-only 块、注释/空帧与 `[DONE]`；聊天流共用同一解析规则。聊天、普通后台文本与数据建议仍为非流式。更早取消或截止优先，超时不自动重发；角色说明和建议的输入数据在提交时冻结。运行中断重启转 interrupted，不重发模型；从未发出的 queued 工作可正常开跑。生成模型输出必须完整 JSON，超限或无效只记录通用错误，不截断代码后置 ready。失败原因写在 job 的 `error`：`model_timeout`（本地期限到）、`model_http_<状态码>`（上游返回非 2xx）、`model_connection_failed`（连接或读取中断）、`model_output_truncated`（上游 finish_reason=length）、`model_incomplete_output`（其他不完整回执，如工具调用或空内容）、`model_invalid_response`（JSON、编码或大小不可用）、`model_failed`（未分类）；只含类别与 HTTP 状态码，不含提示、回复、地址或供应商正文，仍不自动重试。一个空间只允许一个服务进程。

通用错误 `{"error":"..."}`：400 `invalid_generated_request`；401 `unauthorized/invalid_app_token`；403 `app_scope_mismatch`；404 `generated_not_found/bot_not_found`；409 `id_conflict/revision_conflict/mutation_conflict/version_conflict/draft_not_ready/draft_hash_conflict/publication_conflict/generated_job_limit/generated_app_limit/version_limit/generated_storage_limit/progress_unavailable`；413 `body_too_large`；503 `generation_unavailable/storage_unavailable/progress_unavailable`。损坏生成文件不会被覆盖，不阻断旧聊天、任务及内置应用。

## Android 共享与原生接入

`GeneratedAppsClient(http)` 使用现有禁止重定向的 HttpClient。方法（dev 表示开发令牌）：
- `createDraft(dev, DraftRequest): GeneratedJob`、`propose(dev, appId, ProposalRequest): GeneratedJob`、`jobs(dev): GeneratedJobs`、`job(dev,id)`、`cancel(dev,id)`。
- `publish(dev,draftId,hash,expectedVersion,expectedRevision)`、`activate(dev,appId,requestId,version,expectedRevision)` → GeneratedPublication。需用户确认，不能由页面触发；复用稳定参数重试。
- `catalog(dev): List<GeneratedApp>`、`manifest(dev,appId,version)`、`asset(dev,manifest,path,draftId=null): ByteArray`。下载、缓存均验证 MIME/长度/摘要；`draftId` 仅用于 version=0。
- `openSession(dev,appId)`、`data(session)`、`write(session,GeneratedUpdate)`；客户端无隐式续期、重定向或模型/写入重试。共享 Android HTTP 工厂关闭 OkHttp 连接故障恢复，也禁止把 `503 Retry-After: 0` 当成自动重发指令（仍保留 503 状态和正文）。写入后丢回执须视为未确认，保留原请求供刷新后显式重试；协程取消继续向上传播。

同 APP 模块中，按每次令牌会话创建 `GeneratedRuntimeState(GeneratedRuntimeNetwork(client, dev), cacheRoot, dev, identityStillActive, changed)`。原生准备 `openPreview(jobId)` 或 `openPublished(appId, version?, online)` 后，在主线程调用 `GeneratedPageHost.mount(context, runtime, page, dark, onFailure): GeneratedWebView` 并挂入原生容器；一个页面仅可有一个宿主。离开入口或切换主题重建时调用 `view.release()`；有待确认变更时保持当前 WebView，处理后才应用主题重建。换身份先 `runtime.retire()`。原生确认 UI 使用 `changed` 中的 `approval`；渲染出错时通过 `onFailure(code)` 回到原生出口，不自动重开。API 29+ 监听 renderer 无响应，API 26–28 保留原生退出及 renderer 崩溃处理；不提高 minSdk。缓存按身份、appId 和版本隔离。

### 页面端 ABI（v1）

- 将 CSS 和脚本分别从 HTML 引用为 `./app.css`、`./app.js`；不使用内联脚本、外部库、数据 URL 脚本或网络请求。`app.js` 加载即监听 `window` 的 `message`，以便收到完成加载后发送的握手。
- 当 `event.data === "abu-generated-v1"` 且收到一个端口时，绑定 `event.ports[0].onmessage` 解析 JSON，再 `port.start()` 并发送 `port.postMessage(JSON.stringify(["read"]))`。只接受首次端口。入口绑定宿主的当前页面、身份和来源；页面不能选 appId、身份、URL 或 native 方法。
- 状态形如 `{revision,document,mode,theme,snapshotTimeMillis?,error?,localDraft?}`。theme 为 `light/dark`；mode 为 `preview/online/pending/offline/unavailable`。联机保存需要原生确认。离线可显示本机草稿，原生兼容编辑入口不要求旧版 helper 支持离线提交。unavailable 的空对象只是占位，不是已确认的生产数据。
- “刷新”再次发送 `["read"]`。在线对当前应用发起实时 Go 读，单在途；预览始终是空的示例数据，不开生产数据会话；显式离线从本机日志返回确认快照或草稿，不访问 Go。超限、畸形、忙、读取失败分别使用 `rate_limited/invalid_message/busy/read_unavailable`，离线或不能提议使用 `offline/proposal_unavailable`。页面读取不能代替原生显式刷新，从而解锁未确认写入。普通连接故障可保留只读快照；当前页的数据读取或原生刷新若收到明确授权拒绝（401/403、`unauthorized`、`invalid_app_token`、`app_scope_mismatch`），立即关闭该页和端口，不向生成页返回快照。私有确认快照及未确认写入日志保留，供以后合法恢复。
- “保存”发送 `["propose",revision,document]`（发送 JSON 字符串，最多 64 KiB 文档，整消息上限 64 KiB + 128 字节）。原生展示确认后才写入；无网页确认命令。桥每页每秒最多 12 条进入处理，离开、切换身份或 renderer 退出后旧端口关闭。页面收到状态或错误后渲染即可，勿自动高频重试。

原生确认状态绑定当前页面，不信网页自报身份。原生决定页面来源、绑定应用和会话代次；固定消息格式 `["read"]` 或 `["propose",revision,document]`，有限大小/速率，不能选择 app、命令、路径或自带确认布尔值。`reviewModelProposal(page,jobId)` 在当前身份下重取 job 并验证归属和修订。原生应展示 app、旧文档与新文档，调用 `confirm(page,ticket)` / `dismiss(page,ticket)`；票据一次性、最多一个且 60 秒过期，换页、换身份或修订变更即失效。下一条页面消息或原生提议会清掉过期票据，合法新提议可直接换票，无需定时器。确认后先保存原 mutationId/baseRevision/document；每次发送前锁定重试，只有收到响应并持久化确认态才解除。取消、网络异常或确认态落盘失败均不报成功；必须显式 `refresh(page)` 成功后才能 `retry(page)`，不会后台排队；冲突保留正文，原生可审阅后 `discardPending(page)` 并新建变更。不允许重放旧票据。

### 作者格式 abu-page v2（当前生成使用）

模型在 `app.js` 第一行写 `// abu-page v2`，定义三个入口及需要的业务辅助函数。提示要求输出完整的单行三文件 JSON，整包建议约 4,000 字符。HTML 属性和 JS 字符串优先用单引号，外层仍遵守 JSON 转义，作者标记后的换行写作 `\n`。优先精简样式及重复逻辑，保留所需交互和数据契约。宿主在 DOM 就绪后运行 `init()` 一次，后续用最新宿主状态调用 `render(state)`。校验器检查作者标记后的正文以及 HTML 的本地资源引用和保存按钮。校验器不执行生成脚本，交互仍需预览及安装后验证。

上游报告 `finish_reason=length` 时，显式修复从原需求及已有基版本重新生成更紧凑的完整包，给三个字符串和最终闭合括号留空间。约 4,000 字符是写作目标，流式适配器的累计正文上限仍为 768 KiB，整段 SSE 响应上限为 4 MiB，单份打包资源上限为 64 KiB。流式请求沿用上游配置的 token 预算。

- 在 `init()` 给新增、编辑、打卡、筛选等普通操作绑定事件，操作后立刻重绘。这样的监听器属于页面业务。用页面内文字提示无效输入，保存交给原生对比确认。
- 分开保留宿主文档和本页暂存。明细、汇总和 `buildDocument(state)` 使用同一份合并后数据；保存输出是包含所有暂存变更及原有未改字段的完整 JSON 对象。无效或无变更返回 false。包装为唯一的 `#abu-save` 绑定保存事件，构建函数不提交、不清理暂存。
- 取消、冲突、离线、确认途中及错误状态保留暂存。仅在无错误、无 `localDraft` 的新版 online 确认快照中逐项核对暂存效果，清理已落入快照的项。同项冲突由用户审阅，禁止静默覆盖或自动重提。稳定记录 ID 或业务键保证已保存记录重开后只出现一次。修改界面应读取原有数据结构。
- `localDraft` 沿用现有页面端 ABI，由新版包装传给 render；为真时包装不会发出保存提议。原生仍负责未确认写入、冲突处理和票据失效。打包后的最终字节计入 64 KiB，参与哈希和预览/激活。修改时上下文剥除固定包装并还原对应作者标记，业务正文逐字节保留。

旧 `// abu-page v1`、`// abu-sdk v1/v2` 及无标记资源继续支持现有打包方式和已发布字节。生成任务要求使用新版作者格式，对旧格式仍提供原协议兼容。

### 可选页面 helper（abu-sdk v1/v2）

兼容资源可以在 `app.js` 第一行使用 `// abu-sdk v2` 或 `// abu-sdk v1`。v2 在 v1 助手之外追加一个保存绑定函数。该标识必须独占第一行（允许行尾 `\r`）；严格解析三文件后、判定大小与生成清单前，该行替换为固定 helper，其后每个字节原样保留。没有标识的草稿保持原字节。

- 大小上限、清单摘要、预览下载和发布激活都按打包后的最终字节计算；helper 计入 `app.js` 的 65536 字节上限。模型再次修改同一应用时，上下文里的 `app.js` 是标识行加它自己的业务代码，不重复包含 helper。
- helper 只实现本页 ABI，不增加原生能力、不包含业务或界面模板：加载即监听 `message`，只接受首个 `abu-generated-v1` 端口，`port.start()` 后发送一次 `["read"]`；收到 JSON 状态后规范化并回调页面。
- 保存路径用一次 `Abu.bindSave(button, buildDocument)` 绑定普通 `<button type="button">`：builder 是纯函数，只从页面自己的字段构造并校验数据，有效时返回替换 document 对象，无效时返回假值；helper 只在宿主允许保存时调用既有 `Abu.save`，同一按钮重复绑定不会增加第二个监听，因此一次点击最多一次 propose。页面不得自行添加保存监听、调用 confirm/alert/prompt 或任何网页对话框，也不得伪造同意或写成功；唯一确认由宿主原生完成，错误用页面内提示展示。
- 宿主 CSP 的 sandbox 不含 `allow-forms`，且 `form-action` 为 `none`：`<form>` 的 submit/onsubmit/requestSubmit 以及任何依赖浏览器默认提交的保存都会被阻断，`preventDefault` 也不解除，所以不要用表单保存。已安装且用表单或网页 confirm 的旧版本不会被静默改写或重发；用户需生成新版本并在原生确认中安装修正。
- 页面 API：`Abu.onChange(fn)` 注册渲染回调并立即以当前状态调用一次；`Abu.state` 是最近状态；`Abu.canSave()` 仅在 online 且无 `error` 时为真；`Abu.refresh()` 重新发送 `["read"]`；`Abu.save(document)` 仅在 `canSave()` 为真且 `document` 是普通对象时发送 `["propose",revision,document]`。返回值只表示是否已发出，不代表写入成功：仍需原生确认，`pending/preview/offline/unavailable` 或带错误的状态下不发送，页面应渲染错误而不是重试。
- helper 与自由代码仍是不可信内容，来源、会话、确认、限速和资源校验全部不变；它不能选择 appId、身份、URL 或原生方法。


## 正式 Android 入口

### 把聊天变成可重复使用的工具

1. 在角色聊天里讨论工具要记录什么、怎么算、怎么展示。从对话菜单点「沉淀讨论为小程序」，也可从一条已完成回复进入。只引用当前会话已完成的问答；在表单中勾选、删减或补充，核对最终会发送的需求。没有聊天记录时仍可从小程序中心直接创建。
2. 选新建并填名称，或选已有小程序生成新版本。点「开始生成」才请求 AI；刷新任务只查询进度，不会再请求 AI。成功后先预览，再在原生确认框核对并安装。生成失败不替换已安装版本。
3. 此后从「小程序」直接打开独立界面，无需回到原聊天。界面的计算和交互由生成页面执行，读取和经确认的保存走原有 Go 服务，不逐次调用 AI。更新仍需核对并确认；回退只切换页面资源，不回退数据。这不是无人值守的服务端定时任务。

如果生成页能打开但按钮没有效果，任务的「已就绪」只说明资源包校验通过，不代表每个业务动作都正确。回到角色聊天，选**更新已有小程序**而不是新建，说明点了哪个按钮、实际发生了什么、预期是什么。预览新草稿，先试录入与计算，再确认安装；在已安装页面试一次取消保存和一次确认保存，关闭重开核对记录。没有确认更新前，旧版仍可用。

长期使用时，手机连接[家庭账号的同一个 Go 服务](household.md)，保留原 `ABU_DATA_DIR`：资源版本与数据都在该账号的 `household/<账号>/generated.json.sqlite`。停用模型不影响已安装应用通过 Go 查询或保存；Go 离线时可用最近的确认快照和已经验证的页面资源，在原生入口编辑本机草稿；不会写入服务端。无需为单个小程序另装 APK、另起服务或开放端口。

- 在设置应用开发令牌，从“小程序 → 创建小程序”填写名称和需求、选择作者角色；也可在角色对话标题栏打开“此角色的小程序操作”，由当前角色发起生成、修改或数据建议。普通模型回复不会自动触发小程序操作。
- “生成与建议任务”可返回原任务手动刷新、取消或查看结果。超时后在同一令牌会话内用“重试原生成请求”复用原编号与正文。旋转或进程重建遵循现有登录策略，需重新应用令牌；已进入后台的任务可从任务列表找回，未提交的表单与仅在内存中保留的生成／版本请求不跨重建。
- 草稿预览不读取生产数据。“核对并安装”展示与资源指纹和激活修订绑定的原生确认；取消不会发布。运行期间“版本管理”可明确下载、更新或回退，数据修订保持独立。未确认数据写入时不可切版。
- 网页拟议和 AI 数据建议都要在原生对比后确认。数据写入未确认时，原请求保存在当前身份的应用私有存储。先用原生“刷新数据”，再人工重试；刷新网页本身不能解锁。应用已有确认快照时，可用“原生离线编辑”维护本机草稿。联网后由用户显式刷新和同步；发生冲突时查看基准、本机方案和服务端版本，再决定保留哪份或手动合并。不会后台发送草稿。旧版客户端如果没保存基准正文，不用后来读取的版本冒充原基准。
- 资源通过校验或已就绪不等于每项业务功能通过。常规 WebView 防护不等于 OS 级绝对断网。
- 断网冷启动时，曾验证过的家庭登录可从恢复页选“打开本机小程序”，继续编辑该身份已缓存的安装版本。该入口没有联网业务操作；回恢复页、联网后重试登录验证，再选择是否同步。明确失效的会话不展示缓存。

## 费用记录与习惯打卡隔离验收

2026-12-27 使用隔离合成账号，在 Go 服务和断网隔离的 Chromium 中验收真实模型产物。Chromium 使用测试宿主模拟页面消息端口与确认状态。本轮未在 Android 真机上执行。

| 轮次 | 费用记录 | 习惯打卡 |
| --- | --- | --- |
| 第一轮 | 首次生成用时 16.52 秒，因 JSON 外层校验失败，修复详情为 `invalid_generated_output_outer`。一次显式修复用时 32.82 秒，因上游截断以 `model_output_truncated` 失败。两次均无可发布结果。 | 一次生成通过，用时 34.48 秒，发布 V1。 |
| 更新提示后 | 沿用原需求，一次生成通过，用时 15.56 秒，发布 V1。 | 沿用原需求，一次生成通过，用时 15.97 秒，发布 V1。 |

两轮共使用 **5 / 6 次**累计真实模型调用预算，5 次调用有 3 个草稿就绪。更新提示后的两个样本均一次通过，样本结果不能外推为任意小程序的生成成功率。

第二轮两款应用均完成三文件预览、确认发布和数据写入。发布前的应用会话请求返回 404，另一合成账号查询不到草稿、目录条目或应用会话。相同写入重发返回原回执，写入标识冲突或数据修订过期返回 409。停用模型配置并重启 Go 服务后，旧令牌返回 401，新会话读到原文档及字节一致的 V1 脚本，两款应用均成功写入修订 2。

断网隔离的 Chromium 验证了两款页面的握手、预览禁止保存、在线录入和提出保存。无效输入被阻止或得到页内提示。模拟取消确认后暂存保留，能够再次提出同一变更。模拟确认回执后暂存清理，再点保存不会重复提议。本轮确认发布由验收流程通过 Go 接口完成，Android 预览、原生确认和 WebView 交互仍待目标版本实机验收。

脱敏证据位于本机 `~/.local/state/agent-artifacts/abu/2026-12-27-miniapps-real-model/` 下的 `summary.json` 和 `summary-round2.json`。

## 本轮真实验收

以下是阅读记录 V3 的历史 Android 真机验收。

**当前可用：Reading Log Final V3。** 登录原账号，在「小程序」打开该工具。填写书名、日期和页数，每条点 **Add row**；明细、当日合计与书名汇总随暂存行更新。点 **save** 核对原生前后对比，再确认写入。取消不改后台数据，仍可在本页继续编辑；未确认的暂存不等于已持久化。

- **创建与下发：** 从实际聊天问答创建同一应用，模型生成 HTML/CSS/JS，手机显示任务进度。预览、取消安装、确认激活、后续聊天修改与版本回退均走原 Go 服务。V3 安装前取消保持 V2 和数据修订 2；确认激活保留已有记录和旧资源。
- **业务结果：** 原记录 30 页；次日同书增加 7、9 页后，明细为三行，书名汇总为 46 页，当日合计为 16 页。V3 的书名汇总位于明细上方。原生对比从 `[30]` 到 `[30,7,9]`；取消后后台保持修订 2，暂存仍在。复审并确认后只写入一次（修订 3）。停用模型后刷新、关闭重开，手机与 Go 数据一致、没有重复记录。
- **建议与历史版本：** 在同一应用的早期版本上，真实 AI 建议把 23 页改为 30 页，取消不写、确认后页面与 Go 同步。V2 曾因遗漏暂存行、未显示书名汇总而回退，旧数据未丢失。V3 由同一聊天的一次真实修复更新生成，保留旧版本但日常使用选 V3。
- **验证范围：** 指定设备 Android 16、正式 MainActivity、当前单 APK、隔离家庭账号。另用受控资源核过双账号隔离、离线只读、并发冲突与主题。V3 的资源包 SHA-256 为 `12d399b370df023827c9b8b4e874eda7433a0a4a30b567e8770fa679a20c544b`。本次修复用 1 次真实请求，全程累计 11 次。通过的是实测应用与路径，不保证任意生成程序都正确。

临时测试服务与 ADB 转发已停止；V3 资源和修订 3 的数据保留。续用同一实例时，恢复**原持久数据目录**及同一 Go 服务地址，使用原账号打开应用即可；不要指向空目录。创建或修改需要后端加载已授权的模型配置，已安装工具的查询、计算和确认保存不需要模型。未部署生产服务。
