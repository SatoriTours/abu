# Gmail 只读连接与邮件看板

家庭成员可以主动把一个 Google 主邮箱连接到自己的 Abu 账号，查看收件箱摘要，并按需读取一封邮件的纯文本。读取不会调用 AI、发信、改标签、标记已读或删除邮件；不会加载远程图片、打开链接、下载附件或执行邮件中的指令。不配置 Gmail 时，原有家庭账号、聊天、任务不受影响。

## 管理员需要准备什么

1. 准备 Abu 的**固定 HTTPS 公网域名**和受手机系统信任的证书。可以在同一个 Go 端口使用 TLS，或由可信反向代理终止 TLS、后端只监听回环。不要开放后端明文端口。手机填写相同的 HTTPS origin；Gmail 共享客户端不会在 HTTP 调试地址上发送家庭令牌或读取邮件。
2. 在自己的 Google Cloud 项目启用 Gmail API，配置 OAuth 同意屏幕、受众与测试账号，创建 **Web application** 类型的 OAuth 客户端。登记精确 URI，例如 `https://abu.example.com/oauth/gmail/callback`，与下方配置、手机地址和实际请求 Host（含非默认端口）一致。保留回调 Host；不要信任客户端发来的转发 Host。测试用户名单、Workspace 管理限制、发布与 Google 对受限范围的审核/安全评估均由管理员负责；测试模式下授权有效期可能受 Google 限制。
3. 在后端独占且不随项目或普通数据备份公开的目录放一个**普通私有 JSON 文件**（父目录 0700，文件 0600 或 0400，不用符号链接）。管理员用安全工具填入自己的 OAuth client ID、secret，另生成独立的密码学随机 **32 字节**密钥并以标准 Base64 填入。不要复用邀请码、模型密钥、开发令牌或示例字符串。文件只有以下四项，没有可自定义的 OAuth/token/API/revoke 主机：

   ```json
   {
     "clientId": "<Google Web client ID>",
     "clientSecret": "<Google Web client secret>",
     "redirectUri": "https://abu.example.com/oauth/gmail/callback",
     "encryptionKey": "<独立随机32字节的标准Base64，不是可直接使用的示例密钥>"
   }
   ```

4. 在已有后端的启动参数中加入 `-gmail-config /private/path/gmail.json`（不要把实际密钥写进命令行、仓库、日志、截图或聊天）。省略参数表示未配置；文件权限/结构错误则记录不带秘密的警告，只禁用 Gmail。允许后端通过 HTTPS 访问 `oauth2.googleapis.com` 和 `gmail.googleapis.com`，浏览器能够访问 `accounts.google.com`；服务端不跟随 Google API 调用中的重定向。反向代理/网关/调试工具不得记录 Authorization、请求体、回调查询或响应正文；**Google 回调的查询本来就包含短期 code/state**，默认访问日志需专门脱敏。这里的配置由管理员自己完成，代码开发和离线验收不需要真实凭据。

请求的唯一 OAuth 范围是 `https://www.googleapis.com/auth/gmail.readonly`。仅元数据的范围不足以读取用户选中邮件的正文；不申请发送、修改或全权范围。Google 的只读授权范围大于收件箱；Abu 自己的接口另外固定为 `INBOX`，不接受任意邮箱、查询或上游 URL。

## 连接、查看与断开

1. 在已登录的家庭账号中输入欲连接的**Google 主邮箱地址**，使用系统浏览器选择该邮箱并同意只读授权。一个家庭账号同时只保留一条连接，不会自动替换别的邮箱；换邮箱先断开。
2. 浏览器回到上述固定回调页后，页面仅展示一次独立、随机的**八位确认码**。只在**你自己登录且刚发起连接的 Abu** 中输入；不要转发授权链接、截图或确认码。返回原 APP、刷新连接状态，核对邮箱，输入八位数字（保留前导零）并确认。它不是 Google 的授权码；不进入 URL、状态接口或服务器文件。此步骤证明能同时使用原家庭会话和本次浏览器回调，但不能阻止用户主动把两者交给别人。
3. 尝试自发起起最多 **10 分钟**，只能由发起它的仍有效登录会话确认或取消。浏览器回调只接收一次，不能独自建立连接；确认码错三次，或服务重启、原会话失效、取消尝试后，都须重新发起。正确确认后才使用 PKCE S256 交换一次 Google code，并核实 Google profile 中的主邮箱匹配输入地址；不接受过宽的 scope、缺失的离线凭据或错选邮箱。连接回执未知时先查看状态，不自动重发授权/确认。
4. 打开看板或手动刷新读取至多 **10 封**摘要（发件人、主题、时间、摘要）；选择“更多”才请求下一页。游标只适用于本账号本次连接，30 分钟后失效。详情先核对收件箱标签，再请求选中邮件并再次核对；只显示内联的纯文本，HTML-only 邮件可能没有可显示正文。正文最多显示 32768 个字符；对过大的上游响应直接拒绝，不为拼出正文再取附件。邮件内容不进入通知、AI 提示或动作授权。
5. 断开在本地取消读取、清除缓存 access token 并删除加密凭据文件，迟到的旧请求不能重新绑定邮箱或提交新邮件响应。已经送达的字节、旧备份或其他设备截图不能远程收回。随后限时尝试 Google revoke；结果 `confirmed` 仅表示 Google 接受撤销，`unknown` 表示不能确认远端，`not_applicable` 表示没有本地已知可撤凭据，**不是 Google 安全页面的证明**。未完成的浏览器同意、超时、已丢失/被破坏的凭据都可能需成员在 Google 账号的第三方访问设置中手工移除授权。同一 Google 邮箱曾授权同一 OAuth 客户端的其他连接也可能受 Google 撤权影响。
6. 注销 Abu 家庭账号时，服务同样阻断/取消 Gmail 请求，等在途工作退出，尽可能撤权，再随本人私有目录清理凭据；其他家庭成员的本地连接不被读取或删除。家庭账号删除成功仅指本服务数据范围，不保证第三方/历史备份擦除。

