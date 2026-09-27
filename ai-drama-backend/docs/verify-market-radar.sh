#!/usr/bin/env bash
# =============================================================================
# 市场雷达门禁 —— 零成本（只抓公开榜单页，不调用任何模型）
#
# 它守的是这个模块**整整一轮都没有数据**的根因：
#
#   ① 采集执行者缺失。MarketDataProvider / 实体 / Repository / 接口 / 前端页面
#      全部就绪，但**没有任何一处代码调用过 fetch()** —— MarketController.collect()
#      返回一句"采集任务已触发"，ScheduledJobs.marketCollect() 只打一行日志。
#      于是接口永远成功、表里永远 0 行，而且**不报任何错**（这正是它藏得住的原因）。
#      第 1 节用静态断言把坑钉死：谁把采集调用删回"只打日志"，门禁立刻红。
#
#   ② 幂等。同一源同一天重复采集，条数必须**不变**（先删后插的快照语义）。
#      若哪天改成"追加"，条数会翻倍，"今日榜单"会出现同一部剧两条。
#
#   ③ 诚实性。首次采集（库里只有一份快照）时"新上榜"必须是**空数组** ——
#      没有基准就没有变化，把全部条目报成"新"是编造。notes 里要能看到口径声明。
#
# 用法：
#   bash docs/verify-market-radar.sh
#   BASE=http://127.0.0.1:8080 bash docs/verify-market-radar.sh
#
# 前置：后端已启动，market-source 插件已加载。
# 网络：需要能访问 hongguoduanju.com。抓不到时明确 FAIL 并打印后端返回的失败明细，
#       而不是静默全绿。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PASS=0; FAIL=0; SKIP=0

