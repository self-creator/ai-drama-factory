/**
 * 全站常量：11 道工序、状态字典、角色、平台。
 *
 * ⚠ 11 个阶段必须与后端 StageKey 完全一致 —— README §3.2 的前端坑正是
 *   "后端不返回 stages 字段，前端必须本地补齐"，所以这里就是**唯一权威来源**。
 */

/** 11 道生产工序，顺序即执行顺序。 */
export const STAGES = [
  { key: 'SCRIPT', label: '剧本生成', icon: 'EditPen' },
  { key: 'COMPLIANCE', label: '合规检查', icon: 'CircleCheck' },
  { key: 'CHARACTER', label: '角色设定', icon: 'User' },
  { key: 'STORYBOARD', label: '分镜脚本', icon: 'Grid' },
  { key: 'IMAGE', label: '文生图（首帧）', icon: 'Picture' },
  { key: 'VIDEO', label: '图生视频', icon: 'VideoCamera' },
  { key: 'QUALITY', label: '质量门禁', icon: 'Medal' },
  { key: 'TTS', label: '配音合成', icon: 'Microphone' },
  { key: 'BGM', label: 'BGM 配乐', icon: 'Headset' },
  { key: 'SUBTITLE', label: '字幕生成', icon: 'Document' },
  { key: 'COMPOSE', label: '成片合成', icon: 'Film' },
]

export const STAGE_LABELS = Object.fromEntries(STAGES.map((s) => [s.key, s.label]))
export const STAGE_ORDER = STAGES.map((s) => s.key)

/**
 * 18 项能力接口的中文名。
 *
 * 权威来源是后端 `Capability` 枚举（com.drama.plugin.api.Capability）——「能力简名 → 中文名」。
 * 注意这跟 STAGE_LABELS 是两套键：工序键是 SCRIPT/COMPOSE，能力键是 ScriptGenerator/VideoComposer。
 * 之前误用 STAGE_LABELS[capability] 取值恒为 undefined，页面上直接显示英文简名。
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

/** 项目状态。 */
export const PROJECT_STATUS_LABELS = {
  CREATED: '已创建',
  RUNNING: '生产中',
  COMPLETED: '已完成',
  FAILED: '失败',
  SUSPENDED: '已挂起（欠费）',
  CANCELLED: '已取消',
}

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

/** 资产类型。 */
export const ASSET_LABELS = {
  IMAGE: '首帧图',
  VIDEO: '镜头视频',
  VOICE: '配音',
  BGM: '配乐',
  SUBTITLE: '字幕',
  FILM: '成片',
  COVER: '封面',
}

/** 分发单状态。 */
export const DIST_STATUS_LABELS = {
  DRAFT: '草稿',
  SCHEDULED: '已排期',
  PUBLISHING: '发布中',
  PUBLISHED: '已发布',
  FAILED: '失败',
  CANCELLED: '已取消',
}

export const DIST_STATUS_TAG = {
  DRAFT: 'info',
  SCHEDULED: 'warning',
  PUBLISHING: 'primary',
  PUBLISHED: 'success',
  FAILED: 'danger',
  CANCELLED: 'info',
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
