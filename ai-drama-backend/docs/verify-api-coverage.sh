#!/usr/bin/env bash
# =============================================================================
# 全量接口覆盖门禁 —— 「每一个 GET 端点，要么被断言有数据，要么在豁免清单里写明理由」
#
# 与 docs/verify-demo-data.sh 的分工：
#   verify-demo-data.sh     面向**页面**：11 个页面各自的核心接口有没有数据（24 个接口）
#   verify-api-coverage.sh  面向**端点**：源码里提取出的**全部** GET 端点逐条判定（67 个）
# 两者都要跑。只有前者时，"没被任何一个页面用到的接口"（如 /api/earnings）永远不会被检查，
# 而它恰恰是空的 —— 门禁越"聪明"地只盯核心接口，越容易漏掉边缘功能点。
#
# 它守的判据（每条都可证伪）：
#   §1 全覆盖：源码里的 GET 端点**一个不漏**地进入判定（豁免也必须显式登记，不许隐式跳过）
#   §2 有数据：非豁免端点必须 200 且**非空**（空数组 / 全 null / 空 map 都算空）
#   §3 形状恒定：progress 在有/无进度两种状态下字段集合必须一致（见 StageProgressService 注释）
#   §4 负例：不存在的项目 id 必须 **400 明确报错**，不许静默返回空数组
#   §5 豁免自律：每条豁免必须有 ≥10 字的理由；理由为空或清单项在源码里不存在 → 直接红
#
# 用法：
#   bash docs/verify-api-coverage.sh              # 期望全绿（demo 档）
#   bash docs/verify-api-coverage.sh --falsify    # 反打：断言反转，**必须变红**
#   BASE=http://127.0.0.1:8080 bash docs/verify-api-coverage.sh
#   EXPECT_PROFILE=default BASE=http://127.0.0.1:8081 bash docs/verify-api-coverage.sh
#
# ★ 档位前提（**必须显式声明**，否则会在默认档变成狼来了）
#   本脚本 §2 断言"非豁免端点非空"。demo 档里这些数据大半是 DemoDataBackfill 播种出来的：
#   换到默认档（不跑播种）必然有若干端点为**空**——那是"没有数据"这个事实，不是接口 bug。
#   若不加区分，同一条断言在默认档恒红（误报），而**误报与没牙一样有害**：人会开始无视红色。
#   ⇒ 空只在 EXPECT_PROFILE=default 下降级为 SKIP，且必须同时满足：
#      ① 逐个打印"为空端点"清单（差异必须可见，不许静默吞掉）
#      ② 断言非空端点数量 ≥ 下限（防止"默认档全空却全绿"这种反向放水）
#   §3 形状恒定 / §4 负例 / §5 豁免自律 / §6 静态 lint / §7 终态守恒 **与档位无关**，
#   两档一律严格 —— 只有"有没有数据"随档位变，"接口对不对"不随档位变。
#
# 前置：demo 档（默认）；默认档需显式 EXPECT_PROFILE=default。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PY="${PY:-python}"
DEMO_USER="${DEMO_USER:-admin}"
DEMO_PASS="${DEMO_PASS:-admin123}"
# demo（默认）| default —— 决定 §2 的"空"是 FAIL 还是 SKIP。见头部"档位前提"。
EXPECT_PROFILE="${EXPECT_PROFILE:-demo}"

FALSIFY=0
for a in "$@"; do
  case "$a" in
    --falsify) FALSIFY=1 ;;
    -h|--help) sed -n '2,40p' "$0"; exit 0 ;;
    *) echo "未知参数：$a" >&2; exit 2 ;;
  esac
done

case "$EXPECT_PROFILE" in
  demo|default) ;;
  *) echo "EXPECT_PROFILE 只接受 demo / default，收到：$EXPECT_PROFILE" >&2; exit 2 ;;
esac

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export BASE DEMO_USER DEMO_PASS FALSIFY EXPECT_PROFILE WB_ROOT="$ROOT"

echo "全量接口覆盖门禁   BASE=$BASE   档位前提=$EXPECT_PROFILE$( [ "$FALSIFY" = 1 ] && echo '   [反打模式：断言全部反转，期望变红]' )"
echo

