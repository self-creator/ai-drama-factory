/**
 * 前端真浏览器巡检 —— 用本机 Edge headless + CDP 逐页打开每个路由，
 * 捕获「控制台报错 / 未捕获异常 / 接口 4xx-5xx / 空白渲染 / 被踢回登录」。
 *
 * 为什么不用 agent-browser：它需要 npm i -g + 下载 ~500MB Chromium；
 * 本机已有 Edge，Node 22 自带 WebSocket，直接说 CDP 协议即可，零安装。
 *
 * 用法：node docs/ui-sweep.mjs [--app http://127.0.0.1:5173]
 */
import { spawn } from 'node:child_process'
import { mkdtempSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const argOf = (k, d) => { const i = argv.indexOf(k); return i >= 0 ? argv[i + 1] : d }
const APP = argOf('--app', 'http://127.0.0.1:5173')
const ONLY = argOf('--only', '')
const API = APP.replace(/:\d+$/, ':8080') + '/api'
const DEBUG_PORT = 9333

const EDGE_CANDIDATES = [
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
]
const BROWSER = EDGE_CANDIDATES.find((p) => existsSync(p))
if (!BROWSER) { console.error('找不到 Edge/Chrome'); process.exit(2) }

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

class CDP {
  constructor() { this.id = 0; this.pending = new Map(); this.listeners = new Set() }
  async connect(url) {
    this.ws = new WebSocket(url)
    await new Promise((ok, bad) => { this.ws.onopen = ok; this.ws.onerror = bad })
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
window.__sweep = { errors: [], warns: [], rejections: [] };
(() => {
  const fmt = (x) => {
    try {
      if (typeof x === 'string') return x;
      if (x && x.stack) return String(x.stack).split('\\n').slice(0, 5).join(' <- ');
      if (x && x.message) return String(x.message);
      return JSON.stringify(x);
    } catch (_) { return String(x) }
  };
  const ce = console.error.bind(console);
  console.error = (...a) => { try { window.__sweep.errors.push(a.map(fmt).join(' ')) } catch (_) {} ce(...a) };
  const cw = console.warn.bind(console);
  console.warn = (...a) => { try { window.__sweep.warns.push(a.map(fmt).join(' ')) } catch (_) {} cw(...a) };
  window.addEventListener('error', e => window.__sweep.errors.push('window.error: ' + (e.error && e.error.stack ? String(e.error.stack).split('\\n').slice(0,5).join(' <- ') : (e.message || ''))));
  window.addEventListener('unhandledrejection', e => window.__sweep.rejections.push(fmt(e.reason)));
})();
`

async function main() {
  // ---- 1. 拿 token
  const lr = await fetch(`${API}/auth/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin123' }),
  })
  if (!lr.ok) { console.error('登录失败', lr.status, await lr.text()); process.exit(2) }
  const { token } = await lr.json()

  // ---- 2. 取一个真实剧目 id 供详情页用
  const dr = await fetch(`${API}/dramas`, { headers: { Authorization: 'Bearer ' + token } })
  const dramas = await dr.json()
  const dramaId = Array.isArray(dramas) && dramas.length ? dramas[0].id : null

  // ---- 3. 起浏览器
  const profile = mkdtempSync(join(tmpdir(), 'ui-sweep-'))
  const proc = spawn(BROWSER, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', '--disable-background-networking',
    `--remote-debugging-port=${DEBUG_PORT}`, `--user-data-dir=${profile}`,
    '--window-size=1440,900', 'about:blank',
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
  const S = sessionId
  const send = (m, p) => cdp.send(m, p, S)

  await send('Page.enable'); await send('Runtime.enable'); await send('Network.enable'); await send('Log.enable')
  await send('Page.addScriptToEvaluateOnNewDocument', { source: COLLECTOR })

  let netBad = []
  cdp.on((m) => {
    if (m.method === 'Network.responseReceived') {
      const r = m.params.response
      if (/\/api\//.test(r.url) && r.status >= 400) netBad.push({ url: r.url.replace(APP, ''), status: r.status })
    }
  })

  /** 导航到一个路由并采集 */
  async function visit(path) {
    netBad = []
    await send('Page.navigate', { url: APP + path })
    await sleep(3200)
    const r = await send('Runtime.evaluate', {
      expression: `JSON.stringify({
        path: location.pathname,
        text: (document.body && document.body.innerText || '').slice(0, 4000),
        len: (document.body && document.body.innerText || '').trim().length,
        html: (document.body && document.body.innerHTML || '').length,
        title: document.title,
        toastErr: [...document.querySelectorAll('.el-message--error .el-message__content')].map(e => e.textContent),
        sweep: window.__sweep || null
      })`,
      returnByValue: true,
    })
    return { ...JSON.parse(r.result.value), netBad: [...netBad] }
  }

  // ---- 4. 在 origin 上种 token
  await visit('/login')
  await send('Runtime.evaluate', { expression: `localStorage.setItem('drama_token', ${JSON.stringify(token)})` })

  const routes = [
    ['/workspace', '工作台'],
    ['/dramas', '剧目列表'],
    ...(dramaId ? [['/dramas/' + dramaId, '剧目详情']] : []),
    ['/models', '模型中心'],
    ['/distributions', '分发管理'],
    ['/accounts', '矩阵账号'],
    ['/analytics', '数据分析'],
    ['/market', '市场看盘'],
    ['/billing', '计费中心'],
    ['/team', '团队'],
    ['/notifications', '通知'],
    ['/admin', '管理后台'],
    ['/__no_such_page__', '404 兜底'],
  ].filter(([p]) => !ONLY || p.includes(ONLY))

  const problems = []
  console.log('\n' + '='.repeat(74))
  console.log('  前端真浏览器巡检（Edge headless）目标: ' + APP)
  console.log('='.repeat(74))

  // 良性噪声白名单（**必须显式列举**，不做模糊静默）：
  // ResizeObserver 的 "loop completed with undelivered notifications" 是规范允许的
  // 通知时序告警——没有异常、页面照常渲染，但 Element Plus 的 el-table/el-dialog
  // 频繁改尺寸时浏览器会以 window.error 抛出。
  // 不过滤掉的话，这条噪声会让每次巡检都"1 个有问题"，久了真错误就没人看了。
  const BENIGN_ERR = [/ResizeObserver loop/i];

  for (const [path, name] of routes) {
    const v = await visit(path)
    const rawErrs = [...(v.sweep?.errors || []), ...(v.sweep?.rejections || [])]
    const benign = rawErrs.filter((e) => BENIGN_ERR.some((re) => re.test(String(e))))
    const errs = rawErrs.filter((e) => !BENIGN_ERR.some((re) => re.test(String(e))))
    const warns = v.sweep?.warns || []
    const issues = []
    if (v.path !== path && !path.includes('__no_such')) issues.push(`路由被重定向到 ${v.path}`)
    if (v.len < 60 && !path.includes('__no_such')) issues.push(`页面几乎空白（正文 ${v.len} 字）`)
    if (errs.length) issues.push(`${errs.length} 条控制台错误`)
    if (v.netBad.length) issues.push(`接口失败 ${v.netBad.map((b) => b.status + ' ' + b.url).join(', ')}`)
    if (v.toastErr.length) issues.push(`页面弹错: ${v.toastErr.join(' | ')}`)

    const mark = issues.length ? '\x1b[31m✗\x1b[0m' : '\x1b[32m✓\x1b[0m'
    console.log(`\n${mark} ${name.padEnd(6)} ${path}`)
    console.log(`    正文 ${String(v.len).padStart(5)} 字 | 标题「${v.title}」| 落点 ${v.path}`)
    if (v.netBad.length) console.log(`    接口失败: ${v.netBad.map((b) => b.status + ' ' + b.url).join(', ')}`)
    if (errs.length) for (const e of errs.slice(0, 4)) console.log(`    控制台错误: ${String(e).slice(0, 220)}`)
    if (v.toastErr.length) console.log(`    页面弹错: ${v.toastErr.join(' | ').slice(0, 220)}`)
    if (benign.length) console.log(`    (良性噪声 ${benign.length} 条，已按白名单忽略：ResizeObserver loop)`)
    if (warns.length && !errs.length) console.log(`    (警告 ${warns.length} 条，已忽略)`)
    console.log(`    首屏文本: ${v.text.replace(/\s+/g, ' ').slice(0, 130)}`)

    if (issues.length) problems.push({ name, path, issues })
  }

  console.log('\n' + '='.repeat(74))
  console.log(`  巡检完成：${routes.length} 个路由，${problems.length} 个有问题`)
  console.log('='.repeat(74))
  for (const p of problems) console.log(`  ✗ ${p.name} ${p.path}\n      ${p.issues.join('\n      ')}`)
  console.log()

  try { await send('Browser.close') } catch { /* ignore */ }
  try { cdp.ws.close() } catch { /* ignore */ }
  proc.kill()
  await sleep(400)
  process.exit(problems.length ? 1 : 0)
}

main().catch((e) => { console.error('巡检器异常:', e); process.exit(2) })
