#!/usr/bin/env bash
# =============================================================================
# 套餐首赠「只发一次」回归门
#
# 修的漏洞：POST /api/subscriptions 原来每次调用都无条件发一个月套餐积分，
#   于是「订阅免费版 → 再订阅免费版 → …」可以无限刷（实测 +300/次）。
#
# 本脚本用**全新注册用户**验证五条不变量：
#   ① 新用户账本立刻平衡（注册赠送也走流水，不能绕过账本）
#   ② 首次订阅某套餐 → 正常发放
#   ③ 重复/取消后重订同一套餐 → 0 发放，余额一动不动
#   ④ 切换套餐 → 订阅切换成功；该套餐首赠只发一次
#   ⑤ 订阅行**不随切换增长**（一个 owner 只留一行，就地改写）
#
# 用法： bash docs/verify-plan-grant-once.sh          # 直打 8080（服务需已在跑）
# 退出码：0 = 全绿
# 副作用：跑完会**删掉**自己造的测试账号（含其流水与订阅）。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CURL() { curl -s --noproxy '*' "$@"; }
API=${API:-http://127.0.0.1:8080/api}
PSQL="/d/soft/PostgreSQL/18/bin/psql.exe"
SCHEMA=${SCHEMA:-demo}

PASS=0; FAIL=0
ok()  { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad() { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr() { echo; echo "=== $1 ==="; }

J() { python -c "import sys,json;d=json.load(sys.stdin);print($1)"; }

# 该测试账号在 billing_subscription 里的行数。
# 一个 owner 只该有 1 行：切换套餐是"就地改写"，不是"旧行置 CANCELLED + 插新行"。
# 老实现下这个数字会随切换次数线性增长（本脚本第 7 节跑完会到 9 行，demo 里 admin 曾堆到 19 行）。
sub_rows() {
  PGPASSWORD='Pg735415@dsoft' "$PSQL" -h 127.0.0.1 -U postgres -d ai_drama -q -t -A -c \
    "SELECT count(*) FROM ${SCHEMA}.billing_subscription
      WHERE owner_id = (SELECT id FROM ${SCHEMA}.app_user WHERE username='$U');" 2>/dev/null \
    | tr -d '[:space:]'
}

U="grantgate$(date +%s)"
PW="gate123456"

cleanup() {
  echo
  echo "--- 清理测试账号 $U ---"
  PGPASSWORD='Pg735415@dsoft' "$PSQL" -h 127.0.0.1 -U postgres -d ai_drama -q -c "
    DELETE FROM ${SCHEMA}.billing_credit_txn  WHERE owner_id IN (SELECT id FROM ${SCHEMA}.app_user WHERE username='$U');
    DELETE FROM ${SCHEMA}.billing_subscription WHERE owner_id IN (SELECT id FROM ${SCHEMA}.app_user WHERE username='$U');
    DELETE FROM ${SCHEMA}.app_user WHERE username='$U';" 2>/dev/null
  echo "已清理"
}
trap cleanup EXIT

hdr "0. 后端存活"
CODE=$(CURL -o /dev/null -w '%{http_code}' "$API/plans")
if [ "$CODE" = "200" ]; then ok "后端在线（$API）"; else bad "后端不可用 HTTP $CODE"; exit 1; fi

hdr "1. 注册全新用户（验证期初积分入账本）"
REG=$(CURL -X POST "$API/auth/register" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$U\",\"password\":\"$PW\",\"displayName\":\"首赠回归门\"}")
TK=$(echo "$REG" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
if [ -z "$TK" ]; then bad "注册失败: $REG"; exit 1; fi
ok "注册成功（$U）"
AUTH="Authorization: Bearer $TK"
JSON="Content-Type: application/json"

CR=$(CURL "$API/credits" -H "$AUTH")
BAL=$(echo "$CR" | J "d['balance']")
BALANCED=$(echo "$CR" | J "d['balanced']")
if [ "$BALANCED" = "True" ]; then
  ok "新用户账本平衡（余额 $BAL == Σ入账 $BAL）——注册赠送已落流水"
else
  bad "新用户账本就**不平**（$(echo "$CR" | J "\"%s != %s\" % (d['balance'], d['expected'])")）——注册赠送绕过了账本"
fi

hdr "2. 首赠领取状态（全新用户应全部未领取）"
GR=$(CURL "$API/subscriptions/plan-grants" -H "$AUTH")
CLAIMED=$(echo "$GR" | J "len(d['claimedPlanCodes'])")
[ "$CLAIMED" = "0" ] && ok "claimedPlanCodes 为空（3 档套餐都没领过）" || bad "新用户竟已有领取记录: $(echo "$GR" | J "d['claimedPlanCodes']")"
[ -n "$(echo "$GR" | J "d.get('rule')")" ] && ok "接口自带规则说明字段 rule" || bad "缺 rule 说明字段"

hdr "3. 首次订阅免费版 → 应发放 300"
R1=$(CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"free"}')
G1=$(echo "$R1" | J "d['creditsGranted']")
B1=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
if [ "$G1" = "300" ] && [ "$B1" = "$((BAL + 300))" ]; then
  ok "首赠正常发放（+300，余额 $BAL -> $B1）"
else
  bad "首赠异常：creditsGranted=$G1，余额 $BAL -> $B1（期望 +300）"
fi

hdr "4. 重复订阅同一套餐 → 必须 0 发放、余额不动"
R2=$(CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"free"}')
G2=$(echo "$R2" | J "d['creditsGranted']")
B2=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
if [ "$G2" = "0" ] && [ "$B2" = "$B1" ]; then
  ok "重复订阅未发放（余额保持 $B2）"
else
  bad "**漏洞未修**：重复订阅仍发放 $G2 积分（余额 $B1 -> $B2）"
fi

hdr "5. 取消订阅后重新订阅同一套餐 → 必须 0 发放"
SID=$(CURL "$API/subscriptions" -H "$AUTH" | J "d[0]['id']")
CURL -X POST "$API/subscriptions/$SID/cancel" -H "$AUTH" -H "$JSON" -d '{}' > /dev/null
R3=$(CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"free"}')
G3=$(echo "$R3" | J "d['creditsGranted']")
B3=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
if [ "$G3" = "0" ] && [ "$B3" = "$B2" ]; then
  ok "取消后重订未发放（余额保持 $B3）；返回说明：$(echo "$R3" | J "d.get('grantNote')")"
else
  bad "**漏洞未修**：取消后重订仍发放 $G3 积分（余额 $B2 -> $B3）"
fi

hdr "6. 切换到专业版 → 订阅要切成功，且专业版首赠只发一次"
R4=$(CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"pro"}')
G4=$(echo "$R4" | J "d['creditsGranted']")
REPL=$(echo "$R4" | J "d.get('replaced')")
B4=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
[ "$G4" = "5000" ] && [ "$B4" = "$((B3 + 5000))" ] \
  && ok "专业版首赠发放（+5000，余额 $B4）" || bad "专业版首赠异常：+$G4（余额 $B3 -> $B4，期望 +5000）"
[ "$REPL" = "1" ] && ok "原订阅被就地替换（replaced=1，不叠加、不新增行）" || bad "原订阅未被替换：replaced=$REPL"
ROWS6=$(sub_rows)
[ "$ROWS6" = "1" ] && ok "切换套餐未新增订阅行（表里仍只有 1 行）" \
  || bad "切换后订阅行数 = $ROWS6（期望 1）——又在新增行了"

R5=$(CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"pro"}')
G5=$(echo "$R5" | J "d['creditsGranted']")
B5=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
[ "$G5" = "0" ] && [ "$B5" = "$B4" ] && ok "专业版重复订阅未发放（余额保持 $B5）" \
  || bad "专业版重复订阅仍发放 $G5（余额 $B4 -> $B5）"

hdr "7. 来回切换 free ↔ pro 若干轮 → 总余额必须不变（原漏洞的复现手法）"
BEFORE=$B5
for i in 1 2 3; do
  CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"free"}' > /dev/null
  CURL -X POST "$API/subscriptions" -H "$AUTH" -H "$JSON" -d '{"planCode":"pro"}'  > /dev/null
done
AFTER=$(CURL "$API/credits" -H "$AUTH" | J "d['balance']")
[ "$AFTER" = "$BEFORE" ] && ok "来回切换 3 轮后余额未增长（$BEFORE == $AFTER）" \
  || bad "**漏洞仍在**：来回切换刷出了 $((AFTER - BEFORE)) 积分（$BEFORE -> $AFTER）"

# 同一次来回切换，也是"订阅行会不会越堆越多"的最强复现手法：
# 老实现每一跳都是"取消旧行 + 插新行"，跑完这里表里会有 9 行，且随切换次数无限增长。
ROWS7=$(sub_rows)
[ "$ROWS7" = "1" ] && ok "来回切换 3 轮后订阅表仍只有 1 行（老实现此处会堆到 9 行）" \
  || bad "订阅行数 = $ROWS7（期望 1）——切换在累积历史行，「我的订阅」表格会越点越长"

# 切换痕迹要留得下来，否则"复用一行"就等于丢历史
S1=$(CURL "$API/subscriptions" -H "$AUTH")
SC=$(echo "$S1" | J "d[0].get('switchCount', 0) if d else 0")
PP=$(echo "$S1" | J "d[0].get('previousPlanCode') if d else None")
if [ "${SC:-0}" -ge 1 ] 2>/dev/null; then
  ok "订阅行记下了切换痕迹（switchCount=$SC，previousPlanCode=$PP）"
else
  bad "订阅行没有切换痕迹：switchCount=$SC previousPlanCode=$PP"
fi
LEN=$(echo "$S1" | J "len(d)")
[ "$LEN" = "1" ] && ok "GET /subscriptions 只返回当前订阅（1 条，不再返回一堆 CANCELLED 历史行）" \
  || bad "GET /subscriptions 返回了 $LEN 条（期望 1）"

hdr "8. 账本对账"
FI=$(CURL "$API/credits" -H "$AUTH")
FB=$(echo "$FI" | J "d['balanced']")
[ "$FB" = "True" ] && ok "对账恒等式成立（余额 $(echo "$FI" | J "d['balance']") == Σ入 $(echo "$FI" | J "d['totalIn']") − Σ出 $(echo "$FI" | J "d['totalOut']")）" \
  || bad "对账不平：$(echo "$FI" | J "d")"

hdr "9. plan-grants 已正确标记"
GR2=$(CURL "$API/subscriptions/plan-grants" -H "$AUTH")
echo "  [INFO] $(echo "$GR2" | J "[f\"{i['planCode']}:claimed={i['claimed']}\" for i in d['items']]")"
NUM=$(echo "$GR2" | J "len(d['claimedPlanCodes'])")
[ "$NUM" = "2" ] && ok "free 与 pro 已标记为已领取（studio 仍未领取）" \
  || bad "领取标记数量异常：$NUM（期望 2）"

echo
echo "================================"
echo "  首赠幂等回归： PASS=$PASS  FAIL=$FAIL"
echo "================================"
[ "$FAIL" -eq 0 ]
