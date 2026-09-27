#!/usr/bin/env bash
# =============================================================================
# 门禁：本机 MiniMax H3「预演档」接入 —— 零成本、**绝不触发任何生成任务**
#
# 它守的是三条"不会报错、只会悄悄做出很贵的决定"的假象：
#
#  ① 「只可手动指定」不能只是价格目录里的一个字段。
#     h3-local 折算成本 0 元、且标了 free —— 任何按价格排序的策略都会把它排第一。
#     所以必须**在四种策略下逐一断言都没选中它**，同时断言它被如实列出来
#     （既不能选中，也不能静默消失，否则"为什么没考虑它"就变成谜）。
#
#  ② ★ 基线不被劫持（本门禁的核心，已实测复现过）。
#     把 h3-local 写进 --drama.model.available-providers 之后，它就成了白名单里
#     **唯一**的非 mock，于是 DramaKernel.refreshBaseline 的「白名单里的非 mock」那一档
#     把它提升成 VIDEO 工序的**默认路由**。后果不是报错，而是：
#     下一次谁跑一遍演示链路，就会真的提交一个 38 分钟的本机生成任务，
#     而 /api/models/coverage 一声不吭、界面全绿。
#     第 4 节在专用实例（白名单故意只放 mock,h3-local）上直接断言 active 仍是 mock-media。
#
#     反打取证（2026-09-28 实测，用作本节的"断言有效性"证据）：
#       把 autoRoutable() 的过滤临时去掉重新打包后，
#       VideoGenerator active = h3-local   ← 陷阱复现
#       恢复过滤后 →  VideoGenerator active = mock-media
#     即：本节的断言**真的在判值**，不是恒真的装饰。
#
#  ③ 自检必须只读。probe 只做 GET /api/jobs，绝不提交任务 ——
#     "一次自检"与"一次生成"的耗时差是 2000 倍以上，第 8 节用耗时把两者钉开。
#
# 用法：
#   bash docs/verify-h3-local.sh              # 主实例用已在跑的 8080；专用实例自己拉起、跑完收掉
#   bash docs/verify-h3-local.sh --falsify    # 反打：反转全部正例，本模式**必须变红**
#   BASE=http://127.0.0.1:8080 bash docs/verify-h3-local.sh
#   W2_PORT=8081 PORT=8080 ...
#   SKIP_W2=1                                 # 只跑主实例那几节（不需要专用实例）
#
# 前置：后端以 demo 档在 $BASE 上跑着（__drama.model.available-providers 保持默认的 mock）。
#      $W2_PORT 必须空闲（本脚本要在上面起专用实例；被占用则 §2~§7 明确 SKIP，不假装通过）。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
W2_PORT="${W2_PORT:-8081}"
W2="http://127.0.0.1:$W2_PORT"
SKIP_W2="${SKIP_W2:-0}"
JAVA_BIN="${JAVA_BIN:-/d/soft/jdk-21/bin/java.exe}"
DEMO_USER="${DEMO_USER:-admin}"
DEMO_PASS="${DEMO_PASS:-admin123}"
# H3 WebUI 默认端口（插件侧同源：H3Client.DEFAULT_BASE_URL）
H3_WEBUI="${H3_WEBUI:-http://127.0.0.1:7860}"

FALSIFY=0
for a in "$@"; do
  case "$a" in
    --falsify) FALSIFY=1 ;;
    -h|--help) sed -n '2,45p' "$0"; exit 0 ;;
    *) echo "未知参数：$a" >&2; exit 2 ;;
  esac
done

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s\n' "$1"; }
skip() { SKIP=$((SKIP+1)); printf '  \033[33mSKIP\033[0m %s\n' "$1"; }
hdr()  { echo; printf '\033[1m%s\033[0m\n' "$1"; }
info() { printf '       %s\n' "$1"; }

