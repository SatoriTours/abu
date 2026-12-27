# 模型接入

阿布的 Go 服务连接 OpenAI Chat Completions 兼容接口，供家庭账号共用。模型密钥只配置在后端。Android 和桌面使用[家庭账号会话](household.md#账号接口)连接 Abu，开发令牌仅用于兼容旧开发空间。

## 配置服务端

在服务端设置 `ABU_MODEL_BASE_URL`、`ABU_MODEL_NAME`、`ABU_MODEL_API_KEY`。也可在 `backend/` 下显式指定私有配置文件：

```sh
go run ./cmd/abu -model-env "$HOME/.config/abu/model.env"
```

文件权限设为 0600，只接受已知的 `KEY=value`，其中非空同名环境变量优先。未指定 `-model-env` 时不会读取文件。上游使用 HTTPS，本机回环测试可用 HTTP。未配置模型时仍可管理角色、会话、历史和已安装工具的数据。聊天回复和新文本任务需要模型，生成草稿或 AI 数据建议也需显式请求模型。

## 角色与会话模型

管理员可通过 `ABU_MODEL_CATALOG` 增加同一上游和凭据下的模型选项，示例使用占位模型名：

```ini
ABU_MODEL_CATALOG=[{"id":"read-image","name":"读图助手","model":"vision-model-on-your-server","vision":true}]
```

客户端用 `Abu-Chat-Workflows: 1` 获取工作流字段，模型目录由 `GET /api/bots/models` 提供。角色设置 `modelId`，空值代表服务端默认模型。会话可在开始聊天前通过 `PUT /api/chat/sessions/{id}/model` 选择继承角色或指定模型，已保存的会话选择保持固定。所选模型被移除时，可新建会话选择可用模型。发送材料或确认文档时，服务端按预览冻结的目标校验。聊天按会话模型选择，协作按角色模型选择。普通后台文本任务、网页监控分析及小程序生成使用服务端默认模型。见[角色说明](bots.md)和[文档确认流程](documents.md)。

## 聊天回复与上下文

- `POST /api/chat/replies` 同步返回，`POST /api/chat/replies/stream` 流式返回 `delta`、`done` 或 `error`。回复按账号、角色、会话及消息定位，用 `runId` 区分运行；查回、停止与明确重试规则见[聊天协议](development-chat.md#已实现约束)。
- 普通回复从当前会话连续取有限的整轮近期对话，保留完整当前问题。重新生成时跳过本轮旧回复。角色说明、已获授权的记忆及明确引用按各自范围提供。
- 较早对话可参与[实时早期摘录](development-chat.md#已实现约束)。服务在当前会话的早期普通用户原文中保留首尾候选，并以当前问题的关键词限时查找相关中段。查看和回复使用同一规则，超时使用基础候选。摘录有固定条数和字符预算，只使用允许参与普通历史的原文，编辑和删除下次生效。这个步骤不调用模型，也不会保存为长期记忆。
- 文档回复使用确认的文档段落和当前问题。总结和比较可发送全部解析段落，受 Abu 材料限额及上游上下文限制。公开网页查询和定向协作各有单独的授权与确认流程。见[文档问答](documents.md)、[受控联网](browser.md)及[协作说明](chat-collaboration.md)。

请求可能在本地收到断线或取消前已经发生上游计费。明确重试可能再次计费。草稿生成是单次流式请求，校验失败后的修复由用户发起，见[小程序失败反馈与修复](generated-apps.md#失败反馈与显式修复)。

草稿流有一项兼容例外。仅当上游为 `https://magpie.home.jimxl.com/v1` 且模型为 `group/deepseek-flash-4.1` 时，三文件草稿请求附带 `thinking: {"type":"disabled"}`。这组设置曾用于一个真实草稿样例。

## 验证范围

真实模型聊天和阅读记录 V3 的生成与修改均有历史样例。小程序通用创建、修改和失败修复的当前证据来自本地合成场景。其他当前改造、正式环境和当前真机的状态见[改造与验收范围](roadmap.md#当前验证)。
