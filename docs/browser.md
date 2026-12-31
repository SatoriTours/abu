# 受控浏览器

Abu 的浏览器是可选的、服务端运行的无头浏览器。网页在服务器上的隔离 Chromium 中打开，
手机只接收受控截图并发送点击、滚动和键盘输入，不在 WebView 中加载网页，也不暴露 CDP、
stream 管理接口或 shell。

## 安全边界

- **身份隔离**：每个家庭账号的空间有自己的浏览器目录；账号内每个浏览器身份有独立的
  Chromium profile、HOME、临时目录和加密密钥。不同身份可以并行，同一身份只有一个操作者。
  Chromium 的 profile 实际放在短路径（默认 `~/.local/state/abu-browser`，路径过长时回退到
  系统临时目录），账号目录里保留一个只指向该 profile 的符号链接，便于按身份查看和备份。
  Chromium 的 `TMPDIR` 和 agent-browser 的 socket 目录另用短的 `/tmp/abu-browser-<uid>-tmp`，
  避免长 HOME 路径把进程锁或 DevTools socket 推到 Unix 路径上限之外。
- **进程网络隔离**：每个浏览器会话运行在独立的 `bwrap --unshare-net` 网络命名空间中，
  没有外部网卡或默认路由。命名空间内只运行一个回环中继，经 Unix 套接字连接宿主机的
  出站代理；Chromium 的所有请求只能走这条中继，WebRTC/QUIC 也没有可用路由。
- **可检验的 fail closed**：沙箱 helper 启动后先枚举网络接口和路由，要求只有回环接口、
  没有默认路由；再尝试直连 `ABU_BROWSER_SANDBOX_PROBE`（默认 `1.1.1.1:443`）。任一检查
  失败，helper 立即退出，浏览器功能报错而不是降级为不受限运行。宿主机代理仍只允许配置的域名、80/443，拒绝 IP 字面量、回环、内网、链路
  本地、CGNAT 和云元数据地址；域名只解析一次并连接校验过的 IP，避免 DNS rebinding。
- **动作策略**：上游 action policy 禁止 eval、download、upload、network；Abu 没有
  执行任意 JS 或 shell 的接口。
- **默认不自动操作未知页面**：原通用浏览器角色任务只在代码审核过的确定性只读适配器上运行；当前
  内置适配器是 `example.com` 的固定路径，只提取标题/段落/链接等文本标签，去掉 ref、
  输入框、按钮、值、账号/OTP 字段。其他页面在把任何内容发送给模型之前就转为
  `waiting_handover`，由人操作。角色任务不能 click、fill、press、导航或执行页面动作；
  新增站点适配器必须经过代码审核，不能靠按钮文案、HTTP 动词或模型判断放行。
- **人工输入不进入 argv**：填写、键盘输入、导航和上游 `auth save` 都通过 `batch` 的
  stdin JSON 发送，密码/OTP/手输文本不出现在进程参数；批量输出省略命令数组，错误只
  返回通用失败，主机不记录输入内容。
- **人工接管**：不允许模型点击提交、支付、发送、删除、登录等敏感标签。原通用任务用
  `waiting_handover` 交给人处理；聊天自动查询使用下述独立的匿名复查，模型不读取人工页面。
- **移动端代际绑定**：服务器为每个会话维护 generation 和控制令牌。交还、接管、关闭後旧
  generation 的输入、截图和操作都会返回 `stale_generation`；掉线、切 App、锁屏不会自动
  交还，也不会自动恢复半张表。
- **结果不明不重放**：进程重启时，未完成的浏览器任务统一标记为 `interrupted`，不会自动
  重发；等待人工确认的任务也不会跨重启继续。
- **结果回到对话**：从聊天发起的浏览器任务完成后，结果写入原会话（任务 ID 前缀
  `browser-`）；投递失败会记录在任务上，页面结果本身不回滚、不重放。

## 启用条件

默认关闭。只有以下条件全部满足时功能才启用，否则所有 `/api/browser` 路由返回
`503 browser_disabled`，聊天、任务和小程序不受影响：

1. 服务以非 root 用户运行；
2. `ABU_BROWSER_BIN` 指向可执行的 agent-browser，版本必须是 `0.45.0`；
3. `ABU_BROWSER_CHROMIUM` 指向可执行的 Chromium；
4. `ABU_BROWSER_ALLOWED_DOMAINS` 是非空、合法的域名白名单；
5. `ABU_BROWSER_BWRAP` 和 `ABU_BROWSER_SOCAT` 指向可执行的 bwrap/socat；沙箱启动自检
   不通过时功能禁用，不会退回到无隔离模式；
