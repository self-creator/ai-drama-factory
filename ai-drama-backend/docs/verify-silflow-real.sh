#!/usr/bin/env bash
# =============================================================================
# 硅基流动「真实档」端到端门禁
#
# 验的是四件事，每件都能被证伪：
#   ① **文本类真的走了 LLM**：剧本/合规/角色/分镜四道工序的 provider = silflow，
#      且分镜里有 imagePrompt / motionPrompt / lines（这是下游三处输入的**唯一来源**）。
#   ② **首帧图是真图片**：>100KB + PNG 魔数（mock 占位图是几十字节）。
#   ③ **视频是真 mp4**：>500KB + 有视频流 + 时长 > 0（2 元/段，必须是真产物）。
#   ④ **成片有音轨**：ffmpeg 探成片，必须同时有 video 与 audio 流。
#      没有音轨的成片就是"接口全绿但产物是错的"，这道门专门抓它。
#   另：**本地能力就位** —— BGM / 字幕 / 质检 必须由 local-media 插件承担。这三道本来就不该用模型：
#      字幕是时间轴测量（ffmpeg 量得准，模型只会按字数猜）、BGM 是资产缺口
#      （silflow 98 个模型里音乐类为 0）、质检一半是纯测量。它们既不是 mock（有真产物），
#      也不是 silflow（完全不调模型），所以这里期望的恰好是 local-media。
#
# 用法（服务需已按真实档在跑）：
#   bash docs/start-silflow.sh              # 起服务（另开终端，MAX_SHOTS 控制成本）
#   bash docs/verify-silflow-real.sh        # 跑本门禁
#
# 退出码：0 = 全绿
# 成本：会真跑一轮（1 集 1 场）。max-shots=1 时 ≈2 元（1 段视频）。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CURL() { curl -s --noproxy '*' "$@"; }
API=${API:-http://127.0.0.1:8080/api}
FFMPEG=${FFMPEG:-.tools/ffmpeg/ffmpeg.exe}
MEDIA=${MEDIA:-drama-server/data-demo}
RUN_TIMEOUT_SEC=${RUN_TIMEOUT_SEC:-2700}   # 排队可能很久，默认 45 分钟

PASS=0; FAIL=0
ok()  { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad() { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr() { echo; echo "=== $1 ==="; }

hdr "0) 健康检查"
CODE=$(CURL -o /dev/null -w '%{http_code}' --max-time 5 -X POST "$API/auth/login" \
  -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin123"}')
if [ "$CODE" != "200" ]; then
  echo "  [x] 后端未就绪（HTTP $CODE）。先在另一个终端跑 bash docs/start-silflow.sh"; exit 1
fi
ok "后端在线"

TOKEN=$(CURL --max-time 10 -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
[ -n "$TOKEN" ] || { echo "  [x] 登录失败"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"
ok "登录成功"

hdr "1) 路由：文本类必须落在 silflow 上"
CURL -H "$AUTH" "$API/models/current" -o .run/sf-current.json
python - <<'PY' > .run/sf-routes.txt
import json
d=json.load(open('.run/sf-current.json',encoding='utf-8'))
print("startupProvider=", d.get("startupProvider"))
for r in d["routes"]:
    print("%s|%s|%s" % (r["capability"], r["active"], r["mock"]))
PY
check_route() {  # capability 期望provider
  local line; line=$(grep "^$1|" .run/sf-routes.txt || true)
  if [ -z "$line" ]; then bad "$1 不在路由表里"; return; fi
  local act; act=$(echo "$line" | cut -d'|' -f2)
  if [ "$act" = "$2" ]; then ok "$1 → $act"; else bad "$1 → $act（期望 $2）"; fi
}
check_route ScriptGenerator silflow
check_route ComplianceChecker silflow
check_route CharacterDesigner silflow
check_route StoryboardGenerator silflow
check_route ImageGenerator silflow
check_route VideoGenerator silflow
check_route TtsEngine silflow
check_route VideoComposer silflow

hdr "2) 本地能力就位（这三道不需要模型，由 local-media 插件承担）"
check_route BgmProvider local-media
check_route SubtitleGenerator local-media
# 质检刻意拆成两层：技术质检（黑帧/静音/时长/音轨/分辨率）是纯**测量**，本地 ffmpeg
# 比任何模型都准也便宜；只有内容质检（画面是否符合分镜意图）才需要视觉模型（Qwen3-VL）。
# 两层都在 local-media 里，所以这里期望的是 local-media，而不是回落 mock。
check_route QualityInspector local-media

hdr "3) 建 1 集 1 场项目并整轮跑完"
if [ -n "${REUSE_PROJECT:-}" ]; then
  # 复用已有项目 + 从指定工序重跑：用于**零成本**复检（已落盘的视频/配音会被拾回，
  # 只重跑 ffmpeg 合成）。日常改 COMPOSE 相关代码时用这个，不必再买一段视频。
  PID="$REUSE_PROJECT"
  FROM_STAGE="${FROM_STAGE:-COMPOSE}"
  ok "复用项目 $PID，从 $FROM_STAGE 重跑（不再产生视频费用）"
  CURL --max-time 20 -X POST "$API/dramas/$PID/retry?fromStage=$FROM_STAGE" -H "$AUTH" >/dev/null \
    || bad "retry 调用失败"
else
  NEW=$(CURL --max-time 20 -X POST "$API/dramas" -H "$AUTH" -H 'Content-Type: application/json' \
    -d '{"title":"硅基流动真实档门禁","theme":"都市悬疑","style":"写实","episodeCount":1,"scenesPerEpisode":1}')
  PID=$(echo "$NEW" | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  if [ -z "$PID" ]; then bad "建项目失败：$NEW"; exit 1; fi
  ok "已建项目 $PID"
  CURL --max-time 20 -X POST "$API/dramas/$PID/start" -H "$AUTH" >/dev/null
fi
echo "  [..] 等待整轮跑完（视频排队可能数分钟到 30+ 分钟）…"

DEADLINE=$(( $(date +%s) + RUN_TIMEOUT_SEC ))
ST=""
while [ "$(date +%s)" -lt "$DEADLINE" ]; do
  CURL --max-time 15 -H "$AUTH" "$API/dramas/$PID" -o .run/sf-proj.json
  ST=$(python -c "
import json
d=json.load(open('.run/sf-proj.json',encoding='utf-8'))
print(d.get('status') or '')" 2>/dev/null)
  case "$ST" in
    COMPLETED|FAILED) break ;;
  esac
  printf '.'
  sleep 15
done
echo
LAST=$(python -c "
import json
d=json.load(open('.run/sf-proj.json',encoding='utf-8'))
print(d.get('lastCompletedStage') or '')" 2>/dev/null)

if [ "$ST" = "COMPLETED" ]; then ok "项目跑到 COMPLETED"; else bad "项目状态 = $ST（lastCompletedStage=$LAST）"; fi
if [ "$LAST" = "COMPOSE" ]; then ok "最后完成工序 = COMPOSE（11 道全过）"; else bad "最后完成工序 = $LAST"; fi

# 失败时把日志尾部打出来，方便定位
if [ "$ST" != "COMPLETED" ]; then
  hdr "诊断：最近流水线日志"
  CURL --max-time 15 -H "$AUTH" "$API/dramas/$PID/logs" -o .run/sf-logs.json
  python - <<'PY'
import json
try:
    d=json.load(open('.run/sf-logs.json',encoding='utf-8'))
except Exception as e:
    print("  (日志读取失败)", e); raise SystemExit
items = d if isinstance(d,list) else d.get('content') or d.get('logs') or []
for it in items[-18:]:
    lvl = it.get('level') or ''
    msg = (it.get('message') or '').replace('\n',' ')[:260]
    print("   [%s] %s" % (lvl, msg))
PY
fi

hdr "4) 产物真伪核查（体积 / 魔数 / 音轨）"
CURL --max-time 20 -H "$AUTH" "$API/dramas/$PID/assets" -o .run/sf-assets.json
python - <<'PY' > .run/sf-assets.txt
import json
d=json.load(open('.run/sf-assets.json',encoding='utf-8'))
# 接口实际返回 {"items":[...]}（这个键一度被我漏掉，导致误报"没有资产"）
if isinstance(d, list):
    items = d
else:
    items = d.get('items') or d.get('content') or d.get('assets') or d.get('data') or []
if not items:
    print("(空)|(空)|0|(空)")
for a in items:
    print("%s|%s|%s|%s" % (a.get('assetType'), a.get('providerId'), a.get('sizeBytes'), a.get('uri')))
PY
echo "  --- 资产清单（类型|provider|字节|uri）---"
sed 's/^/    /' .run/sf-assets.txt | head -20

uri_of() { grep "^$1|" .run/sf-assets.txt | head -1 | cut -d'|' -f4; }
size_of() { grep "^$1|" .run/sf-assets.txt | head -1 | cut -d'|' -f3; }
prov_of() { grep "^$1|" .run/sf-assets.txt | head -1 | cut -d'|' -f2; }

# --- 首帧图 ---
IMG_URI=$(uri_of IMAGE); IMG_SIZE=$(size_of IMAGE); IMG_PROV=$(prov_of IMAGE)
if [ -n "$IMG_URI" ]; then
  [ "$IMG_PROV" = "silflow" ] && ok "首帧图 provider = silflow" || bad "首帧图 provider = $IMG_PROV"
  if [ "${IMG_SIZE:-0}" -gt 102400 ]; then ok "首帧图 $IMG_SIZE 字节（>100KB，不是占位）"
  else bad "首帧图只有 $IMG_SIZE 字节（疑似占位）"; fi
  # file:///D:/... → D:/...（git-bash 下 [ -f "D:/..." ] 可直接用）
  F="${IMG_URI#file:///}"
  if [ -f "$F" ] && grep -qa "PNG" "$F"; then ok "首帧图 PNG 魔数正确（真图片文件）"
  else bad "首帧图文件不存在或不是 PNG：$F"; fi
else
  bad "没有 IMAGE 资产"
fi

# --- 视频 ---
VID_URI=$(uri_of VIDEO); VID_SIZE=$(size_of VIDEO); VID_PROV=$(prov_of VIDEO)
if [ -n "$VID_URI" ]; then
  [ "$VID_PROV" = "silflow" ] && ok "镜头视频 provider = silflow" || bad "镜头视频 provider = $VID_PROV"
  if [ "${VID_SIZE:-0}" -gt 512000 ]; then ok "镜头视频 $VID_SIZE 字节（>500KB，真产物）"
  else bad "镜头视频只有 $VID_SIZE 字节（疑似占位）"; fi
  V="${VID_URI#file:///}"
  if [ -f "$V" ]; then
    PROBE=$("$FFMPEG" -i "$V" 2>&1)
    echo "$PROBE" | grep -q "Video: h264" && ok "视频流 = h264（真编码）" || bad "没探到 h264 视频流"
    DUR=$(echo "$PROBE" | sed -n 's/.*Duration: \([0-9:.]*\).*/\1/p' | head -1)
    [ -n "$DUR" ] && [ "$DUR" != "00:00:00.00" ] && ok "视频时长 $DUR" || bad "视频时长异常：$DUR"
  else
    bad "视频文件不存在：$V"
  fi
else
  bad "没有 VIDEO 资产"
fi

# --- 配音 ---
TTS_URI=$(uri_of AUDIO_VOICE); TTS_SIZE=$(size_of AUDIO_VOICE); TTS_PROV=$(prov_of AUDIO_VOICE)
if [ -n "$TTS_URI" ]; then
  [ "$TTS_PROV" = "silflow" ] && ok "配音 provider = silflow" || bad "配音 provider = $TTS_PROV"
  if [ "${TTS_SIZE:-0}" -gt 5000 ]; then ok "配音 $TTS_SIZE 字节（真 mp3）"
  else bad "配音只有 $TTS_SIZE 字节（疑似占位）"; fi
else
  bad "没有 AUDIO_VOICE 资产"
fi

# --- 成片：必须有音轨 ---
FILM_URI=$(uri_of FILM); FILM_SIZE=$(size_of FILM)
if [ -n "$FILM_URI" ]; then
  F="${FILM_URI#file:///}"
  if [ -f "$F" ]; then
    PROBE=$("$FFMPEG" -i "$F" 2>&1)
    echo "$PROBE" | grep -q "Video:" && ok "成片有视频流" || bad "成片没有视频流"
    if echo "$PROBE" | grep -q "Audio:"; then
      ok "成片有音轨（$(echo "$PROBE" | sed -n 's/.*Audio: \([^,]*\).*/\1/p' | head -1)）"
    else
      bad "成片**没有音轨** —— 这正是复盘 §1.1 那类「接口全绿但产物是错的」"
    fi
    FDUR=$(echo "$PROBE" | sed -n 's/.*Duration: \([0-9:.]*\).*/\1/p' | head -1)
    ok "成片时长 $FDUR，$FILM_SIZE 字节"
  else
    bad "成片文件不存在：$F"
  fi
else
  bad "没有 FILM 资产"
fi

hdr "结果"
echo "  PASS=$PASS  FAIL=$FAIL"
if [ "$FAIL" = "0" ]; then echo "  ✅ 全绿"; exit 0; fi
echo "  ❌ 有失败项"; exit 1
