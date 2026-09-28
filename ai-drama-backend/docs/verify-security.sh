#!/usr/bin/env bash
# =============================================================================
# docs/verify-security.sh —— 安全门禁（零成本，可证伪）
#
# 为什么单独一个脚本：**安全缺陷的特征是"接口全绿"**。越权和印钱都不会让别的门禁变红 ——
# 账本对账恒等式照样成立（走的是正规入账入口），链路照样跑到 COMPLETED。
# 所以必须有一组**专门盯着"不该发生的事有没有发生"**的断言。
#
# 守的判据：
#   §1 认证   无 token / 坏 token → 401（不许 200，也不许 500）
#   §2 垂直越权  非 ADMIN 调 ADMIN 专属口 → 403（端点从源码提取，不靠手抄）
#   §3 水平越权（剧目域）  列表与详情必须**同一口径**：读/写/删都 403，admin 自己仍 200
#   §3b 账目隔离  对一个用户的操作不得改动他人余额
#   §3c 水平越权（分发域）  排期单的列表 / 详情 / publish / cancel 全走剧目 owner 口径
#   §3d 团队域  成员名单 + 邀请码不给非成员（邀请码是加入凭证）
#   §4 金额参数  负数 / 0 / 超上限 → 400，且**余额一分不动**
#   §5 ★ 模拟支付闸门（**档位相关**）
#        demo 档：充值到账、订单 PAID、账本仍平
#        default 档：充值必须被**拒绝**且余额一分不动；订阅不得新增积分
#   §6 记账金额由服务端推导（客户端传 amountCents 不生效）
#   §7 订阅赠送受同一闸门约束
#   §8 结算 / 收入看板仅 ADMIN 可见（含负例：非 ADMIN 403）
#
# ★ 为什么 §3/§3c/§3d 要分域写：**同一个缺陷会在你没检查的域里原样复发**。
#   本轮实测 —— §3 修好剧目域之后，分发域（DistributionController 的类内 `require(id)`
#   只查存在不查归属、`list()` 不传 projectId 就 findAll）与团队域
#   （任意登录用户可读他人 `inviteCode`）都还敞着，而**没有任何一条门禁会变红**。
#   所以每新增一类"有归属的资源"，就必须补一节，否则等于给自己发了张"已修完"的假证。
#
# 用法：
#   EXPECT_PROFILE=demo    BASE=http://127.0.0.1:8080 bash docs/verify-security.sh
#   EXPECT_PROFILE=default BASE=http://127.0.0.1:8081 bash docs/verify-security.sh
#
# 前置：后端已启动。
#   demo 档：**会写 1 积分 + 建 1 条订阅**（作为闸门"正向放行"的证据），可接受；
#   默认档：所有"发钱"操作都必须被拒（余额一分不动）。
#           ⚠ 但**订阅行本身仍会建立**（这是正常的业务写，不是发钱）——
#             所以默认档不叫"全程只读"，准确说法是"**金额零变化**"。
#   §3d 在"库中尚无任何团队"时会**建一个**（首次运行；之后复用），
#       这是业务写、不是发钱，两档都可接受。
# =============================================================================
set -u
BASE="${BASE:-http://127.0.0.1:8080}"
PY="${PY:-python}"
EXPECT_PROFILE="${EXPECT_PROFILE:-demo}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

case "$EXPECT_PROFILE" in
  demo|default) ;;
  *) echo "EXPECT_PROFILE 只接受 demo / default，收到：$EXPECT_PROFILE" >&2; exit 2 ;;
esac

export BASE EXPECT_PROFILE WB_ROOT="$ROOT"
echo "安全门禁   BASE=$BASE   档位前提=$EXPECT_PROFILE"
echo

"$PY" - <<'PY'
# -*- coding: utf-8 -*-
import io, json, os, re, sys, glob
import urllib.request, urllib.error

BASE = os.environ["BASE"]
ROOT = os.environ["WB_ROOT"]
PROFILE = os.environ.get("EXPECT_PROFILE", "demo")

_op = urllib.request.build_opener(urllib.request.ProxyHandler({}))
PASS = FAIL = SKIP = 0


def hdr(t):
    print("\033[1m%s\033[0m" % t)


