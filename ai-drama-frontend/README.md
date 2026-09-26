# AI 短剧工厂 · 前端

Vue 3 + Vite 5 + Element Plus 的前台工程，覆盖后端 15 个控制器 / 约 60 个接口。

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
  api/            # 11 个模块，逐一对应后端控制器
  components/     # PageHeader 等通用件
  layouts/        # MainLayout（侧栏 + 顶栏 + keep-alive）
  router/         # 路由表 + 守卫（会话恢复 / 登录态 / admin 权限）；meta.group 决定菜单分组
  stores/         # pinia：user、notification
  utils/          # http(axios) / format / constants（含 STAGES 与各标签映射）
  views/          # 15 个页面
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
| `PROJECT_STATUS_LABELS` / `STAGE` 等 | `utils/constants.js` | 状态与工序名 |

**刻意保留英文的只有三类**：模型 id（`Qwen/Qwen3-8B`）、插件 ID、命令行参数名（`--drama.model.provider`）
—— 它们是标识符/参数名，不是展示名。

> ⚠ 能力枚举是**驼峰**（`ImageGenerator`），不是大写下划线 —— 写 `IMAGE_GEN` 会被后端静默丢弃。
> 管理后台的「费率」弹窗因此从手输框改成了下拉，杜绝这类手写错误。

## 页面清单（15）

侧边栏**按一条龙链路分组**，而不是按后端模块分组 —— 顺序本身就是给用户的心智模型
（调研 → 创作 → 发布 → 反馈）：

| 分组 | 路由 | 说明 |
| --- | --- | --- |
| **① 调研** | `/market` | 市场看盘：行业热榜 / 题材分布 / 获利窗口 / 自有发行观察 |
| **② 创作** | `/workspace` `/dramas` `/dramas/:id` | 工作台（含四段式链路条）；剧目列表；详情含 11 工序步骤条 + 4 Tab |
| **③ 发布** | `/distributions` `/accounts` | 排期单 + 平台矩阵；矩阵账号绑定 |
| **④ 反馈** | `/analytics` `/notifications` | 累计指标/趋势/流失/平台拆分；站内通知 |
| 配置与管理 | `/models` `/billing` `/team` `/admin` | 覆盖度告警与智能选型；套餐订阅与积分账本；团队与邀请码；用户/套餐/费率 CRUD + 内核健康 |

> ⚠ **菜单分组顺序 = 该 group 在 `router/index.js` 的 `children` 里首次出现的位置**，
> 只改 `meta.group` 字符串而不挪节点，菜单会**静默渲染成乱序**、构建照样通过。
> `scripts/verify-chain.mjs` 有断言守住「① 调研 必须排在 ② 创作 前面」。

### 工作台的「四段式链路条」

统计卡片下方、剧集主体上方，把四个环节的关键数字并排摊开：
在榜题材（①）· 生产中项目（②）· 已发布条数（③）· 平均 ROI（④），
末尾一行是**闭环建议**（有自有 ROI 按 ROI 推题材，没有则退回行业榜单并**明说依据是行业热度**）。

两条降级纪律：

1. **拿不到数据显示「暂无数据」而不是 0** —— 「0 部在榜」是市场真没有，「暂无数据」是我们没采到，两回事；
2. **`loadChain()` 不进 `load()` 的 `Promise.all`** —— 它横跨市场/工作台/分发三个域，一个接口抖动不该让整页转圈。

## 三个必须遵守的前端坑（来自后端复盘 §3.2 / §3.3 / §3.4）

1. **§3.2 —— 后端不返回 stages，前端必须在本地补齐 11 道工序。**
   `DramaDetail.vue` 用 `STAGES`（`utils/constants.js`）配合 `currentStage` / `lastCompletedStage`
   自行推导 `activeStep` 与 `stageStatus`，不能等后端给完整数组。

2. **§3.3 —— 平台清单按 `platformId` 作 key 去重。**
   同一平台可能由多个插件实现（providers 多个），下拉里不能出现两个"抖音"。

3. **§3.4 —— 排队时间必须展示给用户。**
   `formatWaiting()` 把已等待毫秒转成"X 分 Y 秒"，在详情页以 `el-alert` 常驻。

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
