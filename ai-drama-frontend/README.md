# AI 短剧工厂 · 前端

Vue 3 + Vite 5 + Element Plus 的前台工程，覆盖后端 8 个控制器 / 约 40 个接口。

## 快速开始

```bash
npm install
npm run dev        # http://127.0.0.1:5173
npm run build      # 产物在 dist/
```

后端需先启动在 `127.0.0.1:8080`。开发态由 Vite 代理 `/api` 转发。

### 演示账号

| 用户名 | 密码 | 角色 |
| --- | --- | --- |
| admin | admin123 | ADMIN（可见管理后台） |
| editor | editor123 | EDITOR |
| reviewer | reviewer123 | REVIEWER |

## 工程结构

```
src/
  api/            # 8 个模块，逐一对应后端控制器
  components/     # PageHeader 通用件
  layouts/        # MainLayout（侧栏 + 顶栏）
  router/         # 路由表 + 守卫（会话恢复 / 登录态 / admin 权限）；meta.group 决定菜单分组
  stores/         # pinia：user、notification
  utils/          # http(axios) / format / constants（能力名、平台名、角色等标签映射）/ novelDirectStatus（任务状态）
  views/          # 9 个页面
scripts/
  verify-chain.mjs  # 前端侧门禁：菜单顺序即链路顺序 + 链路条降级不许谎报
```

## 展示名一律中文化（标识符除外）

界面上所有**给人看的名词**都必须是中文：能力名、平台名、状态名、路由/阶段名、分组名。
后端返回的 id 是稳定标识符，**只改渲染层、不改请求参数**：

| 映射 | 位置 | 例 |
| --- | --- | --- |
| `CAPABILITY_LABELS` / `capabilityLabel()` | `utils/constants.js` | `ImageGenerator` → 文生图（首帧） |
| `PROVIDER_LABELS` / `providerLabel()` | `utils/constants.js` | `silflow` → 硅基流动、`workbuddy` → WorkBuddy 智能体 |
| `STATUS_TEXT` / `statusTextOf()` | `utils/novelDirectStatus.js` | `SCREENPLAY_RUNNING` → AI 编剧中 |

**刻意保留英文的只有三类**：模型 id（`Qwen/Qwen3-8B`）、插件 ID、命令行参数名（`--drama.model.provider`）
—— 它们是标识符/参数名，不是展示名。

> ⚠ 能力枚举是**驼峰**（`ImageGenerator`），不是大写下划线 —— 写 `IMAGE_GEN` 会被后端静默丢弃。
> 管理后台的「费率」弹窗因此从手输框改成了下拉，杜绝这类手写错误。

## 页面清单（9）

侧边栏**按用户真实使用路径分组**，而不是按后端模块分组 —— 顺序本身就是给用户的心智模型
（调研 → 创作 → 反馈）：

| 分组 | 路由 | 说明 |
| --- | --- | --- |
| **① 调研** | `/market` | 市场看盘：行业热榜 / 题材分布 / 获利窗口 / 自有发行观察 |
| **② 创作** | `/workspace` | 我的工作台：任务统计 + 三段式链路条 + 最近任务 + 套餐配额 |
| | `/novel-direct` | 生成编剧：粘贴小说 → 编剧 → 分镜 → 素材 → 出片（5 步） |
| | `/novel-history` | 历史任务：全部「小说直通」任务台账，点行进资产/流程 |
| | `/novel-assets` | 资产明细：台词/分镜 JSON/角色/场景/分镜视频/成片 |
| **③ 反馈** | `/notifications` | 站内通知 |
| 配置与管理 | `/models` | 模型选型：覆盖度告警与智能选型 |
| | `/billing` | 订阅与计费：套餐订阅与积分账本 |
| | `/admin` | 管理后台：用户/套餐/费率 CRUD + 内核健康（仅 ADMIN） |

> ⚠ **菜单分组顺序 = 该 group 在 `router/index.js` 的 `children` 里首次出现的位置**，
> 只改 `meta.group` 字符串而不挪节点，菜单会**静默渲染成乱序**、构建照样通过。
> `scripts/verify-chain.mjs` 有断言守住「① 调研 必须排在 ② 创作 前面」。

### 工作台的「三段式链路条」

统计卡片下方、任务主体上方，把三个环节的关键数字并排摊开：
在榜题材（①）· 任务生产（②）· 平均 ROI（③），
末尾一行是**闭环建议**（有自有 ROI 按 ROI 推题材，没有则退回行业榜单并**明说依据是行业热度**）。

两条降级纪律：

1. **拿不到数据显示「暂无数据」而不是 0** —— 「0 部在榜」是市场真没有，「暂无数据」是我们没采到，两回事；
2. **`loadChain()` 不进 `load()` 的 `Promise.all`** —— 它横跨市场/工作台两个域，一个接口抖动不该让整页转圈。

## 两处环境适配（本机特有，已写进代码）

- **Vite 代理要绕宿主代理。** `vite.config.js` 顶部显式 `delete process.env.HTTP_PROXY` 等四个变量：
  宿主注入了 `HTTP_PROXY`，Vite 的 http-proxy 会把发往 `127.0.0.1:8080` 的请求也塞进代理，
  代理解析不了该主机名 ⇒ 502 `upstream connect failed: 不知道这样的主机 (os error 11001)`。
- **代理目标用 IP 不用 localhost。** 某些环境 `localhost` 解析到 IPv6 `::1`，
  而后端 `server.address=127.0.0.1` 只绑 v4，会 ECONNREFUSED。

## 鉴权约定

- token 存 `localStorage`，key = `drama_token`
- 请求头 `Authorization: Bearer <token>`
- `http.js` 响应拦截统一解包 `resp.data`；401 清 token 跳登录；支持 `config.silent` 静默（用于会话恢复）
- 后端错误响应体：`{ error, message, hint, status }`
