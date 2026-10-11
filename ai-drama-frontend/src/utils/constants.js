/**
 * 全站常量：能力名、平台名、状态字典、角色。
 *
 * 权威来源是后端（`Capability` 枚举、插件登记的 providerId、各状态枚举）——
 * 页面只许显示中文名，后端返回的 id 是稳定标识符，只改渲染层、不改请求参数。
 */

/**
 * 18 项能力接口的中文名。
 *
 * 权威来源是后端 `Capability` 枚举（com.drama.plugin.api.Capability）——「能力简名 → 中文名」。
 */
export const CAPABILITY_LABELS = {
  // 生产类（绑定 11 道工序）
  ScriptGenerator: '剧本生成',
  ComplianceChecker: '合规检查',
  CharacterDesigner: '角色设定',
  StoryboardGenerator: '分镜脚本',
  ImageGenerator: '文生图（首帧）',
  VideoGenerator: '图生视频',
  QualityInspector: '质量门禁',
  TtsEngine: '配音合成',
  BgmProvider: 'BGM 配乐',
  SubtitleGenerator: '字幕生成',
  VideoComposer: '成片合成',
  // 生产类（不绑定工序）
  SoundFxProvider: '音效',
  LipSyncProcessor: '口型同步',
  // 运营类
  DistributionPlatform: '分发平台',
  AnalyticsProvider: '数据回传',
  Translator: '多语种翻译',
  ContentMetaGenerator: '平台文案',
  // 市场看盘
  MarketDataProvider: '市场看盘数据源',
}

/** 能力中文名（取不到就原样返回简名，绝不显示 undefined）。 */
export function capabilityLabel(key) {
  if (!key) return ''
  return CAPABILITY_LABELS[key] || key
}

/**
 * providerId 的中文名。
 *
 * 权威来源是后端插件登记的 providerId（plugins/*-plugin）。**页面只许显示中文名**：
 * 之前"当前 provider"列、"已装载的 provider"图例、切换下拉全是 silflow / volc-ark /
 * mock-media 这类英文串，对中文用户是纯噪声。
 *
 * 注意：只在本表查不到时才回落原样 id（绝不显示 undefined），
 * 所以新增插件后即使忘了登记，也只是显示英文 id，不会白屏。
 */
export const PROVIDER_LABELS = {
  silflow: '硅基流动',
  'volc-ark': '火山方舟',
  workbuddy: 'WorkBuddy 智能体',
  'local-media': '本地能力（不调用模型）',
  'mock-script': '模拟·剧本',
  'mock-media': '模拟·媒体',
  'mock-distribution': '模拟·分发',
  'real-distribution': '真实分发',
}

/** providerId 中文名（取不到就原样返回，绝不显示 undefined）。 */
export function providerLabel(id) {
  if (!id) return ''
  const key = String(id)
  if (PROVIDER_LABELS[key]) return PROVIDER_LABELS[key]
  // 未登记的新插件：mock-* 至少翻成"模拟·xx"，别让用户直面英文
  if (key.toLowerCase().includes('mock')) {
    const tail = key.replace(/^mock-?/i, '')
    return tail ? `模拟·${tail}` : '模拟'
  }
  return key
}

/** 是否模拟（mock）产出。抽出来共用，避免各页面各写一份 includes('mock')。 */
export function isMockProvider(id) {
  return String(id || '').toLowerCase().includes('mock')
}

/**
 * 市场榜单赛道（market_snapshot.platform）的中文名。
 *
 * 红果一次返回四个赛道，落库时用 hongguo-all / -human / -comic / -ai 区分。
 * 与后端 {@code MarketRadarService.platformLabel} 保持同一套文案 —— 两边不一致时
 * 用户会在「榜单」和「雷达」两个标签页看到同一赛道叫两个名字。
 */
export const MARKET_PLATFORM_LABELS = {
  'hongguo-all': '红果热播榜（综合）',
  'hongguo-human': '红果真人剧榜',
  'hongguo-comic': '红果漫剧榜',
  'hongguo-ai': '红果AI剧榜',
  douyin: '抖音',
  kuaishou: '快手',
  manual: '人工录入',
}

/** 赛道中文名（未登记的 hongguo-* 兜底成「红果·xx」，其余原样返回）。 */
export function marketPlatformLabel(platform) {
  if (!platform) return '—'
  const key = String(platform)
  if (MARKET_PLATFORM_LABELS[key]) return MARKET_PLATFORM_LABELS[key]
  if (key.startsWith('hongguo')) {
    const tail = key.replace(/^hongguo-?/, '')
    return tail ? `红果·${tail}` : '红果'
  }
  return key
}

/** 市场数据源中文名（与后端 MarketRadarService.SOURCE_LABELS 对齐）。 */
export const MARKET_SOURCE_LABELS = {
  'http-json': '授权/自有 JSON 接口',
  hongguo: '红果短剧榜单（公开）',
  manual: '人工录入榜单',
  'seed-demo': '演示种子（编造数据）',
}

/** 数据源中文名。 */
export function marketSourceLabel(id) {
  if (!id) return '—'
  return MARKET_SOURCE_LABELS[String(id)] || String(id)
}

/** 该数据源是否为「编造数据」（种子），用于标黄警示。 */
export function isSeedSource(id) {
  return String(id || '') === 'seed-demo'
}

/** 老剧集项目状态标签色（管理后台「剧目状态分布」仍用）。 */
export const PROJECT_STATUS_TAG = {
  CREATED: 'info',
  RUNNING: 'primary',
  COMPLETED: 'success',
  FAILED: 'danger',
  SUSPENDED: 'warning',
  CANCELLED: 'info',
}

/** 角色。 */
export const ROLES = {
  ADMIN: '管理员',
  EDITOR: '内容编辑',
  REVIEWER: '内容审核',
}

/** 模型选型策略。 */
export const STRATEGY_LABELS = {
  COST_FIRST: '成本优先',
  TIME_FIRST: '时间优先',
  QUALITY_FIRST: '质量优先',
  BALANCED: '均衡',
}

/** 通知级别。 */
export const NOTICE_LEVEL_TAG = {
  INFO: 'info',
  SUCCESS: 'success',
  WARN: 'warning',
  ERROR: 'danger',
}
