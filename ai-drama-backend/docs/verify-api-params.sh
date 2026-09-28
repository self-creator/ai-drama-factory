#!/usr/bin/env bash
# =============================================================================
# docs/verify-api-params.sh —— 跨仓库参数契约门禁（**纯静态，不需要后端**）
#
# 守的是本项目第一高发病：**"传了没用"**。
#
# 两个通道都算，因为两个通道都会**静默失效**（不报错、只是没效果）：
#   ① query 通道 —— Spring 对多余的 query 参数是**静默丢弃**。
#      最典型的一次是市场热榜的 `genre`：后端**根本没声明这个参数**，选哪个题材都一个结果。
#   ② body  通道 —— `@RequestBody Map<String,Object>` **什么键都收**，代码没读的键
#      照样无声无息地丢掉（不是 Jackson 报"未知字段"，是压根没人看它）。
#
# 本轮两个真事故都在这里被抓到（都是"人肉对一遍"漏掉的）：
#   · /accounts/{id}/authorize 的 authorized 走 query，后端却从 @RequestBody 读
#     ⇒ 恒为 true：界面提示"已取消授权"时，服务端其实刚设成 true。
#   · /accounts/{id}/toggle 前端传目标值 enabled，后端**根本没声明**（无参盲翻转）
#     ⇒ 本地状态一旦不同步，界面提示的与库里落下的相反。
#
#   对前端 `src/api/*.js` 里每个调用的参数，按路径找到后端对应端点，断言：
#     · `{ params: {...} }` 里的每个键，后端有 @RequestParam 声明；
#     · `http.post(url, {...})` 的 body 字面量里的每个键，后端从 body 里**读过**。
#
# 三类结论分开报（"误报与没牙一样有害"）：
#   ✗ FAIL —— 路径匹配上了，但键没声明/没读（真·静默丢弃）
#   ○ SKIP —— 静态判不了（`...展开`、变量、DTO body）或路径没匹配上
#
# 用法：
#   bash docs/verify-api-params.sh              # 正跑
#   bash docs/verify-api-params.sh --self-test  # 反打：喂合成代码，要求"坏的抓到、好的不误报"
# =============================================================================
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="${PY:-python}"
SELF_TEST=0
[ "${1:-}" = "--self-test" ] && SELF_TEST=1

export WB_ROOT="$ROOT" SELF_TEST
echo "参数契约门禁（跨仓库静态核对：query 通道 + body 通道）   后端根=$ROOT   模式=$([ "$SELF_TEST" = 1 ] && echo 反打 || echo 正跑)"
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
FRONTEND = os.path.normpath(os.path.join(ROOT, "..", "ai-drama-frontend"))
WEB = os.path.join(ROOT, "drama-server/src/main/java/com/drama/server/web")

VERBS = ("Get", "Post", "Put", "Delete")


def norm(p):
    """把 `{id}` 与 `${id}` 都归一成 `{}`，便于跨语言比对。"""
    p = re.sub(r'\$\{[^}]*\}', '{}', p)
    p = re.sub(r'\{[^}]*\}', '{}', p)
    return "/" + "/".join(s for s in p.strip("/").split("/") if s)


def strip_api(p):
    """去掉开头的 /api 段：前端 axios 的 baseURL 已经是 /api，请求路径里不会再带它。"""
    segs = p.strip("/").split("/")
    if segs and segs[0] == "api":
        segs = segs[1:]
    return "/" + "/".join(segs)


PARAM_RE = re.compile(
    r'@(RequestParam|PathVariable|RequestBody|RequestPart)'
    r'(?:\(([^)]*)\))?\s+(?:final\s+)?([\w.<>,\[\] ?]+?)\s+(\w+)\s*[,)]')


def body_keys_of(block, name):
    """后端从这个 body map 里**实际读过**的键。

    两种写法都要认（本项目两种都在用）：
      body.get("k") / body.containsKey("k") / body.getOrDefault("k", …)
      str(body, "k") / longOf(body, "k") / intOf(body, "k") / boolOf(body, "k")
    """
    keys = set(re.findall(r'\b%s\s*\.\s*(?:get|containsKey|getOrDefault)\s*\(\s*"([^"]+)"' % re.escape(name), block))
    keys |= set(re.findall(r'\b\w+\s*\(\s*%s\s*,\s*"([^"]+)"' % re.escape(name), block))
    return keys


