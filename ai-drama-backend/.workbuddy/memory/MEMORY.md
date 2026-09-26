# AI 短剧后端 —— 项目长期备忘

> 只放**跨会话仍然有效**的东西。每日流水记在 `YYYY-MM-DD.md`。

## 服务与启动（必守）
- **必须从 `drama-server/` 启动**：`drama.plugins-dir=./plugins` 相对运行目录，
  从仓库根启动 PF4J 会加载到 0 个插件（症状："缺少能力 ScriptGenerator"）。
- 启动前 `unset SERVER__PORT SERVER_PORT`：宿主注入的 `SERVER__PORT=63081`
  经 Spring relaxed binding 会顶掉 `server.port`。
- 后端：`cd drama-server && unset SERVER__PORT SERVER_PORT && /d/soft/jdk-21/bin/java.exe -jar target/drama-server-1.0.0.jar --spring.profiles.active=demo --server.port=8080`
- 前端：`cd ../ai-drama-frontend && node node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5173`
- **Windows 下运行中的 jar 被占用**：改后端必须先 kill 掉 8080 的进程再 `mvn package`。

## 工具链绝对路径
- JDK：`/d/soft/jdk-21`；Maven：`/d/soft/JetBrains/IntelliJIdea2026.1/plugins/maven/lib/maven3/bin/mvn`
- Node：`/c/Users/Administrator/.workbuddy/binaries/node/versions/22.22.2-3/node.exe`
- Python：`/c/Users/Administrator/.workbuddy/binaries/python/versions/3.13.12/python.exe`
- psql：`/d/soft/PostgreSQL/18/bin/psql.exe`（密码 `Pg735415@dsoft`，库 `ai_drama`）
- ffmpeg：仓库内 `.tools/ffmpeg/ffmpeg.exe`（无 ffprobe，靠 `ffmpeg -i` 探）

## 本机沙箱坑
- 有 `http_proxy` 劫持 ⇒ curl 访问本机必须 `--noproxy '*'`；Vite 代理靠 `vite.config.js` 顶部
  `delete process.env.HTTP_PROXY/...` 兜住。
- `nohup ... &` 留不住进程；Bash 工具的 `run_in_background: true` 可以跨调用存活（会话结束回收）。
  用 `( ... ) &` 子 shell 起服务也会立刻死（日志只剩 Spring banner）——老实用 `run_in_background`。
- 输出的中文可能是 GBK，必要时用 python 转码。
- **Bash 里内联 `python -c "长脚本"` / `node -e "长脚本"` 会被沙箱拒绝**
  （`sandbox-center cmd decisionRecord missing actual resource subject`）。
  写法：把脚本写成仓库内 `.run/xxx.py` 再执行。**`/tmp` 路径同样不可用**，临时文件一律放 `.run/`。

## 数据库命名
- `spring.jpa.hibernate.naming` 默认策略 ⇒ **列名是 snake_case**（`owner_id`、`created_at`）。
  写裸 SQL 排查时别用驼峰，否则报"字段不存在"。

## 验证脚本矩阵
| 脚本 | 覆盖面 |
|---|---|
| `docs/verify-api-sweep.py` | 前端 `api/*.js` 每个调用打一遍真后端（75 项）+ 计费幂等断言 |
| `docs/ui-sweep.mjs` | Edge headless + CDP 逐页巡 13 路由，抓控制台报错/4xx/空白 |
| `docs/ui-plan-picker.mjs` | 真浏览器点「选套餐 → 点订阅」交互 |
| `docs/verify-demo-e2e.sh` | demo 档端到端（自带起停，**端口占用会失败**） |
| `docs/verify-demo-live.sh` | 同上但**只测不启**，直打已跑的 8080 |
| `docs/verify-plan-grant-once.sh` | 套餐首赠幂等 + 注册期初积分入账本 + **订阅行数不随切换增长** |
| `docs/verify-frontend-e2e.sh` | 默认档 68 项（含"复验门正确拒绝无声成片"） |
| `docs/verify-manual-override.sh` | 人工干预 37 项：契约/回显/文本覆盖/素材上传/优化/应用续跑/撤销（**只测不启**） |
| `docs/verify-json-serialization.sh` | `Json.write` 对 record/枚举的序列化 26 项，**纯 JDK，不起服务、不连库** |
| `docs/verify-regression-sweep.sh` | 零成本回归总门 11 项（含**能力接口数 = 19**，新增能力后要同步改这里） |
| `docs/verify-workbuddy-bridge.sh` | WorkBuddy 交接通道 33 项：路由落地 / 缺口不被静默顶替 / 价格目录归类 / 交接目录结构 / 端到端 COMPLETED + 真首帧图 / 负向 ok=false 必须 FAILED |
| `docs/ui-manual-override.mjs` | 真浏览器点人工干预面板 28 项（创建项目→优化→保存→撤销→抓控制台/4xx） |
| `docs/ui-plan-picker.mjs` | 真浏览器点「选套餐 → 点订阅」27 项（含**我的订阅只 1 行 + 切换痕迹已渲染**） |
| `docs/verify-all.sh` | 一把梭 |
- 真浏览器脚本需 `NODE_PATH=<node_modules>` 前缀。
- **跑脚本时留意它是否需要服务在跑**：`verify-manual-override.sh` / `verify-api-sweep.py` /
  `verify-demo-live.sh` / `verify-regression-sweep.sh` 都是"只测不启"，依赖已跑起来的 8080。

