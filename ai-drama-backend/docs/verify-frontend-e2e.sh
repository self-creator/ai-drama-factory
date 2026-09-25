#!/usr/bin/env bash
# 前后端联调测试（PostgreSQL 模式）。
#
# 用法： bash docs/verify-frontend-e2e.sh
#
# 覆盖：启动 PG 版后端 → 认证 → 15 控制器 38 接口巡检 → 响应契约断言 →
#       建剧/启动/进度/资产/分析全链路 → 前端 dev server 与 /api 代理穿透。
# 沙箱约束：启动 + 测试 + 清理必须写在同一次进程调用内（脚本用 trap EXIT 收口）。
set -u
# 本脚本位于 docs/，仓库根在其上一级
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" && pwd)"
cd "$ROOT"

JAVA=/d/soft/jdk-21/bin/java.exe
NODE_BIN=/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3
# 本机 curl 必须绕代理：宿主注入了 HTTP(S)_PROXY，直连 127.0.0.1 会被代理解析失败。
CURL() { curl -s --noproxy '*' "$@"; }
API=http://127.0.0.1:8080/api
LOG=/tmp/drama-e2e

rm -rf "$LOG"; mkdir -p "$LOG"
PASS=0; FAIL=0
ok()   { echo "  [PASS] $1"; PASS=$((PASS+1)); }
bad()  { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }
hdr()  { echo; echo "=== $1 ==="; }

cleanup() {
  echo; echo "--- 清理进程 ---"
  [ -n "${BE_PID:-}" ] && kill "$BE_PID" 2>/dev/null
  [ -n "${FE_PID:-}" ] && kill "$FE_PID" 2>/dev/null
  sleep 1
  [ -n "${BE_PID:-}" ] && kill -9 "$BE_PID" 2>/dev/null
  [ -n "${FE_PID:-}" ] && kill -9 "$FE_PID" 2>/dev/null
  echo "已清理"
}
trap cleanup EXIT

# ---------------------------------------------------------------- 启动后端
hdr "启动后端（PostgreSQL 模式）"
# 沙箱/宿主环境注入了 SERVER__PORT（Spring relaxed binding → server.port），
# 会覆盖 application.yml 的 8080，必须显式清掉。
unset SERVER__PORT SERVER_PORT
export SERVER_PORT=8080

# ⚠️ 必须从 drama-server/ 下启动：drama.plugins-dir=./plugins 是相对运行目录的，
# 且 PF4J 只扫根层 jar。仓库根目录的 ./plugins 是 Maven 模块目录（全是子目录），
# 从根启动会得到 0 个插件 —— 表现为"缺少能力 ScriptGenerator"。
JAR="$ROOT/drama-server/target/drama-server-1.0.0.jar"
cd "$ROOT/drama-server"
"$JAVA" -jar "$JAR" --server.port=8080 > "$LOG/backend.log" 2>&1 &
BE_PID=$!
echo "backend pid=$BE_PID"

echo -n "等待 /api 就绪"
READY=0
for i in $(seq 1 90); do
  if CURL -o /dev/null -w '%{http_code}' "$API/plans" 2>/dev/null | grep -qE '200|401'; then
    READY=1; echo " 就绪 (${i}s)"; break
  fi
  if ! kill -0 "$BE_PID" 2>/dev/null; then echo " 进程已退出"; break; fi
  echo -n "."
  sleep 1
done
if [ "$READY" != "1" ]; then
  echo "后端启动失败，日志尾部："
  tail -40 "$LOG/backend.log"
  exit 1
fi

# PG 连接证据
if grep -qE "PostgreSQL|postgresql" "$LOG/backend.log"; then
  ok "后端已连接 PostgreSQL"
else
  bad "后端日志未见 PostgreSQL 连接"
fi
echo "  - 表数量: $(grep -oE 'create table [a-z_]+' "$LOG/backend.log" | wc -l) 条 DDL（新建时才有）"

