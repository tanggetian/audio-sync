# 发布流程

正式包使用 release keystore 签名。以下命令在仓库根目录执行（Windows 使用 `.\gradlew.bat`，Linux/macOS 使用 `./gradlew`）。

## 1. 准备签名材料（只需一次）

- keystore：`keystore/release.jks`（alias：`audio-sync-l`）
- 签名配置：`keystore/release-signing.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）

两者均在 `.gitignore` 中，**必须离线备份**，严禁提交到仓库。丢失 keystore 或密码后无法再发布同签名升级包，只能让用户卸载重装。

## 2. 提版本号

编辑 `app/build.gradle.kts`：

```kotlin
defaultConfig {
    versionCode = 3      // 必须大于已发布版本，否则无法覆盖安装
    versionName = "0.1.2"
}
```

当前已发布版本为 0.1.1（`versionCode = 2`，协议 v2，修复 Android 5.1 旧机输出延迟补偿），已打标签 `v0.1.1`；0.1.0（`versionCode = 1`）为初版。下一个版本请更新版本号、构建、打标签并按需上传 APK；同时更新 `README.md` 版本信息与 `CHANGELOG.md` 的用户向简短条目（详细内部记录保留在本地 `.internal/`，不入库）；协议字段、握手或状态机有变化时同步更新 `docs/ARCHITECTURE.md`。

## 3. 构建与验证

```powershell
# 构建正式包 + 编译单测 + Lint
.\gradlew.bat --no-daemon :app:assembleRelease :app:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :app:testDebugUnitTest
.\gradlew.bat --no-daemon :app:lintDebug
```

> 若中文目录导致 Gradle 测试 worker 报 `ClassNotFoundException`，改用 `:app:compileDebugUnitTestKotlin` + `JUnitCore` 直接运行已编译测试类（见 `docs/DEVELOPMENT.md` 的“单元测试”一节）。

## 4. 校验并归档 APK

```powershell
# Build-Tools 路径按本机 SDK 位置替换（34.0.0 或 35.0.0 均可）
& "$env:ANDROID_HOME\build-tools\34.0.0\apksigner.bat" verify --verbose --print-certs "app\build\outputs\apk\release\app-release.apk"
# 若 aapt2/aapt 对中文路径报 Illegal byte sequence，可先复制到纯 ASCII 临时目录再检查
& "$env:ANDROID_HOME\build-tools\34.0.0\aapt.exe" dump badging "app\build\outputs\apk\release\app-release.apk"
Copy-Item -LiteralPath "app\build\outputs\apk\release\app-release.apk" -Destination "dist\audio-sync-L-v0.1.2.apk" -Force
Get-FileHash -Algorithm SHA256 -LiteralPath "dist\audio-sync-L-v0.1.2.apk"
```

把文件大小与 SHA256 记入 `CHANGELOG.md`（或 Release 说明）。

备注：release 构建启用 R8 代码裁剪与资源收缩（`isMinifyEnabled = true`、`isShrinkResources = true`）；当前无反射/序列化依赖。每次发布前建议安装 release 包到 Android 5.1 模拟器或真机做冒烟（冷启动、手动连接/自动发现、Opus/PCM/ADPCM、停止与通知）。

## 5. 提交与打标签

```powershell
# 只暂存需要发布/公开的文件，不要把本地未跟踪文档、dist/、keystore/、.internal/ 等带入
git add app/build.gradle.kts CHANGELOG.md README.md docs/ARCHITECTURE.md docs/DEVELOPMENT.md docs/RELEASE.md
git commit -m "release: v0.1.2"
git tag -a v0.1.2 -m "音频同步 L v0.1.2"
git log --oneline --decorate -5
```

## 6. GitHub 发布（配置远程仓库后）

推送主分支与标签：

```powershell
git push origin main --tags
```

在 GitHub 仓库页面（Releases → Draft a new release）创建 Release，并把 APK 作为附件上传（`dist/` 不入库，用户从 Release 下载）。也可以在配置 `gh` 后使用：

```powershell
gh release create v0.1.2 "dist\audio-sync-L-v0.1.2.apk#audio-sync-L-v0.1.2.apk" --title "音频同步 L v0.1.2" --notes "0.1.2 更新说明（从 CHANGELOG.md 摘录）"
```

- Release 说明使用用户向 `CHANGELOG.md` 的简短摘要；涉及协议/兼容性（需发送端为「音频同步」1.1.x，仅接收端）时在说明中明确提示。
- 同步更新 README 顶部版本徽章、APK 体积与下载说明；界面有变化时重新截图。
- 仓库 About 建议：描述「局域网 Wi‑Fi 音频同步轻量接收端（仅接收，适配 Android 5.1+，兼容音频同步 1.1.x）」；Topics 可填 `android`、`kotlin`、`audio-sync`、`android-5-1`、`opus`、`udp`、`multicast`、`receiver`。
- 仓库采用 GPL-3.0 `LICENSE`；如调整许可证需同步更新 `README.md` 中的许可说明。

## 7. 真机验收（发布前必做）

按 `docs/ARCHITECTURE.md`「真机验收清单」执行并记录结果：

- Android 5.1 真机安装与启动、界面适配；手动 IP / 自动发现连接「音频同步 1.1.x」发送端；
- 4 档音质（无损 PCM / 高 384k / 标准 256k / 省流 128k）听感与界面显示；Opus 不可用时的 ADPCM 兜底；
- 组播自动切换/回退单播与本应用跟随；多接收端同步、弱网延迟抬升与回落；
- 熄屏/锁屏/切后台持续播放（单播）、停止后通知与锁释放、断网重连、发送端重启恢复；
- Android 13/14 通知权限允许与拒绝路径。

## 8. 备注

- `dist/`、`keystore/`、`build/`、`.internal/` 均不入库；APK 通过 GitHub Releases 分发。
- 模拟器（Android 5.1 / 11 镜像）的音频输出时钟不稳定，不能替代真机听感与同步精度验证。