"$PY" - <<'PY'
# -*- coding: utf-8 -*-
import io, json, os, re, sys, glob
import urllib.request, urllib.error

BASE = os.environ["BASE"]
ROOT = os.environ["WB_ROOT"]
FALSIFY = os.environ.get("FALSIFY") == "1"
# demo | default —— 决定 §2 的"空"是 FAIL 还是 SKIP（见脚本头部"档位前提"）
PROFILE = os.environ.get("EXPECT_PROFILE", "demo")

_op = urllib.request.build_opener(urllib.request.ProxyHandler({}))

PASS = FAIL = SKIP = 0


def hdr(t):
    print("\033[1m%s\033[0m" % t)


def res(name, cond):
    """cond 为 True 表示"符合预期"。FALSIFY 时反转 —— 同一表达式，真反打。"""
    global PASS, FAIL
    good = (not cond) if FALSIFY else cond
    tag = "\033[32mPASS\033[0m" if good else "\033[31mFAIL\033[0m"
    pre = "[反打] " if FALSIFY else ""
    print("  %s %s%s" % (tag, pre, name))
    if good:
        PASS += 1
    else:
        FAIL += 1


def skip(name):
    global SKIP
    SKIP += 1
    print("  \033[33mSKIP\033[0m %s" % name)


def req(method, path, token=None, body=None):
    url = BASE + path
    data = None
    h = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    r = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with _op.open(r, timeout=30) as resp:
            return resp.status, resp.read(), resp.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        return e.code, e.read(), ""
    except Exception as e:
        return -1, str(e).encode(), ""


# ------------------------------------------------------------------ 登录
st, raw, _ = req("POST", "/api/auth/login",
                 body={"username": os.environ["DEMO_USER"], "password": os.environ["DEMO_PASS"]})
if st != 200:
    print("登录失败 %s %s" % (st, raw[:200])); sys.exit(2)
TOKEN = json.loads(raw)["token"]

# ------------------------------------------------------------------ 端点提取
def extract():
    """返回 (端点列表, 可疑项列表)。

    ★ 提取正则的盲区会让 §1 的"全覆盖"变成假话（少抓到端点 → 循环少跑几轮 →
    门禁静默缩水却不报红）。所以这里不只提取，还把"无法可靠判定"的写法报出来。
    """
    out, sketchy = [], []
    files = sorted(glob.glob(os.path.join(
        ROOT, "drama-server/src/main/java/com/drama/server/web/**/*.java"), recursive=True))
    for f in files:
        s = io.open(f, encoding="utf-8").read()
        cls = re.search(r'@RequestMapping\(\s*"([^"]+)"', s)
        prefix = (cls.group(1) if cls else "").rstrip("/")
        for m in re.finditer(r'@(Get|Post|Put|Delete|Patch)Mapping\b\s*(\(([^)]*)\))?', s):
            verb = m.group(1).upper()
            arg = m.group(3) or ""
            pm = re.search(r'"([^"]*)"', arg)
            if arg.strip() and not pm:
                # 有参数但没有引号字符串（path=常量 / 多值 {..} / 括号内有 )）：退回类前缀会
                # 打到一个**真实存在**的端点上而静默假通过，必须显式报出来而不是硬猜。
                sketchy.append("%s: %s(%s)"
                               % (os.path.relpath(f, ROOT).replace("\\", "/"), verb, arg.strip()[:40]))
                continue
            path = prefix + (pm.group(1) if pm else "")
            if not path.startswith("/"):
                path = "/" + path
            out.append((os.path.basename(f)[:-5], verb, path))
    return out, sketchy, files


EPS, SKETCHY, SRC_FILES = extract()
GETS = sorted([e for e in EPS if e[1] == "GET"], key=lambda x: x[2])
ALL_PATHS = set(p for _, _, p in EPS)

# 源码里 @GetMapping 的字面出现次数：与提取结果交叉核对，防止正则退化导致静默缩水
LITERAL_GETS = 0
for _f in SRC_FILES:
    LITERAL_GETS += len(re.findall(r'@GetMapping\b', io.open(_f, encoding="utf-8").read()))

