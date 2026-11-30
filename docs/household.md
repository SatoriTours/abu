# 家庭账号与服务端接入

一个 Go 服务同时提供两类入口：

- **家庭账号空间（默认）**：每个账号用用户名和密码登录，拿到自己的会话令牌；每个账号有独立的数据目录，默认阿布、角色、会话、消息、任务、小程序数据互不可见。
- **旧开发空间（仅当 ABU_DEV_TOKEN 已配置）**：保留给本机调试的旧根目录数据。开发令牌只能访问旧空间，账号会话令牌只能访问自己的空间，两个方向都不互通。

未配置 ABU_DEV_TOKEN 时家庭功能完整可用；未配置 ABU_HOUSEHOLD_INVITE 时只是关闭新注册，已有账号照常登录。

## 数据布局

```
<ABU_DATA_DIR 默认 ./data>/
  household/
    accounts.json              账号与会话快照（文件 0600，目录 0700）
    alice/                     账号 alice 的独立空间
      bots.json  messages.json  tasks.json  generated.json  app-personal-todo.json
    bob/                       账号 bob 的独立空间
  bots.json  messages.json ... 旧开发空间，只有 ABU_DEV_TOKEN 可访问
```

- 账号永不读取、认领或删除旧根目录里的数据；服务也不会自动把旧根数据迁给任何账号。
- accounts.json 只保存 PBKDF2-HMAC-SHA256 密码记录（每账号随机 16 字节盐、600000 次迭代、32 字节派生密钥）和会话令牌的 SHA-256 摘要。明文密码与会话令牌都不落盘。
- 会话令牌是 32 字节随机值（Base64URL，43 字符），默认 30 天到期、登出即撤销、不滑动续期；每账号最多保留 8 个有效会话，超出时丢弃最旧的。
- 登录限速按（账号名 + 连接来源地址）计：5 分钟内最多 10 次失败，之后返回 429 并带 `Retry-After: 60`；成功登录清零。错误邀请码同样按来源地址限速。
- 写入使用同目录临时文件、fsync 后原子替换；损坏的快照不会被覆盖。

## 从空目录到两个成员

前提：Go 1.26 或更新版本，目录里没有历史数据。

1. 启动服务并设置家庭邀请码（至少 12 字节，建议 24 字节随机值）。邀请码只在启动时读取，修改后需重启。

```
cd backend
export ABU_DATA_DIR="$HOME/.local/share/abu"
export ABU_HOUSEHOLD_INVITE="$(openssl rand -base64 24)"
go run ./cmd/abu
# 或先构建再运行：go build -o abu ./cmd/abu && ./abu
```

默认监听 `127.0.0.1:8080`（可用 `-listen` 或 `ABU_LISTEN_ADDR` 改）。邀请码不要写进仓库、命令历史或截图。

2. 每个成员在手机上打开同一个 APK 的登录首屏：填写家庭服务器地址（正式部署用 `https://` 地址；Debug 构建可用 `http://` 调试地址），选择“注册”，填写账号名、密码和家庭管理员提供的邀请码，点“注册并进入”。注册成功后 APP 会保存会话并直接进入聊天，默认阿布已经可用。

3. 第二个成员用同样方式注册；已有账号的成员在同一首屏选“登录”，只填账号名和密码。两人使用同一个消息 ID、会话 ID、角色 ID 或任务 ID 也不会互相覆盖，服务端按账号目录隔离。

4. 验证：两位成员各发一条消息，彼此看不到对方的内容；重启 Go 服务后 APP 会用保存的会话请求 `GET /api/auth/me` 并继续使用原记录。

5. 退出登录在 APP 的账号入口完成，服务端对应会话立即撤销。关闭邀请码只影响新注册，已有成员照常登录。

家庭成员不需要命令行、curl 或手工复制会话令牌：APP 首屏已覆盖注册、登录与会话保存。

## 账号接口

以下协议由 APP 内部调用，成员不需要手工填写令牌；需要自查服务端时用 `GET /healthz` 即可。

| 请求 | 请求体 | 成功响应 | 失败 |
| --- | --- | --- | --- |
| `POST /api/auth/register` | `{"username","password","inviteCode"}` | 201 `{"token","username"}` | 400 `invalid_request` / `invalid_username` / `invalid_password`，403 `invalid_invite` / `registration_closed`，409 `username_taken` / `space_reserved`，413 `body_too_large`，429 `too_many_attempts` |
| `POST /api/auth/login` | `{"username","password"}` | 200 `{"token","username"}` | 400 `invalid_request`，401 `invalid_credentials`，429 `too_many_attempts` |
| `GET /api/auth/me` | 无 | 200 `{"username"}` | 401 `unauthorized` |
| `POST /api/auth/logout` | 无 | 204，无响应体 | 401 `unauthorized` |

- 账号名：去掉首尾空白并转为小写 ASCII 后必须是 3–32 个 `[a-z0-9_-]`。注册响应里的 `username` 是规范化后的名字；登录时同样接受多余空白与大小写差异。
- 密码：8–128 字节，按原样参与哈希，不做 trim；首尾空格属于密码本身。
- 登录失败统一返回 401 `invalid_credentials`，不区分账号不存在与密码错误；未知账号也会执行同等代价的哈希。
- 除账号接口外的全部 `/api/*` 业务接口协议不变，只是 Bearer 令牌换成会话令牌。没有令牌、令牌过期或已登出返回 401 `{"error":"unauthorized"}`；账号空间损坏返回 503 `{"error":"storage_unavailable"}`。
- 小程序页面在自己的数据接口 `/api/apps/<app>/data` 和生成应用的 `/api/generated-apps/<app>/data` 上使用应用会话令牌（分别由 `POST /api/apps/<app>/session`、`POST /api/generated-apps/<app>/session` 取得），不携带账号会话。服务端按令牌签名找到所属账号空间，其他账号的签名无法通过。

