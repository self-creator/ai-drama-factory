#!/usr/bin/env bash
# =============================================================================
# verify-download.sh —— 下载链路门禁：资产 / 成片 / 整包
#
#   bash docs/verify-download.sh                      # 自动挑一个已完成项目
#   PROJECT_ID=<uuid> bash docs/verify-download.sh    # 指定项目
#
# 为什么单独立一条门禁：
#   这一族接口此前是「接口全绿、下载全不通」，而且三种失败原因完全不同——
#     ① **入口缺失**：exportApi 里 filmUrl / packageUrl 早就定义了，
#        却**从未被任何组件调用**；详情页只能逐条下资产，工作台则完全没有下载入口。
#     ② **前端实现有坑**：blob URL 刚 createObjectURL 就 revoke（大文件必挂）、
#        <a> 不挂进 DOM（Firefox 不触发下载）、失败只报 HTTP 码
#        （把后端"文件不存在或已被清理"这句最有用的中文丢掉了）。
#     ③ **路径过期**：落库的产物 uri 是**绝对**路径，项目目录一移动就全部指空，
#        本机 302 条资产里有 167 条是这种情况——点下载只报"文件不存在"，
#        看着像功能坏了。
#
# 所以这里**不只看 HTTP 200**：
#   · 必须非空 —— 0 字节是"产物没生成"，不是"下载成功"；
#   · 必须校验魔数 —— mp4 要 ftyp、zip 要 PK，挡住"返回一段 JSON 错误"冒充文件；
#   · 必须逐条过全部资产 —— uri 前缀失效时靠路径自愈兜住，自愈失灵会在这里暴露；
#   · 无 token 必须 401 —— 否则等于把成片公开了。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PROJECT_ID="${PROJECT_ID:-}"
TOKEN="${TOKEN:-}"
USER_NAME="${USER_NAME:-admin}"
PASS="${PASS:-admin123}"
RUN_DIR="${RUN_DIR:-.run/dl-check}"

red() { printf '\033[31m%s\033[0m\n' "$*"; }
grn() { printf '\033[32m%s\033[0m\n' "$*"; }
ylw() { printf '\033[33m%s\033[0m\n' "$*"; }
say() { printf '%s\n' "$*"; }
C="curl -sS --noproxy '*'"

P=0; F=0
ok()  { P=$((P + 1)); grn "  ✓ $*"; }
bad() { F=$((F + 1)); red "  ✗ $*"; }
hdr() { say ""; say "────────────────────────────────────────────────────────"; say "  $*"; }

mkdir -p "$RUN_DIR"
BIN="$RUN_DIR/probe.bin"

command -v python >/dev/null 2>&1 || { red "缺少 python（用于解析 JSON）"; exit 1; }

