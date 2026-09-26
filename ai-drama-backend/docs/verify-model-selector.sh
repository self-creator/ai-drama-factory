#!/usr/bin/env bash
# =============================================================================
# 选型器可信度门禁 —— 零成本（不调用任何模型，只读目录与选型结果）
#
# 它守两个"不会报错、只会让结论看起来合理"的假象：
#
#   ① 目录虚标 directCallable。catalog 写着"这家可调用"，插件里却没有实现。
#      后果不是报错，而是更坏的一种：选型器按价格把这家选出来 → /apply 发现内核里
#      没注册该 provider → 跳过 → 能力静默停在 mock，而方案上白纸黑字写着
#      "某家质检 0.0006 元/次"。第 2 节把 catalog 的 directCallable=true 与
#      /api/models/current 里**内核实际注册的 provider** 逐条交叉核对，直接抓虚标。
#
#   ② 时延项饱和。balancedKey 曾用 Math.min(sec, 600)/600，于是 10 分钟 / 42 分钟 /
#      8 小时拿到**完全相同**的分，均衡策略对"免费但极慢"的候选彻底无感。
#      第 3 节断言：同一能力下时延不同的候选必须拿到不同的 latencyScore。
#
# 用法：
#   bash docs/verify-model-selector.sh
#   BASE=http://127.0.0.1:8081 bash docs/verify-model-selector.sh
#
# 前置：后端已启动。第 1、2 节在任何档都能跑（不依赖模型白名单）。
#      第 3~6 节需要"允许的平台"里至少有一个真平台（catalog 里没有 mock 条目），例如：
#        java -jar target/drama-server-1.0.0.jar --spring.profiles.active=demo \
#             --drama.model.available-providers=mock,silflow,volc-ark,workbuddy,local-media
#      纯 mock 档下这几节会明确 SKIP —— 而不是假装通过。
#
# ⚠ 用真平台白名单启动，会有一个**不是本门禁引起的**副作用，必须知道：
#   内核的"启动态基线"优先级是【启动 provider → 白名单里的非 mock → 本地免密 → mock】
#   （DramaKernel.refreshBaseline）。所以一旦把 workbuddy 放进 available-providers，
#   剧本 / 合规 / 角色 / 分镜 四道的基线就会变成 **Agent 交接通道** —— 没有外部应答方时，
#   它会一直等到 drama.model.workbuddy.timeout-sec（默认 900 秒）才**显式失败**。
#   即：演示链路在这个档位下会卡 15 分钟，而 `/api/models/coverage` 不会报任何异常。
#   ⇒ **建议在专用实例上跑本门禁；跑完换回 `--drama.model.available-providers=mock`**
#     （`docs/verify-regression-sweep.sh` 要求默认档，否则 11 道工序跑不起来）。
#
# 单测（同一批断言，不依赖后端进程）：
#   mvn -o -pl drama-server -am test -Dtest=ModelSelectorTest -Dsurefire.failIfNoSpecifiedTests=false
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PASS=0; FAIL=0; SKIP=0

