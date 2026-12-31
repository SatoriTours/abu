# 模型适配层切片

前提：继续阶段 1；指定模拟器当前离线，设备验收独立阻塞。
范围：Go 模型接口及 OpenAI Chat Completions 兼容协议适配器，完全用本地测试服务，不读取/调用真实模型账号。
不等于选定供应商；该适配器是统一接口的一种实现。其他协议后续增加实现。

接口：Message{Role,Content}；Completer.Complete(context.Context, []Message) (string,error)。
配置必须显式给定 BaseURL（包含 /v1 等前缀）、Model、APIKey；仅 HTTPS 或本机 HTTP。
客户端禁止重定向、设置超时，响应上限 1 MiB；取消传递。非 2xx、空回复、工具调用、无效 JSON 不冒充成功。
上游错误正文不进入返回错误，避免泄漏密钥或用户内容；默认不重试，避免重复计费。
先写测试并确认缺失接口失败，再实现、Go race/vet/build 验证。
本轮不把适配器接入 HTTP 聊天端点；待指定模型和配置方式后实现回复状态/持久化及客户端。

执行结果：适配器与测试已落盘，全量 Go race/test/vet/build 通过；未调用真实供应商、未修改安卓 APK。
验收时原设备（现已退役）离线，单次重连失败，未切换其他设备。独立验收未完成。
