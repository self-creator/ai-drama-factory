#!/usr/bin/env bash
# =============================================================================
# 一把梭总验：⓪ 静态契约核对（配置可发现性 + 参数契约）→ 启动 demo 档 → ① API 全量扫荡  ② 前端真浏览器逐页巡检  ③ 安全门禁  → 清理
#
# 用法： bash docs/verify-all.sh
#
# 各脚本的分工：
#   verify-demo-e2e.sh     —— 后端侧：11 道工序是否跑到 COMPLETED、成片是否真有音轨、分发是否可发
#   verify-api-sweep.py    —— 接口侧：把前端 api/*.js 里的每个调用都在真后端上打一遍
#   ui-sweep.mjs           —— 页面侧：用本机 Edge headless 逐页打开，抓控制台报错/4xx/空白页
#   verify-security.sh     —— 安全侧：认证/越权（剧目+分发+团队三域）/模拟支付闸门/金额服务端推导（只写 1 积分）
#   verify-config-keys.sh  —— 配置侧：**纯静态、不需要后端**（@Value 键必须在 application*.yml 里能查到）
#   verify-api-params.sh   —— 契约侧：**纯静态、不需要后端**（前端发的 query/body 键，后端必须声明过/读到过）
#   本脚本                 —— 把这几者串起来跑（它们自己不负责起服务）
#
# ⓪ 放最前面是因为这两个**零成本且不需要后端**：先证"代码里读的配置都写在配置里""前端发的参数
#    后端真的收"，省得后面花几分钟跑完全链路，才发现某个开关/参数根本没生效。
#
# 沙箱约束：启动 + 测试 + 清理必须写在同一次进程调用内（trap EXIT 收口）。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" && pwd)"
cd "$ROOT"

JAVA=/d/soft/jdk-21/bin/java.exe
NODE=/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3/node.exe
NODE_BIN=/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3
PY=/c/Users/Administrator/.workbuddy/binaries/python/versions/3.13.12/python.exe
CURL() { curl -s --noproxy '*' "$@"; }
API=http://127.0.0.1:8080/api
LOG=/tmp/drama-all

rm -rf "$LOG"; mkdir -p "$LOG"
RC_API=0; RC_UI=0; RC_SEC=0; RC_CFG=0; RC_PARAM=0

cleanup() {
  echo; echo "--- 清理进程 ---"
  for p in "${BE_PID:-}" "${FE_PID:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null; done
  sleep 1
  for p in "${BE_PID:-}" "${FE_PID:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null; done
  echo "已清理"
}
trap cleanup EXIT

unset SERVER__PORT SERVER_PORT
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy ALL_PROXY all_proxy

# ---------------------------------------------------------------- ⓪ 静态契约核对（纯静态）
echo "=== ⓪-a 配置可发现性（静态：@Value 键必须在 application*.yml 里能查到）==="
bash "$ROOT/docs/verify-config-keys.sh" 2>&1 | tee "$LOG/config-keys.txt" | tail -12
RC_CFG=${PIPESTATUS[0]}

echo
echo "=== ⓪-b 参数契约（静态：前端发的键，后端必须声明过/读到过）==="
bash "$ROOT/docs/verify-api-params.sh" 2>&1 | tee "$LOG/api-params.txt" | tail -12
RC_PARAM=${PIPESTATUS[0]}

# ---------------------------------------------------------------- 起后端（demo 档）
echo "=== 启动后端（demo 档）==="
cd "$ROOT/drama-server"
"$JAVA" -jar target/drama-server-1.0.0.jar --spring.profiles.active=demo --server.port=8080 > "$LOG/backend.log" 2>&1 &
BE_PID=$!
printf "等待就绪"
for i in $(seq 1 90); do
  CURL -o /dev/null -w '%{http_code}' "$API/plans" 2>/dev/null | grep -qE '200|401' && { echo " OK (${i}s)"; break; }
  printf "."; sleep 1