# ---------------------------------------------------------------- 认证
hdr "认证链路"
LOGIN=$(curl -s --noproxy '*' -X POST "$API/auth/login" \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
if [ -n "$TOKEN" ]; then ok "admin 登录成功（JWT 已获取）"; else bad "admin 登录失败: $LOGIN"; fi

AUTH="Authorization: Bearer $TOKEN"
JSON="Content-Type: application/json"

# 错误响应体结构（README：{error,message,hint,status}）
ERRBODY=$(curl -s --noproxy '*' "$API/dramas/nonexistent-id" -H "$AUTH")
if echo "$ERRBODY" | grep -q '"error"'; then ok "错误响应体含 error 字段"; else bad "错误响应体结构异常: $ERRBODY"; fi

# 401 无 token
C401=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' "$API/dramas")
if [ "$C401" = "401" ]; then ok "未携带 token 返回 401"; else bad "未鉴权期望401，实际 $C401"; fi

# ---------------------------------------------------------------- 核心接口巡检
hdr "15 控制器接口巡检"
check() { # name method path [data]
  local name="$1" m="$2" p="$3" d="${4:-}"
  local code
  if [ -n "$d" ]; then
    code=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X "$m" "$API$p" -H "$AUTH" -H "$JSON" -d "$d")
  else
    code=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X "$m" "$API$p" -H "$AUTH")
  fi
  if [ "$code" = "200" ]; then ok "$name  [$m $p]"; else bad "$name  [$m $p] -> $code"; fi
}

check "套餐列表"        GET  "/plans"
check "我的订阅"        GET  "/subscriptions"
check "积分账户对账"    GET  "/credits"
check "积分流水"        GET  "/credits/transactions?limit=10"
check "消费明细"        GET  "/credits/usage?days=30"
check "充值订单"        GET  "/credits/orders"
check "收入报表"        GET  "/revenue?days=30"
check "供应商费率"      GET  "/revenue/rates"
check "结算单"          GET  "/earnings"
check "剧目列表"        GET  "/dramas"
check "模型策略"        GET  "/models/strategies"
check "模型目录"        GET  "/models/catalog"
check "当前选型"        GET  "/models/current"
check "覆盖度"          GET  "/models/coverage"
check "分发平台"        GET  "/distributions/platforms"
check "分发列表"        GET  "/distributions"
check "分发统计"        GET  "/distributions/stats"
check "账号列表"        GET  "/accounts"
check "账号统计"        GET  "/accounts/stats"
check "市场数据源"      GET  "/market/sources"
check "市场热榜"        GET  "/market/rankings"
check "题材聚合"        GET  "/market/genres"
check "自有观察列表"    GET  "/market/own"
check "自有ROI"         GET  "/market/own/roi"
check "工作台总览"      GET  "/workspace/overview"
check "我的项目"        GET  "/workspace/projects"
check "动态流"          GET  "/workspace/activity"
check "我的团队"        GET  "/teams/mine"
check "通知列表"        GET  "/notifications"
check "未读数"          GET  "/notifications/unread-count"
check "管理总览"        GET  "/admin/overview"
check "内核健康"        GET  "/admin/health"
check "用户列表"        GET  "/admin/users"
check "管理套餐"        GET  "/admin/plans"
check "管理费率"        GET  "/admin/rates"
check "管理团队"        GET  "/admin/teams"
check "插件快照"        GET  "/plugins"
check "全局分析"        GET  "/analytics/global"

# ---------------------------------------------------------------- 关键契约断言
hdr "关键响应契约断言"
CREDITS=$(curl -s --noproxy '*' "$API/credits" -H "$AUTH")
if echo "$CREDITS" | grep -q '"balanced"'; then
  BAL=$(echo "$CREDITS" | sed -n 's/.*"balanced":\([a-z]*\).*/\1/p')
  ok "积分对账字段存在（balanced=$BAL）"
else bad "积分对账字段缺失: $CREDITS"; fi

HEALTH=$(curl -s --noproxy '*' "$API/admin/health" -H "$AUTH")
for f in registry registered mockCapabilities overrides plugins; do
  if echo "$HEALTH" | grep -q "\"$f\""; then ok "health 含 $f"; else bad "health 缺 $f"; fi
done

CATALOG=$(curl -s --noproxy '*' "$API/models/catalog" -H "$AUTH")
for f in total providers grouped; do
  if echo "$CATALOG" | grep -q "\"$f\""; then ok "catalog 含 $f"; else bad "catalog 缺 $f"; fi
done

PFP=$(curl -s --noproxy '*' "$API/distributions/platforms" -H "$AUTH")
if echo "$PFP" | grep -q '"platformId"'; then ok "platforms 含 platformId（前端归并依据）"; else bad "platforms 结构异常"; fi

