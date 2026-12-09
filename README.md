# 校园网快连（Android 轻量手动版）

由 Windows 端 `CampusLogin`（`login.ps1` v2.5）完整移植而来的轻量原生安卓应用（Kotlin + Material 3，无第三方网络/加密框架冗余依赖）。

## 功能特点

- **零后台常驻、零耗电**：不申请自启动、定位或前台服务权限，仅在你点击 App 按钮或**下拉快捷磁贴**时运行。
- **下拉控制中心快捷磁贴**：支持 Android 13+ 一键添加「校园网联网」快捷开关（Android 8–12 可在控制中心手动编辑添加），连上校园网 Wi-Fi 后下拉一点即可秒连。
- **物理 Wi-Fi 直连（穿透流量与 VPN）**：通过 `ConnectivityManager` 绑定底层 `TRANSPORT_WIFI` 的 `Network` 对象，并使用 `Proxy.NO_PROXY` 发包，即使手机同时开着 4G/5G 流量或代理/VPN 也能精准命中校园网网关。
- **纯 IP 探针与防钓鱼白名单**：全程纯 IP 探测零 DNS 阻塞；拿到 302 跳转后先校验网关白名单（默认 `^(219\.148\.210\.33|219\.14[89]\.\d+\.\d+)$`），防止向陌生钓鱼热点发送密码。
- **硬件级凭据加密**：密码通过 `AndroidKeyStore`（AES-256-GCM）加密后保存在本地，不随云备份外泄。
- **系统联网状态刷新**：认证成功后主动调用 `reportNetworkConnectivity` 与连通性探针，快速消除状态栏“无互联网连接 / 需要登录”提示。

## 如何打包成 APK

当前目录仅包含完整项目源码（未在本地下载 Android SDK）。你可以通过以下任一方式生成可安装的 `.apk`：

### 方式一：GitHub Actions 云端打包（免装本机环境）
1. 在 GitHub 新建一个私有仓库，将本项目全部文件推送到 `main` 分支。
2. 打开仓库的 **Actions → Build Android APK**（已内置 `.github/workflows/build-apk.yml`）。
3. 等待约 1–2 分钟构建完成，在产物列表下载 `campus-login-debug-apk` 解压安装即可。

### 方式二：Android Studio 本地打包
1. 用 Android Studio 打开本项目目录，等待 Gradle 自动同步（Gradle 8.11.1 / JDK 17 / compileSdk 35）。
2. 菜单栏选择 **Build → Build App Bundle(s) / APK(s) → Build APK(s)**。
3. 生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

### 方式三：使用已安装的 Android CLI / Gradle 本地构建
安装好 JDK 17 与 Android SDK（`platforms;android-35` 与 `build-tools;35.0.0`）后，在项目根目录执行：
```bash
gradle assembleDebug
```

## 工程结构

```text
campus-login-android/
├── .github/workflows/build-apk.yml          # GitHub Actions 云端自动构建 APK
├── gradle/libs.versions.toml                # 依赖版本目录
├── app/src/main/
│   ├── AndroidManifest.xml                  # 仅申请 INTERNET / ACCESS_NETWORK_STATE
│   ├── java/com/campus/autologin/
│   │   ├── core/
│   │   │   ├── WifiNetworkResolver.kt       # Wi-Fi Network 定位与系统连通性刷新
│   │   │   └── CampusLoginEngine.kt         # 纯 IP 探针、白名单校验与 /web/connect 认证
│   │   ├── data/
│   │   │   ├── AppConfig.kt                 # 配置模型与默认网关参数
│   │   │   ├── SecureCredentialStore.kt     # AndroidKeyStore AES-256-GCM 凭据加密
│   │   │   └── LogStore.kt                  # 主界面与磁贴共享的轻量日志缓存
│   │   ├── tile/
│   │   │   └── CampusLoginTileService.kt    # 下拉快捷开关 TileService
│   │   └── ui/
│   │       └── MainActivity.kt              # 极简 Material 3 主界面
│   └── res/                                 # 布局、深浅色主题、图标与明文网络安全策略
```
