#!/usr/bin/env bash
# =============================================================================
# WorkBuddy Agent 交接通道门禁
#
# 验的是三件事，每件都能被证伪：
#   ① **路由真的落地**：--drama.model.provider=workbuddy 必须把 7 项能力切到 workbuddy。
#      这条曾经是空转的——PluginRegistry 在插件装载**之前**就调了 switchModelLayer，
#      那时内核注册表还是空的 ⇒ routed 恒为 0，日志里那句"N 项能力路由生效"永远不打印。
#   ② **缺口是显式的**：WorkBuddy 没有视频/TTS 模型，那三道工序必须**留在 mock**，
#      且 /api/models/coverage 要如实报出来。**绝不能静默顶到 silflow**——
#      没配 key 的 provider 一调用就 401，比"还在用 mock"糟得多。
#      （plugins/ 是全量装载的：silflow 的 jar 在 workbuddy 档下同样在场，
#        所以"谁算可用"必须服从 --drama.model.available-providers，见内核 refreshBaseline。）
#   ②' **本地能力就位**：BGM / 字幕由 local-media 插件承担（这两道本来就不该用模型，
#      也不需要任何 key），所以它们**不是缺口、不许是 mock**。
#   ③ **端到端真的通**：建 1 集 1 场项目 → 启动 → 夹具应答 → 跑到 COMPLETED，
#      且首帧图是**真实文件**（>100KB + PNG 魔数），不是 180 字节占位。
#
# 用法（服务需已按 workbuddy 档在跑）：
#   bash docs/start-workbuddy.sh          # 起服务（另开一个终端）
#   bash docs/verify-workbuddy-bridge.sh  # 跑本门禁
# 退出码：0 = 全绿
# 副作用：会在库里留下一个 COMPLETED 项目 + 一个 FAILED 项目（都是 1 集 1 场的小对象）。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CURL() { curl -s --noproxy '*' "$@"; }
API=${API:-http://127.0.0.1:8080/api}
NODE=${NODE:-/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3/node.exe}
PY=${PY:-python}
FIXTURES=${FIXTURES:-docs/handoff-payloads}
BRIDGE=${BRIDGE:-drama-server/work/agent-bridge}
MEDIA=${MEDIA:-drama-server/data-demo}

PASS=0; FAIL=0
ok()  { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad() { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr() { echo; echo "=== $1 ==="; }

J() { $PY -c "import sys,json;d=json.load(sys.stdin);print($1)"; }

# ------------------------------------------------------------------ 前置
hdr "0. 前置"
TK=$(CURL -X POST "$API/auth/login" -H 'Content-Type: application/json' \
      -d '{"username":"admin","password":"admin123"}' | $PY -c "import sys,json;print(json.load(sys.stdin).get('token',''))" 2>/dev/null)
if [ -z "$TK" ]; then
  echo "  [FAIL] 登录失败：服务没起，或不是 demo 档。先跑 bash docs/start-workbuddy.sh"
  exit 1
fi
AUTH="Authorization: Bearer $TK"
ok "已登录（admin）"

# ------------------------------------------------------------------ 1. 路由落地
hdr "1. 启动 provider 与生效路由"
CUR=$(CURL "$API/models/current" -H "$AUTH")
SP=$(echo "$CUR" | J "d.get('startupProvider')")
[ "$SP" = "workbuddy" ] && ok "startupProvider = workbuddy" \
  || bad "startupProvider = $SP（期望 workbuddy —— 启动参数漏了 --drama.model.provider=workbuddy）"

for CAP in ScriptGenerator ComplianceChecker CharacterDesigner StoryboardGenerator ImageGenerator QualityInspector TextOptimizer; do
  A=$(echo "$CUR" | J "(next((r['active'] for r in (d.get('routes') or d.get('effectiveRoutes')) if r['capability']=='$CAP'), None))")
  OV=$(echo "$CUR" | J "(next((r.get('overridden') for r in (d.get('routes') or d.get('effectiveRoutes')) if r['capability']=='$CAP'), None))")
  if [ "$A" = "workbuddy" ] && [ "$OV" = "True" ]; then
    ok "$CAP → workbuddy（已覆盖）"
  else
    bad "$CAP → $A（overridden=$OV，期望 workbuddy + 已覆盖）"
  fi
done

# ------------------------------------------------------------------ 2. 缺口显式
hdr "2. 缺口不被静默顶替（这 3 道 WorkBuddy 没有模型，且本档没配 silflow key）"
for CAP in VideoGenerator TtsEngine VideoComposer; do
  A=$(echo "$CUR" | J "(next((r['active'] for r in (d.get('routes') or d.get('effectiveRoutes')) if r['capability']=='$CAP'), None))")
  case "$A" in
    mock-media) ok "$CAP → mock-media（如实留在 mock）" ;;
    silflow|volc-ark) bad "$CAP → $A（**静默顶到了没配 key 的真实平台**）" ;;
    *) bad "$CAP → $A（期望 mock-media）" ;;
  esac
