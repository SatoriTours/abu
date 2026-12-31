# 布灵 · Abu Desktop

同一份 Nim 入口 `abu.nim`，Linux x86_64 使用 Leaf GTK4，Windows x64 使用 Leaf Win32。直接调用现有家庭账号、角色、会话、消息和回复接口；不运行网页、不需要本地模型。桌面构建的固定输入和命令见下。

## 依赖

- Nim **2.2.6**（ORC、线程开启），C 编译器；只读使用 **SatoriTours/Leaf** 源码，版本唯一来源为 `LEAF_COMMIT`（40 位小写 SHA 和 LF）。以下命令均从 `desktop/` 运行，不需要安装 Leaf CLI，路径可换成任意同版本源码目录。
- Linux：GTK **4.14+** 的开发头文件、pkg-config、GCC、中文字体、OpenSSL 3（`libssl.so.3`、`libcrypto.so.3`）和系统 CA。自测使用 GTK 4.14.5。
- Windows：Windows 10/11 x64，64 位 MinGW-w64（含 `winhttp.h`、`libwinhttp` 和 windres）。应用使用系统 WinHTTP 与 Schannel，按系统信任链及主机名验证 HTTPS；不需要另放 OpenSSL、VC DLL 或证书文件。Windows 构建不可定义 `ssl`。

构建以该提交的原始 `src/` 与 `LICENSE` 为准，不使用其他工作树的修改。release.py 的四个入口均验证输入摘要（相对 POSIX 路径排序，依次拼接路径 UTF-8、NUL 和文件原始 SHA-256 字节后再取 SHA-256）。升级时一起复核并刷新该摘要。Windows 也须保持归档原始换行，避免 autocrlf 转换。

固定源码可从已取得该提交的本地 Leaf 仓库只读提取。归档失败时停止构建，确保解包使用新目录。

```sh
PIN=$(cat LEAF_COMMIT)
LEAF=$(mktemp -d)
ARCHIVE="$LEAF/leaf.tar"
git -C /path/to/local/leaf archive --output="$ARCHIVE" "$PIN" src LICENSE docs/nim-api.md docs/ui &&
  tar -xf "$ARCHIVE" -C "$LEAF"
```

### Linux

Omarchy / Arch 共用 GTK4，跟随当前 GDK 后端，不强制 X11。系统包入口 `/usr/bin/abu-desktop`，安装 `abu-desktop.desktop` 到 `/usr/share/applications/`，将包内 icon.png 命名为 abu-desktop.png 放在 hicolor 对应尺寸的 apps 目录。Wayland app-id 为 `abu-desktop`。原用户安装器仍使用 `local.abu.Desktop.desktop` 和对应 app-id，不会覆盖系统菜单。两者共享同一用户资料、单写者锁与独立窗口语义，勿同时管理同一安装目录。

```sh
LEAF=/path/to/leaf
mkdir -p build
nim c --mm:orc --threads:on --cpu:amd64 -d:release -d:ssl -d:sslVersion=3 \
  -d:leafGtk4 --path:"$LEAF/src" -o:build/abu abu.nim
./build/abu
```

### Windows（PowerShell）

手工联编也需 Python 3.10+ 生成资源（仅构建时）。清单和图标必须同时链接进正式与回环程序；仅复制 manifest 到运行目录不算嵌入。联编需复制完整的 `desktop/*.nim`、`desktop/*.c`、`desktop/*.h`、`desktop/VERSION` 、`desktop/win_resources.py`、`desktop/tests/pe_test.py` 和 `desktop/art/`，以及上面固定版本的 Leaf `src/`，不要沿用初版文件清单。

```powershell
$Leaf = "D:\src\leaf"
New-Item -ItemType Directory -Force build | Out-Null
py -3 -B win_resources.py $Leaf build
if ($LASTEXITCODE) { throw "resource preparation failed" }
Push-Location build
try { windres icon.rc icon.o; if ($LASTEXITCODE) { throw "windres failed" } } finally { Pop-Location }
nim c --mm:orc --threads:on --cpu:amd64 --app:gui -d:release "--path:$Leaf\src" --passL:build/icon.o -o:build\abu.exe abu.nim
if ($LASTEXITCODE) { throw "link failed" }
py -3 -B tests/pe_test.py "$Leaf\src\leaf\resources\windows\leaf_app.manifest" build\abu.exe
if ($LASTEXITCODE) { throw "PE resource validation failed" }
.\build\abu.exe
```