# 断言"条件为真"。$1=描述 $2=0/非0（0 表示真）。
# FALSIFY=1 时判据取反 —— 用的是**同一个表达式**，所以反打是真反打；
# 另写一套期望值只能证明两套代码不一致，证明不了断言在判值。
want() {
  local desc="$1" cond="$2"
  if [ "$FALSIFY" = "1" ]; then
    if [ "$cond" -eq 0 ]; then bad "[反打] $desc"; else ok "[反打] $desc"; fi
  else
    if [ "$cond" -eq 0 ]; then ok "$desc"; else bad "$desc"; fi
  fi
}

# curl 一律绕代理：本机 HTTP_PROXY 会把 127.0.0.1 也绕进去（表现为 502/000）
CURL() { curl -s --noproxy '*' "$@"; }

D="$(cd "$(dirname "$0")" && pwd)/../.run/h3-gate"
mkdir -p "$D"
JAR="$(cd "$(dirname "$0")/.." && pwd)/drama-server/target/drama-server-1.0.0.jar"

# 从 JSON 文件里取一个值。$1=文件 $2=用 d 表达式的 python 片段。
#
# ★ 路径必须走 **argv**，绝不能拼进 python 源码字符串里：
#   git-bash 只对"命令参数"做 /d/... → D:\... 的路径转换，拼进 `-c` 的字符串字面量就不转换，
#   Windows 版 python 于是拿到 `/d/project/...` 这种它不认识的路径，
#   报 FileNotFoundError → 取值落空 → 断言看起来"没数据"而不是"取值失败"。
#   这正是本项目高发的"静默失效"，所以这里统一收口成一个函数。
jget() {
  python -c "import sys,json;d=json.load(open(sys.argv[1],encoding='utf-8'));print($2)" "$1" 2>/dev/null
}

# ---------------------------------------------------------------- 进程小工具

port_pid() { netstat -ano 2>/dev/null | grep LISTENING | grep ":$1 " | awk '{print $NF}' | head -1; }

kill_port() {
  local pid; pid="$(port_pid "$1")"
  [ -z "$pid" ] && return 0
  if command -v taskkill >/dev/null 2>&1; then taskkill //PID "$pid" //F >/dev/null 2>&1
  else kill "$pid" >/dev/null 2>&1; fi
  for _ in $(seq 1 20); do [ -z "$(port_pid "$1")" ] && return 0; sleep 1; done
  return 1
}

login() {
  CURL -X POST "$1/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$DEMO_USER\",\"password\":\"$DEMO_PASS\"}" \
    | python -c "import sys,json;print(json.load(sys.stdin).get('token',''))" 2>/dev/null
}

W2_PID=""
W2_LOG="$D/w2.log"
PLUGINS_DIR="$(cd "$(dirname "$JAR")/.." && pwd)/plugins"

# 起专用实例。$1 = available-providers 白名单。
#
# ★ 不用 `(cd X && java …) &` 这种子 shell 起服务：本沙箱里子 shell 起的进程会立刻死，
#   表现为"启动命令回显正常、端口却永远不通"。改成直接后台起 + 显式传绝对插件目录
#   （drama.plugins-dir 默认是 ./plugins 相对运行目录，不 cd 就必须自己给绝对路径）。
start_w2() {
  local wl="$1"
  : > "$W2_LOG"
  "$JAVA_BIN" -jar "$JAR" \
     --spring.profiles.active=demo --server.port="$W2_PORT" \
     --drama.plugins-dir="$PLUGINS_DIR" \
     --drama.model.available-providers="$wl" >> "$W2_LOG" 2>&1 &
  W2_PID=$!
  local i
  for i in $(seq 1 60); do
    [ -n "$(login "$W2")" ] && return 0
    sleep 2
  done
  return 1
}

stop_w2() {
  kill_port "$W2_PORT"
  [ -n "$W2_PID" ] && wait "$W2_PID" 2>/dev/null
  W2_PID=""
}

cleanup() { stop_w2 >/dev/null 2>&1; }
trap cleanup INT TERM EXIT