def backend_endpoints(srcs):
    """{候选归一化路径: (query 参数名集合, body 键集合|None, 出处)}

    body 键集合为 None 表示"这个端点的 body 是 DTO/静态判不了"，调用方只做 SKIP。
    """
    eps = {}
    for name, src in srcs.items():
        cls = re.search(r'@RequestMapping\(\s*"([^"]*)"', src)
        base = cls.group(1) if cls else ""
        for m in re.finditer(r'@(?:%s)Mapping\b' % "|".join(VERBS), src):
            start = m.start()
            nxts = [src.find("@%sMapping" % v, m.end()) for v in VERBS]
            nxts = [n for n in nxts if n > 0]
            end = min(nxts) if nxts else len(src)
            block = src[start:end]
            mp = re.search(r'@(?:%s)Mapping\(\s*"([^"]*)"' % "|".join(VERBS), block)
            path = mp.group(1) if mp else ""
            sig_end = block.find(") {")
            # ★ 必须把 `)` 一起纳入：否则**最后一个参数**后面没有 `,`/`)` 可匹配，
            #   会被整条漏掉 —— 表现为"已声明的参数被误报成没声明"（自检抓到的就是这个）。
            sig = block[:sig_end + 1] if sig_end > 0 else block

            query, body_keys, body_known = set(), set(), True
            for pm in PARAM_RE.finditer(sig):
                ann, annargs, typ, pname = pm.group(1), pm.group(2) or "", pm.group(3), pm.group(4)
                if ann == "RequestParam":
                    nm = re.search(r'(?:name|value)\s*=\s*"([^"]+)"', annargs)
                    query.add(nm.group(1) if nm else pname)
                elif ann in ("RequestBody", "RequestPart"):
                    if "Map" in typ or "JsonNode" in typ:
                        body_keys |= body_keys_of(block, pname)
                    else:
                        body_known = False  # DTO：字段名静态判不了，宁 SKIP 不乱报

            full = norm(base + path)
            for cand in {full, norm(path), strip_api(full), strip_api(norm(path))}:
                if cand and cand != "/":
                    cur = eps.setdefault(cand, (set(), set(), True, name))
                    cur[0].update(query)
                    cur[1].update(body_keys)
                    if not body_known:
                        cur = eps[cand]
                        eps[cand] = (cur[0], cur[1], False, cur[3])
    return eps


def first_object(rest):
    """取 rest 里第一个顶层 `{...}` 的内容（配平括号）；没有则 None。

    用来把 axios 的 `data` 与 `config` 分开：`post(url, {a}, {params:{b}})`
    第一个对象是 body，第二个是 config。
    """
    i = rest.find("{")
    if i < 0:
        return None
    depth = 0
    for j in range(i, len(rest)):
        c = rest[j]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return rest[i + 1:j]
    return None


def obj_keys(block):
    """对象字面量里的键名集合 + 是否含 `...展开`。"""
    dynamic = "..." in block
    keys = set(re.findall(r'(?:^|,)\s*([A-Za-z_]\w*)\s*(?=,|:|$)', block))
    return keys, dynamic


# axios 内置的 config 键；此外还要**从项目的 http 封装里现刮**自定义开关
# （`src/utils/http.js` 里 `config.silent` ⇒ 本项目多了个 `silent`）。
# 不刮的后果就是误报：`http.get('/auth/me', { silent: true })` 会被当成"body 传了但后端没读"。
# 「误报与没牙一样有害」—— 报警报错了，人就学会无视它了。
BUILTIN_CONFIG_KEYS = {"params", "headers", "responseType", "timeout", "baseURL", "withCredentials"}


def custom_config_keys(wrapper_src):
    if not wrapper_src:
        return set()
    return set(re.findall(r'config\s*(?:&&\s*config|\?\.|\.)\s*(\w+)', wrapper_src))


def frontend_calls(text, config_keys):
    """[(路径, query键, query可判, body键, body可判, 行号)]

    可判=False 表示写法本身静态判不了（变量 / `...展开`），门禁要**明说**而不是装作没看见。

    按 HTTP 动词区分参数位（axios 约定，本项目直接用 axios 实例）：
      get/delete(url, config)        —— 第二个对象**永远是 config**，没有 body
      post/put(url, data, config)    —— 第一个对象才是 data
    分不清这两者就会把 `{ silent: true }` 误报成 body。
    """
    out = []
    for i, line in enumerate(text.split("\n"), 1):
        m = re.search(r'http\.(get|post|put|delete)\(\s*[`\'"]([^`\'"]+)[`\'"]\s*,(.*)$', line)
        if not m:
            continue
        verb, path, rest = m.group(1), m.group(2), m.group(3)

        # ---- query 通道：params: {...}  /  params: <变量>
        q_keys, q_ok = set(), False
        pm = re.search(r'params:\s*\{', rest)
        if pm:
            blk = first_object(rest[pm.end() - 1:])
            if blk is not None:
                q_keys, q_dyn = obj_keys(blk)
                q_ok = not q_dyn
        elif re.search(r'params:\s*[A-Za-z_]\w*', rest):
            q_ok = False  # 明确记为盲区（如 rankings: (params) => http.get(p, { params })）

        # ---- body 通道：只有 post/put 的第一个对象字面量是 data
        b_keys, b_ok = set(), True
        if verb in ("get", "delete"):
            b_ok = True  # 该动词没有 data 位，不判
        else:
            blk = first_object(rest)
            if blk is None:
                b_ok = False  # body 是变量（`body`、`formData`）⇒ 判不了
            else:
                probe, _ = obj_keys(blk)
                if probe & config_keys:
                    b_keys, b_ok = set(), True  # 这是 config 对象，没有 body
                else:
                    b_keys, b_dyn = obj_keys(blk)
                    b_ok = not b_dyn

        out.append((path, q_keys, q_ok, b_keys, b_ok, i))
    return out