## 服务端保留什么

持久化文件为 `<数据根>/household/<成员>/gmail.enc`，仅存使用独立密钥、随机 nonce 的 AES-256-GCM 密文，认证数据绑定用途和成员。内容为必要的连接标识、主邮箱、refresh token 和状态；移到其他成员目录不能解密。access token、PKCE verifier、浏览器确认码及未完成的授权尝试不落盘；服务端不缓存邮件正文或列表。refresh token 过期或 Google 拒绝时禁止继续读取，显示需要重新连接；保留的加密凭据仅可用于用户断开/撤权或由显式的新授权替换。

密钥要与数据分开安全备份。不能用新随机串直接替换原密钥并期待恢复旧连接；读取失败时拒绝使用凭据，不用明文或默认密钥降级。若密钥丢失，成员应在 Google 侧撤权，显式断开后重新授权。恢复历史备份可能恢复旧连接记录，开放服务前需重新落实之后发生的注销/断开；轮换密钥前安排成员逐一断开，再更换并重连。

## 接口与限额

除固定的浏览器回调外均只接受有效的家庭账号 Bearer。开发令牌、页面令牌不能用于 Gmail。手机只得到家庭状态、已校验的 Google 授权 URL、看板/正文或撤销结果，永远不要把家庭 Bearer 放进浏览器 URL。

| 方法与路径 | 说明 |
| --- | --- |
| GET `/api/gmail/status` | `state`：unconfigured、disconnected、authorizing、awaiting_confirmation、connected 或 reconnect_required；按需含 email/attemptId，不含浏览器确认码或 Google 凭据。 |
| POST `/api/gmail/start` | `{email}` → `{attemptId,authorizationUrl}`。使用原生系统浏览器，不是 WebView。 |
| GET `/oauth/gmail/callback` | 仅固定 Host/路径；校验 state、单次使用。不跳转、无外部资源和表单、no-store/no-referrer。 |
| POST `/api/gmail/confirm` | `{attemptId,email,browserCode}` → 已验证的 connected 状态；确认码须为字符串。400 invalid_browser_code；第三错/过期为 409 attempt_invalid；错邮箱 409 mailbox_mismatch。 |
| POST `/api/gmail/cancel` | `{attemptId}` → 204，仅原登录会话。 |
| GET `/api/gmail/inbox[?pageToken=…]` | `{messages:[…],nextPageToken?}`，不全拉历史。 |
| GET `/api/gmail/messages/{id}` | `{summary,text,truncated}`，无脚本、原始 HTML 或附件下载接口。 |
| POST `/api/gmail/disconnect` | 无请求体 → `{remoteRevocation}`；网络异常不能当成断开成功，用状态页核实本地。 |

同一成员最多一个在途读取/交换操作，30 次/分钟；单次上游请求超时 6 秒，整个读取/交换最多 18 秒，远端撤销最多 3 秒。读取遇过期 access token 允许有界刷新，不自动重做 OAuth code 交换。业务错误不透传上游响应、密钥或邮件内容。常见错误包括 401 unauthorized（家庭会话失效）、409 gmail_busy/gmail_not_connected/reconnect_required、429 gmail_rate_limited、502/504 gmail_unavailable、413 message_too_large、503 storage_unavailable/gmail_unconfigured；429 不要立即循环重试。

**验证边界：**仓库测试使用独立临时目录、本地假 Google 响应与合成账号/邮件，没有创建真实 OAuth 应用或访问真实邮箱。生产验证需要管理员完成上述 HTTPS/OAuth 配置，由获准的真实测试用户亲自在 Google 同意屏幕核对范围、在 Abu 核对主邮箱、逐页读信并核对断开/Google 安全设置，不能用桩替代。