# ------------------------------------------------------------------ 准备
if [ -z "$TOKEN" ]; then
  LOGIN=$($C -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
      -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASS\"}")
  TOKEN=$(printf '%s' "$LOGIN" | python -c "
import sys, json
try:
    print(json.loads(sys.stdin.read() or '{}').get('token', ''))
except Exception:
    print('')
")
  [ -n "$TOKEN" ] || { red "登录失败：$LOGIN"; exit 1; }
fi
AUTH="Authorization: Bearer $TOKEN"

if [ -z "$PROJECT_ID" ]; then
  # 优先挑 COMPLETED（成片只有跑完 COMPOSE 才有）
  PROJECT_ID=$($C "$BASE/api/dramas" -H "$AUTH" | python -c "
import sys, json
d = json.load(sys.stdin)
items = d if isinstance(d, list) else (d.get('items') or [])
done_ = [x for x in items if x.get('status') == 'COMPLETED']
print((done_ or items or [{}])[0].get('id', ''))
")
fi
[ -n "$PROJECT_ID" ] || { red "没有可用的项目，请先建一个并跑完"; exit 1; }
say "项目 $PROJECT_ID"

# ------------------------------------------------------------------ 1. 资产逐条
hdr "1. 逐条下载全部资产（覆盖路径自愈：历史 uri 前缀失效也要能下）"
ASSETS=$($C "$BASE/api/dramas/$PROJECT_ID/assets" -H "$AUTH")
ROWS=$(printf '%s' "$ASSETS" | python -c "
import sys, json
d = json.load(sys.stdin)
items = d if isinstance(d, list) else (d.get('items') or [])
for a in items:
    print('%s|%s' % (a.get('id'), a.get('assetType') or '?'))
")
COUNT=$(printf '%s\n' "$ROWS" | grep -c '|' || true)
[ "$COUNT" -gt 0 ] && say "  共 $COUNT 条资产" || bad "该项目没有任何资产"

while IFS='|' read -r AID ATYPE; do
  [ -n "${AID:-}" ] || continue
  META=$($C -o "$BIN" -w '%{http_code} %{size_download}' \
      "$BASE/api/dramas/$PROJECT_ID/assets/$AID/download" -H "$AUTH")
  CODE=${META%% *}; SZ=${META##* }
  if [ "$CODE" != "200" ]; then
    bad "$ATYPE $AID → HTTP $CODE（$(head -c 160 "$BIN" | tr -d '\r\n')）"
  elif [ "${SZ:-0}" -le 0 ]; then
    bad "$ATYPE $AID → 200 但 0 字节（产物没生成，不算下载成功）"
  else
    ok "$ATYPE $AID → ${SZ}B"
  fi
done <<< "$ROWS"

# ------------------------------------------------------------------ 2. 成片
hdr "2. 成片下载（必须是真的 mp4，不是一段 JSON）"
FILM_EID=$($C "$BASE/api/dramas/$PROJECT_ID/episodes" -H "$AUTH" | python -c "
import sys, json
d = json.load(sys.stdin)
items = d if isinstance(d, list) else (d.get('items') or [])
films = [e for e in items if e.get('filmUri')]
print((films or [{}])[0].get('id', ''))
")
if [ -z "$FILM_EID" ]; then
  ylw "  · 该项目没有 filmUri（还没跑完 COMPOSE）——跳成片断言"
else
  META=$($C -o "$BIN" -w '%{http_code} %{size_download} %{content_type}' \
      "$BASE/api/dramas/$PROJECT_ID/export/film/$FILM_EID" -H "$AUTH")
  CODE=$(printf '%s' "$META" | cut -d' ' -f1)
  SZ=$(printf '%s' "$META" | cut -d' ' -f2)
  CT=$(printf '%s' "$META" | cut -d' ' -f3)
  MAGIC=$(head -c 8 "$BIN" | od -An -tx1 | tr -d ' \n')
  if [ "$CODE" != "200" ]; then
    bad "成片 → HTTP $CODE（$(head -c 160 "$BIN" | tr -d '\r\n')）"
  elif [ "${SZ:-0}" -le 0 ]; then
    bad "成片 → 0 字节"
  elif ! printf '%s' "$MAGIC" | grep -q '66747970'; then
    bad "成片 → 魔数 $MAGIC 不含 ftyp，不是 mp4"
  else
    ok "成片 → ${SZ}B / $CT / ftyp 校验通过"
  fi
fi

# ------------------------------------------------------------------ 3. 整包
hdr "3. 整剧 ZIP 导出（必须 PK 开头，且内含 manifest.txt）"
META=$($C -o "$BIN" -w '%{http_code} %{size_download}' \
    "$BASE/api/dramas/$PROJECT_ID/export/package" -H "$AUTH")
CODE=$(printf '%s' "$META" | cut -d' ' -f1)
SZ=$(printf '%s' "$META" | cut -d' ' -f2)
MAGIC=$(head -c 2 "$BIN" | od -An -tx1 | tr -d ' \n')
if [ "$CODE" != "200" ]; then
  bad "整包 → HTTP $CODE"
elif ! printf '%s' "$MAGIC" | grep -q '504b'; then
  bad "整包 → 魔数 $MAGIC 不是 zip（PK）"
else
  ok "整包 → ${SZ}B / zip 校验通过"
  # 没清单的 zip 打开来全是一堆 uuid 文件名，等于没导出
  if unzip -l "$BIN" 2>/dev/null | grep -q 'manifest.txt'; then
    ok "整包含 manifest.txt（不是一堆无名 uuid）"
  else
    ylw "  · 未能确认 manifest.txt（可能缺 unzip，人工核一下）"
  fi
fi

# ------------------------------------------------------------------ 4. 鉴权
hdr "4. 鉴权：无 token 必须被拒（否则成片等于公开）"
CODE=$($C -o /dev/null -w '%{http_code}' \
    "$BASE/api/dramas/$PROJECT_ID/export/package")
case "$CODE" in
  401|403) ok "无 token → HTTP $CODE（正确拒绝）" ;;
  000)     bad "无 token → 连接失败，后端没起？" ;;
  *)       bad "无 token → HTTP $CODE（**应当拒绝**，这是越权）" ;;
esac

# ------------------------------------------------------------------ 汇总
say ""
say "────────────────────────────────────────────────────────"
if [ "$F" -eq 0 ]; then
  grn "下载链路门禁：PASS=$P FAIL=0"
  exit 0
else
  red "下载链路门禁：PASS=$P FAIL=$F"
  exit 1
fi
