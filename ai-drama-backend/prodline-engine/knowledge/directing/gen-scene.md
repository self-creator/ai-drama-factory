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

（暂无。首部四层工单出片后回查：同场景跨镜场景图/成片光线是否还漂，漂了则考虑
把 anchors 数量提到 4~5 或加"禁止新增环境实物"约束。）