# ---------------------------------------------------------------- 主实例登录
TOKEN="$(login "$BASE")"
if [ -z "$TOKEN" ]; then
  echo "无法登录 $BASE —— 后端起了吗？（demo 档：bash docs/start-demo.sh）"
  exit 1
fi
AUTH="Authorization: Bearer $TOKEN"
CURL "$BASE/api/plugins" -H "$AUTH" > "$D/plugins.json"
CURL "$BASE/api/models/current" -H "$AUTH" > "$D/current.json"

# =============================================================================
hdr "1. 插件装载：h3-local 只注册 1 个 SPI（★ 这是「不做嵌套就会 5 倍成本」的关键）"
# =============================================================================
# 本机 H3 一次调用同时产出视频 + 对白 + 音效 + 环境音（覆盖 VIDEO/TTS/BGM/SOUND_FX/LIP_SYNC 5 项）。
# 若按 SPI 逐个注册，同一批分镜会被**五次**触发 ⇒ 5 × 38 分钟。
# 所以它只注册 VideoGenerator，其余 4 道在"模式层"标为已被上游满足，而不是各注册一个实现。
R=$(python - "$D/plugins.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
ps = d if isinstance(d, list) else d.get('plugins', [])
hit = [p for p in ps if p.get('pluginId') == 'drama.h3-local']
if not hit:
    print('MISSING|插件列表里没有 drama.h3-local')
else:
    caps = hit[0].get('capabilities') or []
    print('%d|%s' % (len(ps), ','.join(caps)))
PY
)
CNT="$(echo "$R" | cut -d'|' -f1)"
CAPS="$(echo "$R" | cut -d'|' -f2-)"
case "$R" in
  MISSING*) bad "插件列表里没有 drama.h3-local —— 插件没被装载（jar 在 drama-server/plugins/ 里吗？）" ;;
  *)
    info "共 $CNT 个插件；drama.h3-local 登记：$CAPS"
    want "drama.h3-local 已装载，且**恰好只登记 VideoGenerator**" \
         "$([ "$CAPS" = "VideoGenerator:h3-local" ] && echo 0 || echo 1)"
    # 独立断言：那 4 道被"一次调用覆盖"的能力，绝不能被注册（否则一次分镜生成 5 遍）
    MISSING_SPI=""
    for spi in TtsEngine BgmProvider SoundFxProvider LipSyncProcessor ImageGenerator; do
      case "$CAPS" in *"$spi:"*) MISSING_SPI="$MISSING_SPI $spi" ;; esac
    done
    want "未注册 TtsEngine / BgmProvider / SoundFxProvider / LipSyncProcessor（否则一次调用会被拆成 5 次生成）" \
         "$([ -z "$MISSING_SPI" ] && echo 0 || echo 1)"
    [ -n "$MISSING_SPI" ] && info "意外注册了：$MISSING_SPI"
    ;;
esac

# =============================================================================
hdr "2. 目录登记：h3-local 的字段逐条核对（0 元 ≠ 0 成本；出处与预演定位必须写明）"
# =============================================================================
W2_STARTED=0
if [ "$SKIP_W2" = "1" ]; then
  skip "SKIP_W2=1 —— 跳过 §2~§7（它们需要专用实例）"
elif [ -n "$(port_pid "$W2_PORT")" ]; then
  skip "$W2_PORT 已被占用，不敢贸然 kill —— §2~§7 全部 SKIP。请腾出该端口后重跑"
elif [ ! -f "$JAR" ]; then
  skip "找不到 $JAR —— 先 mvn package"
else
  info "拉起专用实例 $W2（白名单 mock,h3-local）…"
  if start_w2 "mock,h3-local"; then
    W2_STARTED=1
    HDR_TOK="$(login "$W2")"
    CURL "$W2/api/models/catalog" -H "Authorization: Bearer $HDR_TOK" > "$D/catalog.json"
    CURL "$W2/api/models/current"  -H "Authorization: Bearer $HDR_TOK" > "$D/current-w2.json"
  else
    skip "专用实例未就绪（看 $W2_LOG）—— §2~§7 SKIP"
  fi
