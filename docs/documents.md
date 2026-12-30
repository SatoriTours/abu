# 聊天文档与个人知识库

文档接口使用既有账号登录和 `/api/chat/` 路由。导入、清单、阅读、检索、加入个人库、删除和使用预览均**不调用模型**。只有用户确认了文档清单、问题/总结/比较指令、入选原文和目标模型，且客户端携带预览回执创建并生成该轮时，服务端才将入选原文发送给该模型。

支持 TXT、Markdown（`.md`/`.markdown`）、CSV、DOCX 和 PDF。PDF 逐页提取，阅读、检索和回答的来源均可定位到原始页码。扫描页须明确选择服务器本地 OCR。已有原生附件窗口、PDF 本地预览与“选择单页图像发送”仍使用原有附件协议。

## 范围与生命周期

- 临时文档默认绑定当前 `botId` + `sessionId`。省略时为 `abu` + `default`；客户端操作非默认对话时，应显式传这两个 ID。其他会话/角色不可阅读、检索或注入。临时文档正常重启后仍在，直到显式删除、清空对话、删会话、删角色或删除账号。删除单条聊天消息不等于删除临时文档。
- 个人库用 `scope=library`，不用传 `botId`/`sessionId`，同账号在角色、会话、设备间共享，不随删角色或清空对话消失。另一账号不能看到。可明确直接导入个人库，或从当前会话将临时文档**复制**入库（新 ID，原临时文档不变）；不会扫描历史聊天/材料或自动加入。
- 库和会话文档操作是各自的快照。跨端重新进入、恢复前台及写操作后刷新相应的清单。文档变化本身不产生聊天同步事件；含文档的消息和回复仍沿用普通聊天同步、历史与按 ID 读取。
- 删除清除可用正文，不回收已发送给模型的内容或已存聊天回复。旧来源定位可保留作为已发送记录，回看显示“已删除/不可用”。删除完成后无新检索和注入。若此文档正在生成，删除返回 `409 document_in_use`；等待或按既有聊天协议取消，等这一轮结束再删除。
- 保存脱离原文件路径的展示名、解析正文和定位，不留原始文件二进制。删除不是对底层 SQLite 自由页或外部备份的物理擦除承诺。

## 文档 API

以下路径前缀均为 `/api/chat`，私有请求使用现有 bearer 登录头。所有查询参数按 UTF-8 URL 编码；响应错误为 `{"error":"错误码"}`。默认临时范围；表中“范围”指临时范围参数或 `scope=library`。

| 方法与路径 | 参数 / 成功响应 |
| --- | --- |
| `POST /documents` | 查询：`name`、`uploadId`、范围。请求体为原文件字节（`application/octet-stream`），不是 JSON、base64 或 multipart。201 元数据；同请求重试 200。 |
| `GET /documents` | 查询：范围。200 `{"documents":[元数据...]}`，按最新写入倒序。 |
| `GET /documents/{id}` | 查询：范围，`offset`（从 0，缺省 0）、`limit`（1–50，缺省 20）。200 元数据加 `segments:[{segment,page?,text}]` 和可选 `nextOffset`。段号从 1，可用 `offset=segment-1&limit=1` 定位；PDF 页码从 1 起。 |
| `GET /documents/search` | 查询：范围、`q`（1–120 码点）、可选 `documentId`。200 `{"hits":[{documentId,name,scope,segment,page?,excerpt}], "more":false}`。大小写不敏感的字面关键词，按文档新旧及段号，最多 30 个命中；`more:true` 时缩小查询或指定文档。返回原文片段，不解释为问答命中；相邻段不作跨段短语查询。 |
| `POST /documents/{id}/library` | **临时**范围、查询 `uploadId`、空请求体。201 新个人文档元数据、同请求重试 200。 |
| `DELETE /documents/{id}` | 查询：范围。200 `{"id":"…","deleted":true}`；重复删除/不可见返回 404，不应按失败恢复 UI 中已删除条目。 |
| `POST /documents/{id}/preview` | 不带查询参数。JSON：`{botId?,sessionId?,mode,content,modelId,destinationId}`，目标范围总是**当前会话**，允许选同账号的个人文档或这个会话的临时文档。200 `{selection,document,segments}`。 |
| `POST /documents/preview` | 不带查询参数。JSON `{botId?,sessionId?,documentIds,mode,content,modelId,destinationId}`。目标范围为当前会话。200 `{selection,documents:[{document,segments}]}`。 |

元数据为 `{id,name,format,scope,createdAt,segmentCount,textBytes,folderId?}`。ID 由服务端分配，不当文件路径使用；展示名不得含路径分隔符、控制字符等。端上为每一次独立导入/复制生成新 `uploadId`（例如 UUID，只允许 1–128 个 ASCII 字母、数字、下划线或连字符），网络重试按原参数重发；更改原文、导入范围或 OCR 选项应换键。内容、范围或操作不一致、或首次写入的文档已删除，返回 `409 document_upload_conflict`，不会重新创建。回执账户内跨会话持久化，只存操作键和文档 ID。

