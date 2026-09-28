# AI 短剧自动化生成后端

Java 21 + Spring Boot 3.3 + **PF4J 插件容器 + Cordis 响应式内核** + 事件驱动流水线。

## 架构

```
┌─────────────────── drama-server（宿主） ───────────────────┐
│  REST API ──► PipelineOrchestrator（虚拟线程，逐阶段推进）  │
│        SCRIPT → COMPLIANCE → CHARACTER → STORYBOARD        │
│             → IMAGE → VIDEO → TTS → BGM → SUBTITLE         │
│             → COMPOSE → QUALITY                            │
│        ：每个阶段前 ensureStageReady —— 缺依赖就在阶段边界熔断│
│                    │ 发布领域事件（DramaEvents）             │
│  监听器: 日志落库 / 状态回写 / 计费扣费 / 通知 / 预算告警    │
│                                                            │
│  ┌── Cordis 内核（com.drama.server.kernel）──────────────┐  │
│  │ CapabilityCatalog：19 个能力接口 + 11 阶段 + 4 定时任务│  │
│  │ DramaKernel：能力＝响应式 coeffect（provider 撤走→drain）│ │
│  └───────────────────────────────────────────────────────┘  │
│  PluginRegistry（PF4J JarPluginManager）                    │
│      └── ./plugins/*.jar 热插拔（11 个插件）                 │
└─────────────────────┬──────────────────────────────────────┘
                      │ 只依赖 drama-plugin-api SPI
   ┌──────────┬───────┴────────┬───────────────┬─────────────┐
 mock-script  mock-media   mock-distribution  real-model   volc-ark
 (剧本/角色/  (图/视频/TTS/ (分发/平台文案)     (硅基流动：   (火山方舟：
  分镜)        合成)                          真实生产)     文本/图/视频)
                                              + real-distribution-plugin（真实分发）
                                              + market-source-plugin（市场看盘数据源）
                                              + mock-analytics-plugin（模拟指标回传）
                                              + local-media-plugin（本地：BGM/字幕/技术质检）
                                              + agent-bridge-plugin（WorkBuddy 交接通道）
                                              + h3-local-plugin（本机 MiniMax H3 预演档，只可手动指定）
```

- **插件化**：所有 AI 能力（编剧、合规、角色、分镜、文生图、图生视频、TTS、配乐、字幕、合成）都是插件。
  server 只认 `drama-plugin-api` 中的能力接口，替换真实厂商时零改 server 代码。
  **SPI 共 19 个**：生产/分析类 + 4 个运营类（`DistributionPlatform`、`AnalyticsProvider`、`Translator`、`ContentMetaGenerator`）
  + `MarketDataProvider`（市场看盘数据源，SPI 化以便接第三方）
  + `TextOptimizer`（文本优化，供人工干预面板逐段润色 —— 见「人工干预」一节）。
- **事件驱动**：阶段完成/失败、媒体产出、整剧终态、分发成功全部以 Spring 事件广播；
  日志、状态回写、站内通知（UP-05）、预算告警（VG-08）、指标回传（DA）都是独立监听器，换 Kafka/RocketMQ 或加实时推送不影响业务。
- **计费域刻意不进插件体系**（`com.drama.server.billing` + 7 张 `billing_*` 表）：它是平台自身的商业模式，
  不该能被"摘掉一个插件"就给摘没了。

## 模型层：三家平台 + 一个本地预演档 · 价格目录 · 智能选型

已实际接入三家**平台**（口径完全不同，见 `/api/models/catalog` 的 `priceNotes`）：

