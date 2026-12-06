#!/usr/bin/env bash
#
# 把构建产物发布到自有服务器（FlowBee App 的自更新通道）
#
# 之前是传到 Cloudflare R2；换成自有香港服务器后，国内下载从 ~30KB/s~1MB/s 的不稳定
# 变成 ~2MB/s 且稳定（Cloudflare 免费版没有中国节点，都被路由到西雅图）。
#
# 需要的环境变量：
#   SSH_HOST           服务器地址，如 154.219.110.50
#   SSH_USER           登录用户，默认 root
#   SSH_PORT           SSH 端口，默认 22
#   SSH_PATH           服务器上站点根目录，如 /opt/caddy/data/fbc-dl
#   PUBLISH_BASE_URL   对外访问的根地址，如 https://fbc-dl.flowbee.top
#   BUILD_NUMBER       CI 构建序号，单调递增
#   VERSION_NAME       App 上显示的版本号
#   APK_FILE           要发布的 APK（arm64-v8a）
#   COMMIT_SHA         本次提交（可选，默认取当前 HEAD）
#
# 产出三个文件（都在 $SSH_PATH/app/ 下）：
#   update.json                          固定地址，App 靠它判断有没有新版本
#   flowbee-<版本>-arm64-v8a.apk         每次构建一个新文件（旧链接永久有效，方便回滚）
#   latest.apk                           固定入口，永远指向刚发布的这一版
#
set -euo pipefail

: "${SSH_HOST:?缺少 SSH_HOST}" "${SSH_PATH:?缺少 SSH_PATH}"
: "${PUBLISH_BASE_URL:?缺少 PUBLISH_BASE_URL}"
: "${BUILD_NUMBER:?缺少 BUILD_NUMBER}" "${VERSION_NAME:?缺少 VERSION_NAME}" "${APK_FILE:?缺少 APK_FILE}"
SSH_USER="${SSH_USER:-root}"
SSH_PORT="${SSH_PORT:-22}"
COMMIT_SHA="${COMMIT_SHA:-$(git rev-parse HEAD)}"

UPDATE_URL="$PUBLISH_BASE_URL/app/update.json"
APK_NAME="flowbee-${VERSION_NAME}-arm64-v8a.apk"
APK_URL="$PUBLISH_BASE_URL/app/$APK_NAME"
KEEP_APK=5
REMOTE="$SSH_USER@$SSH_HOST"

SSH_OPTS=(-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=20 -p "$SSH_PORT")
# -n 很关键：脚本里有 `while read ... < <(ssh ...)` 这类用法，
# ssh 不接 /dev/null 的话会把循环剩余的 stdin 读走，循环只跑一次。
remote() { ssh -n "${SSH_OPTS[@]}" "$REMOTE" "$@"; }
# rsync 需要把 ssh 选项拼成一个字符串
RSYNC_SSH="ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=20 -p $SSH_PORT"

# ——— 读取上一次的发布信息（拿上次的提交号，用来算"这次改了什么"）———
echo "==> 读取上一次的更新说明：$UPDATE_URL"
PREV_JSON="$(curl -fsS --max-time 20 "$UPDATE_URL" 2>/dev/null || echo '{}')"
PREV_COMMIT=""
PREV_PUBLISHED_AT=""
PREV_META="$(PREV_JSON="$PREV_JSON" python3 - <<'PY' 2>/dev/null || true
import json, os
try:
    data = json.loads(os.environ.get("PREV_JSON") or "{}")
except Exception:
    data = {}
# 用 | 分隔而不是空格：字段为空时也能被 read 正确切开
print(data.get("commit") or "", data.get("publishedAt") or "", sep="|")
PY
)"
IFS='|' read -r PREV_COMMIT PREV_PUBLISHED_AT <<<"${PREV_META:-|}"
echo "    上次提交：${PREV_COMMIT:-（无）}"
echo "    上次发布时间：${PREV_PUBLISHED_AT:-（无）}"

# ——— 更新内容：默认从提交记录生成；release-notes.md 有改动时优先用它的内容 ———
CHANGELOG=""
if [ -f release-notes.md ]; then
  NOTES_TS="$(git log -1 --format=%ct -- release-notes.md 2>/dev/null || echo 0)"
  PREV_TS=0
  if [ -n "$PREV_PUBLISHED_AT" ]; then
    PREV_TS="$(date -d "$PREV_PUBLISHED_AT" +%s 2>/dev/null || echo 0)"
  fi
  # release-notes.md 里的 `#` 开头行是注释（模板说明），不进更新说明
  NOTES_BODY="$(grep -v -E '^[[:space:]]*#' release-notes.md || true)"
  NOTES_BODY="$(printf '%s\n' "$NOTES_BODY" | sed -e 's/[[:space:]]*$//' | grep -v -E '^$' || true)"
  if [ "${NOTES_TS:-0}" -gt "$PREV_TS" ] && [ -n "${NOTES_BODY//[[:space:]]/}" ]; then
    CHANGELOG="$NOTES_BODY"
    echo "==> 使用 release-notes.md 的内容作为更新说明"
  elif [ -n "${NOTES_BODY//[[:space:]]/}" ]; then
    echo "==> release-notes.md 上次发版后没改过，忽略它"
  else
    echo "==> release-notes.md 里还没有实际内容，忽略它"
  fi
fi

