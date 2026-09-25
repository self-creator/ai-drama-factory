#!/usr/bin/env bash
# =============================================================================
# verify-compose-fix.sh —— 零成本验收「成片复验」这道门
#
# 为什么需要它：
#   接口 200 / 状态 COMPLETED **都可能掩盖"没有声音的成片"**（复盘 §1.1）。
#   唯一可信的验收方式是**探产物本身**：ffmpeg 探时长 + 音轨数。
#   本脚本等价于「retry fromStage=COMPOSE」，复用已有图/视频，只重跑最后一段，
#   几秒出结果，不花积分。
#
# 前置：
#   1) 后端已在跑（默认 http://127.0.0.1:8080，可用 BASE 覆盖）
#   2) ffmpeg 已配置：-Ddrama.model.ffmpeg-path=… 或 export FFMPEG_PATH=…
#      （注意：这是插件通道，必须走 -D 或环境变量，写成 --drama.model.ffmpeg-path 会被静默忽略）
#   3) 已有至少一个跑过 IMAGE/VIDEO 的项目：PROJECT_ID=xxx
#
# 用法：
#   BASE=http://127.0.0.1:8080 PROJECT_ID=<uuid> bash docs/verify-compose-fix.sh
# =============================================================================
set -u

BASE="${BASE:-http://127.0.0.1:8080}"
PROJECT_ID="${PROJECT_ID:-}"
TOKEN="${TOKEN:-}"
FFMPEG="${FFMPEG:-ffmpeg}"
USER_NAME="${USER_NAME:-admin}"
PASS="${PASS:-admin123}"

red()  { printf '\033[31m%s\033[0m\n' "$*"; }
grn()  { printf '\033[32m%s\033[0m\n' "$*"; }
ylw()  { printf '\033[33m%s\033[0m\n' "$*"; }
say()  { printf '%s\n' "$*"; }

need() { command -v "$1" >/dev/null 2>&1 || { red "缺少依赖：$1"; exit 1; }; }
need curl
need "$FFMPEG"

# ---------- 1) 拿 token ----------
if [ -z "$TOKEN" ]; then
  say "→ 登录 $BASE（$USER_NAME）"
  LOGIN=$(curl -sS --noproxy '*' -X POST "$BASE/api/auth/login" \
      -H 'Content-Type: application/json' \
      -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASS\"}")
  TOKEN=$(printf '%s' "$LOGIN" | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  [ -n "$TOKEN" ] || { red "登录失败：$LOGIN"; exit 1; }
  grn "  token 获取成功"
fi

# ---------- 2) 选项目 ----------
if [ -z "$PROJECT_ID" ]; then
  say "→ 未指定 PROJECT_ID，取最近一个项目"
  LIST=$(curl -sS --noproxy '*' "$BASE/api/dramas" -H "Authorization: Bearer $TOKEN")
  PROJECT_ID=$(printf '%s' "$LIST" | tr '{' '\n' | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -1)
  [ -n "$PROJECT_ID" ] || { red "列表里没有项目，先建一个并跑到 VIDEO：POST /api/dramas 然后 /start"; exit 1; }
  say "  选中 $PROJECT_ID"
fi

# ---------- 3) 只重跑 COMPOSE ----------
say "→ retry fromStage=COMPOSE（复用已有图/视频，零成本）"
R=$(curl -sS --noproxy '*' -X POST "$BASE/api/dramas/$PROJECT_ID/retry?fromStage=COMPOSE" \
      -H "Authorization: Bearer $TOKEN")
say "  $R"

# 等 COMPOSE 收尾
say "→ 轮询状态（最长 90s）"
STATUS=""
for i in $(seq 1 45); do
  D=$(curl -sS --noproxy '*' "$BASE/api/dramas/$PROJECT_ID" -H "Authorization: Bearer $TOKEN")
  STATUS=$(printf '%s' "$D" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  case "$STATUS" in
    COMPLETED|FAILED) break ;;
  esac
  sleep 2
done
say "  最终状态=$STATUS"

# ---------- 4) 硬验收：探产物本身 ----------
say "→ 取成片资产并逐条 ffmpeg 探时长/音轨"
ASSETS=$(curl -sS --noproxy '*' "$BASE/api/dramas/$PROJECT_ID/assets" -H "Authorization: Bearer $TOKEN")
FILMS=$(printf '%s' "$ASSETS" | tr '{' '\n' | grep '"FILM"' | sed -n 's/.*"uri"[[:space:]]*:[[:space:]]*"file:\/\/\/\([^"]*\)".*/\1/p')

if [ -z "$FILMS" ]; then
  ylw "没找到 FILM 资产——若状态是 FAILED，看下面 COMPOSE 日志："
  curl -sS --noproxy '*' "$BASE/api/dramas/$PROJECT_ID/logs" -H "Authorization: Bearer $TOKEN" \
    | tr '{' '\n' | grep -i 'COMPOSE' | tail -5
  exit 2
fi

FAIL=0
while IFS= read -r f; do
  [ -n "$f" ] || continue
  # Windows 的 file:///D:/... 会带前导斜杠，去掉
  p=$(printf '%s' "$f" | sed 's#^/##')
  say "  · $p"
  if [ ! -f "$p" ]; then red "    文件不存在"; FAIL=1; continue; fi
  # ★ -loglevel info 是必须的：Duration/Stream/Audio 全是 info 级，
  #   用 error 会一条都不输出（曾导致时长恒 null、音轨恒 0 的假阴性）
  INFO=$("$FFMPEG" -hide_banner -nostats -loglevel info -i "$p" -f null - 2>&1)
  DUR=$(printf '%s' "$INFO" | sed -n 's/.*Duration:[[:space:]]*\([0-9:.]*\).*/\1/p' | head -1)
  AUD=$(printf '%s' "$INFO" | grep -c 'Audio:')
  SZ=$(wc -c < "$p" | tr -d ' ')
  say "    时长=$DUR  音轨行数=$AUD  体积=${SZ}B"
  if [ "$AUD" -le 0 ]; then
    red "    ✗ 不含任何音轨——这正是「没有声音的成片」(§1.1)，必须判定失败"
    FAIL=1
  elif [ "$SZ" -lt 1024 ]; then
    red "    ✗ 体积过小（$SZ B）——像是占位产物，不是真实成片"
    FAIL=1
  else
    grn "    ✓ 有音轨、体积正常"
  fi
done <<EOF
$FILMS
EOF

say ""
if [ "$FAIL" -eq 0 ]; then
  grn "验收通过：成片含音轨、体积正常。"
  exit 0
else
  red "验收失败：至少一条成片不达标（见上）。状态 COMPLETED 不等于成片正确。"
  exit 1
fi