# ------------------------------------------------------------------ 豁免清单（每条必须写明理由）
# 原则：只有"demo 档下空是**事实**"的才可豁免。凡是"接了线却没数据"一律不豁免 —— 那是 bug。
EXEMPT = {
    "/api/earnings":
        "结算单只在管理员手工触发 /earnings/settle 后产生，demo 档从未触发；空是事实。"
        "（形状仍要正确，见 §2b）另注：该端点目前**没有任何页面消费**，见报告。",
    "/api/dramas/{id}/overrides":
        "人工覆盖是用户逐阶段手动保存的产物，demo 从未做过 ⇒ 空是事实；"
        "contracts 端点（能改什么的说明）必须非空，故不豁免。",
    "/api/dramas/{id}/progress":
        "它表达的是「此刻正在执行的工序」，demo 档没有在跑的流水线 ⇒ items 为空是**正常状态**。"
        "故不要求非空，但**字段集合必须恒定**（见 §3），且项目不存在时必须 400（见 §4）。",
}

# 需要 query 参数的 GET（给合法值，避免把"参数校验"误当成"没数据"）
QUERY = {
    "/api/models/select": "?capability=VideoGenerator&strategy=BALANCED",
    "/api/credits/usage": "?days=30",
}

# 二进制端点：断言 200 + 字节数合理（"非空"对二进制无意义）
BINARY = {
    "/api/dramas/{id}/assets/{aid}/download": 1,
    "/api/dramas/{id}/export/film/{eid}": 1000,
    "/api/dramas/{id}/export/package": 200,
}


def _arr(d, *keys):
    if isinstance(d, list):
        return d
    for k in list(keys) + ["items", "list", "data", "records", "rows", "content"]:
        v = d.get(k)
        if isinstance(v, list):
            return v
    return []


# ------------------------------------------------------------------ 种子 ID
def harvest():
    ids = {}
    st, raw, _ = req("GET", "/api/dramas", TOKEN)
    projs = _arr(json.loads(raw))
    done = [x for x in projs if x.get("status") == "COMPLETED" and (x.get("episodeCount") or 0) > 0]
    ids["project"] = (done[0] if done else projs[0])["id"]
    # 有没有"跑完 COMPOSE 的项目"：默认档（mock 成片无音轨）必然没有 ⇒ 成片类端点无从判定
    ids["hasCompleted"] = bool(done)

    # 有排期单的项目（用来验 /dramas/{id}/distributions 非空，而不是豁免它）
    st, raw, _ = req("GET", "/api/distributions", TOKEN)
    dists = _arr(json.loads(raw))
    if dists:
        ids["distribution"] = dists[0].get("id")
        for d in dists:
            if d.get("projectId"):
                ids["projectWithDist"] = d["projectId"]
                break
    for key, path in (("own", "/api/market/own"), ("team", "/api/admin/teams"),
                      ("notif", "/api/notifications")):
        st, raw, _ = req("GET", path, TOKEN)
        a = _arr(json.loads(raw))
        if a:
            ids[key] = a[0].get("id")

    st, raw, _ = req("GET", "/api/dramas/%s/episodes" % ids["project"], TOKEN)
    eps = _arr(json.loads(raw))
    if eps:
        ids["episode"] = eps[0].get("id")
    st, raw, _ = req("GET", "/api/dramas/%s/assets" % ids["project"], TOKEN)
    a = _arr(json.loads(raw))
    if a:
        ids["asset"] = a[0].get("id")
    return ids


IDS = harvest()


def subst(path, ids=None):
    ids = ids or IDS
    p = path
    p = p.replace("{eid}", str(ids.get("episode") or "1"))
    p = p.replace("{aid}", str(ids.get("asset") or "1"))
    p = p.replace("{stage}", "SCRIPT")
    if p.startswith("/api/distributions/") or p.startswith("/api/subscriptions/"):
        return p.replace("{id}", str(ids.get("distribution") or "x"))
    if p.startswith("/api/teams/"):
        return p.replace("{id}", str(ids.get("team") or "x"))
    if p.startswith("/api/notifications/"):
        return p.replace("{id}", str(ids.get("notif") or "x"))
    if p.startswith("/api/market/own/"):
        return p.replace("{id}", str(ids.get("own") or "x"))
    if p == "/api/dramas/{id}/distributions" and ids.get("projectWithDist"):
        return p.replace("{id}", ids["projectWithDist"])
    return p.replace("{id}", str(ids.get("project") or "x"))