ok()   { PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s\n' "$1"; }
skip() { SKIP=$((SKIP+1)); printf '  \033[33mSKIP\033[0m %s\n' "$1"; }
hdr()  { echo; printf '\033[1m%s\033[0m\n' "$1"; }

J() { python -c "import sys,json;d=json.load(sys.stdin);print(${1})" 2>/dev/null; }
# 在 $D/*.json 上跑一段 python；stdout 非空即视为"失败原因"
# 用法: PY <file...> <<'PY'  … 末尾 print('; '.join(bad))
PYQ() {
  local args=()
  while [ "$#" -gt 0 ] && [ "$1" != "PY" ]; do args+=("$1"); shift; done
  python - "${args[@]}" <<'PYEOF'
import sys, json
docs = [json.load(open(p, encoding='utf-8')) for p in sys.argv[1:]]
PYEOF
}

D="$(cd "$(dirname "$0")" && pwd)/../.run/verify-selector"
mkdir -p "$D"

TOKEN=$(curl -s --noproxy '*' -X POST "$BASE/api/auth/login" \
        -H 'Content-Type: application/json' \
        -d '{"username":"admin","password":"admin123"}' | J "d.get('token','')")
if [ -z "$TOKEN" ]; then
  echo "无法登录 $BASE —— 后端起了吗？"
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"

curl -s --noproxy '*' "$BASE/api/models/catalog" -H "$AUTH" > "$D/catalog.json"
curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH" > "$D/current.json"

# ------------------------------------------------------------------ 1. 目录不变量
hdr "1. 目录不变量（价格出处齐备；免费档成本口径唯一）"
TOTAL=$(J "d.get('total')" < "$D/catalog.json")
MISS=$(J "d.get('missingSourceCount')" < "$D/catalog.json")
[ "${TOTAL:-0}" -ge 30 ] && ok "目录共 $TOTAL 条" || bad "目录条数异常：$TOTAL"
[ "$MISS" = "0" ] && ok "缺失 sourceUrl 0 条（不接受凭记忆写数字）" || bad "有 $MISS 条缺 sourceUrl"

R=$(python - "$D/catalog.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
for cap, g in (d.get('grouped') or {}).items():
    for it in g['items']:
        if it.get('free') and it.get('estCostYuanPerCall') != 0.0:
            bad.append("%s/%s=%s" % (it['providerId'], it['modelId'], it.get('estCostYuanPerCall')))
print('; '.join(bad))
PY
)
[ -z "$R" ] && ok "标了 free 的条目成本一律记为 0.0（口径唯一，成本排序不会自相矛盾）" \
  || bad "标了 free 但成本不是 0.0：$R"

R=$(python - "$D/catalog.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = ["%s/%s" % (it['providerId'], it['modelId'])
       for g in (d.get('grouped') or {}).values() for it in g['items']
       if it.get('estCostYuanPerCall') is not None and it['estCostYuanPerCall'] < 0]
print('; '.join(bad))
PY
)
[ -z "$R" ] && ok "没有负的折算成本（旧实现用 -1 当'免费哨兵'的写法已消除）" \
  || bad "折算成本为负：$R"

# ------------------------------------------------------------------ 2. ★ 虚标交叉核对
hdr "2. ★ directCallable 与内核实际注册的 provider 逐条交叉核对"
VIOL=$(python - "$D/catalog.json" "$D/current.json" <<'PY'
import sys, json
cat = json.load(open(sys.argv[1], encoding='utf-8'))
cur = json.load(open(sys.argv[2], encoding='utf-8'))
reg = {r['capability']: set(r.get('providers') or []) for r in (cur.get('routes') or [])}
out = []
for cap, g in (cat.get('grouped') or {}).items():
    have = reg.get(cap, set())
    for it in g['items']:
        if it.get('directCallable') and it['providerId'] not in have:
            out.append("%s/%s(%s)" % (cap, it['providerId'], it['modelId']))
print('; '.join(out))
PY
)
if [ -z "$VIOL" ]; then
  ok "catalog 里每条 directCallable=true 的条目，内核都真的注册了对应实现（无虚标）"
else
  bad "虚标：这些条目声明可调用，内核里却没有实现 → $VIOL"
  echo "       后果不是报错，而是选型器把这家选出来、/apply 却静默跳过，能力停在 mock"
fi
echo "       目录 $TOTAL 条，其中声明可调用 $(J "d.get('directCallableCount')" < "$D/catalog.json") 条"

# ------------------------------------------------------------------ 3. 候选评分明细
hdr "3. ★ 候选评分明细：能外部核对；时延分严格单调、不饱和"

PICKED=""
SAMPLES=0
CAP_LIST="ScriptGenerator ComplianceChecker CharacterDesigner StoryboardGenerator \
          ImageGenerator VideoGenerator TtsEngine QualityInspector VideoComposer \
          SubtitleGenerator BgmProvider"
