# Copilot Mobile Relay 技术设计

本文对应 [v0.1.2](https://github.com/richarddzh/ghcp-mobile/releases/tag/v0.1.2)。安装、配对和撤销步骤见[安装指南](https://richarddzh.github.io/ghcp-mobile/)。

## 1. 结论

Android 和电脑可以通过 Azure Blob Storage 双向传递指令和回执。两端只发起出站 HTTPS 请求，手机不需要知道电脑的地址。电脑端复用 GitHub Copilot App 当前登录用户的 Session 管理能力。

目前已经在本机通过 extension 读取到桌面 App 的 Session 和 Project 列表。Android APK 已生成并通过签名校验。发送和新建的调用参数已在模拟环境核对，尚未用真实手机和 Azure Storage 完成这两条路径的端到端验收。

| 用户操作 | 实现 | 当前边界 |
|---|---|---|
| 浏览 Session | 获取 App 当前可见的 Session、Chat 和 Project，按名称、分组和短 ID 展示 | 手动刷新；不读取消息历史；范围取决于宿主 Session 的权限 |
| 发送指令 | 选择目标，电脑重新核对完整 ID，调用 `send_session_message` | 只有一个 runtime 时它自身只读；收到回执后，任务可能还在排队或等待审批 |
| 新建 Session | 选择已配置的 Project，调用 `create_session` 并附带首条 prompt | 使用 `interactive`；不从手机指定本地路径、分支或审批策略 |

## 2. 架构选择

```mermaid
flowchart LR
    M["Android · MainActivity / Relay"] -->|创建 inbox，读取 replies| B[("私有 Azure Blob container")]
    D["Windows · 单机服务"] -->|轮询 inbox，写入 replies| B
    D <-->|本机 named pipe| E["用户级 extension"]
    E -->|session.rpc.tools.execute| A["GitHub Copilot App"]
    A --> S["已有 Session"]
    A --> N["新建 Session"]
```

[github/app](https://github.com/github/app) 提供产品说明、安装包和更新记录。`setup` 安装用户级 extension。App 启动本地 runtime 时加载 extension，通过 `joinSession()` 加入当前 Session。各实例每次断开后等待 3 秒重连，只有 `start` 启动的单个前台服务访问 Azure。管道名由本机独立 key 派生，IPC 使用 AES-GCM，按连接随机值、方向和序号绑定请求及回复。手机拿不到本机 key。

至少一个普通本地 App runtime 需要运行。列表取自首个成功响应的 runtime，受其可见范围限制。发送时排除目标自身，其余 runtime 可代为调用。只有列表查询可以在失败后切换入口；发送和新建不自动重试。退出 App 或所有 runtime 停止时服务暂停轮询。`tools.execute` 属于实验性接口，App 升级时应复查 tool 名称、参数和返回格式。

首版面向一台电脑和一部手机，采用一个固定的 `inbox` 和按请求 ID 区分的 `replies`。相较于消息队列，单槽设计只需一个 container，代价是不能并发排队。手机在上一个请求未被取走时不能覆盖它。

## 3. 一条指令的完整路径

以选择已有 Session 并发送「请总结当前改动」为例：

1. 手机从列表保留目标的完整 ID，生成随机 UUID 和毫秒时间戳，将 `op=send`、`target`、`prompt`、`id`、`time` 编成 JSON。界面显示的短 ID 只用于辨认。
2. 手机使用配对 key 加密请求，通过 `If-None-Match: *` 创建 `inbox`。Azure 接受写入只代表请求已暂存。
3. 电脑约每 3 秒读取一次 `inbox`，检查认证标签、UUID 和时间窗口。校验失败会按当前 ETag 删除无效请求，不调用 App。
4. 电脑使用条件创建写入 `replies/<UUID>`，内容为 `pending`。只有成功创建记录的消费者可以调用 App。随后重新获取可见 Session 列表，确认目标仍然存在且不指向宿主。
5. 电脑将完整 ID 和原始 prompt 传给 `send_session_message`。收到 tool 结果后，按 ETag 更新为 `ok` 或 `error`，再按原始 ETag 删除 `inbox`。
6. 手机每 1.5 秒读取对应回执，最多 30 次。收到 `ok` 后显示桌面 tool 的返回文本。模型的后续输出、审批对话和最终任务结果仍在桌面查看。

`list` 和 `create` 共用相同的传输流程。`list` 只返回界面需要的字段，过滤本地路径等原始元数据。`create` 先调用 `list_repositories` 校验 Project，再传入 `project_id` 和 `kickoff`。

## 4. 安全和信任边界

| 边界 | 实现及限制 |
|---|---|
| Storage 访问 | 两个 HTTPS container SAS。手机为 `rc`，电脑为 `rcwd`。不将 Storage account key 或 GitHub 登录凭据交给手机。SAS 对整个 container 生效，因此每对设备独占一个 container。 |
| 数据内容 | 安装器生成 32 字节随机 key。AES-256-GCM 使用 12 字节随机 nonce 和 16 字节 tag，AAD 绑定协议版本与 Blob 路径。Storage 仍可观察访问时间、长度和请求 ID。 |
| 设备配对 | `%USERPROFILE%\.copilot\mobile-relay\config.json` 依赖本机文件权限。`qr` 输出版本号、电脑名、手机 SAS URL 和配对 key。手机本地解码，成功获取列表后才用 Android Keystore 加密保存，替换上一台电脑。保留旧 JSON 文件导入入口。 |
| 操作权限 | 电脑只分派 `list`、`send`、`create`。没有任意 RPC、shell 或远程批准接口。但 prompt 可以触发目标 Session 已获授权的操作，配对文件应按远程控制凭据保护。 |

SAS 到期后需要重新配对。手机丢失时先停止服务，再撤销访问并轮换 key。删除本机配置无法使已复制的凭据失效。对于公司代码，还需确认组织允许将这些加密数据放入选定的 Storage account。

## 5. 故障处理和成本

| 情况 | 系统行为与恢复方式 |
|---|---|
| 电脑离线 | 请求保留在 `inbox`。若电脑在有效窗口内恢复，仍可能执行。超过 5 分钟的请求会在下次轮询时丢弃。 |
| 手机超时或进程退出 | 不自动撤销，也不自动重发。手机未持久化未完成请求的 ID，重新进入后需在桌面核对。 |
| 电脑写入 `pending` 后崩溃 | 同一 ID 不再调用 App。可能尚未执行，也可能已执行但回执丢失。此处优先防止重复创建 Session，无法保证每条请求都执行一次。 |
| SAS 过期、权限不足 | 手机提示 HTTP 403；电脑轮询失败后逐步退避到最多 60 秒。检查双方 SAS 和系统时钟。 |
| App 升级或拒绝调用 | 返回未确认状态，检查 extension 日志和桌面提示。不要把未确认当作操作未发生。 |

持续空闲轮询每天约 28,800 次 Blob 读取。每次正常请求还包含创建请求、写入两次回执、删除请求及手机轮询。实际费用取决于区域、冗余方式和交易单价。建议用 lifecycle rule 清理 `replies/` 下超过一天的记录，保留时间需覆盖请求有效窗口。

## 6. 代码位置

| 文件 | 职责 |
|---|---|
| [desktop/install.mjs](../desktop/install.mjs) | `setup`、`start`、`qr`、`rotate`，集中轮询与退避 |
| [desktop/extension.mjs](../desktop/extension.mjs) / [bridge.mjs](../desktop/bridge.mjs) | 自动接入、本机 IPC 和多 runtime 路由 |
| [ScanActivity.java](../android/src/ScanActivity.java) | 相机预览、ZXing 本地解码 |
| [desktop/relay.mjs](../desktop/relay.mjs) | Blob REST、加解密、条件写入、目标校验和 App tool 适配 |
| [MainActivity.java](../android/src/MainActivity.java) | 配对、列表、Project 选择、输入和回执展示 |
| [Relay.java](../android/src/Relay.java) / [Envelope.java](../android/src/Envelope.java) | HTTPS、轮询、协议封装和 AES-GCM |
| [build.ps1](../android/build.ps1) | 使用 JDK 和 Android SDK 构建、对齐、签名和校验 APK |

## 7. 验证结果和上线条件

本机 App 重新加载后发现用户级 extension，经 Windows named pipe 调用 `list_sessions_and_chats` 和 `list_repositories`，返回 7 个 Session、5 个 Project，其中 1 个只读。探测没有向这些 Session 发送指令，结束后已移除临时 extension。

[自动化测试](../tests/relay.test.mjs) 的 7 个用例均通过，覆盖多 runtime 路由与断线、列表字段过滤、并发与重复请求、创建参数、过期与篡改、Storage HTTP 状态，以及 Java 和 Node 双向加解密。另用模拟 SAS 生成终端二维码，将字符还原为像素后用 ZXing 解码并检查 Android 配置解析。Android APK 的最低版本是 API 26，目标版本是 API 35。

**部署前仍需实机验收。** 使用专用测试 Project 和私有 container，手机关闭 Wi-Fi 后通过蜂窝网络完成以下检查：

1. 扫码后重开客户端，确认无需再次配对；对照桌面列表，检查单入口和多入口时的只读状态。
2. 向测试 Session 发送一条无副作用的指令，在桌面确认消息只出现一次且目标正确。
3. 选择测试 Project 新建 Session，确认桌面出现一个新 Session，首条 prompt 正确，手机刷新后可见。
4. 暂停桌面服务超过 5 分钟再恢复，确认过期指令未执行；更换过期 SAS 后重新配对，确认能够恢复通信。