def emptiness(body):
    """(is_empty, detail)。空数组 / 全 null / 空 map / 空响应体 / 顶层标量 都算空。"""
    try:
        d = json.loads(body)
    except Exception:
        t = body.decode("utf-8", "replace").strip()
        return (not t), ("空响应体" if not t else "非 JSON 文本: " + t[:40])
    if d is None:
        # 200 + body "null"：首版把非 list/dict 一律当"非空"，这类坏响应会绿着通过
        return True, "顶层为 null"
    if isinstance(d, list):
        return (len(d) == 0), ("数组 %d 项" % len(d))
    if not isinstance(d, dict):
        return True, "顶层是标量 %r（接口不该返回裸标量）" % d
    for k in ("items", "list", "data", "records", "rows", "content"):
        v = d.get(k)
        if isinstance(v, list):
            return (len(v) == 0), ("%s %d 项" % (k, len(v)))
    vals = [v for v in d.values() if v is not None and v != "" and v != [] and v != {}]
    return (not vals), ("%d 个字段有值" % len(vals))


# ================================================================== §1 全覆盖
hdr("1. 全覆盖：源码里的 GET 端点必须逐条进入判定（豁免也要显式登记）")
print("     源码 GET 端点 %d 个；其中本次判定 %d 个，豁免 %d 个" % (LITERAL_GETS, len(GETS), len(EXEMPT)))
# ★ 这两条是"§1 不是口号"的证据：提取结果必须与源码字面量对得上，且有下限。
#   没有它们时，提取正则一旦退化（例如漏掉无参 @GetMapping），循环只是少跑几轮，
#   门禁照样全绿 —— "全覆盖"就成了恒真的装饰。
res("提取出的 GET 端点数(%d) == 源码 @GetMapping 字面量(%d)" % (len(GETS), LITERAL_GETS),
    len(GETS) == LITERAL_GETS)
res("提取端点 ≥ 60 个（防止正则退化后门禁静默缩水）", len(GETS) >= 60)
res("没有'有参数但解析不出路径'的 mapping（第 %d 个可疑项）" % len(SKETCHY), not SKETCHY)
for s in SKETCHY:
    print("        可疑：%s" % s)
dup = [p for p in EXEMPT if p not in ALL_PATHS]
res("豁免清单里的路径都必须真实存在（防止改了接口名、豁免项变成永真装饰）", not dup)
for p in dup:
    print("        源码里找不到：%s" % p)
claimed = set(p for _, _, p in GETS)
res("豁免项必须都是 GET 端点（不把写操作偷偷放进豁免清单）",
    all(p in claimed for p in EXEMPT))

# ================================================================== §2 有数据
# 路径 id 来自"可能为空的父列表"的端点：默认档父列表为空 ⇒ 合法 id 无从构造（subst 只能退化
# 成占位符）⇒ 返回 400 是**"无从判定"**，不是"接口坏了"。demo 档父资源非空，一律严格。
ID_DEPENDENT = {
    # 排期单列表为空 ⇒ 拿不到合法 distribution id
    "/api/distributions/{id}": bool(IDS.get("distribution")),
    # 没有 COMPLETED 项目 ⇒ 没有成片（filmUri 为空），导出必然 400
    "/api/dramas/{id}/export/film/{eid}": bool(IDS.get("hasCompleted")),
}

hdr("2. 有数据：非豁免端点必须 200 且非空"
    + ("（默认档：'空'降级为 SKIP，但清单必须打印）" if PROFILE == "default" else ""))
