# GitHub 运镜提示词 Skill 与运镜门禁调研 —— 及 ai-drama 武装落地

> 2026-10-11 03:30 · 调研 + 落地一次完成 · 提交：ai-drama `404ac1f` / prodline-capability `1672762`

## 一、调研结论（5 候选对比，许可证核验后取其优）

### 提示词类

| 候选 | 许可 | 核心价值 | 处置 |
|---|---|---|---|
| **Rylaispirit/cinematic-video-prompt-skill**（★推荐读） | **MIT** | 700+ 电影镜头术语：60+ 运镜词带 when-to-use；硬规则（一镜一主运镜、速度匹配时长、角色描述跨镜一致） | **采纳规则**，写进分镜硬约束 |
| jordangaston/claude-plugins → ai-camera-movement | 未标 License（0★） | **四段式运镜公式**：[运动]+[速度]+[移动中保持谁可读]+[落幅]；46 个运镜块；运镜块与场景描述分离可复用 | **采纳概念**（无 License 不抄原文），四段式进 prompt |
| zhaojinze86-code/xiaoze-prompt（中文短剧） | **无 LICENSE** | 说话者切镜原则（谁说话切给谁/谁承受切反应/内心旁白闭嘴）、轴线锁定、15s 容量审核 | **只取常识性原则**（镜头语言属行业常识，不涉版权），不采任何原文文本 |
| SamurAIGPT/generative-media-skills → cinema-director | **MIT** | 情绪→景别/运镜/光线意图映射表；**运动相容性守卫**（矛盾运动禁同镜） | **采纳守卫逻辑**进门禁 |
| fal-ai-community/skills → cinematography | MIT | SCLCAM 六层结构 | 只取结构思想，平台绑定部分弃用 |

### 门禁类

| 候选 | 结论 |
|---|---|
| YouthInnoLab/Continuity-Inspector（Gemini 多模态逐镜看画面，查 180° 轴线/道具连续性） | **否决**：依赖云 VLM 逐镜分析，成本高、误判率高、不适合本机产线 |
| nolanx.ai continuity-editing-axis-match | 轴线规划知识吸收进门禁 E 类（跳切 WARN） |
| Shotblock（3D previs） | 思路认可（镜头决策结构化而非散文），但整工具过重，不引入 |
| Vincentwei1021/video-shotcraft | 反向工具（成片→分镜），与需求不符 |

**本仓库已有**：`motion_scan.py`（成片级运动量门禁，反 PPT 轮播）——管"动没动"；
本次新增门禁管"运镜语言对不对"，两者互补不重复。

## 二、取证：我们原来的缺口

- 禁忌之夏 19 镜 `visual` 字段只有景别（全景/中景/特写）+ 动作描述，**零运镜指令**；
- H3 模板运镜/镜头/推拉摇移词频全为 0 ⇒ **生成期运镜全凭模型随机**；
- shots 无结构化镜头字段 ⇒ 无法机判运镜相容性/节奏。

## 三、武装落地（三件套）

### ① 提示词层：`SilflowNovelAdapter.sbSystem` 运镜硬约束 8~12 条
- shot JSON 新增 **`cam` 字段** `{move, speed, framing}`（结构化，机判前提）；
- visual 增加**四段式运镜段**：运动 + 速度 + 移动中保持谁可读 + 落幅；
- 一镜一主运镜（矛盾对禁止同镜）；速度匹配时长（≤3s 只许 static/slow，复杂运镜
  crane/orbit/whip 须 frames≥120）；情绪静场优先 static+表演；
- 说话者切镜 + 正反打朝向交替（轴线约束进 prompt）+ 景别节奏（钩子必特写/大全景、
  禁连续 3 镜同景别）。

### ② 门禁层：`prodline-capability/plugins/drama-ext/shotlang_check.py`（新）
分镜级、CPU 零烧卡、gen 之前拦截（省 GPU），六类判据：

| 类 | 判据 | 级别 |
|---|---|---|
| A | cam.move 矛盾对（推+拉/dolly in+out/左+右…） | FAIL |
| B | 速度-时长失配（短镜复杂运镜） | FAIL |
| C | move≠static 但 framing 空 | FAIL |
| D | 连续 3 镜同景别；开场 3 镜无钩子景别 | WARN/FAIL |
| E | 连续两镜同角色同景别（疑似跳切，提示查轴线） | WARN |
| F | cam 字段缺失（老工单） | WARN 不误伤 |

外挂模式（仿 motion_scan，不动 flow 一行）。
**验证**：禁忌之夏真实分镜 → WARN 3 条（0/19 有 cam、zd-05/15 疑似跳切，符合预期）；
注入已知坏输入 → 5 条 FAIL 精准命中 A/B/C 三类，exit 2 —— **门禁有牙**。

### ③ 经验沉淀：`knowledge/directing/gen-cam.md`
来源对照表（含否决决策）+ 置信度分级：四段式=多仓库共识[规律]；速度-时长匹配=
本仓库推导[规律]；轴线视觉机判=否决路线（决策留痕）；禁忌之夏零运镜=[单例]待对比。
SKILL.md 资源地图已加行，changelog 已追加。

## 四、上线状态

- real-model-plugin 重新打包上线（停服→打包→重启，8080 干净启动 0 异常）；
- **下一部工单起，分镜自动带运镜段与 cam 字段，shotlang 门禁可先行手跑**：
  `python plugins/drama-ext/shotlang_check.py --storyboard 分镜.json`
- 待验证（gen-cam.md 已挂单例追踪）：带 cam 的首部工单 gen 一次通过率 vs 禁忌之夏。
- **后续可选项**（未做）：把 shotlang_check 挂进 flow 正式门禁链（需动 flow JSON，
  建议观察 1~2 部片误报率后再挂）；轴线视觉机判（维持否决，除非 WARN 大量证实越轴）。
