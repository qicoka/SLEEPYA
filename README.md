# SLEEPYA

<div align="center">

一个专注于白噪音与相声播放的 Android 应用，帮助你放松、专注和入眠。

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.x-blue.svg)](https://kotlinlang.org/)
[![Android](https://img.shields.io/badge/Android-8.0%2B-green.svg)](https://www.android.com/)
[![Version](https://img.shields.io/badge/version-2.5.7-brightgreen.svg)](https://github.com/qicoka/SLEEPYA/releases)

[下载](#下载) • [功能特性](#功能特性) • [郭德纲相声源配置](#郭德纲相声源配置) • [构建](#构建) • [许可证](#许可证)

</div>

## 简介

SLEEPYA 使用 Jetpack Compose 与 Material Design 3 构建，提供自然白噪音、本地音频、冥想助眠、B 站电台与郭德纲相声等功能。应用不内置任何个人音频仓库地址或令牌，郭德纲相声需要按下方流程自行配置自己的音频源。

## 功能特性

- **内置白噪音**：雨声、篝火、雷声、鸟鸣、风车、打字机等多种声音，支持自由混音、独立音量与无缝循环
- **郭德纲相声**：首页顶部卡片一键播放/停止、随机下一曲（按「1 次本地完整集 + 3 次云端新集」循环）；首次播放时若无倒计时则自动开始 20 分钟倒计时，已有倒计时则继续沿用；播放过的集数自动缓存到本地并优先离线播放，退出或重启后从上次播放位置续播
- **本地音频**：播放手机中的音频文件，支持顺序/随机/单曲循环与进度保存
- **冥想与呼吸**：冥想音频离线下载、呼吸引导练习
- **B 站电台**：搜索并播放 Bilibili 直播电台，可收藏常用房间
- **界面与主题**：浅色/深色、动态取色、自定义主题与背景，声音卡片带 WebP 动画
- **实用工具**：倒计时（自动倒计时支持 20/30/45/60 分钟与 2 小时）、3 组预设、收藏、最近播放、番茄钟
- **自动更新**：通过 GitHub Releases 检查新版本

## 郭德纲相声源配置

APK 默认不预填任何私人仓库地址或令牌。请按下面步骤准备你自己的 MP3 目录并在 App 内绑定。

### 1. 创建 GitHub 私有仓库

1. 登录 GitHub，点击右上角 `+` → `New repository`。
2. 仓库名自定义（例如 `my-gdg-audio`），**务必勾选 Private**，不要添加 README、LICENSE 或 `.gitignore`（避免后续冲突）。
3. 点击 `Create repository`。

### 2. 准备 MP3 与目录清单

在仓库根目录建立 `mp3/` 文件夹，放入编号 MP3 文件，并附带一个 `catalog.json`：

```text
mp3/
├── catalog.json
├── 001.mp3
├── 002.mp3
└── ...
```

`catalog.json` 示例（编号文件名需与 `file` 字段一致）：

```json
{
  "version": "3.0",
  "count": 3,
  "episodes": [
    { "index": 1, "title": "第一段标题", "artist": "郭德纲 于谦", "file": "001.mp3" },
    { "index": 2, "title": "第二段标题", "artist": "郭德纲 于谦", "file": "002.mp3" },
    { "index": 3, "title": "第三段标题", "artist": "郭德纲 于谦", "file": "003.mp3" }
  ]
}
```

建议：MP3 使用 48~64 kbps 单声道以控制体积，原标题写入 ID3 `TIT2` 标签；裁剪掉开头/结尾的掌声、广告与静音，并复检抹去唱曲段落或删除含唱曲/持续伴奏的集数。曲目内容变化后同步升级 `catalog.json` 的 `version` 与 App 内的音频库版本标记 `GdgStorage.LIBRARY_VERSION`（使旧本地 MP3 自动失效，避免继续播放旧版音频）。GitHub 单文件上限 100 MiB，仓库总大小建议控制在 1 GB 以内。

### 3. 上传音乐到私有仓库

网页上传：进入仓库 → `Add file` → `Upload files` → 拖入 `mp3/` 目录（`catalog.json` 与全部 MP3）→ `Commit changes`。

命令行上传（需本地已配置 GitHub 凭据）：

```bash
git clone https://github.com/<你的用户名>/<仓库名>.git
cd <仓库名>
mkdir -p mp3
# 将整理好的 catalog.json 与 001.mp3、002.mp3 ... 复制到 mp3/
git add mp3
git commit -m "Add episodes"
git push
```

### 4. 生成访问令牌（Fine-grained PAT）

私有仓库的 `raw.githubusercontent.com` 文件不允许匿名访问，因此需要一个只读令牌：

1. GitHub → 右上角头像 → `Settings` → `Developer settings` → `Personal access tokens` → `Fine-grained tokens` → `Generate new token`。
2. 填写 Token name，设置有效期；`Repository access` 选择 `Only select repositories`，只勾选第 1 步创建的音频仓库。
3. `Permissions` → `Repository permissions` → `Contents` 选择 **Read-only**（只读，不要授予写入或其他权限）。
4. 点击 `Generate token`，**立即复制并妥善保存**，令牌只显示一次。
5. 不要把令牌写进仓库文件、README、源码、截图或公开对话中。

### 5. 在 App 中绑定

1. 打开 SLEEPYA → `设置` → `其他` → `郭德纲相声`。
2. **MP3 文件基础地址**填写：
   ```text
   https://raw.githubusercontent.com/<你的用户名>/<仓库名>/main/mp3/
   ```
   注意末尾保留 `/`；如果默认分支不是 `main`，把 `main` 换成你的分支名。
3. **GitHub 访问令牌**填写第 4 步生成的 PAT。
4. 点击 `测试连接`，出现「连接成功，目录共 N 集」后点 `保存设置`。
5. 令牌仅以加密形式保存在手机本机（`EncryptedSharedPreferences`），不会上传到任何服务器，也不会打包进 APK。

### 6. 首页使用与本地缓存

首页顶部「郭德纲相声」卡片点击开始/停止播放（播放时头像动效与均衡器提示），右侧「下一曲」按「1 次本地完整集 + 3 次云端新集」循环：每 4 次点击中第 1 次在 `Music/SLEEPYA` 下已下载完整的 MP3 中随机，第 2~4 次优先从尚未下载完整的云端集随机并边下边播（本地无完整集时第 1 次也走云端）；相声与白噪音互斥，不会混音。

相声采用多线程分块下载 + 边下边播：首个 HTTP Range 请求直接下载播放起点附近的 32 KiB 音频并同时获取文件总长（无需先等 HEAD 或整块下载），其余按 32 KiB 切块、最多 8 个连接并发下载到手机公共目录 `Music/SLEEPYA/.parts/`，优先下载播放起点附近的块以便尽快出声；整集下载完成后自动成为可直接播放的 `Music/SLEEPYA/NNN.mp3`，中途停止会保留已完成块下次续传，以后再播放同一集优先读本地完整 MP3。Android 11 及以上首次播放前需在「设置 → 郭德纲相声」中开启「所有文件访问权限」，Android 9 及以下需允许存储写入权限；切换音频源地址后会自动清理旧地址缓存。倒计时一旦开始就独立运行，不受暂停、停止或切换声音影响，只在倒计时结束或用户手动取消时停止；点击「郭德纲相声」时若已有倒计时则继续沿用，没有才自动开始 20 分钟。每集播放位置都会定期保存，停止、倒计时到点或重新启动 App 后再点「郭德纲相声」会从上次未播完的位置继续，整集播完则自动清除断点。`设置 → 郭德纲相声 → 恢复默认` 可清空已填地址和令牌。

也可以不用 GitHub：把 `mp3/` 放到任意可直接访问的 HTTPS 目录（自建 NAS、CDN 等），基础地址填该目录 URL，令牌留空即可。正式包禁止明文 HTTP，仅 debug 构建允许本机 HTTP 调试。

### 常见问题

- **测试返回 401 / 404**：令牌无效、PAT 未授予该仓库 `Contents: Read-only`，或仓库里还没推送 `mp3/catalog.json`。
- **连接超时**：检查手机网络是否能访问 `raw.githubusercontent.com`；私有仓库不能用浏览器直接播放，也不能匿名访问 raw 文件。
- **播放前等待较久**：首次播放需从网络拉取音频首段，此时按钮上会显示加载圈圈，真正出声后切换为播放动效；播放过一次并缓存完成后，再次播放同一集即时开始。

## 下载

最新 APK 在 [GitHub Releases](https://github.com/qicoka/SLEEPYA/releases) 发布。

版本约定：每次发布 APK 版本号递增 `0.01`（例如 `2.4.5` → `2.4.6`），同时 `versionCode` 加 1。

## 构建

- **Android Studio**：Ladybug | 2024.2.1 或更高版本
- **JDK**：17
- **Gradle**：9.9.4
- **Android SDK**：`compileSdk 37.1`、`minSdk 26`（Android 8.0）、`targetSdk 34`（Android 14）

```bash
git clone https://github.com/qicoka/SLEEPYA.git
cd SLEEPYA
./gradlew assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。签名正式包需在 `gradle.properties.local` 或 `-P` 参数中提供 keystore 信息，不要把签名凭据提交到仓库。

## 使用说明

- 点击首页声音卡片开始/停止播放，播放时点击卡片右下角音量图标可单独调节音量
- 右下角倒计时按钮可设置定时停止；底部可切换 3 组预设，每组最多保存 10 个声音
- 长按声音卡片可添加到预设、收藏、置顶或调整单声音量
- 设置页可调整主题颜色、背景、语言、通知与郭德纲相声源

## 声音来源与版权

- 内置白噪音与网络声音来自开源音频资源库，遵循各自原始许可（含 Pixabay Content License、CC0 等）
- 郭德纲相声音频不由本仓库提供，由用户自行准备并存放于个人私有仓库；相关录音版权归德云社及原权利人所有，仅限个人合法范围内使用，不得公开分享或商业传播
- MIT 许可证仅覆盖本项目的源代码，不覆盖上述第三方音频内容

## 隐私说明

应用不会收集个人身份信息。用户自行填写的 GitHub 访问令牌仅加密保存在本机，不随 APK 分发，也不会上传。提交到 GitHub 或发布 APK 前请检查代码中不含令牌、Cookie、私钥等隐私信息。

## 许可证

本项目采用 [MIT License](LICENSE) 许可证，详见 [LICENSE](LICENSE)。