def res(name, cond, detail=""):
    global PASS, FAIL
    tag = "\033[32mPASS\033[0m" if cond else "\033[31mFAIL\033[0m"
    print("  %s %s%s" % (tag, name, ("  " + detail) if detail else ""))
    if cond:
        PASS += 1
    else:
        FAIL += 1


def skip(name):
    global SKIP
    SKIP += 1
    print("  \033[33mSKIP\033[0m %s" % name)


def req(method, path, token=None, body=None):
    h = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with _op.open(r, timeout=30) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except Exception as e:
        return -1, str(e).encode()


def jget(raw):
    try:
        return json.loads(raw)
    except Exception:
        return {}


def login(u, p):
    st, raw = req("POST", "/api/auth/login", body={"username": u, "password": p})
    if st != 200:
        print("登录失败 %s（%s）" % (u, st))
        sys.exit(2)
    return jget(raw).get("token")


def balance(tok):
    st, raw = req("GET", "/api/credits", tok)
    return jget(raw).get("balance") if st == 200 else None


ADMIN = login("admin", "admin123")
EDITOR = login("editor", "editor123")
REVIEWER = login("reviewer", "reviewer123")

# ------------------------------------------------------------------ §1 认证
hdr("1. 认证：无 token / 坏 token 必须 401")
for p in ("/api/credits", "/api/dramas", "/api/admin/health", "/api/market/radar",
          "/api/revenue", "/api/distributions"):
    st, _ = req("GET", p)
    res("anon  %-24s -> %s" % (p, st), st == 401)
st, _ = req("GET", "/api/credits", "not-a-real-token")
res("坏 token  /api/credits -> %s" % st, st == 401)

# ------------------------------------------------------------------ §2 垂直越权
hdr("2. 垂直越权：非 ADMIN 调 ADMIN 专属口必须 403（端点从源码提取）")
admin_eps = []
src = io.open(os.path.join(ROOT, "drama-server/src/main/java/com/drama/server/web/AdminController.java"),
              encoding="utf-8").read()
for m in re.finditer(r'@GetMapping\(\s*"([^"]+)"', src):
    admin_eps.append("/api/admin" + m.group(1))
# 另外两个域内 ADMIN-only 的 GET
admin_eps += ["/api/revenue", "/api/revenue/rates", "/api/earnings"]
# §2b：注释写着"管理员看板"、实现却漏了角色门的端点（本轮新修）
admin_eps += ["/api/analytics/global"]
admin_eps = sorted(set(p for p in admin_eps if "{" not in p))
# 先确证这些端点对 admin 自己不是 403/404（否则"403"可能只是路径写错）
usable = []
for p in admin_eps:
    st, _ = req("GET", p, ADMIN)
    if st in (200, 400):
        usable.append(p)
    else:
        print("        跳过 %s（admin 自己拿到 %s，疑似路径不对）" % (p, st))
res("提取到 %d 个 ADMIN 专属 GET 且 admin 可访问" % len(usable), len(usable) >= 6)
for p in usable:
    bad = []
    for role, tok in (("editor", EDITOR), ("reviewer", REVIEWER)):
        st, _ = req("GET", p, tok)
        if st != 403:
            bad.append("%s=%s" % (role, st))
    res("%-30s editor/reviewer 均 403" % p, not bad, "" if not bad else ("实际：" + ",".join(bad)))

# ------------------------------------------------------------------ §3 水平越权
hdr("3. 水平越权：列表与详情必须**同一口径**")
# ★ 核心：**列表过滤了、详情没过滤 = 没过滤**。
#   曾经的缺陷：/api/dramas 非 admin 只看自己的（0 条），但 /api/dramas/{id} 对任何登录用户
#   都 200 返回完整内容，连带子资源，以及 start/delete 这类**会花掉 owner 积分**的写操作。
# ★ 判据：拿 admin 的项目 id，用 reviewer 去访问 —— 读与写都必须 403；admin 自己仍须 200
#   （后者防"把功能关死"冒充"修好越权"）。
st, raw = req("GET", "/api/dramas", ADMIN)
D_ADM = jget(raw)
adm_items = D_ADM if isinstance(D_ADM, list) else (D_ADM.get("items") or [])
st, raw = req("GET", "/api/dramas", REVIEWER)
D_R = jget(raw)
r_items = D_R if isinstance(D_R, list) else (D_R.get("items") or [])
res("列表口径：reviewer 看不到 admin 的项目（%d 条 vs %d 条）" % (len(r_items), len(adm_items)),
    len(adm_items) > 0 and len(r_items) == 0)