empty_ones = []
skipped_ones = []
for cls, verb, path in GETS:
    if path in EXEMPT:
        continue
    up = subst(path) + QUERY.get(path, "")
    st, body, ct = req("GET", up, TOKEN)
    # ★ HTTP 错与档位无关：不论是 demo 还是默认档，接口返回 4xx/5xx 都必须是 FAIL。
    #   唯一的例外是"父资源为空 ⇒ 路径参数无从构造"（ID_DEPENDENT）：默认档下降级为 SKIP。
    if st != 200:
        parent_ok = ID_DEPENDENT.get(path)
        if parent_ok is False and PROFILE == "default" and not FALSIFY:
            skip("%-52s HTTP%s（父资源为空，合法 id 无从构造）" % (path, st))
            empty_ones.append(path); skipped_ones.append(path)
            continue
        res("%-52s %s" % (path, "HTTP%s %s" % (st, body.decode("utf-8", "replace")[:70])), False)
        empty_ones.append(path)
        continue
    if path in BINARY:
        need = BINARY[path]
        if len(body) >= need:
            res("%-52s %s bytes" % (path, len(body)), True)
        elif PROFILE == "default" and not FALSIFY:
            skip("%-52s %s bytes（默认档未真合成，mock 成片为占位）" % (path, len(body)))
            empty_ones.append(path); skipped_ones.append(path)
        else:
            res("%-52s %s bytes" % (path, len(body)), False)
            empty_ones.append(path)
    else:
        is_empty, d = emptiness(body)
        if is_empty and PROFILE == "default" and not FALSIFY:
            skip("%-52s %s（默认档无演示播种数据）" % (path, d))
            empty_ones.append(path); skipped_ones.append(path)
        else:
            res("%-52s %s" % (path, d), not is_empty)
            if is_empty:
                empty_ones.append(path)

# ★ 档位差异必须**可见**：默认档下为空的端点逐条列出。
#   把"空"降级成 SKIP 是为了不误报，但**绝不能顺手把差异藏起来** ——
#   否则"默认档看着全绿"就变成新的假象（换了个方向的橡皮图章）。
if not FALSIFY:
    if PROFILE == "default":
        print()
        print("     档位差异：以下 %d 个端点在默认档为空 —— 因为没有演示播种数据，不是接口 bug：" % len(empty_ones))
        for p in empty_ones:
            print("       - %s" % p)
        # 下限断言：防止"默认档下所有端点都空、却门禁全绿"这种反向放水
        judged = len([e for e in GETS if e[2] not in EXEMPT])
        nonempty = judged - len(empty_ones)
        res("默认档非空端点 %d/%d ≥ 下限 40（防止'全空却全绿'的反向放水）" % (nonempty, judged),
            nonempty >= 40)
    else:
        print()
        res("demo 档下不应出现空端点（空 = 播种/链路 bug，而非环境差异）", not empty_ones)

# 豁免项也要检查"形状"：空可以，但字段不能缺
hdr("2b. 豁免端点的形状（空是事实，但字段必须齐全）")
for path, why in EXEMPT.items():
    up = subst(path)
    st, body, _ = req("GET", up, TOKEN)
    try:
        d = json.loads(body)
    except Exception:
        d = None
    if path == "/api/earnings":
        good = isinstance(d, dict) and "items" in d and "total" in d and "totalPayableCents" in d
        res("%s 空但 items/total/totalPayableCents 齐全" % path, good)
    elif path == "/api/dramas/{id}/overrides":
        good = isinstance(d, dict) and isinstance(d.get("items"), list) and "total" in d
        res("%s 空但 items/total 齐全" % path, good)
    elif path == "/api/dramas/{id}/progress":
        need = ["items", "currentStage", "currentStageName", "elapsedMs", "hasProgress"]
        good = isinstance(d, dict) and all(k in d for k in need)
        res("%s 无进度时键仍齐全（%s）" % (path, "/".join(need)), good)
    else:
        res("%s 形状可判定" % path, isinstance(d, (dict, list)))

# ================================================================== §3 形状恒定
hdr("3. 形状恒定：progress 的字段集合与 items 必须自洽")
st, body, _ = req("GET", "/api/dramas/%s/progress" % IDS["project"], TOKEN)
try:
    d = json.loads(body)
except Exception:
    d = {}
need = ["items", "currentStage", "currentStageName", "elapsedMs", "hasProgress"]
res("返回键齐全（%s），而不是空 map" % "/".join(need),
    isinstance(d, dict) and all(k in d for k in need))