Windows 请求使用独立的直连会话，禁用重定向、自动身份验证、Cookie 和连接复用。应用只向选定服务发送显式身份信息，不重发未确认的写请求。异步网络回调不接触 UI，停止、切换和退出会中断旧请求。

在非 Windows 主机上仅检查 Win32 分支与生成 C，不代表已链接或实窗通过：

```sh
nim check --os:windows --cpu:amd64 --path:"$LEAF/src" abu.nim
nim c --compileOnly --os:windows --cpu:amd64 --app:gui -d:release \
  --nimcache:build/win-cache --path:"$LEAF/src" abu.nim
```

## 可安装分发 · 不依赖 GitHub 工作流

从 `desktop/` 调用 `release.py`，需要 Python 3.10+、Nim 2.2.6；打包机还需要 Go 1.26+（标准库，无模块下载）。使用新建、可信的本地输出目录，勿用共享可写目录。构建机可与打包机分开，后者只接收经核对的原生正式二进制。拿到发行包后，先核对独立取得的 SHA-256，再按 [DISTRIBUTION.txt](DISTRIBUTION.txt) 中的便携、检查、安装、升级、回退与卸载说明操作。不要在未知来源的解压目录内执行工具。

```sh
# Linux 示例，LEAF 指向固定版源码根目录（含 LICENSE）；构建与打包不需要网络
OUT=$(mktemp -d)
python3 -B release.py test --out "$OUT" --leaf "$LEAF"
python3 -B release.py build --out "$OUT" --leaf "$LEAF"
python3 -B release.py pack --out "$OUT" --leaf "$LEAF"
# 若系统将 Go 许可证从 GOROOT 移走，pack 时再传 --go-license /usr/share/licenses/go/LICENSE
python3 -B tests/install_test.py "$OUT/linux/release/abu-setup" "$OUT/Abu-$(cat VERSION)-linux-x86_64.tar.gz"
python3 -B release.py windows-check --target windows --out "$OUT" --leaf "$LEAF"
```

Windows 原生机用 `py -3 release.py build --target windows --out D:\abu-build --leaf D:\leaf`（另需 windres，工具与工作目录用无空格的短路径）。把 `windows/release/abu.exe` 及其 SHA-256 安全传给打包机，确认后按相同目录结构放到新的输出目录，再运行 `python3 -B release.py pack --target windows --out "$OUT" --leaf "$LEAF"`。脚本不在目标机安装工具，拒绝错误架构、版本标记、常见个人路径和测试串。Windows 原生验证密钥库时仅运行 `nim c -r -o:build/dpapi-test.exe tests/dpapi_test.nim`，测试进程把 APPDATA 限定在新建临时目录。不要将现有个人密钥库当作夹具。

- build 只写平台专属 release 子目录，test 在独立 tests 目录构建回环版；测试脚本只在受控环境使用，Windows 不运行 GTK/GdkPixbuf 夹具。Linux GTK 测试需要 Xvfb、xdotool、dbus-run-session、gdbus 和 gio 开发文件，使用临时私有桌面模拟通知和托盘。真实 Go 联测命令见下。windows-check 仅生成 C，不能替代真实链接和窗口测试。
- 单独运行用到原生控件定位的 GTK 测试时，将 `ABU_GTK_PROBE` 指向同一 `release.py test` 输出下的 `linux/tests/doc-viewport.so`。`gtk_chat_layout.py` 用实际输入验证 1120、920、760、420px 的浅深色聊天、阅读位置、中文输入、历史筛选和新开对话。设置 `ABU_DOC_SHOTS`（已建截图目录）和 `ABU_DOC_SHOT_PREFIX`（文件名前缀）可留存截图。
- pack 只收录正式主程序与原生安装器、图标、版本、平台、许可证、使用说明和内部 SHA-256 清单。使用固定条目顺序与时间，输出包和外层摘要文件。不是签名或自动发布。升级仅针对显式给出的本地包与另行取得的摘要，不能仅依赖新包自带清单。Windows 包会拒绝旧版 OpenSSL 主程序。
- 安装器支持默认个人数据目录，不跟随未知安装目标、拒绝未知菜单和文件。避免安装到网络共享或有其他用户写权限的目录。菜单和程序由安装器管理，配置、系统密钥库及外置依赖不在卸载范围。

## 使用与边界

填写自己信任的 HTTPS 根地址（如 `https://abu.example.com:8443`，域名或 IPv4，无子路径）。已有家庭账号可直接登录。新成员在首屏点「注册」，填写账号、8–128 UTF-8 字节的密码和家庭管理员提供的邀请码，再点「注册并进入」。关闭注册时仍可用已有账号登录。注册结果未确认时可切回登录检查，客户端不会自动重发。

