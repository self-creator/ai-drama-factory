# WorkBuddy 全工序统一接入 · 交接通道 · 最简测试方案

> 回答三件事：**① 整条流水线的每道工序需要什么模型 → ② 怎么统一到 WorkBuddy → ③ 最简单的测试方案**。

---

## 一、工序 → 能力 → 模型 全景盘点

11 道工序，背后是 19 个能力 SPI。**"工序"是编排单位，"能力"才是路由单位**——
路由是按能力切的（`/api/models/apply`），不是按工序切的。

| # | 工序 | 能力 SPI | WorkBuddy 档用的模型 | 走 WorkBuddy |
|---|---|---|---|---|
| 1 | 剧本生成 SCRIPT | `ScriptGenerator` | `deepseek-v4.1-flash`（备选 `hy3` 免费档 / `glm-5.3`） | ✅ |
| 2 | 合规检查 COMPLIANCE | `ComplianceChecker` | `deepseek-v4.1-flash` | ✅ |
| 3 | 角色设定 CHARACTER | `CharacterDesigner` | `deepseek-v4.1-flash` | ✅ |
| 4 | 分镜脚本 STORYBOARD | `StoryboardGenerator` | `deepseek-v4.1-flash` | ✅ |
| 5 | 文生图（首帧）IMAGE | `ImageGenerator` | `hunyuan-image-alpha` / `-edit` | ✅ |
| 6 | 图生视频 VIDEO | `VideoGenerator` | —— **WorkBuddy 目录里没有任何视频模型** | ❌ 本档留 mock（缺口） |
| 7 | 质量门禁 QUALITY | `QualityInspector` | `deepseek-v4.1-flash` | ✅ |
| 8 | 配音合成 TTS | `TtsEngine` | —— **没有 TTS 模型** | ❌ 本档留 mock（缺口） |
| 9 | BGM 配乐 BGM | `BgmProvider` | 不需要模型 —— **本地 `local-media`**（ffmpeg 合成） | ➖ 本地真产物 |
| 10 | 字幕生成 SUBTITLE | `SubtitleGenerator` | 不需要模型 —— **本地 `local-media`**（实测对轴） | ➖ 本地真产物 |
| 11 | 成片合成 COMPOSE | `VideoComposer` | —— **没有视频合成模型** | ❌ 本档留 mock（缺口） |

> 第 9 / 10 道**本来就不该用模型**：BGM 在模型目录里这一类根本不存在（硅基流动 98 个模型音乐类为 0），
> 字幕是**测量**（ffmpeg 量实测配音时长）而不是生成。这两道由 `local-media` 插件交付真产物，
> 所以既不是 mock，也不该被记成"缺口"。落在 `mock-media` 反而说明本地实现没装载。

工序外还有 8 个能力，其中与 WorkBuddy 相关的 1 个：

| 能力 | 用途 | WorkBuddy 档 |
|---|---|---|
| `TextOptimizer` | 人工干预面板「逐字段优化」 | ✅ `deepseek-v4.1-flash` |
| `DistributionPlatform` | 多平台分发 | ❌ mock-distribution（真实实现需补插件） |
| `MarketDataProvider` | 市场看盘数据源 | 与模型无关（`http-json`） |
| `AnalyticsProvider` / `Translator` / `ContentMetaGenerator` / `SoundFxProvider` / `LipSyncProcessor` | 数据回传 / 多语种 / 平台文案 / 音效 / 口型 | 本机无实现，按需调用、缺失即跳过 |

> **19 个 SPI 里只有 14 个有实现**，剩下 5 个（音效/口型/数据回传/翻译/平台文案）本来就是可选能力，
> 阶段内 `hasProvider()` 判空后跳过。这不是本轮引入的缺口。

### WorkBuddy 侧的真实模型目录

`ModelPriceCatalog.loadWorkBuddy()` 里的模型 ID **全部来自本机 WorkBuddy 客户端导出的真实目录**
（`.run/wb-models.json`，52 条），不是凭记忆编的：

- 文本：`hy3`（x0.00 免费档）、`deepseek-v4.1-flash`（x0.03）、`kimi-k2.6`（x0.52）、`glm-5.3`（x0.79）…
- 图像：`hunyuan-image-alpha`（文生图）、`hunyuan-image-alpha-edit`（图生图）——**官方未标倍率**
- 视频 / TTS / 音乐：**一条都没有**

