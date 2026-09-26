/**
 * 人工干预面板交互回归 —— 用真浏览器**点**一遍「选工序 → 改文本/优化 → 保存 → 撤销」。
 *
 * 验证的是体验是否真的成立（而不只是接口通了）：
 *   1. 详情页有「人工干预」页签，页签上带生效条数角标
 *   2. 左侧列出 11 道工序、默认选中第一道、文本类/素材类分别标注
 *   3. 文本类面板：回显当前产物、JSON 合法性提示、逐字段优化列表、mock 档如实提示
 *   4. 点「优化整段」→ 有通知说清是本地规则改写、有确认框可选择是否替换
 *   5. 保存后「已人工覆盖」标记出现，角标 +1
 *   6. 素材类面板：上传控件与已产出素材表
 *   7. 撤销后回到「当前为机器产出」
 *   8. 全程无控制台报错、无 4xx/5xx
 *
 * 用法： node docs/ui-manual-override.mjs [--app http://127.0.0.1:5173]
 */
import { spawn } from 'node:child_process'
import { mkdtempSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

delete process.env.HTTP_PROXY
delete process.env.http_proxy
delete process.env.HTTPS_PROXY
delete process.env.https_proxy

const argv = process.argv.slice(2)
const argOf = (k, d) => { const i = argv.indexOf(k); return i >= 0 ? argv[i + 1] : d }
const APP = argOf('--app', 'http://127.0.0.1:5173')
const API = APP.replace(/:\d+$/, ':8080') + '/api'
const DEBUG_PORT = 9346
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
  const H = { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }

  // ---- 准备一个跑完的剧目（人工干预的前提是已经有机器产出）
  console.log('准备测试剧目（跑满一轮，作为干预基线）...')
  const cr = await fetch(`${API}/dramas`, {
    method: 'POST', headers: H,
    body: JSON.stringify({
      title: 'UI人工干预-' + Date.now(), theme: '都市悬疑', style: '写实',
      episodeCount: 1, scenesPerEpisode: 2,
    }),
  })
  const project = await cr.json()
  const PID = project.id
  await fetch(`${API}/dramas/${PID}/start`, { method: 'POST', headers: H })
  let status = ''
  for (let i = 0; i < 90; i++) {
    const d = await (await fetch(`${API}/dramas/${PID}`, { headers: H })).json()
    status = d.status
    if (status === 'COMPLETED' || status === 'FAILED') break
    await sleep(2000)
  }
  console.log(`  项目 ${PID} 状态=${status}`)
  if (status !== 'COMPLETED') console.error('  [WARN] 基线没跑完，部分断言可能不成立')

  const profile = mkdtempSync(join(tmpdir(), 'ov-panel-'))
  const proc = spawn(BROWSER, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', '--disable-background-networking',
    `--remote-debugging-port=${DEBUG_PORT}`, `--user-data-dir=${profile}`,
    '--window-size=1440,1200', 'about:blank',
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
  console.log('  人工干预面板交互回归  目标: ' + APP)
  console.log('='.repeat(74))

  await send('Page.navigate', { url: APP + '/login' })
  await sleep(1500)
  await evalJs(`localStorage.setItem('drama_token', ${JSON.stringify(token)})`)
  netBad = []
  await send('Page.navigate', { url: `${APP}/dramas/${PID}` })
  await sleep(4000)

  // ---- 1. 打开「人工干预」页签
  hdr('1. 详情页的人工干预入口')
  const tabs = JSON.parse(await evalJs(`JSON.stringify({
    labels: [...document.querySelectorAll('.el-tabs__item')].map(e => e.innerText.replace(/\\s+/g,' ').trim()),
    badge: !!document.querySelector('.tab-with-badge .el-tag')
  })`))
  console.log('  [INFO] 页签: ' + JSON.stringify(tabs.labels))
  tabs.labels.some((l) => l.includes('人工干预')) ? ok('存在「人工干预」页签') : bad('找不到人工干预页签')

  await evalJs(`[...document.querySelectorAll('.el-tabs__item')].find(e => e.innerText.includes('人工干预'))?.click()`)
  await sleep(2500)

  // ---- 2. 工序列表
  hdr('2. 左侧 11 道工序')
  const panel = JSON.parse(await evalJs(`JSON.stringify({
    items: [...document.querySelectorAll('.stage-item')].map(e => e.innerText.replace(/\\s+/g,' ').trim()),
    active: document.querySelector('.stage-item.active')?.innerText.replace(/\\s+/g,' ').trim() || '',
    title: document.querySelector('.ov-panel .title')?.innerText.trim() || '',
    kindTags: [...document.querySelectorAll('.ov-panel .head .el-tag')].map(e => e.innerText.trim())
  })`))
  console.log('  [INFO] 工序数=' + panel.items.length + '，默认选中: ' + panel.active)
  panel.items.length === 11 ? ok('列出 11 道工序') : bad(`工序数应为 11，实际 ${panel.items.length}`)
  panel.active ? ok('默认选中了一道工序（免得进来是空白）') : bad('没有默认选中工序')
  panel.title ? ok(`右侧标题: ${panel.title}`) : bad('右侧编辑区没渲染')

  // ---- 3. 文本类面板
  hdr('3. 文本类面板（以 SCRIPT 为例）')
  const textPane = JSON.parse(await evalJs(`JSON.stringify({
    hasEditor: !!document.querySelector('.json-editor textarea'),
    editorLen: (document.querySelector('.json-editor textarea')?.value || '').length,
    validTag: [...document.querySelectorAll('.json-state .el-tag')].map(e => e.innerText.trim()),
    fieldRows: document.querySelectorAll('.el-collapse table tbody tr').length,
    mockAlert: [...document.querySelectorAll('.el-alert')].some(a => a.innerText.includes('mock')),
    rationale: !!document.querySelector('.el-alert'),
    applyBtn: [...document.querySelectorAll('.submit-actions button')].map(b => b.innerText.trim())
  })`))
  console.log('  [INFO] JSON 合法提示: ' + JSON.stringify(textPane.validTag))
  console.log('  [INFO] 底部按钮: ' + JSON.stringify(textPane.applyBtn))
  textPane.hasEditor ? ok('有 JSON 编辑器') : bad('缺 JSON 编辑器')
  textPane.editorLen > 50 ? ok(`编辑器回显了当前产物（${textPane.editorLen} 字符）`) : bad(`编辑器内容过短（${textPane.editorLen}）`)
  textPane.validTag.some((t) => t.includes('合法')) ? ok('给出 JSON 合法性提示') : bad('缺 JSON 合法性提示')
  textPane.fieldRows > 0 ? ok(`逐字段优化列表有 ${textPane.fieldRows} 行（可挑一段改，不必把整份 JSON 交给 LLM）`) : bad('逐字段优化列表为空')
  textPane.mockAlert ? ok('如实提示当前是 mock 档（人工内容不会被 mock 插件读取）') : bad('缺 mock 档提示，用户会以为上传了就一定生效')
  textPane.applyBtn.some((b) => b.includes('保存文本')) ? ok('有「保存文本」按钮') : bad('缺保存按钮')
  textPane.applyBtn.some((b) => b.includes('应用并从') || b.includes('应用人工成片')) ? ok('有「应用并从…续跑」主按钮') : bad('缺应用按钮')

  // ---- 4. 点批量优化
  hdr('4. 点「批量优化」—— 逐段改写，不得破坏 JSON 结构')
  const before = await evalJs(`document.querySelector('.json-editor textarea').value`)
  const btnLabel = await evalJs(`[...document.querySelectorAll('.toolbar button')].find(b => b.innerText.includes('批量优化'))?.innerText.trim() || ''`)
  console.log('  [INFO] 按钮文案: ' + btnLabel)
  await evalJs(`[...document.querySelectorAll('.toolbar button')].find(b => b.innerText.includes('批量优化'))?.click()`)
  await sleep(2500)
  const opt = JSON.parse(await evalJs(`JSON.stringify({
    notify: !!document.querySelector('.el-notification'),
    notifyTitle: document.querySelector('.el-notification__title')?.innerText.trim() || '',
    notifyBody: document.querySelector('.el-notification__content')?.innerText.replace(/\\s+/g,' ').trim() || '',
    confirmShown: !!document.querySelector('.el-message-box'),
    confirmText: document.querySelector('.el-message-box__message')?.innerText.replace(/\\s+/g,' ').trim() || ''
  })`))
  console.log('  [INFO] 通知: ' + opt.notifyTitle)
  console.log('  [INFO] 通知正文: ' + opt.notifyBody.slice(0, 100))
  opt.confirmShown ? ok('弹确认框并说明影响范围（不自动改稿）') : bad('没有确认框，可能直接改了用户稿子')
  opt.confirmText.includes('不动 JSON 结构') ? ok('确认框写明「不动 JSON 结构」') : bad('确认框没说明是否会破坏结构')

  // ---- 5. 确认执行 → 保存 → 覆盖标记出现
  hdr('5. 确认执行 → 保存 → 覆盖标记出现')
  await evalJs(`document.querySelector('.el-message-box__btns .el-button--primary')?.click()`)
  await sleep(3500)
  const after5 = JSON.parse(await evalJs(`JSON.stringify({
    value: document.querySelector('.json-editor textarea').value,
    tags: [...document.querySelectorAll('.json-state .el-tag')].map(e => e.innerText.trim()),
    notifyTitle: document.querySelector('.el-notification__title')?.innerText.trim() || '',
    notifyBody: document.querySelector('.el-notification__content')?.innerText.replace(/\\s+/g,' ').trim() || ''
  })`))
  const edited = after5.value
  edited !== before ? ok('批量优化确实改动了内容') : bad('批量优化后内容没变化')
  let stillValid = false
  try { JSON.parse(edited); stillValid = true } catch { stillValid = false }
  stillValid
    ? ok('优化后 JSON 仍然合法（结构没被改坏 —— 这是逐段改写而非整段投喂的意义）')
    : bad('优化把 JSON 结构改坏了，保存按钮会被禁用')
  after5.tags.some((t) => t.includes('合法')) ? ok('界面确认 JSON 合法') : bad('界面提示 JSON 不合法: ' + JSON.stringify(after5.tags))
  const batchOk = after5.notifyBody.indexOf('成功') >= 0
  batchOk ? ok('通知报出了成功段数: ' + after5.notifyBody.slice(0, 50)) : bad('通知未报出结果: ' + after5.notifyBody)

  await evalJs(`[...document.querySelectorAll('.submit-actions button')].find(b => b.innerText.includes('保存文本'))?.click()`)
  await sleep(2600)
  const saved = JSON.parse(await evalJs(`JSON.stringify({
    toast: [...document.querySelectorAll('.el-message__content')].map(e => e.textContent.trim()),
    coveredTag: [...document.querySelectorAll('.ov-panel .head .el-tag')].map(e => e.innerText.trim()),
    stageItems: [...document.querySelectorAll('.stage-item')].map(e => e.innerText.replace(/\\s+/g,' ').trim()),
    badge: document.querySelector('.tab-with-badge .el-tag')?.innerText.trim() || ''
  })`))
  console.log('  [INFO] 提示: ' + JSON.stringify(saved.toast))
  console.log('  [INFO] 头部标记: ' + JSON.stringify(saved.coveredTag) + ' 角标=' + saved.badge)
  saved.toast.some((t) => /已保存|生效/.test(t)) ? ok('保存有成功提示') : bad('保存没有成功提示: ' + JSON.stringify(saved.toast))
  saved.coveredTag.some((t) => t.includes('已人工覆盖')) ? ok('出现「已人工覆盖」标记') : bad('保存后没有覆盖标记')
  saved.stageItems.some((t) => t.includes('人工')) ? ok('左侧工序列表也标出了该工序是人工的') : bad('左侧列表没标人工')
  saved.badge ? ok(`页签角标显示生效条数 ${saved.badge}`) : bad('页签角标没更新')

  // ---- 6. 素材类面板
  hdr('6. 素材类面板（以 IMAGE 为例）')
  await evalJs(`[...document.querySelectorAll('.stage-item')].find(e => e.innerText.includes('文生图'))?.click()`)
  await sleep(2000)
  const mediaPane = JSON.parse(await evalJs(`JSON.stringify({
    title: document.querySelector('.ov-panel .title')?.innerText.trim() || '',
    hasUpload: !!document.querySelector('.upload-row .el-upload'),
    uploadBtn: [...document.querySelectorAll('.upload-row button')].map(b => b.innerText.trim()),
    hasAssetsTable: !!document.querySelector('.ov-panel table'),
    assetRows: document.querySelectorAll('.ov-panel table tbody tr').length,
    hasEpScene: (document.querySelector('.upload-row')?.innerText || '').includes('集')
  })`))
  console.log('  [INFO] ' + JSON.stringify({ title: mediaPane.title, uploadBtn: mediaPane.uploadBtn, rows: mediaPane.assetRows }))
  mediaPane.title.includes('文生图') ? ok('切到素材类工序后标题正确') : bad('切换工序后标题未更新: ' + mediaPane.title)
  mediaPane.hasUpload ? ok('有上传控件') : bad('素材类面板缺上传控件')
  mediaPane.hasEpScene ? ok('可指定替换范围（集号/场号）') : bad('缺集号/场号选择')

  // ---- 7. 撤销
  hdr('7. 撤销覆盖 → 回到机器产出')
  await evalJs(`[...document.querySelectorAll('.stage-item')].find(e => e.innerText.includes('剧本生成'))?.click()`)
  await sleep(2000)
  await evalJs(`[...document.querySelectorAll('.submit-actions button')].find(b => b.innerText.includes('撤销全部覆盖'))?.click()`)
  await sleep(1000)
  await evalJs(`document.querySelector('.el-message-box__btns .el-button--primary')?.click()`)
  await sleep(2600)
  const after = JSON.parse(await evalJs(`JSON.stringify({
    headTags: [...document.querySelectorAll('.ov-panel .head .el-tag')].map(e => e.innerText.trim()),
    toast: [...document.querySelectorAll('.el-message__content')].map(e => e.textContent.trim()),
    badge: document.querySelector('.tab-with-badge .el-tag')?.innerText.trim() || '',
    sweep: window.__t || null
  })`))
  console.log('  [INFO] 撤销后头部标记: ' + JSON.stringify(after.headTags))
  after.headTags.some((t) => t.includes('机器产出')) ? ok('撤销后回到「当前为机器产出」') : bad('撤销后标记未回退: ' + JSON.stringify(after.headTags))
  !after.badge ? ok('页签角标已清零') : bad('角标仍有 ' + after.badge)

  // ---- 8. 控制台与网络
  hdr('8. 控制台与网络')
  const sweep = after.sweep || { errors: [], rejections: [] }
  const errs = [...(sweep.errors || []), ...(sweep.rejections || [])]
  errs.length === 0 ? ok('无控制台报错 / 未捕获异常') : bad('控制台异常: ' + JSON.stringify(errs.slice(0, 3)))
  netBad.length === 0 ? ok('无 4xx/5xx 接口') : bad('异常接口: ' + JSON.stringify([...new Set(netBad)]))

  proc.kill()
  await fetch(`${API}/dramas/${PID}`, { method: 'DELETE', headers: H }).catch(() => {})

  console.log('\n' + '='.repeat(74))
  console.log(`  人工干预面板交互回归： PASS=${PASS_N}  FAIL=${FAIL_N}`)
  console.log('='.repeat(74))
  process.exit(FAIL_N ? 1 : 0)
}

main().catch((e) => { console.error('运行失败:', e); process.exit(2) })
