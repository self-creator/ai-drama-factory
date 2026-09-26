#!/usr/bin/env bash
# =============================================================================
# Json 序列化回归门（纯 JDK，不需要起服务、不需要 mvn）
#
# 守的 bug：drama-plugin-api 的 Json.writeValue 早先没有 record 分支，
#   而 SPI 层 DTO（ScriptDto / StoryboardDto / ComplianceDto / SubtitleDto …）全是 record，
#   于是插件产出被写成 ScriptDto[title=…] 这种 Java toString() 文本 —— 不是合法 JSON。
#
# 为什么必须单独设一道门：
#   这个故障是**静默降级**，不是崩溃。流水线照跑、计费照扣、mock 的 parse() 有兼容分支，
#   只有依赖"payload 是合法 JSON"的地方失效：
#     · 剧本/角色页签一片空白（前端 parseJsonSafely 返回 null）
#     · 人工干预面板回显一坨字符串，无法逐字段编辑
#   没有断言盯着，它能在仓库里躺很久 —— 事实上它就躺了。
#
# 用法： bash docs/verify-json-serialization.sh
# 退出码：0 = 全绿
# 副作用：只在系统临时目录编译，不碰仓库、不碰数据库。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

JAVA_HOME=${JAVA_HOME:-/d/soft/jdk-21}
JAVAC="$JAVA_HOME/bin/javac.exe"
JAVA="$JAVA_HOME/bin/java.exe"
SRC="drama-plugin-api/src/main/java/com/drama/plugin/api/util/Json.java"

say() { printf '\n\033[1m%s\033[0m\n' "$*"; }
ok()  { printf '  \033[32m✓\033[0m %s\n' "$*"; }
bad() { printf '  \033[31m✗ %s\033[0m\n' "$*"; FAIL=$((FAIL+1)); }

FAIL=0
say "Json 序列化回归门"

if [ ! -f "$JAVAC" ]; then
  bad "找不到 javac：$JAVAC（用 JAVA_HOME 覆盖）"
  exit 1
fi
if [ ! -f "$SRC" ]; then
  bad "找不到源文件：$SRC"
  exit 1
fi

WORK="${TMPDIR:-/tmp}/drama-json-check.$$"
mkdir -p "$WORK/com/drama/plugin/api/util" "$WORK/out"
trap 'rm -rf "$WORK"' EXIT

cp "$SRC" "$WORK/com/drama/plugin/api/util/Json.java"
cp docs/json-check/JsonCheck.java "$WORK/JsonCheck.java"

say "编译（源文件直编，不经 Maven）"
# 注意：不能写成 `if ! javac ... | sed`，管道退出码取的是 sed，断言会永远"通过"
COMPILE_LOG="$("$JAVAC" -encoding UTF-8 -d "$WORK/out" \
    "$WORK/com/drama/plugin/api/util/Json.java" "$WORK/JsonCheck.java" 2>&1)"
COMPILE_RC=$?
[ -n "$COMPILE_LOG" ] && echo "$COMPILE_LOG" | sed 's/^/    /'
if [ "$COMPILE_RC" -ne 0 ]; then
  bad "编译失败（javac 退出码 $COMPILE_RC）"
  exit 1
fi
ok "编译通过"

say "自测断言"
# 断言逐条由 JsonCheck 打印（每条都有失败分支），这里只负责收口退出码
#
# 必须显式设 stdout.encoding：JDK 18+ 之后 stdout.encoding 与 file.encoding 是**两个**属性，
# 只设 file.encoding 的话 System.out 仍走本地编码（本机 GBK），
# 于是同一份输出里一半是 UTF-8（本脚本 echo 的）、一半是 GBK（Java 打的），怎么显示都有一半是乱码。
OUT="$("$JAVA" -Dstdout.encoding=UTF-8 -Dfile.encoding=UTF-8 -cp "$WORK/out" JsonCheck 2>&1)"
RC=$?
echo "$OUT" | sed 's/^/    /'

SUMMARY="$(echo "$OUT" | grep -E '^PASS=' || true)"
if [ -z "$SUMMARY" ]; then
  bad "自测没有输出汇总行 —— 说明它根本没跑完（比断言失败更糟）"
  exit 1
fi
if [ "$RC" -ne 0 ]; then
  bad "自测有失败：$SUMMARY"
  exit 1
fi
ok "自测全绿：$SUMMARY"

# 兜底：确认断言真的存在（防止有人把断言删空后只剩 PASS=0）
NPASS="$(echo "$SUMMARY" | sed -n 's/^PASS=\([0-9]*\).*/\1/p')"
if [ -z "$NPASS" ] || [ "$NPASS" -lt 20 ]; then
  bad "断言数异常（$SUMMARY）—— 断言被删过？本门要求至少 20 条"
  exit 1
fi
ok "断言数 $NPASS ≥ 20"

say "对照：record 序列化后的真实 payload"
echo "$OUT" | grep -m1 '^{' | head -c 200 | sed 's/^/    /'
echo

say "结果：ALL GREEN（0 FAIL）"
exit 0