fi

if [ "$W2_STARTED" = "1" ]; then
  R=$(python - "$D/catalog.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
items = [it for g in (d.get('grouped') or {}).values() for it in g['items']
         if it.get('providerId') == 'h3-local']
if not items:
    print('MISSING|价格目录里没有 h3-local 条目')
else:
    it = items[0]
    probs = []
    if not it.get('manualOnly'):
        probs.append('manualOnly=false（那它就会参与自动选型）')
    if not it.get('directCallable'):
        probs.append('directCallable=false（那就连手动指定都用不了）')
    if not it.get('free'):
        probs.append('free=false')
    if it.get('estCostYuanPerCall') != 0.0:
        probs.append('estCostYuanPerCall=%s（free 必须折算成 0.0，口径唯一）' % it.get('estCostYuanPerCall'))
    if not (it.get('sourceUrl') or '').strip():
        probs.append('缺 sourceUrl（不许凭记忆写数字）')
    if it.get('estLatencySec') is None or it['estLatencySec'] < 1000:
        probs.append('estLatencySec=%s —— 它慢得反常，时延必须如实登记成"分钟级"，否则均衡分看不出它' % it.get('estLatencySec'))
    print('%s|%s|%s|%s|%s' % (it.get('capability'), it.get('estCostYuanPerCall'),
                              it.get('estLatencySec'), it.get('modelId'),
                              '; '.join(probs)))
PY
  )
  CP="$(echo "$R" | cut -d'|' -f1)"
  if [ "$CP" = "MISSING" ]; then
    bad "$(echo "$R" | cut -d'|' -f2-)"
  else
    PROBS="$(echo "$R" | cut -d'|' -f5-)"
    info "h3-local：capability=$CP 折算成本=$(echo "$R" | cut -d'|' -f2) 元 时延=$(echo "$R" | cut -d'|' -f3) 秒 模型=$(echo "$R" | cut -d'|' -f4)"
    want "h3-local 条目的七项字段全部自洽（manualOnly / directCallable / free=0.0 / 有出处 / 时延为分钟级）" \
         "$([ -z "$PROBS" ] && echo 0 || echo 1)"
    [ -n "$PROBS" ] && info "不合规项：$PROBS"
  fi

  # ---------------------------------------------------------------------------
  # ★ 哨兵：专用实例必须真的装载了插件。
  #
  # 没有这一条，本门禁会**静默退化成"什么都没验证"**：插件的 plugins-dir 传错时
  # 内核登记 0 个 provider，于是 §3「没有自动候选」、§4「active 不是 h3-local」全都**平凡成立**，
  # 一路全绿。这个形态在本项目已经出现过太多次（"写好了但没接线"），所以必须单独钉一条：
  # 拿"插件装载数量"这个与结论无关的事实当哨兵。
  # ---------------------------------------------------------------------------
  CURL "$W2/api/plugins" -H "Authorization: Bearer $HDR_TOK" > "$D/plugins-w2.json"
  R=$(python - "$D/plugins-w2.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
ps = d if isinstance(d, list) else d.get('plugins', [])
ids = sorted(p.get('pluginId') for p in ps)
if len(ps) == 0:
    print('0|插件装载数为 0 —— 内核登记不到任何 provider，后面几节的"断言"会平凡成立（假绿）')
else:
    print('%d|%s' % (len(ps), ','.join(ids)))
PY
  )
  W2N="$(echo "$R" | cut -d'|' -f1)"
  info "专用实例装载插件 $W2N 个"
  want "★ 哨兵：专用实例装载的插件数 > 0（否则 §3~§5 会平凡成立、假绿）" \
       "$([ "${W2N:-0}" -gt 0 ] && echo 0 || echo 1)"
  want "★ 哨兵：专用实例的插件清单与主实例一致（$CNT 个）" \
       "$([ "${W2N:-0}" = "$CNT" ] && echo 0 || echo 1)"
  [ "${W2N:-0}" -eq 0 ] && info "$(echo "$R" | cut -d'|' -f2-)"

  # ---------------------------------------------------------------------------
  hdr "3. ★ 自动候选为空时如实说明：'只可手动指定' ≠ '没有可用候选'"
  # ---------------------------------------------------------------------------
  # 本实例白名单故意只放 mock,h3-local ⇒ VIDEO 没有任何**自动**候选（silflow/volc-ark 不在白名单），
  # 但 h3-local 在场。此时最怕的是含糊地说"没有候选"——那会让人以为"本地这个没配好"，
  # 而真相是"能调、只是不允许算法替你决定要不要让整条产线跑它"。
  for st in COST_FIRST TIME_FIRST QUALITY_FIRST BALANCED; do
    CURL "$W2/api/models/select?capability=VideoGenerator&strategy=$st" -H "Authorization: Bearer $HDR_TOK" \
      > "$D/w2-$st.json"
  done
  R=$(python - "$D"/w2-*.json <<'PY'
import sys, json
bad = []
for p in sys.argv[1:]:
    d = json.load(open(p, encoding='utf-8'))
    st = d.get('strategy')
    if d.get('winner'):
        bad.append("%s 竟然选出了胜者 %s" % (st, (d['winner'] or {}).get('providerId')))
    if (d.get('candidates') or []):
        bad.append("%s 的自动候选非空" % st)
    if '只可手动指定' not in (d.get('reason') or ''):
        bad.append("%s 的理由没说清是'只可手动指定'：%s" % (st, d.get('reason')))
    mo = [m.get('providerId') for m in (d.get('manualOnly') or [])]
    if mo != ['h3-local']:
        bad.append("%s 的 manualOnly=%s（应恰为 ['h3-local']，既不能选中也不能静默消失）" % (st, mo))
print('; '.join(bad))
PY
  )
  want "四种策略都无自动胜者，且理由明确指向'只可手动指定'，并如实列出 h3-local" \
       "$([ -z "$R" ] && echo 0 || echo 1)"
  [ -n "$R" ] && info "$R"
  REASON="$(jget "$D/w2-BALANCED.json" "(d.get('reason') or '')[:160]")"
  info "理由原文：$REASON"

  # ---------------------------------------------------------------------------
  hdr "4. ★★ 基线不被劫持：白名单里只有它一个非 mock，VIDEO 的 active 仍须是 mock-media"
  # ---------------------------------------------------------------------------
  # 这一节是整个门禁的核心。没有它，"把 h3-local 加进白名单"这个看起来无害的动作
  # 会静默把 VIDEO 的默认路由换成 H3 —— 下一次演示就跑 38 分钟，接口全绿。
  R=$(python - "$D/current-w2.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
v = [r for r in (d.get('routes') or []) if r.get('capability') == 'VideoGenerator']
if not v:
    print('MISSING|路由快照里没有 VideoGenerator')
else:
    print('%s|%s' % (v[0].get('active'), ','.join(v[0].get('providers') or [])))
PY
)
  ACT="$(echo "$R" | cut -d'|' -f1)"
  PROV="$(echo "$R" | cut -d'|' -f2-)"
  info "VideoGenerator active=$ACT 已注册 providers=[$PROV]"
  want "VIDEO 的默认路由仍是 mock-media（h3-local 注册了、能被手动指定，但**不许**自己变成默认）" \
       "$([ "$ACT" = "mock-media" ] && echo 0 || echo 1)"
  want "h3-local 确实已注册在 VIDEO 的可选 provider 列表里（不是『根本没装上』）" \
       "$(case "$PROV" in *h3-local*) echo 0 ;; *) echo 1 ;; esac)"
  # 顺带确认白名单没有意外放行别的能力：本档没有任何真平台白名单，所以生产类工序的 active 只能是 mock 或本地免密
  R=$(python - "$D/current-w2.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
ok = {'mock-script', 'mock-media', 'mock-distribution', 'mock-analytics', 'local-media'}
bad = ["%s→%s" % (r['capability'], r['active']) for r in (d.get('routes') or [])
       if r.get('capability') in
       ('ScriptGenerator', 'ComplianceChecker', 'CharacterDesigner', 'StoryboardGenerator',
        'ImageGenerator', 'VideoGenerator', 'QualityInspector', 'TtsEngine',
        'BgmProvider', 'SubtitleGenerator', 'VideoComposer')
       and r.get('active') not in ok]
print('; '.join(bad))
PY
)
  want "白名单（mock,h3-local）没有把任何一道工序意外放行到真平台" \
       "$([ -z "$R" ] && echo 0 || echo 1)"
  [ -n "$R" ] && info "意外路由：$R"
  info "反打取证（2026-09-28 实测）：把内核 autoRoutable 过滤临时去掉 → active=h3-local；恢复 → active=mock-media"

  # ---------------------------------------------------------------------------
  hdr "5. 「只可手动指定」必须真的能手动指定（否则这名字就是骗人的）"
  # ---------------------------------------------------------------------------
  CURL -X POST "$W2/api/models/override?capability=VideoGenerator&providerId=h3-local" -H "Authorization: Bearer $HDR_TOK" \
    > "$D/override.json"
  OKV=$(jget "$D/override.json" "d.get('ok')")
  want "override VideoGenerator → h3-local 成功（手动指定的入口是通的）" \
       "$([ "$OKV" = "True" ] && echo 0 || echo 1)"
  A2=$(CURL "$W2/api/models/current" -H "Authorization: Bearer $HDR_TOK" \
       | python -c "import sys,json;d=json.load(sys.stdin);print(next((r['active'] for r in d['routes'] if r['capability']=='VideoGenerator'),''))" 2>/dev/null)
  want "覆盖后 active 真的变成 h3-local（不是'接口说成功、路由没动'）" \
       "$([ "$A2" = "h3-local" ] && echo 0 || echo 1)"
  # 撤回到基线 —— 并且要撤回到 **mock-media**，而不是"撤回后跑到别处去了"
  CURL -X DELETE "$W2/api/models/override?capability=VideoGenerator" -H "Authorization: Bearer $HDR_TOK" >/dev/null
  A3=$(CURL "$W2/api/models/current" -H "Authorization: Bearer $HDR_TOK" \
       | python -c "import sys,json;d=json.load(sys.stdin);print(next((r['active'] for r in d['routes'] if r['capability']=='VideoGenerator'),''))" 2>/dev/null)
  want "撤销覆盖后回到基线 mock-media（基线本身没被改坏）" \
       "$([ "$A3" = "mock-media" ] && echo 0 || echo 1)"