for cap in $CAP_LIST; do
  curl -s --noproxy '*' "$BASE/api/models/select?capability=$cap&strategy=BALANCED" -H "$AUTH" \
    > "$D/sel-$cap.json"
  N=$(J "len(d.get('candidates') or [])" < "$D/sel-$cap.json")
  if [ "${N:-0}" -ge 2 ]; then
    SAMPLES=$((SAMPLES+1))
    [ -z "$PICKED" ] && PICKED="$cap"
  fi
done

if [ "$SAMPLES" -eq 0 ]; then
  skip "当前白名单下没有'≥2 个候选'的能力（纯 mock 档：catalog 里没有 mock 条目）"
  skip "时延不饱和断言未执行 —— 请按脚本头部说明用真平台白名单重启后重跑"
else
  echo "       有 ≥2 个候选的能力共 $SAMPLES 个，全部参与下面三条断言"

  R=$(python - $D/sel-*.json <<'PY'
import sys, json
bad = []
for p in sys.argv[1:]:
    d = json.load(open(p, encoding='utf-8'))
    cs = d.get('candidates') or []
    cap = d.get('capability')
    wins = [c for c in cs if c.get('won')]
    if len(wins) != 1:
        bad.append("%s 胜出者数量=%d（应为 1）" % (cap, len(wins)))
    for c in cs:
        ec, key = c.get('estCostYuanPerCall'), c.get('costRankKey')
        if c.get('free') and key != 0.0:
            bad.append("%s/%s free 但 costRankKey=%s" % (cap, c['modelId'], key))
        if ec is not None and key is not None and abs(float(key) - max(ec, 0.0)) > 1e-9:
            bad.append("%s/%s costRankKey=%s 与折算成本 %s 不符" % (cap, c['modelId'], key, ec))
        if key is not None and float(key) < 0:
            bad.append("%s/%s costRankKey<0（'免费特权'哨兵又回来了）" % (cap, c['modelId']))
print('; '.join(bad))
PY
)
  [ -z "$R" ] && ok "每个能力的候选明细都自洽：恰一个胜出者；成本键 = 折算成本；无负键（无'免费特权'哨兵）" \
    || bad "候选明细不自洽：$R"

  R=$(python - $D/sel-*.json <<'PY'
import sys, json
bad = []
for p in sys.argv[1:]:
    d = json.load(open(p, encoding='utf-8'))
    cs = [c for c in (d.get('candidates') or []) if c.get('estLatencySec') is not None]
    cs.sort(key=lambda c: c['estLatencySec'])
    for a, b in zip(cs, cs[1:]):
        # 只在**时延不同**时要求分数不同：相同时延拿相同分数本来就是对的
        # （例如 WorkBuddy 三条都是 60 秒）。旧公式 Math.min(sec,600)/600 会让
        # 600s / 900s / 1800s 三档同分 —— 那才会在这里被抓住。
        if b['estLatencySec'] > a['estLatencySec'] and b['latencyScore'] <= a['latencyScore']:
            bad.append("%s: %ss→%ss 时延更大却没得到更大分数(%s→%s)" % (
                d.get('capability'), a['estLatencySec'], b['estLatencySec'],
                a['latencyScore'], b['latencyScore']))
print('; '.join(bad))
PY
)
  [ -z "$R" ] && ok "时延分严格单调：时延更大必得更大分数（600 秒以上不再塌成同分，饱和已消除）" \
    || bad "时延项仍然饱和 —— 出现'时延更大但分数没变'：$R"

  # 单独把视频这条在 600 秒以上的档位点出来，因为旧实现的饱和正好从 600 秒开始
  R=$(python - $D/sel-VideoGenerator.json <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
cs = [c for c in (d.get('candidates') or []) if (c.get('estLatencySec') or 0) >= 600]
seen = {}
for c in cs:
    seen.setdefault(c['latencyScore'], []).append(c['estLatencySec'])
dup = {k: v for k, v in seen.items() if len(set(v)) > 1}
if dup:
    print("时延≥600 秒的候选中，不同时延拿到同一分数：%s" % dup)
elif len({c['estLatencySec'] for c in cs}) >= 2:
    print('')
else:
    print('')
PY
)
  [ -z "$R" ] && ok "视频类候选在 600 秒以上的档位各自独立成档（旧实现从这里开始全部塌成 1.0）" \
    || bad "$R"

  python - $D/sel-$PICKED.json <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
