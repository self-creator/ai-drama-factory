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
- 输出的中文可能是 GBK，必要时用 python 转码。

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
| `docs/verify-plan-grant-once.sh` | 套餐首赠幂等 + 注册期初积分入账本 |
| `docs/verify-frontend-e2e.sh` | 默认档 68 项（含"复验门正确拒绝无声成片"） |
| `docs/verify-all.sh` | 一把梭 |
- 真浏览器脚本需 `NODE_PATH=<node_modules>` 前缀。

## 核心业务不变量（改代码别破坏）
1. **余额变动必须落 `billing_credit_txn`**，否则 `GET /api/credits` 的 `balanced` 会变 false。
   注册赠送、管理后台建号、套餐首赠、充值、阶段扣费——全都要走 `CreditService`。
2. **套餐首赠「每用户 × 每套餐」只发一次**，判据是账本里有没有该套餐的 `PLAN_GRANT` 流水
   （不是订阅表标志位，订阅行会被 CANCELLED 替换而流水不会）。
   反复订阅同一套餐不该涨余额；「已是当前套餐」的重复提交是 no-op。
3. **默认档 mock 成片无音轨 ⇒ COMPOSE 明确失败是正确行为**（README:370 §1.1 复验门）。
   demo 档不是关掉这道门，而是让 mock 真的 ffmpeg 合成带音轨的 mp4。**门本身没有特判**。
4. **插件 jar 由构建自动刷新**：7 个插件 pom 各带 `maven-resources-plugin:copy-resources`
   （`overwrite=true`）拷到 `drama-server/plugins/`。改插件代码后**必须重新 `mvn package`**，
   否则宿主加载旧包（症状：改了代码完全没生效）。
5. **探产物必须 `ffmpeg -loglevel info`**：`Duration`/`Audio:` 是 info 级，用 `error` 会全部丢失。

## 写验证脚本的硬要求
- **每条断言都必须有失败分支**。只写 `if ... then ok` 的软断言比没有断言更危险——
  它让"检查根本没生效"看起来像"检查通过了"（踩过一次：`"synth":true` 永远不成立，
  因为后端 DTO 不透出 meta 字段）。
- 取 id 别用贪婪 `sed 's/.*"id":"\([^"]*\)".*/\1/'`（会吃到嵌套对象里的 id）；
  用 `grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4`。
- 回放类脚本必须**幂等**（没有删除接口的资源要先 GET 判断）。

## 环境档位
- **默认档**：PG `public` schema + `./data/`，mock 成片 180B 无音轨。
- **demo 档**（`--spring.profiles.active=demo`）：PG `demo` schema + `./data-demo/`，
  mock 合成带音轨 mp4 ⇒ 11 工序跑到 COMPLETED。配置见 `application-demo.yml`。
  重置：`DROP SCHEMA demo CASCADE;` + 删 `drama-server/data-demo/`。

## Git 仓库与远程备份
- **仓库根是 `D:/project/code`（不是 `ai-drama-backend/`）**：前端在平级的 `../ai-drama-frontend`，
  一个仓库同时管住前后端。首次提交 262 文件 / 28882 行 / 1.06 MB 纯源码。
- 仓库级配置已写死：`core.quotepath=false`（中文文件名正常显示）、`core.autocrlf=false`
  （**否则 `docs/*.sh` 被转成 CRLF 后跑不起来**）。
- 忽略清单：`.tools/`(317MB 工具包)、`**/target/`、`node_modules/`、`data/`、`data-demo/`、
  `drama-server/plugins/`(构建产物)、`PG密码.txt`、`apache-maven-3.9.16/`、`repository/`、`cordis4j/`。
- **推 GitHub 前必须先配**（否则报 `CRYPT_E_NO_REVOCATION_CHECK`）：
  `git config http.sslBackend schannel && git config http.schannelCheckRevoke false`，
  `http.sslVerify` 保持 true。**前提是 Steam++ 在运行**——它占 80/443 做反代，
  hosts 劫持块由它维护，**不要删**（删了它自己写回，且没它反代 GitHub 反而完全不通）。
- `application.yml` 的库口令已改为 `${DB_PASSWORD:Pg735415@dsoft}`。

## .gitignore 铁律
- **.gitignore 不支持行尾注释**：写成 `path/   # 说明` 会把整行（含注释）当作匹配模式，
  **静默漏文件**。注释必须独占一行。（踩过：7 个插件 jar 因此漏进暂存区。）
