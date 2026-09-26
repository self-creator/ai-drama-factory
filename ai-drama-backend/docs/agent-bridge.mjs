#!/usr/bin/env node
//
// WorkBuddy Agent 交接通道 · 智能体侧命令行
// ---------------------------------------------------------------
// 后端（agent-bridge 插件）把"要模型做的事"写成 inbox/<callId>.req.json，
// 然后阻塞等待 outbox/<callId>.res.json。这个脚本就是那另一半：
// 让你（WorkBuddy 智能体 / 人）在一个终端里看待处理请求、读完整提示词、回写产出。
//
//   node docs/agent-bridge.mjs pending              列出待处理请求
//   node docs/agent-bridge.mjs show <callId>        打印某条请求的完整提示词与期望产出
//   node docs/agent-bridge.mjs reply <callId> <f>   用 f（响应 JSON）回写结果
//   node docs/agent-bridge.mjs dir                  打印交接根目录
//
// 交接根目录默认 <repo>/ai-drama-backend/drama-server/work/agent-bridge
// （插件用 ctx.workDir()/agent-bridge；workDir 是 data / data-demo 的**共同兄弟目录**，
//  所以脚本路径不随 profile 漂移）。可用 --dir 或 WORKBUDDY_BRIDGE_DIR 覆盖。

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))

function bridgeRoot() {
  const flagIdx = process.argv.indexOf('--dir')
  if (flagIdx >= 0 && process.argv[flagIdx + 1]) return path.resolve(process.argv[flagIdx + 1])
  if (process.env.WORKBUDDY_BRIDGE_DIR) return path.resolve(process.env.WORKBUDDY_BRIDGE_DIR)
  return path.resolve(HERE, '..', 'drama-server', 'work', 'agent-bridge')
}

function readJson(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'))
}

function listInbox(root) {
  const dir = path.join(root, 'inbox')
  if (!fs.existsSync(dir)) return []
  return fs
    .readdirSync(dir)
    .filter((f) => f.endsWith('.req.json'))
    .sort()
    .map((f) => readJson(path.join(dir, f)))
}

const short = (s, n = 200) => {
  const t = String(s ?? '').replace(/\s+/g, ' ').trim()
  return t.length <= n ? t : t.slice(0, n) + ' …'
}

function cmdDir() {
  console.log(bridgeRoot())
}

function cmdPending() {
  const root = bridgeRoot()
  const items = listInbox(root)
  console.log(`交接根目录: ${root}`)
  console.log(`待处理请求: ${items.length}`)
  if (!items.length) {
    console.log('（inbox 为空 —— 可能是后端还没提交请求，或产出已被消费并归档到 archive/）')
    return
  }
  console.log('')
  for (const r of items) {
    console.log(`● ${r.callId}`)
    console.log(`    能力   ${r.capability}${r.stage ? ' · 工序 ' + r.stage + '（' + r.stageDisplay + '）' : '（不绑定工序）'}`)
    console.log(`    模型   ${r.model}（providerId=${r.providerId}）`)
    console.log(`    项目   ${r.projectId}`)
    console.log(`    期望   ${r.expect}`)
    console.log(`    截止   ${r.deadlineAt}`)
    console.log(`    要求   ${short(r.user, 240)}`)
    console.log('')
  }
  console.log('用 `show <callId>` 看完整提示词，用 `reply <callId> <响应.JSON> 回写。')
}

function cmdShow(callId) {
  const root = bridgeRoot()
  const file = path.join(root, 'inbox', `${callId}.req.json`)
  if (!fs.existsSync(file)) {
    console.error(`找不到请求: ${file}`)
    process.exit(1)
  }
  const r = readJson(file)
  console.log('─'.repeat(72))
  console.log(`callId      ${r.callId}`)
  console.log(`protocol    ${r.protocol}`)
  console.log(`能力/工序   ${r.capability}${r.stage ? ' · ' + r.stage + '（' + r.stageDisplay + '）' : '（不绑定工序）'}`)
  console.log(`模型        ${r.model}`)
  console.log(`项目        ${r.projectId}`)
  console.log(`期望产出    ${r.expect}`)
  console.log(`提交时间    ${r.createdAt}`)
  console.log(`截止时间    ${r.deadlineAt}`)
  console.log('─'.repeat(72))
  console.log('【system】')
  console.log(r.system ?? '(无)')
  console.log('')
  console.log('【user】')
  console.log(r.user ?? '(无)')
  console.log('')
  console.log('【期望的 JSON 形状 responseSchema】')
  console.log(r.responseSchema ?? '(无)')
  console.log('')
  console.log('【结构化上下文 input】')
  console.log(JSON.stringify(r.input, null, 2))
  console.log('')
  console.log('─'.repeat(72))
  console.log('回写方式：把响应 JSON 写到文件，然后')
  console.log(`  node docs/agent-bridge.mjs reply ${r.callId} <响应.json>`)
  console.log('文本类 payloadJson 放结构化产出；图像类用 assets:[{assetType,file,mimeType,metaJson}]')
}

