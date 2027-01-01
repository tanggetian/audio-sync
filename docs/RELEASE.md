# 发布流程

正式包使用 release keystore 签名。以下命令在仓库根目录执行（Windows 使用 `.\gradlew.bat`，Linux/macOS 使用 `./gradlew`）。

## 1. 准备签名材料（只需一次）

两个 App 各自一套签名（包名不同，互不覆盖）：

| 应用 | keystore | 签名配置 | alias |
|---|---|---|---|
| 主端 | `keystore/release.jks` | `keystore/release-signing.properties` | `audio-sync` |
| 轻量端 | `keystore/lite-release.jks` | `keystore/lite-release-signing.properties` | `audio-sync-l` |

签名配置内容为 `storeFile` / `storePassword` / `keyAlias` / `keyPassword`。这些文件均在 `.gitignore` 中，**必须离线备份**，严禁提交到仓库。丢失 keystore 或密码后无法再发布同签名升级包，只能让用户卸载重装。

## 2. 提版本号

编辑 `app/build.gradle.kts`：

```kotlin
defaultConfig {
    versionCode = 7      // 必须大于已发布版本，否则无法覆盖安装
    versionName = "1.2.1"
}
```

当前已发布版本：主端 1.2.0（`versionCode = 6`，协议 v2，与 1.0 协议不兼容），标签 `v1.2.0`；轻量端 1.2.0（`versionCode = 4`），标签 `lite/v1.2.0`。两个 App 各自一条版本线，按需分别提版本。更新版本号的同时更新 `README.md`（或 `app-lite/README.md`）中的版本信息与 `CHANGELOG.md` 的用户向简短条目（内部详细记录保留在本地，不入库）；协议字段、握手或状态机有变化时同步更新 `docs/ARCHITECTURE.md`，并检查 `core/` 中的共享实现是否已同步。同时更新 `README.md` 中的版本信息与 `CHANGELOG.md` 的用户向简短条目（内部详细记录保留在本地，不入库）；协议字段、握手或状态机有变化时同步更新 `docs/ARCHITECTURE.md`。

## 3. 构建与验证

```powershell
# 构建正式包 + 编译单测 + Lint（两个 App）
.\gradlew.bat --no-daemon :app:assembleRelease :app:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :app-lite:assembleRelease :app-lite:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :core:testDebugUnitTest :app:testDebugUnitTest :app-lite:testDebugUnitTest
.\gradlew.bat --no-daemon :app:lintDebug :app-lite:lintDebug
```

## 4. 校验并归档 APK

```powershell
# Build-Tools 路径按本机 ANDROID_HOME 替换（34.0.0 或已安装的 35.0.0 均可）
& "$env:ANDROID_HOME\build-tools\34.0.0\apksigner.bat" verify --verbose --print-certs "app\build\outputs\apk\release\app-release.apk"
& "$env:ANDROID_HOME\build-tools\34.0.0\aapt2.exe" dump badging "app\build\outputs\apk\release\app-release.apk"
Copy-Item -LiteralPath "app\build\outputs\apk\release\app-release.apk" -Destination "dist\audio-sync-v1.2.1.apk" -Force
Get-FileHash -Algorithm SHA256 -LiteralPath "dist\audio-sync-v1.2.1.apk"

# 轻量接收端
& "$env:ANDROID_HOME\build-tools\34.0.0\apksigner.bat" verify --verbose --print-certs "app-lite\build\outputs\apk\release\app-lite-release.apk"
& "$env:ANDROID_HOME\build-tools\34.0.0\aapt2.exe" dump badging "app-lite\build\outputs\apk\release\app-lite-release.apk"
Copy-Item -LiteralPath "app-lite\build\outputs\apk\release\app-lite-release.apk" -Destination "dist\audio-sync-L-v1.2.1.apk" -Force
Get-FileHash -Algorithm SHA256 -LiteralPath "dist\audio-sync-L-v1.2.1.apk"
```

把文件大小与 SHA256 记入 `CHANGELOG.md`（或 Release 说明）。

备注：release 构建启用 R8 代码裁剪与资源收缩（`isMinifyEnabled = true`、`isShrinkResources = true`），并移除了未使用依赖。若后续引入反射或序列化框架，必须在 `app/proguard-rules.pro` 补充 keep 规则；每次发布前建议安装 release 包做冒烟（冷启动、切换角色、接收端启停服务）。

