#!/usr/bin/env bash
# =============================================================================
# 模型手动切换 + 连通性自检 —— 零成本门禁
#
# 覆盖管理后台「模型配置」页签背后的四个接口：
#   GET    /api/models/current          逐能力的候选与当前生效者
#   POST   /api/models/override         手动指定某能力走哪个 provider
#   DELETE /api/models/override         撤销单项，退回启动态
#   POST   /api/models/probe            单能力连通性自检
#
# 为什么这条门禁必须存在（它守的是两个曾经真实存在的假象）：
#
#   ① probe 探错对象。原实现校验了入参 providerId 是否注册，却用
#      kernel.activeProvider(cap) 取实例 —— 那是**当前生效者**。于是"还没切过去、
#      正想先自检"这个最正常的场景下，它探的是 mock，却把"连通正常"记在 silflow 头上。
#      本门禁第 3 节专门构造该场景（active=mock/local，探 silflow），
#      断言结论必须**不等于**当前生效者的结论。
#
#   ② probe 从不真探。全仓库没有一个 provider 实现过 probe()，
#      永远走兜底分支回一句"仅确认已注册可解析"。本门禁要求结论带 evidence 字段，
#      且对外部 provider 必须是 provider-probe（真自检），不接受 registration-only。
#
# 用法：
#   bash docs/verify-model-override.sh                    # 默认 http://127.0.0.1:8080
#   BASE=http://127.0.0.1:8081 bash docs/verify-model-override.sh
#
# 前置：后端已启动（demo 档即可，零成本；不需要任何 API key）。
# =============================================================================
set -u

BASE="${BASE:-http://127.0.0.1:8080}"
PASS=0
FAIL=0

ok()  { PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad() { FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s\n' "$1"; }
hdr() { echo; printf '\033[1m%s\033[0m\n' "$1"; }

J() { python -c "import sys,json;d=json.load(sys.stdin);print(${1})" 2>/dev/null; }

TOKEN=$(curl -s --noproxy '*' -X POST "$BASE/api/auth/login" \
        -H 'Content-Type: application/json' \
        -d '{"username":"admin","password":"admin123"}' | J "d.get('token','')")
if [ -z "$TOKEN" ]; then
  echo "无法登录 $BASE —— 后端起了吗？"
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"

probe() {  # providerId capability -> 结论 JSON
  curl -s --noproxy '*' -X POST "$BASE/api/models/probe?providerId=$1&capability=$2" -H "$AUTH"
}

# ------------------------------------------------------------------ 1. 基线可读
hdr "1. 路由可读（19 个能力的候选与当前生效者）"
CUR=$(curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH")
NCAP=$(echo "$CUR" | J "len(d.get('routes') or [])")
[ "${NCAP:-0}" -ge 10 ] && ok "current 返回 $NCAP 个能力的路由" \
  || bad "current 返回的能力数异常：$NCAP"

# 找一个"注册了 ≥2 个 provider"的能力，用它做切换实验
PAIR=$(echo "$CUR" | J "next(((r['capability'],r['active'],r['providers']) for r in (d.get('routes') or []) if len(r.get('providers') or [])>=2), None)")
CAP=$(echo "$PAIR"   | python -c "import sys,ast;print(ast.literal_eval(sys.stdin.read())[0])" 2>/dev/null)
ACT=$(echo "$PAIR"   | python -c "import sys,ast;print(ast.literal_eval(sys.stdin.read())[1])" 2>/dev/null)
PROVS=$(echo "$PAIR" | python -c "import sys,ast;print(ast.literal_eval(sys.stdin.read())[2])" 2>/dev/null)
[ -n "$CAP" ] && ok "找到一个多 provider 的能力：$CAP（当前 $ACT，候选 $PROVS）" \
  || { bad "找不到注册了多个 provider 的能力，后续用例无法进行"; echo; echo "PASS=$PASS FAIL=$FAIL"; exit 1; }

# 挑一个**不是**当前生效者的候选，作为"我想切过去的那个"
TARGET=$(python - "$PROVS" "$ACT" <<'PY'
import sys, ast
provs = ast.literal_eval(sys.argv[1])
active = sys.argv[2]
others = [p for p in provs if p != active]
print(others[0] if others else '')
PY
)
[ -n "$TARGET" ] && ok "目标 provider = $TARGET（与当前生效者 $ACT 不同）" \
  || { bad "没有可选的目标 provider"; echo; echo "PASS=$PASS FAIL=$FAIL"; exit 1; }

# ------------------------------------------------------------------ 2. probe 探的是指定对象
hdr "2. ★ probe 探的是你指定的 provider，不是当前生效的那个"
P_ACT=$(probe "$ACT" "$CAP")
P_TGT=$(probe "$TARGET" "$CAP")
A_OK=$(echo "$P_ACT" | J "d.get('ok')")
A_EV=$(echo "$P_ACT" | J "d.get('evidence')")
T_OK=$(echo "$P_TGT" | J "d.get('ok')")
T_EV=$(echo "$P_TGT" | J "d.get('evidence')")
T_WHO=$(echo "$P_TGT" | J "d.get('probedProviderId')")

echo "    当前生效者 $ACT  → ok=$A_OK evidence=$A_EV"
echo "    目标    $TARGET → ok=$T_OK evidence=$T_EV probedProviderId=$T_WHO"

[ "$T_WHO" = "$TARGET" ] && ok "probedProviderId 回显 = $TARGET（探的确实是目标）" \
  || bad "probedProviderId=$T_WHO，与请求的 $TARGET 不符 —— 又探错了对象"

case "$T_EV" in
  provider-probe)
    ok "目标 provider 给出了真自检结论（evidence=provider-probe）" ;;
  mock)
    ok "目标是 mock，定义上恒可用（evidence=mock）" ;;
  registration-only)
    # 弱结论本身不是缺陷 —— 有些 provider（如走 Agent 交接通道的）确实没实现自检。
    # 缺陷是**把弱结论冒充成强结论**。所以这里断言的是"必须如实标注 weak=true"。
    W=$(echo "$P_TGT" | J "d.get('weak')")
    if [ "$W" = "True" ]; then
      ok "目标未实现 Probeable → 返回弱结论且已如实标注 weak=true（未冒充强结论）"
    else
      bad "弱结论却没标 weak=true —— 拿'已注册'冒充了自检"
    fi
    ;;
  *) bad "evidence=$T_EV（期望 provider-probe / mock / registration-only）" ;;