fi

# =============================================================================
hdr "6. ★ 四种策略都不选中它 —— 即使它免费且折算成本 0 元（最便宜的那个）"
# =============================================================================
# 这一节必须用"白名单里同时有真平台"的档位，否则候选集是空的、
# "没选中它"就变成一句废话。所以换一个白名单重起专用实例。
if [ "$W2_STARTED" = "1" ]; then
  stop_w2
  info "换白名单 mock,silflow,volc-ark,h3-local 重启专用实例…"
  if start_w2 "mock,silflow,volc-ark,h3-local"; then
    TOK2="$(login "$W2")"
    for st in COST_FIRST TIME_FIRST QUALITY_FIRST BALANCED; do
      CURL "$W2/api/models/select?capability=VideoGenerator&strategy=$st" -H "Authorization: Bearer $TOK2" \
        > "$D/b-$st.json"
    done
    CURL "$W2/api/models/plan?strategy=BALANCED" -H "Authorization: Bearer $TOK2" > "$D/plan.json"

    R=$(python - "$D"/b-*.json <<'PY'
import sys, json
bad = []
for p in sys.argv[1:]:
    d = json.load(open(p, encoding='utf-8'))
    st = d.get('strategy')
    w = d.get('winner') or {}
    if not w:
        bad.append("%s 没选出胜者：%s" % (st, d.get('reason')))
        continue
    if w.get('providerId') == 'h3-local':
        bad.append("%s 选中了 h3-local（它成本 0 元、最便宜，按价格必排第一 ⇒ manualOnly 没生效）" % st)
    if any(c.get('providerId') == 'h3-local' for c in (d.get('candidates') or [])):
        bad.append("%s 的自动候选明细里出现了 h3-local" % st)
    mo = [m.get('providerId') for m in (d.get('manualOnly') or [])]
    if mo != ['h3-local']:
        bad.append("%s 的 manualOnly=%s（应恰为 ['h3-local']）" % (st, mo))
print('; '.join(bad))
PY
    )
    want "四策略都有正常胜者（真平台在场），且没有一种选中 h3-local" \
         "$([ -z "$R" ] && echo 0 || echo 1)"
    [ -n "$R" ] && info "$R"
    for st in COST_FIRST TIME_FIRST QUALITY_FIRST BALANCED; do
      # 路径走 argv（jget），不拼进 python 源码 —— 见 jget 的注释
      python -c "