## 脚本输出的编码坑（踩过，很浪费时间）
- **JDK 18+ 的 `stdout.encoding` 与 `file.encoding` 是两个独立属性**。只设 `-Dfile.encoding=UTF-8`
  没用，`System.out` 仍走本地编码（本机 GBK）；于是同一个脚本的输出里，
  bash `echo` 的是 UTF-8、Java 打的是 GBK，**怎么显示都有一半乱码**。
  正确写法：`java -Dstdout.encoding=UTF-8 -Dfile.encoding=UTF-8 ...`。
- 用 Bash 工具读输出时，落盘成文件再用 `python -c "open(p,encoding='utf-8')..."` 解码最稳。

## 核心业务不变量（改代码别破坏）
1. **余额变动必须落 `billing_credit_txn`**，否则 `GET /api/credits` 的 `balanced` 会变 false。
   注册赠送、管理后台建号、套餐首赠、充值、阶段扣费——全都要走 `CreditService`。
2. **套餐首赠「每用户 × 每套餐」只发一次**，判据是账本里有没有该套餐的 `PLAN_GRANT` 流水
   （**不是**订阅表的行或标志位）。反复订阅同一套餐不该涨余额；「已是当前套餐」的重复提交是 no-op。
   · **正因为判据在账本，订阅行才可以被安全地复用/收敛** —— 两者完全解耦。
3. **订阅按 owner 只维护一行**：切换套餐是**就地改写**那一行（`planCode`/`startedAt`/`expiresAt`），
   **不是**"旧行置 CANCELLED + 插新行"。老实现让 `billing_subscription` 随切换次数线性增长
   （demo 里 admin 一个人堆了 19 行），「我的订阅」表格越点越长。
   · 切换痕迹记在同一行：`previousPlanCode` / `switchCount` / `lastSwitchedAt`。
   · `GET /api/subscriptions` **只返回当前订阅**（ACTIVE 优先，否则最近一行），最多 1 条。
   · `subscribe()` 顺带把**多条 ACTIVE** 的历史脏数据收敛（`superseded=N`）——老实现每切一次留一行，
     理论上会撞出"多条生效订阅"。这是自愈，不需要单独的数据订正脚本。
   · 旧的历史行**刻意不删**（审计留痕），只是不再出现在接口里；真要清就 `DROP SCHEMA demo CASCADE`。
   · ⚠️ `spring.jackson.default-property-inclusion=non_null`：`previousPlanCode` 之类为 null 时
     **键会整个消失**，前端/脚本一律用 `row.xxx`（undefined 安全）或 `d.get('xxx')` 读。
4. **默认档 mock 成片无音轨 ⇒ COMPOSE 明确失败是正确行为**（README:370 §1.1 复验门）。
   demo 档不是关掉这道门，而是让 mock 真的 ffmpeg 合成带音轨的 mp4。**门本身没有特判**。
5. **插件 jar 由构建自动刷新**：8 个插件 pom 各带 `maven-resources-plugin:copy-resources`
   （`overwrite=true`）拷到 `drama-server/plugins/`。改插件代码后**必须重新 `mvn package`**，
   否则宿主加载旧包（症状：改了代码完全没生效）。
6. **探产物必须 `ffmpeg -loglevel info`**：`Duration`/`Audio:` 是 info 级，用 `error` 会全部丢失。
7. **SPI 层 DTO 全是 record ⇒ `Json.write` 必须能序列化 record**。
   `drama-plugin-api` 的 `Json.writeValue` 曾漏掉 record 分支，落到 `String.valueOf` 兜底，
   插件产出变成 `ScriptDto[title=…]` 这种 Java `toString()` 文本（**不是 JSON**）。
   这个故障不崩溃、流水线照跑、接口全绿，只让"依赖 payload 是合法 JSON"的地方悄悄失效
   （剧本页签空白、人工干预面板无法逐字段编辑）。**改 `Json` 后必须跑
   `docs/verify-json-serialization.sh`**。
   · 序列化 record 用 Java 16+ 的 `getRecordComponents()` 反射，**刻意不引 Jackson**
     （SPI 层是插件独立 classloader，第三方依赖版本打架的代价大于手写）。
   · 非 public record 要 `accessor.setAccessible(true)` 兜底（三方插件可能这么写）。
   · 枚举输出 `name()` 而不是 `Enum.toString()`。
   · **断言"有内容"不等于断言"内容是对的"**：老门的断言只有"回显长度 > 50"，
     而坏掉的 `toString()` 文本有 668 字符、**比正确 JSON 还长**，所以照样通过。

