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
  router/         # 路由表 + 守卫（会话恢复 / 登录态 / admin 权限）
  stores/         # pinia：user、notification
  utils/          # http(axios) / format / constants
  views/          # 15 个页面
```

## 页面清单（15）

| 分组 | 路由 | 说明 |
| --- | --- | --- |
| 总览 | `/workspace` | 工作台：统计、套餐配额、动态时间轴 |
| 生产 | `/dramas` `/dramas/:id` | 剧目列表；详情含 11 工序步骤条 + 4 Tab |
| 模型 | `/models` | 覆盖度告警、价格目录、智能选型、管理操作 |
| 分发 | `/distributions` `/accounts` | 排期单 + 平台矩阵；矩阵账号绑定 |
| 数据 | `/analytics` `/market` | 累计指标/趋势/流失/平台拆分；热榜与题材 |
| 商业化 | `/billing` | 套餐订阅、积分账本、消费明细、充值 |
| 协作 | `/team` `/notifications` | 团队与邀请码；站内通知 |
| 系统 | `/admin` | 用户/套餐/费率/团队 CRUD + 内核健康 |

## 三个必须遵守的前端坑（来自 README）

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