计价口径是**积分倍率**（x0.00 ~ x1.62），官方不公开"倍率换多少钱"，
所以 WorkBuddy 的 `estCostYuanPerCall` **一律为 `null`**，绝不折算——
**只有 `x0.00` 免费档例外：`0 × 任何单价 = 0 元`，这是确定的，所以记为 `0.0`。**

```
已知折算成本 → 按它升序（x0.00 免费档就是 0.0）
成本未知     → 1e9 沉底（WorkBuddy 的付费档落到这一档：无法证明它便宜，就不该挤掉算得清账的选项）
```

> ⚠ 这一节原先写的是 `免费 → -1（hy3 x0.00 无条件置顶）`。那个特权档已删除——
> 它让"免费"同时意味着"成本最低"和"无条件置顶"，并与下面"成本未知要沉底"**直接矛盾**：
> 一条 `free=true` 但成本 `null` 的条目会靠 -1 置顶，等于**用一个布尔把"成本未知"换成了"成本最低"**。
> 现在成本排序只认 `estCostYuanPerCall`；"能不能进自动产线"改由资格条件决定
> （可直连 + 价格有出处 + 时延闸门）。详见 `README.md` 的成本排序一节。

**结论：能统一的是 7 项，不能统一的 5 道工序如实披露缺口，而不是硬凑。**

---

## 二、为什么 WorkBuddy 必须走「交接通道」而不能直连

WorkBuddy 的模型能力**不在一个可直连的 HTTP 端点后面**：

| 事实 | 后果 |
|---|---|
| 模型调用走 `@tencent-ai/workbuddy-cloud-sdk`，需要客户端同源上下文 + 服务端精确 Origin 校验 | 后端服务（Spring Boot，无浏览器上下文）**打不进去** |
| 官方**明确禁止**自建 BFF 反向代理去转调模型 | 写个中间层代转 = 违规且拿不到凭据 |
| 视频 / TTS / 音乐类模型在目录里根本不存在 | 这 5 道工序**无法**通过任何路由手段解决 |

于是本项目的解法是**文件契约式的 Agent 交接**：

```
插件（providerId=workbuddy）                      WorkBuddy 智能体 / 人
        │                                                    │
        │ 1. 组装 system + user + 结构化 input                │
        ├──► inbox/<callId>.req.json  ──────────────────────►│ 2. 读请求
        │                                                    │ 3. 产出（真调模型）
        │ 4. 轮询 outbox（默认 700ms 一次）                   │
        │◄───────────────── outbox/<callId>.res.json ◄───────┤
        │ 5. 校验 JSON / 校验文件真实存在                      │
        ├──► archive/<callId>/  （请求与产出一起归档）        │
        │ 6. 按普通插件产出继续流水线                          │
```

**最关键的一条设计**：等不到产出时**显式抛异常让工序 FAILED**，
**绝不静默回落 mock**。静默回落是本项目最贵的一类事故（见 README 复盘 §2.1）：
用户以为在看 WorkBuddy 的产出，其实是 mock 的假数据，而接口全绿、日志不报错。

### 目录与配置

交接根目录 `drama-server/work/agent-bridge/{inbox,outbox,archive}`——
放在 `data` / `data-demo` 的**共同兄弟目录**下，所以路径不随 profile 漂移。

配置项（`System.getProperty` / 环境变量，插件侧通道）：

| 键 | 默认 | 说明 |
|---|---|---|
| `drama.model.workbuddy.model` | `deepseek-v4.1-flash` | 提示词里告诉智能体"建议用哪个模型" |
| `drama.model.workbuddy.timeout-sec` | `900` | 单次交接等待上限，超时 = 工序 FAILED |
| `drama.model.workbuddy.poll-ms` | `700` | outbox 轮询间隔 |
| `drama.model.workbuddy.bridge-dir` | `<workDir>/agent-bridge` | 覆盖交接根目录 |

---

## 三、最简测试方案

### 方案 A（推荐）：三条命令，5 分钟，零成本