注册、登录和恢复均先向同一服务器的 `/api/auth/me` 核对身份，再打开聊天。密码与邀请码使用原生掩码输入，提交或切换表单时清除。勾选「记住登录和草稿」只沿用系统安全存储保存会话和文字草稿，密码与邀请码不会保存。Linux OpenSSL 和 Windows Schannel 分别校验证书及主机，不跟随重定向。不要把令牌填入地址。正式发送、编辑重发或重新生成会调用服务端模型，可能产生费用。

### 模型设置

- 「设置 → 模型设置」可为当前服务器上的账号选择新会话默认模型。跟随角色是初始选项，也可跟随服务器默认或指定目录中的模型。「新开对话」和 Ctrl+N 使用此偏好。会话自己的选模入口仍可用。已打开的对话保留各自原有的设置；如果所选模型后来下架，可以回到模型设置改选。主窗口把该偏好保存到本机，按服务器及账号分别保存。独立窗口的变更仅限本次使用。
- 「配置模型」由服务端 `ABU_MODEL_ADMIN` 指定的管理员操作，变更应用于整个 Abu 服务。默认提供商配置 HTTPS OpenAI 兼容地址、默认模型和 API Key。可添加最多 7 个提供商，各有独立地址、密钥和至少一个模型。目录合计最多 16 项，模型 ID 全局唯一，可分别开启看图能力。保留同一提供商和地址时可留空保留已配置密钥，新增或更换地址须重新输入。
- 客户端核对账号后，通过 HTTPS 调用 `/api/admin/model-config` 保存。编辑目录和移除提供商先应用到草稿，确认保存时可核对上游地址和密钥变更。已存密钥不会返回，新密钥使用原生掩码框，提交或离开时清除。保存不会请求上游，完成后刷新可选目录。遇到版本冲突或结果未确认，重新读取配置再处理。普通成员和旧服务仍可选用已有模型。

### 聊天