done
if ! kill -0 "$BE_PID" 2>/dev/null; then echo; echo "后端已退出："; tail -30 "$LOG/backend.log"; exit 1; fi
grep -E '\[demo\]|内核就绪|已加载 [0-9]+ 个插件' "$LOG/backend.log" | sed 's/^/  /' | tail -4
cd "$ROOT"   # 上面为了 ./plugins 切到了 drama-server/，这里切回来（后续脚本路径都按仓库根算）

# ---------------------------------------------------------------- ① API 全量扫荡
echo
echo "=== ① API 全量扫荡（前端 api/*.js 的每个调用）==="
# demo 档下流水线能跑到 COMPLETED，所以带上 --with-pipeline 把 start / retry 也覆盖掉
"$PY" "$ROOT/docs/verify-api-sweep.py" --with-pipeline 2>&1 | tee "$LOG/api-sweep.txt" | tail -30
RC_API=${PIPESTATUS[0]}

# ---------------------------------------------------------------- 起前端
echo
echo "=== 启动前端 dev server ==="
(cd "$FRONTEND" && PATH="$NODE_BIN:$PATH" node node_modules/vite/bin/vite.js \
  --host 127.0.0.1 --port 5173 > "$LOG/frontend.log" 2>&1) &
FE_PID=$!
printf "等待就绪"
for i in $(seq 1 40); do
  CURL -o /dev/null -w '%{http_code}' http://127.0.0.1:5173/ 2>/dev/null | grep -q 200 && { echo " OK (${i}s)"; break; }
  printf "."; sleep 1
done

# ---------------------------------------------------------------- ② UI 逐页巡检
echo
echo "=== ② 前端真浏览器巡检（Edge headless，逐页打开）==="
"$NODE" "$ROOT/docs/ui-sweep.mjs" --app http://127.0.0.1:5173 2>&1 | tee "$LOG/ui-sweep.txt" | tail -45
RC_UI=${PIPESTATUS[0]}

# ---------------------------------------------------------------- ③ 安全门禁（demo 档口径）
# 复用上面已起的 8080 实例；demo 档会写 1 积分（作为充值闸门的正向证据），可接受。
echo
echo "=== ③ 安全门禁（认证 / 垂直越权 / 水平越权 / 模拟支付闸门 / 金额服务端推导）==="
EXPECT_PROFILE=demo BASE=http://127.0.0.1:8080 bash "$ROOT/docs/verify-security.sh" 2>&1 | tee "$LOG/security.txt" | tail -30
RC_SEC=${PIPESTATUS[0]}

# ---------------------------------------------------------------- 汇总
echo
echo "============================================================"
echo "  总验结果"
echo "============================================================"
[ "$RC_CFG" -eq 0 ] && echo "  ✔ 配置可发现性：全绿" || echo "  ✘ 配置可发现性：有隐藏开关（见 $LOG/config-keys.txt）"
[ "$RC_PARAM" -eq 0 ] && echo "  ✔ 参数契约：全绿（无静默丢弃）" || echo "  ✘ 参数契约：有传了但后端没声明/没读的键（见 $LOG/api-params.txt）"
[ "$RC_API" -eq 0 ] && echo "  ✔ API 全量扫荡：全绿" || echo "  ✘ API 全量扫荡：有失败（见 $LOG/api-sweep.txt）"
[ "$RC_UI"  -eq 0 ] && echo "  ✔ 前端逐页巡检：全绿" || echo "  ✘ 前端逐页巡检：有问题页（见 $LOG/ui-sweep.txt）"
[ "$RC_SEC" -eq 0 ] && echo "  ✔ 安全门禁：全绿"     || echo "  ✘ 安全门禁：有失败（见 $LOG/security.txt）"
echo "  日志目录：$LOG/"
echo
exit $([ "$RC_API" -eq 0 ] && [ "$RC_UI" -eq 0 ] && [ "$RC_SEC" -eq 0 ] && [ "$RC_CFG" -eq 0 ] && [ "$RC_PARAM" -eq 0 ] && echo 0 || echo 1)
