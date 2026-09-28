# AI 短剧工厂

**输入题材，自动跑完 11 道工序，产出成片**的 AI 短剧生产平台。

后端 Spring Boot 3.3 + PF4J 插件容器 ｜ 前端 Vue 3.5 + Element Plus ｜ 数据库 PostgreSQL 18

---

## 它做什么

给一个剧目标题和题材，平台按固定流水线自动生产。**每一道工序都是一个可替换的 AI 能力插件**：

```
脚本 → 合规 → 角色 → 分镜 → 配图 → 视频 → 质检 → 配音 → 配乐 → 字幕 → 合成
```

| 设计要点 | 说明 |
|---|---|
| **插件化** | 19 个能力 SPI，宿主只认接口。把 mock 换成真实厂商（硅基流动 / 火山方舟）**不用改宿主一行代码** |
| **人在环上** | 11 道工序**每一道都留了人工入口**：可改文本、可传素材，注入后仍是标准产物，下游插件与计费零改动 |
| **事件驱动** | 阶段事件广播；日志落库 / 状态回写 / 计费扣费 / 站内通知 / 预算告警都是独立监听器，换消息中间件不影响业务 |
| **计费域独立** | 计费刻意**不进**插件体系——平台自己的商业模式不该能被"摘掉一个插件"给摘掉 |
| **成本可溯源** | 三家模型平台的计价口径统一折算成"单次调用约多少钱"参与排序，原始单价与来源链接原样保留 |

## 一条龙：调研 → 创作 → 发布 → 反馈

侧边栏与工作台都按这条链路组织，而不是按「后端模块」组织 —— 用户的心智是"我要出一部剧"，
不是"我要调 Analytics 接口"：

| 环节 | 页面 | 它在回答什么 |
|---|---|---|
| **① 调研** | 市场看盘 | 外面在火什么（行业热榜 · 题材分布 · 获利窗口） |
| **② 创作** | 我的工作台、剧目管理 | 我的活跑到哪了（11 道工序 · 人工干预 · 成片下载） |
| **③ 发布** | 分发管理、矩阵账号 | 发到哪、发成没发成 |
| **④ 反馈** | 数据分析、站内通知 | 发出去效果如何 → 回灌下一轮选题 |

工作台首屏顶部有一条**四段式链路条**：把四个环节的关键数字并排摊开（在榜题材 / 生产中项目 /
已发布条数 / 平均 ROI），并在末尾给一行**闭环建议** —— 有自有发行 ROI 就按 ROI 推题材，
没有就退回行业榜单并**明说依据是行业热度**（「在榜最多」≠「你拍这个赚」，不包装）。

> 链路条与四个页面都**只读**：工作台是全员可见的，而「触发采集 / 记录观察」要 ADMIN/EDITOR。
> 写操作留在各自模块里，避免在首页开权限口子。链路条也**单独异步加载**，市场接口抖动不会让整页转圈。
>
> ⚠ 侧边栏分组顺序**等于该 group 在 `children` 里首次出现的位置**，只改 `meta.group` 字符串
> 而不挪节点，菜单会静默渲染成乱序而构建照样通过。所以 `router/index.js` 连 `children` 顺序一起重排了。

## 目录结构

```
.
├── ai-drama-backend/        后端
│   ├── drama-server/          Spring Boot 宿主：REST API / 流水线编排 / 计费域
│   ├── drama-plugin-api/      插件 SPI（19 个能力接口）
│   ├── plugins/               10 个插件：mock 三件套 + 硅基流动 + 本地能力（BGM/字幕/技术质检）
│   │                                        + 火山方舟 + 真实分发 + 市场数据源
│   │                                        + 模拟指标 + WorkBuddy 交接
│   └── docs/                  验证脚本矩阵 + 演示环境说明
└── ai-drama-frontend/       前端 Vue 3 单页应用（15 个页面）
    └── scripts/              前端侧门禁（菜单顺序 / 链路条降级）
```

## 快速开始

**环境依赖**：JDK 21、PostgreSQL 18、Node.js 22、ffmpeg

```bash
# 1) 后端：编译并启动
cd ai-drama-backend
mvn -DskipTests package
cd drama-server
java -jar target/drama-server-1.0.0.jar --server.port=8080
```