if [ -z "${CHANGELOG//[[:space:]]/}" ]; then
  if [ -n "$PREV_COMMIT" ] && git cat-file -e "${PREV_COMMIT}^{commit}" 2>/dev/null; then
    # 正常路径：只列出"上次发布之后"新增的提交
    echo "==> 从提交记录生成更新说明（自 ${PREV_COMMIT:0:8} 起）"
    CHANGELOG="$(git log --no-merges --pretty=format:'- %s' "${PREV_COMMIT}..HEAD")"
    # 去掉"改版本号"这类对用户没意义的提交
    CHANGELOG="$(printf '%s\n' "$CHANGELOG" | grep -v -E '^- (chore: )?(bump|release|版本|更新依赖)' || true)"
    CHANGELOG="$(printf '%s\n' "$CHANGELOG" | head -n 30)"
  else
    # 没有上一次的发布记录（首次发布，或线上 update.json 被清掉）。
    # 此时不存在"从旧版升级上来"的用户，列历史提交只会把一堆 chore 塞给用户看；
    # 给一句固定文案更干净。下一次发布就会走上面的增量路径。
    echo "==> 没有上一次发布记录，按首次发布处理"
    CHANGELOG="- 首个公开版本，欢迎体验"
  fi
fi

if [ -z "${CHANGELOG//[[:space:]]/}" ]; then
  CHANGELOG="- 常规更新与问题修复"
fi

# ——— 生成 update.json ———
APK_BYTES="$(stat -c%s "$APK_FILE" 2>/dev/null || stat -f%z "$APK_FILE")"
APK_SIZE="$(awk -v b="$APK_BYTES" 'BEGIN { printf "%.2f MB", b/1048576 }')"
PUBLISHED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/app"

BODY_FILE="$STAGE/app/update.json"
VERSION_NAME="$VERSION_NAME" \
BUILD_NUMBER="$BUILD_NUMBER" \
PUBLISHED_AT="$PUBLISHED_AT" \
CHANGELOG="$CHANGELOG" \
COMMIT_SHA="$COMMIT_SHA" \
APK_NAME="$APK_NAME" \
APK_URL="$APK_URL" \
APK_SIZE="$APK_SIZE" \
python3 - "$BODY_FILE" <<'PY'
import json, os, sys

payload = {
    "version": os.environ["VERSION_NAME"],
    "buildNumber": int(os.environ["BUILD_NUMBER"]),
    "publishedAt": os.environ["PUBLISHED_AT"],
    "changelog": os.environ["CHANGELOG"],
    "commit": os.environ["COMMIT_SHA"],
    "downloads": [
        {
            "name": os.environ["APK_NAME"],
            "url": os.environ["APK_URL"],
            "size": os.environ["APK_SIZE"],
        }
    ],
}

with open(sys.argv[1], "w", encoding="utf-8") as handle:
    json.dump(payload, handle, ensure_ascii=False, indent=2)
    handle.write("\n")
PY

# 固定入口：同一份包另存一份 latest.apk。
# 版本包的文件名带版本号，每次发版都变，官网/落地页/公众号贴的链接没法跟着变，
# latest.apk 永远指向刚发布的这一版，页面只要写死它，以后发版不用再改页面。
cp "$APK_FILE" "$STAGE/app/$APK_NAME"
cp "$APK_FILE" "$STAGE/app/latest.apk"

# ——— 上传：先传安装包，最后传 update.json ———
# 顺序很重要：update.json 一旦指向某版本，用户就会去下那个包；
# 最后传它，保证用户拿到 update.json 时对应的安装包已经在了。
echo "==> 上传安装包：app/$APK_NAME"
# 用 -rltz 而不是 -a：-a 含 -o/-g，会把 CI runner 的 uid/gid（1001）带过来，
# 服务器上就变成 1001:1001 这种陌生属主。不带 -o/-g/-p 时，落地文件按远端 umask 建成 root:root 0644。
rsync -rltz -e "$RSYNC_SSH" \
  "$STAGE/app/$APK_NAME" "$REMOTE:$SSH_PATH/app/"

echo "==> 上传固定入口：app/latest.apk"
rsync -rltz -e "$RSYNC_SSH" \
  "$STAGE/app/latest.apk" "$REMOTE:$SSH_PATH/app/"

echo "==> 上传更新说明：app/update.json"
rsync -rltz -e "$RSYNC_SSH" \
  "$STAGE/app/update.json" "$REMOTE:$SSH_PATH/app/"

# ——— 只保留最近 $KEEP_APK 个安装包，旧的删掉，避免存储无限堆积 ———
echo "==> 清理旧安装包（保留最近 $KEEP_APK 个）"
# ls -1t 按修改时间新→旧，latest.apk 不算在内，跳过前 KEEP_APK 个，剩下的删掉
TO_DELETE="$(remote "ls -1t '$SSH_PATH/app/'*.apk 2>/dev/null | grep -v 'latest.apk\$' | tail -n +$((KEEP_APK + 1))" || true)"
if [ -n "${TO_DELETE//[[:space:]]/}" ]; then
  while IFS= read -r key; do
    [ -z "${key//[[:space:]]/}" ] && continue
    echo "    删除 $key"
    remote "rm -f '$key'"
  done <<<"$TO_DELETE"
else
  echo "    无需清理"
fi

echo "==> 发布完成：${VERSION_NAME}（build ${BUILD_NUMBER}）"
echo "    安装包：$APK_URL"
echo "    更新说明：$UPDATE_URL"