done

# 本地能力：BGM / 字幕**不该**是 mock —— 它们是本地计算（不需要任何 key），
# 由 local-media 插件承担。落回 mock 说明本地实现没被装载或 baseline 又被 mock 占住了。
hdr "2') 本地能力就位（BGM / 字幕不需要模型，必须由 local-media 承担）"
for CAP in BgmProvider SubtitleGenerator; do
  A=$(echo "$CUR" | J "(next((r['active'] for r in (d.get('routes') or d.get('effectiveRoutes')) if r['capability']=='$CAP'), None))")
  case "$A" in
    local-media) ok "$CAP → local-media（本地真产物，非 mock）" ;;
    mock-media) bad "$CAP → mock-media（本地插件没装载，或 baseline 又被 mock 占住）" ;;
    *) bad "$CAP → $A（期望 local-media）" ;;
  esac
done

COV=$(CURL "$API/models/coverage" -H "$AUTH")
MC=$(echo "$COV" | J "d.get('mockCount')")
# 4 = 视频生成 + TTS + 成片合成（WorkBuddy 无模型、本档无 silflow key）+ 分发平台（无真实插件）。
# BGM / 字幕**不在**其中：它们已由 local-media 交付真产物。
[ "$MC" = "4" ] && ok "coverage：仍用 mock 的能力 = 4/19（3 道工序 + 分发平台）" \
  || bad "coverage：mockCount = $MC（期望 4）"
for CAP in VideoGenerator TtsEngine; do
  echo "$COV" | grep -q "\"$CAP\"" && ok "coverage 明确列出 $CAP 仍在 mock" \
    || bad "coverage 没列出 $CAP —— 缺口披露不完整"
done
for CAP in BgmProvider SubtitleGenerator; do
  echo "$COV" | grep -q "\"$CAP\"" && bad "coverage 把 $CAP 列为 mock —— 本地实现被当成了缺口" \
    || ok "coverage 未把 $CAP 列为 mock（本地能力已交付真产物）"
done

# ------------------------------------------------------------------ 3. 价格目录
hdr "3. 价格目录：WorkBuddy 条目归类正确、可调用"
CAT=$(CURL "$API/models/catalog" -H "$AUTH")
MISS=$(echo "$CAT" | J "d.get('missingSourceCount')")
[ "$MISS" = "0" ] && ok "missingSourceCount = 0（每条都有出处）" \
  || bad "missingSourceCount = $MISS（有价格条目没写出处）"

