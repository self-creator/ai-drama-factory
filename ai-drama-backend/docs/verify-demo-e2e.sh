#!/usr/bin/env bash
# =============================================================================
# demo 档端到端联调（隔离数据 + 全流程打通）
#
# 用法： bash docs/verify-demo-e2e.sh
#
# 与 verify-frontend-e2e.sh 的区别：
#   后者跑**默认档**，验证"COMPOSE 复验门按设计拒绝 mock 无声成片"；
#   本脚本跑 **demo 档**（--spring.profiles.active=demo），验证 11 道工序**能跑到 COMPLETED**、
#   成片可下载且**确实含音轨**、分发链路可用 —— 即"所有流程打通"。
#
# 沙箱约束：启动 + 测试 + 清理必须写在同一次进程调用内（用 trap EXIT 收口）。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" && pwd)"
cd "$ROOT"

JAVA=/d/soft/jdk-21/bin/java.exe
NODE_BIN=/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3
FFMPEG="$ROOT/.tools/ffmpeg/ffmpeg.exe"
# 本机 curl 必须绕代理：宿主注入了 HTTP(S)_PROXY
CURL() { curl -s --noproxy '*' "$@"; }
API=http://127.0.0.1:8080/api
LOG=/tmp/drama-demo-e2e

rm -rf "$LOG"; mkdir -p "$LOG"
PASS=0; FAIL=0
ok()  { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad() { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr() { echo; echo "=== $1 ==="; }

cleanup() {
  echo; echo "--- 清理进程 ---"
  for p in "${BE_PID:-}" "${FE_PID:-}"; do
    [ -n "$p" ] && kill "$p" 2>/dev/null
  done
  sleep 1
  for p in "${BE_PID:-}" "${FE_PID:-}"; do
    [ -n "$p" ] && kill -9 "$p" 2>/dev/null
  done
  echo "已清理"
}
trap cleanup EXIT

# ---------------------------------------------------------------- 启动后端（demo 档）
hdr "启动后端（PostgreSQL + demo 档隔离数据）"
unset SERVER__PORT SERVER_PORT
export SERVER_PORT=8080

JAR="$ROOT/drama-server/target/drama-server-1.0.0.jar"
if [ ! -f "$JAR" ]; then echo "缺少 $JAR，请先 mvn package -DskipTests"; exit 1; fi

# ⚠️ 必须在 drama-server/ 下启动：drama.plugins-dir=./plugins 相对运行目录，PF4J 只扫根层 jar
cd "$ROOT/drama-server"
"$JAVA" -jar "$JAR" --spring.profiles.active=demo --server.port=8080 > "$LOG/backend.log" 2>&1 &
BE_PID=$!
echo "backend pid=$BE_PID"

echo -n "等待 /api 就绪"
READY=0
for i in $(seq 1 90); do
  if CURL -o /dev/null -w '%{http_code}' "$API/plans" 2>/dev/null | grep -qE '200|401'; then
    READY=1; echo " 就绪 (${i}s)"; break
  fi
  if ! kill -0 "$BE_PID" 2>/dev/null; then echo " 进程已退出"; break; fi
  echo -n "."; sleep 1
done
if [ "$READY" != "1" ]; then
  echo "后端启动失败，日志尾部："; tail -40 "$LOG/backend.log"; exit 1
fi

# ---- demo 档生效证据
if grep -qiE "The following .* profile is active|profile.*\"demo\"" "$LOG/backend.log"; then
  ok "后端以 demo profile 启动：$(grep -oiE 'profile[^,]*is active[^,]*' "$LOG/backend.log" | tail -1)"
else
  echo "  [INFO] 未见 profile 提示行，改看 schema 隔离证据"
fi

# 隔离证据：Hibernate 在 demo schema 建表（限定名 demo.xxx）
if grep -qE "create table demo\." "$LOG/backend.log"; then
  ok "表建在隔离的 demo schema（与 public 下真实数据零重叠）"
else
  if grep -q "currentSchema=demo" "$LOG/backend.log" || grep -q "default_schema" "$LOG/backend.log"; then
    ok "连接指向 demo schema（本轮未新建表说明 schema 已存在）"
  else
    echo "  [INFO] 未捕获 schema 证据（后端日志级别可能不含 DDL）"
  fi
fi

# 插件装载
PLUGLINE=$(grep -oE '已加载 [0-9]+ 个插件，内核登记能力 [0-9]+ 项' "$LOG/backend.log" | tail -1)
[ -n "$PLUGLINE" ] && ok "插件已装载：$PLUGLINE"
grep -E "内核就绪|已加载 [0-9]+ 个插件" "$LOG/backend.log" | sed 's/^/  [INFO] /' | tail -3
# demo 合成开关是否真的桥接过去了（EnvironmentPostProcessor → System property → 插件）
if grep -q "drama.demo.synth-media" "$LOG/backend.log"; then
  ok "demo 合成开关已桥接给插件"
fi

# ---------------------------------------------------------------- 认证
hdr "认证链路"
LOGIN=$(CURL -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
if [ -n "$TOKEN" ]; then ok "admin 登录成功"; else bad "登录失败: $LOGIN"; fi
AUTH="Authorization: Bearer $TOKEN"
JSON="Content-Type: application/json"

# ---------------------------------------------------------------- 生产全链路
hdr "生产全链路：建剧 → 启动 → 11 道工序 → COMPLETED"
CREATE=$(CURL -X POST "$API/dramas" -H "$AUTH" -H "$JSON" \
  -d '{"title":"演示联调剧集","theme":"都市逆袭","style":"写实","episodeCount":1,"scenesPerEpisode":2}')
PID=$(echo "$CREATE" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
if [ -n "$PID" ]; then ok "建剧成功 id=$PID"; else bad "建剧失败: $CREATE"; fi

if [ -n "$PID" ]; then
  START=$(CURL -X POST "$API/dramas/$PID/start" -H "$AUTH" -H "$JSON" -d '{}')
  echo "$START" | grep -qE '"status":"(RUNNING|CREATED|COMPLETED)"' \
    && ok "启动生产成功" || bad "启动失败: $START"

  echo -n "  轮询生产进度（11 道工序）"
  FINAL=""; P=""
  for i in $(seq 1 80); do
    P=$(CURL "$API/dramas/$PID" -H "$AUTH")
    ST=$(echo "$P" | sed -n 's/.*"status":"\([^"]*\)".*/\1/p')
    CS=$(echo "$P" | sed -n 's/.*"currentStage":"\([^"]*\)".*/\1/p')
    echo -n "[$ST/$CS]"
    if [ "$ST" = "COMPLETED" ] || [ "$ST" = "FAILED" ]; then FINAL="$ST"; break; fi
    sleep 3
  done
  echo

  LASTER=$(echo "$P" | sed -n 's/.*"lastError":"\([^"]*\)".*/\1/p')
  LASTSTAGE=$(echo "$P" | sed -n 's/.*"lastCompletedStage":"\([^"]*\)".*/\1/p')
  echo "  [INFO] 最后完成工序=$LASTSTAGE"

  if [ "$FINAL" = "COMPLETED" ]; then
    ok "生产流水线跑通到 COMPLETED（11 道工序全部完成）"
  else
    bad "生产未到 COMPLETED（$FINAL）；lastError=$LASTER"
  fi

  # ---- 成片复验（demo 档的核心差异：mock 也产出带音轨的真实小文件）
  # ⚠ 后端真实路径是 /dramas/{id}/export/film/{episodeId}（README 第 164 行），不是 /dramas/{id}/film：
  #   导出按"集"给文件，且要的是 episode 的 id 而非集号。前端 exportApi 已按此实现。
  EPS=$(CURL "$API/dramas/$PID/episodes" -H "$AUTH")
  # ⚠ 不能用 `sed 's/.*"id":"\([^"]*\)".*/\1/'` —— 开头的 .* 是**贪婪**的，
  #   会一路吃到最后一个 "id"，抓到嵌套 scenes 里的 id，导致 /export/film/{eid} 报 400。
  #   episodesWithScenes 保证 episode 的 id 是每个对象的**第一个**字段，取第一个即正确。
  EID=$(echo "$EPS" | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4)
  if [ -z "$EID" ]; then bad "取不到 episodeId，无法验证成片导出"; fi
  FCODE=$(CURL "$API/dramas/$PID/export/film/$EID" -H "$AUTH" -o "$LOG/film.bin" -w '%{http_code}')
  FSIZE=$(stat -c %s "$LOG/film.bin" 2>/dev/null || echo 0)
  if [ "$FCODE" = "200" ]; then
    ok "成片下载 200（$FSIZE 字节）"
    if [ "$FSIZE" -gt 10000 ]; then
      ok "成片体积 $FSIZE B > 10KB（demo 档合成的真实 mp4，非 180B 占位）"
    else
      bad "成片体积仅 $FSIZE B，疑似仍写占位（demo 合成开关未生效？）"
    fi
    # 探产物本身：必须真的有音轨（复验门 §1.1 的判据）
    ATRACKS=$("$FFMPEG" -hide_banner -nostats -loglevel info -i "$LOG/film.bin" -f null - 2>&1 \
      | grep -c "Audio:")
    DUR=$("$FFMPEG" -hide_banner -nostats -loglevel info -i "$LOG/film.bin" -f null - 2>&1 \
      | sed -n 's/.*Duration: \([0-9:.]*\).*/\1/p' | head -1)
    if [ "${ATRACKS:-0}" -ge 1 ]; then
      ok "成片含 $ATRACKS 条音轨（ffmpeg 实测，复验门通过）时长 $DUR"
    else
      bad "成片不含音轨 —— 复验门应拒绝的却放过了"
    fi
  else
    bad "成片下载失败 HTTP $FCODE"
  fi

  # ---- 资产
  AS=$(CURL "$API/dramas/$PID/assets" -H "$AUTH")
  ACOUNT=$(echo "$AS" | grep -o '"id"' | wc -l)
  ok "资产接口返回 $ACOUNT 项"
  if echo "$AS" | grep -q '"FILM"'; then ok "资产含 FILM 类型（成片已落库）"; else bad "资产缺 FILM"; fi
  # ⚠ 不要断言 `"synth":true` —— 后端 DTO 不透出 meta 字段，该断言永远不成立（假阴性）。
  #   可证伪的隔离证据是 uri 落在 data-demo/（demo 档 drama.data-dir=./data-demo）。
  if echo "$AS" | grep -q 'data-demo/'; then ok "资产 uri 指向 data-demo/（demo 产物物理隔离）"; fi

  # ---- 另外两个导出口：整剧 ZIP + 单资产下载
  ZCODE=$(CURL "$API/dramas/$PID/export/package" -H "$AUTH" -o "$LOG/package.zip" -w '%{http_code}')
  ZSIZE=$(stat -c %s "$LOG/package.zip" 2>/dev/null || echo 0)
  if [ "$ZCODE" = "200" ]; then
    ok "整剧 ZIP 导出 200（$ZSIZE 字节）"
  else
    bad "整剧 ZIP 导出 HTTP $ZCODE"
  fi
  AID=$(echo "$AS" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p' | head -1)
  if [ -n "$AID" ]; then
    ACODE=$(CURL "$API/dramas/$PID/assets/$AID/download" -H "$AUTH" -o "$LOG/asset.bin" -w '%{http_code}')
    ASIZE=$(stat -c %s "$LOG/asset.bin" 2>/dev/null || echo 0)
    [ "$ACODE" = "200" ] && ok "单资产下载 200（$ASIZE 字节）" || bad "单资产下载 HTTP $ACODE"
  fi

  # ---- 进度 / 队列 / 日志
  CURL "$API/dramas/$PID/progress" -H "$AUTH" > "$LOG/progress.json"
  grep -qE '"stage"|"stages"|"progress"' "$LOG/progress.json" && ok "progress 接口有结构化返回" \
    || echo "  [INFO] progress: $(head -c 200 "$LOG/progress.json")"
  CURL "$API/dramas/$PID/queue" -H "$AUTH" > "$LOG/queue.json"
  echo "  [INFO] queue: $(head -c 200 "$LOG/queue.json")"
  CURL "$API/dramas/$PID/logs" -H "$AUTH" > "$LOG/logs.json"
  ok "日志接口有返回（$(wc -c < "$LOG/logs.json") 字节）"

  # ---- 分发全链路（生产完成 → 建排期单 → 立即发布）
  hdr "分发全链路：建排期单 → 立即发布"
  PLAT=$(CURL "$API/distributions/platforms" -H "$AUTH" \
    | sed -n 's/.*"platformId":"\([^"]*\)".*/\1/p' | head -1)
  if [ -z "$PLAT" ]; then
    PLAT="douyin"
    echo "  [INFO] platforms 未解析到 platformId，回落到 $PLAT"
  else
    ok "取到可分发平台：$PLAT"
  fi

  DIST=$(CURL -X POST "$API/distributions" -H "$AUTH" -H "$JSON" \
    -d "{\"projectId\":\"$PID\",\"platformId\":\"$PLAT\",\"episodeNo\":1,\"publishNow\":true}")
  DSTAT=$(echo "$DIST" | sed -n 's/.*"status":"\([^"]*\)".*/\1/p' | head -1)
  if echo "$DIST" | grep -q '"record"'; then
    ok "建排期单成功，发布结果状态=$DSTAT"
    if [ "$DSTAT" = "PUBLISHED" ]; then
      ok "立即发布成功（PUBLISHED）"
    else
      echo "  [INFO] 非 PUBLISHED（mock 平台约 8% 概率模拟限流，属预期抖动）"
    fi
  else
    bad "建排期单失败: $(echo "$DIST" | head -c 300)"
  fi

  check() { local n="$1" m="$2" p="$3"
    local c=$(CURL -o /dev/null -w '%{http_code}' -X "$m" "$API$p" -H "$AUTH")
    [ "$c" = "200" ] && ok "$n [$m $p]" || bad "$n [$m $p] -> $c"; }
  check "分发列表"     GET "/distributions"
  check "分发统计"     GET "/distributions/stats"
  check "该剧分发记录" GET "/dramas/$PID/distributions"
  check "工作台总览"   GET "/workspace/overview"
  check "积分对账"     GET "/credits"
  check "分析概览"     GET "/analytics/projects/$PID/overview"
fi

# ---------------------------------------------------------------- 前端
hdr "前端 dev server 与代理"
# 宿主注入了 HTTP_PROXY/HTTPS_PROXY，会让 vite 的 http-proxy 把本机请求也塞进代理（502 不知这样的主机）
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy
(cd "$FRONTEND" && PATH="$NODE_BIN:$PATH" node node_modules/vite/bin/vite.js \
  --host 127.0.0.1 --port 5173 > "$LOG/frontend.log" 2>&1) &
FE_PID=$!
for i in $(seq 1 40); do
  CURL -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/ 2>/dev/null | grep -q 200 && { FEOK=1; break; }
  sleep 1
done
if [ "${FEOK:-0}" = "1" ]; then
  ok "前端页面可访问（http://127.0.0.1:5173/）"
  PCODE=$(CURL -o "$LOG/proxy.json" -w '%{http_code}' http://127.0.0.1:5173/api/auth/login \
    -X POST -H "$JSON" -d '{"username":"admin","password":"admin123"}')
  if [ "$PCODE" = "200" ] && grep -q '"token"' "$LOG/proxy.json"; then
    ok "Vite /api 代理穿透后端成功"
  else
    bad "代理失败 HTTP $PCODE: $(head -c 200 "$LOG/proxy.json" 2>/dev/null)"
  fi
else
  bad "前端启动失败"; tail -20 "$LOG/frontend.log"
fi

# ---------------------------------------------------------------- 汇总
hdr "结果汇总"
echo "  PASS=$PASS  FAIL=$FAIL"
[ "$FAIL" -eq 0 ] && echo "  ✔ demo 档全流程打通" || echo "  ✘ 存在失败项"
echo
echo "后端日志尾部："; tail -6 "$LOG/backend.log"
exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