print("       样本（%s）候选明细，按均衡分排序：" % d.get('capability'))
for c in sorted(d.get('candidates') or [], key=lambda x: x.get('balancedKey') or 0):
    print("         %-26s 成本=%-9s 时延=%-6ss 成本键=%-12s 时延分=%.4f 均衡=%.4f%s" % (
        c['modelName'], c.get('estCostYuanPerCall'), c.get('estLatencySec'),
        round(c.get('costRankKey') or 0, 6), c.get('latencyScore') or 0,
        c.get('balancedKey') or 0, '   ← 胜出' if c.get('won') else ''))
PY

  for st in COST_FIRST TIME_FIRST QUALITY_FIRST BALANCED; do
    curl -s --noproxy '*' "$BASE/api/models/select?capability=$PICKED&strategy=$st" -H "$AUTH" \
      > "$D/select-$st.json"
    W=$(J "bool(d.get('winner'))" < "$D/select-$st.json")
    if [ "$W" = "True" ]; then
      ok "$st → $(J "(d.get('winner') or {}).get('modelName')" < "$D/select-$st.json")"
    else
      bad "$st 没选出胜者：$(J "d.get('reason')" < "$D/select-$st.json")"
    fi
  done

  R=$(python - "$D/select-TIME_FIRST.json" "$D/select-COST_FIRST.json" <<'PY'
import sys, json
t = (json.load(open(sys.argv[1], encoding='utf-8')).get('winner') or {})
c = (json.load(open(sys.argv[2], encoding='utf-8')).get('winner') or {})
if not t or not c:
    print('')
elif t['estLatencySec'] > c['estLatencySec']:
    print("时间优先(%ss) 竟然慢于 成本优先(%ss)" % (t['estLatencySec'], c['estLatencySec']))
else:
    print('')
PY
)
  [ -z "$R" ] && ok "时间优先的时延 ≤ 成本优先的时延（两种策略确实在按各自的取舍选）" || bad "$R"
fi

# ------------------------------------------------------------------ 4. 时延闸门
hdr "4. 时延闸门：超限候选被挡下、且如实报出（不静默丢弃、不乱顶替）"
curl -s --noproxy '*' "$BASE/api/models/plan?strategy=BALANCED&maxLatencySec=60" -H "$AUTH" > "$D/plan-gate.json"
curl -s --noproxy '*' "$BASE/api/models/plan?strategy=BALANCED&maxLatencySec=0"  -H "$AUTH" > "$D/plan-open.json"

GATE=$(J "d.get('latencyGateSec')" < "$D/plan-gate.json")
EXC=$(J "d.get('excludedByLatencyCount')" < "$D/plan-gate.json")
[ "$GATE" = "60" ] && ok "plan 回显闸门 = 60 秒/次" || bad "闸门未回显：$GATE"

