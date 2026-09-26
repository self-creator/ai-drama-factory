#!/usr/bin/env bash
# =============================================================================
# 一键启动「硅基流动（真实模型）」环境 —— 带**成本闸门**
#
#   bash docs/start-silflow.sh                  # 默认只做前 1 个镜头（≈2 元）
#   MAX_SHOTS=0 bash docs/start-silflow.sh      # 0 = 不限制（按分镜镜头数全做，贵）
#   MAX_SHOTS=3 bash docs/start-silflow.sh      # 只做前 3 个镜头
#
# 与 start-silflow.ps1 的差别：这里多了 `drama.model.silflow.max-shots` 这个**花钱开关**。
# 图生视频是**按段计费**（Wan-AI/Wan2.2-I2V-A14B 实测 2 元/段），
# 而分镜有几个镜头由 LLM 决定（提示词要求"每场 2~4 个镜头"）——
# 不设闸门的话，"跑个最小验证"会变成 4~8 个镜头、8~16 元。
#
# ★ 被截断时摘要里会写明"仅前 N 个镜头，共 M 个"：
#   少做不会被伪装成做完（接口全绿 + COMPLETED ≠ 整集都出片了）。
#
# Key 从 .silflow-key 读，经**环境变量** SILFLOW_API_KEY 传给后端，
# 不进命令行参数（命令行会出现在进程列表里）。
#
# 其余与真实档一致的两个必须项：
#   -Ddrama.pipeline.lipsync-enabled=false
#       必须关：否则 mock 口型会**覆盖真金白银生成的视频**，且全链路不报错。
#   -Ddrama.model.silflow.video-timeout-min
#       视频排队实测可达数分钟到 30+ 分钟，超时太短会把"正在排队"误判成"失败"。
#
# Ctrl+C 一次停掉前后端。
# =============================================================================
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FRONTEND="$(cd "$ROOT/../ai-drama-frontend" 2>/dev/null && pwd || echo "")"
JAVA_BIN="${JAVA_BIN:-/d/soft/jdk-21/bin/java.exe}"
NODE_BIN="${NODE_BIN:-/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3}"
KEY_FILE="$ROOT/.silflow-key"
LOG="${LOG:-/tmp/drama-silflow}"
API_PORT="${API_PORT:-8080}"
WEB_PORT="${WEB_PORT:-5173}"
MAX_SHOTS="${MAX_SHOTS:-1}"
VIDEO_TIMEOUT_MIN="${VIDEO_TIMEOUT_MIN:-40}"

mkdir -p "$LOG"
unset SERVER__PORT SERVER_PORT

if [ ! -f "$ROOT/drama-server/target/drama-server-1.0.0.jar" ]; then
  echo "[x] 找不到后端 jar，请先在仓库根执行：mvn clean package -DskipTests"
  exit 1
fi
if [ ! -f "$KEY_FILE" ]; then
  echo "[x] 找不到 $KEY_FILE"
  echo "    请先写入硅基流动 API Key（一行，以 sk- 开头），或改用 start-silflow.ps1 -Key sk-xxx"
  exit 1
fi

# 只读进环境变量，不落命令行
export SILFLOW_API_KEY="$(tr -d '\r\n' < "$KEY_FILE")"

echo "[*] 成本闸门 drama.model.silflow.max-shots=$MAX_SHOTS $([ "$MAX_SHOTS" = "0" ] && echo '（不限制！按分镜镜头数计费）' || echo "（最多 $MAX_SHOTS 段视频）")"
echo "[*] 启动后端（PG demo schema + provider=silflow，端口 $API_PORT）…"
(cd "$ROOT/drama-server" && exec "$JAVA_BIN" \
  -Ddrama.model.silflow.max-shots="$MAX_SHOTS" \
  -Ddrama.model.silflow.video-timeout-min="$VIDEO_TIMEOUT_MIN" \
  -Ddrama.pipeline.lipsync-enabled=false \
  -jar target/drama-server-1.0.0.jar \
  --spring.profiles.active=demo --server.port="$API_PORT" \
  --drama.model.provider=silflow \
  --drama.model.available-providers=silflow \
  > "$LOG/backend.log" 2>&1) &
BE_PID=$!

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

if [ "$READY" != "1" ]; then
  echo "[x] 后端未就绪，看 $LOG/backend.log"; tail -20 "$LOG/backend.log"; exit 1
fi

echo "[✓] 后端就绪  http://127.0.0.1:$API_PORT"
grep -E "模型层已切换|未登记任何能力" "$LOG/backend.log" | sed 's/^/    /'

cat <<EOF

============================================================
  硅基流动（真实模型）已启动 · 成本闸门 max-shots=$MAX_SHOTS
------------------------------------------------------------
  后端   http://127.0.0.1:$API_PORT/api
  日志   $LOG/backend.log

  真实模型（silflow 插件登记 9 项能力）
    剧本/合规/角色/分镜/优化     Qwen/Qwen3-8B（限免）等（按 token 计）
    文生图（首帧）            Kwai-Kolors/Kolors（限免 0 元/张）
    图生视频                  Wan-AI/Wan2.2-I2V-A14B（★ 2 元/段，max-shots=$MAX_SHOTS）
    配音合成                  FunAudioLLM/CosyVoice2-0.5B（≈0.0015 元/次）
    成片合成                  本地 ffmpeg（0 元）

  本地能力（不需要模型，也不需要 key，由 local-media 插件承担）
    字幕生成   按 ffmpeg 实测配音时长对轴 → 真 SRT，并烧进成片
    BGM 配乐   ffmpeg 合成三和弦垫 → 真 mp3
    质量门禁   技术质检（黑帧/静音/时长/音轨/分辨率，ffmpeg 实测）
              + 内容质检（Qwen/Qwen3-VL-32B-Instruct 看图）
============================================================
  按 Ctrl+C 停止
EOF

wait