6. 数据目录和密钥目录权限为仅本人可读写（0700/0600）。

示例：

```bash
# 只安装 npm 包；不安装系统依赖、不改权限、不使用 root
npm install -g agent-browser@0.45.0

export ABU_BROWSER_ENABLED=1
export ABU_BROWSER_BIN="$HOME/.npm-global/bin/agent-browser"
export ABU_BROWSER_CHROMIUM=/usr/bin/chromium
export ABU_BROWSER_BWRAP=/usr/bin/bwrap
export ABU_BROWSER_SOCAT=/usr/bin/socat
export ABU_BROWSER_SANDBOX_PROBE=1.1.1.1:443
export ABU_BROWSER_ALLOWED_DOMAINS="example.com,*.example.org"
```

上游 `agent-browser install` 可以下载 Chrome for Testing，但 Abu 的部署不要求它；已有
Chromium 通过 `ABU_BROWSER_CHROMIUM` 使用。不要执行 `--with-deps`，不要修改系统包或权限。

常见禁用原因：`browser_not_configured`、`browser_binary_missing`、
`browser_version_mismatch`、`browser_chromium_missing`、`browser_domains_invalid`、
`browser_unsafe_user`、`browser_directory_unsafe`、`browser_storage_unavailable`。

## 身份、授权与队列

- 每个角色从聊天进入时默认使用自己的专属浏览器身份（可延迟创建）；不同角色不共享
  profile、登录态或站点本地数据。专属身份只自动授权该角色本身。
- 只有用户主动在身份下拉中选择其他身份，并在确认框看到身份、受权角色和“共享登录状态，
  也可能看到网站保存的草稿等本地数据”后确认，才会把该身份共享给当前角色；取消不授权。
- 共享身份复用同一持久 profile：新任务仍从空白标签页开始、不恢复历史，但网站自己的
  同源草稿/本地存储可能恢复，这是共享身份的产品语义。撤回只阻止后续访问，不删除站点
  数据、profile 或既往记录；也不复制/迁移 Cookie。
- 角色必须由用户显式授权才能使用某个身份；撤回授权会取消该角色正在运行或排队的任务。
- 首次创建专属身份时自动只授权 owner；之后任何“加入当前未授权的角色”（包括被撤回的
  owner）都必须显式 `confirmShare:true`，不能靠 owner 字段绕过。
- 扩大授权必须带 `expectedRevision`，显式 0 是有效版本；字段缺省、版本不匹配、缺确认都
  不能扩大权限。旧客户端只可读取/撤回或幂等重复已存在授权。所有检查与持久化在同一 store
  锁内完成；保存失败回滚内存授权。
- ensure 不会恢复被撤回的 owner grant；需要用户重新显式确认。
- Android 身份下拉和角色授权按钮共用同一确认框，绑定实际身份 ID、目标 Bot 和发起时看到的
  revision；取消零请求，版本冲突后提示刷新并重新选择/确认。
- 同一身份同一时间只有一个操作者：人持有（manual）或一个角色任务（bot），或等待人工的
  预留（handover）。同一身份的后续任务显示排队位置；不同身份有各自的执行者，可以并行。
- 角色任务进入 `waiting_handover` 后，该身份继续为该任务保留，后续任务不能抢跑。人
  接管后可以完成并恢复/结束；显式交还会恢复原任务而不是启动后续队列；取消、撤权或等待
  到期（默认 10 分钟）才会释放。到期按结果不明处理为 `interrupted`，不自动重放。
- 每个任务分配自己的标签页；新任务不会复用前一任务的页面、历史或子弹窗。等待人工时
  同一任务交还/再接管保持该标签页；任务完成/失败/取消/撤权/到期会关闭任务标签页和所有
  额外弹窗，验证只剩干净 about:blank 后才释放身份。清理失败会把该身份隔离为
  `pageError`，拒绝后续任务，直到关闭并重新打开。
- 未登录（使用开发令牌）的入口使用内存中的临时身份，授权和凭据元数据只留内存；
  关闭会话或进程结束时删除对应的 profile、HOME 和临时目录，不写授权或凭据。
