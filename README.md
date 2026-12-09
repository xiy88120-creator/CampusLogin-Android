# 校园网快连 v2.0（Android 零后台轻量版）

由 Windows 端 `CampusLogin`（`login.ps1` v2.5）全面移植并针对安卓生态深度增强的轻量原生应用（Kotlin + Material 3）。

## 核心亮点

- **零后台常驻、零额外耗电**：不申请自启动、定位或后台常驻服务权限，仅在你主动触发时于前台瞬间完成认证。
- **四大随手秒连入口**：
  1. **打开 App 自动认证**（可随时在开关中关闭）：点开图标连上网即用，不用二次操作。
  2. **下拉状态栏快捷磁贴**：展开控制中心自动刷新真实联网状态，一点秒连。
  3. **2×1 桌面快捷小组件**：App 内一键固定到手机桌面，显示最新状态，点一下即刻认证。
  4. **长按图标快捷方式**：长按桌面 App 图标呼出「极速联网」，透明闪连不留任务栈。
- **物理 Wi-Fi 直连（穿透 5G 流量与 VPN）**：显式过滤 `NET_CAPABILITY_NOT_VPN`，绑定底层 `TRANSPORT_WIFI` 网卡并使用 `Proxy.NO_PROXY` 发包，同时开着流量或 Clash/Mihomo 也能精准直连校园网网关。
- **302 + HTML/JS/Meta 跳转全抓包**：纯 IP 探针零 DNS 阻塞 + Captive Portal 备选探针，同时兼容 HTTP 302、HTML Meta Refresh 与 JS 重定向页面。
- **自动学习缓存真实 MAC 与网关参数**：首次抓包成功即自动记录 `usermac`、`wlanacname`、`nasip`，即使后续遇到未返 302 的兜底场景也能带真实 MAC 直连。
- **防钓鱼白名单 & Keystore 加密**：默认仅信任校园网网段（`^(219\.148\.210\.33|219\.14[89]\.\d+\.\d+)$`），密码与多账号预设均采用 `AndroidKeyStore`（AES-256-GCM）硬件级加密保存。
- **网络全链路体检 & 故障一键处理**：一键诊断 5 步链路状态；假租约或未连 Wi-Fi 时一键唤起系统 Wi-Fi 面板；常见网关报错智能翻译为中文可执行建议；支持粘贴导入电脑端 `config.json`。

## 下载与打包

- **直接下载安装包**：前往本仓库 GitHub **Releases** 页面下载 `CampusLogin-debug.apk` 直接安装（每次更新支持直接覆盖安装，保留已存账号与设置）。
- **本地/云端自行编译**：配置 JDK 17 + Android SDK 35 + Gradle 8.11.1 后运行 `gradle assembleDebug`，或直接推送触发 `.github/workflows/build-apk.yml`。
