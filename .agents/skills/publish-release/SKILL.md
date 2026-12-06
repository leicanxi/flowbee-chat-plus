---
name: publish-release
description: Use this skill when users request to publish an release update.
---

# Publish Release（FlowBee Chat）

> ⚠️ 这是本 fork 的流程，**和上游 RikkaHub 不一样**。上游是打 `x.y.z` tag → 建草稿 GitHub Release +
> 传 Google Play；本 fork 是 **push `master` → CI 构建 → 上传到自有的香港服务器（自更新通道）**，
> 不打 tag、不发 GitHub Release、不传 Play。

## 发布链路

```
push master（或 Actions 页手动 workflow_dispatch）
        ↓
.github/workflows/release.yml
   JDK17 + pnpm(node22) → ./gradlew :app:assembleGithubRelease（只打 github 风味）
        ↓
.github/scripts/publish-update.sh
   上传到自有服务器 $SSH_PATH/app/（Caddy 站点，见下）：
     flowbee-<版本>-arm64-v8a.apk   版本化、immutable（旧链接永久有效，便于回滚）
     latest.apk                     固定入口、max-age=60
     update.json                    App 判断更新的依据、max-age=60
   只保留最近 5 个 apk
        ↓
App 端 UpdateChecker 拉 https://fbc-dl.flowbee.top/app/update.json
   按 buildNumber（单调递增）判断有无新版本 → 系统 DownloadManager 下载
```

- 下载站的**存储**在自有香港服务器 `154.219.110.50`，站点根目录 `/opt/caddy/data/fbc-dl`，
  由服务器上的 **Caddy**（容器 `caddy`）以 `fbc-dl.flowbee.top` 提供（**DNS only，不经 Cloudflare**）。
  历史上用的是 Cloudflare R2，因国内下载被路由到西雅图、速度 30KB/s~1MB/s 且不稳，已迁走。
- 域名 `fbc-dl.flowbee.top` **硬编码在 App 里**（`app/.../utils/UpdateChecker.kt` 的 `API_URL`）。
  **不要改域名**，否则已装用户永远收不到更新。

## 版本号

- 显示给用户的版本号 = `gradle.properties` 的 `flowbee.versionBase` + `-` + `flowbee.versionPrerelease` + `.` + 构建序号。
  **发版时只改这两个属性**，不要动 workflow。
- 构建序号由 CI 注入（`github.run_number`）；本机构建为 `dev`。
- `versionCode = 100000 + run_number`，只用于覆盖安装判定，单调递增。
- ⚠️ 不要重命名/重建 `release.yml`：run_number 按 workflow 文件计数，改名会让 versionCode 回退。

## 更新说明（changelog）

`publish-update.sh` 按以下优先级生成，不需要手写：

1. `release-notes.md` —— 若它在上次发版之后被改过，且内容非空，就用它的正文（`#` 开头的行是注释，会被忽略）。
2. 否则用 git log：`上次 update.json 里的 commit..HEAD` 的非 merge 提交，去掉 `chore: bump/release` 之类，最多 30 条。
3. 都没有则用固定兜底文案。

**要控制这版更新说明，就在 push 之前编辑 `release-notes.md`。** 写日志时参考以往风格：中文，面向用户，
合并同一功能的次要改动，避免技术名词，一条一句。

## 需要的 GitHub Secrets

| Secret | 用途 |
|---|---|
| `KEY_BASE64` | release keystore 的 base64 |
| `SIGNING_CONFIG` | `local.properties` 内容（签名配置） |
| `GOOGLE_SERVICES_JSON` | Firebase 配置（可选，缺省用仓库里的占位文件） |
| `SSH_PRIVATE_KEY` | 部署私钥（能登录发布服务器） |
| `SSH_HOST` / `SSH_USER` / `SSH_PATH` | 服务器地址 / 用户 / 站点根目录 |

## 流程

1. **改版本号**：检查 `gradle.properties` 的 `flowbee.versionBase` / `flowbee.versionPrerelease`，
   该升就升（会体现在 `versionName` 里）。不确定要找用户确认，别自作主张。
2. **准备更新说明**（可选但推荐）：编辑 `release-notes.md`。
3. **确认工作区干净、HEAD 已推到 `origin/master`**：`git fetch origin` 后 `git status` 不显示 ahead。
   （CI 从 master 构建，本地没推的提交不会进这次发布。）
4. **触发构建**：向用户确认后 `git push origin master`（或到 Actions 页手动 `workflow_dispatch`）。
5. **等 CI**：`gh run list --workflow release.yml` 找这次运行，`gh run watch <run-id> --exit-status` 等结束。
   - 失败：`gh run view <run-id> --log-failed` 查因，修好 `gh run rerun <run-id> --failed` 重跑。
6. **验证线上**：
   ```bash
   curl -fsS https://fbc-dl.flowbee.top/app/update.json   # buildNumber 应是这次的值，downloads.url 可下
   ```
   并确认 apk 能下、大小对得上。

## 本地手动发布（可选）

不想等 CI 时可以本机直发（需要本机有发布签名材料 + 能 ssh 到服务器）：

```bash
./.workbuddy/publish.sh
```

它会：取线上 buildNumber + 1 → 构建 release APK → 调 `publish-update.sh` 上传。发布前会要你确认。
