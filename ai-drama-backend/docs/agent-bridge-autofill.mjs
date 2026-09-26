#!/usr/bin/env node
//
// WorkBuddy Agent 交接通道 · 夹具自动应答器（给冒烟测试用）
// ---------------------------------------------------------------
// 生产形态是「智能体逐条读请求、逐条产出」——那是 docs/agent-bridge.mjs 的用法。
// 但每次回归都靠人一条条产，就不可重复了。所以这里给一个**夹具驱动**的应答器：
// 按能力名去夹具目录取产出，写回 outbox，让"通道本身是否通"变成一条可重复的命令。
//
//   node docs/agent-bridge-autofill.mjs --fixtures <夹具目录> [--once]
//
// 夹具目录约定（文件名 = 能力简名）：
//   ScriptGenerator.json        剧本产出（JSON）
//   ComplianceChecker.json      合规产出（JSON）
//   CharacterDesigner.json      角色产出（JSON 数组）
//   StoryboardGenerator.json    分镜产出（JSON）
//   QualityInspector.json       质检产出（JSON）
//   ImageGenerator.json         首帧图：{"assets":[{"sourceFile":"...","destName":"...","mimeType":"image/png","metaJson":"..."}]}
//                               sourceFile 会被**真的拷进 mediaDir**，回写的 file 是相对 mediaDir 的路径
//
// ⚠️ 夹具是**罐头内容**，不是模型当场生成的。它证明的是「通道 + 契约 + 下游接线」通，
//    不是「模型产出质量好」。要验后者，用 docs/agent-bridge.mjs 逐条产出。
//
// 退出条件：--once 处理完当前所有待办即退；否则空闲 --idle-sec 秒（默认 25）后退出。

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  return i >= 0 ? process.argv[i + 1] : fallback
}
const once = process.argv.includes('--once')

// 夹具默认在 docs/handoff-payloads/（**入库**目录，不是 .run/）——
// 否则新克隆的机器没有夹具，"最简测试方案"就跑不起来。
const fixtures = arg('fixtures', path.resolve(HERE, 'handoff-payloads'))
const root = path.resolve(
  arg('dir', process.env.WORKBUDDY_BRIDGE_DIR || path.resolve(HERE, '..', 'drama-server', 'work', 'agent-bridge')),
)
const idleSec = Number(arg('idle-sec', '25'))
const maxSec = Number(arg('max-sec', '900'))

// mediaDir：demo 档是 ./data-demo，默认档是 ./data。运行目录固定是 drama-server/。
const mediaDir = path.resolve(arg('media-dir', path.resolve(HERE, '..', 'drama-server', 'data-demo')))

const inbox = path.join(root, 'inbox')
const outbox = path.join(root, 'outbox')

const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a)

function pending() {
  if (!fs.existsSync(inbox)) return []
  return fs
    .readdirSync(inbox)
    .filter((f) => f.endsWith('.req.json'))
    .sort()
    .map((f) => JSON.parse(fs.readFileSync(path.join(inbox, f), 'utf8')))
}

function writeResponse(callId, res) {
  fs.mkdirSync(outbox, { recursive: true })
  const target = path.join(outbox, `${callId}.res.json`)
  const tmp = target + '.tmp'
  fs.writeFileSync(tmp, JSON.stringify(res, null, 2), 'utf8')
  fs.renameSync(tmp, target)
}

function replyText(req) {
  const file = path.join(fixtures, `${req.capability}.json`)
  if (!fs.existsSync(file)) return false
  const raw = fs.readFileSync(file, 'utf8')
  let parsed
  try {
    parsed = JSON.parse(raw)
  } catch (e) {
    log(`✗ 夹具不是合法 JSON: ${file} — ${e.message}`)
    return false
  }
  writeResponse(req.callId, {
    ok: true,
    providerId: req.providerId,
    model: req.model,
    summary: `夹具产出 ${req.capability}（WorkBuddy 交接通道冒烟）`,
    payloadJson: JSON.stringify(parsed),
    estimated: false,
    agentNote: `docs/agent-bridge-autofill.mjs 用夹具 ${path.basename(file)} 应答`,
  })
  return true
}

function replyImage(req) {
  const file = path.join(fixtures, 'ImageGenerator.json')
  if (!fs.existsSync(file)) return false
  const spec = JSON.parse(fs.readFileSync(file, 'utf8'))
  const assets = []
  for (const a of spec.assets || []) {
    const src = path.isAbsolute(a.sourceFile) ? a.sourceFile : path.resolve(fixtures, a.sourceFile)
    if (!fs.existsSync(src)) {
      log(`✗ 首帧图源文件不存在: ${src}`)
      return false
    }
    const destName = a.destName || path.basename(src)
    const rel = path.posix.join('workbuddy', req.projectId, destName)
    const destAbs = path.join(mediaDir, rel.split('/').join(path.sep))
    fs.mkdirSync(path.dirname(destAbs), { recursive: true })
    fs.copyFileSync(src, destAbs)
    assets.push({
      assetType: a.assetType || 'IMAGE',
      file: rel,
      mimeType: a.mimeType || 'image/png',
      metaJson: a.metaJson || '{}',
    })
    log(`  首帧图已落盘 ${destAbs}（${fs.statSync(destAbs).size} 字节）`)
  }
  if (!assets.length) return false
  writeResponse(req.callId, {
    ok: true,
    providerId: req.providerId,
    model: req.model,
    summary: `首帧图 ${assets.length} 张（WorkBuddy 交接通道冒烟）`,
    payloadJson: JSON.stringify({ count: assets.length }),
    assets,
    estimated: false,
    agentNote: 'docs/agent-bridge-autofill.mjs 用夹具应答',
  })
  return true
}

log(`交接根目录 ${root}`)
log(`夹具目录   ${fixtures}`)
log(`mediaDir   ${mediaDir}`)
log('')

let replied = 0
let lastActivity = Date.now()
const started = Date.now()

while (true) {
  const items = pending()
  let handledThisRound = 0
  for (const req of items) {
    const ok = req.capability === 'ImageGenerator' ? replyImage(req) : replyText(req)
    if (ok) {
      log(`✓ 已应答 ${req.callId}（${req.capability}${req.stage ? ' · ' + req.stage : ''}）`)
      replied++
      handledThisRound++
      lastActivity = Date.now()
    } else {
      log(`… 待智能体产出：${req.capability}（夹具缺 ${req.capability}.json）callId=${req.callId}`)
    }
  }

  if (once && handledThisRound === 0) break
  const idleFor = (Date.now() - lastActivity) / 1000
  if (replied > 0 && idleFor >= idleSec) {
    log(`空闲 ${idleSec}s 且已有产出，退出（共应答 ${replied} 条）`)
    break
  }
  if ((Date.now() - started) / 1000 >= maxSec) {
    log(`达到最大运行 ${maxSec}s，退出（共应答 ${replied} 条）`)
    break
  }
  await new Promise((r) => setTimeout(r, 1000))
}

if (replied === 0) {
  log('没有任何请求被应答 —— 检查后端是否以 --drama.model.provider=workbuddy 启动')
  process.exitCode = 1
}