- 单一左栏显示角色，点头像、名称或摘要可回到该账号在此角色上次选用的对话。首次或目标已不可见时进入默认对话。预览只取当前进程中已经加载的本账号消息，不为列表额外读取聊天内容。右上角「历史」按需打开，支持按标题筛选、切换独立会话和新开对话；Esc、回当前或点遮罩收起。宽度不足 880 个逻辑像素时用「Abu · 菜单」弹出角色列表。支持深浅外观；四个头像编入程序。右上角「更多」可刷新、翻页、回到最新、重命名、清空、删除非默认会话。未锁定的空会话可选模型；已有内容或已指定模型时，用目标模型新建。
- GTK 和 Win32 共用 Leaf Neutral 浅深色及原生输入控件。聊天标题同时显示角色和当前会话，宽窗可从标题栏直接新开对话。提问右对齐，开放式回复上方显示作者与模型。「回到最新」由用户主动触发，历史标题筛选可清除检索词，空结果可重置全部筛选。420px 窗口保留会话标题、消息输入及操作，GTK 的发送图标保留原生名称和悬停提示。账号栏的月亮或太阳切换外观，窄屏也可在设置中切换。
- Enter 发送，Shift+Enter 换行，Ctrl+N 新对话，Ctrl+F 查本会话，Ctrl+K 打开所有角色的本地查找，Ctrl+, 打开设置。输入框发起发送时，回执确认期间原草稿为只读。保持输入框焦点即可在回复开始后按 Esc 停止，焦点也可主动移开。Esc 在子页返回或取消。合成输入不抢键，身份核对和待确认写入期间暂停导航。
- **全历史搜索**从聊天的查找按钮或 Ctrl+F 打开。在本会话或指定角色全部会话中按字面搜索，每页 20 条。「时间范围」可填写 RFC3339 起点（含）和终点（不含），收起后保留筛选。下一页使用原筛选和服务器游标。打开结果前重新核对身份、角色和会话，再按消息 ID 读取原文并检查时间和关键词。删除、过期或无法核对的结果不会打开。旧服务缺少接口时显示升级提示，可以手动切换到本地查找。
- **本地查找**在已授权的历史分页上匹配正文、回复和普通附件名，保留本会话、当前角色和所有角色范围。每次最多 80 次 GET（含目录）或 80 个结果；达到上限提示不完整。退出、取消或修改条件后丢弃旧结果。
- **会话导出**在「更多」选择当前会话和一个新的本地文件，再确认写入。按历史分页从新到旧生成 UTF-8 JSONL，含正文、回复、回复状态、消息时间、引用位置、附件名、联网步骤与公开来源、可读取的入选文档原文及来源。普通附件的历史接口仅返回名称；已删除或历史服务不提供的文档段落附来源说明。导出不上传、不包含登录凭据和内部回执。完成前写临时文件，成功后发布到所选文件名，不覆盖已有文件；取消或失败不报告成功。请选私密位置。Linux 目标文件系统须支持硬链接，Windows 仅接受本地盘符。
- 历史每页最多 16 轮，超渲染预算时保留完整轮次。读取失败会保留当前画面和草稿，可重试翻页或用「回到最新」重新加载。最新页已成功加载时，「回到最新」仅滚动到末尾。点「详情」可复制、引用、删除或对最新消息编辑重发、重试、重新生成。「更多」可读取服务实时计算的早期对话摘录，读取不调用模型。
- Markdown 使用 Leaf 原生文档控件，不执行 HTML、脚本或远程图片。支持标题、列表、强调、引用、表格、代码高亮和逐块复制。仅允许经确认的 HTTPS 链接交给系统浏览器；不保证目标网页安全。复杂或超预算内容回退纯文本。
- 当前聊天页只在内存复用最多 16 条已完成回复的 Markdown 解析结果。按正文精确匹配，离开聊天页或更换账号、角色、会话时清空。窗口宽度和字号所需的测量随渲染重算。
- 前台聊天窗口用独立网络线程长轮询当前角色，在「历史」标注未读。当前会话在最新页时同步对端变更；翻页、向上滚动、打开历史面板或隐藏窗口不会代为已读，回到可见的消息末尾才确认。切换账号、会话、断线或重新激活后重新对齐；不调用模型或自动重发。
- 引用消息时输入台保留「取消引用」并显示该条用户原文的单行短摘（压平换行与连续空白、按 Unicode 截短，不写入草稿、不增加发送字段）；发送后的那一条时间线也在用户气泡上方显示同样格式的引用短摘。短摘只在当前账号、角色、会话的已加载页内按精确 ID 读取原消息 content，并须与消息记录的原消息时间戳（quoteCreated）一致；原消息不在当前页、已删除、时间戳不符、同 ID 不同时间戳或旧协议缺失时间戳时只显示「引用的消息不在当前页」或「引用原文不可用」等中性提示，不显示回复正文或材料数据，也不使用搜索缓存、摘要、其它会话或额外请求。取消引用或切换身份、角色、会话不会沿用旧短摘。
- 先保存消息，再用独立运行 ID 打开 POST SSE。核对回复时可继续编辑下一条消息。断流、停止或 done 缺少运行 ID 时读取历史，不自动重发；旧服务的在途回复约每 1.8 秒读一次，最多 40 次，失败后手动刷新。未确认停止时不解锁发送。切换或关闭窗口不保证取消服务端生成。网络线程的普通请求预算为 20 秒、回复 150 秒，系统 DNS 可能另外阻塞。窗口隐藏时 UI 更新可能暂停。
- Ctrl+Shift+N 或设置中的「新建独立窗口」启动新的原生进程，需要单独登录。只给第一份主进程使用可记忆配置的权限；独立窗口不读取、保存或清除主窗口的快照。关闭一个实例不影响其他窗口。切回窗口时按当前会话或工具刷新；按 Esc 可分层返回。
- 设置中可主动隐藏到系统托盘。Windows 使用通知区，Linux 使用会话 D-Bus StatusNotifierItem 与菜单；注册不成功时保持窗口可见，宿主退出后自动恢复。点击图标显示窗口，右键菜单可退出。任务通知默认关闭，本窗口显式开启后约每 15 秒检查当前角色最近任务，首次读取只建立基线，按会话和 ID 去重。退出、注销后停止，切换角色重新建立基线；只发送通用提示，不显示账号、正文、服务器或任务标题。网络繁忙、计算机休眠、系统禁止通知或后台检查间隔内的切换可能延后或错过提醒，以任务中心记录为准。
- 账号设置中可注销再选其他服务器，最近地址最多 8 个。草稿按服务器、账号、角色和会话隔离。默认仅保留在内存，注销或收到 401 时清空。主动选择记住后，仅保存最近一个登录的令牌、文字草稿、当前及各角色最近会话 ID、外观和最近地址；不保存密码、附件、引用和聊天记录。正常退出时更新草稿，超过 4000 字或总快照 256 KiB 可能无法保存。直接关窗不会撤销服务端登录。
- Windows 使用当前用户 DPAPI，密文位于用户配置目录的 `AbuDesktop/session.dpapi`；Linux 需要 Secret Service、会话 D-Bus 和 `/usr/bin/secret-tool`、`/usr/bin/timeout`。不可用时不退回明文。清理失败须检查系统密钥库；不应在共享身份下记住登录。回环测试禁用真实密钥库。
- `native.c` 和 `password.c` 仅给本进程的 Leaf 窗口补充平台行为。升级 Leaf、改菜单标题或登录/查找提示时，需重新实测快捷键、IME、搜索焦点和密码遮罩。

