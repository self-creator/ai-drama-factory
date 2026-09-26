/**
 * 订阅页交互回归 —— 用真浏览器**点**一遍「选套餐 → 点订阅」的新交互。
 *
 * 与 ui-sweep.mjs 的区别：那个只负责"页面能打开、不报错"，本脚本要验证**交互是否真的好用**：
 *   1. 套餐卡片是否可点选（点击后卡片进入 selected 态、底部操作条跟着变）
 *   2. 底部「订阅」按钮文案是否随所选套餐变化
 *   3. 点订阅是否弹出确认框、确认框是否说清了"本次是否发放赠送积分"
 *   4. 确认后是否真的成功、是否给出正确的成功/提示文案
 *   5. 全程有无控制台报错、有无 4xx
 *
 * 用法： node docs/ui-plan-picker.mjs [--app http://127.0.0.1:5173]
 */
import { spawn } from 'node:child_process'
import { mkdtempSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const argOf = (k, d) => { const i = argv.indexOf(k); return i >= 0 ? argv[i + 1] : d }
const APP = argOf('--app', 'http://127.0.0.1:5173')
const API = APP.replace(/:\d+$/, ':8080') + '/api'
const DEBUG_PORT = 9344
const USER = argOf('--user', 'admin')
const PASS = argOf('--pass', 'admin123')

const EDGE_CANDIDATES = [
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
]
const BROWSER = EDGE_CANDIDATES.find((p) => existsSync(p))
if (!BROWSER) { console.error('找不到 Edge/Chrome'); process.exit(2) }

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
let PASS_N = 0, FAIL_N = 0
const ok = (m) => { PASS_N++; console.log('  [PASS] ' + m) }
const bad = (m) => { FAIL_N++; console.log('  [FAIL] ' + m) }
const hdr = (m) => console.log('\n=== ' + m + ' ===')

class CDP {
  constructor() { this.id = 0; this.pending = new Map(); this.listeners = new Set() }
  async connect(url) {
    this.ws = new WebSocket(url)
    await new Promise((res, rej) => { this.ws.onopen = res; this.ws.onerror = rej })
    this.ws.onmessage = (ev) => {
      const m = JSON.parse(ev.data)
      if (m.id && this.pending.has(m.id)) {
        const { resolve, reject } = this.pending.get(m.id); this.pending.delete(m.id)
        m.error ? reject(new Error(JSON.stringify(m.error))) : resolve(m.result)
      } else if (m.method) for (const l of this.listeners) l(m)
    }
  }
  on(fn) { this.listeners.add(fn); return () => this.listeners.delete(fn) }
  send(method, params = {}, sessionId) {
    const id = ++this.id
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }))
    })
  }
}

const COLLECTOR = `
window.__t = { errors: [], rejections: [] };
(() => {
  const fmt = (x) => { try { return (x && x.stack) ? String(x.stack).split('\\n').slice(0,4).join(' <- ') : (typeof x === 'string' ? x : JSON.stringify(x)) } catch (_) { return String(x) } };
  const ce = console.error.bind(console);
  console.error = (...a) => { try { window.__t.errors.push(a.map(fmt).join(' ')) } catch (_) {} ce(...a) };
  window.addEventListener('error', e => window.__t.errors.push('window.error: ' + ((e.error && e.error.stack) || e.message || '')));
  window.addEventListener('unhandledrejection', e => window.__t.rejections.push(fmt(e.reason)));
})();
`