> ⚠️ **必须在 `drama-server/` 目录下启动。** 插件目录是相对**运行目录**配置的
> （`drama.plugins-dir=./plugins`），从仓库根启动会加载到 **0 个插件**，
> 症状是启动后报「缺少能力 ScriptGenerator」。

```bash
# 2) 前端
cd ai-drama-frontend
npm install
npm run dev                  # http://127.0.0.1:5173
```

数据库口令读环境变量 `DB_PASSWORD`（未设置时回落到本机开发默认值）。
ffmpeg 可用 `-Ddrama.model.ffmpeg-path=<绝对路径>` 或环境变量 `FFMPEG_PATH` 指定，
都不指定时从系统 PATH 中查找 `ffmpeg`。

### 演示账号

| 用户名 | 密码 | 角色 |
|---|---|---|
| `admin` | `admin123` | 管理员（可进管理后台） |
| `editor` | `editor123` | 编辑 |
| `reviewer` | `reviewer123` | 审核员 |

## 三个运行档位

| 档位 | 命名空间 | mock 成片 | 流水线结果 |
|---|---|---|---|
| 默认 | `public` schema | 180B 占位、**无音轨** | 跑到合成阶段**按设计失败** |
| demo | 独立 `demo` schema | ffmpeg 合成带音轨小 mp4 | 11 道工序跑满 **COMPLETED** |
| WorkBuddy | 独立 `demo` schema | 同上（视频类仍是 mock） | 7 项能力走 WorkBuddy 交接，11 道工序 **COMPLETED** |

```bash
java -jar target/drama-server-1.0.0.jar --spring.profiles.active=demo --server.port=8080
bash docs/start-workbuddy.sh          # demo schema + --drama.model.provider=workbuddy
```

> 默认档在合成阶段失败**不是 bug**：成片复验门要求产出必须有音轨，而 mock 占位文件没有。
> demo 档并没有关掉这道门，只是让 mock 真的合成一个带音轨的文件——**复验门本身没有任何特判**。

> **demo 档启动时会补齐演示数据**（`DemoDataBackfill`，全局只跑一次、不随重启叠加）：
> ① 指标回传（`mock-analytics` 插件按 projectId 派生确定性快照）；
> ② 历史项目的工序扣费回溯（依据 `task_log` 里真实记录的工序与 provider，账本恒等式不破）；
> ③ 自有发行观察样本（强制烙 `DEMO_SEED`，界面上打「演示」标签）。
> 没有这一步，数据分析 / 消费明细 / 自有观察三个页面在演示环境里**永远是白板**——见后端 README §2.13。

> WorkBuddy 档的特别之处在于：它的模型能力**没有可直连的 HTTP 端点**（走客户端 SDK + 同源校验，
> 官方禁止自建 BFF 转调），所以由插件把请求落成文件、等智能体产出后回写。
> 等不到就**显式 FAILED**，绝不静默回落 mock。详见
> [`docs/WorkBuddy交接通道.md`](ai-drama-backend/docs/WorkBuddy交接通道.md)。

> **本机 MiniMax H3（`h3-local`，预演档）**：本机自部署的 H3 权重也能当 VIDEO 工序的一个 provider，
> 但它被登记为 **「只可手动指定」** —— 不参与任何自动选型，也**不许**成为基线路由。
> 原因是实测数据而不是主观判断：**单段 15 秒中位 37.6 分钟**、输出仅 **640×360**、
> 且一条 15 秒内部由 **17 个独立片段拼接**（接缝会跳变）。它的价值是"**花 0 元先看一眼运镜/节奏对不对**"，
> 不是"替代付费平台出正式镜头"。
> 详见 [`docs/MiniMaxH3接入可行性报告.md`](ai-drama-backend/docs/MiniMaxH3接入可行性报告.md) §6.5.2。

## 文档