### 工具与会话

登录和恢复身份核对期间，服务器、账号及切换入口冻结。每个网络任务携带不可变的服务器和账号绑定；身份变化会拒绝继续发送或保存。提交消息、编辑和核对结果时不能切走；正常流式回复仍可切换。遇到未确认的提交先刷新核对，不要重复发送。

聊天右上方「工作区工具」进入以下页面。返回聊天保留文字草稿。编辑表单、授权码和控制权不会进入登录快照；离开工具前请主动交还或关闭受控浏览器。离开页面不等于撤回已提交的操作。

- **角色与记忆**：编辑名称、头像、设定和模型，管理角色的记忆、共享标记和自动记忆。删除角色不可撤销。消息的「详情」也可选取记忆或协作材料。
- **分享角色**：打开此角色的「工作区工具 → 角色设置 → 分享」，确认后复制一行 `ABU-BOT-1:` 开头的文本。Android 与桌面可在「新建角色 → 粘贴导入」预览名称、头像、设定和模型，再确认创建独立角色。分享文本只包含上述四项。指定模型不可用时需恢复该模型或使用指定可用模型的分享文本。
- **会话协作**：先开启当前会话的协作，再填指令。定向发送须同时选择材料和其他角色，核对问题、回复、关联材料、模型及目的地后确认。不选材料和目标则由模型自动分派。可查看步骤、结果和取消在途协作；协作可能产生模型费用。
- **任务和计划**：按当前会话或整个角色查看，支持后台任务、结果、取消、显式重建、一次或每周的提醒与定时任务、暂停/恢复、删除和历史计划。新任务绑定当前会话。切回窗口时刷新未编辑的列表或详情，也可手动刷新。普通后台任务在 POST 前将 ID 和原文原子保存到用户配置目录 `AbuDesktop/task-receipts`。待确认记录按服务、已核实账号、角色和会话隔离，只保存必要字段，不含令牌。重开后到原会话的「任务」核对原任务；没有查到仍可能已提交。手动确认按原 ID 和正文重试，可能开始计费，服务若已保存则返回原任务。也可确认移除本机记录。明确重新创建已终止的任务才分配新 ID。
- **网页监控**在计划页选「新建每日网页监控」，核对固定公开 HTTPS 目标、监控范围（1–300 个 Unicode 码点）、每日执行时间和所选时区后确认。使用当前角色及会话的授权。首轮建立基线，变化时可能调用服务默认模型；无变化不调用模型。可查看状态与最近结果、暂停、恢复或删除。连续失败三次由服务暂停；客户端不自动重试。
- **联网查询**默认关闭。在聊天「更多」仅为下一条普通提问开启，用完即关闭。服务端可能用问题原文查询公开网页，或检索同角色普通历史，可能产生模型费用。界面显示服务实际步骤和来源；点来源链接仍需确认。需人工处理时，核对原对话、票据网址、角色专属受控浏览器和授权版本，再确认打开。处理完可明确确认一次匿名复查，或作废票据；复查不使用人工页面、Cookie 或登录态。
- **聊天提醒**：输入明确的个人提醒（如“明天下午三点提醒我喝水”），或对纯文字使用「提醒」。发送前可改回普通消息。提醒消息只保存草案，不启动聊天回复；核对时间、时区和内容后再次确认才会创建计划。可从原消息重新进入。
- **后端兼容性**：当前服务按角色、会话和任务 ID 精确读取和取消，旧式无会话参数仅在命中唯一记录时执行；同 ID 跨会话有歧义时拒绝。旧服务（如 `b0f3215`）不接受会话参数时，详情仅在同一角色、同一会话内最多查五页列表并标注来源；取消失败不假定任务已停止，不自动重试或降级为无会话写入。
- **Gmail**：只请求只读权限，检查 Google 授权端点、服务器回调、只读范围和 PKCE，确认后才交给系统浏览器。回来刷新并核对邮箱和八位确认码，可取消授权、查看收件箱和纯文本正文、断开连接。不加载远程图片或将邮件交给模型。
- **受控浏览器**：由服务器提供隔离身份、任务和画面。共享身份会共享登录状态。人工接管后才可点按画面、输入、滚动或导航；控制代际变化时重新核对，避免重复操作。桌面不直接访问受控站点。未配置服务时显示不可用。
- **个人待办**：只使用内置个人待办的 App Session 和原生界面，不安装或执行第三方脚本。修改以数据版本为条件；冲突后请重新读取再编辑，不自动覆盖。