if adm_items:
    pid = adm_items[0].get("id")
    for path in ("/api/dramas/%s" % pid, "/api/dramas/%s/episodes" % pid,
                 "/api/dramas/%s/assets" % pid, "/api/dramas/%s/logs" % pid,
                 "/api/dramas/%s/progress" % pid, "/api/dramas/%s/queue" % pid):
        st, _ = req("GET", path, REVIEWER)
        res("%-44s reviewer->%s（须 403）" % (path.replace(pid, "{adminId}"), st), st == 403)
    st, _ = req("POST", "/api/dramas/%s/start" % pid, REVIEWER, {})
    res("%-44s reviewer->%s（须 403）" % ("POST start（会花 owner 积分）", st), st == 403)
    st, _ = req("DELETE", "/api/dramas/%s" % pid, REVIEWER)
    res("%-44s reviewer->%s（须 403）" % ("DELETE 项目（不可逆）", st), st == 403)
    st, _ = req("GET", "/api/dramas/%s" % pid, ADMIN)
    res("%-44s admin->%s（须 200）" % ("同一项目，admin 自己仍可读", st), st == 200)
else:
    skip("admin 没有项目，无从构造越权用例")

hdr("3b. 账目隔离：对一个用户的操作不得改动他人余额")
snap = lambda: {r: balance(t) for r, t in (("admin", ADMIN), ("editor", EDITOR), ("reviewer", REVIEWER))}
b1 = snap()
if PROFILE == "demo":
    req("POST", "/api/credits/topup", REVIEWER, {"credits": 1})
    b2 = snap()
    res("reviewer 充值只影响自己",
        b2["reviewer"] == b1["reviewer"] + 1 and b2["admin"] == b1["admin"]
        and b2["editor"] == b1["editor"],
        "reviewer %s->%s / admin %s / editor %s" % (b1["reviewer"], b2["reviewer"],
                                                    b2["admin"], b2["editor"]))
else:
    skip("默认档不写数据 ⇒ 该断言只在 demo 档执行")

# ------------------------------------------------------------------ §3c 分发域
hdr("3c. 分发域归属：排期单列表/详情/写操作与剧目同一口径")
# ★ 曾经的漏洞（本轮修复）：DistributionController 里有一个**类内私有 require(id)**，
#   只 findById、不查归属；而 list() 不传 projectId 时直接 findAll()。
#   于是同一份数据：/api/dramas/{id}/distributions 收口了，其余入口全开着——
#   "同一个资源、多个入口、只收口了一个"的老毛病，这次复发在我自己的修复里。
st, raw = req("GET", "/api/distributions", ADMIN)
d = jget(raw)
recs_all = d if isinstance(d, list) else (d.get("items") or [])
st, raw = req("GET", "/api/distributions", REVIEWER)
d = jget(raw)
recs_rev = d if isinstance(d, list) else (d.get("items") or [])
# ★ 断言口径：**"没有数据"不是"没有泄漏"**，两者必须分开。
#   默认档排期单表本来就是空的 —— 若把 len(recs_all) > 0 一起塞进断言，
#   就会把"无数据"误报成"越权"（本脚本第二版就栽在这：default 档 §3c 假红）。
#   误报与没牙一样有害：它让人开始忽略红色。
if recs_all:
    res("列表口径：reviewer 看不到 admin 的排期单（%d 条 vs %d 条）" % (len(recs_rev), len(recs_all)),
        len(recs_rev) == 0)
else:
    skip("库中没有排期单（默认档常见）⇒ 无法区分'无数据'与'无泄漏'，不做断言")