## 关闭注册后仍可登录

- 不设置 `ABU_HOUSEHOLD_INVITE`（或清空后重启）：新注册返回 403 `registration_closed`，登录、`/api/auth/me` 与全部业务接口不受影响，已签发的会话继续有效。
- 重新开放注册：重新设置邀请码并重启。邀请码只在启动时读取。
- 重新配置邀请码不会让已签发的会话失效；要强制下线，请逐个登出，或停止服务后从 accounts.json 删除对应会话记录（保持文件权限 0600）。

## 模型配置

- 服务端一份模型配置供所有账号共用：`go run ./cmd/abu -model-env "$HOME/.config/abu/model.env"`。文件必须仅当前用户可读写（600），只接受 `ABU_MODEL_BASE_URL`、`ABU_MODEL_NAME`、`ABU_MODEL_API_KEY` 三行已知条目，同名环境变量优先。
- 未配置模型时聊天回复和普通任务返回 503 `model_not_configured`，生成草稿与数据建议接口返回 503 `generation_unavailable`；角色、会话、消息、小程序数据、已安装生成应用的数据读写不受影响。
- 模型 API Key 不是账号密码，也不是安卓填写的会话令牌，不要把两者互换。

## HTTPS 部署

正式部署必须全程 HTTPS。两种方式任选：

1. 服务端直接 TLS（两个变量必须同时设置，文件须可读）：

```
export ABU_TLS_CERT=/etc/abu/fullchain.pem
export ABU_TLS_KEY=/etc/abu/privkey.pem
export ABU_LISTEN_ADDR=0.0.0.0:8443
./abu -model-env /etc/abu/model.env
```

2. 由可信反向代理终止 TLS，服务自身仍只听回环。Caddy 示例：

```
abu.example.com {
    reverse_proxy 127.0.0.1:8080
}
```

- 证书必须由 Android 系统信任的公共 CA 签发（例如 Let's Encrypt）。正式版 APP 只信任系统 CA 库：把家庭 CA 装成“用户证书”不会被正式 APP 信任（targetSdk 24 起默认不信任用户 CA，本项目正式版没有配置 network security config），当前 Debug 构建也只放开了明文调试，没有追加用户 CA 信任。
- 因此自签证书或家庭内部 CA 不能作为正式部署依据；确有需要时只能把 CA 安装进设备系统信任库（受管或已 root 的设备），并在 APP 侧显式配置，属于额外改动。不要关闭证书校验，也不要把 `http://` 地址填进正式版（正式版要求 `https://`）。
- 经反向代理时，登录限速的来源维度会退化为代理地址（账号维度仍有效）；如需按真实客户端地址限速，请在代理层另外限速。
- 只开放 HTTPS 端口；不要同时把明文端口暴露到公网。响应带 `Cache-Control: no-store`，令牌只放在 Authorization 头，不放进 URL。
- 首次部署后请用真实设备按上文注册、登录、聊天各走一遍；本仓库没有在实际公网环境验证证书链。

## 旧开发空间（兼容）

- 设置至少 32 字节的 `ABU_DEV_TOKEN` 后，旧根目录接口仍按原协议工作，令牌比较保持常量时间。不设置时不注册旧空间路由。
- 开发令牌不能访问任何家庭账号空间；账号会话令牌也不能访问旧根数据。测试覆盖了两个方向的隔离。
- 旧数据不会自动迁移。确需保留时由管理员手工把旧 `bots.json` 等复制到 `household/<账号>/` 并核对内容后重启；确认无误再处理旧文件，本服务不会自动删除。

## 备份、恢复与故障

- 备份整个数据目录即可（accounts.json 与各账号目录）。恢复后保持目录 0700、accounts.json 0600。
- accounts.json 损坏、格式不符、丢失，或恢复成较旧版本时，只要 `household/` 下存在没有对应账号的数据目录，服务就拒绝启动（启动错误会指出该目录名），既不新建快照也不改动任何成员数据。备份必须成对恢复：accounts.json 与各账号目录来自同一份备份。
- 不要把 accounts.json 移走或删除后再开放注册：那等于丢掉全部账号，而且遗留的账号目录会让服务拒绝启动；确实要放弃这些数据时，先整目录备份，再把 accounts.json 与不再需要的账号目录一起移走，然后重新设置邀请码、由成员重新注册。
- 运行期间如果出现没有对应账号的账号名目录（例如手工恢复数据），该名字的注册会被拒绝并返回 409 `space_reserved`，旧文件不会被交给新注册的人；账号名已被占用时仍返回 409 `username_taken`。
- 单个账号的快照损坏时只有该账号返回 503 `storage_unavailable`，其他账号照常使用；损坏文件保持原样，修复后重启即可。
- 401：令牌缺失、过期或已登出；403：邀请码错误或注册已关闭；409：账号名已被占用，或该名字的数据目录已存在但没有对应账号（`space_reserved`）；413：请求体过大；429：触发限速，按 `Retry-After` 稍后再试；503：服务端存储或模型不可用。

## 已知限制

- 单进程本地快照，不支持多个后端实例共用同一数据目录；没有账号删除、改密和会话列表接口，也没有账号数量上限：邀请码就是信任边界，拿到邀请码即可创建账号，请按家庭范围保管，并在成员变动后更换。
- 限速计数保存在内存中，重启清零。
- 一个服务端一份模型配置，暂不支持每账号各自的模型与额度。