### 文件夹、批量导入与问句检索

个人库最多建立 32 个文件夹。通过 `GET/POST /documents/folders` 列出或创建，创建给出 `id` 和 `name`。用 `PUT/DELETE /documents/folders/{id}` 带当前 `revision` 改名或删除空文件夹。文档移动用 `PUT /documents/folder-moves/{id}`，提交 `{folderId,previous}`，空 `folderId` 表示移出。导入及检索查询可附 `folder`。文件夹删除拒绝非空目录。

Android 一次从系统选择多个文件，桌面可在上传确认前逐个加入同一批。每批最多 8 个、每个最多 4 MiB，沿用单文件回执，逐项列出成功和失败。未知结果按原回执核对。同账号文件夹和库可跨设备访问。检索附 `mode=question` 时，服务端按问句中的词筛选相关段落，去除常见停用词。返回可定位的原文片段，仍需另行选择文档并核对实际发给模型的段落。

### 扫描页的本地 OCR

上传 PDF 时可显式加入 `ocr=eng`、`ocr=chi_sim` 或 `ocr=eng%2Bchi_sim`。Abu 先用隔离的 PDFium 提取文字，仅将缺少文字的页渲染并经标准输入交给同一服务器上的 Tesseract。服务端须准备 `tesseract` 可执行文件及相应语言包。OCR 最多处理 12 个扫描页，单页识别限时 9 秒，整次 PDF OCR 限时 45 秒。扫描结果的段落、检索结果及回答引用均标 `ocr:true` 及原始页码。任一页空白、加密、无法识别或处理超限时拒绝整个导入。

缺少引擎或所选语言包时返回 `pdf_ocr_unavailable`，检查部署后再按原回执重试。识别为空时返回 `pdf_ocr_no_text`，可检查扫描清晰度、语言或分拆文件后重新选择。

### 端到端示例

以下省略公共域名和 bearer 头，示例 ID 用真实响应替换：

```http
POST /api/chat/documents?botId=abu&sessionId=work&uploadId=upload-a&name=orchids.txt
Content-Type: application/octet-stream

种植报告

兰花在五月开放。颜色为蓝色。
```

服务端返回 201 和临时文档元数据。先用 `GET /api/chat/documents/doc-...?...&limit=1` 在本机预览正文。如果用户点击“加入个人库”，调用 `POST /api/chat/documents/doc-.../library?botId=abu&sessionId=work&uploadId=add-a`，使用响应里的新库 ID。例如 `GET /api/chat/documents/search?scope=library&q=兰花` 可离线于模型检索。

发问前，按既有材料预览规则从会话模型快照和 `GET /api/bots/models`（`Abu-Chat-Workflows: 1`）获取有效的 `modelId` / `destinationId`。默认模型的 `modelId` 为空字符串：

```http
POST /api/chat/documents/doc-.../preview
Content-Type: application/json

{"botId":"abu","sessionId":"work","mode":"ask","content":"兰花是什么颜色？","modelId":"","destinationId":"当前目标回执"}
```

在原生确认界面展示实际文件名、模式、有效模型和响应中所有入选 `segments`（含段号/页码和原文）。取消确认不发请求。切换文档、会话、模式、目标或编辑问题后，丢弃旧预览，重新请求并确认。用户确认后，复制预览响应中服务端给出的整个 `selection` 对象（它包含 `id,mode,modelId,destinationId,selectionId`）：

```http
POST /api/chat/messages
Content-Type: application/json

{"id":"m-1","botId":"abu","sessionId":"work","content":"兰花是什么颜色？","document":{"id":"doc-...","mode":"ask","modelId":"","destinationId":"当前目标回执","selectionId":"原样返回的冻结标识"}}
```

随后走既有回复协议，端上保持同一 `runId` 作传输重试，主动重试/重生成新建轮次 ID：

```http
POST /api/chat/replies/stream
Content-Type: application/json

{"botId":"abu","sessionId":"work","messageId":"m-1","runId":"run-1"}
```

`POST /api/chat/replies` 同样支持。SSE 的 `done` 帧、普通回复、聊天历史和消息详情可见 `documentSources:[{documentId,name,scope,segment,page?}]` 与 `usesSource:true`。这些是服务器**实际入选**的来源，不代表模型中每一句均有依据；不要用模型自行生成的引用替代它们。临时来源回看用该消息的 role/session；个人来源用 `scope=library`。选中文档的轮次不支持就地编辑（`409 document_repreview_required`）：编辑需新预览与新消息。普通后续消息不自动携带文档，不把该轮问题/回复送进隐式聊天上下文、历史召回、自动记忆、协作或联网工具。此轮只发送确认的文档段落和当前问题，不叠加历史普通附件、历史或记忆。原有单附件对话的行为不变。

