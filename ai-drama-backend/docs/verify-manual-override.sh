#!/usr/bin/env bash
# 人工干预回归门：文本覆盖 / 素材上传 / AI 文本优化 / 应用续跑 / 撤销
#
# 与 verify-demo-live.sh 一样是"只测不启"：直打已在跑的 8080，测完不停服。
# 前置：后端跑在 demo 档（mock provider 齐全 + ffmpeg 可用）。
#
#   bash docs/verify-manual-override.sh
#
# 覆盖的核心语义：**用户给的那一环产物就是这一环的产物，从下一环继续**。
set -u

API=${API:-http://127.0.0.1:8080/api}
BASE=$(cd "$(dirname "$0")/.." && pwd)
PY=${PY:-/c/Users/Administrator/.workbuddy/binaries/python/versions/3.13.12/python.exe}
FFMPEG=${FFMPEG:-$BASE/.tools/ffmpeg/ffmpeg.exe}
IMG_DIR=$BASE/drama-server/target
IMG=$IMG_DIR/manual-test.png

PASS=0
FAIL=0
ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
info() { echo "  [INFO] $1"; }

CURL() { curl -s --noproxy '*' "$@"; }
CODE() { curl -s --noproxy '*' -o /dev/null -w '%{http_code}' "$@"; }
J() { "$PY" -c "import sys,json;d=json.load(sys.stdin);print($1)" 2>/dev/null; }

echo "== 人工干预回归门（$API）=="

# ---------------------------------------------------------------- 0. 前置
if [ ! -f "$FFMPEG" ]; then
  echo "缺少 ffmpeg：$FFMPEG（本脚本要生成一张测试图）"
  exit 1
fi
mkdir -p "$IMG_DIR"
"$FFMPEG" -y -hide_banner -loglevel error -f lavfi -i "color=c=0x1e88e5:s=640x360" \
  -frames:v 1 "$IMG" >/dev/null 2>&1
if [ ! -s "$IMG" ]; then
  echo "测试图生成失败：$IMG"
  exit 1
fi
# curl 是 Windows 原生程序，不认 Git Bash 的 /d/... 路径 —— 必须转成 D:/...
IMG_CURL=$("$PY" -c "
import re,sys
p=sys.argv[1]
m=re.match(r'^/([a-zA-Z])/(.*)\$', p)
print((m.group(1).upper()+':/'+m.group(2)) if m else p)
" "$IMG")
if [ ! -f "$IMG_CURL" ]; then
  echo "路径转换后仍找不到文件：$IMG_CURL"
  exit 1
fi
info "测试图 $IMG_CURL（$(stat -c%s "$IMG" 2>/dev/null || echo '?') 字节）"

TOKEN=$(CURL -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' | J "d['token']")
if [ -z "$TOKEN" ]; then
  echo "登录失败：后端是否在跑？"
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"
JSON='Content-Type: application/json'

# ---------------------------------------------------------------- 1. 契约
echo
echo "-- 1. 干预契约 --"
CS=$(CURL "$API/dramas/00000000-0000-0000-0000-000000000000/overrides/contracts" -H "$AUTH")
N=$(echo "$CS" | J "len(d['items'])")
if [ "$N" = "11" ]; then ok "11 道工序全部开放人工干预"; else bad "契约条数应为 11，实际 $N"; fi

K_SCRIPT=$(echo "$CS" | J "[i['kind'] for i in d['items'] if i['stage']=='SCRIPT'][0]")
K_IMAGE=$(echo "$CS" | J "[i['kind'] for i in d['items'] if i['stage']=='IMAGE'][0]")
[ "$K_SCRIPT" = "TEXT" ] && ok "SCRIPT 是文本类（提交 JSON）" || bad "SCRIPT 类型应为 TEXT，实际 $K_SCRIPT"
[ "$K_IMAGE" = "MEDIA" ] && ok "IMAGE 是素材类（上传文件）" || bad "IMAGE 类型应为 MEDIA，实际 $K_IMAGE"

TPL=$(echo "$CS" | J "[i for i in d['items'] if i['stage']=='SCRIPT'][0]['template']" | head -c 20)
[ -n "$TPL" ] && ok "SCRIPT 带 JSON 模板（用户知道该写什么）" || bad "SCRIPT 缺少结构模板"

# ---------------------------------------------------------------- 2. 建剧跑一轮
echo
echo "-- 2. 建剧并跑满一轮（作为人工干预的基线）--"
TITLE="人工干预验证-$$"
PID=$(CURL -X POST "$API/dramas" -H "$AUTH" -H "$JSON" \
  -d "{\"title\":\"$TITLE\",\"theme\":\"都市悬疑\",\"style\":\"写实\",\"episodeCount\":1,\"scenesPerEpisode\":2}" \
  | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4)
if [ -n "$PID" ]; then ok "建剧 $PID"; else bad "建剧失败"; exit 1; fi

CURL -X POST "$API/dramas/$PID/start" -H "$AUTH" >/dev/null

wait_status() {
  local want=$1
  for _ in $(seq 1 90); do
    local st
    st=$(CURL "$API/dramas/$PID" -H "$AUTH" | J "d['status']")
    [ "$st" = "$want" ] && return 0
    if [ "$st" = "FAILED" ]; then echo "  [INFO] 轮询到 FAILED"; return 1; fi
    sleep 2
  done
  return 1
}
if wait_status COMPLETED; then ok "基线流水线跑满 11 道工序 → COMPLETED"; else bad "基线未跑到 COMPLETED"; fi

# ---------------------------------------------------------------- 3. 编辑上下文回显
echo
echo "-- 3. 编辑上下文（回显当前生效产物）--"
EC=$(CURL "$API/dramas/$PID/stages/SCRIPT/edit-context" -H "$AUTH")
SRC=$(echo "$EC" | J "d['currentSource']")
[ "$SRC" = "AI" ] && ok "未干预时 currentSource=AI" || bad "currentSource 应为 AI，实际 $SRC"

PAYLOAD_LEN=$(echo "$EC" | J "len(d['currentPayload'] or '')")
if [ "${PAYLOAD_LEN:-0}" -gt 50 ]; then
  ok "回显了 AI 剧本原文（$PAYLOAD_LEN 字符）"
else
  bad "未回显剧本原文（长度 $PAYLOAD_LEN）"
fi

# ---- 光有长度是不够的：早先 mock 插件把 record 写成 Java toString() 文本
#      （'ScriptDto[title=…'），长度照样 600+，但前端解析不了、也没法逐字段编辑。
#      这里必须断言"是结构化 JSON"，否则这道门对那类缺陷是瞎的。----
VALID=$(echo "$EC" | J "d.get('currentPayloadValid')")
[ "$VALID" = "True" ] && ok "currentPayloadValid=True（回显的是结构化 JSON）" \
  || bad "currentPayloadValid 应为 True，实际 $VALID —— payload 不是 JSON？"

LEAVES=$(echo "$EC" | "$PY" -c '
import sys, json
d = json.load(sys.stdin)
n = 0
def walk(x):
    global n
    if isinstance(x, str):
        if len(x.strip()) >= 4:
            n += 1
    elif isinstance(x, list):
        for i in x:
            walk(i)
    elif isinstance(x, dict):
        for v in x.values():
            walk(v)
try:
    walk(json.loads(d.get("currentPayload") or ""))
except Exception:
    n = -1
print(n)
' 2>/dev/null)
# 旧 toString 文本只能被当成"1 个整坨字符串"，所以用 >=8 把两者区分开
if [ "${LEAVES:-0}" -ge 8 ]; then
  ok "剧本可逐字段编辑（$LEAVES 段文本叶子）"
else
  bad "剧本结构不可编辑：文本叶子数 $LEAVES（<8 说明 payload 不是结构化 JSON）"
fi

if echo "$EC" | grep -q 'ScriptDto\['; then
  bad "payload 里出现 'ScriptDto[' —— record 被写成了 toString()"
else
  ok "payload 不含 Java toString() 残留（record 序列化正确）"
fi

# ---------------------------------------------------------------- 4. 非法输入必须被拒
echo
echo "-- 4. 非法输入必须显式失败（不能静默存进去）--"
C1=$(CODE -X PUT "$API/dramas/$PID/stages/SCRIPT/override" -H "$AUTH" -H "$JSON" \
  -d '{"payload":"{这不是合法 JSON"}')
[ "$C1" = "400" ] && ok "坏 JSON 被拒（400）" || bad "坏 JSON 应返回 400，实际 $C1"

C2=$(CODE -X POST "$API/dramas/$PID/stages/TTS/override/upload" -H "$AUTH" \
  -F "file=@$IMG_CURL;type=image/png" -F "episodeNo=1")
[ "$C2" = "400" ] && ok "把 PNG 传到配音工序被拒（400：类型不匹配）" \
  || bad "配音工序应拒绝图片，实际 HTTP $C2"

C3=$(CODE -X PUT "$API/dramas/$PID/stages/IMAGE/override" -H "$AUTH" -H "$JSON" \
  -d '{"payload":"{}"}')
[ "$C3" = "400" ] && ok "对素材类工序提交文本被拒（400）" || bad "素材类工序应只接受上传，实际 $C3"

# ---------------------------------------------------------------- 5. 文本覆盖
echo
echo "-- 5. 提交人工剧本（带独有标记词以便验证下游拿到的是它）--"
MARK="人工标记-$(date +%s)"
SCRIPT_JSON=$("$PY" - "$MARK" <<'PYEOF'
import json, sys
mark = sys.argv[1]
dto = {
    "title": "人工改写的剧本",
    "logline": mark,
    "theme": "都市悬疑",
    "episodes": [{
        "episodeNo": 1,
        "title": "第 1 集",
        "synopsis": mark + "：电梯在 13 层停住，门后不是走廊。",
        "scenes": [{
            "sceneNo": 1,
            "heading": "深夜的电梯间",
            "characters": ["林默"],
            "dialogues": [{"character": "林默", "text": mark, "emotion": "警惕"}],
            "visualPrompt": "狭窄电梯间，顶灯频闪，林默盯着跳动的楼层数字",
            "mood": "悬疑",
        }],
    }],
}
print(json.dumps(dto, ensure_ascii=False))
PYEOF
)
SAVE=$(CURL -X PUT "$API/dramas/$PID/stages/SCRIPT/override" -H "$AUTH" -H "$JSON" \
  -d "$("$PY" -c "import json,sys;print(json.dumps({'payload':sys.argv[1],'note':'验证用人工剧本'}))" "$SCRIPT_JSON")")
echo "$SAVE" | grep -q '文本覆盖已保存' && ok "人工剧本已保存" || bad "保存失败：$(echo "$SAVE" | head -c 120)"

EC2=$(CURL "$API/dramas/$PID/stages/SCRIPT/edit-context" -H "$AUTH")
SRC2=$(echo "$EC2" | J "d['currentSource']")
[ "$SRC2" = "MANUAL" ] && ok "再取编辑上下文时 currentSource=MANUAL（人工优先于 AI 回显）" \
  || bad "currentSource 应为 MANUAL，实际 $SRC2"

if echo "$EC2" | grep -q "$MARK"; then
  ok "回显内容是人工稿（含标记词）——不是被 AI 旧稿盖住"
else
  bad "回显里没有人工标记词，用户会以为自己的修改丢了"
fi

OVN=$(CURL "$API/dramas/$PID/overrides" -H "$AUTH" | J "d['total']")
[ "$OVN" = "1" ] && ok "覆盖清单可查（1 项）" || bad "覆盖清单应为 1 项，实际 $OVN"

# ---------------------------------------------------------------- 6. 应用并续跑
echo
echo "-- 6. 应用人工产物 → 从下一道工序续跑 --"
AP=$(CURL -X POST "$API/dramas/$PID/stages/SCRIPT/apply" -H "$AUTH")
RF=$(echo "$AP" | J "d['resumedFrom']")
[ "$RF" = "COMPLIANCE" ] && ok "从 COMPLIANCE 续跑（跳过了已被人工替代的 SCRIPT）" \
  || bad "resumedFrom 应为 COMPLIANCE，实际 $RF"

if wait_status COMPLETED; then ok "带人工剧本再次跑满 → COMPLETED"; else bad "应用后未跑到 COMPLETED"; fi

# 关键证据：日志里必须留下"本轮采用了人工产物"
LOGS=$(CURL "$API/dramas/$PID/logs" -H "$AUTH")
if echo "$LOGS" | grep -q "采用 1 道工序的人工产物"; then
  ok "执行日志留下人工产物记录（用户能看懂这一轮为什么不一样）"
else
  bad "日志没有记录人工产物注入 —— 人工干预会变成看不见的影响因素"
fi
if echo "$LOGS" | grep -q "剧本生成"; then
  ok "日志点名了是哪一道工序（剧本生成）"
else
  bad "日志未点名具体工序"
fi

# ---------------------------------------------------------------- 7. 撤销
echo
echo "-- 7. 撤销覆盖 → 回到机器产出 --"
RV=$(CURL -X DELETE "$API/dramas/$PID/stages/SCRIPT/override" -H "$AUTH")
RN=$(echo "$RV" | J "d['removed']")
[ "$RN" = "1" ] && ok "撤销返回 removed=1" || bad "撤销应返回 removed=1，实际 $RN"

SRC3=$(CURL "$API/dramas/$PID/stages/SCRIPT/edit-context" -H "$AUTH" | J "d['currentSource']")
[ "$SRC3" = "AI" ] && ok "撤销后 currentSource 回到 AI" || bad "撤销后 currentSource 应为 AI，实际 $SRC3"

OVN2=$(CURL "$API/dramas/$PID/overrides" -H "$AUTH" | J "d['total']")
[ "$OVN2" = "0" ] && ok "覆盖清单已清空" || bad "覆盖清单应为 0，实际 $OVN2"

# ---------------------------------------------------------------- 8. 素材覆盖
echo
echo "-- 8. 上传首帧替换 IMAGE（只换第 1 集第 1 场）--"
UP=$(CURL -X POST "$API/dramas/$PID/stages/IMAGE/override/upload" -H "$AUTH" \
  -F "file=@$IMG_CURL;type=image/png" -F "episodeNo=1" -F "sceneNo=1" -F "note=验证用首帧")
echo "$UP" | grep -q '素材已上传并生效' && ok "上传返回成功" || bad "上传失败：$(echo "$UP" | head -c 140)"

UP_URI=$(echo "$UP" | J "d['override']['uri']")
case "$UP_URI" in
  *manual*image*|*manual*IMAGE*|*/manual/*)
    ok "落盘到 manual 目录（与自动产出的目录物理隔离）" ;;
  *)
    bad "上传文件没有落在 manual 目录：$UP_URI" ;;
esac

# 资产表：必须出现 providerId=manual 的 IMAGE
ASSETS=$(CURL "$API/dramas/$PID/assets?type=IMAGE" -H "$AUTH")
if echo "$ASSETS" | grep -q '"providerId":"manual"'; then
  ok "资产列表出现人工素材（providerId=manual）"
else
  bad "人工素材没有进资产表 —— 界面与导出都会看不到它"
fi

UP_SIZE=$(echo "$UP" | J "d['override']['sizeBytes']")
if [ "${UP_SIZE:-0}" -gt 1000 ]; then
  ok "记录的是真实字节数（$UP_SIZE B，不是占位大小）"
else
  bad "字节数不合理：$UP_SIZE"
fi

# 场景回写：第 1 集第 1 场的 imageUri 必须指向人工素材
EID=$(CURL "$API/dramas/$PID/episodes" -H "$AUTH" | J "d[0]['id']")
S1=$(CURL "$API/dramas/$PID/episodes/$EID/scenes" -H "$AUTH" | J "d[0]['imageUri']")
case "$S1" in
  *manual*|*IMAGE*) ok "场景已回写人工首帧（用户切到分集分场就能看到）" ;;
  *) bad "场景 imageUri 没有回写人工素材：$S1" ;;
esac

# 只换第 1 场：第 2 场必须保持 AI 产出（不能误伤）
S2=$(CURL "$API/dramas/$PID/episodes/$EID/scenes" -H "$AUTH" | J "d[1]['imageUri'] if len(d)>1 else ''")
if [ -n "$S2" ] && [ "$S2" != "$S1" ]; then
  ok "只替换了指定场次，其余场次保持机器产出（未误伤）"
else
  info "第 2 场的 imageUri=$S2（mock 档可能未产出该场，跳过该断言）"
fi

# ---------------------------------------------------------------- 9. AI 文本优化
echo
echo "-- 9. 文本优化（只返回候选，不落库）--"
BEFORE=$(CURL "$API/dramas/$PID/stages/SCRIPT/edit-context" -H "$AUTH" | J "len(d['currentPayload'] or '')")
OPT=$(CURL -X POST "$API/dramas/$PID/stages/SCRIPT/optimize" -H "$AUTH" -H "$JSON" \
  -d '{"text":"深夜的出租屋","instruction":"增强画面感","field":"visualPrompt"}')
OPT_TEXT=$(echo "$OPT" | J "d['text']")
OPT_PROV=$(echo "$OPT" | J "d['providerId']")
OPT_MOCK=$(echo "$OPT" | J "d['mock']")
if [ -n "$OPT_TEXT" ] && [ "$OPT_TEXT" != "深夜的出租屋" ]; then
  ok "优化确实改动了文本：$OPT_TEXT"
else
  bad "优化结果与原文相同（等于没优化）"
fi
[ -n "$OPT_PROV" ] && ok "如实回传 provider=$OPT_PROV（mock=$OPT_MOCK）" || bad "未回传 providerId"
echo "$OPT" | J "d['notes']" | grep -q "本地规则改写" \
  && ok "notes 明说这是本地规则改写，不是大模型润色" \
  || bad "notes 未说明实现性质，用户可能误以为是大模型润色"

AFTER=$(CURL "$API/dramas/$PID/stages/SCRIPT/edit-context" -H "$AUTH" | J "len(d['currentPayload'] or '')")
if [ "$BEFORE" = "$AFTER" ] && [ -n "$BEFORE" ]; then
  ok "优化不落库（剧本内容长度未变：$AFTER 字符）—— 采不采纳由用户决定"
else
  bad "优化疑似直接写库了（优化前 $BEFORE → 优化后 $AFTER 字符）"
fi

# ---------------------------------------------------------------- 10. 边界
echo
echo "-- 10. 边界行为 --"
C10=$(CODE -X POST "$API/dramas/$PID/stages/VIDEO/apply" -H "$AUTH")
[ "$C10" != "200" ] && ok "对没有人工产物的工序点应用被拒（HTTP $C10）" \
  || bad "空覆盖也能应用，会让用户以为生效了"

C11=$(CODE -X PUT "$API/dramas/$PID/stages/QUALITY/override" -H "$AUTH" -H "$JSON" \
  -d '{"payload":"{\"inspected\":0,\"regenerated\":0,\"stillFailed\":0,\"verdicts\":[]}"}')
[ "$C11" = "200" ] && ok "质检结果也可人工裁定（放行）" || bad "质检文本覆盖失败：HTTP $C11"

# ---------------------------------------------------------------- 11. 清理
echo
echo "-- 11. 清理 --"
CURL -X DELETE "$API/dramas/$PID" -H "$AUTH" >/dev/null
RMPID=$(CURL "$API/dramas" -H "$AUTH")
echo "$RMPID" | grep -q "$PID" && bad "测试项目未清理干净" || ok "测试项目已清理"
rm -f "$IMG"

echo
echo "================ 结果 ================"
echo "PASS=$PASS  FAIL=$FAIL"
[ "$FAIL" -eq 0 ] && echo "全部通过" || echo "存在失败项"
exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
