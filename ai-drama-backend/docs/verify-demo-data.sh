#!/usr/bin/env bash
# =============================================================================
# demo 数据门禁 —— 「每个页面都要有数据，且模拟数据必须可辨认」
#
# 它守的是这个项目**反复出现**的一类病：**链路写好了但没接线**，
# 于是接口一律返回 200、页面一律空白，而且不报任何错。本轮之前实测到的形态：
#
#   ① 数据分析 5 个接口全空 —— AnalyticsProvider 只有接口定义、零实现，
#      且 ScheduledJobs.syncMetrics() 只打一行日志就结束（从不调用 fetchMetrics、
#      从不写表）。表里 0 行，日志却很"正常"。
#   ② 消费明细 / 累计消耗积分恒为 0 —— CreditService.charge() **全项目零调用**，
#      只在阶段边界做了余额门槛检查，从来不真扣费。
#   ③ 自有发行观察为空 —— 它本就靠人工录入，机器无从得知；但 demo 档得能用。
#
# 还有一条**顺序 bug**（本轮真踩到，值得单独钉住）：
#   PluginRegistry.loadPlugins() 原先没有 @Order，Spring 按默认 order 把它排到最后，
#   于是"依赖插件"的启动动作跑在插件装载**之前** ⇒ 报"未加载任何 provider"，
#   而插件明明在 plugins/ 里。第 1 节因此直接断言插件装载结果，不靠"应该加载了吧"。
#
# 用法：
#   bash docs/verify-demo-data.sh                      # 正常跑（demo 档，期望全绿）
#   bash docs/verify-demo-data.sh --falsify            # 反打：反转断言，必须变红
#   BASE=http://127.0.0.1:8080 bash docs/verify-demo-data.sh
#
# 前置：后端以 demo 档启动（--spring.profiles.active=demo）。
#
# 关于本脚本自身是否可信（可证伪性）：
#   第 6 节内置了**负例**——查一个不存在的剧目必须**不**返回 hasData=true。
#   如果哪天有人把解析写错（比如把 ok 判断写反），负例会先红。
#   另有 --falsify 模式把全部正例反转，用来确认这些断言**真的在判值**，
#   而不是恒真的装饰。两者都通过，这个门禁才算可信。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PY="${PY:-python}"
# 演示账号口令：默认值就是 README 里公开的演示密码，无需保密；
# 但仍允许用环境变量覆盖，避免把口令硬编码进任何自动化里。
DEMO_USER="${DEMO_USER:-admin}"
DEMO_PASS="${DEMO_PASS:-admin123}"

# 反打模式：把"必须有数据"的断言全部反转。本模式下门禁**必须**变红。
FALSIFY=0
for a in "$@"; do
  case "$a" in
    --falsify) FALSIFY=1 ;;
    -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
    *) echo "未知参数：$a" >&2; exit 2 ;;
  esac
done

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s\n' "$1"; }
skip() { SKIP=$((SKIP+1)); printf '  \033[33mSKIP\033[0m %s\n' "$1"; }
hdr()  { echo; printf '\033[1m%s\033[0m\n' "$1"; }

# 断言"条件为真"。$1=描述，$2=0/非0（0 表示真）。
# FALSIFY=1 时把判据反过来 —— 用的是同一个表达式，所以反打是**真反打**，
# 不是另写一套期望值（后者只能证明两套代码不一致，证明不了断言在判值）。
want() {
  local desc="$1" cond="$2"
  if [ "$FALSIFY" = "1" ]; then
    if [ "$cond" -eq 0 ]; then bad "[反打] $desc"; else ok "[反打] $desc"; fi
  else
    if [ "$cond" -eq 0 ]; then ok "$desc"; else bad "$desc"; fi
  fi
}

