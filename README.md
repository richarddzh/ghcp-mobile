# Copilot Mobile Relay

[中文安装与配置指南](https://richarddzh.github.io/ghcp-mobile/) · [下载最新版 APK](https://github.com/richarddzh/ghcp-mobile/releases/latest/download/relay.apk) · [中文实现报告](docs/report.html) · [设计文档](docs/design.md)

用 Android 浏览 GitHub Copilot App 中的 Session 和 Chat，选择已有 Session 发送指令，或选择已配置的 Project 新建 Session 并发送首条指令。手机和电脑分别通过 HTTPS 访问同一个私有 Azure Blob container。电脑可以在 NAT 后，不需要公网 IP、端口转发或入站服务。

**每台电脑安装一次，手机扫码一次。** Windows 用户级 extension 自动接入本机服务。至少一个普通本地 App Session 的 runtime 需要运行；只有一个时，它自己只读，其他可见 Session 均无需单独连接。手机显示操作回执，暂不提供对话历史、后续回答或远程审批。

## 1. 准备桌面 App 和 Storage

使用 Windows、Node.js 22+ 和已登录的 [GitHub Copilot App](https://github.com/github/app)。服务依赖随 App 提供的实验性 `@microsoft/copilot-sdk/extension`、`session.rpc.tools.execute` 和桌面 tools，纯 Copilot CLI 无法替代。

在 Azure 公有云选择专用 StorageV2 account，要求 HTTPS、禁用匿名 Blob 访问，允许手机和电脑访问 Blob endpoint。使用非 HNS account，不要给这个 container 开启不可变保留策略。每台电脑和手机组合使用独立的空 container。下例使用 Azure CLI 的 user delegation SAS；登录账户需要相应 Blob 数据权限和获取 delegation key 的权限，例如在 account 范围授予 Storage Blob Data Contributor。

在仓库根目录运行 PowerShell，替换 account 名称。不要分享二维码、SAS 或 `config.json`。

```powershell
npm ci --prefix desktop
az login
$account = 'yourstorageaccount'
$container = 'copilot-mobile'
az storage container create --name $container --account-name $account --auth-mode login --public-access off
if ($LASTEXITCODE) { throw 'Container creation failed' }
$expiry = [DateTime]::UtcNow.AddHours(24).ToString('yyyy-MM-ddTHH:mmZ')
function New-RelaySas($permissions) {
    $token = az storage container generate-sas --account-name $account --name $container --permissions $permissions --expiry $expiry --https-only --auth-mode login --as-user -o tsv
    if ($LASTEXITCODE -or !$token) { throw 'SAS generation failed' }
    "https://$account.blob.core.windows.net/$container`?$token"
}
try {
    $env:RELAY_DESKTOP = New-RelaySas rcwd
    $env:RELAY_PHONE = New-RelaySas rc
    node .\desktop\install.mjs setup
    if ($LASTEXITCODE) { throw 'Installation failed' }
} finally {
    Remove-Item Env:RELAY_DESKTOP, Env:RELAY_PHONE -ErrorAction SilentlyContinue
}
```

安装器写入 `%USERPROFILE%\.copilot\mobile-relay\config.json` 和 `%USERPROFILE%\.copilot\extensions\mobile-relay`。限制其他用户读取。首次安装后重启 App，打开普通本地 Session。运行以下命令，保持窗口开启。以后只需启动这一个服务。

```powershell
node .\desktop\install.mjs start
```

看到 `Connected runtimes` 后，在另一个终端的仓库根目录执行 `node .\desktop\install.mjs qr`。手机点击「配对电脑 → 扫描电脑二维码」。成功获取列表后，Android Keystore 保护的配置会自动保存。关闭二维码窗口，之后打开客户端即可刷新。

## 2. 构建和配对 Android

通常直接从 [Releases](https://github.com/richarddzh/ghcp-mobile/releases/latest) 下载 `relay.apk` 和 `relay.apk.sha256` 即可。发布版可覆盖升级；本地 debug 包签名不同，切换到发布版前需卸载并重新配对。

Android 8.0+。自行构建时，Windows 上安装 JDK 17 和 Android SDK Platform 35、Build Tools 35.0.0、Platform Tools，设置 `JAVA_HOME` 和 `ANDROID_HOME`。构建脚本下载并校验 ZXing。在 PowerShell 中运行：

```powershell
.\android\build.ps1
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r .\android\build\relay.apk
```

`android\build\relay.apk` 为个人测试用 debug 签名包。只在受信任且有锁屏保护的设备上使用。

点击「刷新」从桌面获取列表。点击一行发送指令，或点击「新建 Session」选择 Project 并输入首条指令。收到回执后刷新列表查看新 Session。可先用「只回复 OK，不修改文件」检查收发，在桌面核对目标和实际回答。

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

- 每个请求包含随机 UUID、Unix 毫秒时间戳和 `op`。`list` 调用 `list_sessions_and_chats` 和 `list_repositories`；`send` 校验 `target` 后调用 `send_session_message`；`create` 校验 Project 后调用 `create_session`，使用 `interactive` kickoff。`prompt` 上限 8000 个 UTF-16 code units。手机不能指定任意 tool、工作目录或 shell 命令。发送给已有 Session 的指令继承其当前权限和模式，可能导致文件修改或其他操作。
- 安装器生成随机 256-bit key。双方使用 AES-GCM，格式为 12 字节 nonce、UTF-8 JSON 密文、16 字节 tag，AAD 为 `relay-v1:<blob path>`。Storage 仍可看到访问时间、大小和随机 ID。列表只传名称、标识、分组和 host 标记，操作回执可能包含路径等信息。手机 SAS 仅有读取和创建权限，电脑可读、创建、写、删除；两端均不需要 account key。持有完整配对信息的人可向 App 发送指令。
- 每次只接受一个请求。电脑约每 3 秒轮询一次，空闲时每天约 28,800 次读取，按 Azure 费率计费。手机每 1.5 秒检查一次，最多 30 次。请求在 5 分钟窗口内有效，需同步两端时钟。离线时 inbox 被占用，恢复后服务会清掉过期或无法认证的请求。首条请求可能超时后才被执行。关闭手机界面不会撤回请求。
- `replies/{id}` 同时作为去重记录。先写 `pending` 再调用 App，避免进程重启后重复提交同一 ID。若中途崩溃，可能没有执行，也可能执行后未回写；不会自动重发。看到超时、未确认或 `pending` 时先到桌面核对，再决定是否重新提交。App 接收消息不代表任务完成。建议为 `copilot-mobile/replies/` 配置超过 1 天自动删除的 Blob lifecycle rule，勿在有效窗口内删除去重记录。过期 SAS 返回 403；检查权限、网络和时钟。
- 示例授权有效期 24 小时。续期先按 Ctrl+C 停止服务，重新生成 SAS，将 `setup` 改为 `rotate`，重启服务并重新扫码。停用或设备遗失时按[安装指南](https://richarddzh.github.io/ghcp-mobile/#manage)撤销授权。

## 开发验证

`main` 上 `android/` 或 `.github/workflows/android-release.yml` 变更会触发 [Android release](https://github.com/richarddzh/ghcp-mobile/actions/workflows/android-release.yml)，也可在 Actions 中选择 `main` 手动运行。通过测试和 APK 签名校验后，发布 `v0.1.<run_number>` 及 SHA-256 校验文件。签名使用 Actions secrets `ANDROID_KEYSTORE_BASE64`（单个私钥的 PKCS12，Base64 编码）和 `ANDROID_STORE_PASSWORD`。缺失时构建失败，不会使用 debug 签名。保持同一签名和递增的版本号才能覆盖升级。Pages 从 `main` 的 `/docs` 发布。

JDK 17 的 `java`、`javac` 在 PATH 中时，运行 `node --test tests\relay.test.mjs`。测试用内存 Blob 和模拟 App 覆盖调用参数、并发去重、过期和篡改，使用真实 Java 与 Node 加解密互通。`android\build.ps1` 会校验 APK 签名。实际部署还需用自己的 Storage 和手机按上面的流程联调。App 更新后若返回格式或 tool 可用性改变，先检查 `desktop\relay.mjs` 的 `call`、`list` 和 `dispatch`。

参考：[App 公开仓库](https://github.com/github/app)、[Put Blob](https://learn.microsoft.com/rest/api/storageservices/put-blob)、[User delegation SAS](https://learn.microsoft.com/rest/api/storageservices/create-user-delegation-sas)。公开仓库提供安装和更新信息；本实现的桌面接口依据本机 App 附带的 SDK 声明及实际 tool 输出。
