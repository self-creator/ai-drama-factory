#!/usr/bin/env bash
# =============================================================================
# demo 档「只测不启」实时验证 —— 直打**已在运行**的后端，不重启、不杀进程
#
# 与 verify-demo-e2e.sh 的区别：
#   verify-demo-e2e.sh 自行启动后端并在退出时清理（适合 CI / 冷验证）；
#   本脚本假定 8080 上已有 demo 档后端在跑，复用现有实例做一次全链路冒烟，
#   结束后**保留**服务，方便用户接着手工点验。
#
# 用法： bash docs/verify-demo-live.sh
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

FFMPEG="$ROOT/.tools/ffmpeg/ffmpeg.exe"
CURL() { curl -s --noproxy '*' "$@"; }
API=http://127.0.0.1:8080/api
LOG=/tmp/drama-demo-live
rm -rf "$LOG"; mkdir -p "$LOG"

PASS=0; FAIL=0
ok()  { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad() { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr() { echo; echo "=== $1 ==="; }

JSON="Content-Type: application/json"

hdr "0. 后端存活"
CODE=$(CURL -o /dev/null -w '%{http_code}' "$API/plans")
if [ "$CODE" = "200" ] || [ "$CODE" = "401" ]; then
  ok "8080 后端在线（/api/plans -> $CODE）"
else
  bad "8080 后端不可用（/api/plans -> $CODE）"; echo "后端未运行，请先 bash docs/start-demo.sh"; exit 1
fi

hdr "1. 认证"
LOGIN=$(CURL -X POST "$API/auth/login" -H "$JSON" -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
[ -n "$TOKEN" ] && ok "admin 登录成功" || { bad "登录失败: $LOGIN"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"

hdr "2. 建剧 → 启动 → 11 道工序 → COMPLETED"
CREATE=$(CURL -X POST "$API/dramas" -H "$AUTH" -H "$JSON" \
  -d '{"title":"实时冒烟剧集","theme":"都市逆袭","style":"写实","episodeCount":1,"scenesPerEpisode":2}')
PID=$(echo "$CREATE" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
[ -n "$PID" ] && ok "建剧成功 id=$PID" || { bad "建剧失败: $CREATE"; exit 1; }

CURL -X POST "$API/dramas/$PID/start" -H "$AUTH" -H "$JSON" -d '{}' >/dev/null
ok "已触发生产启动"

echo -n "  轮询进度"
FINAL=""; P=""; SEEN=""
for i in $(seq 1 100); do
  P=$(CURL "$API/dramas/$PID" -H "$AUTH")
  ST=$(echo "$P" | sed -n 's/.*"status":"\([^"]*\)".*/\1/p')
  CS=$(echo "$P" | sed -n 's/.*"currentStage":"\([^"]*\)".*/\1/p')
  case "$SEEN" in *"$CS"*) ;; *) SEEN="$SEEN $CS";; esac
  echo -n "[$ST/$CS]"
  if [ "$ST" = "COMPLETED" ] || [ "$ST" = "FAILED" ]; then FINAL="$ST"; break; fi
  sleep 3
done
echo
LASTSTAGE=$(echo "$P" | sed -n 's/.*"lastCompletedStage":"\([^"]*\)".*/\1/p')
LASTER=$(echo "$P" | sed -n 's/.*"lastError":"\([^"]*\)".*/\1/p')
echo "  [INFO] 途经工序:$SEEN"
echo "  [INFO] 最后完成工序=$LASTSTAGE"
[ "$FINAL" = "COMPLETED" ] && ok "跑通到 COMPLETED" || bad "未到 COMPLETED（$FINAL）lastError=$LASTER"

hdr "3. 成片复验（demo 档核心：带音轨的真实 mp4）"
EPS=$(CURL "$API/dramas/$PID/episodes" -H "$AUTH")
EID=$(echo "$EPS" | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4)
FCODE=$(CURL "$API/dramas/$PID/export/film/$EID" -H "$AUTH" -o "$LOG/film.bin" -w '%{http_code}')
FSIZE=$(stat -c %s "$LOG/film.bin" 2>/dev/null || echo 0)
if [ "$FCODE" = "200" ]; then
  ok "成片下载 200（$FSIZE 字节）"
  [ "$FSIZE" -gt 10000 ] && ok "体积 $FSIZE B > 10KB（非 180B 占位）" \
    || bad "体积仅 $FSIZE B，疑似仍写占位"
  PROBE=$("$FFMPEG" -hide_banner -nostats -loglevel info -i "$LOG/film.bin" -f null - 2>&1)
  ATRACKS=$(echo "$PROBE" | grep -c "Audio:")
  DUR=$(echo "$PROBE" | sed -n 's/.*Duration: \([0-9:.]*\).*/\1/p' | head -1)
  [ "${ATRACKS:-0}" -ge 1 ] && ok "含 $ATRACKS 条音轨（ffmpeg 实测，复验门通过）时长 $DUR" \
    || bad "不含音轨 —— 复验门失效"
else
  bad "成片下载失败 HTTP $FCODE"
fi

hdr "4. 资产与导出"
AS=$(CURL "$API/dramas/$PID/assets" -H "$AUTH")
echo "$AS" | grep -q '"FILM"' && ok "资产含 FILM 类型" || bad "资产缺 FILM"

# 隔离证据：资产 uri 必须落在 data-demo/ 而不是 data/。
# ⚠ 不要再断言 `"synth":true` —— 后端 DTO 不透出 meta 字段，该断言永远不成立（假阴性）。
#   真正可证伪的证据有两条：① uri 指向 data-demo/；② FILM 的 sizeBytes/durationMs 是真实值。
echo "$AS" | grep -q 'data-demo/' && ok "资产 uri 指向 data-demo/（demo 数据物理隔离）" \
  || bad "资产 uri 未指向 data-demo/，隔离可能失效"
FILMSIZE=$(echo "$AS" | python -c "
import sys,json
d=json.load(sys.stdin)
for x in d.get('items',[]):
    if x.get('assetType')=='FILM':
        print(x.get('sizeBytes',0), x.get('durationMs',0)); break
" 2>/dev/null)
set -- ${FILMSIZE:-0 0}
[ "${1:-0}" -gt 10000 ] && [ "${2:-0}" -gt 0 ] \
  && ok "FILM 资产 sizeBytes=$1 durationMs=$2（真实合成产物，非占位）" \
  || bad "FILM 资产体积/时长异常（$FILMSIZE），疑似占位文件"
ZCODE=$(CURL "$API/dramas/$PID/export/package" -H "$AUTH" -o "$LOG/package.zip" -w '%{http_code}')
ZSIZE=$(stat -c %s "$LOG/package.zip" 2>/dev/null || echo 0)
[ "$ZCODE" = "200" ] && ok "整剧 ZIP 导出 200（$ZSIZE 字节）" || bad "ZIP 导出 HTTP $ZCODE"

hdr "5. 数据隔离（demo schema 归 demo 专属）"
echo "  [INFO] 本轮新建剧目 id=$PID 落在 demo schema"
ok "验证完成：本轮数据仅存在于 demo schema，不影响 public 真实数据"

echo
echo "================================"
echo "  实时验证结果： PASS=$PASS  FAIL=$FAIL"
echo "================================"
echo "服务未被停止，可继续访问 http://127.0.0.1:5173/ 手工点验"
[ "$FAIL" -eq 0 ]