async function main() {
  const lr = await fetch(`${API}/auth/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: USER, password: PASS }),
  })
  if (!lr.ok) { console.error('登录失败', lr.status, await lr.text()); process.exit(2) }
  const { token } = await lr.json()

  const profile = mkdtempSync(join(tmpdir(), 'plan-picker-'))
  const proc = spawn(BROWSER, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', '--disable-background-networking',
    `--remote-debugging-port=${DEBUG_PORT}`, `--user-data-dir=${profile}`,
    '--window-size=1440,1000', 'about:blank',
  ], { stdio: 'ignore' })

  let ver = null
  for (let i = 0; i < 40; i++) {
    try { ver = await (await fetch(`http://127.0.0.1:${DEBUG_PORT}/json/version`)).json(); break } catch { await sleep(400) }
  }
  if (!ver) { console.error('浏览器调试端口未就绪'); proc.kill(); process.exit(2) }

  const cdp = new CDP()
  await cdp.connect(ver.webSocketDebuggerUrl)
  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' })
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true })
  const send = (m, p) => cdp.send(m, p, sessionId)
  await send('Page.enable'); await send('Runtime.enable'); await send('Network.enable'); await send('Log.enable')
  await send('Page.addScriptToEvaluateOnNewDocument', { source: COLLECTOR })

  let netBad = []
  cdp.on((m) => {
    if (m.method === 'Network.responseReceived') {
      const r = m.params.response
      if (/\/api\//.test(r.url) && r.status >= 400) netBad.push(`${r.status} ${r.url.replace(APP, '')}`)
    }
  })

  const evalJs = async (expression) => {
    const r = await send('Runtime.evaluate', { expression, returnByValue: true, userGesture: true, awaitPromise: true })
    if (r.exceptionDetails) throw new Error('JS 异常: ' + JSON.stringify(r.exceptionDetails.exception?.description || r.exceptionDetails))
    return r.result.value
  }

  console.log('\n' + '='.repeat(74))
  console.log('  订阅页交互回归（选套餐 → 点订阅）  目标: ' + APP)
  console.log('='.repeat(74))

  // ---- 种 token 并打开计费页
  await send('Page.navigate', { url: APP + '/login' })
  await sleep(1500)
  await evalJs(`localStorage.setItem('drama_token', ${JSON.stringify(token)})`)
  netBad = []
  await send('Page.navigate', { url: APP + '/billing' })
  await sleep(3500)

  hdr('1. 页面结构')
  const shape = JSON.parse(await evalJs(`JSON.stringify({
    cards: document.querySelectorAll('.plan-card').length,
    names: [...document.querySelectorAll('.plan-card .plan-name')].map(e => e.textContent.trim()),
    hasBar: !!document.querySelector('.action-bar'),
    hasRuleAlert: !!document.querySelector('.rule-alert'),
    hasPickerTip: !!document.querySelector('.picker-tip'),
    barText: (document.querySelector('.action-bar')?.innerText || '').replace(/\\s+/g, ' ').trim(),
    btnText: (document.querySelector('.action-bar .el-button')?.innerText || '').trim(),
    activeBadges: [...document.querySelectorAll('.plan-card')].filter(c => c.innerText.includes('当前套餐')).length,
    selected: [...document.querySelectorAll('.plan-card')].filter(c => c.classList.contains('selected')).length,
    claimedBadges: [...document.querySelectorAll('.plan-card')].filter(c => c.innerText.includes('赠送已领取')).length
  })`))
  console.log('  [INFO] ' + JSON.stringify(shape))
  shape.cards >= 3 ? ok(`渲染出 ${shape.cards} 张套餐卡片: ${shape.names.join(' / ')}`) : bad(`套餐卡片只有 ${shape.cards} 张`)
  shape.hasBar ? ok('底部操作条存在') : bad('底部操作条缺失')
  shape.hasRuleAlert ? ok('「赠送积分每套餐只发一次」规则提示已展示') : bad('缺规则提示')
  shape.hasPickerTip ? ok('「先选套餐再点订阅」引导文案已展示') : bad('缺引导文案')
  shape.activeBadges >= 1 ? ok(`当前套餐标记 ${shape.activeBadges} 个`) : bad('没有当前套餐标记')
  shape.selected >= 1 ? ok('默认已预选一个套餐（免得多点一次）') : bad('未预选任何套餐')
  shape.btnText ? ok(`订阅按钮文案: 「${shape.btnText}」`) : bad('找不到订阅按钮')

  // 先记账「切换前」的当前套餐，便于后面判断按钮是否真的禁用
  const beforeActive = await evalJs(`(() => {
    const c = [...document.querySelectorAll('.plan-card')].find(x => x.innerText.includes('当前套餐'));
    return c ? c.querySelector('.plan-name').textContent.trim() : '';
  })()`)
  console.log(`  [INFO] 切换前当前套餐: ${beforeActive || '（无）'}`)

  hdr('2. 点卡片选套餐 —— 卡片与操作条应同步变化')
  const clicked = await evalJs(`(() => {
    const cards = [...document.querySelectorAll('.plan-card')];
    // 挑一张**不是**当前套餐的卡，这样按钮应变为可点
    const cur = cards.find(c => c.innerText.includes('当前套餐'));
    const target = cards.find(c => c !== cur) || cards[0];
    target.click();
    return target.querySelector('.plan-name').textContent.trim();
  })()`)
  await sleep(900)
  const afterClick = JSON.parse(await evalJs(`JSON.stringify({
    clickedName: ${JSON.stringify(clicked)},
    selectedName: (() => { const c = document.querySelector('.plan-card.selected'); return c ? c.querySelector('.plan-name').textContent.trim() : '' })(),
    selectedCount: document.querySelectorAll('.plan-card.selected').length,
    barText: (document.querySelector('.action-bar')?.innerText || '').replace(/\\s+/g, ' ').trim(),
    btnText: (document.querySelector('.action-bar .el-button')?.innerText || '').trim(),
    btnDisabled: !!document.querySelector('.action-bar .el-button')?.disabled
  })`))
  console.log('  [INFO] 点击后操作条: ' + afterClick.barText)
  console.log('  [INFO] 点击后按钮: 「' + afterClick.btnText + '」 disabled=' + afterClick.btnDisabled)
  afterClick.selectedCount === 1 ? ok(`单选生效：只有 1 张卡处于选中态（${afterClick.selectedName}）`) : bad(`选中态数量异常: ${afterClick.selectedCount}`)
  afterClick.selectedName === clicked ? ok(`点「${clicked}」后确实是它被选中`) : bad(`点了「${clicked}」但选中的是「${afterClick.selectedName}」`)
  afterClick.barText.includes(clicked) ? ok('底部操作条同步显示已选套餐') : bad(`操作条未同步（实际: ${afterClick.barText}）`)
  afterClick.btnText.includes(clicked) ? ok(`按钮文案随所选套餐变化（「${afterClick.btnText}」）`) : bad(`按钮文案未跟随（实际: ${afterClick.btnText}）`)
  !afterClick.btnDisabled ? ok('所选套餐与当前不同 → 按钮可点') : bad('按钮错误地被禁用')

  hdr('3. 点「订阅」→ 应弹确认框，且说清本次是否发放赠送积分')
  const preBar = afterClick.barText
  const expectGrant = preBar.includes('本次到账')
  await evalJs(`document.querySelector('.action-bar .el-button').click()`)
  await sleep(1100)
  const dlg = JSON.parse(await evalJs(`JSON.stringify({
    shown: !!document.querySelector('.el-message-box'),
    title: (document.querySelector('.el-message-box__title')?.innerText || '').trim(),
    content: (document.querySelector('.el-message-box__message')?.innerText || '').replace(/\\s+/g, ' ').trim(),
    confirmText: (document.querySelector('.el-message-box__btns .el-button--primary')?.innerText || '').trim()
  })`))
  console.log('  [INFO] 确认框标题: ' + dlg.title)
  console.log('  [INFO] 确认框内容: ' + dlg.content)
  dlg.shown ? ok('确认框已弹出') : bad('点订阅没有弹确认框')
  dlg.content.includes(clicked) ? ok('确认框写明了套餐名') : bad('确认框没写套餐名')
  if (expectGrant) {
    dlg.content.includes('本次到账') ? ok('确认框写明「本次到账 N 积分」') : bad('应提示发放但确认框没写')
  } else {
    dlg.content.includes('0 积分') || dlg.content.includes('已领取过')
      ? ok('确认框如实提示「本次不发放（已领取过）」') : bad('应提示不发放但确认框没写')
  }

  hdr('4. 确认订阅 → 应成功且给出对应文案')
  netBad = []
  await evalJs(`document.querySelector('.el-message-box__btns .el-button--primary').click()`)
  await sleep(2600)
  const res = JSON.parse(await evalJs(`JSON.stringify({
    toast: [...document.querySelectorAll('.el-message__content')].map(e => e.textContent.trim()),
    toastErr: [...document.querySelectorAll('.el-message--error .el-message__content')].map(e => e.textContent.trim()),
    dialogGone: !document.querySelector('.el-message-box'),
    nowSelected: (() => { const c = document.querySelector('.plan-card.selected'); return c ? c.querySelector('.plan-name').textContent.trim() : '' })(),
    btnDisabled: !!document.querySelector('.action-bar .el-button')?.disabled,
    barText: (document.querySelector('.action-bar')?.innerText || '').replace(/\\s+/g, ' ').trim(),
    currentBadge: (() => { const c = [...document.querySelectorAll('.plan-card')].find(x => x.innerText.includes('当前套餐')); return c ? c.querySelector('.plan-name').textContent.trim() : '' })(),
    sweep: window.__t || null
  })`))
  console.log('  [INFO] 提示: ' + JSON.stringify(res.toast))
  console.log('  [INFO] 现在当前套餐: ' + res.currentBadge)
  console.log('  [INFO] 操作条: ' + res.barText)
  res.toast.some((t) => /已订阅|已切换/.test(t)) ? ok(`订阅成功提示: 「${res.toast.find((t) => /已订阅|已切换/.test(t))}」`) : bad('没有出现订阅成功提示: ' + JSON.stringify(res.toast))
  res.toastErr.length === 0 ? ok('没有错误提示') : bad('出现错误提示: ' + JSON.stringify(res.toastErr))
  res.dialogGone ? ok('确认后弹窗已关闭') : bad('弹窗没有关闭')
  res.currentBadge === clicked ? ok(`当前套餐已切换为「${clicked}」`) : bad(`当前套餐未切换（期望 ${clicked}，实际 ${res.currentBadge}）`)

  hdr('5. 已是当前套餐时，按钮应禁用并提示')
  const guard = JSON.parse(await evalJs(`JSON.stringify({
    selected: (() => { const c = document.querySelector('.plan-card.selected'); return c ? c.querySelector('.plan-name').textContent.trim() : '' })(),
    btnText: (document.querySelector('.action-bar .el-button')?.innerText || '').trim(),
    btnDisabled: !!document.querySelector('.action-bar .el-button')?.disabled
  })`))
  console.log('  [INFO] ' + JSON.stringify(guard))
  if (guard.selected === res.currentBadge) {
    guard.btnDisabled ? ok('选中项就是当前套餐 → 按钮已禁用（挡住无意义的重复订阅）') : bad('选中当前套餐但按钮仍可点')
    const explainsReason = guard.btnText.indexOf('已是当前套餐') >= 0
    explainsReason ? ok(`按钮文案说明原因: 「${guard.btnText}」`) : bad('按钮文案未说明原因: ' + guard.btnText)
  } else {
    console.log('  [INFO] 选中项与当前套餐不同，跳过该断言')
  }

  hdr('5.5 「我的订阅」表：只维护一行 + 留得住切换痕迹')
  // 收敛前这里会随切换次数越堆越长（老实现每切一次留一行 CANCELLED，demo 里 admin 曾到 19 行）。
  const sub = JSON.parse(await evalJs(`JSON.stringify((() => {
    const card = [...document.querySelectorAll('.el-card')].find(
      (c) => ((c.querySelector('.card-head') || {}).innerText || '').includes('我的订阅'))
    if (!card) return { found: false }
    const rows = [...card.querySelectorAll('.el-table__body tbody tr')]
    return {
      found: true,
      hint: (card.querySelector('.sub-hint')?.innerText || '').replace(/\\s+/g, ' ').trim(),
      headers: [...card.querySelectorAll('.el-table__header th')].map((th) => th.innerText.trim()).filter(Boolean),
      rowCount: rows.length,
      cells: rows.map((tr) => tr.innerText.replace(/\\s+/g, ' ').trim())
    }
  })())`))
  if (!sub.found) {
    bad('页面上找不到「我的订阅」卡片')
  } else {
    console.log('  [INFO] 表头: ' + JSON.stringify(sub.headers))
    console.log('  [INFO] 数据行数: ' + sub.rowCount)
    sub.hint.includes('只维护一行')
      ? ok('卡片写明了"订阅按用户只维护一行"（解释了为什么只有一条记录）')
      : bad('卡片缺少单行维护的说明文案: ' + sub.hint.slice(0, 60))
    sub.rowCount === 1
      ? ok('「我的订阅」只有 1 行（切换不再新增历史行）')
      : bad(`「我的订阅」有 ${sub.rowCount} 行（期望 1）`)
    sub.headers.some((h) => h.indexOf('切换记录') >= 0)
      ? ok('表里有「切换记录」列（复用一行也留得住痕迹）')
      : bad('缺少「切换记录」列: ' + JSON.stringify(sub.headers))
    const trace = sub.cells[0] || ''
    // 用 includes + 单层转义的正则：在 Node 侧正则字面量里写 `\\d` 会变成"字面反斜杠+d"
    // （踩过一次，出现了一条假的 FAIL）。只有塞进浏览器模板字符串里才需要双反斜杠。
    const traceOk = trace.includes('从未切换')
      || (trace.includes('已切换') && /\d+\s*次/.test(trace))
    traceOk
      ? ok('切换痕迹已渲染: 「' + trace.slice(0, 60) + '」')
      : bad('切换痕迹没渲染出来: 「' + trace.slice(0, 80) + '」')
  }

  hdr('6. 控制台与网络')
  const sweep = res.sweep || { errors: [], rejections: [] }
  const errs = [...(sweep.errors || []), ...(sweep.rejections || [])]
  errs.length === 0 ? ok('无控制台报错 / 未捕获异常') : bad('控制台异常: ' + JSON.stringify(errs.slice(0, 3)))
  netBad.length === 0 ? ok('无 4xx/5xx 接口') : bad('异常接口: ' + JSON.stringify([...new Set(netBad)]))

  proc.kill()
  console.log('\n' + '='.repeat(74))
  console.log(`  订阅页交互回归： PASS=${PASS_N}  FAIL=${FAIL_N}`)
  console.log('='.repeat(74))
  process.exit(FAIL_N ? 1 : 0)
}

main().catch((e) => { console.error('运行失败:', e); process.exit(2) })
