# gen · H3 原生出片经验

> 动作：`h3native.generateBatch`。576×1024@24fps 原生；主文件无声、音轨在 `-audio.mp4`。
> 模型：MiniMax H3 ref2VA int8_convrot + turbo_v4_step600 + Qwen3-VL 32B nvfp4_awq（文本编码）。

## [规律] `injectLines=true` 是台词门/口型门成立的前提（2026-10-09 用户拍板）

- 台词逐字注入 prompt，让 H3 生成期按词发声+配口型。**关掉它 = 后面 accept 两道门必挂**
  （H3 即兴发声，ASR 对不上、口型对不齐）。排障时先确认工单里这个开关没被关。

## [规律] 模板是「字符串替换→再解析」两段式，不是合法 JSON

- `$WIDTH/$HEIGHT/$LENGTH/$SEED/$PREFIX` 是裸占位符，外部工具直接 `json.load` 会报错——
  属模板格式约定，不是文件损坏。preflight 阶段做的就是"替换后可解析"演练。

## [单例] 生成期抖动是口型 offset 的上游来源

- 首轮 19 镜口型 offset 方向杂（+11/-2/+13/-15/+15/-2/-15，详见 accept-lipsync.md），
  指向 H3 每镜发声起点独立抖动。**经验回注观测点**：若后续两片同向聚集，则该改模板
  （对齐发声起点），那是 gen 节点的锅，不是 accept 的。

## [单例] 参考图选卡影响角色一致性

- refMap 双主角（林婉/苏青/陈宇）按镜分配 1ref/2ref/3ref 模板。g4 参考图台账（relations 边表）
  是核对"哪镜用了谁的卡"的权威来源；换角色/加角色时先看台账再动 refMap。