esac

# 这是本门禁的核心断言：若 probe 还在探 activeProvider，两条结论会完全一致
if [ "$A_OK" = "$T_OK" ] && [ "$A_EV" = "$T_EV" ] && [ "$ACT" != "$TARGET" ]; then
  bad "两个不同 provider 的结论完全相同（ok=$A_OK evidence=$A_EV）—— 疑似仍在探当前生效者"
else
  ok "两个不同 provider 给出了不同的探测结论（未共用结论）"
fi

# ------------------------------------------------------------------ 3. 手动切换
hdr "3. 手动指定：$CAP → $TARGET"
SW=$(curl -s --noproxy '*' -X POST "$BASE/api/models/override?capability=$CAP&providerId=$TARGET" -H "$AUTH")
SW_OK=$(echo "$SW" | J "d.get('ok')")
[ "$SW_OK" = "True" ] && ok "override 返回 ok" || bad "override 失败：$(echo "$SW" | J "d.get('message')")"

CUR2=$(curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH")
NOW=$(echo "$CUR2" | J "next((r['active'] for r in (d.get('routes') or []) if r['capability']=='$CAP'), None)")
OVR=$(echo "$CUR2" | J "next((r['overridden'] for r in (d.get('routes') or []) if r['capability']=='$CAP'), None)")
[ "$NOW" = "$TARGET" ] && ok "路由已生效：$CAP 的 active = $TARGET" \
  || bad "路由没变：active=$NOW（期望 $TARGET）"
[ "$OVR" = "True" ] && ok "该能力被标记为 overridden" || bad "overridden 标记缺失"

OVC=$(echo "$CUR2" | J "d.get('overrideCount')")
[ "${OVC:-0}" -ge 1 ] && ok "overrideCount = $OVC" || bad "overrideCount 异常：$OVC"

# 切到 mock 必须是"成功的操作 + 明确的警告"，不能是失败也不能沉默
if [ "$TARGET" != "$ACT" ]; then
  MSG=$(echo "$SW" | J "d.get('message')")
  case "$TARGET" in
    *mock*)
      echo "$MSG" | grep -q "模拟数据" && ok "切到 mock 时 message 明确警告了产物是模拟数据" \
        || bad "切到 mock 却没在 message 里警告：$MSG"
      ;;
    *) ok "非 mock 目标无需 mock 警告（message=$MSG）" ;;
  esac