### 多文档预览与回复

多文档请求按客户端选择顺序携带 1–4 个唯一 `documentIds`。可以同时选择当前会话的临时文档和同账号个人库。模式为 `ask`、`summarize` 或 `compare`，比较至少需要 2 份。旧的单文档路径继续接受 `ask` 和 `summarize`。

```json
{
  "botId": "abu",
  "sessionId": "work",
  "documentIds": ["doc-first", "doc-second"],
  "mode": "compare",
  "content": "比较两份报告中的种植建议",
  "modelId": "",
  "destinationId": "当前目标回执"
}
```

响应 `documents` 按输入顺序返回每份 `document` 元数据以及全部入选的 `segments:[{segment,page?,text}]`。确认界面需展示**每份来源**的文件名、原文、段号、PDF 页码及本轮的模式和目标模型。确认后把完整的 `selection:{documentIds,mode,modelId,destinationId,selectionId}` 原样作为 `POST /api/chat/messages` 的 `document`。随后按上述回复和 `runId` 协议操作。更改文档、顺序、问题、会话、模式或模型时应重新预览和确认。按 `documentId` 对扁平的 `documentSources` 分组，可区分同名文档。

回执冻结文档顺序、每份入选段、问题、会话和模型目的地。所有源在创建消息和开始生成时重新校验。生成过程中任何入选文档都受删除保护。删除其中一份后，已有回复仍可读取，新的重试或重新生成会因来源不可用而失败。

## 边界与反馈

- 上传文件 ≤4 MiB、解析文本 ≤256 KiB、最多 512 可定位段、每段 ≤1000 码点。TXT/Markdown 是 UTF-8 原样文本阅读，规范换行并按空行分段；不渲染 HTML/执行脚本。CSV 解析引号与多行字段，按输入记录保留文本，不计算公式。DOCX 读主正文（包括表格段落），不执行内容、不加载外链、宏、嵌入件、页眉页脚或图像文字。DOCX 最多 256 ZIP 项、声明并实际读取的解压数据至多 8 MiB。文件过大、损坏、非 UTF-8 或无可读正文不会作为成功导入。
- 每账号最多 32 份活文档（个人和临时合计）、每个会话最多 8 份临时文档、最多 4096 个成功导入/复制操作的持久回执（删正文不回收回执，达到上限拒绝新写入，避免旧重试复活；成功重试仍可用）。过载 `429 document_busy` 时允许用同一操作键稍后重试；配额 `409 document_quota`，活文档额度可通过显式删除腾出。
- `ask` 在每份指定文档全范围做词法检索，优先较强词项/中文相邻字命中，每份最多选 6 段。语义近义或跨段短语可能未命中。任一份无实质命中返回 `422 document_no_match`，不会调用模型。
- `summarize` 和 `compare` 按文档、段落顺序打包全部解析段。含来源标签的材料总上限为 524288 码点，最多 198 条材料消息，每条至多 3800 码点，外加系统指令和原问题。超过任一上限返回 `422 document_summary_limit`。一次已确认的生成只发起一次模型请求，模型上下文不足时按生成失败处理。
- PDF 最多 512 页。逐页提取在无宿主目录挂载的独立 WebAssembly 实例中进行，每次最多 64 MiB 线性内存，全服务最多 2 次并行 PDF 提取（线性内存合计上限 128 MiB），每次至多 10 秒。独立页树校验还会核对实际页数，防止 PDF 页数声明错误导致丢页。取消、超时和失败都会释放实例与名额。过载返回 `429 document_busy`，可用原上传键重试。
- PDF 加密（含空用户密码）返回 `422 pdf_encrypted`。未选择 OCR 且任一页无可提取文字时返回 `422 pdf_no_text`。解析失败、页树页数不一致或交叉引用损坏返回 `422 invalid_document`，超时返回 `422 pdf_extraction_timeout`。拒绝时整份文档不入库。
- 其他文件错误包括 `400 invalid_document_name`、`413 document_limit`、`415 unsupported_document_format` 和 `422 invalid_document / empty_document / unsafe_document`。控制面：未登录 `401`；超域/不存在 `404 document_not_found` 或会话不存在；`409 document_scope_changed`、`document_selection_changed` 或 `material_model_changed` 时刷新并重新确认，不自动用别的模型。目标模型或底层目的地改变时返回 `material_model_changed`，回执、问题或来源冻结校验失效时返回 `document_selection_changed`。已建轮次仍可按既有协议重试，前提是文档和会话存续、冻结校验与底层模型目的地不变；OpenAI 适配器重启后未提交的预览回执需刷新。
- `document` 与普通 `material`、消息引用、提醒以及回复的自动查询/恢复查询互斥。文档源消息也不能作为引用或定向协作的来源。模型输出即使含工具样式的 JSON 也只作为普通回答，不执行。文件名、正文、搜索请求和预览属于私有数据，不转交日志、埋点或外部浏览/小程序页面。