| 文档 | 内容 |
|---|---|
| [`ai-drama-backend/README.md`](ai-drama-backend/README.md) | 架构、19 个能力 SPI、模型层定价与智能选型、计费域、**人工干预机制**、**WorkBuddy 交接通道**、**生产复盘 §2.1–§2.13** |
| [`ai-drama-frontend/README.md`](ai-drama-frontend/README.md) | 15 个页面清单（一条龙分组）、路由守卫、中文化约定、前端侧门禁 |
| [`ai-drama-backend/docs/演示环境.md`](ai-drama-backend/docs/演示环境.md) | 三个档位（默认 / demo / WorkBuddy）起停与验证脚本用法 |
| [`ai-drama-backend/docs/WorkBuddy交接通道.md`](ai-drama-backend/docs/WorkBuddy交接通道.md) | 工序→模型全景盘点、交接通道原理、**最简测试方案** |
| [`ai-drama-backend/docs/MiniMaxH3接入可行性报告.md`](ai-drama-backend/docs/MiniMaxH3接入可行性报告.md) | 本机 MiniMax H3 的**生产级批量能力评估**（23 条产物实测）与**三层嵌套接入方案**；§6.5.2 是已落地部分 |

## 验证脚本

`ai-drama-backend/docs/` 下有一组可直接执行的验证脚本：

```bash
python docs/verify-api-sweep.py    # 前端每个 API 调用打一遍真后端
node   docs/ui-sweep.mjs           # 真浏览器逐页巡检所有路由
bash   docs/verify-demo-e2e.sh     # demo 档端到端：11 工序跑到 COMPLETED
bash   docs/verify-manual-override.sh  # 人工干预：契约/回显/覆盖/上传/续跑/撤销
bash   docs/verify-json-serialization.sh  # Json 对 record 的序列化（纯 JDK，不用起服务）
bash   docs/verify-workbuddy-bridge.sh     # WorkBuddy 交接通道 33 项（需先 start-workbuddy.sh）
bash   docs/verify-market-radar.sh         # 市场雷达 30 项：采集/落库/雷达诚实性 + 筛选必须生效
bash   docs/verify-demo-data.sh            # ★ 每个页面的核心接口都必须有数据；模拟数据必须可辨认
bash   docs/verify-model-selector.sh       # 选型器：目录不虚标 + 时延不饱和 + 闸门/apply 如实上报
bash   docs/verify-h3-local.sh             # ★ 本机 MiniMax H3「预演档」：只可手动指定 + 基线不被劫持（18 项）
bash   docs/verify-api-coverage.sh         # 全量 GET 端点逐条判定（EXPECT_PROFILE=demo 105 项 / default 99 项+6 SKIP）
bash   docs/verify-security.sh             # ★ 安全：认证/垂直越权/水平越权（剧目+分发+团队三域）/模拟支付闸门/金额服务端推导（分档跑）
bash   docs/verify-config-keys.sh          # ★ 配置可发现性（纯静态）：@Value 键必须在 application*.yml 里能查到
bash   docs/verify-config-keys.sh --self-test  # 反打：喂已知坏输入，要求"坏的抓到、好的不误报"
bash   docs/verify-api-params.sh           # ★ 参数契约（纯静态，跨仓库）：前端发的 query/body 键，后端必须声明过/读到过
bash   docs/verify-api-params.sh --self-test   # 反打：8 项，含"不带括号的 @PostMapping 不许被漏掉"
bash   docs/verify-regression-sweep.sh     # 零成本：provider=mock 串跑 10 项回归（含 ffmpeg 唯一解析 + 配置可发现性 + 参数契约）
bash   docs/verify-all.sh          # 一把梭
```

> ⚠ **档位是门禁的前置条件，不是背景信息**（详见后端 README §2.17）。
> `verify-api-coverage.sh` 与 `verify-security.sh` 都吃 `EXPECT_PROFILE=demo|default`：
> demo 档（8080）有演示播种数据，默认档（8081）没有 —— 同一个脚本、两套期望，
> **两个档都要跑**，且脚本会在结尾回显"这份绿是哪个档的绿"。
> 别把"只在一个档上绿"当成"功能好了"。

> `verify-h3-local.sh` 会**自己拉起一个 8081 专用实例**（主实例保持 demo 档），跑完自己收掉；
> 它**不触发任何生成任务**（自检只读队列）。用法与反打：
> `bash docs/verify-h3-local.sh` / `bash docs/verify-h3-local.sh --falsify`（反打必须变红）。

前端侧另有一个不依赖后端的静态门禁：

```bash
cd ai-drama-frontend && node scripts/verify-chain.mjs   # 菜单顺序即链路顺序 + 链路条降级不许谎报
```