### 材料与本地转换

通过「＋ 材料」、拖入一个本地文件，或在输入框 Ctrl+V 粘贴图片。支持 UTF-8 文本（txt、md、csv、json、log，最多 3600 字）、PNG/JPEG（512 KiB、最大边 4096、400 万像素以内）。图片要求模型支持视觉。选中后本地预览，只请求模型目录；核对服务器、账号、角色、会话、模型及目的地，附加后发送时再次确认。目标变更或服务器拒绝时请刷新目标并重新附加。上传包含文件名和内容，不发送本地目录；图片可能含元数据，发送前请自行检查。材料可能用于本会话后续回复。

PDF 最多 32 MiB。填入单一页码（1–9999）并点「预览所选页」。Windows 10/11 x64 用系统 Windows.Data.Pdf（WinRT）渲染成 PNG，在同一程序的限时子进程内读取本地固定磁盘的普通文件；不另装程序，也不向安装目录添加文件。不支持网络盘、链接、过长路径及加密文档。Linux 可用系统 /usr/bin/pdftoppm，限支持的本地文件系统；从已验证的只读文件描述符读入，输出 JPEG，丢弃诊断流。两端只渲染所选页，最长边 1440，仍须符合上述图片大小限制；原始路径和文档不会写入消息。界面可取消，转换限时约 8 秒。系统组件不可用、非法页码、损坏、超时或输出过大时可重选或手工导出单页图片。核实预览和目的地后点「附加到草稿」，发送还需再次确认。


### 文档与个人知识库

聊天输入栏的「文档」独立于「材料」，默认打开当前角色、当前会话的临时文档。「个人知识库」须手动切换；既可选定该范围直接导入，也可从临时文档明确复制一份到库。导入前先在本机选 TXT、Markdown、CSV、DOCX 或整本 PDF（最多 4 MiB），再确认展示名、实际服务器及保留范围。服务器保存解析文本和定位，限制为 256 KiB 正文和 512 段。扫描无文本、加密、损坏或不能完整提取时导入失败。可在同一确认页按原操作键和原字节手动重试未确认的导入或复制。旧服务拒绝整本 PDF 时，可手动使用「材料」的原生 PDF 单页。

清单支持阅读、字面搜索及按段落定位。PDF 标注从 1 开始的物理页码。可从已显示页发起问题，并用该页特有的原文词定位。现有协议按词法在全文选段；如果返回其他页，预览会拒绝发送，用户可重新选词。历史详情按文档分组展示确实入选的页和段。选中位置按其原会话或个人库读取，删除后仍保留历史坐标。

阅读页仍可使用旧单文档预览。多选从清单加入 1–4 份文档，允许混合当前会话与个人库。按所示顺序对一个或多个文档提问或作全文总结，比较至少需要两份。预览展示实际模型、原问题、选入文件、范围及页和段位置，长预览逐批确认原文后方可发送。改变选单、顺序、原问题或模型目标后须重新预览。问答每份最多 6 段，任一份无实质命中则无预览。总结和比较使用全部解析段，服务材料上限 524288 码点和 198 条材料消息；大材料仍可能超过模型上下文限制，发送或显式重试可能产生费用。

客户端在核对按原顺序返回的文档、分段与回执后，原样提交 `selection`，随后沿用消息与独立运行 ID 协议。预览、搜索、入库、阅读和定位不调用模型。普通草稿保留；文档轮次不与普通材料、引用、提醒或自动联网组合。历史重试须确认并按 ID 重新核对服务端原消息。服务继续检查该消息仍是最新轮、冻结原文和原模型目标。旧服务只支持单文档时可继续从阅读页单篇发起。协议见 `docs/development-chat.md` 和 `docs/documents.md`。

## 本地测试

