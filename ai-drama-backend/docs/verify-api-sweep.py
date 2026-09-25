#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""前端接口全量扫荡 —— 逐一命中 ai-drama-frontend/src/api/*.js 里的每个调用。

用途：把「前端会发的每一个请求」都在真实后端上打一遍，断言 HTTP 码与关键字段，
      再顺带验证返回体形状是否与前端读取方式一致（前端读不到的字段 = 页面空白 = bug）。

用法：
    python docs/verify-api-sweep.py                    # 直连 127.0.0.1:8080
    python docs/verify-api-sweep.py --via-proxy 5173   # 走 vite 代理

退出码：0 = 全绿；1 = 有失败。
"""
import argparse
import json
import sys
import urllib.error
import urllib.request

ADMIN = ("admin", "admin123")

p_pass, p_fail, p_skip = 0, 0, 0
failures, skips = [], []
PIPELINE = False


def find_key(obj, key):
    """在嵌套 JSON 里递归找第一个出现的 key（用于稳健取 id / providerId）。"""
    if isinstance(obj, dict):
        if key in obj:
            return obj[key]
        for v in obj.values():
            r = find_key(v, key)
            if r is not None:
                return r
    elif isinstance(obj, list):
        for v in obj:
            r = find_key(v, key)
            if r is not None:
                return r
    return None


class Client:
    def __init__(self, base):
        # 关键：本机有 http_proxy 环境变量，必须显式禁用，否则 localhost 也被塞进代理
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.base = base.rstrip("/")
        self.token = None

    def raw(self, method, path, body=None, token=None):
        url = self.base + path
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(url, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        tk = token if token is not None else self.token
        if tk:
            req.add_header("Authorization", "Bearer " + tk)
        try:
            with self.opener.open(req, timeout=40) as r:
                return r.status, r.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8", "replace")
        except Exception as e:  # 连接层错误
            return 0, "CONNECTION_ERROR: %r" % (e,)


def check(cli, method, path, body=None, keys=(), expect=None, desc=None, skip=None, soft=False):
    """打一个端点：断言 2xx、断言 keys 全部存在。

    soft=True 用于「状态相关」的端点（如对运行中项目重试必然 409）：
    4xx 且返回结构化错误体时记为 ok*（状态守卫生效），不算缺陷。
    """
    global p_pass, p_fail, p_skip
    label = "%s %s" % (method, path)
    if skip:
        p_skip += 1
        skips.append("%s  (%s)" % (label, skip))
        print("  skip  %-58s %s" % (label, skip))
        return None
    code, text = cli.raw(method, path, body)
    ok = 200 <= code < 300
    if ok and expect:
        ok = code == expect
    parsed, perr = None, None
    try:
        parsed = json.loads(text)
    except Exception as e:
        perr = e

    if not ok and soft and 400 <= code < 500 and isinstance(parsed, dict) and "error" in parsed:
        p_pass += 1
        print("  ok*   %-58s %s  [状态守卫] %s" % (label, code, str(parsed.get("message"))[:44]))
        return parsed

    if ok and isinstance(parsed, dict) and "error" in parsed:
        ok = False  # 业务错误体

    missing = []
    if ok and keys:
        if not isinstance(parsed, dict):
            ok, missing = False, list(keys)
        else:
            missing = [k for k in keys if k not in parsed]
            if missing:
                ok = False

    prev = text[:150].replace("\n", " ")
    if ok:
        p_pass += 1
        extra = ""
        if isinstance(parsed, list):
            extra = "len=%d" % len(parsed)
        elif isinstance(parsed, dict):
            extra = ",".join(list(parsed.keys())[:6])
        print("  ok    %-58s %s  %s" % (label, code, extra))
    else:
        p_fail += 1
        why = "HTTP %s" % code
        if perr:
            why += " 非JSON(%s)" % type(perr).__name__
        if missing:
            why += " 缺字段 %s" % missing
        reason = "%s %s -> %s\n        %s" % (method, path, why, prev)
        failures.append(reason)
        print("  FAIL  %-58s %s" % (label, why))
        print("        %s" % prev)
    return parsed


def head(t):
    print("\n\033[1m%s\033[0m" % t)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", default="8080")
    ap.add_argument("--via-proxy", action="store_true", help="走 vite 代理端口")
    ap.add_argument("--with-pipeline", action="store_true",
                    help="额外触发一次真实生产（耗积分、跑 11 工序），默认不跑")
    args = ap.parse_args()
    global PIPELINE
    PIPELINE = args.with_pipeline
    if args.via_proxy:
        base = "http://%s:5173/api" % args.host
    else:
        base = "http://%s:%s/api" % (args.host, args.port)
    cli = Client(base)
    print("目标后端: %s" % base)

    # ---------------------------------------------------------------- 认证
    head("① 认证 /api/auth")
    st, t = cli.raw("POST", "/auth/login", {"username": ADMIN[0], "password": ADMIN[1]})
    if st != 200:
        print("  FATAL 登录失败 %s %s" % (st, t[:200]))
        return 1
    tok = json.loads(t)["token"]
    cli.token = tok
    print("  ok    POST /auth/login                                       200  token 已获取")
    p_pass_inc()
    check(cli, "GET", "/auth/me", keys=("id", "username", "role"))
    check(cli, "GET", "/auth/profile", keys=("id", "username"))

    # ---------------------------------------------------------------- 工作台
    head("② 工作台 /api/workspace")
    check(cli, "GET", "/workspace/overview")
    check(cli, "GET", "/workspace/projects")

    # ---------------------------------------------------------------- 剧目
    head("③ 剧目 /api/dramas")
    created = check(cli, "POST", "/dramas", {
        "title": "__SWEEP__契约扫荡", "theme": "都市逆袭", "style": "写实",
        "episodeCount": 1, "scenesPerEpisode": 2,
    })
    check(cli, "GET", "/dramas")
    did = (created or {}).get("id") or (created or {}).get("projectId")
    if not did:
        lst = cli.raw("GET", "/dramas")[1]
        try:
            arr = json.loads(lst)
            arr = arr if isinstance(arr, list) else arr.get("items") or arr.get("dramas") or []
            did = arr[0]["id"] if arr else None
        except Exception:
            did = None
    print("    → 测试剧目 id = %s" % did)
    if did:
        check(cli, "GET", "/dramas/%s" % did)
        check(cli, "GET", "/dramas/%s/queue" % did)
        check(cli, "GET", "/dramas/%s/progress" % did)
        eps = check(cli, "GET", "/dramas/%s/episodes" % did)
        eid = None
        if isinstance(eps, list) and eps:
            eid = eps[0].get("id") or eps[0].get("episodeId")
        check(cli, "GET", "/dramas/%s/episodes/%s/scenes" % (did, eid),
              skip=None if eid else "无分集数据")
        check(cli, "GET", "/dramas/%s/assets" % did)
        check(cli, "GET", "/dramas/%s/logs" % did)
        check(cli, "GET", "/dramas/%s/distributions" % did)
        if PIPELINE:
            check(cli, "POST", "/dramas/%s/start" % did)
            check(cli, "POST", "/dramas/%s/retry" % did, {"fromStage": "SCRIPT"}, soft=True)
        else:
            check(cli, "POST", "/dramas/%s/start" % did, skip="默认不跑全流水线，加 --with-pipeline 开启")
            check(cli, "POST", "/dramas/%s/retry" % did, skip="同上")

    # ---------------------------------------------------------------- 模型中心
    head("④ 模型中心 /api/models")
    check(cli, "GET", "/models/strategies")
    cat = check(cli, "GET", "/models/catalog", keys=("total", "grouped"))
    check(cli, "GET", "/models/current")
    check(cli, "GET", "/models/coverage")
    check(cli, "GET", "/models/plan")
    check(cli, "GET", "/models/select?capability=ScriptGenerator")
    check(cli, "POST", "/models/apply?strategy=BALANCED")
    prov = find_key(cat, "providerId")
    check(cli, "POST", "/models/probe?providerId=%s&capability=ScriptGenerator" % (prov or "mock-script"))
    check(cli, "POST", "/models/reset")

    # ---------------------------------------------------------------- 计费
    head("⑤ 计费 /api/plans|credits|revenue|earnings")
    plans = check(cli, "GET", "/plans")
    check(cli, "GET", "/subscriptions")
    code = None
    if isinstance(plans, list) and plans:
        code = plans[0].get("code")
    elif isinstance(plans, dict):
        arr = plans.get("plans") or plans.get("items") or []
        code = arr[0].get("code") if arr else None
    check(cli, "POST", "/subscriptions", {"planCode": code or "FREE"}, skip=None if code else "无套餐数据")
    # 首赠领取状态：前端据此提示「赠送积分已领取过」
    check(cli, "GET", "/subscriptions/plan-grants", keys=("items", "claimedPlanCodes"))

    # --- 首赠幂等：同一套餐连订两次，第二次必须 creditsGranted=0 且余额不再增长 ---
    # 本次修复的漏洞回归门：原实现每点一次订阅就白送一个月套餐积分，可无限刷。
    if code:
        def _balance():
            _, txt = cli.raw("GET", "/credits")
            return (json.loads(txt) or {}).get("balance")

        cli.raw("POST", "/subscriptions", {"planCode": code})
        b2 = _balance()
        _, txt2 = cli.raw("POST", "/subscriptions", {"planCode": code})
        b3 = _balance()
        try:
            second = json.loads(txt2)
        except Exception:
            second = {}
        second = second if isinstance(second, dict) else {}
        assert_true(
            "POST /subscriptions ×2 (幂等)",
            second.get("creditsGranted") == 0 and b2 == b3,
            detail_pass="重复订阅未再发放（余额 %s -> %s）" % (b2, b3),
            detail_fail="重复订阅仍发放 creditsGranted=%s（余额 %s -> %s）"
                        % (second.get("creditsGranted"), b2, b3),
        )
    check(cli, "GET", "/credits", keys=("balance",))
    check(cli, "GET", "/credits/transactions")
    check(cli, "GET", "/credits/usage?days=30")
    check(cli, "GET", "/credits/orders")
    check(cli, "POST", "/credits/topup", {"credits": 100, "channel": "manual"})
    check(cli, "GET", "/revenue?days=30")
    check(cli, "GET", "/revenue/rates")
    check(cli, "GET", "/earnings")

    # ---------------------------------------------------------------- 分发
    head("⑥ 分发 /api/distributions")
    check(cli, "GET", "/distributions/platforms", keys=("platforms",))
    check(cli, "GET", "/distributions")
    check(cli, "GET", "/distributions/stats")

    # ---------------------------------------------------------------- 账号
    head("⑦ 矩阵账号 /api/accounts")
    accs = check(cli, "GET", "/accounts")
    check(cli, "GET", "/accounts/stats")
    aid = None
    if isinstance(accs, list) and accs:
        aid = accs[0].get("id")
    check(cli, "POST", "/accounts", {"platformId": "mock-distribution", "accountName": "__SWEEP__账号",
                                     "remark": "契约扫荡占位"}, desc="绑定矩阵账号")
    check(cli, "POST", "/accounts/%s/authorize?authorized=true" % (aid or "none"),
          skip=None if aid else "无账号数据")
    check(cli, "POST", "/accounts/%s/toggle?enabled=false" % (aid or "none"),
          skip=None if aid else "无账号数据")
    if aid:
        check(cli, "DELETE", "/accounts/%s" % aid)

    # ---------------------------------------------------------------- 市场
    head("⑧ 市场看盘 /api/market")
    check(cli, "GET", "/market/sources")
    check(cli, "GET", "/market/rankings?limit=10")
    check(cli, "GET", "/market/genres")
    check(cli, "POST", "/market/collect", {})
    own = check(cli, "GET", "/market/own")
    check(cli, "GET", "/market/own/roi")
    oid = None
    if isinstance(own, list) and own:
        oid = own[0].get("id")
    # 观察必须挂在**真实剧目**上（后端据此做 ROI 与题材正反馈分析），projectId 是必填。
    # 字段名也以 MarketController 为准：platform / genre / views / completionRate …
    # （早先这里写成 platformId + title，两个都不是后端字段 ⇒ 必然 400）
    # 注：用 check(skip=...) 而不是自己 p_skip += 1 —— main() 里赋值会让 p_skip 变成局部变量，
    #     直接抛 UnboundLocalError（脚本自己崩掉，比断言失败更难查）。
    made = check(cli, "POST", "/market/own", {
        "projectId": did or "",
        "platform": "douyin",
        "genre": "都市逆袭",
        "views": 1000,
        "completionRate": 0.35,
        "revenueCents": 5000,
        "costCents": 2000,
        "windowDays": 1,
        "confidence": "MEDIUM",
        "notes": "__SWEEP__观察",
    }, desc="记录观察", skip=None if did else "需先建剧目")
    if isinstance(made, dict):
        oid = (made.get("observation") or {}).get("id") or oid
    # 后端**没有** GET /market/own/{id}（只有 list / POST / roi / DELETE）。
    # 前端的 ownDetail 是"幽灵接口"（声明了但全线无人调用），已从 market.js 删除。
    # 这里顺势把契约钉死：方法不支持必须是 405，**不能是 500** ——
    # 500 会把"用错方法"伪装成服务端故障，排查时白跑一趟日志。
    expect_code(cli, "GET", "/market/own/%s" % (oid or "none"), 405, "Method Not Allowed")

    # ---------------------------------------------------------------- 分析
    head("⑨ 数据分析 /api/analytics")
    check(cli, "GET", "/analytics/global")
    if did:
        check(cli, "GET", "/analytics/projects/%s/overview" % did)
        check(cli, "GET", "/analytics/projects/%s/trend?days=7" % did)
        check(cli, "GET", "/analytics/projects/%s/dropoff" % did)
        check(cli, "GET", "/analytics/projects/%s/platforms" % did)

    # ---------------------------------------------------------------- 团队
    head("⑩ 团队 /api/teams")
    tm = check(cli, "GET", "/teams/mine")
    tid = (tm or {}).get("id") if isinstance(tm, dict) else None
    check(cli, "GET", "/teams/%s/members" % (tid or "none"), skip=None if tid else "当前账号无团队")
    # TeamController 只有 POST / GET / join，**没有删除接口** ⇒ 建团队必须幂等：
    # 直接 POST 同名会 400「团队名称已存在」，第二次跑就必挂。已存在则跳过（复用）。
    all_teams = check(cli, "GET", "/teams")
    team_exists = isinstance(all_teams, list) and any(
        isinstance(t, dict) and t.get("name") == "__SWEEP__团队" for t in all_teams)
    check(cli, "POST", "/teams", {"name": "__SWEEP__团队"},
          skip="已存在同名团队（无删除接口，幂等复用）" if team_exists else None)

    # ---------------------------------------------------------------- 通知
    head("⑪ 通知 /api/notifications")
    nts = check(cli, "GET", "/notifications")
    check(cli, "GET", "/notifications/unread-count")
    check(cli, "POST", "/notifications/read-all", {})
    check(cli, "DELETE", "/notifications")

    # ---------------------------------------------------------------- 管理后台
    head("⑫ 管理后台 /api/admin + /api/plugins")
    check(cli, "GET", "/admin/overview")
    check(cli, "GET", "/admin/health", keys=("registry",))
    check(cli, "GET", "/admin/users")
    check(cli, "GET", "/admin/plans")
    check(cli, "GET", "/admin/rates")
    check(cli, "GET", "/admin/teams")
    check(cli, "POST", "/plugins/reload", {})

    # ---------------------------------------------------------------- 清理
    # 顺序要紧：观察记录挂在剧目上，先删剧目可能连带清掉观察（或让这条删除 404）
    if oid:
        head("⑬ 清理测试数据")
        check(cli, "DELETE", "/market/own/%s" % oid)
    if did:
        head("⑬ 清理测试数据")
        check(cli, "DELETE", "/dramas/%s" % did)

    # ---------------------------------------------------------------- 汇总
    print("\n" + "=" * 68)
    print("  全量接口扫荡结果：PASS=%d  FAIL=%d  SKIP=%d" % (p_pass, p_fail, p_skip))
    print("=" * 68)
    if skips:
        print("\n跳过（前置数据缺失，非缺陷）：")
        for s in skips:
            print("  - " + s)
    if failures:
        print("\n失败清单：")
        for f in failures:
            print("  " + f)
    print()
    return 1 if p_fail else 0


def p_pass_inc():
    global p_pass
    p_pass += 1


def assert_true(label, cond, detail_pass="", detail_fail=""):
    """自定义业务断言：check() 只查 HTTP 码与字段存在性，断言不了数值关系时用它。

    这类断言最容易写成「只有成功分支」的软断言（静默不报 = 看起来通过），
    所以这里强制要求同时给 pass / fail 两侧的说明。
    """
    global p_pass, p_fail
    if cond:
        p_pass += 1
        print("  ok    %-58s %s" % (label, detail_pass))
    else:
        p_fail += 1
        failures.append("%s  %s" % (label, detail_fail))
        print("  FAIL  %-58s %s" % (label, detail_fail))
    return bool(cond)


def expect_code(cli, method, path, want, desc=None):
    """断言**精确** HTTP 码。

    为什么需要它：check() 断言的是 2xx，用来验证"方法不支持应该是 405"时不适用
    （405 不是 2xx，会被判失败）。
    """
    global p_pass, p_fail
    label = "%s %s" % (method, path)
    code, text = cli.raw(method, path)
    if code == want:
        p_pass += 1
        print("  ok    %-58s %s" % (label, ("%s %s" % (want, desc or "")).strip()))
    else:
        p_fail += 1
        failures.append("%s -> 期望 %s，实际 %s  %s" % (label, want, code, text[:200]))
        print("  FAIL  %-58s HTTP %s（期望 %s）" % (label, code, want))


if __name__ == "__main__":
    sys.exit(main())
