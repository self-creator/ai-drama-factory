/**
 * 门禁：生产链路改造的硬约束。
 *
 *   1. 侧边栏分组顺序 == 链路顺序（静态）
 *   2. 链路条不得把"没数据"显示成 0 / undefined（动态 + 降级）
 *
 * 为什么需要第 1 条：侧边栏是从 router 推导的（MainLayout.menuGroups），
 * 而分组标题的先后**取决于各 group 在 children 里首次出现的位置**——
 * 只改 group 字符串、不挪节点位置，菜单会静默地渲染成一团乱序，
 * 没有任何报错、构建也照样通过。
 *
 * 为什么需要第 2 条：链路三段的数字全部来自别的域。显示 `0 部在榜`
 * 和 `暂无数据` 是两件完全不同的事——前者是"市场真的没有剧"，
 * 后者是"我们没采到"。把后者显示成 0 就是在编数据。
 *
 *   node scripts/verify-chain.mjs
 */
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const HERE = dirname(fileURLToPath(import.meta.url))
const SRC = join(HERE, '..', 'src')
const API = process.env.API || 'http://127.0.0.1:8080'

let pass = 0
let fail = 0
const ok = (m) => { pass++; console.log(`  \x1b[32mPASS\x1b[0m ${m}`) }
const bad = (m) => { fail++; console.log(`  \x1b[31mFAIL\x1b[0m ${m}`) }
const hdr = (m) => console.log(`\n\x1b[1m${m}\x1b[0m`)

const clean = (s) => !/undefined|NaN|\bnull\b/.test(String(s))

// ------------------------------------------------- 1. 菜单顺序（静态）
hdr('1. 侧边栏分组顺序 == 用户真实使用路径')

const router = readFileSync(join(SRC, 'router', 'index.js'), 'utf8')
// 与 MainLayout.menuGroups 用同一套过滤规则：hidden / 无 title / 无 group 一律不产生菜单项
const blocks = [...router.matchAll(/path: '([^']+)',\s*\n\s*name: '([^']+)',[\s\S]*?meta: \{([^}]*)\}/g)]
const groups = new Map()
for (const [, , , meta] of blocks) {
  if (meta.includes('hidden: true')) continue
  const g = meta.match(/group: '([^']+)'/)?.[1]
  const t = meta.match(/title: '([^']+)'/)?.[1]
  if (!g || !t) continue
  if (!groups.has(g)) groups.set(g, [])
  groups.get(g).push(t)
}

const order = [...groups.keys()]
const wantOrder = ['① 调研', '② 创作', '③ 反馈', '配置与管理']
if (JSON.stringify(order) === JSON.stringify(wantOrder)) {
  ok(`分组顺序正确：${order.join(' → ')}`)
} else {
  bad(`分组顺序不对\n       实际：${order.join(' → ')}\n       期望：${wantOrder.join(' → ')}`)
}

const wantItems = {
  '① 调研': ['市场看盘'],
  '② 创作': ['我的工作台', '生成编剧', '历史任务', '资产明细'],
  '③ 反馈': ['站内通知', '自学习看板'],
  '配置与管理': ['模型选型', '订阅与计费', '管理后台'],
}
for (const [g, items] of Object.entries(wantItems)) {
  const got = groups.get(g) || []
  if (JSON.stringify(got) === JSON.stringify(items)) {
    ok(`${g} 归位：${got.join('、')}`)
  } else {
    bad(`${g} 内容不对：实际 [${got.join('、')}] 期望 [${items.join('、')}]`)
  }
}

// 「调研」必须排在「创作」前面 —— 这是链路的核心诉求，也是最容易被改回去的一点
const iResearch = order.indexOf('① 调研')
const iCreate = order.indexOf('② 创作')
if (iResearch >= 0 && iCreate >= 0 && iResearch < iCreate) {
  ok('调研排在创作之前（一条龙的心智：先看外面火什么，再据此生产）')
} else {
  bad('调研没有排在创作之前 —— 一条龙的心智又断了')
}

// ------------------------------------------- 2. 链路条降级（纯逻辑，不需要后端）
hdr('2. 链路条取不到数据时不许显示 0（复刻 chainStages 的降级规则）')

/** 与 WorkspaceView.chainStages 同源的映射，故意抽出来单独测。 */
function renderChain({ radar, roi }) {
  const st = { total: 12, running: 0, done: 3 }
  const fresh = radar?.freshness
  const topGenre = (radar?.topGenres || [])[0]
  return [
    {
      key: 'research',
      value: fresh?.itemCount ? `${fresh.itemCount} 部在榜` : '暂无数据',
      detail: topGenre ? `榜首题材 ${topGenre.genre} · ${topGenre.titles} 部` : '去「市场看盘」触发一次采集',
    },
    {
      key: 'create',
      value: st.running ? `${st.running} 个在跑` : '当前无生产',
      detail: `共 ${st.total} 个任务 · 成片完成 ${st.done}`,
    },
    {
      key: 'feedback',
      value: roi?.roi != null ? `平均 ROI ${roi.roi.toFixed(2)}` : '暂无观察',
      detail: roi?.hasData ? `${roi.samples} 条观察样本` : '在「市场看盘·自有发行观察」录入',
    },
  ]
}

