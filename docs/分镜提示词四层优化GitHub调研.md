# 分镜提示词四层优化与检验 —— GitHub 分层调研报告

> 2026-10-11 · 人物形象 / 动作 / 场景 / 人物相对位置（blocking）四层分别调研
> 结论先行：**四层全部可行，且每一层都有「提示词写法」+「可机判检验」两半**。
> 我们已有 chars 锚点字段（人物层半成品），动作散在 visual 散文里，场景与 blocking 完全空白。

---

## 一、人物形象层（Character / 身份锚点）

### 调研发现

| 来源 | 许可 | 核心方法 |
|---|---|---|
| **nigo-studio/ai-film-skills**（CROW LINE 动作片产线） | **MIT ✓** | ① Character Brief → 超详细展开 → **三面板定妆图**（胸像/全身正/全身背） riding as identity reference on everything；② 实战教训：**「no X」负向词会注入 X 反而翻车**——要删某物就删掉引入它的那句话 |
| fal-ai-community/skills → character-design | 待核 | **ANCHOR/VARIABLE 二分**：`CHARACTER ANCHOR`（年龄/脸型/眼型/发/体型/标志服装）**不可变**；`SHOT VARIABLE`（表情/动作/服装变化/环境/机位/光线）每镜换。身份变了 → 加强 anchor 或换参考图工作流，**不是**加更多风格词 |
| Adityaraj0421/…-director → ai-character-sheet-generator | 待核 | Locked sheet：身份+视觉属性锁死，四角度（正/侧/背/3/4）同光线同背景 |
| devlitus character-generator | 待核 | **Consistency Reviewer**：每张生成图与参考打分（身份/服装/姿势），低于阈值自动重生——**机器可判的一致性闭环** |

### 映射到我们产线

- **已有**：`chars` 锚点字段（"40字内外貌锚点，一次定死全剧复用"）——方向对了，但只有一层。
- **可升级**（按 ANCHOR/VARIABLE 二分）：
  1. `chars` 锚点升级为**双段结构**：锚定段（脸/发/体型/标志服装，跨镜一字不改）+ 状态段（当前镜表情/服装状态）；
  2. **禁止负向词**：visual/锚点里不写"没有胡子的"这类 no-X（nigo-studio 实战教训，直接回注 prompt 约束）；
  3. **门禁可机判**：跨镜检查同一角色锚定段文本一致性（我们 chars 是 dict，天然可 diff——检查同一角色描述在各镜 visual 中是否出现矛盾词）；表情词进 visual 属 variable，不做跨镜一致要求。

---

## 二、动作层（Action / Motion）

### 调研发现

| 来源 | 许可 | 核心方法 |
|---|---|---|
| **Emily2040/seedance-2.0 → seedance-motion** | **MIT ✓**（frontmatter 明示） | ① **Motion Contract**：主体/动作/力度/时点/**物理后果**/连续性/终点，七要素缺一不可；② 物理前置：写因让模型算果（"橡木门关上→烛焰压弯"），一个因带 2~3 个可见果 > 三个独立动作；③ **三拍时序**：铺垫→动作→改变后的终态；④ **稳定性规则**：手/脸/Logo 在多动作时漂移——口型镜**锁机位**、手保持简单姿势；⑤ **序列状态**：已完成的动作不许重放，未完动作从上一镜终态续 |
| nigo video-prompt-director（MIT） | MIT ✓ | 事件按秒分段脚本（staged event script） |
| Qwen3-VL JSON 模板（kombitz） | 博客 | `action_sequence`：**逐秒动作** `"0-1s: 主体+动作"`——5 秒短片提升张力的实测写法 |

### 映射到我们产线