res("hasProgress 是布尔", isinstance(d.get("hasProgress"), bool))
# items 与 hasProgress 必须同源同向，否则消费方按哪个判都会错
if isinstance(d, dict):
    n = len(d.get("items") or [])
    res("hasProgress(%s) 与 items(%d 项) 不矛盾" % (d.get("hasProgress"), n),
        bool(d.get("hasProgress")) == (n > 0))
else:
    res("hasProgress 与 items 不矛盾", False)
missing = [k for k in need if k not in (d if isinstance(d, dict) else {})]
if missing:
    print("        实际缺失：%s；拿到 %s" % (missing, json.dumps(d, ensure_ascii=False)[:120]))

# ================================================================== §4 负例
hdr("4. 负例：不存在的项目 id 必须 400 明确报错（不许静默返回空数组）")
BOGUS = "00000000-0000-0000-0000-000000000000"
silent = []
for cls, verb, path in GETS:
    if "{id}" not in path or not path.startswith("/api/dramas/"):
        continue
    up = path.replace("{id}", BOGUS).replace("{eid}", "1").replace("{aid}", "1").replace("{stage}", "SCRIPT")
    st, body, _ = req("GET", up, TOKEN)
    if st == 400:
        try:
            msg = json.loads(body).get("message", "")
        except Exception:
            msg = ""
        res("%-52s 400 %s" % (path, msg[:34]), True)
    else:
        res("%-52s 静默返回 HTTP%s（应为 400）" % (path, st), False)
        silent.append(path)

# 负例 2：不存在的**集** id（项目存在、集不存在）
hdr("4b. 负例：项目存在但集 id 不存在 → 必须报错，而不是空数组")
up = "/api/dramas/%s/episodes/%s/scenes" % (IDS["project"], BOGUS)
st, body, _ = req("GET", up, TOKEN)
try:
    msg = json.loads(body).get("message", "")
except Exception:
    msg = body.decode("utf-8", "replace")[:50]
res("不存在的集 id 被明确拒绝（HTTP%s %s）" % (st, msg[:34]), st == 400)

# 负例 3：★ 400 的**归因必须正确** —— 只断言状态码是不够的。
#   export/film 曾经把"项目 id 打错 / 集 id 打错 / 集在但没成片"三种情况
#   统一报成"该集尚未产出成片，请先跑完 COMPOSE 阶段"，前两种情况下这句
#   建议是**主动误导**（用户会去重跑流水线，而真实原因是参数错了）。
hdr("4c. 负例：导出接口的 400 必须分清「项目不存在 / 集不存在 / 未产出成片」")
st, body, _ = req("GET", "/api/dramas/%s/export/film/1" % BOGUS, TOKEN)
try:
    m1 = json.loads(body).get("message", "")
except Exception:
    m1 = body.decode("utf-8", "replace")[:50]
res("项目不存在时不提'去跑 COMPOSE'（实际：%s）" % m1[:34],
    "项目不存在" in m1 and "COMPOSE" not in m1)

st, body, _ = req("GET", "/api/dramas/%s/export/film/%s" % (IDS["project"], BOGUS), TOKEN)
try:
    m2 = json.loads(body).get("message", "")
except Exception:
    m2 = body.decode("utf-8", "replace")[:50]
res("集不存在时报'该集不存在'而不是'去跑 COMPOSE'（实际：%s）" % m2[:34],
    "该集不存在" in m2)

st, body, _ = req("GET", "/api/dramas/%s/assets/%s/download" % (BOGUS, BOGUS), TOKEN)
try:
    m3 = json.loads(body).get("message", "")
except Exception:
    m3 = body.decode("utf-8", "replace")[:50]
res("资产下载也先校验项目（HTTP%s %s）" % (st, m3[:28]), st == 400 and "项目不存在" in m3)

# ================================================================== §5 豁免自律
hdr("5. 豁免自律：每条豁免都要有实质理由")
for path, why in EXEMPT.items():
    res("%s 的理由足够具体（≥10 字）" % path, len(why.strip()) >= 10)
res("豁免数量克制（≤5 条，防止靠豁免把门禁放水）", len(EXEMPT) <= 5)