if recs_all:
    rid = recs_all[0].get("id")
    rpid = recs_all[0].get("projectId")
    st, _ = req("GET", "/api/distributions/%s" % rid, REVIEWER)
    res("详情 reviewer->%s（须 403）" % st, st == 403)
    st, _ = req("POST", "/api/distributions/%s/cancel" % rid, EDITOR, {})
    res("EDITOR 取消他人排期 ->%s（须 403）" % st, st == 403)
    st, _ = req("POST", "/api/distributions/%s/publish" % rid, EDITOR, {})
    res("EDITOR 发布他人排期 ->%s（须 403）" % st, st == 403)
    st, _ = req("GET", "/api/distributions?projectId=%s" % rpid, REVIEWER)
    res("按他人 projectId 过滤 ->%s（须 403，不许静默返回空数组）" % st, st == 403)
    st, _ = req("GET", "/api/distributions/%s" % rid, ADMIN)
    res("同一条排期单 admin 自己仍可读 ->%s（须 200）" % st, st == 200)
    # stats 必须与 list 同口径，并**回显 scope**——否则"列表过滤了、计数没过滤"= 没过滤
    st, raw = req("GET", "/api/distributions/stats", ADMIN)
    s_adm = jget(raw)
    st, raw = req("GET", "/api/distributions/stats", REVIEWER)
    s_rev = jget(raw)
    res("stats 回显 scope：admin=ALL reviewer=MINE",
        s_adm.get("scope") == "ALL" and s_rev.get("scope") == "MINE",
        "admin=%s reviewer=%s" % (s_adm.get("scope"), s_rev.get("scope")))
    res("stats 非管理员计数不超全站（%s <= %s）" % (s_rev.get("total"), s_adm.get("total")),
        isinstance(s_rev.get("total"), int) and isinstance(s_adm.get("total"), int)
        and s_rev["total"] <= s_adm["total"])
else:
    skip("库中没有排期单，无从构造越权用例")


# ------------------------------------------------------------------ §3d 团队域
def admin_team():
    """admin 所属团队；没有就建一个（首次运行会建，之后复用）。"""
    st, raw = req("GET", "/api/teams/mine", ADMIN)
    t = jget(raw)
    if isinstance(t, dict) and t.get("id"):
        return t
    req("POST", "/api/teams", ADMIN, {"name": "安全门禁团队"})
    st, raw = req("GET", "/api/teams/mine", ADMIN)
    t = jget(raw)
    return t if isinstance(t, dict) and t.get("id") else None


hdr("3d. 团队域：成员名单与邀请码不给非成员")
# ★ 曾经的漏洞：members(id) 只做 CurrentUser.require()，而返回体里含 inviteCode
#   （加入团队的凭证，本类注释自己写着"靠人口头/截图传递"）与每个成员的 credits。
#   ⇒ 任意登录用户拿到团队 id 就能读出邀请码，密钥也就不再是密钥。
team = admin_team()
if team:
    tid = team["id"]
    code = team.get("inviteCode") or ""
    st, raw = req("GET", "/api/teams/%s/members" % tid, REVIEWER)
    res("reviewer 读他人团队成员 ->%s（须 403）" % st, st == 403)
    # 断言"响应里没有那个密钥"。故意不把邀请码本身打进日志——
    # 门禁的日志也是日志，把密钥写进去就白修了。
    res("403 的正文不含邀请码", bool(code) and code not in raw.decode("utf-8", "ignore"),
        "邀请码长度 %d" % len(code))
    st, _ = req("GET", "/api/teams/%s/members" % tid, EDITOR)
    res("editor（无团队）读他人团队 ->%s（须 403）" % st, st == 403)
    st, _ = req("GET", "/api/teams/%s/members" % tid, ADMIN)
    res("admin 读自己团队 ->%s（须 200）" % st, st == 200)
else:
    skip("无法取得 admin 所属团队，跳过团队域断言")

# ------------------------------------------------------------------ §4 金额参数
hdr("4. 金额参数：非法值必须被拒且余额不变")
base_bal = balance(EDITOR)
# demo 档：请求能走到参数校验 ⇒ 必须是 400
# 默认档：模拟支付闸门**先**拦（409），参数校验根本到不了 —— 所以这里只要求
#         "被拒（400/409）且余额一分不动"。断言口径必须跟着闸门顺序走，
#         否则会把"正确的拒绝"误报成失败（误报与没牙一样有害）。
want = {400} if PROFILE == "demo" else {400, 409}
for label, body in (("负数", {"credits": -100}), ("零", {"credits": 0}),
                    ("超上限", {"credits": 1000001})):
    st, _ = req("POST", "/api/credits/topup", EDITOR, body)
    after = balance(EDITOR)
    res("%-6s topup -> HTTP%s ∈ %s 且余额不变" % (label, st, sorted(want)),
        st in want and after == base_bal, "余额 %s -> %s" % (base_bal, after))

