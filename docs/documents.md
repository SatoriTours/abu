# 聊天文档与个人知识库

文档接口使用既有账号登录和 `/api/chat/` 路由。导入、清单、阅读、检索、加入个人库、删除和使用预览均**不调用模型**。只有用户确认了某一份文档、问题/总结指令、入选原文和目标模型，且客户端携带预览回执创建并生成该轮时，服务端才将入选原文发送给该模型。

本版支持 TXT、Markdown（`.md`/`.markdown`）、CSV、DOCX。整本文字版 PDF 返回 `501 pdf_extraction_unavailable`；服务端保留独立的逐页提取接口，尚无 PDF 引擎，不做 OCR。已有原生附件窗口、PDF 本地预览与“选择单页图像发送”的 API 不变，不替换为整本 PDF 上传。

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
| `GET /documents/{id}` | 查询：范围，`offset`（从 0，缺省 0）、`limit`（1–50，缺省 20）。200 元数据加 `segments:[{segment,page?,text}]` 和可选 `nextOffset`。段号从 1，可用 `offset=segment-1&limit=1` 定位；将来提取 PDF 才会有页码。 |
| `GET /documents/search` | 查询：范围、`q`（1–120 码点）、可选 `documentId`。200 `{"hits":[{documentId,name,scope,segment,page?,excerpt}], "more":false}`。大小写不敏感的字面关键词，按文档新旧及段号，最多 30 个命中；`more:true` 时缩小查询或指定文档。返回原文片段，不解释为问答命中；相邻段不作跨段短语查询。 |
| `POST /documents/{id}/library` | **临时**范围、查询 `uploadId`、空请求体。201 新个人文档元数据、同请求重试 200。 |
| `DELETE /documents/{id}` | 查询：范围。200 `{"id":"…","deleted":true}`；重复删除/不可见返回 404，不应按失败恢复 UI 中已删除条目。 |
| `POST /documents/{id}/preview` | 不带查询参数。JSON：`{botId?,sessionId?,mode,content,modelId,destinationId}`，目标范围总是**当前会话**，允许选同账号的个人文档或这个会话的临时文档。200 `{selection,document,segments}`。 |

元数据为 `{id,name,format,scope,createdAt,segmentCount,textBytes}`。ID 由服务端分配，不当文件路径使用；展示名不得含路径分隔符、控制字符等。端上为每一次独立导入/复制生成新 `uploadId`（例如 UUID，只允许 1–128 个 ASCII 字母、数字、下划线或连字符），网络重试按原参数重发；更改文件或范围应换键。内容、范围或操作不一致、或首次写入的文档已删除，返回 `409 document_upload_conflict`，不会重新创建。回执账户内跨会话持久化，只存操作键和文档 ID。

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

## 边界与反馈

- 上传文件 ≤4 MiB、解析文本 ≤256 KiB、最多 512 可定位段、每段 ≤1000 码点。TXT/Markdown 是 UTF-8 原样文本阅读，规范换行并按空行分段；不渲染 HTML/执行脚本。CSV 解析引号与多行字段，按输入记录保留文本，不计算公式。DOCX 读主正文（包括表格段落），不执行内容、不加载外链、宏、嵌入件、页眉页脚或图像文字。DOCX 最多 256 ZIP 项、声明并实际读取的解压数据至多 8 MiB。文件过大、损坏、非 UTF-8 或无可读正文不会作为成功导入。
- 每账号最多 32 份活文档（个人和临时合计）、每个会话最多 8 份临时文档、最多 4096 个成功导入/复制操作的持久回执（删正文不回收回执，达到上限拒绝新写入，避免旧重试复活；成功重试仍可用）。过载 `429 document_busy` 时允许用同一操作键稍后重试；配额 `409 document_quota`，活文档额度可通过显式删除腾出。
- `ask` 在指定文档全范围做词法检索，优先较强词项/中文相邻字命中，最多选 6 段；不是向量检索，语义近义或跨段短语可能未命中。无实质命中返回 `422 document_no_match`，没有调用模型。提示用户换清楚的关键词，不能显示“已查到”。
- `summarize` 须由用户明确选用；全部解析段原顺序打包，含来源标签的材料上限 16000 码点，每条材料消息至多 3800 码点；另有短系统指令和原问题，仍在现有适配器每用户消息 4000 码点和 200 条限制内。超出就返回 `422 document_summary_limit`，不取开头冒充全文，也不作未授权的多轮汇总。
- 文件错误：`400 invalid_document_name`，`413 document_limit`，`415 unsupported_document_format`，`422 invalid_document / empty_document / unsafe_document`，`501 pdf_extraction_unavailable`。控制面：未登录 `401`；超域/不存在 `404 document_not_found` 或会话不存在；`409 document_scope_changed`、`document_selection_changed` 或 `material_model_changed` 时刷新并重新确认，不自动用别的模型。已建轮次仍可按既有协议重试，前提是文档和会话存续、冻结校验与底层模型目的地不变；OpenAI 适配器重启后未提交的预览回执需刷新。
- `document` 与普通 `material`、消息引用、提醒以及回复的自动查询/恢复查询互斥。文档源消息也不能作为引用或定向协作的来源。模型输出即使含工具样式的 JSON 也只作为普通回答，不执行。文件名、正文、搜索请求和预览属于私有数据，不转交日志、埋点或外部浏览/小程序页面。