需要 Python 3.10+；仅 TLS 夹具生成临时证书时另需 OpenSSL 3 命令行（不是 Windows 客户端依赖）。下列夹具只绑定随机端口 `127.0.0.1`，使用内存合成数据，不调用真实账号或付费模型。仅测试构建定义 `abuLoopback`：只接受 127.0.0.1 的 HTTP(S)，TLS 仍校验主机与 CA；Linux 测试 CA 通过 `SSL_CERT_FILE` 指定。Windows 使用系统链，不向系统导入测试 CA，所有临时自签名证书都应被拒绝。不要将测试构建用于日常聊天。

```sh
mkdir -p build
nim c -r -o:build/protocol_test tests/protocol_test.nim
nim c -r --path:"$LEAF/src" -o:build/reading_test tests/reading_test.nim
nim c -r -o:build/local_test tests/local_test.nim
nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:build/daily_test tests/daily_test.nim
python3 -B tests/fixture.py --daily ./build/daily_test
nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:build/client_test tests/client_test.nim
python3 -B tests/fixture.py ./build/client_test
python3 -B tests/tls_fixture.py ./build/client_test
nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:build/model_config_test tests/model_config_test.nim
python3 -B tests/model_config_fixture.py ./build/model_config_test
nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:build/documents_test tests/documents_test.nim
python3 -B tests/documents_fixture.py ./build/documents_test
nim c -r -o:build/services_test tests/services_test.nim
nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:build/integrations_test tests/integrations_test.nim
# Linux 另需 GdkPixbuf；只模拟 OAuth、邮件和受控浏览器，不连接真实服务
python3 -B tests/service_fixture.py --tls ./build/integrations_test
```

覆盖注册的 201 回执、身份核对、邀请码错误、账号冲突、注册关闭、限速、异常和不重复 POST，以及 401 与再次登录、重定向、证书信任与错主机、角色和会话创建、历史游标、中文分块增量、done/error/断流、错误运行 ID、停止和旧响应隔离。Windows 下去掉 `-d:ssl` 和 `-d:sslVersion=3`（不包含仅 Linux 的 GdkPixbuf 夹具）、测试程序加 `.exe`，Python 命令用 `py -3`。

全历史工作流夹具通过两个进程核对普通任务原 ID 回执，并模拟检索游标、精确读、取消导出、SSE 真实来源字段、专属身份校验及监控计划管理。文档夹具检查上传原字节、PDF 按页预览、混合作用域有序多选、完整长文比较、源段回看、旧服务提示、撤销预览与历史重试核对。不替代实窗检查：用隔离家庭桩分别在 GTK 和原生 Windows 确认文件选择取消及确认前无上传、临时/个人范围、分页与定位、全部入选原文可滚读、切后台后旧预览不能发送、输入焦点/未读、来源回看、旧材料和 PDF 单页。Linux 上的 Windows `nim check` / `--compileOnly` 只是跨平台分支检查，不能代替 Windows 原生链接与交互。

真实 Go 协议联测（Linux，本地已缓存后端依赖；家庭账号、模型和存储均为临时合成数据）。独立模块只读引用后端，不修改后端模块。当前服务必须通过精确详情和取消。仅对已冻结的旧后端，另传 `--legacy` 给测试客户端（在服务自动追加的 URL 之前）；输出 `LIMIT` 不能视为取消成功。

桌面 Linux CI 在原有离线测试之后自动运行这些联测（`--backend` 是显式可选参数，不传时 `release.py test` 仍保持原样，只需桌面工具链、完全离线）。`--backend` 是后端模块目录，`--leaf` 是已固定版本的 Leaf 源码目录，两者都相对当前工作目录解析（也可传绝对路径）；`--out` 是独立的构建输出目录。

本地从仓库根目录执行（Leaf 源码按你的实际位置替换，例如 `../leaf`）：

```sh
# 仓库根目录；backend 是本仓库的 backend/，Leaf 在 ../leaf
python3 -B desktop/release.py test --target linux --leaf ../leaf --out build/native --backend backend
```

CI 的 Linux 任务在解压出的 `$BUILD_ROOT` 里运行，checkout 的 `backend` 不在 `$BUILD_ROOT` 内，所以显式传入工作区路径：

```sh
# GitHub Actions Linux 任务（当前目录 $BUILD_ROOT；leaf 已复制到 $BUILD_ROOT/leaf）
python -B desktop/release.py test --target linux --leaf leaf --out native \
  --backend "$GITHUB_WORKSPACE/backend"
```

