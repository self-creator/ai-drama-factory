#!/usr/bin/env bash
# =============================================================================
# 一键启动「演示 / 联调」环境（隔离数据，默认端口 8080 + 5173）
#
#   bash docs/start-demo.sh
#
# 与默认启动的差别只有一处：后端加 --spring.profiles.active=demo
#   → 数据库走 demo schema（与真实数据零重叠）
#   → 产物走 ./data-demo
#   → mock 合成器产出带音轨的小成片 ⇒ 11 道工序一路跑到 COMPLETED
#
# Ctrl+C 一次停掉前后端两个进程。
# =============================================================================
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" 2>/dev/null && pwd || echo "")"
JAVA_BIN="${JAVA_BIN:-/d/soft/jdk-21/bin/java.exe}"
NODE_BIN="${NODE_BIN:-/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3}"
# 默认写进仓库内 .run/（沙箱里 /tmp 常不可写；.run 已被 .gitignore 忽略）
LOG="${LOG:-$ROOT/.run/demo}"
API_PORT="${API_PORT:-8080}"
WEB_PORT="${WEB_PORT:-5173}"

mkdir -p "$LOG"

# 宿主可能注入 SERVER__PORT（Spring relaxed binding → server.port），必须清掉
unset SERVER__PORT SERVER_PORT

if [ ! -f "$ROOT/drama-server/target/drama-server-1.0.0.jar" ]; then
  echo "[x] 找不到后端 jar，请先在仓库根执行：mvn package -DskipTests"
  exit 1
fi

# ---- 后端（必须在 drama-server/ 下启动：./plugins 是 PF4J 扫根层，仓库根启动会加载到 0 个插件）
echo "[*] 启动后端（PG + demo schema，端口 $API_PORT）…"
(cd "$ROOT/drama-server" && exec "$JAVA_BIN" -jar target/drama-server-1.0.0.jar \
  --spring.profiles.active=demo --server.port="$API_PORT" > "$LOG/backend.log" 2>&1) &
BE_PID=$!

# ---- 前端
FE_PID=""
if [ -n "$FRONTEND" ] && [ -d "$FRONTEND/node_modules/vite" ]; then
  echo "[*] 启动前端（端口 $WEB_PORT）…"
  # 清掉代理变量：vite 的 http-proxy 会认 HTTP_PROXY，把 127.0.0.1 也绕进去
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
  # ★ 主类是 DramaApplication，不是 DramaServerApplication —— 写错不会报错，只会 grep 到 0 行，
  #   让人误判"没启动"（健康检查其实已经 200 了）。
  grep -E "内核就绪|已加载 [0-9]+ 个插件|Started DramaApplication" "$LOG/backend.log" | tail -3 | sed 's/^/    /'
else
  echo "[x] 后端未就绪，看 $LOG/backend.log"; tail -20 "$LOG/backend.log"; exit 1
fi

cat <<EOF

============================================================
  演示环境已启动（隔离数据）
------------------------------------------------------------
  前端   http://127.0.0.1:$WEB_PORT/
  后端   http://127.0.0.1:$API_PORT/api
  日志   $LOG/backend.log  /  $LOG/frontend.log

  账号   admin    / admin123     （管理员，可进管理后台）
         editor   / editor123
         reviewer / reviewer123

  数据   库：ai_drama 的 demo schema（与真实数据零重叠）
        产物：drama-server/data-demo/

  重置   停服后执行：DROP SCHEMA demo CASCADE;  再重启即可
         （产物直接删 drama-server/data-demo/）
============================================================
  按 Ctrl+C 停止
EOF

wait