# ================================================================== §6 静态 lint
# 本工程全局 spring.jackson.default-property-inclusion=non_null（application.yml:30），
# 于是 Map 里值为 null 的条目会被 Jackson **整个丢掉** —— 写 null 与不写，在响应上完全一样。
# 这类"看起来在表达意图、实际什么都没发生"的代码最难查（它不是报错，是**沉默**）。
#
# ★ 首版 lint 只认字面量 `put("k", null)`，于是 `c == null ? null : c.kind()` 这类
#   语义完全相同的三元式全部逃逸，而脚本却打印"已清零" —— **结论强于事实**。
#   现在两种形态一起抓，并且允许有限豁免：凡"缺键"本身就是正确语义的键，
#   必须在这里**登记理由**（与 §1 的豁免同一套自律：不登记就是红的）。
hdr("6. 静态 lint：可空 put 必须清零或登记理由（全局 non_null 下它等于没写）")
LINT_ALLOW = {
    "latencyGateSec":
        "「未设置时延闸门」用缺键表达；同响应里已另有显式布尔 latencyGateOn，缺键不再有歧义。",
    "maxLatencySec":
        "同上（/models/select 的字段名），伴随 latencyGateOn。",
    "totalCostCents":
        "样本里一条成本记录都没有时用缺键表达；同响应已有 withCost/withoutCost 与 empty 说明。"
        "写 0 会被误读成「成本为 0」。",
    "roi":
        "无法计算时缺键：0% 与「算不出」是两回事，靠 withCost 显式区分，不能拿 0 冒充。",
}
srcs = glob.glob(os.path.join(ROOT, "drama-server/src/main/java/com/drama/server/**/*.java"),
                 recursive=True)
# 三种形态：
#   a) 字面量            put("k", null)
#   b) 三元式假分支 null  put("k", cond ? v : null)
#   c) 三元式真分支 null  put("k", cond ? null : v)      ← 首版漏了这一种，
#      于是 `c == null ? null : c.kind()` 全部逃逸，脚本却打印"已清零"。
# 覆盖边界（诚实说明）：值表达式里若出现括号（例如包一层 nz(...)），本 lint 不再深入；
# 那种写法本身就是"已做哨兵包装"，属于要鼓励的形式。
pat_lit = re.compile(r'\.put\(\s*"([A-Za-z0-9_]+)"\s*,\s*null\s*\)')
pat_false = re.compile(r'\.put\(\s*"([A-Za-z0-9_]+)"\s*,[^;()]*?:\s*null\s*\)')
pat_true = re.compile(r'\.put\(\s*"([A-Za-z0-9_]+)"\s*,[^;()]*?\?\s*null\b')
hits, allowed = [], []
for f in srcs:
    txt = io.open(f, encoding="utf-8").read()
    rel = os.path.relpath(f, ROOT).replace("\\", "/")
    for pat in (pat_lit, pat_false, pat_true):
        for m in pat.finditer(txt):
            key = m.group(1)
            line = txt.count("\n", 0, m.start()) + 1
            rec = "%s:%d  %s" % (rel, line, key)
            (allowed if key in LINT_ALLOW else hits).append(rec)
res("未登记的可空 put：%d 处（已登记豁免 %d 处）" % (len(hits), len(allowed)), not hits)
for h in hits:
    print("        未登记：%s" % h)
res("每条 lint 豁免都必须给出理由（防止豁免清单变成垃圾桶）",
    all(len(v.strip()) >= 10 for v in LINT_ALLOW.values()))
for a in allowed:
    print("        已登记：%s" % a)

# ================================================================== §7 终态守恒
# 进度快照是**内存态**，只在"项目进入终态"时被清掉。曾经只有成功收片（completeProject）
# 一条路径清了它，于是任何失败/暂停过的项目，/progress 会永久返回 hasProgress=true +
# 陈旧 items + 一直涨的 elapsedMs，"在不在跑"根本判不出来；项目被删后条目也永不回收。
# 这条断言做静态守恒检查：**每个把项目置为终态的赋值，都要配一次清快照**。
#
# 两个必须收窄的点（首版就栽在这）：
#   ① 只认 `setStatus(DramaProject.Status.X)`。若按子串数 "Status.FAILED"，
#      枚举定义、`DramaProject.Status.COMPLETED.name()` 这类用法都会被算成一次终态赋值
#      —— 首版因此报了 8 个假 FAIL，全是噪音。
#   ② 允许**带理由**的豁免（启动期恢复的内存快照必然是空的）。
hdr("7. 终态守恒：给项目赋终态的地方必须清进度快照")
TERM_PAT = re.compile(
    r'setStatus\(\s*DramaProject\.Status\.(FAILED|SUSPENDED_INSUFFICIENT_CREDITS|COMPLETED)\b')