`--backend` 仅支持 Linux（Windows 目标会拒绝）。它在临时模块里通过 `replace` 只读引用该后端（不改写其 `go.mod`/`go.sum`），每个用例各自启动一个临时家庭服务并依次运行 `features_test.nim`、`chat_sync_test.nim`（两处登录）、整本 PDF 提取和多文档协议联测 `documents_go_test.nim` 及 Xvfb 实窗 `gtk_chat_sync.py`。Go 构建固定 `GOPROXY=off GOSUMDB=off GOTOOLCHAIN=local CGO_ENABLED=0 -mod=readonly`，只用模块缓存；CI 只在 Linux 任务里先执行一次 `GOWORK=off go mod download`（工作目录 `backend/`，随后用 `git diff --exit-code -- go.mod go.sum` 确认锁文件未变）。Windows 任务不传 `--backend`，不依赖这些联测；全部账号、模型和存储都是临时合成数据，不连接外部服务。

```sh
(
  set -eu
  tmp=$(mktemp -d)
  trap 'rm -rf -- "$tmp"' EXIT
  sed '1s|^module .*|module abu.local/backend/desktoptest|' ../backend/go.mod > "$tmp/go.mod"
  printf '\nrequire abu.local/backend v0.0.0\nreplace abu.local/backend => "%s"\n' "$(cd ../backend && pwd)" >> "$tmp/go.mod"
  cp ../backend/go.sum "$tmp/"
  cp tests/household.go "$tmp/main.go"
  (cd "$tmp"; GOPROXY=off GOSUMDB=off GOTOOLCHAIN=local CGO_ENABLED=0 go build -mod=readonly -o server main.go)
  nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:"$tmp/features" tests/features_test.nim
  ABU_TEST_RECEIPTS="$tmp/receipts" timeout 75 "$tmp/server" "$tmp/features"
  nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:"$tmp/sync" tests/chat_sync_test.nim
  timeout 45 "$tmp/server" "$tmp/sync"
  nim c -d:ssl -d:sslVersion=3 -d:abuLoopback -o:"$tmp/documents-wire" tests/documents_go_test.nim
  timeout 75 "$tmp/server" "$tmp/documents-wire"
  # 已构建 GTK 回环版本时，可另跑真实双登录窗口：
  # GSK_RENDERER=cairo GTK_A11Y=none timeout 60 xvfb-run -a "$tmp/server" python3 -B tests/gtk_chat_sync.py ./build/abu-local
)
```

实窗测试：按本机平台的构建命令增加 `-d:abuLoopback` 并将输出另命名为 `build/abu-local`，然后运行：

```sh
# Linux GTK 自动回归：另需 Xvfb、xdotool，默认缩放 1、窗口左上角 (0,0)
GSK_RENDERER=cairo GTK_A11Y=none timeout 45 xvfb-run -a python3 -B tests/gtk_regression.py ./build/abu-local
# 两个独立回环端口；延迟身份回执和消息提交回执，验证请求归属与次数
GSK_RENDERER=cairo GTK_A11Y=none timeout 45 xvfb-run -a python3 -B tests/gtk_security.py ./build/abu-local
# 420px 窗口注册；需要上文的 ABU_GTK_PROBE
GSK_RENDERER=cairo GTK_A11Y=none timeout 45 xvfb-run -a python3 -B tests/gtk_registration.py ./build/abu-local
# 420px 窗口的提供商设置、新会话偏好和角色分享；使用同一 ABU_GTK_PROBE
GSK_RENDERER=cairo GTK_A11Y=none timeout 55 xvfb-run -a python3 -B tests/gtk_model_config.py ./build/abu-local
GSK_RENDERER=cairo GTK_A11Y=none timeout 55 xvfb-run -a python3 -B tests/gtk_bot_share.py ./build/abu-local
# 手动测试
python3 -B tests/fixture.py --ui ./build/abu-local
```

将终端提示的本地地址填写到窗口，用夹具账号 `family` 和测试专用口令 `test-only` 登录。尝试更早消息、切换角色、新建对话、深浅外观和中文多行；发送普通文本观察增量，发送 `markdown` 后点链接并取消、在阅读器复制代码，发送 `resume-run` 验证自动读取历史，发送 `long` 后滚动，发送 `stop` 后点停止，发送 `drop` 核对历史，发送 `expired-session` 检查退出。关闭窗口结束夹具，限时 5 分钟。Linux 无显示器时可在 Xvfb 中运行同一入口并用 X11 自动化工具操作。