if [ "${EXC:-0}" -ge 1 ]; then
  ok "有 $EXC 个候选因超过闸门而未进自动候选（如实计数，不是静默消失）"
  R=$(python - "$D/plan-gate.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
msgs = [e.get('reason', '') for it in (d.get('items') or [])
        for e in (it.get('excludedByLatency') or [])]
print(next((m for m in msgs), ''))
PY
)
  echo "       $R"
  case "$R" in
    *仍可手动指定*) ok "排除理由说明'仍可手动指定'（登记与自动候选是两件事）" ;;
    *) bad "排除理由不完整：$R" ;;
  esac
  # 候选被闸门全挡下时，必须如实说"没得选"，而不是从目录外硬塞一个
  R=$(python - "$D/plan-gate.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
for it in (d.get('items') or []):
    if it.get('excludedByLatency') and it.get('providerId') is None:
        if '闸门' not in (it.get('reason') or ''):
            bad.append("%s：候选全被挡下却没说明是闸门挡的" % it.get('capability'))
    if it.get('excludedByLatency') and it.get('providerId') is not None:
        chosen = it.get('providerId')
        if chosen in [e.get('providerId') for e in it['excludedByLatency']]:
            bad.append("%s：选中的 provider 竟然是被闸门排除的那个" % it.get('capability'))
print('; '.join(bad))
PY
)
  [ -z "$R" ] && ok "被全挡下时如实说明原因，且不会把被排除的候选又选中" || bad "$R"
else
  skip "当前白名单下没有能被闸门挡下的候选（纯 mock 档）"
fi

Z=$(J "d.get('latencyGateSec')" < "$D/plan-open.json")
[ "$Z" = "None" ] && ok "maxLatencySec=0 → 不设闸门（回显 null，保持默认行为）" || bad "0 应表示不设闸门，实际回显 $Z"

BEFORE=$(J "d.get('overrideCount')" < "$D/current.json")
AFTER=$(curl -s --noproxy '*' "$BASE/api/models/current" -H "$AUTH" | J "d.get('overrideCount')")
[ "$BEFORE" = "$AFTER" ] && ok "plan 是只读的（overrideCount 未变：$BEFORE）" || bad "plan 竟然改了路由：$BEFORE → $AFTER"

# ------------------------------------------------------------------ 5. apply 如实上报
hdr "5. apply 如实上报：改了几项、跳了几项、每项为什么"
curl -s --noproxy '*' -X POST \
  "$BASE/api/models/apply?strategy=BALANCED&capability=ScriptGenerator" -H "$AUTH" > "$D/apply.json"
R=$(python - "$D/apply.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
a, s, n = d.get('appliedCount'), d.get('skippedCount'), d.get('noCandidateCount')
if a is None or s is None or n is None:
    print("MISSING|apply 未如实回报 applied/skipped/noCandidate 三类去向")
else:
    print("%s|%s|%s|%s" % (a, s, n, a + s + n))
PY
)
echo "       applied=$(echo "$R" | cut -d'|' -f1) skipped=$(echo "$R" | cut -d'|' -f2) noCandidate=$(echo "$R" | cut -d'|' -f3)"
case "$R" in
  MISSING*) bad "$(echo "$R" | cut -d'|' -f2-)" ;;
  *'|1') ok "单能力 apply 的去向可对账：applied + skipped + noCandidate = 1（没有'消失'的项）" ;;
  *) bad "apply 的去向对不上账：$R" ;;
esac
R=$(python - "$D/apply.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
for k in ('skipped', 'noCandidate'):
    for it in (d.get(k) or []):
        if not it.get('reason'):
            bad.append("%s/%s 缺 reason" % (k, it.get('capability')))
print('; '.join(bad))
PY
)
[ -z "$R" ] && ok "每一项 skipped / noCandidate 都带人话原因（不再只留一行日志）" || bad "$R"
curl -s --noproxy '*' -X DELETE "$BASE/api/models/override?capability=ScriptGenerator" -H "$AUTH" >/dev/null

# ------------------------------------------------------------------ 收尾
hdr "汇总"
printf 'PASS=%s FAIL=%s SKIP=%s\n' "$PASS" "$FAIL" "$SKIP"
if [ "$FAIL" -eq 0 ] && [ "$SKIP" -gt 0 ]; then
  echo "（有 SKIP —— 纯 mock 档下部分断言无法执行；用真平台白名单重启后重跑可取得完整结论）"
fi
[ "$FAIL" -eq 0 ]