import json,sys;d=json.load(open(sys.argv[1],encoding='utf-8'));w=d.get('winner') or {}
print('         %-14s → %-12s 成本=%-6s 时延=%-6ss' % (sys.argv[2], w.get('providerId'), w.get('estCostYuanPerCall'), w.get('estLatencySec')))
" "$D/b-$st.json" "$st" 2>/dev/null
    done
    info "（对照：h3-local 成本 0.0 元 / 时延 2256 秒 —— 若它参与自动选型，COST_FIRST 必然选它）"

    # 候选/被排除的条目都要能被外部核对，不能只在结论里体现
    R=$(python - "$D/plan.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
bad = []
if not d.get('manualOnlyCount'):
    bad.append('plan 的 manualOnlyCount 为空/0')
if '只可手动指定' not in (d.get('manualOnlyNote') or ''):
    bad.append('plan 缺 manualOnlyNote 人话说明：%s' % d.get('manualOnlyNote'))
for it in (d.get('items') or []):
    if it.get('capability') == 'VideoGenerator':
        mo = [m.get('providerId') for m in (it.get('manualOnly') or [])]
        if mo != ['h3-local']:
            bad.append('plan 里 VideoGenerator 的 manualOnly=%s' % mo)
print('; '.join(bad))
PY
    )
    want "plan 汇总里也如实上报 manualOnly（计数 + 人话说明 + 逐项列出）" \
         "$([ -z "$R" ] && echo 0 || echo 1)"
    [ -n "$R" ] && info "$R"
    NOTE="$(jget "$D/plan.json" "(d.get('manualOnlyNote') or '')[:170]")"
    info "$NOTE"
    stop_w2
    W2_STARTED=0
  else
    skip "换白名单后专用实例未就绪（看 $W2_LOG）—— §6 SKIP"
  fi
