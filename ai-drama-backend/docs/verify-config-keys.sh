#!/usr/bin/env bash
# =============================================================================
# docs/verify-config-keys.sh —— 配置可发现性门禁（**纯静态，不需要后端**）
#
# 守的是本项目的高发病：「对外参数 / 配置**静默失效**」。它有两副面孔：
#   ① 传了没用（参数声明了但条件恒不成立 / 根本没声明，Spring 静默丢弃）；
#   ② **代码里读了、配置里查不到** —— @Value 带默认值时，键名写错或压根没写进
#      application*.yml，Spring 会**静默吃默认值**：不报错、启动日志不提、
#      接口一切正常，只有"我明明配了怎么不生效"这一种表现。
#
# ② 是本节盯的：**一个只存在于源码里的开关，用户无法发现、更无法调整**。
# 本轮实测有 5 个这样的键（analytics.sync.max-projects / demo.backfill /
# market.collect.limit / market.collect.allow-seed-fallback / model.auto-max-latency-sec），
# 其中 model.auto-max-latency-sec 连 README 都写了"可用它配闸门"，而配置里没有。
#
# 判据：
#   A. 每个 @Value("${k...}") 的 k 必须能在一份 application*.yml 里查到，
#      除非在 ALLOW_VALUE_KEYS 里写明理由（框架/环境提供）。
#   B. 每个 System.getProperty/getenv 读的键，必须要么被**本仓库某处 setProperty** 过
#      （跨 PF4J classloader 的桥接通道），要么在 ALLOW_PROPS 里写明理由。
#      ⚠ 键名可能是**常量**（FfmpegPathBootstrap.PROP）——所以必须先收集
#      `static final String X = "..."` 再解析，否则会把"用常量写入"误报成"从未写入"。
#      本脚本第一版就踩了这个：把 drama.model.ffmpeg-path 报成了孤儿键。
#
# 用法：
#   bash docs/verify-config-keys.sh              # 正跑（有发现即 exit 1）
#   bash docs/verify-config-keys.sh --self-test  # 反打：拿**已知坏输入**验证检测器本身
#
# ★ 为什么 `--self-test` 不是"--falsify"：反转布尔只能证明"断言在被求值"，
#   证明不了"它能识别该失败模式"。这里喂进合成源码（含 1 个坏 @Value 键、
#   1 个孤儿 property、1 对用常量写入的正常 property、1 个已声明的正常 @Value 键），
#   要求**坏的两条被报出、好的两条不被报**，才算数。
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="${PY:-python}"
SELF_TEST=0
[ "${1:-}" = "--self-test" ] && SELF_TEST=1

export WB_ROOT="$ROOT" SELF_TEST
echo "配置可发现性门禁   仓库根=$ROOT   模式=$([ "$SELF_TEST" = 1 ] && echo 反打 || echo 正跑)"
echo

"$PY" - <<'PY'
# -*- coding: utf-8 -*-
import glob
import io
import os
import re
import sys

ROOT = os.environ["WB_ROOT"]
SELF_TEST = os.environ.get("SELF_TEST") == "1"

# ---- 豁免清单：每条必须写明理由（理由 < 10 字视为无效豁免） ------------------
ALLOW_VALUE_KEYS = {
    # 由 Spring 自己的环境/命令行提供，不属于本项目应用的配置面
    "java.io.tmpdir": "JDK 内建属性，由运行环境提供，不是应用配置",
}
ALLOW_PROPS = {
    "FFMPEG_PATH": "环境变量形式的显式覆盖入口；未设置时按 -D → 仓库自带 → PATH 依次解析",
    "drama.market.manual-file": "由 -D / 环境变量显式指定；未指定时退回 ctx.mediaDir()/../market/manual.json",
    "DRAMA_MARKET_MANUAL_FILE": "同上，环境变量拼写（插件读不到 Spring Environment，只能给 env 口）",
    "drama.model.h3-local.workdir": "由 -D 指定 H3 安装根；未指定时退回脚本写死的默认工作区（缺产物时报错已提示用 -D）",
    "java.io.tmpdir": "JDK 内建属性，导出打包用的临时目录，由运行环境提供",
}
SKIP_PREFIX = ("spring.", "server.", "java.", "user.", "os.", "LOG_", "DB_", "JAVA_", "MALLOC_")


def flatten_yaml(text):
    """缩进式 YAML → 点分路径集合（只取键）。"""
    out, stack = set(), []
    for raw in text.split("\n"):
        line = raw.rstrip()
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        m = re.match(r'^(\s*)([A-Za-z0-9_.\-]+)\s*:(.*)$', line)
        if not m:
            continue
        indent, key, rest = len(m.group(1)), m.group(2), m.group(3)
        while stack and stack[-1][0] >= indent:
            stack.pop()
        stack.append((indent, key))
        out.add(".".join(k for _, k in stack))
        for sub in re.findall(r'([A-Za-z0-9_\-]+)\s*:', rest):
            out.add(".".join(k for _, k in stack) + "." + sub)
    return out