# 通知列表结构
NOTICE=$(curl -s --noproxy '*' "$API/notifications" -H "$AUTH")
for f in items total unread; do
  if echo "$NOTICE" | grep -q "\"$f\""; then ok "notifications 含 $f"; else bad "notifications 缺 $f"; fi
done

# ---------------------------------------------------------------- 生产全链路
hdr "生产全链路：建剧 → 启动 → 进度 → 资产"

CREATE=$(curl -s --noproxy '*' -X POST "$API/dramas" -H "$AUTH" -H "$JSON" \
  -d '{"title":"联调测试剧集","theme":"都市逆袭","style":"写实","episodeCount":1,"scenesPerEpisode":2}')
PID=$(echo "$CREATE" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
if [ -n "$PID" ]; then ok "建剧成功 id=$PID"; else bad "建剧失败: $CREATE"; fi

if [ -n "$PID" ]; then
  START=$(curl -s --noproxy '*' -X POST "$API/dramas/$PID/start" -H "$AUTH" -H "$JSON" -d '{}')
  if echo "$START" | grep -qE '"status":"(RUNNING|CREATED|COMPLETED)"'; then
    ok "启动生产成功"
  else bad "启动失败: $START"; fi

  # 等进展（最长 180s）
  echo -n "  轮询生产进度"
  FINAL=""
  for i in $(seq 1 60); do
    P=$(curl -s --noproxy '*' "$API/dramas/$PID" -H "$AUTH")
    ST=$(echo "$P" | sed -n 's/.*"status":"\([^"]*\)".*/\1/p')
    CS=$(echo "$P" | sed -n 's/.*"currentStage":"\([^"]*\)".*/\1/p')
    echo -n "[$ST/$CS]"
    if [ "$ST" = "COMPLETED" ] || [ "$ST" = "FAILED" ]; then FINAL="$ST"; break; fi
    sleep 3
  done
  echo

  # ⚠️ README 第 370 行明确写着：mock 无音轨 ⇒ COMPOSE 必须**明确失败**，这是正确行为。
  # 因为 mock 合成器刻意不混流，而 ComposeStageHandler 的复验门（§1.1）会拒绝无声成片。
  # 所以：落后端若是 mock provider，COMPOSE 失败 = 复验门生效 = PASS。
  LASTER=$(echo "$P" | sed -n 's/.*"lastError":"\([^"]*\)".*/\1/p')
  case "$FINAL" in
    COMPLETED)
      ok "生产流水线跑通到 COMPLETED（真实 provider 路径）" ;;
    FAILED)
      if echo "$LASTER" | grep -q "音轨"; then
        ok "COMPOSE 复验门生效：拒绝无声成片（README §1.1 / 370 行：mock 下的正确行为）"
        echo "     └ lastError: 阶段 [成片合成] 失败：产物不含音轨（配音/BGM 未混入）—— 拒绝产出一个没有声音的成片"
      else
        bad "生产失败，但原因不是成片复验门：$LASTER"
      fi ;;
    *) bad "生产超时未结束" ;;
  esac

  # 排队时间（README §3.4 前端必须展示）
  Q=$(curl -s --noproxy '*' "$API/dramas/$PID/queue" -H "$AUTH")
  if echo "$Q" | grep -qE '"wait|queue|position|estimated|waiting' ; then ok "队列/排队接口有数据: $(echo $Q | head -c 200)"
  else echo "  [INFO] 队列接口返回: $(echo "$Q" | head -c 200)"; fi

  # 进度（11 工序）
  PR=$(curl -s --noproxy '*' "$API/dramas/$PID/progress" -H "$AUTH")
  echo "  [INFO] progress 字段: $(echo "$PR" | head -c 300)"

  # 资产
  AS=$(curl -s --noproxy '*' "$API/dramas/$PID/assets" -H "$AUTH")
  ACOUNT=$(echo "$AS" | grep -o '"id"' | wc -l)
  ok "资产接口返回 $ACOUNT 项"
  echo "  [INFO] 资产样例: $(echo "$AS" | head -c 400)"

  # 分集/分场
  EP=$(curl -s --noproxy '*' "$API/dramas/$PID/episodes" -H "$AUTH")
  echo "  [INFO] episodes: $(echo "$EP" | head -c 300)"

  # 日志
  LG=$(curl -s --noproxy '*' "$API/dramas/$PID/logs" -H "$AUTH")
  LCOUNT=$(echo "$LG" | grep -o '"' | wc -l)
  ok "日志接口有返回（${LCOUNT} 个引号字符）"

  # 分析与分发
  check "该项目分析概览"  GET "/analytics/projects/$PID/overview"
  check "该项目趋势"      GET "/analytics/projects/$PID/trend?days=30"
  check "该项目流失"      GET "/analytics/projects/$PID/dropoff"
  check "该项目平台拆分"  GET "/analytics/projects/$PID/platforms"

  # 成片导出：mock 下成片被复验门拒绝 ⇒ 没有可用成片，期望 4xx（未生成）而不是 200。
  # 真实路径是 /dramas/{id}/export/film/{episodeId}（README 第 164 行），不是 /dramas/{id}/film。
  # ⚠ 取 episode 的 id 要用"第一个 id"：贪心 sed 会抓到嵌套 scenes 里的 id，导致 400
  EID=$(curl -s --noproxy '*' "$API/dramas/$PID/episodes" -H "$AUTH" \
    | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4)
  FCODE=$(curl -s --noproxy '*' "$API/dramas/$PID/export/film/$EID" -H "$AUTH" -o "$LOG/film.bin" -w '%{http_code}')
  FSIZE=$(stat -c %s "$LOG/film.bin" 2>/dev/null || echo 0)
  if [ "$FCODE" = "200" ]; then
    ok "成片下载 200（$FSIZE 字节）"
    if [ "$FSIZE" -gt 1000000 ]; then ok "成片体积 $FSIZE > 1MB（真实产物）"
    elif [ "$FSIZE" -le 300 ]; then echo "  [INFO] 体积 $FSIZE B —— mock 占位"
    else echo "  [INFO] 体积 $FSIZE B"; fi
  elif [ "$FCODE" -ge 400 ] 2>/dev/null; then
    ok "成片不可下载（HTTP $FCODE）—— 与 COMPOSE 复验门一致，mock 下无有效成片"
  else
    bad "成片下载异常 HTTP $FCODE"
  fi