- 删除家庭账号时，服务在删除账号目录前一并删除该账号的浏览器 profile、HOME 和临时目录；
  清理失败会保留删除意图并在下次启动重试，不会留下无人认领的浏览器状态。

## HTTP 接口

所有接口使用账号 bearer token，路径前缀 `/api/browser`：

| 方法 | 路径 | 作用 |
| --- | --- | --- |
| GET | `` | 功能状态、身份、会话和模型可用性 |
| POST | `/identities` | 新建手动/共享浏览器身份 |
| POST | `/identities/ensure` | 按 Bot 懒创建专属身份（不开页面、不调模型、不建任务） |
| POST | `/identities/{id}/grants` | 授权/撤回角色；共享需 confirmShare |
| POST | `/identities/{id}/sessions` | 打开浏览器（不调用模型） |
| POST | `/identities/{id}/claim` | 接管；需要 generation 和可选控制令牌 |
| POST | `/identities/{id}/release` | 显式交还，页面保持打开 |
| POST | `/identities/{id}/close` | 关闭浏览器 |
| GET | `/identities/{id}/screen?generation=` | 当前画面的 JPEG |
| POST | `/identities/{id}/input` | tap/type/key/scroll/navigate/back/reload |
| POST | `/identities/{id}/tasks` | 创建角色任务 |
| GET | `/identities/{id}/tasks` | 任务、状态和排队位置 |
| POST | `/tasks/{id}/cancel` | 取消任务 |
| POST | `/tasks/{id}/resume` | 人工确认：普通任务固定完成；Google 验证任务从同页继续读取 |
| GET/POST | `/credentials` | 列出/保存密码元数据 |
| DELETE | `/credentials/{name}?identityId=` | 删除保存的密码 |
| POST | `/credentials/{name}/submit-login` | 独立确认后填写并提交登录表单 |
| POST | `/identities/{id}/clear-login` | 清除 cookie/localStorage（保留密码） |

## 网站密码

- 只有用户主动点“保存”才存储，默认不保存任何密码。
- 密码通过 stdin 交给上游 agent-browser 的加密凭据库，不进入 argv、日志、聊天、模型
  上下文、任务结果或截图。Abu 自己只保存名称、精确 HTTPS origin、登录 URL 和角色约束；
  账号名与密码一样留在上游加密库，不写进本地明文元数据。
- 凭据按浏览器身份隔离，并且必须绑定到该身份已授权的角色；撤回该角色授权后，这条密码
  不再可用于填入。加密密钥存放在短路径的 `keys/` 子目录，不在账号数据目录内，也不同于
  profile 和 HOME 目录；备份账号数据不会包含密钥，备份 profile 也不包含密钥。
- 账号名和密码都通过 batch stdin 传给本机可信的 agent-browser；两者不写入 Abu 的
  明文元数据，也不进入 argv、模型、聊天、日志或截图。上游批量输出省略命令数组。
- 关闭、空闲回收、清登录或打开失败后的清理中，如果底层 `runtime.Close` 返回错误或超时，
  不删除会话门、不删除仍可能在用的 profile/temp，也不把身份重新打开；会话进入
  `pageError` 隔离（close_failed / idle_close_failed / clear_login_failed / open_close_failed），
  接口返回 503 `browser_close_failed`。刷新状态后对该身份重试 close（使用当前 generation），
  只有确认退出才删除会话；其他身份使用独立 gate，不受影响。
- 每个任务拥有独立标签页；结束/失败/取消/撤权/到期会关闭任务标签页和所有子弹窗，新建
  干净 `about:blank` 并验证只剩一个标签后才释放身份。清理失败会隔离该身份（`pageError`），
  拒绝新任务，直到关闭重开；不会用导航到 about:blank 留下旧历史冒充隔离。
- 上游 0.45.0 的 `auth login --no-navigate` 仍会点击提交，因此没有“仅填入”接口。
  提供的是显式确认后的“提交登录”：UI 显示准确 origin 并说明会发起登录，用户独立确认，
  服务器再检查当前控制权、代际和 origin 后调用上游；未确认请求不触发任何 POST（虚构
  HTTPS 表单计数测试验证）。服务器从不把密码导出给模型或客户端。若网站本身在输入时提交，
  任何方案都无法保证页面行为，这属于站点行为限制。
