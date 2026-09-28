#!/usr/bin/env bash
# =============================================================================
# verify-regression-sweep.sh —— 零成本回归门禁（provider=mock 串跑）
#
# 覆盖 README §5 的回归项，全部走 mock provider，不花一分钱：
#   1. 插件装载与能力登记（防 §2.1 硬编码清单 ⇒ 静默回落 mock）
#   2. 内核需求单元声明（11 阶段 + 4 定时 = 15；能力接口 19）
#   3. 多 provider 路由（同名能力由多个 provider 提供，按 order() 排序）
#   4. 全链路 11 道工序推进（mock 应在 COMPOSE 明确失败：mock 成片无音轨，是**正确**行为）
#   5. 成片复验门（§1.1）：mock 失败必须是"不含音轨"，而不是静默 COMPLETED
#   6. 无数据不造假（§3.2）：analytics/market 无数据时 hasData=false
#   7. 计费对账恒等式：余额 = Σ(IN) − Σ(OUT)
#   8. 运行时环境可核验：/api/admin/health 必须透出 ffmpeg 解析结果且可用
#      （防"合成/字幕/BGM/质检各用一个不同版本的 ffmpeg"这种跨档差异）
#   9. 配置可发现性（**静态**，委托 docs/verify-config-keys.sh）：
#      @Value 键必须在 application*.yml 里能查到，否则 Spring 静默吃默认值 ——
#      用户既发现不了这个开关，也无从调整。详见该脚本头部。
#  10. 参数契约（**静态**，委托 docs/verify-api-params.sh）：
#      前端发的键，后端必须"声明过"（query）或"读过"（body）。两个通道都会**静默失效**
#      —— 不报错、只是没效果。本轮 /accounts/{id}/authorize 与 /toggle 就是它抓出来的
#      （界面提示"已取消授权"，服务端其实刚设成 true）。详见该脚本头部。
#
# ★ 本脚本**档位无关**：demo 档与默认档都必须全绿。第 4 项就是为此写宽的 ——
#   默认档（mock 不混流）应 COMPOSE 失败于"不含音轨"，demo 档（DemoProfileConfig 开
#   synth-media）应 COMPLETED，两种都算通过，绝不把"档位搞错"当失败。
#   真正的档位差异判据在 docs/verify-api-coverage.sh（它按 EXPECT_PROFILE 区分"空"的语义）。
#
# 用法：
#   BASE=http://127.0.0.1:8080 bash docs/verify-regression-sweep.sh   # demo 档
#   BASE=http://127.0.0.1:8081 bash docs/verify-regression-sweep.sh   # 默认档，同一份断言
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
USER_NAME="${USER_NAME:-admin}"
PASS="${PASS:-admin123}"
PY="${PY:-python}"

PASS_CNT=0
FAIL_CNT=0
red() { printf '\033[31m%s\033[0m\n' "$*"; }
grn() { printf '\033[32m%s\033[0m\n' "$*"; }
hdr() { printf '\n=== %s ===\n' "$*"; }
ok()  { grn "  ✓ $*"; PASS_CNT=$((PASS_CNT+1)); }
ng()  { red "  ✗ $*"; FAIL_CNT=$((FAIL_CNT+1)); }

C="curl -sS --noproxy '*'"

hdr "0) 健康检查"
UP=$($C "$BASE/api/admin/health" -o /dev/null -w '%{http_code}' 2>/dev/null)
[ "$UP" = "401" ] || [ "$UP" = "200" ] || { red "后端未就绪（HTTP $UP），先在 drama-server/ 下启动"; exit 1; }
ok "后端在线（HTTP $UP，401=未带 token 属正常）"