```bash
cd ai-drama-backend

# ① 起服务：demo schema + provider=workbuddy（另开一个终端，Ctrl+C 停）
bash docs/start-workbuddy.sh

# ② 夹具应答：把 11 道工序一路喂到 COMPLETED（夹具默认在 docs/handoff-payloads/，随仓库走）
node docs/agent-bridge-autofill.mjs

# ③ 跑门禁：33 项断言，全绿即通过
bash docs/verify-workbuddy-bridge.sh
```

> 夹具（含一张 1024×1536 的真实首帧图）**随仓库一起提交**，不在 `.run/` 里——
> 否则新克隆的机器没有夹具，"最简方案"就跑不起来。`--fixtures` 想指向别处时才需要写。

**预期输出**：

```
① [✓] 后端就绪  http://127.0.0.1:8080
   [plugin] 模型层已切换真实 provider=workbuddy，7 项能力路由生效
   [kernel] 插件 drama.agent-bridge 装载完成，登记能力 [ScriptGenerator:workbuddy, …]

② [autofill] ScriptGenerator      → ok
   [autofill] ComplianceChecker    → ok
   …（11 道工序）…
   [autofill] 空闲 25s 无新请求，退出

③ === 结果 ===
     PASS=33  FAIL=0
     ✅ 全绿
```

门禁 6 节、33 项断言覆盖：

| 节 | 验什么 | 为什么 |
|---|---|---|
| ① 路由落地 | 7 项能力 = `workbuddy` 且 `overridden=true` | 这条**曾经是空转的**（`switchModelLayer` 在插件装载前被调用，`routed` 恒 0），必须有断言钉住 |
| ② 缺口不被静默顶替 | 5 道工序必须 `mock-media`，**禁止**出现 `silflow`/`volc-ark`；`coverage.mockCount == 6` | 没配 key 的 provider 一调用就 401，比"还在用 mock"更糟 |
| ③ 价格目录归类 | WorkBuddy 段的模型 ID 与归类正确 | 防止"凭记忆写数字" |
| ④ 交接目录结构 | `inbox`/`outbox`/`archive` 存在且归档成对 | 跑完必须能复盘"这一轮模型收到什么、回了什么" |
| ⑤ 端到端 | 1 集 1 场 → COMPLETED，首帧图 > 100KB 且带 PNG 魔数 | 假 mp4 是 180B、假 mp3 是 111B —— **体积就是照妖镜** |
| ⑥ 负向 | 应答 `ok=false` ⇒ 项目必须 `FAILED`，且原因落日志 | 证明"显式失败"这条设计真的生效 |

### 方案 B：验「模型产出质量」而非「通道是否通」

方案 A 用的是**罐头夹具**——它证明通道 + 契约 + 下游接线都对，**不证明模型写得好**。
要验后者，把第 ② 步换成人工/智能体逐条产出：

```bash
node docs/agent-bridge.mjs dir                     # 打印交接根目录
node docs/agent-bridge.mjs pending                 # 列出挂起的请求（含能力名 / 期望产出 / 集场数）
node docs/agent-bridge.mjs show <callId>           # 打印完整提示词（system + user + 结构化 input）
node docs/agent-bridge.mjs payload <callId> 产出.json --summary "一句话说明"
```

`reply` / `payload` 内置**契约体检**：`ok` 必须存在、`payloadJson` 必须是 JSON 字符串、`summary` 不能空——
不合格当场拒绝，不会把坏数据喂进流水线。

### 只跑一半（不在 8080 上凑热闹）

```bash
# 门禁只测不启：直打已在跑的 8080
bash docs/verify-workbuddy-bridge.sh

# 起不来时看日志
tail -50 /tmp/drama-workbuddy/backend.log
```

### 一次性手工走查（不含夹具，最小单体）

```bash
# 登录取 token
TOKEN=$(curl -s --noproxy '*' -X POST http://127.0.0.1:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

# 建 1 集 1 场项目
curl -s --noproxy '*' -X POST http://127.0.0.1:8080/api/dramas \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"交接通道冒烟","theme":"都市悬疑","style":"写实","episodeCount":1,"scenesPerEpisode":1}'

# 启动 → 此时流水线会挂在 inbox 等产出
curl -s --noproxy '*' -X POST http://127.0.0.1:8080/api/dramas/<项目ID>/start \
  -H "Authorization: Bearer $TOKEN"

# 另开终端看挂起了什么
node docs/agent-bridge.mjs pending
```

