#!/usr/bin/env bash
# =============================================================================
# verify-real-assets.sh —— 低成本验收「真实资产」（约 2 积分）
#
# 从 TTS 阶段重跑，复用已有图/视频，只验：
#   1. 字幕时间轴必须由 ffmpeg **实测**配音时长累加（§1.3，不能按字数估算）
#   2. BGM 必须真实混入（§1.2，漏 -i 会导致静默无 BGM）
#   3. 配音时长与字幕时间轴一致
#
# 前置：provider 已切到真实（start-silflow.ps1），且项目已跑到 VIDEO。
#
# 用法：
#   BASE=http://127.0.0.1:8080 PROJECT_ID=<uuid> bash docs/verify-real-assets.sh
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PROJECT_ID="${PROJECT_ID:-}"
TOKEN="${TOKEN:-}"
FFMPEG="${FFMPEG:-ffmpeg}"
USER_NAME="${USER_NAME:-admin}"
PASS="${PASS:-admin123}"

red() { printf '\033[31m%s\033[0m\n' "$*"; }
grn() { printf '\033[32m%s\033[0m\n' "$*"; }
ylw() { printf '\033[33m%s\033[0m\n' "$*"; }
say() { printf '%s\n' "$*"; }
C="curl -sS --noproxy '*'"

command -v "$FFMPEG" >/dev/null 2>&1 || { red "缺少 ffmpeg"; exit 1; }

if [ -z "$TOKEN" ]; then
  LOGIN=$($C -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
      -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASS\"}")
  TOKEN=$(printf '%s' "$LOGIN" | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  [ -n "$TOKEN" ] || { red "登录失败：$LOGIN"; exit 1; }
fi
AUTH="Authorization: Bearer $TOKEN"

if [ -z "$PROJECT_ID" ]; then
  LIST=$($C "$BASE/api/dramas" -H "$AUTH")
  PROJECT_ID=$(printf '%s' "$LIST" | tr '{' '\n' | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -1)
fi
[ -n "$PROJECT_ID" ] || { red "请指定 PROJECT_ID"; exit 1; }
say "项目 $PROJECT_ID"

say "→ retry fromStage=TTS（约 2 积分，复用已有图/视频）"
$C -X POST "$BASE/api/dramas/$PROJECT_ID/retry?fromStage=TTS" -H "$AUTH" >/dev/null

ST=""
for i in $(seq 1 90); do
  D=$($C "$BASE/api/dramas/$PROJECT_ID" -H "$AUTH")
  ST=$(printf '%s' "$D" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  case "$ST" in COMPLETED|FAILED) break ;; esac
  sleep 2
done
say "最终状态=$ST"

say ""
say "→ 逐条探真实音频资产（时长必须来自实测）"
ASSETS=$($C "$BASE/api/dramas/$PROJECT_ID/assets" -H "$AUTH")
printf '%s' "$ASSETS" | tr '{' '\n' | grep -E '"(VOICE|BGM)"' | while IFS= read -r line; do
  T=$(printf '%s' "$line" | sed -n 's/.*"assetType"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  U=$(printf '%s' "$line" | sed -n 's/.*"uri"[[:space:]]*:[[:space:]]*"file:\/\/\/\([^"]*\)".*/\1/p')
  D=$(printf '%s' "$line" | sed -n 's/.*"durationMs"[[:space:]]*:[[:space:]]*\([0-9]*\).*/\1/p')
  [ -n "$U" ] || continue
  p=$(printf '%s' "$U" | sed 's#^/##')
  [ -f "$p" ] || { ylw "  · $T $p （文件缺失）"; continue; }
  REAL=$("$FFMPEG" -hide_banner -nostats -loglevel info -i "$p" -f null - 2>&1 \
        | sed -n 's/.*Duration:[[:space:]]*\([0-9:.]*\).*/\1/p' | head -1)
  SZ=$(wc -c < "$p" | tr -d ' ')
  say "  · $T  实测时长=$REAL  接口 durationMs=${D:-null}  体积=${SZ}B"
done

ylw ""
ylw "人工核对要点："
ylw "  - 字幕时间轴是否按**实测**配音时长累加（不是每句写死 3s，§1.3）"
ylw "  - BGM 是否出现在成片里（不是只存在于资产清单，§1.2）"
ylw "  - 配音/成片体积应是 MB 级真实数据，不是几百字节占位"