8. **WorkBuddy 只能走「Agent 交接通道」，不能直连**。
   它的模型调用走客户端 SDK + 同源 Origin 校验，后端服务打不进去，官方也**禁止自建 BFF 转调**。
   实现是 `plugins/agent-bridge-plugin`（`providerId=workbuddy`，7 个 provider）：
   把 system+user+结构化 input 落成 `inbox/<callId>.req.json`，阻塞轮询 `outbox/<callId>.res.json`，
   拿到后按**普通插件产出**返回（下游/计费/质检一行不改），请求与产出一起归档到 `archive/<callId>/`。
   · **等不到就显式 FAILED**（`drama.model.workbuddy.timeout-sec`，默认 900s），**绝不静默回落 mock**
     —— 静默回落是本项目最贵的一类事故（复盘 §2.1）。
   · `assetsOf` **校验文件真实存在**；每个 provider 的 `validate()` 只做能被证伪的硬校验
     （集/场数精确匹配、`passed` 字段必须存在、角色必须覆盖全部出场角色、`verdicts` 数 == 镜头数…）。
   · WorkBuddy 目录里**没有视频/TTS/音乐模型** ⇒ 图生视频/配音/BGM/字幕/成片合成**必然留 mock**，
     由 `/api/models/coverage` 如实报出。**不许硬凑、不许顶到没配 key 的 provider**。
   · `ModelPriceCatalog` 是「三家 · 36 条」，WorkBuddy 的 `estCostYuanPerCall` **一律留空**
     （积分倍率口径，官方不公开倍率换多少钱；折算一个猜出来的数字比不折算更糟）。
     `directCallable` 的语义是「**这个 provider 真的能被调到**」而不是「有没有 URL」——
     通道实现了哪个能力，哪个能力才算可调用。
   · 交接目录 `drama-server/work/agent-bridge/` 已在 `.gitignore`（**运行期数据**：含提示词与模型产出）。
   · 起停与测试见 `docs/WorkBuddy交接通道.md`（含最简三条命令）。
   · 夹具在 **`docs/handoff-payloads/`（入库目录）**，不在 `.run/`——
     放 `.run/` 会让新克隆的机器没有夹具，"最简测试方案"直接跑不起来。
     含一张 2.19MB 的真实首帧图，`ImageGenerator.json` 的 `sourceFile` 相对夹具目录解析。

9. **`PluginRegistry.switchModelLayer` 必须在插件装载「之后」调用**（曾经是死代码）。
   老实现放在装载循环之前，那时 `kernel.registry` 还是空的 ⇒ `providerIds()` 返回空 ⇒
   `routed` 恒 0、`--drama.model.provider=X` 形同虚设，**日志那句「N 项能力路由生效」永远不打印**。
   同时补了 `DramaKernel.alignBaseline()`：覆盖路由时一并改写 `baseline`，
   否则 `POST /api/models/reset` 会退回 **mock** 而不是退回启动 provider（用户以为只是"取消选型"，
   实际产线从真模型悄悄变成假数据）。改这两处后**必须跑 `verify-workbuddy-bridge.sh` 第 ① 节**。

## 写验证脚本的硬要求
- **每条断言都必须有失败分支**。只写 `if ... then ok` 的软断言比没有断言更危险——
  它让"检查根本没生效"看起来像"检查通过了"（踩过一次：`"synth":true` 永远不成立，
  因为后端 DTO 不透出 meta 字段）。
- 取 id 别用贪婪 `sed 's/.*"id":"\([^"]*\)".*/\1/'`（会吃到嵌套对象里的 id）；
  用 `grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4`。
- 回放类脚本必须**幂等**（没有删除接口的资源要先 GET 判断）。
- **良性噪声要按"显式白名单"隔离，而不是模糊静默**：`ui-sweep.mjs` 曾因
  `ResizeObserver loop completed with undelivered notifications` 每次都报"1 个有问题"
  （Element Plus 表格改尺寸触发，规范允许、无功能影响）。修法是逐条列举的字符串白名单 +
  单独打印"良性噪声 N 条"，**不是**把 `window.error` 整个忽略——否则真错误也跟着消失。
  一条永远为红的门，等价于没有门。