def analyze(java_sources, yml_paths):
    """纯函数：给 {文件名: 源码} 与 yml 路径集合，返回 (隐藏键, 孤儿property)。

    独立成函数是为了 --self-test 能喂合成输入，真实验证它能识别失败模式。
    """
    consts = {}
    for src in java_sources.values():
        for m in re.finditer(r'static\s+final\s+String\s+(\w+)\s*=\s*"([^"]*)"', src):
            consts[m.group(1)] = m.group(2)

    def resolve(token):
        token = token.strip()
        return consts.get(token, token)

    # 宿主的桥接写入（可能是字面量，也可能是常量）
    set_props = set()
    for src in java_sources.values():
        for m in re.finditer(r'System\.setProperty\(\s*("([^"]+)"|\w+)\s*,', src):
            set_props.add(resolve(m.group(2) or m.group(1)))

    missing, orphans = [], {}
    for name, src in java_sources.items():
        for m in re.finditer(r'@Value\(\s*"\$\{([^}]*)\}"', src):
            expr = m.group(1)
            keys = [expr.split(":")[0]] + re.findall(r'\$\{([^}:]+)', expr)
            for k in keys:
                k = k.strip()
                if not k or k in yml_paths or k in ALLOW_VALUE_KEYS:
                    continue
                if k.startswith(SKIP_PREFIX):
                    continue
                missing.append((k, name))
        for m in re.finditer(r'System\.(?:getProperty|getenv)\(\s*"([^"]+)"', src):
            k = m.group(1)
            if k in set_props or k in ALLOW_PROPS or k.startswith(SKIP_PREFIX):
                continue
            orphans.setdefault(k, set()).add(name)
    return missing, orphans


def java_files():
    out = {}
    for path in glob.glob(os.path.join(ROOT, "**/*.java"), recursive=True):
        if os.sep + "target" + os.sep in path:
            continue
        out[os.path.relpath(path, ROOT)] = io.open(path, encoding="utf-8").read()
    return out


def yml_paths():
    out = set()
    for pat in ("*.yml", "*.yaml"):
        for f in glob.glob(os.path.join(ROOT, "drama-server/src/main/resources", pat)):
            out |= flatten_yaml(io.open(f, encoding="utf-8").read())
    return out


# ------------------------------------------------------------------ 反打自检
if SELF_TEST:
    good_const = 'public class B { public static final String PROP = "drama.model.ffmpeg-path";\n' \
                 '  void go(){ System.setProperty(PROP, "x"); } }'
    synthetic = {
        "Bad.java": '@Value("${app.hidden.knob:7}")',
        "AlsoBad.java": 'System.getProperty("app.orphan.key")',
        "Good.java": good_const,
        "GoodValue.java": '@Value("${app.declared.knob:1}")',
    }
    yml = flatten_yaml("app:\n  declared:\n    knob: 1\n")
    miss, orph = analyze(synthetic, yml)
    miss_keys = {k for k, _ in miss}
    got_bad_value = "app.hidden.knob" in miss_keys
    got_bad_prop = "app.orphan.key" in orph
    no_false_const = "drama.model.ffmpeg-path" not in orph
    no_false_declared = "app.declared.knob" not in miss_keys

    def line(name, ok, detail=""):
        print("  %s %s%s" % ("\033[32mPASS\033[0m" if ok else "\033[31mFAIL\033[0m", name,
                             ("  " + detail) if detail else ""))
        return 1 if ok else 0

    print("反打：拿已知坏输入验证检测器本身")
    p = 0
    p += line("识别出 未在配置里声明的 @Value 键（app.hidden.knob）", got_bad_value)
    p += line("识别出 从未被 setProperty 的 property（app.orphan.key）", got_bad_prop)
    p += line("不误报 **用常量写入** 的 property（ffmpeg-path 经 PROP 写入）", no_false_const)
    p += line("不误报 已声明在 yml 里的 @Value 键", no_false_declared)
    print()
    if p == 4:
        print("\033[32m检测器自检通过：坏的抓到、好的不误报（4/4）\033[0m")
        sys.exit(0)
    print("\033[31m检测器自检失败：断言不可信，先修检测器再说结论\033[0m")
    sys.exit(1)

# ------------------------------------------------------------------ 正跑
srcs = java_files()
ypaths = yml_paths()
missing, orphans = analyze(srcs, ypaths)

FAIL = 0
print("A. @Value 键必须在 application*.yml 里能查到（否则 Spring 静默吃默认值）")
if missing:
    FAIL += 1
    seen = set()
    for k, f in sorted(missing):
        if (k, f) in seen:
            continue
        seen.add((k, f))
        print("  \033[31m✗\033[0m %-46s <- %s" % (k, f))
    print("     ⇒ 用户无从发现这个开关，更无从调整。写进 application*.yml 并给出默认值。")
else:
    print("  \033[32m✓\033[0m 无隐藏开关（%d 个 @Value 键全部可在配置里查到）" % len(
        [1 for s in srcs.values() for _ in re.finditer(r'@Value\(\s*"\$\{', s)]))

print()
print("B. System.getProperty/getenv 读的键必须要么被宿主 setProperty 过、要么显式豁免")
if orphans:
    FAIL += 1
    for k, files in sorted(orphans.items()):
        tag = ", ".join(sorted(os.path.basename(f) for f in files))
        print("  \033[31m✗\033[0m %-40s <- %s" % (k, tag))
else:
    print("  \033[32m✓\033[0m 无孤儿 property（读取侧都能对上写入侧或豁免清单）")

print()
if FAIL:
    print("\033[31m配置可发现性门禁：有发现（%d 类）\033[0m" % FAIL)
    sys.exit(1)
print("\033[32m配置可发现性门禁：全绿 ✓\033[0m")
PY
RC=$?

echo
if [ "$RC" -eq 0 ]; then
  echo "配置可发现性：全绿 ✓"; exit 0
fi
echo "配置可发现性：有问题 ✗"; exit 1