def analyze(backend_srcs, frontend_srcs, config_keys):
    eps = backend_endpoints(backend_srcs)
    bad, skipped, unmatched = [], [], []
    for fname, text in frontend_srcs.items():
        for path, qk, q_ok, bk, b_ok, lineno in frontend_calls(text, config_keys):
            n = norm(path)
            hit = None
            for cand in (n, strip_api(n)):
                if cand in eps:
                    hit = eps[cand]
                    break
            if hit is None:
                unmatched.append((fname, path, lineno))
                continue
            declared_q, declared_b, b_known, origin = hit

            if q_ok and qk:
                missing = {k for k in qk if k not in declared_q}
                if missing:
                    bad.append((fname, path, lineno, "query", sorted(missing), origin))

            if bk:
                if not b_ok:
                    skipped.append((fname, path, lineno, "body 里有变量或 ...展开，静态判不了键"))
                elif not b_known:
                    skipped.append((fname, path, lineno, "%s 的 body 是 DTO，字段名静态判不了" % origin))
                else:
                    missing = {k for k in bk if k not in declared_b}
                    if missing:
                        bad.append((fname, path, lineno, "body", sorted(missing), origin))
            elif not b_ok and not q_ok:
                skipped.append((fname, path, lineno, "参数由变量传入，静态判不了键"))
    return bad, skipped, unmatched


def read(dirpath, pattern, exclude=()):
    out = {}
    for path in glob.glob(os.path.join(dirpath, pattern), recursive=True):
        if any(e in path for e in exclude):
            continue
        out[os.path.relpath(path, dirpath)] = io.open(path, encoding="utf-8").read()
    return out


# ------------------------------------------------------------------ 反打自检
if SELF_TEST:
    syn_backend = {
        "X.java": '''
@RestController
@RequestMapping("/api/things")
public class X {
    @GetMapping("/{id}")
    public Object one(@PathVariable String id, @RequestParam(required = false) String declared) { return null; }

    @PostMapping
    public Object create(@RequestBody Map<String, Object> body) {
        String a = str(body, "ok");
        String b = String.valueOf(body.get("alsok"));
        return null;
    }

    @PostMapping("/dto")
    public Object dto(@RequestBody MyDto d) { return null; }
}
''',
    }
    syn_frontend = {
        "api.js": """
export const a = {
  qOk:   (p) => http.get(`/things/${p.id}`, { params: { declared: 1 } }),
  qBad:  (p) => http.get(`/things/${p.id}`, { params: { NOT_DECLARED: 1 } }),
  bOk:   (p) => http.post('/things', { ok: 1, alsok: 2 }),
  bBad:  (p) => http.post('/things', { NOT_IN_BODY: 1 }),
  cfgGet:(p) => http.get(`/things/${p.id}`, { silent: true }),
}
""",
    }
    syn_frontend_dyn = {
        "api.js": """
const q = (p) => http.get(`/things/${p.id}`, { params: { ...p } })
const b = () => http.post('/things', { ...payload })
const d = () => http.post('/things/dto', { whatever: 1 })
""",
    }
    syn_wrapper = "const silent = config && config.silent === true\n"
    cfg_keys = BUILTIN_CONFIG_KEYS | custom_config_keys(syn_wrapper)
    b1, s1, u1 = analyze(syn_backend, syn_frontend, cfg_keys)
    b2, s2, _ = analyze(syn_backend, syn_frontend_dyn, cfg_keys)

    def flagged(tag, needle, rows=None):
        rows = b1 if rows is None else rows
        return any(x[3] == tag and needle in x[4] for x in rows)

    got_q_bad = flagged("query", "NOT_DECLARED")
    got_b_bad = flagged("body", "NOT_IN_BODY")
    no_false_good = not (flagged("query", "declared") or flagged("body", "ok") or flagged("body", "alsok"))
    matched = not u1
    spread_skipped = len(s2) >= 2 and not b2
    dto_skipped = any("DTO" in x[3] for x in s2)
    # ★ 这一条就是本轮的真误报：GET 的第二个对象是 config 不是 body，
    #   且 `silent` 是本项目自定义开关（从 http 封装里刮出来的）—— 两重都得对才不报。
    cfg_not_false = (not flagged("body", "silent")) and ("silent" in custom_config_keys(syn_wrapper))
    # ★ 不带括号的 `@PostMapping`（本项目 AccountController/DramaController 就有）若被漏掉，
    #   该端点整条不进门禁 ⇒ bBad 会"没匹配上"、抓不到。用"零未匹配"锁住这个覆盖缺口。
    bare_covered = not any(x[1] == "/things" for x in u1) and got_b_bad

    def line(name, ok):
        print("  %s %s" % ("\033[32mPASS\033[0m" if ok else "\033[31mFAIL\033[0m", name))
        return 1 if ok else 0

    print("反打：拿已知坏输入验证检测器本身")
    p = 0
    p += line("query 通道：抓到「传了但后端没声明」（NOT_DECLARED）", got_q_bad)
    p += line("body  通道：抓到「body 传了但后端没读」（NOT_IN_BODY）", got_b_bad)
    p += line("不误报：已声明(declared) / 已读(ok,alsok) / 路径变量(id)", no_false_good)
    p += line("路径归一化能把 ${id} 对到 {id}（不被误判为未匹配）", matched)
    p += line("参数里有 ...展开 时降级为 SKIP 而不是乱报", spread_skipped)
    p += line("body 是 DTO 时降级为 SKIP（不许按 Map 的规矩乱判）", dto_skipped)
    p += line("GET 的自定义 config 开关(silent) 不被误报成 body", cfg_not_false)
    p += line("不带括号的 @PostMapping 也被收录（不留下未匹配的覆盖缺口）", bare_covered)
    print()
    if p == 8:
        print("\033[32m检测器自检通过（8/8）\033[0m")
        sys.exit(0)
    print("\033[31m检测器自检失败：断言不可信，先修检测器\033[0m")
    sys.exit(1)