- 验证码不保存，也不提供绕过入口。
- “删除密码”只删除凭据库条目；“清除登录状态”只删除 profile 中的 cookie 和站点存储，
  保存的密码仍然保留。

## Android 使用

在聊天页右上/附件菜单选择“浏览器（受控画面）”。界面提供：

- 打开、刷新、接管、交还、关闭；
- 720×1280 画面点按映射，中文软键盘输入，回车/退格/滚动/后退；
- 角色授权/撤回、角色任务创建、取消、人工确认后继续；Google 验证时显示“Google 需要你验证”，接管后点“验证完成，继续读取”从原页面恢复；
- 可选的密码保存、独立确认后提交登录、删除与清除登录状态；没有“仅填入”按钮。

掉线、切 App、锁屏后返回时，界面会重新读取服务器状态；如果 generation 已变化，本地控制
令牌失效，需要重新接管，不会把旧输入发送到当前页面。画面轮询只使用当前控制令牌；旧令牌
的迟到 409 不会清掉刚完成接管的新令牌。当前令牌确实失效时停止发送无令牌画面，显示重新
接管提示并保留正确的接管行动，不一直显示 loading。

## 验证与限制

- 后端测试使用 fake runtime 验证隔离、排队、代际、授权撤回、凭据不泄露、结果回传和
  重启不重放；egress proxy 的私网/DNS rebinding 逻辑和 CONNECT 握手有独立测试。
- 真实检查也会启动 bwrap 网络命名空间和 socat 中继；`TestBrowserSandboxFailsClosedWhenEgressIsReachable`
  证明直连可达时 helper 会拒绝启动，`TestBrowserSandboxBlocksDirectEgress` 证明正常沙箱内直连
  被阻断。
- 可选的真实检查会启动真实 agent-browser 与 Chromium：

  ```bash
  ABU_BROWSER_REAL_URL=https://example.com/ \
  ABU_BROWSER_REAL_BIN=/path/to/agent-browser \
  ABU_BROWSER_CHROMIUM=/usr/bin/chromium \
  go test ./internal/httpapi -run TestRealAgentBrowserSmoke -v
  ```

  不设置 `ABU_BROWSER_REAL_URL` 时只打开 `about:blank`，验证 CLI、Chromium、视口和截图；
  设置后还会经过真实代理和 TLS 导航。该检查默认跳过，本仓库不安装系统依赖，也不把 fake
  测试当作真实浏览器证明。
- 网关使用 LAN Fake IP 时，可设置 `ABU_BROWSER_ALLOW_FAKE_IP=1`。对白名单内的域名，
  系统 DNS 可以只返回 `198.18.0.0/15` 内的 Fake IP，也可以同时返回 Fake IP 和允许的公网地址；
  代理先校验整组答案，再按解析顺序尝试连接。关闭开关时，只要含 Fake IP 就整组拒绝。
  HTTPS 保留原始域名、SNI 和证书校验，不固定 IP。直接 IP URL、非白名单域名、
  回环/其他受限地址、混合含禁止地址的解析结果仍拒绝。默认关闭，测试用 allowPrivate 不作为
  生产开关。
- 真实凭据检查 `TestRealBrowserCredentialVaultEncryptsAndDeletes` 使用实际 agent-browser
  vault 保存测试凭据，确认上游文件不含明文账号/密码、密钥在账号数据目录之外的 0600
  文件中，并确认删除后 vault 条目消失。