- **现状**：动作散在 visual 散文里，无"后果"、无终点状态、无逐秒结构。
- **可升级**：
  1. visual 约束升级为**三拍结构**：镜头必须有"改变后的终态"（motion 落地才算故事推进了一拍）；
  2. **情绪词→可拍动作**：禁"她很紧张"，要"吸气、攥紧杯子、移开视线"（seedance-motion 弱短语→强短语表）；
  3. 口型镜锁机位——与我们 accept 口型门直接呼应（H3 台词镜本来就最怕脸漂）；
  4. **门禁可机判**：台词镜（lines 非空）visual 含"锁机位/static"提示 → 与运镜门 B 类呼应；逐秒动作属 LLM 产出结构，可要求 storyboard 加 `beats` 数组（每秒一拍）后机判帧数吻合。

---

## 三、场景层（Scene / Environment）

### 调研发现

| 来源 | 许可 | 核心方法 |
|---|---|---|
| Replicate prompt-videos（经 luokai0 转载） | 待核 | 七层场景描述：主体/环境/动作/风格/机位/构图/氛围；**指名代替词**（"穿红夹克的女人"，忌"她"）；升级节奏 wide→medium→closeup；**音频四层**（对白/环境音/音效/配乐）不提示模型就瞎猜 |
| video2prompt anatomy | 博客 | **调试规则**：主体漂移→收紧身份词；环境泛化→加**空间锚点**而非氛围词；机位随机→一路径一时值 |
| Qwen3-VL JSON 模板 | 博客 | scene 三字段：location 精确到拍摄地 + time_of_day 具体时段 + environment 氛围细节 |
| Anil-matcha screenplay 模板 | 待核 | 场景约束检查：**禁复杂肢体交互**（拥抱/摔跤）于同镜，拆镜 |

### 映射到我们产线

- **现状**：`scenes` 只是场景 ID 字符串数组（"雪镇街口"），**场景无状态**——同一场景第 5 镜和第 18 镜各写各的，天气/光源/道具摆放可能漂。
- **可升级**：
  1. `scenes` 从 ID 数组升级为 **scene 对象表**：`{id, location, timeOfDay, 光源, 环境锚点(3件可见实物), 天气}`，每镜 visual 引用 scene id，锚点跨镜复用；
  2. **代词禁令**：visual 必须指名角色，不写"她抬头"（我们分镜是给 H3 的，H3 同样吃代词歧义——这可能是角色互换/脸漂的隐性诱因之一）；
  3. **门禁可机判**：visual 中出现裸代词（"他/她/他们"打头）→ FAIL/WARN；台词镜可对照音频四层检查环境音提示存在（低优先）。

---

## 四、人物相对位置层（Blocking / 空间调度）

### 调研发现（这层收获最大）

| 来源 | 许可 | 核心方法 |
|---|---|---|
| **livingghost/series-continuity-director → blocking-and-coverage** | **许可证未核实**（概念可取） | ① **Blocking 表**：每镜记 起点+朝向 / 路径或定姿 / 接触与遮挡 / 终点+朝向 / 屏幕方向；② **空间坐标记录**：地标世界位置→主镜头屏幕位置→允许移动路径→遮挡风险；③ **轴线选择**：轴线可由对峙二人/人与目标物/移动路径/桌面门口等主导接触线定义；④ **出入画规则**：出画右→下一镜仍从右入（否则读作反向），转向须先给转身镜；⑤ **权力调度**：距离/高度/占画幅/谁迫使谁移动——不必只靠仰拍俯拍 |
| **Higgsfield《Hell Grind》95 分钟 AI 电影开源流程** | 官方公开 | ① **GEO SPATIAL LAYOUT 空间地图锁死**：人物-祭坛距离 3 米、摄影机位置写死，**每条 prompt 原样携带一个字不改**；② **每场景开头 1 秒空宽镜**让模型"认片场"（谁站哪/道具在哪/光从哪来），省数小时抽卡；③ **五层调度表**：角色层（几个人）→空间层（各站哪）→道具层（状态）→镜头层（怎么动）→风格层（收在什么质感）；④ 角度用度数不用焦距（"84°广角"比"35mm"稳） |
| **smixs/visual-skills（Seven Laws）** | **许可证未核实** | 场景公式 desire+obstacle+**geometry**+gaze+rhythm；Fincher：每次运镜必须回答"什么变了"否则静止；Spielberg：混乱中观众也必须知道 主角/威胁/出口 在哪 |
| nolanx scene-blocking-and-staging | 待核 | 每次移动必须对应目标或情绪变化；**情绪 re-blocking**：权力转移时改距离与分层 |

