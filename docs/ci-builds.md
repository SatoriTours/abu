# 每次推送的构建包

在 GitHub 的 **Actions → CI → 对应提交 → Artifacts** 选择平台。每次分支 push 构建该次推送的头提交，也可手动运行；没有路径过滤，不因新推送取消上一轮。一次推送含多个提交不会逐个重放。只对信任的分支、提交和工作流使用下载包。

| 平台 | 下载文件示例 |
| --- | --- |
| Android Debug（可安装） | `Abu-Android-Debug-b123-48410dce9907.apk` |
| Go 服务端 | `Abu-Server-Linux-amd64-b123-48410dce9907.tar.gz` |
| Windows 10/11 x64（原生 Win32） | `Abu-Desktop-v0.1.2-Windows-x64-48410dce9907.zip` |
| Linux x86_64（GTK 4.14+） | `Abu-Desktop-v0.1.2-Linux-x86_64-48410dce9907.tar.gz` |
| Omarchy / Arch x86_64 | `abu-desktop-0.1.2.r123.g48410dce9907-1-x86_64.pkg.tar.zst` |

`b123` / `r123` 代表 CI 构建号；最后 12 位十六进制来自本次提交。桌面版本读自 `desktop/VERSION`。前四个 Artifact 名是表中的文件名去掉包扩展名；Arch 的外层名如 `Abu-Desktop-v0.1.2-Omarchy-Arch-x86_64-48410dce9907`。保留 14 天。网页先解开 GitHub 外层 ZIP，得到原包与同名 `.sha256`；Windows 的内层 ZIP 才是安装包。

```sh
# 按实际 run 和 Artifact 名替换，每次用新目录。
gh run download 123456789 --repo SatoriTours/abu \
  --name Abu-Desktop-v0.1.2-Linux-x86_64-48410dce9907 -D abu-linux
cd abu-linux
sha256sum -c *.sha256
```

Windows 可用 PowerShell `Get-FileHash -Algorithm SHA256 .\Abu-Desktop-*.zip`。随包摘要只能检测损坏；执行或安装前，**另从可信渠道核对完整 SHA-256**。这些不是正式签名发行物。

- Android：安装 APK（`local.abu.debug`，独立 Debug 签名）。不同运行机器的 Debug 证书不一定一致，不能保证覆盖升级。Release 只做原有构建与清单检查，不对所有分支签名发布。
- 服务端：见[后端构建包](backend-build.md)。只供下载，不部署、不包含数据。
- 桌面通用包：在新目录解包，按包内 `README.txt` 或 [DISTRIBUTION.txt](../desktop/DISTRIBUTION.txt) 操作，先用 `abu-setup check ARCHIVE TRUSTED_SHA256` 校验。个人安装不使用 root；Linux 个人版的菜单为 `local.abu.Desktop.desktop`，程序在 `~/.local/share/abu-desktop/current/`。
- Omarchy / Arch：用下列命令检查**系统包**，勿用通用包安装器处理它。需要 glibc 2.39+、GTK 4.14+、OpenSSL 3、CA 和 D-Bus，中文字体、Secret Service 与 PDF 工具见包的可选依赖。未签名本地包仅在系统信任策略允许时安装，不应降低签名要求。

```sh
# 已独立核实摘要，在仅含这一份包的目录中
sha256sum -c *.pkg.tar.zst.sha256
pacman -Qip ./*.pkg.tar.zst
pacman -Qlp ./*.pkg.tar.zst
# 可选：确认来源和文件列表后再安装到 /usr
sudo pacman -U ./*.pkg.tar.zst
/usr/bin/abu-desktop
# 只移除系统包：sudo pacman -R abu-desktop
```

系统菜单为 `/usr/share/applications/abu-desktop.desktop`，图标为 `abu-desktop`，不写个人安装器目录。两种方式可能共用用户配置，不是独立账号沙箱。Arch 包复用同一 Linux 原生程序，不含安装器。CI 不安装系统包，也不代表验收了真实 Omarchy / Wayland 会话。

## 构建与渠道边界