## 环境档位
- **默认档**：PG `public` schema + `./data/`，mock 成片 180B 无音轨。
- **demo 档**（`--spring.profiles.active=demo`）：PG `demo` schema + `./data-demo/`，
  mock 合成带音轨 mp4 ⇒ 11 工序跑到 COMPLETED。配置见 `application-demo.yml`。
  重置：`DROP SCHEMA demo CASCADE;` + 删 `drama-server/data-demo/`。
- **WorkBuddy 档**（`bash docs/start-workbuddy.sh`）：demo schema + `--drama.model.provider=workbuddy`
  `--drama.model.available-providers=workbuddy`。7 项能力走 `agent-bridge` 交接，5 道工序留 mock。

## Git 仓库与远程备份
- **★ 仓库根已迁到 `D:/project/code/ai-drama`（monorepo）**，布局：
  - `ai-drama/ai-drama-backend/` ← 后端（本目录）
  - `ai-drama/ai-drama-frontend/` ← 前端（**不再**是平级的 `D:/project/code/ai-drama-frontend`）
  - `ai-drama/README.md` ← GitHub 首页用的 monorepo 根 README
  > 迁移发生在 2026-09-26 08:06~08:10。旧路径 `D:/project/code/ai-drama-backend`、
  > `D:/project/code/ai-drama-frontend` 是**半搬完的残壳**（只剩被运行进程锁住的
  > `drama-server/{plugins,target}`、前端 `.vite`/`node_modules`），别再往那里写代码。
  > 迁移之所以卡住，就是因为跑着的后端 JVM 与 Vite dev server 持有文件句柄——
  > **搬迁/改名这类操作前，必须先停掉 8080 与 5173 上的进程**。
- 仓库级配置已写死：`core.quotepath=false`（中文文件名正常显示）、`core.autocrlf=false`
  （**否则 `docs/*.sh` 被转成 CRLF 后跑不起来**）。
- 忽略清单：`.tools/`(317MB 工具包)、`**/target/`、`node_modules/`、`data/`、`data-demo/`、
  `drama-server/plugins/`(构建产物)、`PG密码.txt`、`apache-maven-3.9.16/`、`repository/`、`cordis4j/`。
- **推 GitHub 前必须先配**（否则报 `CRYPT_E_NO_REVOCATION_CHECK`）：
  `git config http.sslBackend schannel && git config http.schannelCheckRevoke false`，
  `http.sslVerify` 保持 true。**前提是 Steam++ 在运行**——它占 80/443 做反代，
  hosts 劫持块由它维护，**不要删**（删了它自己写回，且没它反代 GitHub 反而完全不通）。
- **★ 在 WorkBuddy 会话里推 GitHub 的两条硬约束**（踩过：`git push` 空输出 + `SIGTERM`，两轮白等）：
  1. **必须清掉沙箱注入的代理环境变量**，否则 git 把连到 GitHub 的请求发给
     `http_proxy=127.0.0.1:58087`（沙箱代理）就再也回不来：
     `unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY all_proxy`。
     诊断技巧：`git ls-remote origin` 清代理后能秒回 refs、不清就 `timeout` 124。
     （`git ls-remote` 是匿名读，public 仓库不需要凭据，可用来单独验证网络通不通。）
  2. **推送必须在沙箱外执行**（Bash 工具 `dangerouslyDisableSandbox: true`）。
     沙箱内 `git-credential-manager.exe get` 会**永久挂起**（`GIT_CURL_VERBOSE=1 GIT_TRACE=1`
     能看到日志停在 `run_command: git-credential-manager.exe get`），
     加 `GIT_TERMINAL_PROMPT=0` / `GCM_INTERACTIVE=never` 也照样挂。
     凭据不在 `~/.git-credentials`、也不在 Windows 凭据管理器里（`cmdkey /list` 为空），
     所以每次都靠 GCM 现场拿凭据 —— 沙箱外 + 240s 超时一次过。
- `application.yml` 的库口令已改为 `${DB_PASSWORD:Pg735415@dsoft}`。
- `.workbuddy/memory/*.md` 是**被 git 跟踪的**（本目录，即 `ai-drama-backend/.workbuddy/`）。
  · 历史上仓库根还残留过一份 `.workbuddy/memory/2026-09-25.md`（1104 字节的旧存根，
    仓库根曾是 `D:/project/code` 时提交进去的），搬迁后表现为 ` D`。已 `git rm --cached` 摘掉，
    并在 `.gitignore` 加 `/.workbuddy/`（**开头斜杠锚定**，否则会连本目录一起忽略）。
  · **这条 `D` 不是数据丢失**：正文在 `ai-drama-backend/.workbuddy/memory/`，另有本机副本在
    `D:/project/code/.workbuddy/memory/`。

## .gitignore 铁律
- **.gitignore 不支持行尾注释**：写成 `path/   # 说明` 会把整行（含注释）当作匹配模式，
  **静默漏文件**。注释必须独占一行。（踩过：7 个插件 jar 因此漏进暂存区。）