function cmdReply(callId, resFile) {
  const root = bridgeRoot()
  const reqFile = path.join(root, 'inbox', `${callId}.req.json`)
  if (!fs.existsSync(reqFile)) {
    console.error(`找不到请求: ${reqFile}（callId 拼错？用 pending 看一下）`)
    process.exit(1)
  }
  if (!resFile) {
    console.error('缺少响应文件参数：reply <callId> <响应.JSON>')
    process.exit(1)
  }
  if (!fs.existsSync(resFile)) {
    console.error(`找不到响应文件: ${resFile}`)
    process.exit(1)
  }

  let res
  try {
    res = readJson(resFile)
  } catch (e) {
    console.error(`响应文件不是合法 JSON: ${e.message}`)
    process.exit(1)
  }

  const req = readJson(reqFile)
  const out = { protocol: req.protocol, callId, providerId: req.providerId, model: req.model, ...res }

  // 契约体检：这几条是最容易漏、且漏了会让后端抛异常的
  const problems = []
  const ok = out.ok === true || String(out.ok).toLowerCase() === 'true'
  if (out.ok === undefined) problems.push('缺 ok 字段（true/false）')
  if (ok) {
    if (out.payloadJson === undefined || out.payloadJson === '') {
      problems.push('缺 payloadJson（文本类必须回写结构化产出，不能只给摘要）')
    } else if (typeof out.payloadJson === 'string') {
      try {
        JSON.parse(out.payloadJson)
      } catch {
        problems.push('payloadJson 不是合法 JSON 字符串（注意要先 JSON.stringify，别直接塞对象）')
      }
    } else {
      problems.push('payloadJson 必须是**字符串**（内容是 JSON 文本），当前是对象')
    }
    if (!out.summary) problems.push('缺 summary（会进 task_log 给人看）')
  } else if (!out.error) {
    problems.push('ok=false 时必须给 error 说明')
  }

  const outbox = path.join(root, 'outbox')
  fs.mkdirSync(outbox, { recursive: true })
  const target = path.join(outbox, `${callId}.res.json`)
  const tmp = target + '.tmp'
  fs.writeFileSync(tmp, JSON.stringify(out, null, 2), 'utf8')
  fs.renameSync(tmp, target)

  console.log(`已回写: ${target}`)
  if (problems.length) {
    console.log('')
    console.log('⚠️ 契约体检发现问题（后端会据此抛异常，建议先修再等）：')
    for (const p of problems) console.log(`   - ${p}`)
    process.exitCode = 2
  } else {
    console.log('契约体检通过（ok / payloadJson / summary 齐全）')
  }
}

function cmdPayload(callId, payloadFile, summary, estimated) {
  const root = bridgeRoot()
  const reqFile = path.join(root, 'inbox', `${callId}.req.json`)
  if (!fs.existsSync(reqFile)) {
    console.error(`找不到请求: ${reqFile}（callId 拼错？用 pending 看一下）`)
    process.exit(1)
  }
  if (!payloadFile) {
    console.error('缺少产出文件参数：payload <callId> <产出.JSON>')
    process.exit(1)
  }
  if (!fs.existsSync(payloadFile)) {
    console.error(`找不到产出文件: ${payloadFile}`)
    process.exit(1)
  }

  // 产出文件必须是**合法 JSON**：这里先自己解析一遍，别把非法 JSON 塞进 payloadJson
  const raw = fs.readFileSync(payloadFile, 'utf8')
  let parsed
  try {
    parsed = JSON.parse(raw)
  } catch (e) {
    console.error(`产出文件不是合法 JSON: ${e.message}`)
    process.exit(1)
  }

  const req = readJson(reqFile)
  const auto = typeof parsed === 'object' && parsed !== null && Array.isArray(parsed)
    ? `${req.capability} 产出 ${parsed.length} 条（WorkBuddy 交接）`
    : `${req.capability} 产出（WorkBuddy 交接）`

  const res = {
    ok: true,
    providerId: req.providerId,
    model: req.model,
    summary: summary || auto,
    payloadJson: JSON.stringify(parsed),
    estimated: !!estimated,
    agentNote: `由 WorkBuddy 智能体产出（${new Date().toISOString()}）`,
  }

  const outbox = path.join(root, 'outbox')
  fs.mkdirSync(outbox, { recursive: true })
  const target = path.join(outbox, `${callId}.res.json`)
  const tmp = target + '.tmp'
  fs.writeFileSync(tmp, JSON.stringify(res, null, 2), 'utf8')
  fs.renameSync(tmp, target)
  console.log(`已回写: ${target}`)
  console.log(`  summary = ${res.summary}`)
  console.log(`  payloadJson 长度 = ${res.payloadJson.length}`)
}

const [cmd, a1, a2] = process.argv.slice(2)
function flag(name) {
  const i = process.argv.indexOf('--' + name)
  return i >= 0 ? process.argv[i + 1] : undefined
}
switch (cmd) {
  case 'dir':
    cmdDir()
    break
  case 'pending':
  case 'ls':
    cmdPending()
    break
  case 'show':
    if (!a1) {
      console.error('用法: show <callId>')
      process.exit(1)
    }
    cmdShow(a1)
    break
  case 'payload':
    cmdPayload(a1, a2, flag('summary'), process.argv.includes('--estimated'))
    break
  case 'reply':
    cmdReply(a1, a2)
    break
  default:
    console.log(`WorkBuddy Agent 交接通道

  node docs/agent-bridge.mjs pending              列出待处理请求
  node docs/agent-bridge.mjs show <callId>        打印完整提示词与期望产出
  node docs/agent-bridge.mjs payload <callId> <产出.JSON>   文本类：直接回写产出 JSON
                        [--summary "..."] [--estimated]
  node docs/agent-bridge.mjs reply <callId> <f>   通用：用 f（完整响应 JSON）回写
  node docs/agent-bridge.mjs dir                  打印交接根目录

  可选: --dir <交接根目录>   或环境变量 WORKBUDDY_BRIDGE_DIR`)
}
