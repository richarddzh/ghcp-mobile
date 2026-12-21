# Copilot Mobile Relay

[中文安装与配置指南](https://richarddzh.github.io/ghcp-mobile/) · [下载最新版 APK](https://github.com/richarddzh/ghcp-mobile/releases/latest) · [功能与 UI 需求](https://richarddzh.github.io/ghcp-mobile/requirements.html) · [中文实现报告](docs/report.html) · [设计文档](docs/design.md)

用 Android 浏览 GitHub Copilot App 中的 Session 和 Chat，选择已有 Session 发送指令，或选择已配置的 Project 新建 Session 并发送首条指令。手机和电脑分别通过 HTTPS 访问同一个私有 Azure Blob container。电脑可以在 NAT 后，不需要公网 IP、端口转发或入站服务。

**每台电脑安装一次，手机扫码一次。** Windows 用户级 extension 自动接入服务。只打开一个本地 Session 也能在手机上查看并继续发指令。正在运行的 Autopilot 会在处理任务时接收补充指令，沿用原有模式和权限，无需打开第二条对话。

已有 Azure 登录配对的用户：停止旧服务，在仓库根目录运行 `git pull --ff-only` 和 `node .\desktop\install.mjs update`，重启 Copilot App，再执行 `node .\desktop\install.mjs start`。覆盖安装新版 APK，无需重新扫码。

## 1. 准备桌面 App 和 Storage

使用 Windows、Node.js 22+ 和已登录的 [GitHub Copilot App](https://github.com/github/app)。服务依赖随 App 提供的实验性 `@microsoft/copilot-sdk/extension`、`session.rpc.tools.execute` 和桌面 tools，纯 Copilot CLI 无法替代。

安装 Azure CLI，准备双方网络可达的 Azure 公有云 StorageV2 account。电脑账号需能读取资源、创建私有 container、读写和删除 Blob。可在 account 范围授予 Reader 和 Storage Blob Data Contributor。手机可以登录同一账号。两端分别使用 Microsoft Entra ID，不使用 SAS 或 account key。

在仓库根目录运行 PowerShell，粘贴 Azure Portal → Storage account → Properties → Resource ID。

```powershell
.\setup.ps1
```

脚本会按需启动 Azure 登录，在目标租户自动查找并复用 `Copilot Mobile Relay - <Storage Account 名>` 对应的单租户 Android 应用注册。找不到同名注册时，按 Enter 确认创建，或粘贴已有 Client ID。使用自定义名称或没有目录查询权限时，可运行 `.\setup.ps1 -ClientId <GUID>` 跳过查找。

每台电脑单独创建私有 container 和配对密钥。脚本安装用户级 extension，启动服务并显示二维码。重启 Copilot App，打开普通本地 Session。看到 `Connected runtimes` 后，手机进入设置，扫码、核对信息并在浏览器登录 Azure。不要分享二维码或 `config.json`。

从 v0.1.2 升级先停止旧服务，运行 `.\setup.ps1 -Rotate` 并重新扫码。之后日常启动只需：

```powershell
node .\desktop\install.mjs start
```

如需再次显示二维码，在另一个终端的仓库根目录执行 `node .\desktop\install.mjs qr`。首次 Azure 登录成功后手机用 Android Keystore 加密保存配置和 refresh token，再获取 Session 列表。若已显示「已配对」但列表超时，确认电脑显示 `Connected runtimes` 后点击「刷新」，无需重新扫码。

## 2. 构建和配对 Android

从 [Releases](https://github.com/richarddzh/ghcp-mobile/releases/latest) 下载同一版本的 APK 和 `.apk.sha256`，例如 `ghcp-mobile-relay-v0.1.11.apk` 和 `ghcp-mobile-relay-v0.1.11.apk.sha256`。发布版可覆盖升级；本地 debug 包签名不同，切换到发布版前需卸载并重新配对。

Android 8.0+。自行构建时，Windows 上安装 JDK 17 和 Android SDK Platform 35、Build Tools 35.0.0、Platform Tools，设置 `JAVA_HOME` 和 `ANDROID_HOME`。构建脚本下载并校验 ZXing。在 PowerShell 中运行：

```powershell
.\android\build.ps1
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r .\android\build\ghcp-mobile-relay.apk
```

`android\build\ghcp-mobile-relay.apk` 为个人测试用 debug 签名包。只在受信任且有锁屏保护的设备上使用。

点 Project 的加号，选择模式、模型、推理级别和分支，再点「下一步」输入首条指令。Git 仓库默认复用当前 checkout，切换 branch 会影响共用目录的 Session。需要隔离时开启「新建 worktree」。发送首条指令后才创建 Session。

选择电脑和 Project，展开父子 Session，点击名称查看最近最多 12 条消息，滚到顶部加载更早内容。点输入框旁的滑杆修改对话参数。点电脑状态圆点可检测响应。重新打开优先使用本地加密缓存，点刷新图标获取新回答。可预览回复链接中的文本、图片和静态网页。仅支持本机保存的对话历史，审批仍在桌面进行。

## 3. 协议和运行边界

```mermaid
sequenceDiagram
    participant M as Android
    participant B as Azure Blob
    participant D as Windows relay
    participant A as Copilot App
    M->>B: PUT inbox (If-None-Match: *)
    D->>B: GET inbox
    D->>B: PUT replies/{id} pending (If-None-Match: *)
    D->>A: 调用固定的 Session tool
    A-->>D: 操作回执
    D->>B: PUT replies/{id} (If-Match)
    D->>B: DELETE inbox (If-Match)
    M->>B: GET replies/{id}
    B-->>M: 加密回执
```

- 每个请求包含随机 UUID、Unix 毫秒时间戳和 `op`。`list` 调用 `list_sessions_and_chats` 和 `list_repositories`；`send` 校验 `target` 后优先由目标 extension 调用 `session.send()`，没有直连入口时才由其他 Session 调用 `send_session_message`；`create` 校验 Project 后调用 `create_session`，默认使用 `interactive` kickoff。`prompt` 上限 8000 个 UTF-16 code units。手机不能指定任意 tool、工作目录或 shell 命令。发送给已有 Session 的指令继承其当前权限和模式，可能导致文件修改或其他操作。
- 安装器生成随机 256-bit key。双方使用 AES-GCM，格式为 12 字节 nonce、UTF-8 JSON 密文、16 字节 tag，AAD 为 `relay-v1:<blob path>`。Storage 仍可看到访问时间、大小和随机 ID。二维码不含 Azure token。能访问 container 且持有配对 key 的人可向 App 发送指令。
- 每次只接受一个请求。电脑约每 3 秒轮询一次，空闲时每天约 28,800 次读取，按 Azure 费率计费。手机每 1.5 秒检查一次，最多 30 次。请求在 5 分钟窗口内有效，需同步两端时钟。离线时 inbox 被占用，恢复后服务会清掉过期或无法认证的请求。首条请求可能超时后才被执行。关闭手机界面不会撤回请求。
- `replies/{id}` 同时作为去重记录。先写 `pending` 再调用 App，避免进程重启后重复提交同一 ID。若中途崩溃，可能没有执行，也可能执行后未回写；不会自动重发。看到超时、未确认或 `pending` 时先到桌面核对，再决定是否重新提交。建议为实际 container 的 `replies/` 配置超过 1 天自动删除的 Blob lifecycle rule。
- 登录失效时电脑执行 `az login`，手机点击「设置 → 电脑名 → 重新登录 Azure」。停用或设备遗失时按[安装指南](https://richarddzh.github.io/ghcp-mobile/#manage)撤销授权。

## 开发验证

`main` 上 `android/` 或 `.github/workflows/android-release.yml` 变更会触发 [Android release](https://github.com/richarddzh/ghcp-mobile/actions/workflows/android-release.yml)，也可在 Actions 中选择 `main` 手动运行。通过测试和 APK 签名校验后，发布 `v0.1.<run_number>` 及 SHA-256 校验文件。签名使用 Actions secrets `ANDROID_KEYSTORE_BASE64`（单个私钥的 PKCS12，Base64 编码）和 `ANDROID_STORE_PASSWORD`。缺失时构建失败，不会使用 debug 签名。保持同一签名和递增的版本号才能覆盖升级。Pages 从 `main` 的 `/docs` 发布。

JDK 17 的 `java`、`javac` 在 PATH 中时，运行 `node --test tests\relay.test.mjs`。测试用内存 Blob 和模拟 App 覆盖调用参数、并发去重、过期和篡改，使用真实 Java 与 Node 加解密互通。`android\build.ps1` 会校验 APK 签名。实际部署还需用自己的 Storage 和手机按上面的流程联调。App 更新后若返回格式或 tool 可用性改变，先检查 `desktop\relay.mjs` 的 `call`、`list` 和 `dispatch`。

参考：[App 公开仓库](https://github.com/github/app)、[Put Blob](https://learn.microsoft.com/rest/api/storageservices/put-blob)、[Microsoft Entra ID 访问 Blob](https://learn.microsoft.com/azure/storage/blobs/authorize-access-azure-active-directory)。