| 平台 | providerId | 计价口径 | 可直连 |
|---|---|---|---|
| 硅基流动 | `silflow` | 元/百万 token、元/张、元/**段**（视频，实测 `Wan2.2-I2V-A14B` = 2 元/段）、元/千字符（TTS） | ✅ HTTP 直连 |
| 火山方舟 | `volc-ark` | 元/百万 token（按输入长度分档）、元/张、视频按分辨率+时长折算 | ✅ HTTP 直连（TTS 需另配 key，故未实现） |
| WorkBuddy | `workbuddy` | **积分倍率**（x0.00 ~ x1.62），官方不公开倍率换多少钱 | ⚠️ 无第三方端点 ⇒ 走本项目自己的 **Agent 交接通道** |

另有一个**不算平台**的本地档（自部署权重，无 API 计费）：

| 本地档 | providerId | 代价 | 定位 |
|---|---|---|---|
| 本机 MiniMax H3 | `h3-local` | **墙钟时间**（单段 15 秒中位 **37.6 分钟**），输出仅 640×360 | **只可手动指定**：付费前预演/抽检，不作正式出片 |

**WorkBuddy 是唯一一个"不能直连、但确实接进来了"的平台。**
它的模型调用走客户端 SDK + 同源校验、官方也禁止自建 BFF 转调，所以 `agent-bridge` 插件
把"要模型做的事"落成 `inbox/<callId>.req.json`，阻塞等 `outbox/<callId>.res.json` 由智能体产出回写。
能拿到 6 个能力（剧本/合规/角色/分镜/首帧图/质检）+ 文本优化，共 **7 项路由**；
WorkBuddy 目录里**没有任何视频 / TTS / 音乐模型** —— 剩下几道的补法是：视频/TTS/合成**交给硅基流动**
（已实测跑通），而 **BGM / 字幕 / 技术质检根本不该用模型**，由本地 `local-media` 插件承担
（真 mp3 / 真 SRT / ffmpeg 实测质检，不需要任何 key）。详见下文「[硅基流动到底能补哪些工序](#硅基流动到底能补哪些工序实测结论)」。
盘点与最简测试方案见 [`docs/WorkBuddy交接通道.md`](docs/WorkBuddy交接通道.md)。

> 因此 `directCallable` 的含义是「**这个 provider 真的能被调到**」，不是「有没有 URL」——
> 通道实现了哪个能力，哪个能力才算可调用。把不可调用的东西排进方案是骗人。

**为什么需要"折算"**：三家的单位根本不可比（`元/个` vs `元/百万 token` vs `倍率`）。
`ModelPriceCatalog`（三家平台 + 一组本地能力 · 38 条 · 缺失 `sourceUrl` 0 条）把每条价格折算成一个标量
`estCostYuanPerCall`（一次调用约多少钱，按本项目典型用量），
**只有它参与成本排序**；官方原样单价保留在 `priceYuan` 字段做溯源，且**每条都带 `sourceUrl`**（不接受"凭记忆写数字"）。
WorkBuddy 的 `estCostYuanPerCall` 除 **x0.00 免费档记为 `0.0`**（0 倍率换算就是 0 元，不是猜的）外**一律留空**——
折算一个猜出来的数字比不折算更糟。

**成本排序算法**（`ModelPrice.costRankKey()`）：

```
已知折算成本 → 按它升序（免费档就是 0.0）
成本未知     → 1e9 沉底（无法证明它比别家便宜，就不该挤掉一个算得清账的选项）
同价         → 比 estLatencySec
```

> ⚠ **这里曾经有一个 `免费 → -1（无条件置顶）` 的特权档，已删除。** 它有两个后果：
> ① "免费"被同时当成"不花钱"和"应该被自动选中"，而后者是**资格问题**（能不能直连、时延是否可接受），
> 不该由成本字段决定；② 它与本方法自己的"成本未知要沉底"**直接矛盾**——
> 一条 `free=true` 但 `estCostYuanPerCall=null` 的条目（积分倍率口径不折算）会靠 -1 置顶，
> 等于**"成本未知"用了一个布尔就换到"成本最低"的位置**。
> 现在成本排序只认 `estCostYuanPerCall` 一个口径，且不变量是「标了 `free` 就必须把成本记为 `0.0`」。
> 单测 `ModelSelectorTest` 与门禁 `docs/verify-model-selector.sh` 守住它。

**均衡策略的时延项**（`ModelPrice.latencyScore()`）：`log1p(秒) / log1p(3600)`，**严格单调、不设上限**。

```
10 分钟 → 0.781      42 分钟 → 0.958      8 小时 → 1.254     1 小时 = 1.0（刻度，不是上限）
```

> ⚠ **这里曾经是 `Math.min(秒, 600) / 600`**：600 秒小于所有视频类条目的时延，
> 于是 **10 分钟、42 分钟、8 小时拿到完全相同的 1.0**——均衡策略对"免费但极慢"的候选彻底无感，
> 时间量级被抹平。改成对数评分后机制才"看得见量级"。

**时延闸门**（回答"只在 N 秒内选会得到什么"）：
`plan`/`apply`/`select` 都支持 `maxLatencySec=N`；`>0` 时预估时延超限的候选项**不进自动候选**，
但会**如实列进 `excludedByLatency` 并说明"仍可手动指定"**（登记在目录 / 可手动选 / 可自动选是三件事）。
默认闸门由 `drama.model.auto-max-latency-sec` 决定，**默认 0 = 不设闸门**——
现有最慢条目是硅基流动图生视频（1800 秒 = 30 分钟），它是正式产线的正常成员，
一刀切的默认闸门会把它也挡掉，那不是修缺陷而是制造新缺陷。

**"只可手动指定"（`manualOnly`）—— 和闸门是**两件不同的事**，必须分开：**

| | 回答的问题 | 怎么才能让它被自动选中 |
|---|---|---|
| 时延闸门 `maxLatencySec` | **资格**：慢得能不能接受 | 放宽闸门就行 |
| `manualOnly` | **意志**：允不允许算法替用户决定 | **调多大都没用，只能手动指定** |

所以 `/select` 与 `/plan` 把它们**分两个列表**报（`excludedByLatency` / `manualOnly`），
且当某能力**只剩** manualOnly 条目时，理由明说 **「该能力只有只可手动指定的条目」**，
而不是含糊的"没有可用候选"——后者会让人以为"没配好"，实际是"能调、但不让算法替你决定"。

判定上三件事分开（都收口在 `ModelPriceCatalog`）：

```
selectableFor()      可调用：directCallable && sourceUrl 非空          ← "调得动吗"
autoSelectableFor()  = selectable() && !manualOnly                     ← "允许自动选吗"
isManualOnly(cap)    ★ 不看 selectable()，只问"有没有被标 manualOnly"  ← 基线选路用
```

> ★ `isManualOnly` **故意不看 `selectable()`**：一个 provider 不会因为"价格出处缺失"就获得自动路由资格，
> 两件事不能耦合。

> ★★ **`DramaKernel.refreshBaseline` 也必须跳过 `manualOnly`**（第 2/3/5 档优先级）。
> 否则会出现这种静默事故：把 `h3-local` 写进 `--drama.model.available-providers` 后，
> 它成了白名单里唯一的非 mock ⇒ **直接变成 VIDEO 工序的默认路由**；接口全绿、`/coverage` 一声不吭，
> **下一次谁跑演示链路就真的提交一个 38 分钟的本机生成任务**。
> 白名单表达的是"这些平台可以参与"，不是"用这一个" —— 后者必须走 `--drama.model.provider=X`（第 1 档，显式意图）。
> 反打取证：临时去掉该过滤 → `active=h3-local`；恢复 → `active=mock-media`（门禁 §4 钉住）。

**四种策略**：`COST_FIRST 成本优先` / `TIME_FIRST 时间优先` / `QUALITY_FIRST 质量优先` / `BALANCED 均衡`。

```
GET  /api/models/strategies   策略清单
GET  /api/models/catalog      全量价格目录（按能力分组，含 cheapest / fastest）
GET  /api/models/plan?strategy=COST_FIRST&maxLatencySec=600   生成方案（不落地，先看再决定）
GET  /api/models/current      当前生效的选型与路由（含每个能力的候选 provider 与 override 标记）
GET  /api/models/coverage     ★ 仍在用 mock 的能力清单 —— "为什么还有 mock 数据"的唯一权威答案
GET  /api/models/select?capability=&strategy=  ★ 单能力选型详情：含每个候选的评分明细（costRankKey / latencyScore / balancedKey / qualityRankKey / won）
POST /api/models/apply?strategy=…&maxLatencySec=…   （ADMIN）逐能力改内核路由，立即生效
POST /api/models/reset              （ADMIN）取消选型，路由退回**启动态**
POST /api/models/probe?providerId=&capability=  （ADMIN）★ 单能力连通性自检
POST   /api/models/override?capability=&providerId= （ADMIN）★ 手动指定**单个**能力走哪个 provider
DELETE /api/models/override?capability=             （ADMIN）撤销该项覆盖，退回启动态基线
```

> `apply` 的返回里除了 `applied`，还有 **`skipped`**（选中了但本进程没注册该 provider ⇒ **未改动**）
> 与 **`noCandidate`**（没选出候选，如被闸门全挡下），每一项都带人话原因。
> 这两类以前是静默的——后果就是"方案上写着 A、实际跑的还是 B"，而接口全绿。

**管理后台 → 「模型配置」页签**是上面这套接口的操作界面：19 个能力逐行列出候选 provider
（下拉切换）、当前生效者（mock 标红）、以及每题一次的「测试」按钮。`apply` 与 `override`
的分工是——前者回答"按成本/延迟偏好，你能给我挑一套吗"，后者回答"我知道我要哪个，就改这一个"：
调试验收时不想因为改一项把其余能力一起换掉。

> ⚠ **这里的改动不落盘**：只作用于当前进程的内存路由，重启后端回到
> `--drama.model.provider` 推导的启动态。要长期生效就改启动参数。

关于 `probe` 的**证据强度**（`evidence` 字段），返回值如实分级，弱结论不冒充强结论：

| evidence | 含义 |
|---|---|
| `provider-probe` | provider 实现了 `Probeable`，真自检过（外部平台验 key+端点；本地能力查 ffmpeg 与滤镜） |
| `mock` | mock 的"可用"是定义，不是事实 —— 结论里明说"产物仍是模拟数据" |
| `registration-only` | provider 未实现自检，仅确认已注册可解析（带 `weak=true`） |
| `none` | 压根没探成（能力/provider 不存在） |

自检的硬约束是**不花钱**：图生视频 2 元/段，绝不能在自检里跑。
silflow 的做法是用限免文本模型发一次 `max_tokens=1` 的请求（成本≈0，几秒内返回），
同时证明"端点可达 + key 被接受 + 能起推理"三件事；本地能力只查 ffmpeg 与滤镜。

两个刻意的设计：

1. **选型只考虑"真的可用"的平台**（白名单 `drama.model.available-providers`，默认只有启动 provider）。
   插件只要放进 `plugins/` 就会注册，但没配 key 的平台一调用就 401 —— 让算法把它选出来比"没得选"更糟。
2. **`reset` 不是"清空路由"**。清空会让剧本/图片/视频退回"按 order 兜底"，也就是**静默回落 mock**：
   用户点了"重置"，产线从真模型变成假数据，而接口全绿、毫无报错。正确语义是回到"启动时
   `drama.model.provider` 推导出来的路由"。

## WorkBuddy 交接通道：没有可直连端点的模型怎么接进来

**问题**：WorkBuddy 的模型能力在一个只能由客户端 SDK 调用、且做同源 Origin 校验的通道后面。
后端服务打不进去，官方也明确禁止自建 BFF 反向代理转调。—— 但它的模型目录是真的（52 条，含免费档 `hy3`），
不用就白白浪费。

**解法**：把"调用"降级成"交办"。`agent-bridge-plugin` 实现 7 个 provider（`providerId=workbuddy`），
每个 provider 在 `generate()` 里做同样一件事：

```
组装 system + user + 结构化 input  →  inbox/<callId>.req.json
                                    ↓  阻塞轮询 outbox（默认 700ms）
校验响应 JSON / 校验产出文件真实存在  ←  outbox/<callId>.res.json
                                    ↓
归档到 archive/<callId>/（请求与产出成对留痕，事后可复盘"模型收到什么、回了什么"）
```

拿到产出后**按普通插件产出返回**，所以下游插件、处理器、质检、计费**一行都不用改**——
和人工干预是同一个思路：**新增的输入形态沿用既有契约的形态**，而不是新造一条旁路。

### 三条不肯让步的设计

| 决定 | 理由 |
|---|---|
| **等不到产出就显式 FAILED**（默认 900s 超时） | 静默回落 mock 是本项目最贵的一类事故：用户看着 WorkBuddy 的产出位、实际拿到假数据，而接口全绿、日志无异常 |
| **`assetsOf` 校验文件真实存在** | "写了个路径"不等于"文件在那儿"。假 mp4 是 180B、假 mp3 是 111B —— 体积是唯一稳定的照妖镜 |
| **缺口如实披露，不硬凑** | WorkBuddy 没有视频/TTS/音乐模型，那 5 道工序就留在 mock，由 `/api/models/coverage` 报出来。**绝不静默顶到没配 key 的 provider**（一调用就 401，比"还在用 mock"更糟） |

### 插件侧的契约校验（不信任产出）

每个 provider 的 `validate()` 只做**能被证伪**的硬校验，例如：

- `ScriptGenerator`：集数 / 场数必须**精确匹配**请求
- `ComplianceChecker`：`passed` 字段必须存在 —— **"没写结论" ≠ "检查通过"**
- `CharacterDesigner`：必须覆盖剧本里**全部**出场角色，且每个角色至少 1 条 `referenceImagePrompts`
- `StoryboardGenerator`：`episodes` 长度 == 集数，每个镜头 `imagePrompt`/`motionPrompt` 非空
- `QualityInspector`：`verdicts` 数量必须**等于镜头数**（少判几个镜头不算通过）
- `ImageGenerator`：`assets.size()` 必须等于镜头数

不合格直接抛异常让工序失败。**宁可失败也不要一份"看起来像模像样"的坏产物往下游流。**

### 怎么用

```bash
bash docs/start-workbuddy.sh                                    # 起服务（demo schema + provider=workbuddy）
node docs/agent-bridge.mjs pending                              # 看挂起了什么
node docs/agent-bridge.mjs show <callId>                        # 完整提示词
node docs/agent-bridge.mjs payload <callId> 产出.json --summary "…"   # 回写（内置契约体检）
node docs/agent-bridge-autofill.mjs --fixtures docs/handoff-payloads  # 夹具驱动，回归用
bash docs/verify-workbuddy-bridge.sh                            # 33 项门禁
```

交接目录 `drama-server/work/agent-bridge/{inbox,outbox,archive}` 放在 `data` / `data-demo` 的
**共同兄弟目录**下，路径不随 profile 漂移。

## 用户与权限 / 数据分析 / 多平台分发 / 市场看盘 / 收入计费

| 模块 | 能力 | 关键接口 |
|---|---|---|
| UP | 注册/登录（JWT+PBKDF2）、四角色 RBAC、团队邀请码、个人工作台、站内通知、使用统计账单、算力预算告警 | `/api/auth/*`、`/api/teams/*`、`/api/workspace`、`/api/notifications/*` |
| DA | 播放/互动/付费指标快照、平台拆分、剧集排行、7 日趋势、逐场流失点、规则引擎优化建议、CSV 导出 | `/api/analytics/overview`、`/api/analytics/dramas/{id}/dropoff`、`/api/analytics/export`、`POST /api/analytics/sync` |
| MD | 一键多语种（文案+整轨 SRT）、平台适配输出、平台文案生成、定时发布、矩阵账号、分发日志与状态机 | `/api/distributions/*`、`/api/accounts` |
| MK | 市场看盘（拉取各平台畅销榜 → 题材/发行时间/获利窗口分析）+ **正反馈层**（自有发行每日观察 → 自我资产画像） | `/api/market/*`、`/api/market/own/*` |
| BL | **三层收入**：订阅套餐 / 积分充值 / 插件生态分成；欠费在阶段边界停机 | `/api/plans`、`/api/credits/topup`、`/api/revenue`、`/api/earnings/settle` |

> **数据来源必须可辨认**。指标快照带 `source`（`MANUAL` / `DEMO_SEED`）与 provider 名单，
> 接口透出 `providers` / `isMock` / `demoSamples`；自有观察打「演示」标签。
> 演算出来的数字与量出来的数字混在一起算 ROI，等于把"编的"当"量到的"用 —— 见 §2.13。

- 演示账号（首次启动自动创建）：`admin/admin123`（管理员）、`editor/editor123`（编辑）、`reviewer/reviewer123`（审核员）。
- **套餐赠送积分「每用户 × 每套餐」只发一次**：`POST /api/subscriptions` 的赠送是幂等的
  （判据 = 账本里有没有该套餐的 `PLAN_GRANT` 流水），取消订阅、来回切换套餐都不会重复到账；
  「已是当前套餐」的重复提交直接 no-op，不改订阅行。前端用 `GET /api/subscriptions/plan-grants`
  把已领过的套餐标出来。想再拿积分只能走充值。
- **订阅按 owner 只维护一行**：切换套餐是**就地改写**那一行（`planCode`/`startedAt`/`expiresAt`），
  **不是"旧行置 CANCELLED + 插新行"**——后者会让 `billing_subscription` 随切换次数线性增长
  （demo 里 admin 一个人曾堆到 19 行），「我的订阅」表格越点越长。
  切换痕迹记在同一行的 `previousPlanCode` / `switchCount` / `lastSwitchedAt` 上；
  `GET /api/subscriptions` 只返回**当前订阅**（最多 1 条），不再吐一堆陈年 CANCELLED 行。
  **积分幂等与订阅行的增减完全解耦**（判据在账本，不在订阅行）——这正是订阅行可以被安全复用/收敛的前提。
- **任何余额变动都必须落一条 `billing_credit_txn`**，包括注册赠送与管理后台建号——
  绕过账本会立刻让 `GET /api/credits` 报 `balanced=false`（对账恒等式的设计压力）。
- 分发插件 `mock-distribution-plugin` 提供抖音/快手/微信视频号/TikTok 四个 Mock 平台（约 8% 概率模拟限流失败以演示重试）。
- 真实产物优先看**体积**：真视频 ~2.9MB、真配音 ~40KB；mock 时期的占位文件是 180 字节（假 mp4）/ 111 字节（假 mp3）。

## 构建与运行

需要 JDK 21 + Maven 3.9+。**打包一律带 `clean`**（见复盘 §2.6）。

```bash
mvn clean package -DskipTests

# 插件 jar **由构建自动拷到 drama-server/plugins/**：
# 10 个插件 pom 各带一个 maven-resources-plugin:copy-resources（phase=package，
# outputDirectory 指到 drama-server/plugins，<overwrite>true</overwrite> 必须显式写——
# 默认 false 正是"改了插件代码完全没生效"那个坑）。
# 它只拷 ${finalName}.jar，所以 shading 产生的 original-*.jar 不会混进去。
# ⇒ 改插件代码后**必须重新 package**，否则宿主加载的仍是旧包。

cd drama-server && java -jar target/drama-server-1.0.0.jar --server.port=8080
```

> `drama.plugins-dir: ./plugins` 相对**运行目录**，且 PF4J 只扫**根层**
> ⇒ 必须在 `drama-server/` 下启动（仓库根目录启动会加载到 0 个插件）。

### 两套配置通道（最容易踩的坑）

| 通道 | 谁在读 | 写法 |
|---|---|---|
| Spring `@Value` | 宿主 | `--drama.model.provider=silflow` |
| `System.getProperty` / 环境变量 | 插件（PF4J 独立 classloader **拿不到** Spring Environment） | `-Ddrama.model.ffmpeg-path=…` 或 `export FFMPEG_PATH=…` |

**写错不报错，只会静默失效。** 典型后果：`--drama.model.ffmpeg-path=…` 被忽略 ⇒ ffmpeg 白装 ⇒
**跑到最后一道 COMPOSE 才炸**（此时图/视频/配音的钱已经花完了）。

### 切换到真实模型（硅基流动）

```powershell
ai-drama-backend\start-silflow.ps1 -Key sk-xxx     # 起后端(8080, provider=silflow) + 前端(5173)
```

一键脚本内置：`--drama.pipeline.lipsync-enabled=false`（必须关，否则 mock 口型会覆盖**真实视频**）、
`-Ddrama.model.ffmpeg-path`、`-Ddrama.model.silflow.video-timeout-min`（默认 30 分钟；`Wan2.2-I2V-A14B`
高峰期排队实测可 **>34 分钟**）。成功判据是日志出现：

```
[plugin] 模型层已切换真实 provider=silflow
[kernel] 插件 drama.real-model 装载完成，登记能力 [ScriptGenerator:silflow, …, VideoComposer:silflow]
```

真实模式下**磁盘产物必须复验**——接口 200 / 状态 COMPLETED 都可能掩盖"没有声音的成片"：

```bash
bash docs/verify-compose-fix.sh      # 零成本：retry fromStage=COMPOSE，ffmpeg 探时长/音轨
bash docs/verify-real-assets.sh      # ~2 积分：retry fromStage=TTS，验真实字幕时间轴/BGM/配音时长
bash docs/verify-regression-sweep.sh # 零成本：以 provider=mock 串跑 10 个回归套件
```

### 硅基流动到底能补哪些工序（实测结论）

WorkBuddy 交接通道本身**没有视频 / TTS / 音乐模型**，接上硅基流动后真实档的覆盖矩阵如下（2026-09-26 实测）：

| 工序 | 能力 SPI | 由谁承担 | 结论 |
|---|---|---|---|
| 文生图（首帧） | `ImageGenerator` | silflow `Kwai-Kolors/Kolors`（限免 **0 元/张**） | ✅ 真 PNG |
| 图生视频 | `VideoGenerator` | silflow `Wan-AI/Wan2.2-I2V-A14B`（**2 元/段**，按段计） | ✅ 真 mp4 |
| 配音合成 | `TtsEngine` | silflow `FunAudioLLM/CosyVoice2-0.5B`（≈0.0015 元/次） | ✅ 真 mp3 |
| 成片合成 | `VideoComposer` | silflow 路由 + 本地 ffmpeg（0 元） | ✅ 真成片（含音轨） |
| 剧本 / 合规 / 角色 / 分镜 / 文本优化 | 文本四件套 + `TextOptimizer` | silflow `Qwen/Qwen3-8B`（限免）等 | ✅ |
| **BGM 配乐** | `BgmProvider` | **本地 `local-media`**：ffmpeg 合成三和弦垫 | ✅ 真 mp3（**不该用模型**：silflow 98 个模型里音乐类为 **0**） |
| **字幕生成** | `SubtitleGenerator` | **本地 `local-media`**：按 ffmpeg 实测配音时长对轴 | ✅ 真 SRT（**是测量不是生成**，模型只会按字数猜） |
| **质量门禁** | `QualityInspector` | **本地 `local-media`** 技术质检 + silflow `Qwen3-VL-32B` 内容质检 | ✅ 逐镜实测（黑帧/静音/时长/音轨/分辨率）+ 看图判定 |

> 「接口全绿」≠「没有 mock」。`local-media` 产出的是**真产物**（真 SRT / 真 mp3 / 真探测结论），
> 所以它**不算 mock 覆盖**——providerId 刻意不叫 `mock-*`，内核按名字判定（`DramaKernel.isMock`）。
> 真实档下 `mockCount = 0`；WorkBuddy 档下仍为 `mock-media` 的是 WorkBuddy 无模型、且本档没配
> silflow key 的那几道（图生视频 / 配音 / 成片合成）+ 分发平台。
>
> ⚠️ **`plugins/` 是全量装载的**：插件在场 ≠ 本档位配了它的 key。所以「谁算可用」必须服从
> `--drama.model.available-providers`；否则 WorkBuddy 档会把缺口静默路由到 silflow（一调就 401）。
> 本地能力（providerId 以 `local` 开头）不依赖外部平台与密钥，因此不受白名单约束。

### 一键脚本（带成本闸门）

```bash
bash docs/start-silflow.sh                  # 起服务，默认 MAX_SHOTS=1（最多 1 段视频 ≈2 元）
MAX_SHOTS=0 bash docs/start-silflow.sh      # 0 = 不限制（按分镜镜头数计费，很贵）
bash docs/verify-silflow-real.sh            # 端到端门禁（会真跑一轮）
REUSE_PROJECT=<id> FROM_STAGE=COMPOSE bash docs/verify-silflow-real.sh   # ★ 零成本复检
```

图生视频**按段计费**，而分镜有几个镜头由 LLM 决定，所以必须设闸门；被截断时摘要会写明
「仅前 N 个镜头，共 M 个：受 `drama.model.silflow.max-shots` 限制」——**少做不会被伪装成做完**。
Key 从 `.silflow-key` 读入、经环境变量 `SILFLOW_API_KEY` 传给后端，**不进命令行**（不进进程列表）。

### 真实档接出来才暴露的 5 个必现缺陷

mock 档跑得再顺也照不出这些，因为它们只在「上游真有产物」时才触发：

| # | 缺陷 | 表现 | 根因 |
|---|---|---|---|
| 1 | 图片输入是假的 | `POST /video/submit` → `500 {"code":60011}` | 取图函数返回硬编码 `"upstream-image"` |
| 2 | 轮询方法写错 | 永远「未完成」直到超时 | 用 `GET /video/status?requestId=` ⇒ **路径级 404**（9 字节 `Not Found`）；实际是 `POST` + body `{"requestId":…}` |
| 3 | 不读运镜提示词 | 视频运动与分镜无关 | `motionPromptOf()` 返回常量 |
| 4 | `collectUris` 不递归 | COMPOSE 报「上游 VIDEO 阶段产出为空」而视频就在磁盘上 | payload 是嵌套 `{"count":1,"assets":[{"uri":…}]}`，只认顶层 `uri` ⇒ 加**递归 + 扫盘兜底** |
| 5 | **`apad` 无限流 + 无 `-t` 封顶** | COMPOSE 跑 10 分钟后 `exit=-1073741819` 崩溃，留下 133MB 垃圾 | 见下 |

第 5 条伪装得最像"卡死"，值得单独说。命令是：

```text
-filter_complex "[0:v]copy[v];[1:a]apad[a0];[a0]amix=inputs=1:duration=longest:dropout_transition=0[a]"
```

`apad`（不带参数）把音频**补成无限长**，`amix duration=longest` 于是也变成无限 —— ffmpeg 会一直编码下去：
实测 `frame=` 永远停在 81（视频早就编完了），`time=` 却一路涨到 **397 小时**，文件涨到 133MB 后
`Cannot allocate memory` 崩溃。**试图用 `-shortest` 收口无效**（实测照样跑到 117 分钟）——
ffmpeg 的 `-shortest` 在 `filter_complex` 多输出场景下，不会因为视频流先结束而终止无限滤镜链。

**正解是输出端硬封顶**：`apad`（保证音频不成为最短流把画面切短）+ `-t <视频总时长>`（保证收敛），
两者**必须成对出现**。修完实测 **0.7 秒**出片（此前 10 分钟崩溃）。

> 本机 ffmpeg 版本较老，`apad=whole_dur=` 这种更优雅的写法会报 `Option 'whole_dur' not found`，只能走 `-t`；
> 又因为没有 ffprobe，视频时长靠解析 `ffmpeg -i` 打在 stderr 上的 `Duration: HH:MM:SS.ss` 得到。

`drama-plugin-api` 的 `VideoComposer` 接口注释里原本写着「用 `apad` 补**无限长**音频」**同时**说
「`-shortest` 慎用」——这两条放一起就是上面那个死循环的配方，本次已一并修正。

## 人工干预：把任意一道工序的接口交给人

**为什么必须有这个能力**：只给一个题材就让机器一路跑到底，质量是不可控的 ——
剧本跑偏了没人拦、某个镜头的画面不满意只能整条重跑、配音情绪不对也只能忍。
机器擅长规模，人擅长判断，所以流水线的**每一道工序都开一个口子**。

核心设计只有一句话：**人工产物沿用 `StageOutcome` 的形态进入 `PipelineContext`，和插件产出走完全相同的下游路径。**
于是不需要新造一条"人工流水线"，下游插件、处理器、质检、计费**一行都不用改**，
人工插入也不会变成绕过质检或费用计算的旁路。

### 11 道工序分成两类，各有各的干预方式

| 类别 | 工序 | 干预方式 |
|---|---|---|
| **文本类（5）** | 剧本生成 / 合规检查 / 角色设定 / 分镜拆解 / 质量门禁 | 提交结构化 JSON（可整段替换，也可逐字段让 AI 改写） |
| **素材类（6）** | 文生图（首帧）/ 图生视频 / 配音合成 / BGM 配乐 / 字幕生成 / 成片合成 | 上传自己的文件，可按**集/场**精确替换 |

文本类要求提交合法 JSON —— 这份东西会直接喂给下游插件，
存进去一段坏 JSON 的后果是"流水线跑到一半才炸"，而且报错点离用户的操作十万八千里，所以在这里就拦住。

素材类上传做了三件超出"存个文件"的事，每一件都是为了让用户**立刻看得见**：

1. 落 `media_asset`（`providerId=manual`）⇒ 资产列表、下载、导出都认它；
2. 回写 `drama_scene` 对应字段 ⇒ 切到「分集分场」当场显示自己传的素材；
3. 写覆盖行 ⇒ 重跑时人工产物成为该工序的产出。

### 一次典型操作

```
选工序 →（文本）改 JSON /（素材）上传文件 → 保存 → 点「应用并从「下一道」续跑」
```

「应用并续跑」= `retry(fromStage = 下一道工序)`，也就是**跳过了刚被你替代的那一环**，
而不是重跑一遍再把你的内容盖掉。最后一道（成片合成）则直接标记完成，不会再往下发 `retry`。
`COMPLETED` 的项目也允许应用（改完可以不重跑全流程）。

### 不该被隐藏的事实，界面上都写着

- **mock 档不读上游**。mock 插件各自造数据，不消费 `request.upstreamJson()`。
  所以 mock 档下你在 SCRIPT 里写的东西会被记录、会传给下游、会进日志，但 mock 的合规/分镜**不会因此改变**。
  面板会用红字说清这一点，并告诉你「想让改动真正落到产物上，去模型中心把能力切到真实 provider」。
- **当前生效的是人工还是 AI**：`edit-context` 的 `currentSource` 回显 `MANUAL`/`AI`，
  回显优先给人工稿。这一点必须做对 —— 否则用户改过之后重新打开页面看到 AI 的旧稿，会以为自己的修改丢了。
- **文本优化只返回候选，不落库**。采纳与否由用户点「保存文本」决定。
  优化采用**逐段改写**而不是把整份 JSON 丢给 LLM —— 后者在 JSON 末尾多写一句话就会让结构非法。
- **每一次注入都写 `task_log`**（「本轮生产采用 N 道工序的人工产物：…」），事后可查这一轮为什么不一样。

### AI 文本优化（SPI `TextOptimizer`）

新增的第 19 个能力接口。三个 provider 按 `order()` 排序：`silflow(100)` → `volc-ark(110)` → `mock-script(900)`，
真实 provider 缺席时回落本地规则改写，并在 `notes` 里**明说"这是 mock 的离线规则实现，不是大模型润色"**。

## API 速览

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | /api/dramas | 创建剧集项目 `{title, theme, style, episodeCount, scenesPerEpisode}` |
| POST | /api/dramas/{id}/start | 启动全流程生产（异步） |
| POST | /api/dramas/{id}/retry?fromStage=VIDEO | 从失败阶段重试，已生成资产复用（`COMPOSE`/`TTS` 是低成本验收手段） |
| GET  | /api/dramas/{id} | 项目状态（scriptJson/charactersJson 含完整剧本） |
| GET  | /api/dramas/{id}/episodes | 分集 |
| GET  | /api/dramas/{id}/episodes/{eid}/scenes | 分场（含图/视频/音频 URI） |
| GET  | /api/dramas/{id}/assets | 全部媒体资产 |
| GET  | /api/dramas/{id}/logs | 流水线执行日志 |
| GET  | /api/dramas/{id}/progress | **实时进度**（排队位置/已等待），专用 `PROGRESS` 级别，不污染"完成"判定 |
| GET  | /api/plugins | 已加载插件与能力清单 |
| POST | /api/plugins/reload | 热重载插件（丢入新 jar 后调用，无需重启） |
| GET  | /api/dramas/{id}/export/film/{eid} | 下载单集成片（mp4） |
| GET  | /api/dramas/{id}/export/package | 整剧 ZIP 导出 |
| GET  | /api/dramas/{id}/assets/{aid}/download | 单个媒体资产下载 |

> 三个下载接口都要 JWT，所以不能直接 `<a href>`（会 401）。前端统一走
> `frontend/src/utils/download.js` 的 `downloadWithAuth`（带 token 取 blob、延迟释放 blob URL、
> 失败时展示后端的中文原因）。入口：详情页「下载成片」/「导出整包」/ 资产表逐条，
> 工作台项目表「下载成片」。产物 uri 过期时由后端 `relocate()` 自愈，见 §3.1。
| GET  | /api/dramas/{id}/overrides/contracts | 11 道工序的干预契约（能改什么、什么格式、为什么值得改） |
| GET  | /api/dramas/{id}/overrides | 已生效的人工覆盖清单 |
| GET  | /api/dramas/{id}/stages/{stage}/edit-context | 编辑上下文（当前生效产物 + `currentSource` + `currentPayloadValid` + 该工序已产出素材） |
| PUT  | /api/dramas/{id}/stages/{stage}/override | 提交文本覆盖（必须是合法 JSON） |
| POST | /api/dramas/{id}/stages/{stage}/override/upload | 上传素材覆盖（multipart，可选 `episodeNo`/`sceneNo`） |
| DELETE | /api/dramas/{id}/stages/{stage}/override | 撤销覆盖（不传集/场号则整道撤销） |
| POST | /api/dramas/{id}/stages/{stage}/apply | **应用人工产物并从下一道续跑**（末道则标记完成） |
| POST | /api/dramas/{id}/stages/{stage}/optimize | 文本优化（只返回候选，不落库） |
| GET/POST/PATCH/DELETE | /api/admin/users · /api/admin/teams · /api/admin/assets | 管理员 CRUD |

## 如何接入真实 AI 能力（写一个新插件）

1. 新建 Maven 模块，依赖 `drama-plugin-api`（provided）+ `pf4j`（provided）；
2. `src/main/resources/plugin.properties` 写入 `plugin.id / plugin.class / plugin.version`；
3. 实现你要替换的能力接口，加 `@org.pf4j.Extension` 注解；
4. `mvn package` 后把 jar 放进 `drama-server/plugins/`，`POST /api/plugins/reload` 即刻生效。
   多 provider 时用 `order()` 控制优先级（数值小者优先）；
5. **不需要**手工维护任何"路由清单"——启动时由 `PluginRegistry` 从内核实际注册结果推导
   （历史事故根因见复盘 §2.1）。新增能力后如未自动路由，`/api/models/coverage` 会明确告诉你。

### ⚠ 插件扩展索引：`annotationProcessorPaths` 是"全有或全无"

PF4J 靠编译期注解处理器 `org.pf4j.processor.ExtensionAnnotationProcessor`，把每个
`@Extension` 类写进 `META-INF/extensions.idx`；**运行时没有这个索引文件，插件就"装载成功但登记 0 个能力"**
（日志只剩 `已加载 N 个插件，内核登记能力 0 项`，不报错）。

一旦父 POM 的 `maven-compiler-plugin` 里显式声明了 `annotationProcessorPaths`，
javac 就**不再从 classpath 自动探测其它处理器**。所以：

```xml
<!-- 父 pom.xml：两个处理器都必须列全 -->
<annotationProcessorPaths>
  <path><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>${lombok.version}</version></path>
  <path><groupId>org.pf4j</groupId><artifactId>pf4j</artifactId><version>${pf4j.version}</version></path>
</annotationProcessorPaths>
```

另外，PF4J 要求 `@Extension` 的实现类**必须实现 `org.pf4j.ExtensionPoint`**——本项目的 19 个 SPI
接口（`ScriptGenerator` 等）已全部 `extends ExtensionPoint`。若漏了，编译期会直接报
`is not an extension (it doesn't implement ExtensionPoint)`。

自检：`unzip -l plugins/mock-script-plugin/target/mock-script-plugin.jar | grep extensions.idx`，
以及启动日志里的 `内核登记能力 N 项`（N 必须 > 0）。

## 已知设计取舍

- 存储用文件版 H2（`./data/drama.mv.db`），切 MySQL/PG 只改 datasource；当前演示环境用 PostgreSQL。
- 事件为进程内 Spring 事件，跨进程/高并发时替换为 MQ（事件语义已收敛在 `DramaEvents`）。
- 插件沙箱未做类加载隔离加固，内部场景建议仅加载可信 jar。
- `costCents`（人工录入的真实成本，唯一进 ROI 的口径）与 `creditsConsumed`（计费域只读汇总的算力积分）
  是两个口径，**不能混用**；成本缺失时 ROI 返回 `null` 而不是 0。

---

# 生产复盘归档（2026-09-21）

> 一次真实跑批 + 反复重跑的过程中暴露出来的问题。**每一条都是"接口全绿、日志不报错，但产物是错的"**
> ——这类问题比崩溃贵得多，因为只有当人肉看产物时才会发现。故全部归档于此，并按"根因 → 定式"归纳。

## 一、结果层：产物是错的

### 1.1 成片被截断，只有一条音轨（用户报障：「成品只用了一张图片和一个音频」）

- **现象**：10 秒的剧集，成片只有 **2.00s / 24000Hz mono / 764KB**。
- **根因**：`RealCompose` 两处叠加 —— ① 只取 `audios.get(0)`（第一条音轨）；② `-shortest` 以**最短流**为准，
  1.85s 的配音把 10.12s 的视频砍断。
- **定式**：`-shortest` + 多音轨 ⇒ **每条音轨都要 `-i` 并混入**，且需 `apad` 补无限长音频。
  修后 **10.13s / 44100Hz stereo / 3 条音轨，2.97MB**。
- **验收教训**：只看"状态 COMPLETED / 资产存在 / 接口 200"**全都会放过这个 bug**。必须 `ffmpeg -i` 探产物本身。

### 1.2 付费生成的配音和 BGM 全部没进成片

- **根因**：`withAudio` 命令里 BGM 路径**漏了 `-i`**，ffmpeg 把它当成**输出文件** ⇒
  `Output file #0 does not contain any stream` ⇒ 主命令失败 ⇒ 静默降级为纯视频拼接。
- **为什么长期没人发现**：降级日志是 **INFO** 级别。
- **定式**：**凡"失败就降级"的路径，日志不能是 INFO。** 现在有音轨时混音失败**直接判定阶段失败**（可见、可重试）。

### 1.3 mock 的"配乐"是 21 字节的假 mp3，"字幕"每句写死 3 秒

- **现象**：界面上显示"配乐已生成""字幕已生成"，实际 BGM 是 21 字节文本文件、字幕时间轴与语音完全对不上。
- **根因**：路由清单**硬编码**漏项（详见 §2.1），`BgmProvider` / `SubtitleGenerator` 静默回落 mock；
  且字幕阶段把每句台词**硬写成 3000ms**（注释写着"与 Mock TTS 时长一致"），而真实 TTS 只用**字数估算**时长
  ⇒ 两层猜测叠加。
- **修法**：① 路由改为从内核实际注册结果自动推导；② TTS 产出后用 `ffmpeg -i` **实测时长**落库，
  字幕时间轴按实测值累加（缺失才估算并**显式标注**"N 句为估算"）；③ 无曲库时 BGM 返回 `null` 并清掉残留 URI。

## 二、机制层：为什么会发生

### 2.1 ★ 最贵的一类：硬编码的注册清单 ⇒ 静默回落 mock

- `PluginRegistry` 里维护过一份 `silflowCapabilities` 硬编码清单（8→10 项），必须与插件实际登记的能力**逐项对齐**。
  **漏一项不会报错**，那一项只会悄悄回落 mock：产物变假、接口全绿、日志也看不出来。
- **定式**：任何"能力 → provider"的映射都**必须从实际注册结果推导**，不能手写清单；
  并且启动时把"仍在用 mock 的能力"打成 **WARN**（这是这类事故唯一有效的防线）。

### 2.2 两套配置通道混用 ⇒ 静默失效

- 插件在 PF4J 独立 classloader 里**拿不到 Spring Environment**，只能读 `System.getProperty`；
  而 Spring Boot 的 `--key=value` **不会**变成 System property。
- **实际后果**：启动命令写着 `--drama.model.ffmpeg-path=…`，被静默忽略，ffmpeg 白装，
  **一路跑到最后一道 COMPOSE 才炸**；`video-timeout-min` 同样无效，超时一直按 15 分钟走。
- **定式**：**"参数写错不报错"的配置比崩溃更贵** —— 它会挑你最花钱的时刻暴露。

### 2.3 ProcessBuilder 管道死锁 ⇒ 阶段静默卡死十几分钟（本日最贵的坑）

```java
ProcessBuilder(cmd).redirectErrorStream(true)   // stderr 并进 stdout 管道
p.waitFor(15, TimeUnit.MINUTES)                 // 却从不读这个管道
```

ffmpeg 每 0.5 秒输出一行进度，**写满 OS 管道缓冲区（约 64KB）后阻塞在 write 上**，`waitFor` 永远等不到退出。
表现为：无错误日志、无超时、进程被环境回收后只剩一个卡在 `RUNNING` 的项目。

- **为什么没在离线验证时复现**：手敲命令时习惯性接了 `| grep`，**管道被读掉了**。
- **修法**：`redirectOutput(文件)` + `-nostats -loglevel error`。

### 2.4 `.map(getter).findFirst()` 遇 null 元素抛 NPE

- `DistributionService.resolveVideoUri` 里 `episodes.stream().map(Episode::getFilmUri).findFirst()`：
  `findFirst()` 内部走 `Optional.of`，**不容忍 null** ⇒ 该集没有成片就 NPE。
- **后果链**：NPE 无消息 ⇒ 手动发布返回 **HTTP 500**；异常没被兜住 ⇒ 状态不推进 ⇒
  `publishDue` 定时任务**每 15 秒重试一次、永不停止**（日志刷屏 `[job] 定时发布失败: null`）；
  作者写的 `videoUri == null → "成片不存在"` 友好分支沦为**死代码**。
- **定式**：可能为 null 的字段进 stream 先 `.filter(Objects::nonNull)`；
  **"会被定时任务反复捞起"的方法，除状态前置校验外必须全程 try 兜底并落终态** ——
  停在中间态抛异常会被无限重试，比一次失败难发现得多。

### 2.5 增量 `mvn package` 产出坏 jar

- 症状极具误导性：应用能启动，但请求线程抛
  `NoClassDefFoundError: ch/qos/logback/classic/spi/ThrowableProxy` → logback 卡死 → **所有请求 hang 且无日志**。
- **定式**：**打包一律带 `clean`**；排障时别往业务代码上找。

### 2.6 插件部署的两个手工步骤漏一个都不行

- `mvn package` **不会**把插件 jar 部署到 `drama-server/plugins/`，必须手动 `cp`；
- `cp plugins/*/target/*.jar` 会**一并拷进 `original-*.jar`**（shading 前的原始 jar，没有 `plugin.properties`）
  ⇒ PF4J 报描述符缺失 ⇒ 必须删掉。

### 2.7 前端：同一条消息里并行 Edit 同一文件会互相覆盖

- 实测 3 个 Edit 只落地 1 个，另外两个**静默消失**（改动看起来"做了"，其实没做）。
- **定式**：同文件的多次改动**串行**发送。

### 2.8 项目永久卡在 RUNNING

- 进程被杀后项目停在 `RUNNING`，而 `start()` 拒绝 `RUNNING`、界面只在 `FAILED` 才给重试入口
  ⇒ **这个项目再也跑不起来**，只能手改库。
- **修法**：启动自愈 `OrphanRunRecovery`，把遗留 `RUNNING` 收敛为 `FAILED`。

### 2.9 `Json.write` 漏了 record 分支 ⇒ 插件产出静默降级成 `toString()`

- **现象**：`drama-plugin-api` 的 SPI 层 DTO（`ScriptDto`/`StoryboardDto`/`ComplianceDto`/`SubtitleDto`）全是 record，
  而手写的 `Json.writeValue` 只有 `String/Number/Map/Iterable/数组` 分支，record 落到 `String.valueOf` 兜底，
  于是插件产出的 payload 变成 `ScriptDto[title=字段统计, logline=…]` 这种 **Java `toString()` 文本**。
- **为什么能躺很久**：它不崩溃。流水线照跑（mock 的 `parse()` 有兼容分支）、计费照扣、接口全绿、日志无异常。
  只有依赖"payload 是合法 JSON"的地方悄悄失效：
  - 详情页「剧本 / 角色」页签一片空白（前端 `parseJsonSafely` 返回 `null`）；
  - 人工干预面板回显一坨没法编辑的字符串，**逐字段优化列表只有 1 行**（整个 payload 被当成一个字符串叶子）。
- **为什么先前的回归门没抓到**：那道门的断言是"回显了 AI 剧本原文（长度 > 50）"——
  `toString()` 文本有 668 字符，**比正确的 JSON 还长，所以照样通过**。
  > 断言了"有内容"不等于断言了"内容是对的"。这类"存在性断言"对格式类缺陷天然是瞎的。
- **修法**：`Json.writeValue` 增加 `record` 分支（Java 16+ 的 `getRecordComponents()` 反射读组件，
  含包级私有 record 的可访问性兜底）与 `enum` 分支（输出 `name()` 而不是 `Enum.toString()`）。
  **刻意不引 Jackson**：SPI 层是插件独立 classloader，第三方依赖版本打架的代价大于手写序列化。
- **门禁**：`docs/verify-json-serialization.sh`（纯 JDK 26 项断言，不需要起服务）+
  `verify-manual-override.sh` 里新增的 `currentPayloadValid` / 文本叶子数 ≥ 8 / 无 `ScriptDto[` 残留 3 条。

### 2.10 ★ "连通性自检"从来没连过：探错对象 + 从不真探

用户提的诉求是"能不能把切换模型做到管理后台，这样我就能手动配模型然后测试"。
查下去发现**测试这个动作本身是假的**，而且是两个缺陷叠在一起：

- **缺陷一：探错对象。** `ModelRouter.probe(providerId, capability)` 校验了入参
  `providerId` 是否已注册，却用 `kernel.activeProvider(cap)` 取实例 —— 那是**当前生效者**。
  于是在"还没切过去、正想先自检再决定切不切"这个最正常的场景下，它探的是 mock，
  却把"连通正常"记在 silflow 头上。用户点一下测试、界面全绿、真实情况一无所知。
- **缺陷二：从不真探。** 它靠反射找无参 `probe()` 方法，而**全仓库没有一个 provider 实现过它**
  （`grep` 结果为空），于是永远走兜底分支，只回一句"provider 未实现 probe()，仅确认已注册可解析"。
  注册成功 ≠ 调得通 —— 这个道理本项目在 §2.1 写过一次，但自检自己又犯了一遍。

**为什么躺着没被发现**：因为它返回 `ok=true` 且 HTTP 200，覆盖度门禁、端到端门禁都不看
"这个自检到底探了什么"。**假阳性是最难自查的一类**——断言的对象错了，而断言本身通过了。

- **修法**：
  1. 内核新增 `providerInstance(capability, providerId)`，**按 id 精确取实例**（区别于
     `activeProvider` 的"谁会被用到"）；
  2. 新增 SPI `Probeable.probe(PluginContext)`（带 ctx 是因为 provider 无状态、配置只能从这条通道读），
     并让 9 个 silflow provider、3 个 local-media、7 个 workbuddy 全部实现；
  3. 结论里加 `evidence` 字段如实分级（`provider-probe`/`mock`/`registration-only`/`none`），
     未实现 `Probeable` 的标 `weak=true`，**弱结论不冒充强结论**。
- **自检的硬约束：不花钱。** 图生视频 2 元/段，自检里跑一次就是真金白银。
  silflow 用**限免文本模型**发一次 `max_tokens=1` 请求（≈0 元、6 秒），一次证明三件事：
  端点可达、key 被接受、能起推理。本地能力只查 ffmpeg 与滤镜存在性。
- **门禁**：`docs/verify-model-override.sh`（21 项）。核心断言是**构造**
  "当前生效者 ≠ 目标 provider" 的场景，断言两者结论必须不同 ——
  若 probe 还在探 `activeProvider`，这条会立刻红。

### 2.11 ★ 选型器的两个假象：**"免费"买到无限时间** + 目录**虚标"可调用"**

起因是"能不能把本地 MiniMax H3 接进来"。调研报告（`docs/MiniMaxH3接入可行性报告.md`）
顺带挖出两个**不依赖 H3 就已经存在**的缺陷，所以先做了第 0.5 步：只修选型器，不接 H3。

**缺陷一：`free` 被当成"无条件置顶"的特权，而且与它自己的规则直接矛盾。**

`ModelPrice.costRankKey()` 原文三段：

```
免费       → -1      （无条件置顶：免费意味着这次生产不产生任何费用，无所谓"再省一点"）
已知单价   → 单价升序
成本未知   → 1e9     （沉底：无法证明它比别家便宜，就不该挤掉一个算得清账的选项）
```

第一档和第三档**打架**：一条 `free=true` 但 `estCostYuanPerCall=null` 的条目
（WorkBuddy 是积分倍率口径，官方不公开倍率换多少钱，所以不折算）会拿到 `-1` 置顶
—— 等于**"成本未知"用一个布尔换到了"成本最低"的位置**。
更根本的是语义错位：`free` 同时在说两件事 —— "不花钱"和"应该被自动选中"，
而后者是**资格问题**（能不能直连、时延能不能接受），不该由成本字段决定。

**缺陷二：均衡策略的时延项在 600 秒饱和。**

```java
double latPart = Math.min(p.latencyKey() == Integer.MAX_VALUE ? 60 : p.latencyKey(), 600) / 600.0;
```

600 秒小于**所有**视频类条目的时延，于是 **10 分钟、42 分钟、8 小时拿到的分完全相同（都是 1.0）**
—— 均衡策略对"免费但极慢"的候选**彻底无感**，时间量级被抹平。
`TIME_FIRST` 用原始秒数排序所以没事，`QUALITY_FIRST` 把免费档记 `100.0` 沉底所以也没事，
**只有 `COST_FIRST` / `BALANCED` 会中招**。

**为什么一直没炸**：目录里仅有的免费条目是 `local-media`（时延 1 / 2 / 5 秒）——
**又免费又快**，"无条件置顶"恰好是对的。**这个机制从没见过"免费但慢"的成员。**

**顺带修出的既有缺陷：目录里有 2 条虚标 `directCallable=true`。**

这是本轮最"安静"的一处：火山方舟的 `TtsEngine` 与 `QualityInspector` 在 catalog 里声明可调用，
而 `volc-ark-plugin` 里**根本没有这两个实现**。内核启动日志自己就是证据：

```
[kernel] 插件 drama.volc-ark 装载完成，登记能力
  [ScriptGenerator:volc-ark, ComplianceChecker:volc-ark, CharacterDesigner:volc-ark,
   StoryboardGenerator:volc-ark, ImageGenerator:volc-ark, VideoGenerator:volc-ark,
   TextOptimizer:volc-ark]        ← 只有 7 项，没有 TtsEngine / QualityInspector
```

后果不是报错，而是更坏的一种：选型器按价格把火山选出来 → `/apply` 发现内核没注册该 provider
→ **只留一行 warning 就跳过** → 能力静默停在 mock，而方案上白纸黑字写着"火山质检 0.0006 元/次"。
与 §2.10 的 probe 假象同一类：**接口全绿，结论是错的。**

- **修法**：
  1. 成本排序**只认 `estCostYuanPerCall` 一个口径**，删掉 `free` 的特权档；
     不变量是「标了 `free` 就必须把成本记成 `0.0`」（`0 × 任何单价 = 0` 是确定的，不是折算出来的）；
  2. `latencyScore() = log1p(秒) / log1p(3600)`，**严格单调、不设上限**
     （10 分钟 / 42 分钟 / 8 小时 → 0.781 / 0.958 / 1.254）；
  3. 两条虚标改 `false`，`priceNotes` 写明"插件未实现 ⇒ 不可调用"；
  4. `apply` 的静默跳过改为如实返回 `skipped` / `noCandidate` + 每项人话原因；
  5. **新增时延闸门**（`plan`/`apply`/`select` 的 `maxLatencySec`，默认由
     `drama.model.auto-max-latency-sec` 决定且**默认 0 = 不设**）：超限候选不进自动候选，
     但**如实列进 `excludedByLatency` 并说明"仍可手动指定"**。
     默认不设闸门是刻意的：现有最慢条目是硅基流动图生视频（1800 秒），它是正式产线的正常成员，
     一刀切的默认闸门会把它一起挡掉，那不是修缺陷而是制造新缺陷；
  6. `/api/models/select` 额外返回每个候选的评分明细（`costRankKey` / `latencyScore` /
     `balancedKey` / `qualityRankKey` / `won`）——"为什么是它"必须能被外部核对，
     不能只靠信任一句结论。
- **门禁**：`ModelSelectorTest`（7 项单测）+ `docs/verify-model-selector.sh`（21 项）。
  最有价值的是第 2 节那条**交叉核对**：catalog 里每条 `directCallable=true` 的
  `(provider, capability)`，必须能在 `/api/models/current` 的"内核实际注册 provider"里找到
  —— **单看目录看不出真假，必须与内核当场对账**；这条断言在修复前会红 2 条。
  最有价值的是第 3 节那条**不饱和断言**：同一能力下"时延更大却拿到相同分数"即判红
  —— 旧公式下 `600/900/1800` 三档必然同分。
- **单测做了证伪**：临时把两个方法回填成旧写法，正好这 3 项断言变红
  （`latencyScoreIsStrictlyMonotonic` / `balancedKeySeesLatencyDifference` /
  `freeDoesNotBuyUnconditionalPriority`）⇒ 断言不是橡皮图章。
- **⚠ 一个诚实的结论：修完之后 `BALANCED` 照样会选"免费但慢"的那个。**
  那不是没修干净，而是**修完之后机制给出了一个诚实答案**——旧实现的病是**瞎**
  （把 30 分钟和 8 小时当成一样），不是"选错了"。
  按同口径算单位时间产出，本地 H3 在**成本和时间两个维度上都是赢的**（0 元 / 42.5 分钟
  vs 6 元 / 90 分钟做 15 秒素材），唯一劣势是**分辨率**，而 `BALANCED` 的公式里没有分辨率这一维。
  ⇒ **"要不要让它进自动产线"是产品决定**，用闸门显式表达，而不是让算法偷偷替用户决定。
- **本轮踩到的坑（值得记）**：为了跑第 3~6 节，我把实例的 `available-providers` 放宽成
  `mock,silflow,volc-ark,workbuddy,local-media`，回归门禁**立刻红 2 项**：
  新建项目停在 RUNNING、0/10 道工序完成。
  原因不在本轮代码，而在内核**既有的**基线优先级
  【启动 provider → **白名单里的非 mock** → 本地免密 → mock】（`DramaKernel.refreshBaseline`）：
  `workbuddy` 一进白名单，剧本/合规/角色/分镜四道的基线就变成 **Agent 交接通道**，
  无人应答时要等到 `drama.model.workbuddy.timeout-sec`（默认 900 秒）才**显式失败**
  ——也就是说，那个档位下的演示链路会卡 15 分钟，而 `/api/models/coverage` 一声不吭。
  ⇒ **换回默认档（`available-providers=mock`）后 11 项全过。** 这个坑已写进两条门禁的头部说明。

### 2.12 ★ 市场调研注水管道"接错线"：写进了零调用点的死方法

**症状**：市场看盘补全后（采集/落库/雷达/偏好接口全通），建项目跑流水线，
剧本阶段日志白纸黑字写着 `剧本 1 集 × 2 场（mock） · 无市场参考`
—— 榜单在库里 36 条、`/api/market/preference` 返回 `available=true`、插件也确实
`request.marketContext()` 了，但**插件读到 null**。

**根因**：请求组装有**两条路径**，我把注入写进了**没有调用点的那条**。

| 路径 | 谁在用 | 状态 |
|---|---|---|
| `PipelineOrchestrator.buildRequest(...)` | **零调用点** | 我把市场注入写在这 ← 编译通过、静态门禁全绿、**从未执行** |
| `RequestFactory.build(...)`（静态工厂） | 11 个 `StageHandler` **全部**经由它 | 真正在跑的路径 |

`RequestFactory` 是 `public final` 静态工厂（处理器不能反向依赖编排器，否则成环），
注入必须放这里；它拿不到 Spring 容器，所以市场文本由编排器在**流水线启动时**取一次、
放进 `PipelineContext.marketContext`，再由工厂读出写进 `StageRequest.MARKET_CONTEXT_KEY`。

**为什么它藏得住**（三层都不报错）：
1. 那个死方法是 `public` 且**编译通过** —— Java 不会告诉你"没人调用他"；
2. 注入键名 `MARKET_CONTEXT_KEY` 在那条路径上也出现过，**静态 grep 门禁照样绿**；
3. 插件读不到就按约定"本次无市场参考"处理 —— 这是**正确的降级**，所以运行期也只是一句平淡的日志。

**教训**：**静态断言只能证明"代码写在某处"，证明不了"它在跑"**。
唯一的破局办法是**端到端跑一次并从插件自己的日志里取证据**。

**修法与防回归**（三条一起，缺一条就会复发）：
- 删除死方法 `buildRequest`，交付**唯一收口**的 `RequestFactory.build`；
- `verify-market-radar.sh` 第 6 节把契约断言从 `PipelineOrchestrator` 改指 `RequestFactory`，
  并新增两条防回归：**请求组装点必须唯一**（编排器 0 处 / 工厂 1 处）、
  **市场摘要必须真的写进 `PipelineContext`**；
- 同门禁新增**第 7 节端到端**：真建一个项目跑一遍，从插件写的日志里断言含 `已载入市场参考`。

**可证伪性**：`.run/falsify-gate.sh` 第 F 节把**真实回放的坏日志**（`· 无市场参考`，
就是从死方法版本跑出来的那一行）反打第 7 节断言 —— 必须判红；
第 G 节用一份假的"第二个组装点"反打唯一性断言。**自检 10/10**。
⚠ 一个 `grep -c` 陷阱：它无匹配时**打印 `0` 但退出码为 1**，若写成
`$(grep -c … || echo 0)` 会得到两行 `0`，导致 `[ "$x" = "0" ]` 恒假 —— 已在脚本里注明。

**实测证据**（`server-market.log`，同一项目三行连读）：
```
[pipeline] 项目 … 已载入市场调研上下文（166 字），将在剧本生成阶段注入
[pipeline] 阶段[剧本生成]完成: provider=mock-script, 剧本 1 集 × 2 场（mock） · 已载入市场参考
```

### 2.13 ★ 三条链路"写好了但没接线"：接口全绿，表是空的

**症状**：用户问「数据分析怎么没有模拟数据，是不是没打通」。全站接口探针一打，
**9 个空接口横跨 3 个页面**，库里两张表干脆是 0 行。

| 页面 | 空接口 | 库里对应 |
|---|---|---|
| 数据分析 | overview / trend / dropoff / platforms / global（5 个） | `analytics_snapshot`、`analytics_dropoff` **0 行** |
| 订阅与计费 | `/credits/usage`、`/revenue` | `billing_stage_charge` **0 行** |
| 市场看盘 | `/market/own`、`/own/roi` | `market_own_observation` 0 行（本就靠人工录入） |

三个页面是**同一个病**，也是本项目反复出现的那个定式（§2.1 / §2.2 / §2.12）：
**「代码写好了但没接线」—— 不报错，只是永远不产出。**

**缺陷一：`AnalyticsProvider` 零实现 + `syncMetrics()` 是空壳。**
`ScheduledJobs.syncMetrics()` 原文只 `log.info` 一行就 return —— 从不调 `fetchMetrics`、从不写表。
表永远 0 行、接口永远 200、日志看着完全正常。这与更早修过的 `marketCollect()` 是同一个 bug
（那段注释里就写着"原实现只 log.info……采集链路因此永远停在表里 0 行"）。

**缺陷二：`CreditService.charge()` 全项目零调用。**
只在阶段边界用 `balanceOf()` 做了**余额门槛检查**，**从来不真扣费**。
于是 `billing_stage_charge` 恒为 0 ⇒ 消费明细空、工作台「累计消耗积分」恒为 0。

**缺陷三：费率表种了数据却没人读。**
`billing_provider_rate` 有数据，但 `charge()` 从不填 `costCents`，
而分成结算正是按 `costCents × 分成比例` 算 —— 成本和应付分成两条腿都是断的。

- **修法**：
  1. 新增 `mock-analytics-plugin`（实现 `AnalyticsProvider`，种子由 `projectId` 派生
     ⇒ 同一部剧每次同步数字完全一致）+ 宿主 `AnalyticsSyncService`
     （选源 → 调用 → 解析 payloadJson → 先删后插幂等落库；**取不到数据就抛异常**，绝不返回"已触发"）；
  2. `syncMetrics()` 改为真调用；新增 `POST /api/analytics/sync` 手动触发（与 `/market/collect` 同权限口径）；
  3. **扣费接进 `PipelineOrchestrator`**：阶段边界**预检**（只读不扣）→ 工序**成功后**才 `charge()`。
     拆两步是因为两条约束互相拉扯 ——「跑完才发现付不起」会白烧厂商钱（视频一道 2 元/段、等十几分钟），
     「先扣后跑」又等于对没交付的活儿收钱。扣费失败**不推翻已成功的阶段**（活是活、账是账）；
  4. `charge()` 补 `costCents` 来源（provider+capability 优先、退通用费率；
     **查不到返回 `null` 而非 0** ——「没配费率」≠「费率为 0」）。

- **★ 顺带踩到的坑：启动监听器没有隐式顺序。**
  第一次跑补齐报「未加载任何 AnalyticsProvider 插件」，可插件明明在 `plugins/` 里。时间线给出答案：

  ```
  20:21:02.245  指标回传失败：未加载任何 AnalyticsProvider 插件
  20:21:02.399  Plugin 'drama.mock-analytics@1.0.0' resolved   ← 插件在补齐之后才装载
  ```

  `PluginRegistry.loadPlugins()` **原先没有 `@Order`**，Spring 按默认排到最后。
  已把顺序钉死：`DataSeeder(10) → OrphanRunRecovery(15) → PluginRegistry(20) → 依赖插件的东西(30+)`。
  **不声明不报错，只拿到空结果** —— 又是这一类病。

- **回溯补账为什么可信**：依据 `task_log` 里**真实记录的工序与 provider**、走 `charge()` **同一个入口**，
  所以账本恒等式一分不差（`69448 = 70600 − 1152`，`balanced=true`）。
  唯一"编"的是自有观察（本就靠人工录入），因此强制烙 `DEMO_SEED` —— ROI 是要拿去做下注决策的，
  混着演示值算出来却不标注，等于把"编的"当"量到的"用。

- **门禁**：`docs/verify-demo-data.sh` —— 断言「每个页面的核心接口都必须有数据」+「模拟数据必须可辨认」
  +「账本恒等式」+「幂等（连跑两次不叠加）」+ 负例；带 `--falsify` 反打模式（把全部正例反转，必须变红）。

### 2.14 ★ "新字段只生效一半"：`manualOnly` 挡得住选型器，挡不住基线

**形态**：往价格目录里加一个新语义字段，只在**一条**消费链路上接上，另一条链路照旧。
于是这个字段"看起来在工作"（选型器那边确实生效、单测全绿），但**它没覆盖到的那个入口会绕过去**。

**具体**：为了把本机 H3 登记成"只可手动指定"，加了 `ModelPrice.manualOnly`，
并在 `ModelSelector.select()` 里改用 `autoSelectableFor()`。选型器这一侧是干净的：
四种策略都不再选它（它折算成本 0 元，是全场最便宜的，没这道闸门 `COST_FIRST` 必选它）。

**但"能不能被自动选中"有第二个入口 —— 启动态基线。**
`DramaKernel.refreshBaseline` 的第 2 档优先级是「白名单里的非 mock（order 最小者）」，
**它完全不知道 `manualOnly` 这回事**。后果链条：

```
把 h3-local 写进 --drama.model.available-providers
  → 它是白名单里唯一的非 mock          （silflow/volc-ark 没写进去）
  → 第 2 档命中 ⇒ 成为 VIDEO 的启动态基线
  → 接口全绿、/coverage 一声不吭
  → 下一次谁跑一遍演示链路，就真的提交一个 38 分钟的本机生成任务
```

**证据（同一天反打取到的，不是推理）**：把 `autoRoutable()` 的过滤临时去掉重新打包 →

```
VideoGenerator active = h3-local      ← 陷阱复现（本机实测）
恢复过滤后 → mock-media
```

**修法**：基线选路的第 2/3/5 档一律跳过 `manualOnly`（`DramaKernel.autoRoutable`），
**只有第 1 档 `--drama.model.provider=X` 不受约束** —— 那是**显式意图**，与"白名单说这些平台可以参与"是两回事。

**这类病与 §2.11 / §2.12 同源**：都是"参数声明了，但某个入口静默不认"。
所以规矩是 ——
**新增一个影响路由语义的字段时，必须把"所有会决定路由的入口"列一张表逐个确认**，
本项目目前共两处：`ModelSelector`（自动选型）与 `DramaKernel.refreshBaseline`（启动态基线）。
两处都要有门禁；**只有一处有门禁的字段，等于只装了一半的闸门**。

> 顺带同源的一条：`promptOf()` 之外的失败信息里 `e.getMessage()` 对连接异常**就是 null**，
> 于是自检报「H3 WebUI 不可达：null」——报了错但等于没说。已统一走 `H3Client.describe()`，
> 消息为空时退到异常类名（现在显示 `ConnectException`），并由门禁断言"失败信息里不许出现裸 null"。

### 2.15 ★ `put(k, null)` 在本工程等于**没写**：全局 `non_null` 让"键"悄悄消失

**形态**：代码里明明写了 `out.put("currentStage", null)`，语气上是在声明
"这个字段存在，只是没有值"；但接口响应里**这个键根本不出现**。
不报错、不警告、单测全绿 —— 又一次"参数声明了但静默失效"（§2.11 / §2.12 / §2.14 的同一家族）。

**根因**：`application.yml:30` 全局配了

```yaml
spring:
  jackson:
    default-property-inclusion: non_null
```

于是 **Map 里值为 `null` 的条目会被 Jackson 整个丢掉**。`put(k, null)` 与不写这一行，
在响应体上完全等价。首轮排查时，全仓共 11 处这样的写法（`progress`、`workspace/quota`、
`resumedFrom`、`currentPayload`、`activeProvider`、选型器无候选行……），**一处都没生效过**。

**为什么它是真 bug 而不只是洁癖**：同族代码里，有的消费方靠
"键存在 + 值为空"来区分状态。最典型的是 `/api/dramas/{id}/progress`：

| 状态 | 期望的响应 | 实际响应 |
|---|---|---|
| 有进度 | `{items:[…], currentStageName:"配音"}` | 一致 ✅ |
| 无进度（改前） | `{items:[], currentStageName:null}` | `{}` —— **键全没了** ❌ |
| 无进度（只改成 `put(k,null)`） | 同上 | 仍然 `{}` ❌（本轮踩到的第二层） |

前端从"跑着"切到"跑完"会读到 `undefined`，而接口一直是 200。

**两条规矩**：

1. **想让某个键恒定存在，它的值就必须非 null** —— 用哨兵（空串 / `0` / 显式布尔）。
   `StageOverrideService.nz()` 就是为此存在的工具方法。
2. **键"缺失"可以是正确语义，但必须有另一个字段把它说明白**。例如"ROI 算不出来"用缺键表达，
   同时给 `withCost`；"时延闸门没开"用缺键表达，同时给 `latencyGateOn`。
   只留一个缺席的键 = 让消费方去猜。

**门禁**：`docs/verify-api-coverage.sh` §6 做静态 lint，抓三种形态
（字面量 `put(k,null)`、三元式真分支 null、三元式假分支 null），
**允许带理由的豁免**（当前 5 处：`latencyGateSec` / `maxLatencySec` / `totalCostCents` / `roi`
—— 都是"缺键即正确语义 + 另有显式布尔说明"）。豁免不写理由就是红的。

> **首版 lint 的教训（值得单列）**：第一版正则只认 `put("k", null)` 字面量，
> 于是 `c == null ? null : c.kind()` 这类**语义完全相同**的写法全部逃逸，
> 而脚本照样打印"未登记的可空 put：0 处"。
> **结论强于事实** —— 这比没有 lint 更危险。修法：补齐三种形态后，
> 用已知坏输入反打验证（往源码塞一行 `put("k", cond ? null : v)`，§6 必须变红）。
> 静态断言尤其要做"注入坏输入"验证：它没有运行时信号，
> 只能靠"喂进去一个必然为红的输入、看它红不红"来证明它在判值。

### 2.16 ★ 进度快照只在"成功"那条路径被回收

**形态**：一个只在**终态**才需要清理的内存结构，却只在**一条**终态路径上接了清理。

**具体**：`StageProgressService.snapshots` 是内存态（`projectId → 各阶段最新进度`），
`clear(projectId)` 全仓只有一个调用点 —— `PipelineOrchestrator.completeProject()`（成功收片）。
而 `failProject()`、`suspendForCredits()`、`DramaService.applyManual()`（人工成片收为 COMPLETED）、
`DramaService.start()`（欠费停机）、`DramaService.delete()` **全都没清**。

后果三条，都符合本工程对"静默"的定义：

1. 任何失败/暂停过的项目，`/progress` 会**永久返回 `hasProgress:true`** + 上一轮的陈旧 `items`，
   而 §2.15 刚把 `hasProgress` 定义成"判有没有在跑请用它" —— 消费方照做就会把已失败的项目当成在跑。
2. `elapsedMs = now - 最后一次上报` 一路涨到天/月量级，界面上显示成一个荒谬的等待时长。
3. 项目删掉后条目**永不回收**，`snapshots` / `lastFlush` 按历史项目数无界增长。

**修法**：`failProject` / `suspendForCredits` / `applyManual` / `start(欠费)` / `delete` 各补一次 `clear`。

**门禁**：`verify-api-coverage.sh` §7 做**终态守恒**静态检查 ——
凡出现 `setStatus(DramaProject.Status.{FAILED,SUSPENDED_INSUFFICIENT_CREDITS,COMPLETED})`
的文件，`progress.clear(` 的出现次数必须 ≥ 终态赋值次数；
唯一的豁免是 `OrphanRunRecovery`（启动期恢复，此刻内存快照必然为空），且豁免**必须写明理由**。

> 首版 §7 按子串数 `Status.FAILED`，把枚举定义与 `DramaProject.Status.COMPLETED.name()` 也算成终态赋值，
> 一口气报了 8 个假 FAIL —— **门禁误报和门禁没牙一样有害**：前者让人开始忽略红色。
> 收窄成"匹配 `setStatus(DramaProject.Status.X)` 调用"后才干净。

### 2.17 ★ "只验了一个档位"：同一份代码在两个 profile 下走了不同的实现路径

**形态**：功能**在 demo 档全绿**，于是被当成"功能好了"。但 demo 档与默认档不是同一套运行期事实 ——
**验证覆盖的是档位，不是代码**。本轮就是被这句 `不要只验证 demo 啊` 戳破的。

**先厘清差异矩阵**（一次问清，别再靠猜）：

| 维度 | demo 档 | 默认档（生产形态） | 说明 |
|---|---|---|---|
| schema | `demo`（`application-demo.yml` 的 `default_schema` + `spring.sql.init`） | `public` | 实体/DDL 路径**完全相同**，只是落库位置不同 |
| 数据目录 | `./data-demo` | `./data` | |
| 演示播种 | `DemoDataBackfill`(`@Profile("demo")`) + `market-source-plugin/SeedDemoSource` | 无 | **只有它们是 demo 独有** |
| `DataSeeder`（用户/套餐/费率） | 跑 | 跑 | **与 profile 无关**，两个档都播种 |
| 插件数 / 能力数 | 11 / 46 | 11 / 46 | 完全一致 |
| ffmpeg 解析 | 见下（曾经与默认档不同！） | 见下 | **本轮修的硬差异** |

**真正的硬差异是 ffmpeg 解析**：`ffmpeg` 的定位逻辑当时散在**四处**，且**不共享结论**：

- `MediaProbe`（宿主，探时长/音轨）—— 有"仓库自带 `.tools/ffmpeg`"回退；
- `DemoProfileConfig`（demo 专属）—— 把仓库路径桥接进 System property，**只在 demo 档生效**；
- `local-media` 插件的 `Ffmpeg`（字幕/BGM）—— 有仓库回退；
- `real-model/SilflowVideoComposer` 与 `mock-media/MockVideoComposer`（合成）—— **没有回退，直接 `new ProcessBuilder("ffmpeg", ...)`**。

后果：默认档下**同一部片子里，合成走 PATH 上的 ffmpeg，字幕/BGM 走仓库自带的 ffmpeg**。
实测两者差了一代：PATH 是 `6.1.1`，仓库自带是 `N-92722-gf22fcd4483`（2018 年构建）。
这不是"版本新就好"的问题 —— 是**同一产物由两个不同二进制协作产出、且没有任何日志说明这件事**，
完全符合本工程对"静默"的定义（写错不报错，只是行为不同）。

**修法**：新增 `config/FfmpegPathBootstrap`（**profile 无关**的 `@Component`），
把四个解析点收敛成**唯一一次**定位：显式 `-D` → `FFMPEG_PATH` 环境变量 → 仓库自带 `.tools/ffmpeg` → 裸 `ffmpeg`，
`@PostConstruct` 里写进 `System.setProperty("drama.model.ffmpeg-path", ...)`，
**插件（PF4J 独立 classloader）与宿主因此拿到同一个二进制**。启动日志打一行 `[ffmpeg] 解析结果=…（来源：…；版本：…）`。
`DemoProfileConfig` 的 ffmpeg 职责**整段删除**，它现在只桥接 `drama.demo.synth-media`。

**让"运行期事实"可被断言**：`FfmpegPathBootstrap.snapshot()`（`profiles` / `path` / `source` / `available` / `version`）
挂进 `AdminController.health()` 的 `runtime` 键 —— 否则"到底用了哪个 ffmpeg"只能靠翻日志文本。

**门禁**：`verify-regression-sweep.sh` §2 断言 `runtime.ffmpeg.available=true`、`path` 落在仓库自带目录、
且 `source` 不是"裸 PATH 兜底"；两个档位跑**同一份脚本**，结论必须一致。
`verify-api-coverage.sh` 新增 `EXPECT_PROFILE=demo|default`：
默认档把"空数据"降级成 **SKIP 并打印差异清单**（而不是假红），但**端点覆盖数下限断言（≥40）照样生效**，
且末尾明确回显 `档位前提=demo|default`，杜绝"拿一个档的绿当两个档的绿"。

### 2.18 ★ 修完一个域就以为修完了：**同一个缺陷在没检查的域里原样复发**

**形态**：上一轮修掉剧目域的水平越权、并把 `verify-security.sh` §3 写成"水平越权"一节之后，
"越权已修"就成了共识 —— 而同一份代码里**还有三个域敞着**，并且**没有任何一条门禁会变红**：

| 域 | 曾经的形态 | 为什么门禁抓不到 |
|---|---|---|
| 分发 `DistributionController` | 类内私有 `require(id)` 只 `findById` 不查归属；`list()` 不传 `projectId` 直接 `findAll()`（**全平台可见**）；`publish/cancel` 同理 | §3 只构造了**剧目域**的用例 |
| 团队 `TeamController.members` | 只做 `CurrentUser.require()`，而返回体里含 `inviteCode`（加入凭证）与每个成员的 `credits` | 压根没有这一节 |
| 统计 `AnalyticsController.global` | 注释写着"管理员看板"，实现只有 `CurrentUser.require()` | §2 的端点清单里没登记它 |

**教训**：**门禁的覆盖面 = 你想到的域，不是系统里的域。**
修完一处之后要问的不是"这条断言绿了吗"，而是"**和它同类的东西还有几个入口**"。
本工程至此已第三次踩"只看了一个入口"（§2.12 的零调用点死方法、上一轮的 list 过滤/detail 不过滤、本轮的分发域）。

**修法**：归属收敛到一个口径 —— 剧目侧 `DramaService.requireOwned()`；
"归属挂在剧目上、自身没有 `ownerId`"的资源（如 `DistributionRecord` 只有 `projectId`/`createdBy`）用
新增的 `DramaService.visibleProjectIds()`（**ADMIN 返回 `null`，语义是"不过滤"**，别当空集合用）。
`DistributionController.requireOwnedRecord()` 与建单时的 `requireOwned(projectId)` **同源**；
`list()`/`stats()` 同一口径并回显 `scope=ALL|MINE`；团队成员接口要求调用者属于该团队或为 ADMIN。

> 顺带记一条**门禁自身的误报**：§3c 首版把 `len(recs_all) > 0` 塞进了断言，
> 于是默认档（排期单表本来就空）被误报成"越权"。
> **"没有数据"不是"没有泄漏"，两者必须分开断言** —— 误报与没牙一样有害，它让人开始忽略红色。

### 2.19 ★ 配置"静默失效"的第二副面孔：**代码里读了、配置里查不到**

**形态**：`@Value("${k:默认值}")` 的 `k` 没写进 `application*.yml`。
因为有默认值，Spring **静默吃默认值**：不报错、启动日志不提、接口一切正常。
表现只有一种 —— "**我配了怎么不生效**"，而更常见的是**用户压根不知道有这个开关**。

本轮实测 5 个：`drama.analytics.sync.max-projects`、`drama.demo.backfill`、
`drama.market.collect.limit`、`drama.market.collect.allow-seed-fallback`、
`drama.model.auto-max-latency-sec`（最后这个**连 README 都写了"可用它配时延闸门"，配置里却没有**）。

**修法**：全部写进 `application*.yml` 并注明默认值与取值语义；
`drama.demo.backfill` 写进 `application-demo.yml`（只有 demo 档有那个 Bean）。

**门禁**：新增 `docs/verify-config-keys.sh`（**纯静态，不需要后端**，已并入回归总门 §7），两条判据：
- **A**：每个 `@Value` 键必须能在一份 `application*.yml` 里查到，否则红；
- **B**：每个 `System.getProperty/getenv` 读的键，必须要么被本仓库 `setProperty` 过、要么在豁免清单里写明理由。

> ⚠ **B 必须先把 `static final String X = "…"` 解析出来**再比对：`FfmpegPathBootstrap.PROP` 是**用常量写入**的，
> 不解析常量就会把已经统一的 ffmpeg 误报成"从未写入"（本脚本第一版就栽在这）。
> ★ 脚本自带 `--self-test`：喂进合成源码（1 个坏 `@Value` 键 + 1 个孤儿 property +
> 1 对**用常量写入**的正常 property + 1 个已声明的正常键），要求**坏的两条被抓到、好的两条不误报**（4/4）。
> 这比"反转布尔"强 —— 后者只能证明断言在被求值，证明不了它能识别该失败模式。

**附带清掉两处同类问题**：一处**注释与实现不符**（`AnalyticsController.global` 自称管理员看板却无角色门），
一处**死参数**（`MarketController.ownView(o, viewerId)` 的 `viewerId` 从未被方法体读取）。

### 2.20 ★「传了没用」的第三副面孔：跨仓库的**通道错配**
（前端把值发在 query，后端却从 body 读）

**形态**：同一份"高发病清单"已经在 §2.15 里写过 `genre`（后端**根本没声明**这个参数），
于是复核时的习惯动作是"**去后端看有没有声明**"。但真正的漏洞在**通道**上，不在声明上：

| 调用 | 前端发的 | 后端读的 | 真实后果 |
|---|---|---|---|
| `POST /accounts/{id}/authorize` | `params: { authorized }`（query） | `@RequestBody` 里的 `authorized` | body 为 null ⇒ `authorized` **恒为 true**。界面弹「已取消授权」，服务端刚把 `authorized` 设成 `true` |
| `POST /accounts/{id}/toggle` | `params: { enabled }`（query） | **没有这个参数**，`setEnabled(!a.isEnabled())` 盲翻转 | 前端按目标值渲染开关并提示「已启用」，服务端只做翻转 ⇒ 两端不同步时提示与落库相反 |

`toggle` 更阴：它**看起来是通的** —— 只要本地状态与服务端同步，`!enabled` 恰好等于用户想要的值。
一旦不同步（刷新慢半拍、连点两次，或上一条 `authorize` 的 bug 引起的重载），就静默地反着走。

**为什么人肉复核会漏**：§2.15 的教训被简化成了"后端声明了没"，
而**"前端到底把值发在哪个通道"没人去对**。跨仓库的契约，只盯一侧永远对不出来。

**判据（两个通道都要算）**：query 通道 Spring 丢多余参数是静默的；
`@RequestBody Map<String,Object>` 则是**什么键都收**，代码不读就丢 —— 也一样安静。

**修法**：`authorize` / `toggle` 统一走 **body**（与 `bind` / `update` 同一约定，
前端 `http.post(url, { authorized })`）。`toggle` 保留"body 不带 `enabled` 时退回翻转"的兼容分支，
并把语义写成"**设为某值**"而不是"翻转"（原来的注释与前端意图不符，属 §2.19 那类"注释与实现不一致"）。

**门禁**：`docs/verify-api-params.sh`（**纯静态、跨仓库、不需要后端**，已并入回归总门 §8）。
路径归一化（`{id}` ↔ `${id}` ↔ 去掉 `/api` 前缀）后，断言前端发的每个键后端都**声明过**（query）
或**读到过**（body，即 `body.get("k")` / `str(body,"k")` 这类真实读取）。

> ⚠ 三条都是**检测器自己**的坑，写在这里免得下一个人重踩：
> 1. **必须按 HTTP 动词区分参数位**：axios 的 `get/delete(url, config)` 第二个对象是 config，
>    `post/put(url, data, config)` 第一个才是 data。第一版没分，于是把
>    `http.get('/auth/me', { silent: true })` 里的 `silent`（**本项目自定义的 axios 开关**，
>    由 `utils/http.js` 消费）误报成"body 传了但后端没读"。
>    —— **这是误报**，按"误报与没牙一样有害"处理：**修检测器，不是改业务代码**。
>    自定义 config 键现在从 `utils/http.js` 里现刮（`config.silent` ⇒ `silent`），以后加开关会自动跟上。
> 2. **不带括号的注解会整条漏掉**：本项目 `AccountController` / `DramaController` 用的就是 `@PostMapping`（无 `()`）。
>    第一版只匹配 `@PostMapping(`，那些端点压根不进门禁 —— **门禁"没牙"比门禁没有更坏**，因为它给出的是假绿。
> 3. **`sig` 截断会把最后一个参数吞掉**：原来用 `block[:block.find(") {")]`，
>    最后一个参数后面没有 `,`/`)`，于是"已声明的参数"被误报成"没声明"。要**把 `)` 一起纳入**。

> ★ 该脚本自带 `--self-test`（8 项）：query 抓到 / body 抓到 / 不误报已声明与已读 /
> 路径归一化 / `...展开` 降级 SKIP / DTO body 降级 SKIP / GET 的自定义 config 不误报 /
> 不带括号的 `@PostMapping` 也被收录（用"**零未匹配**"锁住覆盖缺口）。
> 并且用**真代码的坏输入**反打过一次：把 `distribution.js` 改回旧写法，门禁**确实红 2 项** ——
> 这比"改个布尔看它变不变色"可信得多（后者只证明断言在被求值）。

## 三、体验层：用户看得见的问题

### 3.1 导出成片 404

- **根因**：axios 实例 `baseURL='/api'`，而下载函数传入的 URL 自带 `/api` 前缀 ⇒ 拼成 `/api/api/…`
  （`NoResourceFoundException: No static resource api/api/…`）。
- **修法**：`downloadFile` 里 `startsWith('/api/')` 就把 `baseURL` 置空 —— 一处修覆盖 5 个调用点。

**后续（第二轮）：修完拼路径，下载**依然**点不通**，而且是三个互不相干的原因叠在一起。

1. **入口压根没接上**：`exportApi.filmUrl` / `packageUrl` 早就定义好了，却**从未被任何组件调用**——
   详情页只有资产表里逐条下载，成片和整包没有入口；工作台则**完全没有下载**。
   现在：详情页补「下载成片」（按集下拉，带时长）与「导出整包」；工作台项目表补「下载成片」列
   （只为**真出了成片**的项目渲染按钮，没有就不摆假按钮）。
2. **前端实现三个坑**：blob URL 刚 `createObjectURL` 就被 `revokeObjectURL`（成片几十 MB 必挂）、
   `<a>` 不挂进 DOM（Firefox 不触发下载）、失败只报 `HTTP 400` 而丢掉后端的 `{message, hint}`
   ——"文件不存在或已被清理"这种最有用的一句话被吞掉。统一抽到 `frontend/src/utils/download.js`：
   延迟释放 blob、`appendChild` 后再 `click()`、从错误体读中文原因、从 `Content-Disposition` 取文件名。
3. **落库 uri 是绝对路径，项目目录一移就全废**：uri 在产物生成那一刻由 `Path.toAbsolutePath()`
   定格成 `file:///D:/…/drama-server/./data-demo/…`。仓库从 `code/` 挪进 `code/ai-drama/` 之后，
   **302 条资产里 167 条指空**——接口不报错、列表照常显示，只有点下载才 400。
   修法：`ExportController.relocate()` 做**路径自愈**——绝对路径不存在时，把 uri 里
   `data-demo/…`、`work/…` 之后的片段当**相对**路径拼到当前工作目录重试。
   只认固定根名（`STORAGE_ROOTS`），不拿用户输入拼任意路径，避免把自愈做成穿越。
   命中的会打 `WARN 绝对路径已失效，按相对片段重新定位成功`，不静默。
- **门禁**：`docs/verify-download.sh` —— 逐条下**全部**资产 + 成片 `ftyp` 魔数 + 整包 `PK` 魔数与
  `manifest.txt` + 无 token 必须 401。只看 200 是不够的：0 字节和"一段 JSON 错误"都会是 200。
  自愈前旧项目全 400，自愈后 **旧项目 PASS=18 / 新项目 PASS=19，均 FAIL=0**。

### 3.2 详情页"没数据"

- 「生产队列」页签**永远空表**：后端 `/dramas/{id}/queue` 只返回 `{status,lastError,costCredits,episodes,projectId}`，
  **没有 `stages`**，前端 `(q.stages||[]).map(...)` 必然为空 ⇒ 改为按 11 道工序本地补齐（与顶部步骤条同源）。
- 工序条看不出进度：点 VIDEO 那一步会把 `?tab=assets&type=VIDEO` 写进 URL，刷新后资产页**只剩 VIDEO 过滤**
  ⇒ 图已生成却显示空表。修法：资产表加 `#empty` 提示"X 资产尚未生成（流水线正在执行：Y）"。
- 轮询从 `setInterval(loadAll,3000)`（无防重入、异常变 unhandled rejection）改为 **`setTimeout` 自适应**
  （生产中用 3 秒、其余 8 秒）+ `loading` 防重入 + try/catch（失败只标顶部黄条，**保留上次数据不整页空白**）。

### 3.3 分发平台列表里有两个一模一样的"抖音"

- `/api/distributions/platforms` 原平铺 mock(4)+real(5)=9 条，且 mock 用 `wechat-channels`、real 用
  `wechat_channels` ⇒ 同一平台算两个；前端以 platformId 作 `:key` ⇒ 下拉重复。
- **修法**：按 platformId **归并**（复用发布时的选择规则，界面与实际发布同源），平台 ID 统一 `wechat_channels`。

### 3.4 用户明确要求：把"排队时间"展示给用户

- 硅基流动的视频模型高峰期排队可达 **>34 分钟**，而 `SilFlow.videoWait` 每 10 秒轮询**却不打日志**
  ⇒ 日志安静十几分钟，用户以为卡死了。
- **落地**：插件经 `ProgressReporter` 上报 → `StageProgressService`（内存快照 + 15s 节流落 `task_log`，
  **专用 `PROGRESS` 级别**，不污染前端"完成"判定）→ `GET /api/dramas/{id}/progress` →
  前端在步骤条下方与队列页签显示「排队中（队列位置 N）· 已等待 X 分 Y 秒」；
  两帧上报之间用**本地秒针续走**，否则数字停住看着像卡死。

## 四、用户明确的产品原则

> 「**用兜底逻辑对用户体验不好**」

这条原则已经贯彻到全链路，凡是"可能失败"的地方一律**显式失败**而不是静默降级：

| 位置 | 行为 |
|---|---|
| 字幕文件缺失（`RealCompose`） | **抛异常**，而不是"跳过字幕照常出片"——静默降级正是这类问题长期没被发现的原因 |
| 有音轨时混音失败 | **判定阶段失败**，而不是产出一个"没有声音的成片"还让任务 COMPLETED |
| 合规检查 LLM 调用失败 | **抛异常**——把"未完成检查"当成"检查通过"是合规场景最危险的行为 |
| 方舟图片/视频产物不是真媒体 | **抛异常**，不做"下下来就当成功了" |
| 无 BGM 曲库 | 返回 `null` 并清掉残留 URI —— **宁可明确"没有"，不要静默"假的"** |
| 本地 BGM 合成失败（`local-media`） | **抛异常**，不静默跳过——一段没混进去的配乐会以"接口全绿"的形态漏过去 |
| 本地字幕探不到配音时长（`local-media`） | 退回分镜 `durationSec` 累计，并在摘要里**显式标注"估算"**（不是假装实测） |
| 本地质检遇到镜头没有产出 | **如实判该镜不合格**，不因为它缺席就少算一个镜头（mock 曾报"6 个镜头全通过"，而分镜只有 3 个） |

## 五、回归门禁

```bash
bash docs/verify-regression-sweep.sh   # 零成本：provider=mock 串跑 10 项回归（★档位无关，两档同一份脚本）
```

`verify-regression-sweep.sh` 覆盖（全部走 mock，不花积分）：

| 门禁项 | 覆盖 | 期望 |
|---|---|---|
| 插件装载与能力登记 | 防 §2.1 硬编码清单 ⇒ 静默回落 mock | `登记能力 > 0`，且生产类能力含非 mock provider |
| 内核需求单元 | 11 阶段 + 4 定时 = 15；能力接口 19 | 数字完全相等 |
| 多 provider 路由 | 同名能力多 provider，按 `order()` 排序 | `ScriptGenerator: [silflow, volc-ark, mock-script]` |
| 无数据不造假 | §3.2 / §3.4 | 无数据时 `hasData=false`，不画假曲线 |
| 全链路 11 道工序 | mock 串跑 SCRIPT→SUBTITLE | 至少 9 道完成 |
| 成片复验门 | §1.1 拒绝"没有声音的成片" | 二者都是正确结果：**COMPLETED**（字幕/BGM 已由 `local-media` 产出真音轨）或 **FAILED 且原因写明"不含音轨"**。绝不允许"无音轨却 COMPLETED" |
| 计费对账恒等式 | `余额 == Σ(IN) − Σ(OUT)` | `balanced=true` |
| ffmpeg 唯一解析（§2.17） | 宿主与四个插件**共用同一个 ffmpeg** | `runtime.ffmpeg.available=true`、`path` 落在仓库自带目录、`source` 不是裸 PATH 兜底；**两个档位结论必须一致** |
| 配置可发现性（§2.19） | 委托 `verify-config-keys.sh`（**静态，不需要后端**） | 无隐藏配置开关：代码里读的键都能在 `application*.yml` 里查到 |
| 参数契约（§2.20） | 委托 `verify-api-params.sh`（**静态，不需要后端**，**跨仓库**） | 前端发的每个键后端都声明过（query）或读到过（body）；两个通道都判 |

另有两个按需验收脚本：

```bash
bash docs/verify-compose-fix.sh      # 零成本：retry fromStage=COMPOSE，ffmpeg 探产物时长/音轨
bash docs/verify-real-assets.sh      # ~2 积分：retry fromStage=TTS，验真实字幕时间轴/BGM/配音时长
```

计费域单独的正/负向门禁（都跑在已启动的服务上，不重启）：

```bash
bash docs/verify-plan-grant-once.sh  # 首赠幂等：注册账本 + 首赠发放 + 重复/取消后重订不发 + 来回切换不涨
bash docs/verify-demo-live.sh        # demo 档「只测不启」全链路冒烟（11 工序 COMPLETED + 成片音轨）
NODE_PATH=<node_modules> node docs/ui-plan-picker.mjs   # 真浏览器点一遍「选套餐 → 点订阅」交互
```

模型选型域（**零成本**，不调用任何模型；与 §2.11 配套）：

```bash
mvn -o -pl drama-server -am test -Dtest=ModelSelectorTest -Dsurefire.failIfNoSpecifiedTests=false
                                     # 11 项单测：不饱和 / 无 free 特权 / 目录不变量 / 闸门 / 策略差异
                                     # + ★ manualOnly：0 元最便宜也不许被四种策略自动选中
                                     # + ★ h3-local 的 providerId 不得以 local 开头（内核 isLocal 前缀陷阱）
bash docs/verify-model-selector.sh   # 21 项：★ directCallable 与内核实际注册 provider 交叉核对（抓虚标）
bash docs/verify-model-override.sh   # 21 项：手动切换 + 连通性自检（probe 探的是指定对象）
```

> ⚠ `verify-model-selector.sh` 的第 3~6 节要求实例的 `available-providers` 里含真平台
> （纯 mock 档下会明确 SKIP）。但**放宽白名单会改变启动态基线**——
> 见 §2.11 末尾那个坑：`workbuddy` 一进白名单，剧本等四道就会走 Agent 交接通道并等 900 秒。
> **建议在专用实例上跑它，跑完换回 `--drama.model.available-providers=mock`。**

市场雷达域（**零成本**，只抓公开榜单页、不调用任何模型；与 §2.12 配套）：

```bash
bash docs/verify-market-radar.sh     # 30 项：采集执行者真的存在 + 落库幂等 + 四赛道字段
                                     # + 雷达诚实性 + ★4.5 筛选必须真的生效（传不存在的值必须返回 0 条）
                                     # + ★第7节端到端（建项目跑一遍，从插件日志断言「已载入市场参考」）
                                     # + 请求组装唯一收口防回归
```

> 第 7 节是**唯一能证明"市场偏好真的到达插件"**的断言：前六节都是静态 grep，
> 只能证明"代码写在某处"。§2.12 那个"接错线"的坑正是静态断言全绿而运行期无注入。
>
> 第 4.5 节抓的是另一类：**参数被静默忽略**。`platform` 只在 `date != null` 时才走按平台查的分支，
> 而前端从不传 `date`；`genre` 后端**根本没声明这个参数**（Spring 对多余 query 参数静默丢弃）。
> 结果两个筛选框都"看着生效、实际返回全量"。断言用「传一个不存在的值必须返回 0 条」把它钉死。

演示数据完整性域（**零成本**，只读接口与库；与 §2.13 配套）：

```bash
bash docs/verify-demo-data.sh        # ★ 每个页面的核心接口都必须有数据 + 模拟数据必须可辨认
                                     #   + 账本恒等式 + 幂等 + 负例
bash docs/verify-demo-data.sh --falsify   # 反打：反转全部正例，必须变红（证明断言在判值）
```

> 「页面不空」这件事本身是**产品契约**，不是"数据凑巧存在"。
> 之前 9 个空接口躺了很久没被发现，就是因为**没有任何一条断言要求它们有数据** ——
> 覆盖度门禁只看"能力有没有 provider"，端到端门禁只看"流水线能不能跑完"，
> 谁都不看"这个接口对用户来说是不是一片空白"。

全量接口覆盖域（**零成本**，纯 GET 探针；与 §2.15 / §2.16 配套）：

```bash
EXPECT_PROFILE=demo    BASE=http://127.0.0.1:8080 bash docs/verify-api-coverage.sh  # 105 项 / 0 SKIP（数据面完整判据）
EXPECT_PROFILE=default BASE=http://127.0.0.1:8081 bash docs/verify-api-coverage.sh  # 99 项 / 6 SKIP（空数据降级为 SKIP 并打印差异清单）
bash docs/verify-api-coverage.sh --falsify   # 反打：断言全反转，必须变红
```

> ★ **`EXPECT_PROFILE` 是必须显式给的**（与 §2.17 配套）。默认档没有演示播种数据，
> 若照 demo 的口径判"非空"，会把"这个档本来就没数据"误报成一堆 FAIL。
> 现在的做法是：默认档把空数据项**降级为 SKIP**、打印一份"演示档独有数据"的差异清单，
> 但**端点覆盖数下限（≥40）与所有负例/形状断言照常生效**，绝不放水。
> 末尾回显 `档位前提=…`，让人一眼看出这份绿是哪个档的绿。

与上面 `verify-demo-data.sh` 的分工是刻意的：**前者面向「页面」，后者面向「端点」**。
只跑前者时，"没被任何一个页面用到的接口"（例如 `/api/earnings`）永远不会被检查，
而它恰恰是空的。两套都要跑。

它守的 7 节（每节都可证伪）：

| 节 | 守什么 |
|---|---|
| §1 | **全覆盖**：提取出的端点数必须等于源码 `@GetMapping` 字面量数（防提取正则退化后门禁静默缩水） |
| §2 | 非豁免端点必须 200 且**非空**（空数组 / 全 null / 空 map / 顶层标量 都算空） |
| §2b | 豁免端点**形状**仍须齐全（"空"可以，键不能少） |
| §3 | `progress` 的字段集合恒定，且 `hasProgress` 与 `items` 不矛盾 |
| §4 | 负例：不存在的项目/集 id 必须 **400 明确报错**（不许静默返回空数组）；<br>★ §4c 进一步要求 **400 的归因正确** —— 只断言状态码会放过"建议用户去重跑流水线"这种误导文案 |
| §5 | **豁免自律**：每条豁免都要 ≥10 字理由；豁免项必须真实存在、必须是 GET；豁免数量 ≤5 |
| §6 | 静态 lint：可空 `put` 三种形态必须清零或登记理由（见 §2.15） |
| §7 | 终态守恒：置为终态的地方必须清进度快照（见 §2.16） |

> ★ 关于"证伪"的一句诚实话：`--falsify` 只能证明**断言在被求值**，
> 证明不了**它能识别该失败模式**（恒真的装饰反转后一样是"红"）。
> 后者必须用**已知坏输入**打：本轮对 §6 / §7 各注入了一段必然为红的代码
> （`put("k", cond ? null : v)` 与一处不带 `clear` 的 `setStatus(...FAILED)`），
> 确认两节都变红后才算数。

安全域（**零成本**，`provider` 全程只读或只写 1 积分；与 §2.17 配套）：

```bash
EXPECT_PROFILE=demo    BASE=http://127.0.0.1:8080 bash docs/verify-security.sh  # 51 项 / 0 SKIP
EXPECT_PROFILE=default BASE=http://127.0.0.1:8081 bash docs/verify-security.sh  # 40 项 / 5 SKIP（写操作与"有数据的域"按档位切换）
```

> **为什么安全必须单独一个脚本**：安全缺陷的特征是「**接口全绿**」。
> 越权读别人的账本、给自充值的接口点一下——这两件事都**不会让任何别的门禁变红**：
> 账本对账恒等式照样成立（因为钱走的是正规入账入口 `topUp()`），流水线照样跑到 COMPLETED。
> 所以必须有一组**专门盯着"不该发生的事有没有发生"**的断言。

它守的判据（每节都可证伪）：

| 节 | 守什么 |
|---|---|
| §1 | 认证：无 token / 坏 token → **401**（不许 200，也不许 500） |
| §2 | **垂直越权**：非 ADMIN 调 ADMIN 专属口 → **403**（端点从 `AdminController` 源码提取，不靠手抄漏项） |
| §3 | **水平越权（剧目域）**：用 ADMIN 的项目 id + 低权账号，读详情 / logs / 分析 / export 全须 **403**；ADMIN 自己仍 **200** |
| §3b | 账本隔离：低权账号看不到 ADMIN 的流水/订单/订阅 |
| §3c | **水平越权（分发域，§2.18）**：排期单的列表 / 详情 / `publish` / `cancel` 全走剧目 owner 口径；`stats` 须回显 `scope=ALL\|MINE` 且非管理员计数不超全站（**列表过滤了、计数没过滤 = 没过滤**） |
| §3d | **团队域（§2.18）**：成员名单 + `inviteCode`（加入凭证）只给本团成员或 ADMIN，并额外断言 403 的正文**不含**邀请码（门禁日志也是日志，不把密钥写进去） |
| §4 | 金额参数：负数 / 0 / 超上限 → **400**，且**余额一分不动** |
| §5 | ★ **模拟支付闸门**（档位相关）：demo 档充值到账、订单 PAID、账本仍平；default 档充值必须被**拒绝**且余额不动 |
| §6 | 记账金额由**服务端推导**（客户端传 `amountCents` 不生效） |
| §7 | 订阅赠送积分同样受 §5 闸门约束（default 档订阅不得新增任何积分） |
| §8 | 结算 / 收入看板仅 ADMIN（含负例：非 ADMIN 403） |

> ★ 本轮在这个域里抓出**两个真漏洞**（都在默认档下可被最弱角色利用，且都不触发任何其它门禁）：
> ① **自充值**：`POST /api/billing/topup` 对**任何人**都直接把订单标记 `PAID` 并加积分，
>    等于"点一下就有钱"，而对账恒等式因为走的是正规入口，**照平**；
> ② **订阅白送**：`subscribe()` 选 pro/studio 会附赠 5000 / 25000 积分，闸门与①同源。
> 修法是 `drama.billing.simulated-payment`（默认 **false**）：关闭时充值/附赠**显式拒绝**（409），
> 仅在 demo 档打开。另外记账金额改为服务端由 `credits` 推导，**不再采信客户端传的 `amountCents`**。
>
> ★ 还抓出一个 **水平越权**：列表接口 `list()` 按 owner 过滤了，但**详情接口 `require(id)` 只查"存在"、不查"归属"**，
> 于是最弱角色拿 ADMIN 的项目 id 就能读到 episodes / logs / 分析，还能 `start` / `delete`（**花掉别人的积分**）。
> 修法是 `DramaService.requireOwned()`（ADMIN 直通、其余按 `ownerId` 比对、团队共享未启用故不涉及），
> 把 18 处路由调用 + 5 处绕过 service 直连的点全部收口到同一口径。
> **"列表过滤了、详情没过滤"在语义上等于"没过滤"** —— 这是本项目第二次踩到"只看了一个入口"。
>
> ★ 可证伪性用的是**实测修复前后对比**：同一个请求，修复前 200 / 充值成功，修复后 403 / 409。
> 这比 `--falsify` 或"注入一段坏代码"更强 —— 它证明的是**真实的攻击面被堵上了**，而不只是"断言在被求值"。
>
> ★ **第二轮补上 §3c / §3d 的原因（§2.18）**：上面那句"这是本项目第二次踩到'只看了一个入口'"之后，
> 同一份代码里**分发域和团队域还敞着**，而门禁**一条都不会红** —— 因为 §3 只构造了剧目域的用例。
> 修法是归属口径统一（剧目 `requireOwned` / 无 `ownerId` 的资源走 `visibleProjectIds()`），
> 教训是：**门禁的覆盖面 = 你想到的域，不是系统里的域**。

配置可发现性域（**零成本、纯静态、不需要后端**；与 §2.19 配套）：

```bash
bash docs/verify-config-keys.sh              # 两条判据：@Value 键必须在配置里能查到 / property 读取侧对得上写入侧
bash docs/verify-config-keys.sh --self-test  # ★ 反打：喂合成源码，要求"坏的抓到、好的不误报"（4/4）
```

> ★ 为什么 `--self-test` 而不是 `--falsify`：反转布尔只能证明**断言在被求值**，
> 证明不了**它能识别该失败模式**。这里喂进的是**已知坏输入**（1 个未声明的 `@Value` 键 +
> 1 个从未被 `setProperty` 的 property）与**已知好输入**（1 对**用常量写入**的 property +
> 1 个已声明键），四条全对才算数。
> ⚠ 判据 B 必须先把 `static final String X = "…"` 解析出来再比对 ——
> `FfmpegPathBootstrap.PROP` 是**用常量写入**的，不解析常量就会把已统一的 ffmpeg 误报成"从未写入"（第一版就栽在这）。

参数契约域（**零成本、纯静态、不需要后端、跨仓库**；与 §2.20 配套）：

```bash
bash docs/verify-api-params.sh              # query + body 两个通道：前端发的键后端必须声明过/读到过
bash docs/verify-api-params.sh --self-test  # ★ 反打：8 项（含"不带括号的 @PostMapping 不许被漏掉"）
```

> ★ 它抓到的**不是"后端没声明"**（那是 §2.15 的老故事），而是**通道错配**：
> `authorize` / `toggle` 把值发在 query、后端从 body 读 ⇒ 前者恒为 `true`、
> 后者退化成盲翻转，**界面提示与落库结果相反而两边都不报错**。
> 这套门禁是**唯一**能发现它的东西 —— API 全量扫荡只验状态码，
> 前端逐页巡检只验渲染，**没有一条既有断言在看"发出去的值到底有没有被收下"**。

本机 H3 预演档域（**零成本、绝不触发任何生成**；与 §2.14 配套）：

```bash
bash docs/verify-h3-local.sh           # 18 项：只注册 1 个 SPI + 目录字段自洽
                                       #   + ★ 四策略都不选中它（它 0 元最便宜，没 manualOnly 必被选中）
                                       #   + ★★ 基线不被劫持（白名单里只有它一个非 mock，active 仍须 mock-media）
                                       #   + 手动指定真的可用 → 撤销回基线 + probe 只读（用耗时把"自检"与"生成"钉开）
bash docs/verify-h3-local.sh --falsify # 反打必须变红（实测 PASS=0 / FAIL=18）
```

> ★ 该脚本**自己拉起一个 8081 专用实例**（分两段白名单）跑完自己收掉，主实例保持 demo 档。
> 里面有两个**哨兵**断言必须留着：① 专用实例装载的插件数 > 0 —— 否则 plugins-dir 一错、
> 内核登记 0 个 provider，"没有自动候选""active 不是 h3-local"会**平凡成立、一路假绿**；
> ② probe 的失败信息里不许出现裸的 `null`（"报了错但等于没说"）。

前端侧（**零成本**，纯静态读路由表与组件源码，不需要起服务；与「一条龙」改造配套）：

```bash
cd ai-drama-frontend && node scripts/verify-chain.mjs
# 17 项：★ 菜单分组顺序必须就是链路顺序（①调研 必须排在 ②创作 前面）
#       + 链路条降级不许谎报（接口全挂显示「暂无数据」而不是 0；有数据必须真的透传）
#       + 闭环建议必须有依据且自曝依据（有 ROI 走 ROI，没有则明说"仅按行业榜单参考"）
```

> 菜单顺序之所以要门禁：分组标题的先后**取决于各 group 在 `router/index.js` 的 `children` 里
> 首次出现的位置**，只改 `meta.group` 字符串而不挪节点，菜单会静默渲染成乱序、构建照样通过。

> ⚠ 探产物**必须用 `ffmpeg -loglevel info`**：`Duration` / `Stream` / `Audio:` 全是 info 级，
> 用 `-loglevel error` 会一条都不输出 ⇒ 时长恒 null、音轨恒 0，成片复验会对**每个真实成片**误判失败。