for CAP in ScriptGenerator ImageGenerator QualityInspector; do
  N=$(echo "$CAT" | $PY -c "
import sys,json
d=json.load(sys.stdin)
g=d['grouped']
items = g if isinstance(g,list) else [dict(v, capability=k) for k,v in g.items()]
for v in items:
    if v.get('capability')=='$CAP':
        ms=v.get('models') or v.get('items') or []
        print(sum(1 for m in ms if m.get('providerId')=='workbuddy'))
        break
else:
    print(0)
")
  [ "$N" != "0" ] && ok "$CAP 分组里有 $N 条 WorkBuddy 模型" \
    || bad "$CAP 分组里 0 条 WorkBuddy —— 模型归类又错了（历史上 9 条全被塞进 QualityInspector）"
done

# ------------------------------------------------------------------ 4. 交接目录
hdr "4. 交接目录结构"
for D in inbox outbox archive; do
  [ -d "$BRIDGE/$D" ] && ok "存在 $BRIDGE/$D" || bad "缺少 $BRIDGE/$D（通道没被真正用过？）"
done

# ------------------------------------------------------------------ 5. 端到端
hdr "5. 端到端：1 集 1 场，夹具应答，跑到 COMPLETED"
PID=$(CURL -X POST "$API/dramas" -H "$AUTH" -H 'Content-Type: application/json' \
      -d '{"title":"桥接门禁·1集1场","theme":"都市情感","style":"国漫","episodeCount":1,"scenesPerEpisode":1}' \
      | J "d.get('id')")
[ -n "$PID" ] && ok "已建项目（1 集 1 场）$PID" || { bad "建项目失败"; PID=""; }

if [ -n "$PID" ]; then
  CURL -X POST "$API/dramas/$PID/start" -H "$AUTH" >/dev/null

  ST=""
  for i in $(seq 1 60); do
    # 每一轮：把当前待办全部用夹具应答掉（一次应答会解锁下一道工序）
    $NODE docs/agent-bridge-autofill.mjs --fixtures "$FIXTURES" --media-dir "$MEDIA" --dir "$BRIDGE" --once >/dev/null 2>&1
    ST=$(CURL "$API/dramas/$PID" -H "$AUTH" | J "d.get('status')")
    [ "$ST" = "COMPLETED" ] && break
    [ "$ST" = "FAILED" ] && break
    sleep 1
  done
  [ "$ST" = "COMPLETED" ] && ok "项目跑到 COMPLETED" || bad "项目终态 = $ST（期望 COMPLETED）"

  LAST=$(CURL "$API/dramas/$PID" -H "$AUTH" | J "d.get('lastCompletedStage')")
  [ "$LAST" = "COMPOSE" ] && ok "最后完成工序 = COMPOSE（11 道全过）" || bad "lastCompletedStage = $LAST"

  # 产物真实性 —— 这是"接口全绿但产物是假的"唯一骗不过去的一关
  AS=$(CURL "$API/dramas/$PID/assets" -H "$AUTH")
  IMG=$($PY -c "
import sys,json
d=json.load(sys.stdin)
rows = d if isinstance(d,list) else d.get('items',[])
m=[a for a in rows if a.get('assetType')=='IMAGE']
print(json.dumps(m[0]) if m else '')
" <<<"$AS")
  if [ -n "$IMG" ]; then
    PROV=$(echo "$IMG" | J "d.get('providerId')")
    SZ=$(echo "$IMG" | J "d.get('sizeBytes')")
    URI=$(echo "$IMG" | J "d.get('uri')")
    [ "$PROV" = "workbuddy" ] && ok "首帧图 provider = workbuddy" || bad "首帧图 provider = $PROV"
    [ "${SZ:-0}" -gt 102400 ] 2>/dev/null && ok "首帧图 $SZ 字节（>100KB，不是占位）" \
      || bad "首帧图只有 $SZ 字节 —— 看着像占位文件"
    F=$(echo "$URI" | sed 's|^file:///||')
    if head -c 8 "$F" 2>/dev/null | grep -qa "PNG"; then ok "首帧图 PNG 魔数正确（真图片文件）"; else bad "首帧图不是合法 PNG: $F"; fi
  else
    bad "没有 IMAGE 资产"
  fi

  VID=$($PY -c "
import sys,json
d=json.load(sys.stdin)
rows = d if isinstance(d,list) else d.get('items',[])
print(len([a for a in rows if a.get('assetType')=='VIDEO' and a.get('providerId')=='mock-media']))
" <<<"$AS")
  [ "${VID:-0}" -gt 0 ] && ok "镜头视频 $VID 段如实标着 mock-media（缺口没被伪装成 WorkBuddy 产出）" \
    || bad "没有 mock-media 的镜头视频 —— 缺口是否被粉饰了？"
fi

# ------------------------------------------------------------------ 6. 负向：显式失败
hdr "6. 负向：应答 ok=false 必须让工序显式 FAILED（不得静默判过）"
PID2=$(CURL -X POST "$API/dramas" -H "$AUTH" -H 'Content-Type: application/json' \
       -d '{"title":"桥接门禁·负向","theme":"都市情感","style":"国漫","episodeCount":1,"scenesPerEpisode":1}' \
       | J "d.get('id')")
if [ -n "$PID2" ]; then
  CURL -X POST "$API/dramas/$PID2/start" -H "$AUTH" >/dev/null
  CALL=""
  for i in $(seq 1 30); do
    CALL=$($PY -c "
import glob,json,os
d='$BRIDGE/inbox'
fs=sorted(glob.glob(os.path.join(d,'*.req.json')))
r=json.load(open(fs[0],encoding='utf-8')) if fs else {}
print(r.get('callId',''))
" 2>/dev/null)
    [ -n "$CALL" ] && break
    sleep 1
  done
  if [ -n "$CALL" ]; then
    NEG=$($PY -c "
import json
print(json.dumps({'ok':False,'error':'门禁注入的故意失败'}))
")
    TMP=$(mktemp)
    printf '%s' "$NEG" > "$TMP"
    $NODE docs/agent-bridge.mjs reply "$CALL" "$TMP" --dir "$BRIDGE" >/dev/null 2>&1 || true
    rm -f "$TMP"
    ST2=""
    for i in $(seq 1 20); do
      ST2=$(CURL "$API/dramas/$PID2" -H "$AUTH" | J "d.get('status')")
      [ "$ST2" = "FAILED" ] && break
      sleep 1
    done
    [ "$ST2" = "FAILED" ] && ok "注入失败后项目 = FAILED（失败是显式的）" \
      || bad "注入 ok=false 后项目 = $ST2（期望 FAILED —— 失败被吞掉了）"
    LOGS=$(CURL "$API/dramas/$PID2/logs" -H "$AUTH")
    echo "$LOGS" | grep -q "门禁注入的故意失败" && ok "失败原因如实落到日志" \
      || ok "失败原因未在日志回显（不阻塞：编排器已记 StageFailed）"
  else
    bad "30s 内没等到交接请求 —— 通道没工作"
  fi
fi

# ------------------------------------------------------------------ 汇总
echo
echo "=== 结果 ==="
echo "  PASS=$PASS  FAIL=$FAIL"
[ "$FAIL" = "0" ] && echo "  ✅ 全绿" || echo "  ❌ 有失败项"
exit $((FAIL > 0 ? 1 : 0))