J() { "$PY" -c "import sys,json
try:
    d=json.load(sys.stdin)
except Exception:
    print('__PARSE_ERROR__'); raise SystemExit
print(${1})" 2>/dev/null; }

# 取一个 JSON 数字/布尔/字符串字段（缺失时给 __MISSING__）
field() { J "d.get('$1','__MISSING__')"; }
# 取数组长度（非数组给 -1）
arrlen() { J "(len(d) if isinstance(d,list) else len(d.get('items') or d.get('plugins') or []) if isinstance(d,dict) else -1)"; }
# 响应体是否为合法 JSON（解析失败时 J 会打印 __PARSE_ERROR__）
is_json() { [ "$(J "0" < "$1")" = "0" ] && echo 0 || echo 1; }

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
D="$ROOT/.run/verify-demo-data"
mkdir -p "$D"

echo "demo 数据门禁   BASE=$BASE$( [ "$FALSIFY" = 1 ] && echo '   [反打模式：断言全部反转，期望变红]' )"

# ------------------------------------------------------------------ 0. 登录
hdr "0. 登录"
"$PY" -c "import json,sys;print(json.dumps({'username':sys.argv[1],'password':sys.argv[2]}))" \
  "$DEMO_USER" "$DEMO_PASS" > "$D/login.body"
curl -s --noproxy '*' -m 10 -X POST "$BASE/api/auth/login" \
  -H 'Content-Type: application/json' \
  --data-binary "@$D/login.body" > "$D/login.json"
T=$("$PY" -c "import json,sys;print(json.load(open(sys.argv[1],encoding='utf-8')).get('token',''))" \
    "$D/login.json" 2>/dev/null)
if [ -n "$T" ]; then ok "admin 登录成功"; else bad "admin 登录失败：$(head -c 200 "$D/login.json")"; echo; echo "无法继续，退出"; exit 1; fi

get()  { curl -s --noproxy '*' -m 20 -H "Authorization: Bearer $T" "$BASE$1"; }
post() { curl -s --noproxy '*' -m 60 -X POST -H "Authorization: Bearer $T" "$BASE$1"; }

# ------------------------------------------------------------------ 1. 插件装载
hdr "1. 插件装载（顺序 bug 的直接哨兵）"
get /api/plugins > "$D/plugins.json"
want "已加载 drama.mock-analytics 插件" \
     "$(J "0 if any(p.get('pluginId')=='drama.mock-analytics' for p in (d.get('plugins') or [])) else 1" < "$D/plugins.json")"
want "mock-analytics 已登记 AnalyticsProvider 能力" \
     "$(J "0 if any('AnalyticsProvider:mock-analytics' in (p.get('capabilities') or []) for p in (d.get('plugins') or [])) else 1" < "$D/plugins.json")"

# ------------------------------------------------------------------ 2. 逐页不空
hdr "2. 每个页面的核心接口都必须有数据"

# 取一个真实项目 id（后续所有按项目的接口都用它）
get /api/dramas > "$D/dramas.json"
PID=$(J "(d if isinstance(d,list) else d.get('items') or [{}])[0].get('id','')" < "$D/dramas.json")
if [ -z "$PID" ] || [ "$PID" = "__PARSE_ERROR__" ]; then
  bad "取不到任何剧目 id（后续按项目的断言无法执行）"
else
  ok "取到剧目 id=$PID"
fi

# —— 我的工作台
get /api/workspace/overview > "$D/ws.json"
want "工作台 · 项目总数 > 0" "$(J "0 if (d.get('stats') or {}).get('totalProjects',0) > 0 else 1" < "$D/ws.json")"
want "工作台 · 累计消耗积分 > 0（charge 接通前恒为 0 的坑）" \
     "$(J "0 if (d.get('stats') or {}).get('creditsConsumed',0) > 0 else 1" < "$D/ws.json")"
get /api/workspace/projects > "$D/wsp.json"
want "工作台 · 项目列表非空" "$( [ "$(arrlen < "$D/wsp.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 剧目管理
want "剧目管理 · 列表非空" "$( [ "$(arrlen < "$D/dramas.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 分发管理
get /api/distributions > "$D/dist.json"
want "分发管理 · 列表非空" "$( [ "$(arrlen < "$D/dist.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 矩阵账号
get /api/accounts > "$D/acc.json"
want "矩阵账号 · 列表非空" "$( [ "$(arrlen < "$D/acc.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 数据分析（本轮的主战场）
get /api/analytics/global > "$D/an-global.json"
want "数据分析 · 全局概览 hasData=true" "$( [ "$(field hasData < "$D/an-global.json")" = "True" ] && echo 0 || echo 1 )"
want "数据分析 · 全局概览快照数 > 0" "$(J "0 if d.get('snapshotCount',0) > 0 else 1" < "$D/an-global.json")"
if [ -n "$PID" ]; then
  get "/api/analytics/projects/$PID/overview" > "$D/an-ov.json"
  want "数据分析 · 项目概览 hasData=true" "$( [ "$(field hasData < "$D/an-ov.json")" = "True" ] && echo 0 || echo 1 )"
  want "数据分析 · 项目概览播放量 > 0" \
       "$(J "0 if (d.get('totals') or {}).get('views',0) > 0 else 1" < "$D/an-ov.json")"
  get "/api/analytics/projects/$PID/trend?days=30" > "$D/an-tr.json"
  want "数据分析 · 趋势有点位" "$(J "0 if len(d.get('points') or []) > 0 else 1" < "$D/an-tr.json")"
  get "/api/analytics/projects/$PID/dropoff" > "$D/an-dr.json"
  want "数据分析 · 逐场流失 hasData=true" "$( [ "$(field hasData < "$D/an-dr.json")" = "True" ] && echo 0 || echo 1 )"
  get "/api/analytics/projects/$PID/platforms" > "$D/an-pf.json"
  want "数据分析 · 平台拆分 hasData=true" "$( [ "$(field hasData < "$D/an-pf.json")" = "True" ] && echo 0 || echo 1 )"
fi

# —— 站内通知 / 团队协作
get /api/notifications > "$D/notice.json"
want "站内通知 · 列表非空" "$( [ "$(arrlen < "$D/notice.json")" -gt 0 ] && echo 0 || echo 1 )"
get /api/teams/mine > "$D/teams.json"
want "团队协作 · 我的团队返回合法 JSON" "$(is_json "$D/teams.json")"

# —— 模型选型
get /api/models/catalog > "$D/models.json"
want "模型选型 · 目录含 provider" "$(J "0 if len(d.get('providers') or []) > 0 else 1" < "$D/models.json")"

# —— 订阅与计费（消费明细靠 charge，本轮才接通）
get /api/plans > "$D/plans.json"
want "订阅与计费 · 套餐列表非空" "$( [ "$(arrlen < "$D/plans.json")" -gt 0 ] && echo 0 || echo 1 )"
get /api/credits > "$D/credits.json"
want "订阅与计费 · 积分账户可读" "$( [ "$(field balance < "$D/credits.json")" != "__MISSING__" ] && echo 0 || echo 1 )"
get /api/credits/transactions > "$D/txns.json"
want "订阅与计费 · 积分流水非空" "$( [ "$(arrlen < "$D/txns.json")" -gt 0 ] && echo 0 || echo 1 )"
get "/api/credits/usage?days=30" > "$D/usage.json"
want "订阅与计费 · 消费明细 hasData=true（charge 接通前恒为假）" \
     "$( [ "$(field hasData < "$D/usage.json")" = "True" ] && echo 0 || echo 1 )"
want "订阅与计费 · 消费明细按阶段有拆分" \
     "$(J "0 if len(d.get('byStage') or {}) > 0 else 1" < "$D/usage.json")"
get /api/credits/orders > "$D/orders.json"
want "订阅与计费 · 充值记录非空" "$( [ "$(arrlen < "$D/orders.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 管理后台
get /api/admin/overview > "$D/admin.json"
want "管理后台 · 概览返回合法 JSON" "$(is_json "$D/admin.json")"
get /api/admin/users > "$D/users.json"
want "管理后台 · 用户列表非空" "$( [ "$(arrlen < "$D/users.json")" -gt 0 ] && echo 0 || echo 1 )"
get /api/admin/rates > "$D/rates.json"
want "管理后台 · 费率表非空" "$( [ "$(arrlen < "$D/rates.json")" -gt 0 ] && echo 0 || echo 1 )"

# —— 市场看盘
get /api/market/rankings > "$D/rk.json"
want "市场看盘 · 平台热榜 hasData=true" "$( [ "$(field hasData < "$D/rk.json")" = "True" ] && echo 0 || echo 1 )"
get /api/market/radar > "$D/radar.json"
want "市场看盘 · 雷达 hasData=true" "$( [ "$(field hasData < "$D/radar.json")" = "True" ] && echo 0 || echo 1 )"
get /api/market/own > "$D/own.json"
want "市场看盘 · 自有观察列表非空" "$( [ "$(arrlen < "$D/own.json")" -gt 0 ] && echo 0 || echo 1 )"
get /api/market/own/roi > "$D/roi.json"
want "市场看盘 · 自有 ROI hasData=true" "$( [ "$(field hasData < "$D/roi.json")" = "True" ] && echo 0 || echo 1 )"
want "市场看盘 · 自有 ROI 能算出 roi（不是 null）" \
     "$( [ "$(field roi < "$D/roi.json")" != "None" ] && echo 0 || echo 1 )"

# ------------------------------------------------------------------ 3. 模拟数据必须可辨认
hdr "3. 模拟数据必须可辨认（能分出「编的」和「量到的」）"
if [ -s "$D/an-ov.json" ]; then
  want "指标快照带 provider 来源" \
       "$(J "0 if len(d.get('providers') or []) > 0 else 1" < "$D/an-ov.json")"
  want "demo 档指标被标为 isMock=true（mock-analytics 源）" \
       "$( [ "$(field isMock < "$D/an-ov.json")" = "True" ] && echo 0 || echo 1 )"
fi
want "自有观察每条都带 source 字段（否则编的 ROI 会混进真实画像）" \
     "$(J "0 if (isinstance(d,list) and len(d)>0 and all((r.get('source') or '')!='' for r in d)) else 1" < "$D/own.json")"
# ★ 这个表达式必须写成一个**完整表达式**：J() 会把它塞进 print(...) 里，
#   写 `k=...; 0 if ...` 这种带分号的"语句序列"会直接 SyntaxError，
#   于是取值落空、cond 变成空串，断言**永远失败**（不管数据对不对）。
want "自有 ROI 的 isMock 与 demoSamples>0 互为充要" \
     "$(J "0 if bool(d.get('isMock')) == ((d.get('demoSamples') or 0) > 0) else 1" < "$D/roi.json")"

# ------------------------------------------------------------------ 4. 账本恒等式
hdr "4. 积分账本恒等式（回溯扣费不许把账做坏）"
want "余额 == Σ(IN) − Σ(OUT)" "$( [ "$(field balanced < "$D/credits.json")" = "True" ] && echo 0 || echo 1 )"
want "账本有 OUT 流水（工序计费确实在扣钱）" \
     "$(J "0 if d.get('totalOut',0) > 0 else 1" < "$D/credits.json")"

# ------------------------------------------------------------------ 5. 幂等
hdr "5. 幂等（连跑两次不许把数据叠加）"
BEFORE=$(field snapshotCount < "$D/an-global.json")
post "/api/analytics/sync?projectId=$PID" > "$D/sync1.json"
get /api/analytics/global > "$D/an-global2.json"
AFTER=$(field snapshotCount < "$D/an-global2.json")
want "再次回传后快照总数不变（$BEFORE → $AFTER）" "$( [ "$BEFORE" = "$AFTER" ] && echo 0 || echo 1 )"
OWN_BEFORE=$(arrlen < "$D/own.json")
get /api/market/own > "$D/own2.json"
OWN_AFTER=$(arrlen < "$D/own2.json")
want "再次查询后自有观察条数不变（$OWN_BEFORE → $OWN_AFTER）" "$( [ "$OWN_BEFORE" = "$OWN_AFTER" ] && echo 0 || echo 1 )"

# ------------------------------------------------------------------ 6. 负例（证明门禁真的会红）
hdr "6. 负例：不存在的剧目必须拿不到数据"
get "/api/analytics/projects/__no_such_project__/overview" > "$D/neg.json"
want "不存在的剧目不得返回 hasData=true" \
     "$(J "0 if d.get('hasData') is not True else 1" < "$D/neg.json")"
want "不存在的剧目响应里不得出现真实播放量字段" \
     "$(J "0 if 'totals' not in d or not (d.get('totals') or {}).get('views') else 1" < "$D/neg.json")"

# ------------------------------------------------------------------ 汇总
echo
printf '\033[1m%s\033[0m\n' "----------------------------------------------------------------"
if [ "$FALSIFY" = "1" ]; then
  # 反打模式下，正例被反转 ⇒ 正常情况下必然大面积 FAIL。
  # 若反而几乎全绿，说明断言没在判值（恒真），门禁是假的。
  if [ "$FAIL" -gt 0 ]; then
    printf '\033[32m反打成功\033[0m  PASS=%d FAIL=%d SKIP=%d —— 反转输入让门禁变红，说明断言确实在判值\n' "$PASS" "$FAIL" "$SKIP"
    exit 0
  fi
  printf '\033[31m反打失败\033[0m  PASS=%d FAIL=%d —— 反转输入后仍是全绿，这些断言没有在判值\n' "$PASS" "$FAIL"
  exit 1
fi

if [ "$FAIL" -eq 0 ]; then
  printf '\033[32m全部通过\033[0m  PASS=%d FAIL=%d SKIP=%d\n' "$PASS" "$FAIL" "$SKIP"
  exit 0
fi
printf '\033[31m存在失败\033[0m  PASS=%d FAIL=%d SKIP=%d\n' "$PASS" "$FAIL" "$SKIP"
printf '现场快照：%s\n' "$D"
exit 1
