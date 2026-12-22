# 发布流程

本项目使用本地 Git 管理版本，正式包使用 release keystore 签名。以下步骤在 PowerShell 中执行。

## 1. 准备签名材料（只需一次）

- keystore：`keystore/release.jks`（alias `audio-sync`）
- 密码：`keystore/release-signing.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）

两者都在 `.gitignore` 中，**必须离线备份**（建议放到独立加密介质）。丢失 keystore 或密码后，无法再发布与已安装版本同签名的升级包，只能让用户卸载重装。

## 2. 提版本号

编辑 `app/build.gradle.kts`：

```kotlin
defaultConfig {
    versionCode = 5      // 必须大于已发布版本，否则无法覆盖安装
    versionName = "1.0.1"
}
```

同时更新 `README.md` 顶部的版本信息、`CHANGELOG.md` 的用户向简短条目，并在 `docs/INTERNAL_CHANGELOG.md` 追加内部详细记录（验证命令/测试数/Lint/复核结论/APK 哈希/未验证项）。

## 3. 构建与验证

```powershell
$env:JAVA_HOME='D:/tools/jdk/jdk-17.0.21+9'
$env:ANDROID_HOME='D:/tools/androidsdk'
$env:ANDROID_SDK_ROOT='D:/tools/androidsdk'
Set-Location 'D:/ai工作区/音频同步'

.\gradlew.bat --no-daemon :app:assembleRelease :app:compileDebugUnitTestKotlin
powershell -NoProfile -ExecutionPolicy Bypass -File '.\scripts\run-tests.ps1' -NamesCsv 'ProtocolTest,DiscoveryTest,ClockSyncTest,PlaybackTimelineTest,JitterBufferTest,PlaybackSchedulerTest,ResamplerTest,AdaptiveDelayControllerTest,ReceiverStatsTest,SourceMonitorMathTest,EncoderPumpTest,PcmCodecTest,MultiReceiverLoopbackTest,ReceiverSessionTest,SourceSessionTest'
.\gradlew.bat --no-daemon :app:lintDebug
```

## 4. 校验并归档 APK

```powershell
& 'D:/tools/androidsdk/build-tools/34.0.0/apksigner.bat' verify --print-certs 'app/build/outputs/apk/release/app-release.apk'
& 'D:/tools/androidsdk/build-tools/34.0.0/aapt2.exe' dump badging 'app/build/outputs/apk/release/app-release.apk'
Copy-Item -LiteralPath 'app/build/outputs/apk/release/app-release.apk' -Destination 'dist/音频同步-v1.0.1.apk' -Force
Get-FileHash -Algorithm SHA256 -LiteralPath 'dist/音频同步-v1.0.1.apk'
```

把文件大小与 SHA256 记入 `CHANGELOG.md`。

备注：release 构建已启用 R8 代码裁剪与资源收缩（
`isMinifyEnabled = true`、`isShrinkResources = true`），并移除了未使用依赖。若后续引入反射或序列化框架，必须在 `app/proguard-rules.pro` 补充 keep 规则；每次发布前建议把 release 包安装到模拟器/真机做冒烟（冷启动、切换角色、接收端启停服务），确认压缩未破坏运行时。

## 5. 提交与打标签

```powershell
git add -A
git commit -m "release: v1.0.1"
git tag -a v1.0.1 -m "音频同步 v1.0.1"
git log --oneline --decorate -5
```

## 6. GitHub 发布

首次发布：

```powershell
git remote add origin <仓库地址>
git push -u origin main --tags
```

在 GitHub 仓库页面（Releases → Draft a new release）或使用 GitHub CLI 创建 Release，并把 APK 作为附件上传（`dist/` 不入库，用户从 Release 下载）：

```powershell
gh release create v1.0.1 "dist/音频同步-v1.0.1.apk#音频同步-v1.0.1.apk" --title "音频同步 v1.0.1" --notes "1.0.1 更新说明（从 CHANGELOG.md 摘录）"
```

- Release 说明使用用户向 `CHANGELOG.md` 的简短摘要（说清楚新增/修复即可）；内部详细记录留在 `docs/INTERNAL_CHANGELOG.md`，不作为 Release 说明。
- 同步更新 README 顶部版本徽章与下载说明；界面有变化时用真机或模拟器重新截取 `docs/images/source.png`、`docs/images/receiver.png`。
- 仓库 About 建议：描述「局域网 Wi‑Fi 音频同步 Android App（1 发送端 + 多接收端，Opus/ADPCM）」；Topics 可填 `android`、`kotlin`、`jetpack-compose`、`audio-sync`、`wifi`、`opus`、`udp`。
- 仓库已附带 GPL-3.0 `LICENSE`；如调整许可证需同步更新 `README.md` 中的许可说明，并确认是否将 `docs/INTERNAL_CHANGELOG.md` 保留在公开仓库中。

## 7. 真机验收（发布前必做）

- 覆盖安装：同签名升级路径（`adb install -r`）必须成功；换签名则需先卸载。
- 发送端 + 接收端实际出声与同步、接管与音量键、停止后媒体音量恢复。
- Android 13+ 通知权限、锁屏与后台运行、MediaProjection 授权流程。
- 多接收端真实 Wi-Fi 与 30 分钟稳定性。

## 8. 备注

- `dist/`、`.archive/`、`keystore/`、`build/` 均不入库；APK 通过文件或网盘分发。
- 暂未配置远程仓库；需要远程时执行 `git remote add origin <url>` 并 `git push -u origin main --tags`。
