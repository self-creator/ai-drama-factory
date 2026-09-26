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

## 目录结构

```
.
├── ai-drama-backend/        后端
│   ├── drama-server/          Spring Boot 宿主：REST API / 流水线编排 / 计费域
│   ├── drama-plugin-api/      插件 SPI（19 个能力接口）
│   ├── plugins/               9 个插件：mock 三件套 + 硅基流动 + 本地能力（BGM/字幕/技术质检）
│   │                                       + 火山方舟 + 市场数据源 + WorkBuddy 交接
│   └── docs/                  验证脚本矩阵 + 演示环境说明
└── ai-drama-frontend/       前端 Vue 3 单页应用（15 个页面）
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

> WorkBuddy 档的特别之处在于：它的模型能力**没有可直连的 HTTP 端点**（走客户端 SDK + 同源校验，
> 官方禁止自建 BFF 转调），所以由插件把请求落成文件、等智能体产出后回写。
> 等不到就**显式 FAILED**，绝不静默回落 mock。详见
> [`docs/WorkBuddy交接通道.md`](ai-drama-backend/docs/WorkBuddy交接通道.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [`ai-drama-backend/README.md`](ai-drama-backend/README.md) | 架构、19 个能力 SPI、模型层定价与智能选型、计费域、**人工干预机制**、**WorkBuddy 交接通道** |
| [`ai-drama-frontend/README.md`](ai-drama-frontend/README.md) | 15 个页面清单、路由守卫、前端约定 |
| [`ai-drama-backend/docs/演示环境.md`](ai-drama-backend/docs/演示环境.md) | 三个档位（默认 / demo / WorkBuddy）起停与验证脚本用法 |
| [`ai-drama-backend/docs/WorkBuddy交接通道.md`](ai-drama-backend/docs/WorkBuddy交接通道.md) | 工序→模型全景盘点、交接通道原理、**最简测试方案** |

## 验证脚本

`ai-drama-backend/docs/` 下有一组可直接执行的验证脚本：

```bash
python docs/verify-api-sweep.py    # 前端每个 API 调用打一遍真后端
node   docs/ui-sweep.mjs           # 真浏览器逐页巡检所有路由
bash   docs/verify-demo-e2e.sh     # demo 档端到端：11 工序跑到 COMPLETED
bash   docs/verify-manual-override.sh  # 人工干预：契约/回显/覆盖/上传/续跑/撤销
bash   docs/verify-json-serialization.sh  # Json 对 record 的序列化（纯 JDK，不用起服务）
bash   docs/verify-workbuddy-bridge.sh     # WorkBuddy 交接通道 33 项（需先 start-workbuddy.sh）
bash   docs/verify-all.sh          # 一把梭
```