CLEAR_MARKS = ("progress.clear(", "progressService.clear(")
LINT7_ALLOW = {
    "service/OrphanRunRecovery.java":
        "启动期孤儿恢复（@Order(15)）：此刻进程刚开始，StageProgressService 是纯内存态、"
        "必然为空，没有可清的陈旧快照；等它变成持久化实现时这条豁免必须撤掉。",
}
bad_files = []
for f in glob.glob(os.path.join(ROOT, "drama-server/src/main/java/com/drama/server/**/*.java"),
                   recursive=True):
    txt = io.open(f, encoding="utf-8").read()
    terms = len(TERM_PAT.findall(txt))
    if terms == 0:
        continue
    clears = sum(txt.count(m) for m in CLEAR_MARKS)
    rel = os.path.relpath(f, ROOT).replace("\\", "/").replace(
        "drama-server/src/main/java/com/drama/server/", "")
    if rel in LINT7_ALLOW:
        res("%s：终态赋值 %d 处 / 清快照 %d 处（已登记豁免）" % (rel, terms, clears), True)
        print("        理由：%s" % LINT7_ALLOW[rel])
        continue
    okf = clears >= terms
    res("%s：终态赋值 %d 处 / 清快照 %d 处" % (rel, terms, clears), okf)
    if not okf:
        bad_files.append(rel)
res("所有含终态赋值的地方都做了清快照（或已登记理由）", not bad_files)
res("§7 豁免都必须给出理由", all(len(v.strip()) >= 10 for v in LINT7_ALLOW.values()))

# ================================================================== 汇总
print()
if silent:
    print("静默空的端点（应当逐个补 require(id)）：")
    for p in silent:
        print("   -", p)
print()
if FAIL == 0:
    print("\033[32mPASS=%d FAIL=%d SKIP=%d\033[0m" % (PASS, FAIL, SKIP))
else:
    print("\033[31mPASS=%d FAIL=%d SKIP=%d\033[0m" % (PASS, FAIL, SKIP))
# SKIP 只在"默认档没有播种数据"时出现 —— 它**不等于**"这项没问题"，而是"这项在本档无从判定"。
# 数据面的权威判据仍是 demo 档（那里 0 SKIP 才是真全绿），所以这里必须显式提醒。
if SKIP > 0:
    print("\033[33m注：%d 项因'默认档无演示播种数据'而 SKIP；数据面的完整判据请回 demo 档跑"
          "（EXPECT_PROFILE=demo，期望 0 SKIP）\033[0m" % SKIP)
sys.exit(1 if FAIL else 0)
PY

RC=$?
echo
# 退出码约定：0=全绿；1=有 FAIL（反打模式下 1 表示"变红成功"）；2=环境未就绪。
# ★ 2 必须单独处理：后端没起时登录会 exit(2)，若把它也算作"变红"，反打就成了**真空通过**。
if [ "$RC" -eq 2 ]; then
  echo "环境未就绪（登录失败 / 后端不可达）—— 这不等于门禁变红。请先起 demo 档后端。"
  exit 2
fi
if [ "$FALSIFY" = 1 ]; then
  if [ "$RC" -eq 1 ]; then
    echo "反打模式：门禁变红 ✓（断言确实在被求值）"
    echo "  注：反打只能证明'断言在被求值'，证明不了'它能识别该失败模式'。"
    echo "      后者要拿**已知坏输入**打（例如往源码里塞一行 put(k, null) 看 §6 是否变红）。"
    exit 0
  fi
  echo "反打模式：门禁**没有**变红 ✗（断言可能是恒真的装饰）"; exit 1
fi
if [ "$RC" -eq 0 ]; then
  echo "全量接口覆盖门禁：全绿 ✓（档位前提=$EXPECT_PROFILE）"; exit 0
fi
echo "全量接口覆盖门禁：有 FAIL ✗"; exit 1