## 5. 提交与打标签

标签约定：主端 `vX.Y.Z`，轻量端 `lite/vX.Y.Z`（并入本仓库前的历史标签为 `lite/v0.1.0`、`lite/v0.1.1`）。

```powershell
# 只暂存需要发布/公开的文件，不要把本地未跟踪文档、dist/ 等带入
git add app/build.gradle.kts CHANGELOG.md README.md docs/ARCHITECTURE.md docs/DEVELOPMENT.md docs/RELEASE.md
git commit -m "release: v1.2.1"
git tag -a v1.2.1 -m "音频同步 v1.2.1"

# 轻量端单独发版时
git add app-lite/build.gradle.kts app-lite/README.md CHANGELOG.md
git commit -m "release(lite): v1.2.1"
git tag -a lite/v1.2.1 -m "音频同步 L v1.2.1"
git log --oneline --decorate -5
```

## 6. GitHub 发布

推送主分支与标签（已配置 `origin` 时）：

```powershell
git push origin main --tags
```

在 GitHub 仓库页面（Releases → Draft a new release）创建 Release，并把 APK 作为附件上传（`dist/` 不入库，用户从 Release 下载）。轻量端建议单独发一个 Release（标签 `lite/vX.Y.Z`），避免用户误下主端包。也可以使用 GitHub CLI：

```powershell
gh release create v1.2.1 "dist\audio-sync-v1.2.1.apk#audio-sync-v1.2.1.apk" --title "音频同步 v1.2.1" --notes "1.2.1 更新说明（从 CHANGELOG.md 摘录）"
gh release create lite/v1.2.1 "dist\audio-sync-L-v1.2.1.apk#audio-sync-L-v1.2.1.apk" --title "音频同步 L v1.2.1" --notes "轻量接收端更新说明（从 CHANGELOG.md 摘录）"
```

- Release 说明使用用户向 `CHANGELOG.md` 的简短摘要（说清楚新增/修复即可）；涉及协议变更或兼容性要求（如 1.1 不兼容 1.0、需全部设备升级、无损带宽与组播条件）时在 Release 说明中明确提示。
- 同步更新 README 顶部版本徽章、APK 体积与下载说明；界面有变化时重新截取英文界面（`docs/images/source.png`、`docs/images/receiver.png`）与中文界面（`docs/images/source.zh-CN.png`、`docs/images/receiver.zh-CN.png`）。
- 仓库 About 建议：描述「局域网 Wi‑Fi 音频同步 Android App（1 发送端 + 多接收端，4 档音质，单播/组播）」；Topics 可填 `android`、`kotlin`、`jetpack-compose`、`audio-sync`、`wifi`、`opus`、`udp`、`multicast`。
- 仓库采用 GPLNC-1.0 `LICENSE`（GPL-3.0-only 附加「拒用 Claude 条款」，另有中文译本 `LICENSE.zh-CN`）；如调整许可证需同步更新 `README.md` 中的许可说明。

## 7. 真机验收（发布前必做）

按 `docs/ARCHITECTURE.md`「真机验收清单」执行并记录结果：

- 覆盖安装：同签名升级路径（`adb install -r`）必须成功；换签名则需先卸载；确认所有设备升级到同一协议版本（1.1 与 1.0 不兼容）。
- 发送端 + 接收端实际出声与同步、接管与音量键、停止后媒体音量恢复。
- 4 档音质（无损 PCM / 高 384k / 标准 256k / 省流 128k）听感、带宽与 Opus 降级显示；PCM 丢包隐蔽。
- 组播：自动探测切换组播成功、组播异常自动回退单播、手动组播/单播，路由/AP 需支持组播并关闭 AP 隔离。
- 延迟自动抬升与两段式回落；多接收端（含 8+ 台）真实 Wi-Fi、锁屏切后台/网络切换重新加入与 30 分钟稳定性。
- Android 13+ 通知权限、锁屏与后台运行、MediaProjection 授权流程。
- 轻量端（本仓库 `:app-lite`）：Android 5.1 模拟器安装与运行；旧机输出延迟实测与补偿（会话延迟 D 被抬到不低于本机输出延迟，旧机不慢于其他接收端）；与主端 1.1.x 发送端的握手/解码/统计；熄屏后单播持续播放与通知栏停止。

## 8. 备注

- `dist/`、`keystore/`、`build/` 均不入库；APK 通过 GitHub Releases 分发。
