---
name: github-release-apk
description: >-
  End-to-end Android GitHub Release workflow. Use whenever the user asks to
  push or release a new version to GitHub (e.g. "推送GitHub 2.5.3", "发布 v2.5.4",
  "发版"). Automates version bump, release APK build, git commit/tag/push, and
  GitHub Release creation with app-release.apk attached in a single
  uninterrupted workflow.
---

# Android GitHub Release 一键发布流程

当用户要求“推送 GitHub `<version>`”或“发布新版本”时，**必须一次性完成以下全部步骤**，不得只推代码/Tag 或漏传 APK：

## 执行步骤

1. **更新版本号**
   - 编辑 `app/build.gradle.kts`（或 `app/build.gradle`），将 `versionCode` 加 1，`versionName` 改为目标版本号（如 `"2.5.4"`）。
2. **编译 Release APK**
   - 在项目根目录执行：
     ```powershell
     .\gradlew.bat :app:assembleRelease
     ```
   - 确认产物 `app\build\outputs\apk\release\app-release.apk` 生成成功（确保 APK 内版本号与本次 Release 一致）。
3. **提交代码、打 Tag 并推送**
   - 确认当前主分支并执行：
     ```powershell
     git add -A
     git commit -m "release: v<version>"
     git tag -a v<version> -m "v<version>"
     git push origin main --tags
     ```
4. **创建 GitHub Release 并附带 `app-release.apk`**
   - 直接在 `gh release create` 中附上 APK 文件，避免二次上传：
     ```powershell
     gh release create v<version> "app\build\outputs\apk\release\app-release.apk" --title "v<version>" --notes "<简洁更新日志>"
     ```
   - 更新日志默认保持极简条目风格（每条一句话，字数越少越好）。
5. **结果校验**
   - 执行 `gh release view v<version> --json assets` 确认 `app-release.apk` 已成功挂载，再向用户汇报 Release 链接与更新日志。