---

## 四、和「换真实厂商」的关系

WorkBuddy 档和硅基流动档**不冲突**，靠两套开关切换：

| 档位 | 启动参数 | 特点 |
|---|---|---|
| demo（全 mock） | `bash docs/start-demo.sh` | 零成本，11 工序跑满，产物是占位 |
| 硅基流动 | `start-silflow.ps1 -Key sk-xxx` | 真直连，花钱，视频会排队 |
| **WorkBuddy** | `bash docs/start-workbuddy.sh` | **真模型，走交接通道**，7 项能力 |

想混着用（比如文本走 WorkBuddy、图片走硅基流动），把白名单放开再逐能力 `apply`：

```bash
--drama.model.available-providers=workbuddy,silflow
POST /api/models/apply?strategy=COST_FIRST    # 或逐能力 POST /api/models/probe
```

`POST /api/models/reset` 退回的是**启动态**（`workbuddy`），**不是**清空路由退回 mock——
清空会让产线悄悄从真模型变回假数据，这是刻意避免的语义（README §模型层 设计取舍 2）。

---

## 五、故障对照表

| 症状 | 根因 | 处置 |
|---|---|---|
| 日志没有「模型层已切换」 | `agent-bridge-plugin.jar` 不在 `drama-server/plugins/` | `mvn clean package -DskipTests`（**必须带 clean**，插件 jar 由各插件 pom 的 `copy-resources` 自动部署） |
| 项目卡在 RUNNING 很久 | 交接请求没人应答 | `node docs/agent-bridge.mjs pending`，或等 `timeout-sec` 到点自动 FAILED |
| 工序 FAILED 且理由是超时 | 确实没人产出 | 这是**设计行为**，不是 bug —— 不会静默回落 mock |
| `/api/models/coverage` 报 `mockCount != 6` | 路由被改过 | `POST /api/models/reset` 退回启动态，再跑门禁 |
| 首帧图只有几百字节 | 应答里的 `sourceFile` 不存在 | `assetsOf` 会**校验文件真实存在**并抛异常，检查夹具路径 |
| 改了插件代码完全没生效 | 忘了重新 package | `mvn clean package -DskipTests`；启动日志会打印插件版本 |

---

## 六、交付物清单

| 文件 | 作用 |
|---|---|
| `plugins/agent-bridge-plugin/` | 交接通道插件：7 个 `workbuddy` provider + 交接协议（`AgentBridge`）+ 上下文组装（`BridgeSupport`） |
| `docs/start-workbuddy.sh` | 一键起服务（demo schema + `provider=workbuddy`） |
| `docs/agent-bridge.mjs` | 智能体侧 CLI：`dir` / `pending` / `show` / `payload` / `reply` |
| `docs/agent-bridge-autofill.mjs` | 夹具驱动应答器（回归用，可重复） |
| `docs/verify-workbuddy-bridge.sh` | 33 项门禁 |
| `docs/handoff-payloads/` | 夹具（**随仓库提交**）：6 份文本产出 JSON + 1 张真实首帧图（1024×1536，2.19MB） |
| 本文档 | 盘点 + 通道说明 + 最简测试方案 |

最近一次实测：**PASS=33 / FAIL=0**（门禁每次都新建一个 1 集 1 场项目，跑完即留在库里）。
关键证据：

```
[PASS] 项目跑到 COMPLETED          [PASS] 最后完成工序 = COMPOSE（11 道全过）
[PASS] 首帧图 provider = workbuddy  [PASS] 首帧图 2197437 字节（>100KB，不是占位）
[PASS] 首帧图 PNG 魔数正确（真图片文件）
[PASS] 镜头视频 6 段如实标着 mock-media（缺口没被伪装成 WorkBuddy 产出）
```

最后一条尤其重要：**它同时证明了"接进来了"和"没硬凑"**——
WorkBuddy 产出的首帧图是真图片，而没有对应模型的视频段仍然老老实实写着 `mock-media`，
没有被伪装成 WorkBuddy 的产出。