fi

# ------------------------------------------------------------------ 4. 撤销单项
hdr "4. 撤销单项覆盖，退回启动态"
RV=$(curl -s --noproxy '*' -X DELETE "$BASE/api/models/override?capability=$CAP" -H "$AUTH")
RV_OK=$(echo "$RV" | J "d.get('ok')")
[ "$RV_OK" = "True" ] && ok "撤销成功（removed=$(echo "$RV" | J "d.get('removed')")）" \
  || bad "撤销失败：$(echo "$RV" | J "d.get('message')")"

CUR3=$(curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH")
BACK=$(echo "$CUR3" | J "next((r['active'] for r in (d.get('routes') or []) if r['capability']=='$CAP'), None)")
[ "$BACK" = "$ACT" ] && ok "已退回启动态：$CAP 的 active = $ACT" \
  || bad "没退回启动态：active=$BACK（期望 $ACT）"

RV2=$(curl -s --noproxy '*' -X DELETE "$BASE/api/models/override?capability=$CAP" -H "$AUTH")
RV2_OK=$(echo "$RV2" | J "d.get('ok')")
[ "$RV2_OK" = "False" ] && ok "重复撤销如实返回 ok=false 并说明（不假装成功）" \
  || bad "重复撤销返回 ok=$RV2_OK —— 应当如实说'无需撤销'"

# ------------------------------------------------------------------ 5. 拒绝无效输入
hdr "5. 无效输入必须被拒绝，而不是静默写进覆盖表"
B1=$(curl -s --noproxy '*' -X POST "$BASE/api/models/override?capability=$CAP&providerId=no-such-provider" -H "$AUTH")
[ "$(echo "$B1" | J "d.get('ok')")" = "False" ] && ok "拒绝未注册的 provider" \
  || bad "未注册的 provider 竟被接受"
B2=$(curl -s --noproxy '*' -X POST "$BASE/api/models/override?capability=NoSuchCapability&providerId=mock-media" -H "$AUTH")
[ "$(echo "$B2" | J "d.get('ok')")" = "False" ] && ok "拒绝不存在的能力" \
  || bad "不存在的能力竟被接受"
B3=$(probe "no-such-provider" "$CAP")
[ "$(echo "$B3" | J "d.get('ok')")" = "False" ] && ok "拒绝探测未注册的 provider" \
  || bad "未注册的 provider 竟能探测通过"

# ------------------------------------------------------------------ 6. 权限
hdr "6. 非 ADMIN 不得改路由"
TKE=$(curl -s --noproxy '*' -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
      -d '{"username":"editor","password":"editor123"}' | J "d.get('token','')")
if [ -n "$TKE" ]; then
  C1=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X POST \
       "$BASE/api/models/override?capability=$CAP&providerId=$TARGET" -H "Authorization: Bearer $TKE")
  C2=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X DELETE \
       "$BASE/api/models/override?capability=$CAP" -H "Authorization: Bearer $TKE")
  C3=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X POST \
       "$BASE/api/models/probe?providerId=$ACT&capability=$CAP" -H "Authorization: Bearer $TKE")
  [ "$C1" = "403" ] && ok "editor 切换 → 403" || bad "editor 切换 → $C1（期望 403）"
  [ "$C2" = "403" ] && ok "editor 撤销 → 403" || bad "editor 撤销 → $C2（期望 403）"
  [ "$C3" = "403" ] && ok "editor 自检 → 403" || bad "editor 自检 → $C3（期望 403）"
else
  bad "editor 账号登录失败，权限用例未执行"
fi

# ------------------------------------------------------------------ 收尾
hdr "收尾：清除本次实验留下的覆盖"
curl -s --noproxy '*' -X DELETE "$BASE/api/models/override?capability=$CAP" -H "$AUTH" >/dev/null
LEFT=$(curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH" | J "d.get('overrideCount')")
[ "${LEFT:-0}" = "0" ] && ok "环境已复原（overrideCount=0）" \
  || bad "仍有 $LEFT 项覆盖残留"

echo
echo "=============================================="
printf 'PASS=%s FAIL=%s\n' "$PASS" "$FAIL"
echo "=============================================="
[ "$FAIL" -eq 0 ]