- [.github/workflows/ci.yml](../.github/workflows/ci.yml) 并行调用 [checks.yml](../.github/workflows/checks.yml)（Go、Android 两个独立 job）和 [desktop.yml](../.github/workflows/desktop.yml)（Linux / Windows 原生矩阵，不互相取消）。Linux 的通用包先上传，再用 `makepkg` 组装 Arch 包；后一步出错不丢失通用包。
- 桌面 Linux 任务在原有离线 `test` 之后追加真实 Go 家庭服务联测：传入 `--backend "$GITHUB_WORKSPACE/backend"`，在临时模块里只读引用 checkout 的后端，依次运行 `features_test`、`chat_sync_test` 双登录同步与 Xvfb 实窗 `gtk_chat_sync`。账号、模型和存储均为临时合成，仅回环访问。Go 依赖由 `backend/go.mod`/`go.sum` 锁定；只有该 Linux 任务先执行一次 `GOWORK=off go mod download`（并校验 `go.mod`/`go.sum` 未被改写），联测过程本身固定离线且只用模块缓存。Windows 任务不传 `--backend`，默认 `release.py test` 仍是不依赖后端的离线测试。
- Go 按 `backend/go.mod` 安装。桌面共用 Nim 2.2.6，固定官方发布资产的 SHA-256 后解压。Leaf 只读 `desktop/LEAF_COMMIT` 的单行完整 SHA；检出后比对 HEAD，`desktop/release.py` 再校验源码与许可证摘要。Linux 使用 GTK 与 Xvfb，Windows 使用原生 MinGW-w64 和 windres。两端均执行 `build`、`test`、`pack` 及安装器 `check`，不以交叉语法检查代替。
- 构建任务只读。main push 的 Android、Go 和桌面构建都通过，且提交仍是 main HEAD 时，CI 更新唯一的 [`test` 预发行](https://github.com/SatoriTours/abu/releases/tag/test)。轻量 Tag 指向本次提交，只允许快进。预发行不占 latest，说明记录当前构建号、完整 SHA 和相对上次的变更。
- 从发行说明顶部下载当前构建的 Windows x64 内层 ZIP、Android Debug APK 和 Linux x86_64 服务端归档。Windows ZIP 保留 Actions 内层文件的原始字节，发行文件名附构建号和尝试次数。安装前可用 PowerShell 的 `Get-FileHash -Algorithm SHA256` 核对说明里的完整摘要。Linux 桌面和 Omarchy / Arch 继续通过 Actions 下载。
- 发布任务串行执行，从同一 run 按确切工件名下载。部分重跑复用未重跑任务的工件。更新会短暂隐藏同一个 Release。在草稿中核实三件新包、快进 Tag 并按记录清理旧包，确认 Tag、说明和三件包一致后才重新公开。
- main 在 Tag 切换前前进时，任务撤销本次已登记的包并恢复上一版。Tag 已快进后的发布失败会核对草稿并再试一次，仍无法完成时保留草稿供下次接续。
- 普通 CI 执行 Debug 构建、单测、Lint 和打包清单检查。正式签名构建由 [android-release.yml](../.github/workflows/android-release.yml) 在用户推送 `vX.Y.Z` Tag 时触发。
- 修改 CI 后从仓库根目录运行 `python3 -m unittest discover -s scripts -p 'test_*.py'`。只读构建流程本身不能替代仓库对工作流改动、分支写入和签名密钥的权限保护。

## 从已经核实的 Linux 包重建 Arch 包

使用本次 CI 对应源码和 Linux 通用包、原始文件名与摘要文件，需要 x86_64、Bash、makepkg、fakeroot、pacman、bsdtar、zstd、desktop-file-validate。以普通用户在仓库根目录运行；`GITHUB_RUN_NUMBER` 用原 CI 构建号替换。

```sh
export GITHUB_SHA="$(git rev-parse HEAD)" GITHUB_RUN_NUMBER=123
bash scripts/package_arch.sh /path/to/Abu-Desktop-v0.1.2-Linux-x86_64-48410dce9907.tar.gz ./new-arch
```

脚本检查包名、内外摘要、架构和菜单，使用 [PKGBUILD](../scripts/arch/PKGBUILD) 离线重打包，不检查构建机是否安装目标系统依赖、不剥离二进制。最后用 pacman 读元数据、解包逐件比对，再生成最终文件名的校验和。
