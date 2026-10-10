# gen-cam · 运镜语言（分镜层提示词 + 机判门禁）经验库

> **定位**：管"分镜里写的运镜对不对"。与 `accept-lipsync`（口型）、`upscale`（超分）同级；
> 成片级"动没动"由 `motion_scan.py`（反 PPT 轮播）负责，互不重复。
> **闭环对象**：`SilflowNovelAdapter.sbSystem` 运镜硬约束 8~12 条 + `shotlang_check.py` 门禁。

## 来源与查证（2026-10-11，GitHub 调研）

| 来源 | 许可 | 采纳了什么 | 弃用了什么 |
|---|---|---|---|
| Rylaispirit/cinematic-video-prompt-skill | **MIT** | 硬规则：一镜一主运镜、速度匹配时长、镜头/运动词表分类 | 越南语词表、按模型路由（我们只有 H3） |
| jordangaston/claude-plugins (ai-camera-movement) | 未标 License（0★） | **概念**：四段式 [运动+速度+构图约束+落幅]；运镜块与场景描述分离 | 46 块原文（无 License 不抄） |
| zhaojinze86-code/xiaoze-prompt | **无 LICENSE** | **原则**（行业常识不涉版权）：谁说话切给谁、谁承受切反应、内心旁白闭嘴、锁定轴线 | 任何原文文本（无 License 不采） |
| SamurAIGPT/generative-media-skills (cinema-director) | **MIT** | 守卫：运动相容性（矛盾运动禁同镜）、物理可信度 | muapi 平台路由脚本 |
| YouthInnoLab/Continuity-Inspector | 未深查 | 否决了"视觉轴线机判"路线：需云 VLM 逐镜看画面，成本高误判高 ⇒ 轴线只做**结构层字段约束+WARN**，不做视觉机判 | 整套 Gemini 云方案 |

**结论**：提示词硬约束的文本全部自写（口径取自上述来源的规则概念），门禁自研
（`shotlang_check.py`，CPU 零烧卡）。装进项目的对应改动见 changelog.md。

## 经验条目

### [规律] AI 视频模型对运镜四段式响应最好（2026-10-11，来源：多仓库共识）
显式给出「运动+速度+移动中保持谁可读+落幅」时出片可控性最高；"电影感/缓慢推进"
这类含糊词产生随机运动。⇒ 已回注 sbSystem（cam 字段 + visual 运镜段，第 8~12 条硬约束）。

### [规律] 速度必须匹配时长（本仓库推导）
frames≤72（3s）的镜摇不完 crane/orbit/whip。H3 出片 2~6 秒/镜 ⇒ 复杂运镜只给长镜，
情绪静场（对峙/对白）优先 static + 表演。⇒ 已回注 sbSystem 第 9 条 + shotlang B 类判据。

### [规律] 轴线机判止步于结构层（2026-10-11 决策）
视觉确认 180° 规则需逐镜跑 VLM（云 API 或本地 Qwen-VL），成本高且误判率高；
当前只做：正反打镜 visual 朝向交替约束（提示词）+ 同景别同角色连续拍 WARN（门禁 E 类）。
若后续 WARN 大量出现且人工确认真有越轴，再评估上视觉机判。

### [单例] 禁忌之夏 19 镜全部无运镜指令（2026-10-11 取证）
分镜 visual 只有景别，H3 模板运镜词频 0 ⇒ 该片运镜全随机。首部带 cam 的工单
出来后，对比 gen 一次通过率，验证 cam 字段是否降低 H3 随机运镜翻车率。