### 映射到我们产线

- **现状**：**完全空白**——shots 里没有任何位置/朝向/距离字段，轴线约束只靠上轮加的一句 prompt（朝向交替）。
- **可升级**（分两档）：
  - **轻量档（推荐先做）**：shot 加 `blocking` 字段 `{who:["苏青:床沿坐,朝左","林婉:跪地毯,朝右"], landmark:"床-地毯-酒杯"}`——正反打/轴线/出入画由此可机判（同场景镜间 blocking 表朝向一致性=轴线机判的结构层替代，不用 VLM）；每场景首镜 visual 强制"空宽镜定场"（Hell Grind 1 秒认片场法）。
  - **重量档（不做）**：GEO 全片空间地图锁死 + 逐米距离——适合 95 分钟长片重资产流程，我们 12~40 镜短剧用轻量档够。

---

## 五、四层合起来看：一个完整的分镜 schema 升级方案

```
shot = {
  id, shot_id, frames, events, lines,          ← 现有
  visual, visualBasis, characters,             ← 现有（升级：禁代词、禁 no-X、三拍结构）
  cam {move, speed, framing},                  ← 上轮已加（运镜四段式）
  blocking {who:[角色:位置+朝向], landmark},    ← 新（blocking 层，机判轴线）
  beats ["0-1s:...", "1-3s:..."]               ← 可选（动作层逐秒，先不强制）
}
chars = { 角色名: {anchor:"不可变锚定段", state:"本镜状态"} }   ← 人物层升级
scenes = { id: {location, timeOfDay, light, anchors[], weather} } ← 场景层升级
```

### 各层门禁可行性（shotlang_check.py 可扩展的判据）

| 层 | 机判判据 | 烧卡 |
|---|---|---|
| 人物 | 同角色 anchor 跨镜 diff 非空≠矛盾；visual 禁 no-X 负向词 | 否 |
| 动作 | 台词镜要求 static/锁机位提示；beats 与 frames 吻合（若采用） | 否 |
| 场景 | visual 引用的 scene id 必须存在；裸代词打头 FAIL；同场景跨镜锚点词复现率 | 否 |
| blocking | 同场景连续镜朝向交替（结构层轴线）；出入画方向连续性；每场景首镜定场提示 | 否 |

全部纯文本机判，不烧 GPU，与 shotlang_check.py 同架构外挂扩展。

## 六、执行建议（按收益/成本排序）

1. **人物层**：chars 锚点双段化 + no-X 禁令（改动最小，脸漂是我们最贵的失败模式）
2. **场景层**：代词禁令 + scene 对象表（代词歧义可能是角色互换的隐性诱因）
3. **blocking 层**：轻量 blocking 字段 + 定场镜约束 + 轴线结构机判
4. **动作层**：三拍结构写进 prompt 约束（beats 逐秒字段可选后置）

每层都遵循同一闭环：**prompt 约束（sbSystem）→ 结构字段（storyboard schema）→ 机判门禁（shotlang 扩展）→ FAIL 经验回注（knowledge/directing）**。

---
### 许可证台账（2026-10-11 查证）
- MIT 确认：nigo-studio/ai-film-skills、Emily2040/seedance-2.0（seedance-motion frontmatter）、jordangaston 之外上轮已核的 Rylaispirit/SamurAIGPT
- 许可证未核实（抓取被挡）：smixs/visual-skills、livingghost/series-continuity-director、fal-ai-community/skills、luokai0 转载的 Replicate skill —— **只取方法论概念，不抄任何原文文本**；后续若要引用文本先补核许可证