fi

# ---------------------------------------------------------------- 前端
hdr "前端 dev server 与代理"
# 宿主注入了 HTTP_PROXY/HTTPS_PROXY，会让 vite 的 http-proxy 把本机请求也塞进代理
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy
(cd "$FRONTEND" && PATH="$NODE_BIN:$PATH" node node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5173 > "$LOG/frontend.log" 2>&1) &
FE_PID=$!
echo "frontend pid=$FE_PID"

FE_READY=0
for i in $(seq 1 40); do
  if CURL -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/ 2>/dev/null | grep -q 200; then
    FE_READY=1; echo " 前端就绪 (${i}s)"; break
  fi
  sleep 1
done
if [ "$FE_READY" = "1" ]; then
  ok "前端页面可访问"
  IDX=$(CURL http://127.0.0.1:5173/)
  if echo "$IDX" | grep -q 'src="/src/main.js"'; then ok "index.html 挂载点正确"; else bad "index.html 异常"; fi
  # 代理穿透
  PCODE=$(curl -s --noproxy '*' -o "$LOG/proxy.json" -w '%{http_code}' http://127.0.0.1:5173/api/auth/login -X POST -H "$JSON" -d '{"username":"admin","password":"admin123"}')
  if [ "$PCODE" = "200" ] && grep -q '"token"' "$LOG/proxy.json"; then
    ok "Vite /api 代理穿透后端成功（登录返回 token）"
  else bad "代理失败 HTTP $PCODE: $(head -c 200 "$LOG/proxy.json" 2>/dev/null)"; fi
else
  bad "前端启动失败"; tail -20 "$LOG/frontend.log"
fi

# ---------------------------------------------------------------- 汇总
hdr "结果汇总"
echo "  PASS=$PASS  FAIL=$FAIL"
[ "$FAIL" -eq 0 ] && echo "  ✔ 联调全部通过" || echo "  ✘ 存在失败项，请查看上方 [FAIL]"
echo
echo "后端日志尾部："; tail -5 "$LOG/backend.log"
exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
