# Copilot Mobile Relay 技术设计

本文对应 [v0.1.12](https://github.com/richarddzh/ghcp-mobile/releases/tag/v0.1.12)。参见[功能与 UI 需求及验收清单](https://richarddzh.github.io/ghcp-mobile/requirements.html)和[安装指南](https://richarddzh.github.io/ghcp-mobile/)。

首次运行 `.\setup.ps1`，输入 Storage Account Resource ID。脚本通过 Azure CLI 查询订阅所属租户并校验 Blob endpoint，创建独立私有 container，安装 extension 并启动服务。脚本不分配 Azure 角色。旧版配置需通过 `.\setup.ps1 -Rotate` 更换。

除非指定 `-ClientId`，脚本在目标租户按 `Copilot Mobile Relay - <Storage Account 名>` 查找应用注册，自动复用唯一满足 `AzureADMyOrg` 且 public client 回调包含 `dev.mobile.relay://auth` 的注册。没有同名注册时才提示创建。查询失败或同名注册无法唯一匹配时停止，避免重复创建或误选。自定义名称的注册可用 `-ClientId` 指定。

## 1. 结论

Android 和电脑可以通过 Azure Blob Storage 双向传递指令和回执。两端只发起出站 HTTPS 请求，手机不需要知道电脑的地址。电脑端复用 GitHub Copilot App 当前登录用户的 Session 管理能力。

`Chat` 是每台电脑的虚拟目录，收纳 `list_sessions_and_chats` 返回的 Chat 和未关联 Project 的 Session。浏览、发送和配置仍使用真实 Session ID。新建时使用 `session_kind: chat`，不传 `project_id`、branch 或 worktree，独立于转发请求的 Session。

目前已经在本机通过 extension 读取到桌面 App 的 Session 和 Project 列表。Android APK 已生成并通过签名校验。发送和新建的调用参数已在模拟环境核对，尚未用真实手机和 Azure Storage 完成这两条路径的端到端验收。

| 用户操作 | 实现 | 当前边界 |
|---|---|---|
| 浏览 Session | 按 Project 分组，同组内依据 `creator_session_id` 展示父子关系 | 列表不读取正文；缺少父节点时放在组的第一层 |
| 查看对话 | 打开时获取最近一页，滚到顶部按最早消息 ID 加载上一页，手动刷新最新回答 | 仅读取本机可见 Session 的文本，暂不支持云端和远程历史 |
| 发送指令 | 核对完整 ID，优先使用目标 Session 的 `session.send()` | 单个本地 runtime 即可继续 Autopilot；收到回执后，任务可能还在处理或等待审批 |
| 新建 Session | 调用 `create_session`，以 `project_id` 指定所选 Project，`detached: true` 确保新 Session 位于顶层，`coordinate_with_creator: false` 关闭与转发方的协调 | 默认 `interactive`，也可选择 `plan` 或 `autopilot`；手机不能指定本地路径或审批策略 |
| 设置参数 | `catalog` 获取新建选项，`options` 和 `configure` 读写已有 Session | 后者只路由到目标 runtime，按模型策略校验 model 和 reasoning 级别 |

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

至少一个普通本地 App runtime 需要运行。列表取自首个成功响应的 runtime，受其可见范围限制。extension 接入时报告是否支持 `session.send()`。目标支持直发或存在其他转发入口时，手机允许发送。只有列表查询可以在失败后切换入口；发送和新建不自动重试。退出 App 或所有 runtime 停止时服务暂停轮询。`tools.execute` 属于实验性接口，App 升级时应复查 tool 名称、参数和返回格式。

一部手机可配对多台电脑。每台电脑独立使用一个 container、固定的 `inbox` 和按请求 ID 区分的 `replies`。单槽不能并发排队，手机在上一个请求未被取走时不能覆盖它。

服务约每 30 秒写入加密的 `health`，runtime 从无到有或全部断开时提前更新。无 runtime 时仍写心跳，暂停读取 `inbox`。手机在前台约每 30 秒读取状态，超过 90 秒或电脑时间领先超过 30 秒视为过期。主动检测通过 `ping` 调用只读的 `list_sessions_and_chats`，仅返回 `pong`，不传目录。心跳与检测结果均不写入内容缓存。

## 3. 一条指令的完整路径

以选择已有 Session 并发送「请总结当前改动」为例：

1. 手机从列表保留目标的完整 ID，生成随机 UUID 和毫秒时间戳，将 `op=send`、`target`、`prompt`、`id`、`time` 编成 JSON。发送窗口显示的短 ID 只用于辨认。
2. 手机使用配对 key 加密请求，通过 `If-None-Match: *` 创建 `inbox`。Azure 接受写入只代表请求已暂存。
3. 电脑约每 3 秒读取一次 `inbox`，检查认证标签、UUID 和时间窗口。校验失败会按当前 ETag 删除无效请求，不调用 App。
4. 电脑使用条件创建写入 `replies/<UUID>`，内容为 `pending`。只有成功创建记录的消费者可以调用 App。随后由选定的入口重新获取可见 Session 列表，核对目标完整 ID。
5. 目标已连接并支持直发时，调用 `session.send({ prompt, mode: 'immediate' })`。空闲时开始新一轮，忙时向当前任务追加指令。不传 `agentMode`，保留原有 Autopilot 等模式。只有发送前找不到直发入口时才由其他 Session 调用 `send_session_message`。直发失败或回执丢失时不再转发，避免重复执行。按 ETag 更新为 `ok` 或 `error`，再按原始 ETag 删除 `inbox`。
6. 手机每 1.5 秒读取对应回执，最多 30 次。发送时立即显示本地气泡，收到 `ok` 后自动读取最新页。若历史写入延迟，间隔 2.5 秒最多补读两次，只读历史，不重发指令。按 Session、用户角色、文本和新增消息 ID 逐条匹配，已出现过的 ID 不重复抵消待同步气泡。待同步状态仅保存在客户端内存。审批仍在桌面处理。

### 按需读取对话

Session 是一条对话，runtime 是运行它并调用工具的程序。`history` 只需要入口能列出目标，允许查看入口自身的历史。电脑验证目标和游标为 UUID 后，从 `%USERPROFILE%\.copilot\session-state\<UUID>\events.jsonl` 末尾倒序读，提取用户文本、助手文本及 `task_complete` 摘要，按时间正序返回。每页最多 12 条，约 512 KiB；单条大消息可独占一页，密文上限 4 MiB。文件格式由桌面环境决定，无法复现全部工具卡片或附件。

电脑以配对 key 对目标 ID 和消息 JSON 计算 HMAC-SHA256，作为 `messages/<hash>` 的路径。手机提示最近缓存的引用，其他引用由电脑通过 HEAD 检查，仅在缺失时条件创建加密 Blob。回执只带有序引用和分页标记。Android 按电脑隔离目录、历史页、选项和预览，加密磁盘缓存合计 32 MiB。命中后直接展示，手动刷新或发送后才重新读取最新内容。

`preview` 验证目标可见性和助手消息中的链接，只允许 Session 的 `files` 或记录工作目录下符合限制的普通文件。通过 `files/<hash>` 复用加密预览。单文件上限 3 MiB。图片采样解码；HTML 禁用脚本、网络和本地访问。

`history` 按 `toolCallId` 匹配 `publish_chat_update` 调用与成功完成事件，提取发布正文、网页链接和本 Session 的图片。图片使用附件序号引用，`preview` 重新核对发布事件及附件声明的目录，避免跨目录读取同名文件。Android 在后台加载本地图片并复用加密缓存；外部 HTTP(S) 链接交给系统打开，不自动访问第三方图片网址。

### 刷新与界面状态

可用宽度达到 720 dp 时显示双栏。后台线程负责 Storage 请求、缓存、目录树构建和消息页 Markdown 预处理。ListView 按需生成可见行。刷新目录只重建左栏，保留右侧输入焦点。用户切换目标时取消旧读取并递增请求序号，过期回调无法更新当前页面。取消等待不会撤回已写入的请求。发送、新建和修改设置仍串行处理，防止误操作。

`list` 和 `create` 共用相同的传输流程。`list` 只返回界面需要的字段，过滤本地路径等原始元数据。`create` 先调用 `list_repositories` 校验 Project，再传入 `project_id` 和 `kickoff`。

## 4. 安全和信任边界

| 边界 | 实现及限制 |
|---|---|
| Storage 访问 | 电脑通过 `AzureCliCredential` 获取 Storage access token。Android 使用系统浏览器、Authorization Code + PKCE 和 `dev.mobile.relay://auth` 回调，请求 Azure Storage `user_impersonation` 和 `offline_access`。双方通过 HTTPS Bearer token 访问 Blob，实际权限由登录用户的 Azure RBAC 决定。 |
| 数据内容 | 安装器生成 32 字节随机 key。AES-256-GCM 使用 12 字节随机 nonce 和 16 字节 tag，AAD 绑定协议版本与 Blob 路径。Storage 仍可观察访问时间、长度和请求 ID。 |
| 设备配对 | `%USERPROFILE%\.copilot\mobile-relay\config.json` 依赖本机文件权限。二维码包含版本号、电脑名、无查询参数的 container URL、Tenant ID、Client ID 和配对 key，不含 Azure token。手机加密暂存登录请求，回调时校验 state 和 15 分钟有效期，可在进程重建后恢复。首次登录成功即用 Android Keystore 保护的密钥加密保存该电脑的配置和 refresh token，再获取列表。新增电脑保留其他配对。 |
| 操作权限 | 电脑只分派 `list`、`history`、`preview`、`send`、`create`、`catalog`、`options`、`configure` 和 `ping`。没有任意 RPC、shell 或远程批准接口。prompt 可以触发目标 Session 已获授权的操作，配对文件应按远程控制凭据保护。 |

登录过期可单独重新登录，无需更换配对 key。手机丢失时先停止服务，再撤销访问并轮换 key。删除本机配置无法使已复制的凭据失效。对于公司代码，还需确认组织允许将这些加密数据放入选定的 Storage account。

## 5. 故障处理和成本

| 情况 | 系统行为与恢复方式 |
|---|---|
| 电脑离线 | 请求保留在 `inbox`。若电脑在有效窗口内恢复，仍可能执行。超过 5 分钟的请求会在下次轮询时丢弃。 |
| 手机超时或进程退出 | 不自动撤销，也不自动重发。手机未持久化未完成请求的 ID，重新进入后需在桌面核对。 |
| 电脑写入 `pending` 后崩溃 | 同一 ID 不再调用 App。可能尚未执行，也可能已执行但回执丢失。此处优先防止重复创建 Session，无法保证每条请求都执行一次。 |
| 登录失效、权限不足 | HTTP 401 时检查登录状态，403 时检查 Blob 数据角色和网络策略。电脑轮询失败后逐步退避到最多 60 秒。 |
| App 升级或拒绝调用 | 返回未确认状态，检查 extension 日志和桌面提示。不要把未确认当作操作未发生。 |

持续空闲轮询每天约 28,800 次 Blob 读取。每次正常请求还包含创建请求、写入两次回执、删除请求及手机轮询。实际费用取决于区域、冗余方式和交易单价。建议用 lifecycle rule 清理 `replies/` 下超过一天的记录，保留时间需覆盖请求有效窗口。

## 6. 代码位置

| 文件 | 职责 |
|---|---|
| [setup.ps1](../setup.ps1) | 解析 Resource ID、验证 Azure 资源、配置应用注册与 container、启动服务 |
| [AzureLogin.java](../android/src/AzureLogin.java) | 浏览器登录、回调校验、token 交换与刷新 |
| [desktop/install.mjs](../desktop/install.mjs) | `setup`、`start`、`qr`、`rotate`，集中轮询与退避 |
| [desktop/extension.mjs](../desktop/extension.mjs) / [bridge.mjs](../desktop/bridge.mjs) | 自动接入、本机 IPC 和多 runtime 路由 |
| [ScanActivity.java](../android/src/ScanActivity.java) | 相机预览、ZXing 本地解码 |
| [desktop/relay.mjs](../desktop/relay.mjs) | Blob REST、加解密、条件写入、目标校验和 App tool 适配 |
| [MainActivity.java](../android/src/MainActivity.java) | 配对、列表、Project 选择、输入和回执展示 |
| [Relay.java](../android/src/Relay.java) / [Envelope.java](../android/src/Envelope.java) | HTTPS、轮询、协议封装和 AES-GCM |
| [build.ps1](../android/build.ps1) | 使用 JDK 和 Android SDK 构建、对齐、签名和校验 APK |

## 7. 验证结果和上线条件

本机 App 重新加载后发现用户级 extension，经 Windows named pipe 调用 `list_sessions_and_chats` 和 `list_repositories`，返回 7 个 Session、5 个 Project。探测没有向这些 Session 发送指令，结束后已移除临时 extension。

[自动化测试](../tests/relay.test.mjs) 覆盖多 runtime 路由与断线、列表字段过滤、并发与重复请求、创建参数、过期与篡改、Storage HTTP 状态，以及 Java 和 Node 双向加解密。[配置测试](../tests/setup.test.ps1) 模拟 Azure CLI，[登录测试](../tests/AzureLoginCheck.java) 模拟 token endpoint，覆盖 PKCE、state 和凭据刷新。Android APK 的最低版本是 API 26，目标版本是 API 35。

**部署前仍需实机验收。** 使用专用测试 Project 和私有 container，手机关闭 Wi-Fi 后通过蜂窝网络完成以下检查：

1. 扫码后重开客户端，确认无需再次配对；只保留一个本地 Autopilot Session，检查手机能否在任务进行中追加指令并保留模式。
2. 向测试 Session 发送一条无副作用的指令，在桌面确认消息只出现一次且目标正确。
3. 新建时，`catalog` 通过桌面返回的 `main_repo_path` 读取本地及 origin 跟踪分支，不传目录路径。`create` 再次校验所选名称。Git 仓库默认 `workspace_type: branch`，省略 `base_branch` 保持当前 HEAD，指定时切换共享 checkout。选择 `worktree` 时以指定分支或 Project 默认分支为起点。分别检查两种方式的目录、分支、首条 prompt 和顶层归属。
4. 暂停桌面服务超过 5 分钟再恢复，确认过期指令未执行；登录过期后分别重新登录，确认无需扫码即可恢复通信。