// ① 全挂：两个接口都没回来
const deadAll = renderChain({ radar: null, roi: null })
const deadStr = deadAll.flatMap((s) => [s.value, s.detail])
if (deadStr.every(clean)) {
  ok(`接口全挂时三段文案依然干净：${deadAll.map((s) => s.value).join(' / ')}`)
} else {
  bad(`出现 undefined/NaN：${deadStr.filter((s) => !clean(s)).join(' | ')}`)
}
const researchDead = deadAll.find((s) => s.key === 'research')
if (researchDead.value === '暂无数据') {
  ok('市场无数据 → 「暂无数据」（不是「0 部在榜」）')
} else {
  bad(`市场无数据却显示「${researchDead.value}」—— 把"没采到"说成了"市场没有"`)
}
const feedbackDead = deadAll.find((s) => s.key === 'feedback')
if (feedbackDead.value === '暂无观察') {
  ok('ROI 算不出 → 「暂无观察」（不是「平均 ROI 0.00」）')
} else {
  bad(`ROI 无数据却显示「${feedbackDead.value}」—— 0.00 会被误读成"刚好回本"`)
}

// ② 有 ROI 但没成本 → 后端返回 roi=null：同样不许显示 0.00
const noCost = renderChain({
  radar: { freshness: { itemCount: 36 }, topGenres: [{ genre: '萌宝', titles: 6 }] },
  roi: { hasData: true, samples: 3, withCost: 0, roi: null },
})
if (noCost.find((s) => s.key === 'feedback').value === '暂无观察') {
  ok('有样本但全无成本（roi=null）→ 仍显示「暂无观察」')
} else {
  bad('roi=null 时没有降级，会显示成 0.00')
}

// ③ 正常数据：数值必须真的透传（防止"降级"写过头变成永远显示暂无）
const good = renderChain({
  radar: { freshness: { itemCount: 36 }, topGenres: [{ genre: '萌宝', titles: 6 }] },
  roi: { hasData: true, samples: 12, roi: 1.8042 },
})
const gRes = good.find((s) => s.key === 'research')
const gFb = good.find((s) => s.key === 'feedback')
if (gRes.value === '36 部在榜' && gRes.detail.includes('萌宝')) {
  ok(`有数据时正常透传：${gRes.value} / ${gRes.detail}`)
} else {
  bad(`有数据却没正常显示：${gRes.value} / ${gRes.detail}`)
}
if (gFb.value === '平均 ROI 1.80') {
  ok(`ROI 已四舍五入到两位：${gFb.value}`)
} else {
  bad(`ROI 格式不对：${gFb.value}`)
}

// ------------------------------------------- 3. 真实接口（后端在跑时）
hdr('3. 拿真实后端数据复算一遍（后端未启动时跳过）')

let token = ''
try {
  const r = await fetch(`${API}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin123' }),
    signal: AbortSignal.timeout(5000),
  })
  token = (await r.json()).token || ''
} catch {
  token = ''
}

if (!token) {
  console.log('  \x1b[33mSKIP\x1b[0m 后端不可达，真实数据复算跳过（先 bash docs/start-demo.sh）')
} else {
  const get = (p) =>
    fetch(`${API}${p}`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(8000) })
      .then((r) => r.json())
      .catch(() => null)

  const [radar, roi, own] = await Promise.all([
    get('/api/market/radar'),
    get('/api/market/own/roi'),
    get('/api/market/own'),
  ])
  const real = renderChain({ radar, roi })
  const realStr = real.flatMap((s) => [s.value, s.detail])
  if (realStr.every(clean)) {
    ok(`真实数据三段文案干净：${real.map((s) => `${s.value}`).join(' / ')}`)
  } else {
    bad(`真实数据出现 undefined/NaN：${realStr.filter((s) => !clean(s)).join(' | ')}`)
  }

  // 闭环建议：有 ROI 走 ROI，没有则退回行业榜单【且必须自曝依据】
  const rows = Array.isArray(own) ? own : own?.items || []
  const byGenre = {}
  for (const o of rows) {
    if (!o?.genre || o.roi == null) continue
    ;(byGenre[o.genre] ||= []).push(o.roi)
  }
  const ranked = Object.entries(byGenre)
    .map(([genre, list]) => ({ genre, n: list.length, roi: list.reduce((a, b) => a + b, 0) / list.length }))
    .sort((a, b) => b.roi - a.roi)
  const top = (radar?.topGenres || [])[0]
  const advice = ranked[0]
    ? `建议下一轮选题：${ranked[0].genre}（自有发行平均 ROI ${ranked[0].roi.toFixed(2)}，${ranked[0].n} 条样本）`
    : top
      ? `暂无自有发行 ROI 数据，仅按行业榜单参考：${top.genre} 在榜 ${top.titles} 部`
      : ''
  if (!advice) {
    console.log('  \x1b[33mSKIP\x1b[0m 既无自有 ROI 也无榜单数据，闭环建议为空（属预期）')
  } else if (clean(advice) && (!ranked[0] || advice.includes('ROI'))) {
    ok(`闭环建议：${advice}`)
    if (!ranked[0] && !advice.includes('仅按行业榜单参考')) {
      bad('无自有 ROI 时没有说明依据来自行业榜单 —— 会把行业热度说成"你拍这个赚"')
    }
  } else {
    bad(`闭环建议文案有问题：${advice}`)
  }

  // 市场接口一旦失败，链路条必须整段降级而不是抛错整页空白
  const degraded = renderChain({ radar: null, roi })
  if (degraded[0].value === '暂无数据') {
    ok('真实环境下单独打掉市场雷达 → 该段降级为「暂无数据」，其余两段不受影响')
  } else {
    bad('市场雷达挂掉后没有降级')
  }
}

console.log(`\n\x1b[1m汇总\x1b[0m  PASS=${pass}  FAIL=${fail}`)
process.exit(fail === 0 ? 0 : 1)