# ------------------------------------------------------------------ §5 模拟支付闸门
hdr("5. ★ 模拟支付闸门（档位相关：默认档必须拒绝）")
before = balance(REVIEWER)
st, raw = req("POST", "/api/credits/topup", REVIEWER, {"credits": 1})
after = balance(REVIEWER)
d = jget(raw)
if PROFILE == "demo":
    order = d.get("order") or {}
    res("demo 档：充值 1 积分到账", st == 200 and after == before + 1,
        "余额 %s -> %s" % (before, after))
    res("demo 档：订单状态为 PAID 且记了 externalTxnId",
        order.get("status") == "PAID" and bool(order.get("externalTxnId")))
    st_c, raw_c = req("GET", "/api/credits", REVIEWER)
    cc = jget(raw_c)
    res("demo 档：充值后账本对账仍平", cc.get("balanced") is True,
        "balance=%s expected=%s" % (cc.get("balance"), cc.get("expected")))
else:
    res("default 档：充值被**拒绝**（HTTP%s）" % st, st in (409, 403, 501, 400),
        json.dumps(d, ensure_ascii=False)[:90])
    res("default 档：被拒后余额一分不动", after == before, "余额 %s -> %s" % (before, after))

# ------------------------------------------------------------------ §6 客户端不能指定记账金额
hdr("6. 记账金额由服务端推导（客户端传 amountCents 无效）")
if PROFILE == "demo":
    st, raw = req("POST", "/api/credits/topup", EDITOR,
                  {"credits": 2, "amountCents": 1})
    order = jget(raw).get("order") or {}
    res("传 amountCents=1 时落库仍为 credits*100=200",
        order.get("amountCents") == 200, "实际 %s" % order.get("amountCents"))
else:
    skip("默认档不写数据 ⇒ 该断言只在 demo 档执行")

# ------------------------------------------------------------------ §7 订阅赠送受闸门约束
hdr("7. 订阅赠送积分同样受模拟支付闸门约束")
before = balance(ADMIN)
st, raw = req("POST", "/api/subscriptions", ADMIN, {"planCode": "pro"})
after = balance(ADMIN)
d = jget(raw)
if PROFILE == "demo":
    res("demo 档：订阅正常建立（HTTP%s）" % st, st == 200,
        "granted=%s balance %s -> %s" % (d.get("creditsGranted"), before, after))
else:
    res("default 档：订阅不得新增任何积分",
        st == 200 and after == before and d.get("creditsGranted") == 0,
        "HTTP%s granted=%s balance %s -> %s" % (st, d.get("creditsGranted"), before, after))
    if d.get("grantBlocked"):
        res("default 档：明确告知'未发放赠送'而不是静默",
            bool(d.get("grantNote")))
    else:
        # 重复订阅（此前已领过）时字段是 grantNote 而不是 grantBlocked，属正常。
        skip("本用户此前已订阅 ⇒ 走的是'不重复发放'分支，非闸门分支")

# ------------------------------------------------------------------ §8 结算与收入仅 ADMIN
hdr("8. 结算 / 收入看板仅 ADMIN")
st, _ = req("POST", "/api/earnings/settle", REVIEWER, {"providerId": "silflow"})
res("reviewer 触发结算 -> 403（实际 %s）" % st, st == 403)
st, _ = req("POST", "/api/earnings/settle", ADMIN, {})
res("admin 触发结算不被 403（实际 %s）" % st, st != 403)

print()
if FAIL == 0:
    print("\033[32mPASS=%d FAIL=%d SKIP=%d\033[0m" % (PASS, FAIL, SKIP))
else:
    print("\033[31mPASS=%d FAIL=%d SKIP=%d\033[0m" % (PASS, FAIL, SKIP))
sys.exit(1 if FAIL else 0)
PY

RC=$?
echo
if [ "$RC" -eq 2 ]; then
  echo "环境未就绪（登录失败 / 后端不可达）"; exit 2
fi
if [ "$RC" -eq 0 ]; then
  echo "安全门禁：全绿 ✓（档位前提=$EXPECT_PROFILE）"; exit 0
fi
echo "安全门禁：有 FAIL ✗"; exit 1