ok()   { PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s\n' "$1"; }
skip() { SKIP=$((SKIP+1)); printf '  \033[33mSKIP\033[0m %s\n' "$1"; }
hdr()  { echo; printf '\033[1m%s\033[0m\n' "$1"; }

J() { python -c "import sys,json;d=json.load(sys.stdin);print(${1})" 2>/dev/null; }

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
D="$ROOT/.run/verify-market"
mkdir -p "$D"

# ------------------------------------------------------------------ 1. 静态：执行者必须存在
hdr "1. ★ 采集执行链路真的存在（防回归到"只打日志"）"

CALLS=$(grep -rn '\.fetch(' "$ROOT/drama-server/src/main/java" --include='*.java' 2>/dev/null | wc -l)
if [ "$CALLS" -ge 1 ]; then
  ok "宿主侧有 $CALLS 处调用 MarketDataProvider.fetch()（修复前是 0 处）"
else
  bad "宿主侧**没有任何** fetch() 调用 → 采集链路又断回空了"
  echo "       这正是"市场看盘没有数据"的原始根因：接口返回成功，表里永远 0 行"
fi

grep -q 'class MarketCollectService' \
  "$ROOT/drama-server/src/main/java/com/drama/server/market/MarketCollectService.java" 2>/dev/null \
  && ok "MarketCollectService 存在" \
  || bad "缺 MarketCollectService（采集执行者）"

grep -q 'marketCollectService.collectToday()' \
  "$ROOT/drama-server/src/main/java/com/drama/server/service/ScheduledJobs.java" 2>/dev/null \
  && ok "定时任务真正调用采集（不是只 log.info）" \
  || bad "ScheduledJobs 没有调用采集 —— 每日雷达不会产出数据"

# 正向断言：collect() 必须**真的调用采集服务**。
# 比"不出现某文案"稳 —— 负向断言容易被注释里的历史说明误伤（本脚本 v1 就栽在这）。
if grep -q 'collectService.collect(' \
   "$ROOT/drama-server/src/main/java/com/drama/server/web/MarketController.java" 2>/dev/null; then
  ok "MarketController.collect() 真的调用 MarketCollectService 并返回其报告"
else
  bad "MarketController.collect() 没有调用采集服务 —— 又变回"只返回一句成功"的空壳"
fi

# 假成功文案：正则只匹配**代码里的字符串字面量**（put("message", "采集任务已触发")），
# 刻意避开 javadoc 里对该 bug 的历史说明。
if grep -qE 'put\("message", *"采集任务已触发' \
   "$ROOT/drama-server/src/main/java/com/drama/server/web/MarketController.java" 2>/dev/null; then
  bad "collect() 里又出现了「采集任务已触发」这种假成功文案"
else
  ok "collect() 不再返回「已触发」式假消息（注释里的历史说明不计）"
fi

# ------------------------------------------------------------------ 2. 登录并采集
hdr "2. 触发采集（真的执行，不是假装）"

TOKEN=$(curl -s --noproxy '*' -X POST "$BASE/api/auth/login" \
        -H 'Content-Type: application/json' \
        -d '{"username":"admin","password":"admin123"}' | J "d.get('token','')")
if [ -z "$TOKEN" ]; then
  echo "无法登录 $BASE —— 后端起了吗？"
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"

BEFORE=$(curl -s --noproxy '*' "$BASE/api/market/rankings" -H "$AUTH" | J "d.get('count',0)")
BEFORE="${BEFORE:-0}"

CODE=$(curl -s --noproxy '*' -o "$D/collect.json" -w '%{http_code}' \
       -X POST "$BASE/api/market/collect" -H "$AUTH")
if [ "$CODE" != "200" ]; then
  bad "POST /api/market/collect 返回 HTTP $CODE（应当 200）"
  echo "       后端返回：$(J "d.get('message', d.get('error',''))" < "$D/collect.json")"
  echo "       采集失败时**必须显式失败**——把失败说成"已触发"正是原来的 bug 形态"
  Fetched=0
else
  ok "POST /api/market/collect 返回 200"
  Fetched=$(J "d.get('fetched',0)" < "$D/collect.json")
  SourceId=$(J "d.get('sourceId','')" < "$D/collect.json")
  UsedSeed=$(J "str(d.get('usedSeed'))" < "$D/collect.json")
  ok "本次采集 $Fetched 条，来源 $SourceId${UsedSeed:+（usedSeed=$UsedSeed）}"
  [ "${Fetched:-0}" -gt 0 ] && ok "fetched > 0（真的取到数据了）" || bad "fetched = $Fetched，没取到数据"
fi

# ------------------------------------------------------------------ 3. 落库一致 + 幂等
hdr "3. 落库与幂等（同源同日重采，条数必须不变）"

AFTER=$(curl -s --noproxy '*' "$BASE/api/market/rankings" -H "$AUTH" | J "d.get('count',0)")
AFTER="${AFTER:-0}"

if [ "${Fetched:-0}" -gt 0 ]; then
  if [ "$AFTER" = "$Fetched" ]; then
    ok "落库条数($AFTER) == 采集条数($Fetched)"
  else
    bad "落库条数($AFTER) != 采集条数($Fetched) —— 说明写入有增减，不忠实"
  fi
else
  skip "采集未成功，跳过落库一致性断言"
fi

CODE2=$(curl -s --noproxy '*' -o "$D/collect2.json" -w '%{http_code}' \
        -X POST "$BASE/api/market/collect" -H "$AUTH")
AFTER2=$(curl -s --noproxy '*' "$BASE/api/market/rankings" -H "$AUTH" | J "d.get('count',0)")
AFTER2="${AFTER2:-0}"

if [ "$CODE2" = "200" ] && [ "$AFTER2" = "$AFTER" ]; then
  ok "重复采集后条数不变（$AFTER → $AFTER2）：先删后插的幂等生效"
elif [ "$CODE2" != "200" ]; then
  bad "第二次采集返回 HTTP $CODE2"
else
  bad "重复采集后条数从 $AFTER 变成 $AFTER2 —— 实现退化成了"追加""
fi

curl -s --noproxy '*' "$BASE/api/market/rankings" -H "$AUTH" > "$D/rankings.json"

# ------------------------------------------------------------------ 4. 红果四赛道与字段
hdr "4. 红果赛道完整性 + 字段合理性"

R=$(python - "$D/rankings.json" 2>&1 <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
items = d.get('items') or []
bad = []
plats = sorted({i.get('platform') for i in items})
want = {'hongguo-all', 'hongguo-human', 'hongguo-comic', 'hongguo-ai'}
if not want.issubset(set(plats)):
    bad.append("缺赛道 %s（实到 %s）" % (sorted(want - set(plats)), plats))
for i in items:
    t = i.get('title')
    if not t or not str(t).strip():
        bad.append("空剧名 rank=%s" % i.get('rank'))
    r = i.get('rank')
    if not isinstance(r, int) or r <= 0:
        bad.append("非法名次 %r（标题 %s）" % (r, t))
    rd = i.get('releaseDate')
    if rd:
        try:
            import datetime; datetime.date.fromisoformat(str(rd))
        except ValueError:
            bad.append("发行日期不是 YYYY-MM-DD: %r（%s）" % (rd, t))
    h = i.get('heat')
    if h is None or (isinstance(h, (int, float)) and h < 0):
        bad.append("热度非法 %r（%s）" % (h, t))
print('; '.join(bad[:8]))
PY
)
if [ -z "$R" ]; then
  ok "四个赛道齐全，且剧名/名次/发行日期/热度字段均合法"
else
  bad "字段问题：$R"
fi
DIST=$(python - "$D/rankings.json" 2>/dev/null <<'PY'
import sys, json
from collections import Counter
d = json.load(open(sys.argv[1], encoding='utf-8'))
c = Counter(i['platform'] for i in d.get('items') or [])
print(', '.join('%s=%d' % kv for kv in sorted(c.items())))
PY
)
echo "       赛道分布：${DIST:-（读取失败）}"

# 红果不提供绝对热度：heat 必须落在 [1, 同赛道条数] 内（排名代理值的可证伪特征）
R=$(python - "$D/rankings.json" 2>&1 <<'PY'
import sys, json
from collections import Counter
d = json.load(open(sys.argv[1], encoding='utf-8'))
items = d.get('items') or []
size = Counter(i['platform'] for i in items)
bad = []
for i in items:
    h, p = i.get('heat'), i['platform']
    if h is not None and not (1 <= h <= size[p]):
        bad.append("%s heat=%s 超出 [1,%d]" % (i.get('title'), h, size[p]))
print('; '.join(bad[:6]))
PY
)
[ -z "$R" ] && ok "heat 全部落在赛道条数范围内（与"排名代理值"口径一致，非伪造播放量）" \
         || bad "heat 越界：$R"

# ------------------------------------------------------------------ 4.5 热榜筛选
hdr "4.5 ★ 热榜筛选真的生效（platform / genre 不许再被静默忽略）"

MC="$ROOT/drama-server/src/main/java/com/drama/server/web/MarketController.java"

# 静态①：genre 参数必须真的声明 —— 修复前后端**根本没有这个参数**，
# Spring 对多余的 query 参数是静默丢弃：不报错、不提示、就是没效果。
grep -q 'String genre' "$MC" 2>/dev/null \
  && ok "rankings 声明了 genre 参数（修复前没这个参数，题材框必为摆设）" \
  || bad "rankings 缺 genre 参数 → 题材筛选框又会变成摆设"

# 静态②：platform 不许再依赖 date 才生效 —— 前端从不传 date，
# 一旦退回这种写法，选任何赛道都会走"最近一次采集"分支返回全量。
if grep -q 'date != null && platform != null' "$MC" 2>/dev/null; then
  bad "rankings 又退回「platform 只在 date 非空时生效」的写法 —— 前端不传 date，筛选会再次静默失效"
else
  ok "platform 不再依赖 date 才生效（修复前的静默失效点）"
fi

AL=$(curl -s --noproxy '*' "$BASE/api/market/rankings" -H "$AUTH")
TOT=$(echo "$AL" | J "d.get('count',0)")
TOT=${TOT:-0}

if [ "$TOT" -eq 0 ]; then
  skip "热榜无数据，动态筛选断言跳过（先跑一次采集再验）"
else
  # 动态①：不存在的值必须返回 0 条。
  # 这是整套断言里最强的一条：修复前传任何值都返回全量，"参数被忽略"当场暴露。
  for PAIR in "platform=__no_such_platform__|平台" "genre=__no_such_genre__|题材"; do
    Q="${PAIR%%|*}"; NAME="${PAIR##*|}"
    N=$(curl -s --noproxy '*' --get --data-urlencode "$Q" \
          "$BASE/api/market/rankings" -H "$AUTH" | J "d.get('count',-1)")
    if [ "$N" = "0" ]; then
      ok "${NAME}筛选传不存在的值 → 0 条（修复前照样返回全量 $TOT 条 = 参数被丢）"
    else
      bad "${NAME}筛选传不存在的值返回 ${N} 条 → 参数仍被静默忽略"
    fi
  done

  # 动态②：真值筛选必须"收窄"且"纯净"（不越界混入别的取值）
  SPEC=$(echo "$AL" | J "(d.get('availablePlatforms') or [''])[0]")
  P=$(curl -s --noproxy '*' --get --data-urlencode "platform=$SPEC" "$BASE/api/market/rankings" -H "$AUTH")
  PC=$(echo "$P" | J "d.get('count',0)"); PC=${PC:-0}
  PB=$(echo "$P" | J "len({i['platform'] for i in d.get('items',[])})"); PB=${PB:-0}
  if [ "$PC" -gt 0 ] && [ "$PC" -lt "$TOT" ]; then
    ok "platform=$SPEC → $PC 条（全量 $TOT，确实收窄）"
  else
    bad "platform=$SPEC 没收窄：$PC / $TOT（应 0 < count < 全量）"
  fi
  [ "$PB" -eq 1 ] && ok "筛选结果只含 1 个赛道（无越界混入）" || bad "筛选结果混入 $PB 个赛道"

  GSPEC=$(echo "$AL" | J "(d.get('availableGenres') or [''])[0]")
  G=$(curl -s --noproxy '*' --get --data-urlencode "genre=$GSPEC" "$BASE/api/market/rankings" -H "$AUTH")
  GC=$(echo "$G" | J "d.get('count',0)"); GC=${GC:-0}
  GB=$(echo "$G" | J "len({i.get('genre') for i in d.get('items',[])})"); GB=${GB:-0}
  [ "$GC" -gt 0 ] && ok "genre=$GSPEC → $GC 条（题材筛选收窄成功）" \
                  || bad "genre=$GSPEC 返回 0 条 → 题材筛选没生效"
  [ "$GB" -eq 1 ] && ok "题材筛选结果只含 1 个题材" || bad "题材筛选结果混入 $GB 个题材"

  # 动态③：可选项全集不许随筛选塌缩。
  # 原实现从 rankings.items 现算下拉选项，选中一个赛道后下拉里就只剩它，换不回去。
  AF=$(echo "$P" | J "len(d.get('availablePlatforms') or [])"); AF=${AF:-0}
  AT=$(echo "$AL" | J "len(d.get('availablePlatforms') or [])"); AT=${AT:-0}
  if [ "$AF" -eq "$AT" ] && [ "$AT" -gt 1 ]; then
    ok "筛选后下拉可选项仍是全集（$AT 项，不会塌缩成一个值）"
  else
    bad "筛选后可选项从 $AT 塌缩到 $AF —— 用户换不回其他赛道"
  fi

  # 动态④：applied 回显生效的采集日与条件，让"筛了什么"可核对
  AP=$(echo "$P" | J "(d.get('applied') or {}).get('date')")
  AQ=$(echo "$P" | J "(d.get('applied') or {}).get('platform')")
  if [ -n "$AP" ] && [ "$AP" != "None" ] && [ "$AQ" = "$SPEC" ]; then
    ok "applied 回显采集日与条件（$AP / $AQ）"
  else
    bad "applied 回显不完整：date=$AP platform=$AQ（期望 $SPEC）"
  fi
fi

# ------------------------------------------------------------------ 5. 雷达诚实性
hdr "5. 雷达诚实性（无基准不编变化；口径必须披露）"

curl -s --noproxy '*' "$BASE/api/market/radar" -H "$AUTH" > "$D/radar.json"

HAS=$(J "str(d.get('hasData'))" < "$D/radar.json")
[ "$HAS" = "True" ] && ok "radar hasData=true" || bad "radar hasData=$HAS（采到了数据却报无数据）"

# ★ 天数口径必须取自 **radar 自己披露的基准**，不能拿 /api/market/rankings 的日期数凑。
#   曾经的写法是"rankings 里 distinct collectedDate 的个数 = 快照天数"，但 rankings 默认
#   只返回**最新一天**，与 radar 实际用来做对比的基准毫无关系 —— 于是 demo 库一旦攒到
#   第二天快照，radar 正确地输出「新上榜」，门禁却判成"只有 1 天却编变化"，天天假红。
#   误报与没牙一样有害：人会开始无视红色（README §2.16）。
# ★ 注意 2>&1：python 出错时必须把错误变成 R 的内容，否则 R 为空会被判成 PASS。
R=$(python - "$D/radar.json" 2>&1 <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
notes = ' '.join(d.get('notes') or [])
if '代理值' not in notes:
    bad.append('notes 未披露「热度是排名代理值」这一口径')

fr = d.get('freshness') or {}
# ★ 「键不存在」与「键存在但为空串」是两件事，必须分开判：
#   前者 = 服务端根本没披露（门禁要红），后者 = 第一份快照（正确语义）。
#   这正是全局 non_null 那个坑的镜像（README §2.15）。
has_field = 'baselineDate' in fr
baseline = str(fr.get('baselineDate') or '').strip()
gap = fr.get('baselineGapDays') or 0
ne = d.get('newEntries') or []

if not has_field:
    bad.append('freshness 缺 baselineDate 字段 —— 「新上榜」的对比基准无从核验'
               '（该键必须恒存在，空串表示第一份快照）')
elif not baseline:
    # 第一份快照：不许输出"变化"，且必须说明为什么
    if ne:
        bad.append('只有 1 天快照却输出了 %d 条「新上榜」—— 没有基准就没有变化，这是编造'
                   % len(ne))
    if '第一份' not in notes:
        bad.append('只有 1 天快照却没有说明「这是第一份快照」')
else:
    # 有基准：允许输出变化，但"跟哪天比"必须可核验
    if fr.get('comparable') is not True:
        bad.append('baselineDate=%s 却 comparable 非 true —— 口径自相矛盾' % baseline)
    if gap > 1 and '相隔' not in notes:
        bad.append('基准与最新快照相隔 %d 天（有采集缺口）却输出了变化，'
                   'notes 未说明这不是单日变化' % gap)
print('; '.join(bad))
PY
)
if [ -z "$R" ]; then
  ok "口径已披露；变化与基准自洽（有基准必披露 baselineDate 与缺口天数）"
else
  bad "$R"
fi

R=$(python - "$D/radar.json" 2>&1 <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
for p in d.get('platformBreakdown') or []:
    lab = p.get('label') or ''
    if not any('\u4e00' <= c <= '\u9fa5' for c in lab):
        bad.append("赛道 %s 的 label 无中文：%r" % (p.get('platform'), lab))
for s in d.get('sources') or []:
    lab = s.get('label') or ''
    if not any('\u4e00' <= c <= '\u9fa5' for c in lab):
        bad.append("数据源 %s 的 label 无中文：%r" % (s.get('sourceId'), lab))
print('; '.join(bad[:6]))
PY
)
[ -z "$R" ] && ok "赛道与数据源展示名均已中文化" || bad "未中文化：$R"

# ------------------------------------------------------------------ 6. 市场偏好（供剧本生成注入）
hdr "6. 市场偏好摘要（剧本生成前的前置调研）"

curl -s --noproxy '*' "$BASE/api/market/preference" -H "$AUTH" > "$D/pref.json"
R=$(python - "$D/pref.json" 2>&1 <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
if not d.get('available'):
    bad.append("available=false（已有榜单却报无偏好）")
else:
    if not d.get('dataDate'):
        bad.append("缺 dataDate")
    txt = d.get('text') or ''
    if not txt.strip():
        bad.append("text 为空 —— 注入剧本的将是空话")
    if d.get('dataDate') and str(d['dataDate']) not in txt:
        bad.append("text 里没有数据日期，无法溯源")
    if not (d.get('topGenres') or []):
        bad.append("缺 topGenres")
print('; '.join(bad))
PY
)
if [ -z "$R" ]; then
  ok "偏好摘要有数据日期、题材与可注入文本"
else
  bad "$R"
fi

# 注入契约：StageRequest 里的键名两边必须一致（写错一个字母会静默失效）
# ⚠ 这里必须指向**真正的组装点 RequestFactory**。曾经把注入写在 PipelineOrchestrator.buildRequest()
#    ——那是个零调用点的死方法，编译通过、门禁全绿，但市场偏好从未到达插件（剧本摘要显示"无市场参考"）。
if grep -q 'MARKET_CONTEXT_KEY' "$ROOT/drama-plugin-api/src/main/java/com/drama/plugin/api/dto/StageRequest.java" \
   && grep -q 'MARKET_CONTEXT_KEY' "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/RequestFactory.java" \
   && grep -q 'StageKey.SCRIPT' "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/RequestFactory.java" \
   && grep -qr 'marketContext()' "$ROOT/plugins/real-model-plugin/src/main/java" 2>/dev/null; then
  ok "注入契约闭合：宿主在 RequestFactory 写入键（SCRIPT 守卫）与 插件读取键 同源（常量）"
else
  bad "注入契约不闭合：写入点不在 RequestFactory（或少了 SCRIPT 守卫），或插件没读 marketContext()"
  echo "       字符串写错一个字母**不会报错**，只会让注入静默失效"
fi

# 防回归：请求组装必须唯一收口在 RequestFactory。
# 编排器里再出现 new StageRequest(...) 就是又开了第二个组装点 —— 注入必然在其中一条路径上失效。
# 注意：grep -c 无匹配时**会打印 0 且退出码为 1**，所以不能再接 `|| echo 0`（那会得到 "0\n0"）。
N_ORCH=$(grep -c 'new StageRequest(' \
  "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/PipelineOrchestrator.java" 2>/dev/null)
N_ORCH=${N_ORCH:-0}
N_FACTORY=$(grep -c 'new StageRequest(' \
  "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/RequestFactory.java" 2>/dev/null)
N_FACTORY=${N_FACTORY:-0}
if [ "$N_ORCH" = "0" ] && [ "$N_FACTORY" = "1" ]; then
  ok "请求组装唯一收口在 RequestFactory（编排器 0 处、工厂 1 处）"
else
  bad "请求组装点不唯一：编排器 $N_ORCH 处 / 工厂 $N_FACTORY 处 —— 多一条路径就多一处注入会静默失效"
fi

# 防回归：宿主必须把市场摘要真的放进 PipelineContext（否则 RequestFactory 永远读到 null）
if grep -q 'marketContextOrNull(' "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/PipelineOrchestrator.java" \
   && grep -q 'new PipelineContext(' "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/PipelineOrchestrator.java" \
   && grep -q 'marketContext' "$ROOT/drama-server/src/main/java/com/drama/server/pipeline/PipelineContext.java"; then
  ok "流水线启动时把市场摘要写入 PipelineContext"
else
  bad "市场摘要没有进入 PipelineContext：注水管道在启动处就断了"
fi

# ------------------------------------------------------------------ 7. ★ 端到端：偏好真的到达插件
hdr "7. ★ 端到端：市场偏好真的注入到剧本生成（跑一次真实流水线）"

# 上面全是静态断言，只能证明"代码写在某处"。这里真的建一个项目跑一遍，
# 从**插件自己写的日志**确认它收到了市场参考。
# 这一步不是锦上添花：注入曾经写在 PipelineOrchestrator.buildRequest()（零调用点的死方法）里，
# 编译通过、静态断言全绿，而运行日志白纸黑字写着"无市场参考" —— 只有跑起来才看得见。
PID=$(curl -s --noproxy '*' -X POST "$BASE/api/dramas" -H "$AUTH" \
      -H 'Content-Type: application/json' \
      -d '{"title":"市场注入验证剧","theme":"都市","style":"写实","episodeCount":1,"scenesPerEpisode":2}' \
      | J "d.get('id') or d.get('projectId') or ''")

if [ -z "$PID" ]; then
  bad "创建剧目失败，无法做端到端注入验证"
else
  curl -s --noproxy '*' -X POST "$BASE/api/dramas/$PID/start" -H "$AUTH" > "$D/start.json" 2>/dev/null

  SCRIPT_LINE=""
  for _ in $(seq 1 45); do
    SCRIPT_LINE=$(curl -s --noproxy '*' "$BASE/api/dramas/$PID/logs?level=INFO" -H "$AUTH" 2>/dev/null \
      | python -c "
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    d = []
for l in (d if isinstance(d, list) else []):
    if l.get('stage') == 'SCRIPT' and '完成' in str(l.get('message', '')):
        print(l['message']); break
" 2>/dev/null)
    [ -n "$SCRIPT_LINE" ] && break
    sleep 1
  done

  if [ -z "$SCRIPT_LINE" ]; then
    bad "45 秒内没等到 SCRIPT 阶段完成日志（后端没在跑，或剧本阶段卡住）"
  elif printf '%s' "$SCRIPT_LINE" | grep -q '已载入市场参考'; then
    ok "插件日志确认收到市场参考：…$(printf '%s' "$SCRIPT_LINE" | tail -c 40)"
  else
    bad "剧本阶段**没有**拿到市场参考 —— 榜单在库里、偏好接口 available=true，插件却读到 null"
    echo "       实测日志：$SCRIPT_LINE"
    echo "       注水管道断在宿主侧：查 RequestFactory 是否是唯一的请求组装点"
  fi
fi

# ------------------------------------------------------------------ 汇总
echo
printf '\033[1m汇总\033[0m  PASS=%d  FAIL=%d  SKIP=%d\n' "$PASS" "$FAIL" "$SKIP"
[ "$FAIL" -eq 0 ] || exit 1