else
  skip "§6 需要专用实例（白名单含真平台那档），已跳过"
fi

# =============================================================================
hdr "7. 主实例（demo 档）基线核对：VIDEO 仍是 mock-media，h3-local 没抢到默认路由"
# =============================================================================
R=$(python - "$D/current.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
v = [r for r in (d.get('routes') or []) if r.get('capability') == 'VideoGenerator']
print(v[0].get('active') if v else 'MISSING')
PY
)
info "demo 档 VideoGenerator active=$R"
want "demo 档 VIDEO 的 active 是 mock-media（新增插件没有在默认档位抢走基线）" \
     "$([ "$R" = "mock-media" ] && echo 0 || echo 1)"
OV=$(jget "$D/current.json" "d.get('overrideCount')")
want "主实例没有任何遗留的手动覆盖（overrideCount=$OV）" \
     "$([ "$OV" = "0" ] && echo 0 || echo 1)"

# =============================================================================
hdr "8. ★ 自检只读：probe 只查队列，绝不提交任务（用耗时把两者钉开）"
# =============================================================================
# 一次 H3 生成实测中位 2256 秒；一次只读自检应该是毫秒级。所以"耗时"就是判据。
# 另外：WebUI 不可达时**必须如实失败**并给出启动方式，不能返回"已触发"或假装成功。
T0=$(date +%s)
CURL -X POST "$BASE/api/models/probe?providerId=h3-local&capability=VideoGenerator" -H "$AUTH" > "$D/probe.json"
T1=$(date +%s)
ELAPSED=$((T1-T0))
info "probe 返回（耗时 ${ELAPSED}s）：$(cat "$D/probe.json" | head -c 400)"
R=$(python - "$D/probe.json" <<'PY'
import sys, json
d = json.load(open(sys.argv[1], encoding='utf-8'))
probs = []
if 'ok' not in d:
    probs.append('响应里没有 ok 字段 —— 无法判断自检结论')
detail = d.get('detail') or d.get('message') or ''
if len(detail.strip()) < 10:
    probs.append('结论没有 detail/说明，无法据此行动')
if not (d.get('ok')):
    if 'WebUI' not in detail and 'start' not in detail.lower() and '启动' not in detail:
        probs.append('自检失败却没给出"怎么让它可用"（应说明启动方式）')
blob = json.dumps(d, ensure_ascii=False)
# ★ "报了错但等于没说" 的典型形态：异常 getMessage() 是 null，于是渲染成「不可达：null」。
#   用户看到 null 既不知道是端口错还是没启动 —— 这一条专门钉它。
for f in ('message', 'detail'):
    v = d.get(f) or ''
    if '：null' in v or ':null' in v or v.strip() in ('null', '(null)'):
        probs.append('%s 里出现了裸的 null（异常消息为空时退到异常类名，不能把 null 直接印给用户）' % f)
# 只读证据：响应里不该出现"已提交任务"的痕迹
for k in ('jobId', 'outputDir', 'job_id'):
    if k in blob:
        probs.append('响应里出现 %s —— 自检疑似提交了任务' % k)
print('; '.join(probs))
PY
)
want "probe 给出明确结论 + 可行动的说明，且没有提交任务的痕迹（只读）" \
     "$([ -z "$R" ] && echo 0 || echo 1)"
