# 后端服务构建产物（CI Artifacts）

`CI`（`.github/workflows/checks.yml`）在 `go build / vet / test -race` 通过后，用固定参数
交叉构建 Linux amd64 服务，并在同一个只读 job 里上传成独立 Artifact。它只是**构建产物**，不等于已部署或已安装的服务。

## 产出
- 推荐下载 [全平台构建包](ci-builds.md) 中的 `Abu-Server-Linux-amd64-b<run>-<sha12>`。包含同名 `.tar.gz` 与 `.tar.gz.sha256`，在空目录校验并解包：
  ```sh
  sha256sum -c *.tar.gz.sha256
  tar -xzf ./*.tar.gz
  sha256sum -c SHA256SUMS
  ./abu-linux-amd64 -h
  ```
  归档保留执行权限；执行前还须独立核实来源和摘要。
- 兼容旧流程的原始 Artifact 名：`abu-backend-linux-amd64`
- 内容：`abu-linux-amd64`（静态链接的 ELF 64-bit x86-64 可执行文件）与 `SHA256SUMS`（只记录二进制文件名）
- 构建参数：
  `CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 go build -mod=readonly -trimpath -o <runner temp>/abu-linux-amd64 ./cmd/abu`
- 触发：任意分支 push、手动运行 `CI`，以及正式 Tag 复用只读检查（`checks.yml`）都会构建并上传该 Artifact；
  仅 main push 会按下述联合测试渠道另行投递，正式标签不会发布服务端。
- 保留期 14 天；Go 测试没过就不会产出该 Artifact（上传步骤在 build/vet/race 之后）。
- 上传前用 runner 自带的 `file` 断言产物是 `ELF 64-bit LSB executable, x86-64 … statically linked`，
  不符合就直接失败（不做 `|| true` 式容错），CI 日志会打印断言结果。

## PDF 提取引擎与随包许可

静态服务内嵌 `go-pdfium v1.20.0` 提供的 PDFium 8044 WebAssembly，
由 `wazero v1.12.0` 在进程内隔离运行。随依赖固定的 WASM 大小为
5,752,581 字节，SHA-256 为
`f651270c675cac90702b762f4b95d2b34e365cdb374065e40af016f4f0f304ea`。
构建沿用 Go 1.26 与上述 `CGO_ENABLED=0` 参数，运行时无需 `pdftotext`、动态库或额外侧车。
Go 模块版本和校验由 `backend/go.mod` 与 `backend/go.sum` 固定。

逐页文本由 PDFium 提取，独立的 WASI 页树校验由 Go 1.26.0 和
`giraffesyo/pdf v0.7.0` 构建。校验器压缩后为 1,386,545 字节，SHA-256 为
`4fbe93c821c2fd40ff98bab69a380d0d94e3c638e25fbb1a080491899ca05f47`。
两个模块顺序运行，共用本次提取的超时和并发名额。
更新校验器后可从 `backend/` 重建内嵌文件，再按原命令构建服务。

```sh
pdf_tree_tmp=$(mktemp -d)
GOTOOLCHAIN=go1.26.0 CGO_ENABLED=0 GOOS=wasip1 GOARCH=wasm \
  go build -mod=readonly -buildvcs=false -trimpath -ldflags="-s -w -buildid=" \
  -o "$pdf_tree_tmp/pdf-page-tree.wasm" ./cmd/pdf-page-tree
gzip -9n "$pdf_tree_tmp/pdf-page-tree.wasm"
cp "$pdf_tree_tmp/pdf-page-tree.wasm.gz" internal/httpapi/pdf_page_tree.wasm.gz
sha256sum internal/httpapi/pdf_page_tree.wasm.gz
```


用 `./abu-linux-amd64 -pdf-licenses` 查看二进制内的 PDF 依赖来源、版权与许可证全文。
该参数打印后退出，归档仍只需服务二进制和摘要文件。
来源详见 [go-pdfium v1.20.0](https://github.com/klippa-app/go-pdfium/releases/tag/v1.20.0)、
[PDFium 8044 WASM 授权包](https://github.com/bblanchon/pdfium-binaries/releases/tag/chromium%2F8044)
和 [wazero v1.12.0](https://github.com/tetratelabs/wazero/tree/v1.12.0)。

## 原始 Artifact 的下载与校验
```sh
# 任选其一
gh run download <run-id> --repo SatoriTours/abu --name abu-backend-linux-amd64 -D abu-backend-linux-amd64
# 或网页：Actions → 具体 run → Artifacts → abu-backend-linux-amd64

cd abu-backend-linux-amd64
sha256sum -c SHA256SUMS
chmod +x abu-linux-amd64
ABU_DATA_DIR=/path/to/data ./abu-linux-amd64 -listen 127.0.0.1:8080
```

- `gh run download` 只给 `--name` 时会把文件解包到当前目录；这里用 `-D abu-backend-linux-amd64`
  指定目录，后面的 `cd abu-backend-linux-amd64` 才成立（网页下载得到的也是同名文件夹）。
- 只接受从 Actions Artifact 下载的文件；不要用其它来源的同名文件替换。
- 需要 Linux x86-64（`GOAMD64=v1`）环境，其它架构不支持。
- 运行前自行准备 `ABU_DATA_DIR` 与监听地址；模型、Gmail 等是**可选连接器**，不配置时服务仍会启动，
  只是对应功能不可用。构建产物本身不含数据或私有配置。
- 构建通过不等于已部署、已安装或已验收；部署与生产配置不在本文范围。

## 也在测试预发行 android-test 里（与 APK 同一页）

main push 的 Android 与 Go 检查通过后，除 Actions Artifact 外，后端归档还会和 Debug APK 一起发布到固定公共预发行
`android-test`（标题「Abu 测试版」）。两者来自**同一个 CI run**，文件名只用构建号与尝试次数：

- APK：`Abu-Android-Test-b<GITHUB_RUN_NUMBER>-r<attempt>.apk`
- 后端：`Abu-Server-Linux-x86_64-Test-b<GITHUB_RUN_NUMBER>-r<attempt>.tar.gz`

这里的 `b` 是 CI 构建号，不是 App 语义版本；长提交 SHA、Actions run 和改动摘要写在发行说明里。

归档只用固定元数据打包含两件文件：`abu-linux-amd64` 与 `SHA256SUMS`；不含配置、源码或任何秘密，
重试同一构件字节一致。该预发行只保留最新一对（更早的本渠道资产会在新一对验证通过后删除）；
Actions Artifact 与 Releases 资产是两份独立产物，各自保留。

```sh
gh release download android-test --repo SatoriTours/abu --pattern "Abu-Server-Linux-x86_64-Test-*.tar.gz"
tar -xzf Abu-Server-Linux-x86_64-Test-*.tar.gz
sha256sum -c SHA256SUMS
chmod +x abu-linux-amd64
ABU_DATA_DIR=/path/to/data ./abu-linux-amd64 -listen 127.0.0.1:8080
```

同上：只接受从 Releases 下载的归档，先校验再运行；这是测试渠道，不是已部署服务。