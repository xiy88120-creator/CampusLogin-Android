# 校园网快连 v4.3.5（Android）

由 Windows 端 `CampusLogin` 移植并针对 Android 持续增强的原生应用，使用 Kotlin + Material 3，包名为 `com.campus.autologin`。

## 当前版本

- **简洁分层界面**：一级首页只保留连接状态主卡、「账号与认证策略」和「服务 · 工具 · 日志」入口；高级网关设置位于三级页。
- **状态化主按钮**：根据当前状态显示认证、检测网络、打开 Wi-Fi 面板或完善账号，避免同屏重复操作。
- **清晰实时指标**：三格统一尺寸，上下行网速分两行完整显示；网速每秒独立采样，首页完整网络检测每 15 秒一次。
- **可选在校守护**：开启后通过前台服务监听校园网连接状态并自动认证；离校时可一键关闭守护服务。
- **受信 Wi-Fi 名单**：高级页可查看当前 SSID 并一键加入名单；名单非空时只自动认证受信网络，手动认证不受限制。名称读取不依赖 IPv4，并提供多来源读取、系统定位状态检测和手动填写兜底。
- **多账号与策略学习**：本机加密保存多个账号，按 SSID 记录策略成功率和耗时，用于优化后续自动认证。
- **全账号加密备份**：备份密码至少 6 位并需二次确认；导出全部已保存账号、策略及网关配置，写入后重新读取并试解密校验；兼容恢复旧版单账号备份。
- **本地质量统计**：显示今日及累计认证次数、成功率、平均成功耗时、常用策略和已学习 Wi-Fi 数量。
- **通知降噪**：前台守护使用低重要性静默通知，自动认证成功不反复打扰，连续致命失败后才单独提醒。
- **日志脱敏**：复制日志时隐藏账号、IP、MAC 等敏感信息，并适配系统大字体。

## 多种快速入口

1. **打开 App 自动认证**：可在设置中关闭。
2. **状态栏快捷磁贴**：查看联网状态并快速触发认证。
3. **2×1 桌面小组件**：显示状态与网速，点击即可认证。
4. **长按图标快捷方式**：通过「极速联网」快速进入认证流程。

## 网络与安全能力

- **物理 Wi-Fi 直连**：过滤 VPN 虚拟网络，绑定 `TRANSPORT_WIFI` 网卡并使用 `Proxy.NO_PROXY` 发包，尽量避免移动数据或代理干扰校园网认证。
- **多种门户跳转识别**：兼容 HTTP 302、HTML Meta Refresh 与 JavaScript 重定向。
- **四种认证策略**：极速并发直连、会话预热仿真、物理网卡强绑、JSON 兼容穿透；自动模式可按历史表现选择并切换策略。
- **自动学习网关参数**：首次抓包成功后缓存真实 MAC、`wlanacname`、`nasip` 等参数。
- **本地凭据加密**：密码和多账号列表使用 `AndroidKeyStore` 与 AES-256-GCM 加密保存。
- **加密导出**：备份文件使用用户密码经 PBKDF2 派生密钥，再以 AES-256-GCM 加密；明文账号和密码不会直接写入备份文件。

## 权限与后台行为

- 网络与 Wi-Fi 状态权限用于检测连接、读取链路信息并执行认证。
- 精确定位权限仅用于按 Android 系统要求读取当前 Wi-Fi SSID；拒绝授权后，其他不需要 SSID 的功能仍可使用。
- 在校守护开启时会运行前台服务并显示常驻通知；关闭后停止守护。开机或覆盖更新后是否恢复守护取决于已保存的在校模式开关。
- 通知权限用于前台守护及异常提醒；电池优化白名单为可选设置，用于降低系统限制后台守护的概率。
- 策略学习、连接统计和凭据数据均保存在本机，应用不会主动上传这些数据。

## 下载与安装

- 前往本仓库 **Releases** 页面下载对应版本的 `CampusLogin-release.apk`（正式签名包）或 `CampusLogin-debug.apk`（未配置签名 Secrets 时的回退包）。
- 同签名版本可直接覆盖安装并保留账号与设置；首次从 Debug 测试包切换为正式 Release 包时，请先在 App 内导出加密备份，卸载旧版后再安装 Release 版并恢复备份。

## 本地或云端编译

环境要求：JDK 17、Android SDK 35、Gradle 8.11.1。

```powershell
# Debug 测试包
gradle assembleDebug

# 正式 Release 签名包（需预先设置 RELEASE_KEYSTORE_PATH / RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD）
gradle assembleRelease
```

推送到 `main` 分支会触发 `.github/workflows/build-apk.yml`，自动读取 `versionName` 并发布 GitHub Release。在仓库 `Settings -> Secrets and variables -> Actions` 中配置以下 4 个 Secrets 后，云端构建将自动产出正式签名 Release APK：
- `RELEASE_KEYSTORE_BASE64`
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`