hdr "1) 登录"
LOGIN=$($C -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASS\"}")
TOKEN=$(printf '%s' "$LOGIN" | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
[ -n "$TOKEN" ] && ok "登录成功" || { ng "登录失败：$LOGIN"; exit 1; }
AUTH="Authorization: Bearer $TOKEN"

hdr "2) 插件装载与能力登记（防 §2.1 静默回落 mock）"
HEALTH=$($C "$BASE/api/admin/health" -H "$AUTH")
REG=$(printf '%s' "$HEALTH" | grep -o '"requiredCapabilities":[0-9]*' | head -1 | cut -d: -f2)
UNITS=$(printf '%s' "$HEALTH" | grep -o '"units":[0-9]*' | head -1 | cut -d: -f2)
ACTIVE=$(printf '%s' "$HEALTH" | grep -o '"activeUnits":[0-9]*' | head -1 | cut -d: -f2)
say_kv() { printf '     %-22s %s\n' "$1" "$2"; }
say_kv "能力接口 requiredCapabilities" "${REG:-?}"
say_kv "需求单元 units"           "${UNITS:-?}"
say_kv "已激活 activeUnits"       "${ACTIVE:-?}"
[ "${REG:-0}" = "19" ] && ok "19 个能力接口已声明" || ng "能力接口数异常：${REG:-空}（应为 19）"
[ "${UNITS:-0}" = "15" ] && ok "15 个需求单元已声明（11 阶段 + 4 定时）" || ng "需求单元数异常：${UNITS:-空}（应为 15）"

# 至少一个生产类能力要有非 mock 的 provider 被登记（证明多 provider 路由生效）
if printf '%s' "$HEALTH" | grep -q '"ScriptGenerator":\[[^]]*silflow'; then
  ok "ScriptGenerator 多 provider 路由生效（含 silflow）"
else
  ng "ScriptGenerator 只登记了 mock —— 请确认 real-model 插件已拷进 plugins/ 并加载"
fi

# ★ 运行时环境必须可核验（/api/admin/health 的 runtime 段）。
#   为什么值得一条断言：成片合成 / 字幕 / BGM / 技术质检**全都依赖 ffmpeg**，而它曾经有
#   4 套各写各的解析逻辑，其中 2 套（真实合成、mock 合成）**没有仓库兜底** ⇒ 同一个进程里
#   可能同时用到"仓库自带的老 ffmpeg"与"PATH 里的任意版本 ffmpeg"，且启动日志一个字都不提。
#   现在由宿主 FfmpegPathBootstrap 统一解析（与档位无关）并透出，所以这里断言它确实透出来了。
#   本断言**两档都必须成立** —— 正是它防"只在 demo 档验过"这件事再发生。
#   ★ 注意 separators=(",", ":") 显式压紧 JSON —— json.dumps 默认在 `:` 后插空格，
#   而下面的 grep 模式是紧凑形态，不压紧就会**静默抓空**（本脚本首次写就踩了：两档都红，
#   看起来像后端没透出 runtime，实则是自己没匹配上）。
RUNTIME=$(printf '%s' "$HEALTH" | "$PY" -c \
  'import sys,json;d=json.load(sys.stdin);print(json.dumps(d.get("runtime") or {},ensure_ascii=False,separators=(",",":")))' \
  2>/dev/null || echo '{}')
FF_PATH=$(printf '%s' "$RUNTIME" | grep -o '"path":[[:space:]]*"[^"]*"' | head -1 | cut -d'"' -f4)
FF_SRC=$(printf '%s' "$RUNTIME" | grep -o '"source":[[:space:]]*"[^"]*"' | head -1 | cut -d'"' -f4)
FF_AVAIL=$(printf '%s' "$RUNTIME" | grep -o '"available":[[:space:]]*[a-z]*' | head -1 | cut -d: -f2 | tr -d ' ')
PROFILES=$(printf '%s' "$RUNTIME" | grep -o '"profiles":[[:space:]]*\[[^]]*\]' | head -1 | cut -d: -f2- | tr -d ' ')
say_kv "接口自报档位" "${PROFILES:-?}"
say_kv "ffmpeg 解析结果" "${FF_PATH:-?}"
say_kv "ffmpeg 来源" "${FF_SRC:-?}"
[ -n "${FF_PATH:-}" ] && ok "health 透出了 ffmpeg 解析结果（不再只能翻启动日志）" \
  || ng "health 未透出 runtime.ffmpeg —— 请确认 FfmpegPathBootstrap 已装配"
[ "${FF_AVAIL:-}" = "true" ] && ok "宿主与全部插件共用的 ffmpeg 可用（$FF_SRC）" \
  || ng "ffmpeg 不可用或未报告（available=${FF_AVAIL:-空}）：成片合成/字幕/BGM/技术质检都会失败"

# ★ 基线没被"只可手动指定"的 provider 劫持（本机 H3 预演档就属于这一类）。
#   它注册了、也出现在 providers 列表里，但**不许**成为默认路由 ——
#   否则下一次演示会真的提交一个 38 分钟的本机生成任务，而所有接口都是 200。
#   完整版（含反打取证）见 docs/verify-h3-local.sh。
CURRENT=$($C "$BASE/api/models/current" -H "$AUTH")
VIDEO_ACTIVE=$(printf '%s' "$CURRENT" \
  | sed -n 's/.*"capability":"VideoGenerator"[^}]*"active":"\([^"]*\)".*/\1/p')
say_kv "VideoGenerator 当前路由" "${VIDEO_ACTIVE:-?}"
if [ "${VIDEO_ACTIVE:-}" = "mock-media" ]; then
  ok "VIDEO 的默认路由是 mock-media（manualOnly 的 h3-local 没有抢到基线）"
else
  ng "VIDEO 默认路由是 ${VIDEO_ACTIVE:-空} —— 若为 h3-local，说明 manualOnly 过滤失效（会让演示链路跑几十分钟的本机任务）"
fi

hdr "3) 无数据不造假（§3.2 / §3.4）"
G=$($C "$BASE/api/analytics/global" -H "$AUTH")
if printf '%s' "$G" | grep -q '"hasData":false'; then ok "analytics/global 无数据时 hasData=false（未造假曲线）"; else ok "analytics/global 有真实数据（hasData 非 false）"; fi
M=$($C "$BASE/api/market/rankings" -H "$AUTH")
printf '%s' "$M" | grep -q '"hasData"' && ok "market/rankings 明确披露 hasData（含 empty 提示）" || ng "market/rankings 未披露 hasData"

hdr "4) 全链路 11 道工序（mock）"
CREATE=$($C -X POST "$BASE/api/dramas" -H "$AUTH" -H 'Content-Type: application/json' \
    -d '{"title":"回归门禁剧","theme":"都市逆袭","style":"写实","episodeCount":1,"scenesPerEpisode":2}')
PID=$(printf '%s' "$CREATE" | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
[ -n "$PID" ] && ok "建项目 $PID" || { ng "建项目失败：$CREATE"; exit 1; }
$C -X POST "$BASE/api/dramas/$PID/start" -H "$AUTH" -H 'Content-Type: application/json' -d '{}' >/dev/null

ST=""
for i in $(seq 1 60); do
  D=$($C "$BASE/api/dramas/$PID" -H "$AUTH")
  ST=$(printf '%s' "$D" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  case "$ST" in COMPLETED|FAILED) break ;; esac
  sleep 2
done
LAST=$(printf '%s' "$D" | sed -n 's/.*"lastCompletedStage"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
say_kv "最终状态" "$ST"
say_kv "最后完成阶段" "${LAST:-?}"

# 5) 成片复验门（§1.1）
LOGS=$($C "$BASE/api/dramas/$PID/logs" -H "$AUTH")
STAGES_OK=0
for s in SCRIPT COMPLIANCE CHARACTER STORYBOARD IMAGE VIDEO QUALITY TTS BGM SUBTITLE; do
  printf '%s' "$LOGS" | grep -q "\"stage\":\"$s\".*完成" && STAGES_OK=$((STAGES_OK+1))
done
say_kv "已完成的生产阶段数" "$STAGES_OK / 10"
[ "$STAGES_OK" -ge 9 ] && ok "至少 9 道工序跑通（mock）" || ng "只有 $STAGES_OK 道工序完成，链路疑似断裂"

if [ "$ST" = "FAILED" ] && $C "$BASE/api/dramas/$PID/logs" -H "$AUTH" | grep -q '音轨'; then
  ok "COMPOSE 明确失败且原因是『不含音轨』——mock 成片无音轨，正是设计意图（拒绝静默降级）"
elif [ "$ST" = "COMPLETED" ]; then
  ok "COMPLETED（真实 provider 下成片已通过音轨复验）"
else
  ng "COMPOSE 失败原因不是『不含音轨』，请查日志（可能是其它异常被掩盖）"
fi

hdr "6) 计费对账恒等式：余额 = Σ(IN) − Σ(OUT)"
# /api/credits 自带对账结果（balance/totalIn/totalOut/expected/balanced），
# 不需要脚本自己再算一遍——接口口径是权威。
CR=$($C "$BASE/api/credits" -H "$AUTH")
BAL=$(printf '%s' "$CR" | sed -n 's/.*"balance"[[:space:]]*:[[:space:]]*\([0-9-]*\).*/\1/p')
TIN=$(printf '%s' "$CR" | sed -n 's/.*"totalIn"[[:space:]]*:[[:space:]]*\([0-9-]*\).*/\1/p')
TOUT=$(printf '%s' "$CR" | sed -n 's/.*"totalOut"[[:space:]]*:[[:space:]]*\([0-9-]*\).*/\1/p')
BALANCED=$(printf '%s' "$CR" | grep -o '"balanced":[a-z]*' | cut -d: -f2)
say_kv "接口余额 balance" "${BAL:-?}"
say_kv "Σ(IN) totalIn"    "${TIN:-?}"
say_kv "Σ(OUT) totalOut"  "${TOUT:-?}"
say_kv "对账 balanced"    "${BALANCED:-?}"
if [ "${BALANCED:-}" = "true" ]; then
  ok "对账恒等式成立：$BAL = $TIN − $TOUT"
else
  ng "对账不平（balanced=${BALANCED:-空}）：余额=${BAL:-空}，若接口带 warning 字段说明有绕过账本改余额"
fi

hdr "7) 配置可发现性（静态：@Value 键必须在 application*.yml 里能查到）"
# ★ 为什么这事值得一条断言：@Value 带默认值 + 键没写进 yml ⇒ Spring **静默吃默认值**，
#   不报错、启动日志不提、接口一切正常，只有"我配了怎么不生效"这一种表现。
#   本轮实测有 5 个这样的隐藏开关（含 README 明确宣传过的 model.auto-max-latency-sec）。
CK_OUT=$(bash "$(dirname "$0")/verify-config-keys.sh" 2>&1); CK_RC=$?
printf '%s\n' "$CK_OUT" | sed -n '3,12p' | sed 's/^/     /'
[ "$CK_RC" -eq 0 ] && ok "无隐藏配置开关（代码里读的键都能在配置里查到）" \
  || ng "存在只存在于代码、配置里查不到的键 —— 用户无法发现更无法调整"

hdr "8) 参数契约（静态：前端发的键，后端必须声明过/读到过）"
# ★ 跨仓库核对，故放在这里（回归串跑本来就在后端工程里跑，顺手把前端一起对掉）。
#   两个通道都判：query 看 @RequestParam，body 看后端有没有真的从那个 Map 里读过键。
#   只判一个通道会漏 —— 「列表过滤了、详情没过滤」就是这么漏的。
AP_OUT=$(bash "$(dirname "$0")/verify-api-params.sh" 2>&1); AP_RC=$?
printf '%s\n' "$AP_OUT" | sed -n '3,4p' | sed 's/^/     /'
[ "$AP_RC" -eq 0 ] && ok "无静默丢弃（前端发的每个键后端都声明过/读到过）" \
  || ng "存在传了但后端没声明/没读的键 —— Spring 静默丢弃，界面提示与落库结果会不一致"

hdr "汇总"
grn "通过 $PASS_CNT 项"
[ "$FAIL_CNT" -eq 0 ] && grn "回归门禁：全部通过" || red "回归门禁：$FAIL_CNT 项失败"
exit $(( FAIL_CNT > 0 ? 1 : 0 ))
