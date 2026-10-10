# gen · 场景层经验（sceneSpec 空间状态）

> sbSystem 约束：第 18~19 条（sceneSpec 对象表 / 锚点原词复用）｜门禁判据：H1/H2/H3
> 下游消费：NovelDirectService.runAssets 场景图 prompt（sceneSpec 细节直喂生图）。

## 方法论（已回注 sbSystem，勿删）

- **sceneSpec 对象表**（Qwen3-VL 模板三字段扩展）：location 精确到拍摄地 + timeOfDay
  具体时段 + light 光源方向色温 + anchors 3 件可见环境实物 + weather。全篇同场景
  字段不换 = 空间不漂移。旧版 `scenes` 只是 ID 字符串、场景无状态是实锤缺口。
- **锚点原词复用**：visual 引用环境实物用 anchors 里的原词（"幌子"不写成"旗子"），
  同一实物两种写法=两次生成两个道具。
- **场景图直喂**：runAssets 场景图 prompt 现在由 sceneSpec 拼装（location+时段+光源+
  天气+anchors），比旧版"场景 ID 裸拼"信息量大一个量级——场景图一致性同步受益。

## 经验条目（digest 进料，过目后粘贴）

- **[规律·2 次命中] H4 示例污染**（2026-10-11 禁忌之夏 v2/v3 连续命中）：v2 把示例场景
  「雪镇街口」+ anchors（拴马桩/幌子/雪堆）逐字抄进 sceneSpec；v3 示例 ID 换成 s01 后，
  **location 示例措辞「某市某街东段」仍被拼接照抄**——示例里任何具体措辞都会被当模板。
  ⇒ **已回注** sbSystem（location 示例改"按本剧剧情自拟" + 第 18 条显式禁令）+
  shotlang H4 哨兵扩词。**教训：prompt 示例里永远不要出现会被抄的具体名词。**
- **[单例] H5 场景碎片化**（v3 实证）：一间卧室被拆成 z01~z08 八个场景 ID（location
  全相同）——模型把"每镜填 scene"理解成"每镜造新场景"。连带 K5 定场判据误报 6 条。
  ⇒ **已回注** sbSystem 第 18 条（同一物理空间一个 ID，sceneSpec 一般 2~4 个）+
  shotlang H5 判据（location 重复 WARN）。观察下次是否复发。
- **[单例] 场景归属错标**（同上）：zd-08 内容是"陈宇门外询问"却标 scene=卧室——
  门外场景被并入卧室。观察下次是否复发，复发则在 sbSystem 加"每个物理空间一个场景 ID"约束。