- Android 真机可用 debug-only 的 `BrowserProbeActivity`：通过 Intent 传入临时服务器和
  `ABU_DEV_TOKEN`，直接进入同一个 `BrowserScreen`，不写连接/账号/偏好。
  在模拟器上测试时，先按[安卓测试设备](../AGENTS.md#安卓测试设备)规则核验身份，再在独占会话内执行以下命令。

  ```bash
  avd shell am start -n local.abu.debug/local.abu.BrowserProbeActivity \
    --es server http://<测试主机>:<端口> --es token <临时开发令牌>
  ```

  探针只存在于 debug 变体；配合临时数据目录和沙箱后端可验证打开、画面、交还/接管。
  它不使用真实凭据、不覆盖设备已有连接，也不进入 release APK。
- 当前画面通过截图轮询（约 1 秒一次），不是视频流；高动态页面会有延迟。
- 上游 `--allowed-domains` 与持久 profile 不能同时使用，因此域名边界由沙箱网络命名空间和
  宿主机 Unix 代理共同执行。
- 自动角色任务目前只有代码内置的 `example.com` 只读适配器；通用网页默认交给人工。新增
  站点需要实现并审核确定性只读适配器，不能通过配置任意放宽。
- 下载、上传、PDF、eval、任意 JS、录屏和 CDP 均未开放。

## 聊天混合查询与主动浏览

- 仍需满足上述完整浏览器启用条件；即使是静态 GET，也不在浏览器禁用、沙箱配置无效或角色撤权时自行联网。不新增密钥或付费搜索接口。按需把 `www.google.com`、`go.dev`、`books.toscrape.com` 及经审核的目标域加入 `ABU_BROWSER_ALLOWED_DOMAINS`（逗号分隔），不要为加载第三方资源放开整个公网。Google 搜索最多取四条许可的自然结果，验证、无结果或结构不识别就停止。
- 仅聊天「自动查询」可进入 `browse`。支持 Go 官方博客列表及文章、Books to Scrape 演示目录首页、翻页和书籍详情。只向模型提供截断的公开摘录和最多 24 项带随机 ID 的选项；ID 只在该轮当前观察有效，45 秒过期。导航使用服务器核准的同站 HTTPS 路径，不执行链接事件、输入、表单、脚本指令或交易。回退重新导航到上一个已确认来源；目标不一致则停止。结束、取消、断线或撤权后销毁临时环境，不把账号专属身份交给 AI。
- 人工接管与匿名浏览分开。用户检查目标并在原生受控浏览器操作；只在再次确认后对原网址发一次匿名 HTTPS GET，不跟随跳转或渲染，不把人工输入、登录态或截图发给模型。复查只允许总结，不再浏览其他网址或发起工具调用。详见[聊天协议](development-chat.md)。

## 公开网页读取（只读）

- 用户从聊天进入浏览器后，在“公开网页读取”输入一个明确给出的公开 HTTPS 链接并点“读取网页”；不要求先打开空白页或交还。
- 手动阅读与聊天 read 先用独立的 Go HTTPS GET：与代理共用域名和地址检查，按已校验 IP 拨号并验证原域名证书。不读取环境代理、Cookie、凭据或用户自定义头；跳转重建请求并逐跳验证，最多 3 次。总计最多 30 秒；响应头上限 32 KiB，正文 1 MiB，仅接受 UTF-8 HTML 或纯文本，拒绝压缩和附件。
- 只在识别到脚本应用壳或样式表导致无法静态判断可见性时，用独立的一次性 Chromium profile/HOME/临时目录渲染，结束关闭清理。HTTP 拒绝、限流、服务错误、网络或策略失败均不换引擎。
- 只打开该 URL，不点击页面、不填表、不提交、不跟随额外链接；普通自动跳转允许，但最终 URL 必须仍通过 HTTPS、主机白名单、userinfo/敏感 query/fragment 检查，否则返回来源拒绝，不返回正文。query 使用严格解码/分隔解析，拒绝坏转义、分号/空分隔符、空键和非法 UTF-8；校验在任务持久化前完成。
- 标题和正文读取前后都复核最终 URL 并重新校验策略；导航变化、临时跳转或最终来源不一致时不回传标题和正文。
- 该复核只能证明前后两次观察到的最终 URL 相同；不能证明两次观察之间没有跳走再返回，也不能证明同一 URL 的 SPA 内容未变化。
- 返回标题、最终来源和有界可见正文摘录，静态解析剔除脚本、表单和隐藏节点，渲染结果取过滤后 DOM 与无障碍快照文本的交集，摘录最多 2000 字；不调用模型，也不生成“AI 摘要”。
- 正文提取前单独检查表单的验证提示（含嵌套文字、占位提示和无障碍标签），不将表单内容放进正文。登录/同意/人机验证、空正文、不可读和网络失败只返回稳定状态，不把登录页或错误页当正文，不自动换站/重试。
- 结果通过现有任务收据回传原角色/原会话；身份授权检查和新任务持久化在同一身份临界区内；任务完成投递与取消/撤权/关闭用任务级串行边界。取消、撤权或关闭先确认时不投递迟到结果；已完成并成功送出的结果不会被事后撤回。
- 登录/同意/错误页检测是保守规则，不宣称能识别所有网站。

## Google 首条结果（只读）

- 用户输入可变查询，服务端用官方 https://www.google.com/search?q=... 页面；解析 #rso 的
  结构化 DOM，按页面顺序取第一条位于 Google 结果容器（g/MjjYud/tF2Cxc/yuRUbf）内、
  a 包含 h3/h2 的标题主链接，排除导航、次级 link、无容器标题和带 Sponsored/广告标记的块。
  不使用整站域名黑名单，YouTube 等白名单内自然结果仍可被选中。解析 Google 重定向后跟随。
- 赞助/sponsored 先按“有边界的展示区块/赞助组”识别：一个 Sponsored 标签覆盖一个受限
  区块内的全部标题主链接时整组跳过；标签没有边界、覆盖整页或无法证明归属时返回
  `google_layout_unrecognized`，不把广告或不明候选当自然结果，也不会禁用普通页面。
- 无法可靠区分自然结果与广告、重定向不符合预期或首条被白名单拒绝时返回对应错误，不会
  改选后续链接；未知布局也返回 `google_layout_unrecognized`。
- Google 每个操作都在会话行动门内复核取消、任务归属和代际；阻塞读取返回后再次复核。
  取消/接管先持久化中断，完成写入只允许 running→completed，迟到成功不能继续导航或交付。
- 搜索结果恢复必须仍是原 HTTPS 搜索端点：scheme、域名、有效端口、路径都与配置一致，
  参数中恰好一个 `q` 且等于原查询；其他 Google 域名、错误路径、重复 q、HTTP、fragment
  都返回 `google_source_changed`。consent/sorry 页面只当作等待，不当作可交付结果。
- 到落地页读取标题、最终 URL 和适量可见正文，结果写回原会话/任务；全程不调模型，也不向
  模型暴露任意脚本或选择器。
- 首条外链不在白名单时明确失败 google_first_result_not_allowed，不会偷偷选第二条。
- 搜索页或落地页出现 CAPTCHA/同意/人机验证时，任务保留当前阶段（搜索/落地）和同一
  身份、标签页，进入 `waiting_handover`，结果为 `google_verification_required`；Android 显示
  “Google 需要你验证”。用户必须在原网站亲自完成验证，Abu 不读取、不保存、不转交验证码、
  票据或验证 URL 参数，也不改指纹、DNS、代理或证书。
- 落地阶段在任务私有内存保存首条目标资源标识（origin、路径、资源相关 query/fragment），
  不写入任务持久化、日志或聊天。接管并点“验证完成，继续读取”后，搜索阶段只从同一结果页
  解析，不再发起 Google 查询；落地阶段只接受与首条资源标识一致的页面，同一 host 的手工
  切换路径也会返回 `google_source_changed`。仍是验证页就继续等待，不轮询、不重试。
- 普通无验证流程允许本次导航产生的自动重定向，但结果同时保留首条链接和最终 URL；读取正文
  前后再次核对 URL，跳转变化时不返回错配正文。取消、过期或重启会清掉任务私有目标状态，
  不重放任务。
- 错页、无结果和网络阻断仍返回稳定错误码；普通网页只是提到 CAPTCHA 不会被当成验证页。
- 出站域名白名单必须包含 google.com、www.google.com 以及目标站点（本演示为
  iana.org、www.iana.org）；代理、重定向和私网/危险 URL 拒绝仍然生效。
- 本机真实尝试 site:iana.org/help/example-domains IANA Example Domains 时，显式启用
  `ABU_BROWSER_ALLOW_FAKE_IP=1` 后，域名按 198.18.0.0/15 Fake IP 走原有 LAN 路由并保持
  原始 Host/TLS；Google 已实际返回页面，但显示 “Our systems have detected unusual traffic”
  反爬验证页（页面自报 IP 103.135.249.52），任务进入 `waiting_handover` 并保留原页面，
  没有首条链接或正文。未改 DNS/防火墙/代理、未固定 Google IP、未绕过验证码；验证只能由
  用户在页面上手动完成。
- 页面仍可能包含恶意内容；content-only 投影和模型提示是纵深防御，不是内容可信证明。
- 沙箱 helper 设置每个进程 CPU 时间（1800s）和文件描述符（4096）硬上限；总内存和磁盘
  配额没有可移植的非特权硬限制，生产应结合 cgroup/文件系统配额，本仓库不宣称已实现。
