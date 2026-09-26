#!/usr/bin/env bash
# =============================================================================
# 一键启动「WorkBuddy 交接」环境（demo schema + provider=workbuddy）
#
#   bash docs/start-workbuddy.sh
#
# 与 docs/start-demo.sh 的差别只有两处启动参数，但意义很大：
#   --drama.model.provider=workbuddy
#       把 agent-bridge 插件登记的能力（7 项）切到 workbuddy。
#       剩下 3 道工序（图生视频 / 配音 / 成片合成）**WorkBuddy 没有对应模型**，
#       会如实留在 mock-media —— 这正是 /api/models/coverage 要报出来的缺口。
#       BGM / 字幕不在此列：它们由 local-media 插件本地产出（真 mp3 / 真 SRT，不需要 key）。
#   --drama.model.available-providers=workbuddy
#       可用平台白名单。只放 workbuddy：plugins/ 是全量装载的，不设白名单时
#       内核会把上面那 3 道静默路由到 silflow（本档位**没配 silflow key**，一调就 401）。
#       本地能力（providerId 以 local 开头）不受白名单约束——它们不依赖任何外部平台。
#
# 起来以后，**不需要**另开进程"喂"模型——工序会在交接目录里挂起请求，等人/智能体产出：
#   node docs/agent-bridge.mjs pending        看当前挂起了什么
#   node docs/agent-bridge.mjs show <callId>  看完整提示词
#   node docs/agent-bridge.mjs payload <callId> <产出.JSON>   回写产出
# 冒烟测试可以直接用夹具驱动：
#   node docs/agent-bridge-autofill.mjs --fixtures docs/handoff-payloads
#
# Ctrl+C 一次停掉前后端两个进程。
# =============================================================================
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" 2>/dev/null && pwd || echo "")"
JAVA_BIN="${JAVA_BIN:-/d/soft/jdk-21/bin/java.exe}"
NODE_BIN="${NODE_BIN:-/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3}"
LOG="${LOG:-/tmp/drama-workbuddy}"
API_PORT="${API_PORT:-8080}"
WEB_PORT="${WEB_PORT:-5173}"
BRIDGE_TIMEOUT_SEC="${BRIDGE_TIMEOUT_SEC:-1800}"

mkdir -p "$LOG"

# 宿主可能注入 SERVER__PORT（Spring relaxed binding → server.port），必须清掉
unset SERVER__PORT SERVER_PORT

if [ ! -f "$ROOT/drama-server/target/drama-server-1.0.0.jar" ]; then
  echo "[x] 找不到后端 jar，请先在仓库根执行：mvn package -DskipTests"
  exit 1
fi

# ---- 后端（必须在 drama-server/ 下启动：./plugins 是 PF4J 扫根层，仓库根启动会加载到 0 个插件）
echo "[*] 启动后端（PG + demo schema + provider=workbuddy，端口 $API_PORT）…"
(cd "$ROOT/drama-server" && exec "$JAVA_BIN" \
  -Ddrama.model.workbuddy.timeout-sec="$BRIDGE_TIMEOUT_SEC" \
  -jar target/drama-server-1.0.0.jar \
  --spring.profiles.active=demo --server.port="$API_PORT" \
  --drama.model.provider=workbuddy \
  --drama.model.available-providers=workbuddy \
  > "$LOG/backend.log" 2>&1) &
BE_PID=$!

# ---- 前端
FE_PID=""
if [ -n "$FRONTEND" ] && [ -d "$FRONTEND/node_modules/vite" ]; then
  echo "[*] 启动前端（端口 $WEB_PORT）…"
  (cd "$FRONTEND" && exec env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy \
    -u ALL_PROXY -u all_proxy PATH="$NODE_BIN:$PATH" \
    node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$WEB_PORT" \
    > "$LOG/frontend.log" 2>&1) &
  FE_PID=$!
else
  echo "[!] 未找到前端工程（$FRONTEND），只启后端"
fi

cleanup() {
  echo; echo "[*] 正在停止…"
  [ -n "$FE_PID" ] && kill "$FE_PID" 2>/dev/null
  kill "$BE_PID" 2>/dev/null
  wait 2>/dev/null
  echo "[*] 已停止。日志：$LOG/"
  exit 0
}
trap cleanup INT TERM

# ---- 等后端就绪
printf "[*] 等待后端就绪"
READY=0
for _ in $(seq 1 60); do
  CODE=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 3 \
    -X POST "http://127.0.0.1:$API_PORT/api/auth/login" \
    -H 'Content-Type: application/json' \
    -d '{"username":"admin","password":"admin123"}' 2>/dev/null)
  if [ "$CODE" = "200" ]; then READY=1; break; fi
  printf "."; sleep 2
done
echo

if [ "$READY" = "1" ]; then
  echo "[✓] 后端就绪  http://127.0.0.1:$API_PORT"
  grep -E "模型层已切换|未登记任何能力|插件 drama.agent-bridge 装载完成" "$LOG/backend.log" | sed 's/^/    /'
  grep -E "模型层已切换" "$LOG/backend.log" >/dev/null \
    || echo "    [!] 没看到「模型层已切换」—— 检查 agent-bridge-plugin.jar 是否在 drama-server/plugins/"
else
  echo "[x] 后端未就绪，看 $LOG/backend.log"; tail -20 "$LOG/backend.log"; exit 1
fi

cat <<EOF

============================================================
  WorkBuddy 交接环境已启动
------------------------------------------------------------
  前端   http://127.0.0.1:$WEB_PORT/
  后端   http://127.0.0.1:$API_PORT/api
  日志   $LOG/backend.log  /  $LOG/frontend.log

  生效路由（7 项走 WorkBuddy 交接）
    剧本生成 · 合规检查 · 角色设定 · 分镜脚本 · 文生图 · 质量门禁 · 文本优化
  本地能力（不需要模型，也不需要 key）
    BGM 配乐 · 字幕生成 —— local-media 插件（真 mp3 / 真 SRT）
  仍然 mock（WorkBuddy 没有对应模型，且本档没配 silflow key，缺口如实披露）
    图生视频 · 配音合成 · 成片合成 · 分发平台
    看 /api/models/coverage

  交接目录   drama-server/work/agent-bridge/{inbox,outbox,archive}
  交接超时   ${BRIDGE_TIMEOUT_SEC}s（等不到产出会显式 FAILED，**绝不静默回落 mock**）

  下一步
    node docs/agent-bridge.mjs pending                          看挂起的请求
    node docs/agent-bridge-autofill.mjs --fixtures docs/handoff-payloads   夹具冒烟
    bash docs/verify-workbuddy-bridge.sh                        跑门禁

  账号   admin / admin123
============================================================
  按 Ctrl+C 停止
EOF

wait
