# 阿布 Abu

阿布是一款连接同一 Go 服务的 AI 助手，提供 Android 和 Linux／Windows 桌面客户端。用家庭账号登录，即可在不同设备继续自己的角色、会话与任务。

[![阿布「布灵」深色设计稿](docs/assets/abu-design-dark.png)](docs/assets/abu-design-dark.png)

<details>
<summary>看看布灵的浅色版</summary>

[![阿布「布灵」浅色设计稿](docs/assets/abu-design-light.png)](docs/assets/abu-design-light.png)

</details>

*布灵角色与界面设计稿，非 App 实拍。*

## 可以用阿布做什么

- **对话与角色**：为工作或生活创建不同角色，分开管理会话。可搜索服务器历史、导出当前会话、续接回复，按需管理记忆或开启会话协作。
- **文档与公开网页**：导入文本、Word 或可提取文字的 PDF。先预览来源，再发起问答、总结或多文档比较。可按需开启受控公开网页查询，或对指定公开网页建立监控计划。
- **任务与提醒**：把任务交给服务端后台处理，或创建一次性、每周的提醒。关闭客户端后，已提交的任务和计划仍由运行中的服务处理。
- **Android 小程序**：在同一个 Abu 应用内使用个人待办，也可请 AI 创建或修改工具。预览并确认后安装，日常读写直接使用服务端数据。

[查看十项改造及验收范围](docs/roadmap.md)。

## 开始使用

1. 管理员按[后端构建说明](docs/backend-build.md)和[家庭服务部署说明](docs/household.md)准备 HTTPS 服务。需要 AI 回复、生成或后台文本任务时，在服务端[配置模型](docs/model-adapter.md)。
2. 按[Android 使用说明](android/README.md)或[桌面使用说明](desktop/README.md#使用与边界)连接服务。用自己的家庭账号登录。Android 设置支持修改密码、撤销登录会话及注销本人账号，详见[家庭账号说明](docs/household.md#账号接口)。
3. 管理员按[备份恢复说明](docs/household.md#备份恢复与故障)保管家庭数据。查询、监控和受控浏览器需要管理员按[浏览器说明](docs/browser.md)启用。