[ -n "$R" ] && info "$R"
want "自检耗时 ${ELAPSED}s < 20s（一次真实生成要 2000+ 秒，两者不可能混淆）" \
     "$([ "$ELAPSED" -lt 20 ] && echo 0 || echo 1)"
# WebUI 在不在，结论文字不同，但都必须是"结论明确"的 —— 这里只做如实记录，不做硬断言。
if CURL -o /dev/null -m 3 -w '%{http_code}' "$H3_WEBUI/" | grep -qE '^(2|3|4)'; then
  info "H3 WebUI（$H3_WEBUI）当前可达 ⇒ probe 应报'可达'+队列情况"
else
  info "H3 WebUI（$H3_WEBUI）当前不可达 ⇒ probe 必须报'不可达'并给出启动方式（本机常态）"
fi

# =============================================================================
hdr "汇总"
# =============================================================================
printf 'PASS=%s FAIL=%s SKIP=%s\n' "$PASS" "$FAIL" "$SKIP"
if [ "$FALSIFY" = "1" ]; then
  if [ "$FAIL" -gt 0 ]; then
    echo "[✓] 反打模式：断言确实变红了 —— 这些断言在判值，不是恒真的装饰。"
  else
    echo "[x] 反打模式竟然全绿 —— 断言是橡皮图章，必须重修。"
  fi
  exit 0
fi
[ "$SKIP" -gt 0 ] && echo "（有 SKIP —— 见上文说明；SKIP 不等于通过）"
[ "$FAIL" -eq 0 ]