# ------------------------------------------------------------------ 正跑
if not os.path.isdir(FRONTEND):
    print("未找到前端工程（%s），跳过" % FRONTEND)
    sys.exit(0)

backend = read(WEB, "*.java")
frontend = {}
for d in ("src/api", "src/views", "src/stores", "src/utils"):
    full = os.path.join(FRONTEND, d)
    if os.path.isdir(full):
        for path in glob.glob(os.path.join(full, "**", "*.*"), recursive=True):
            if path.endswith((".js", ".vue", ".mjs")):
                frontend[os.path.relpath(path, FRONTEND)] = io.open(path, encoding="utf-8").read()

wrapper = next((v for k, v in frontend.items()
                if k.replace("\\", "/").endswith("utils/http.js")), "")
cfg_keys = BUILTIN_CONFIG_KEYS | custom_config_keys(wrapper)
custom = sorted(cfg_keys - BUILTIN_CONFIG_KEYS)

bad, skipped, unmatched = analyze(backend, frontend, cfg_keys)

print("前端 %d 个文件里带参数的调用，匹配后端 %d 个端点"
      % (len(frontend), len(backend_endpoints(backend))))
print("从 http 封装里刮到的自定义 config 键：%s（识别为 config、不当 body）"
      % (", ".join(custom) if custom else "无"))
print()
if bad:
    for fname, path, lineno, tag, missing, origin in bad:
        print("  \033[31m✗\033[0m %s:%d  %s" % (fname, lineno, path))
        print("     %s 通道发送了 %s，但 %s 没声明/没读 ⇒ Spring 会**静默丢弃**（不报错、只是没效果）"
              % (tag, ", ".join(missing), origin))
    print()
if skipped:
    for fname, path, lineno, why in skipped:
        print("  \033[33m○\033[0m %s:%d  %s  （%s）" % (fname, lineno, path, why))
if unmatched:
    for fname, path, lineno in unmatched:
        print("  \033[33m○\033[0m %s:%d  %s  （未匹配到后端端点，可能由别处拼接）" % (fname, lineno, path))

if bad:
    print()
    print("\033[31m参数契约门禁：%d 处静默丢弃\033[0m" % len(bad))
    sys.exit(1)
print("\033[32m参数契约门禁：全绿 ✓\033[0m（SKIP %d 项 / 未匹配 %d 项）" % (len(skipped), len(unmatched)))
PY
RC=$?

echo
if [ "$RC" -eq 0 ]; then echo "参数契约：全绿 ✓"; exit 0; fi
echo "参数契约：有问题 ✗"; exit 1
