# directing 经验库 changelog

## 2026-10-11 · v0.1.0 初建

- 建 `SKILL.md`（读写纪律四护栏）+ accept-asr / accept-lipsync / gen-h3 / upscale 四文件。
- **首条规律级经验**（accept-asr）：whisper 繁体输出导致相似度虚低，6 条 FAIL 中 4 条误判
  （禁忌之夏 19 镜首轮验收实证，离线重放翻转 4/6）。已回注 `shot_accept.py`
  （transcribe initial_prompt + norm t2s 兜底映射表）。
- 首轮样本入库：台词门真 FAIL 2 镜（zd-08「妈……」→ASR「貓」、zd-10「吻我。」→「再持活我」）；
  口型门 7 镜 offset 超限（方向杂，判定为每镜独立抖动 [单例]，同向聚集才升级模板级）。
- 待办：opencc 引入后替换 _T2S_TABLE；「远景/背身镜豁免口型 offset」候选改进等第二部片验证。

## 2026-10-11 · gen-cam 新建
- GitHub 调研运镜提示词 skill 与运镜门禁（5 候选对比、许可证核验），落地三件套：
  sbSystem 运镜硬约束 8~12（cam 字段+四段式+轴线/景别节奏）· shotlang_check.py 分镜级
  门禁（A~F 六类判据，真实分镜 WARN 正确、坏输入 5 FAIL 有牙）· gen-cam.md 经验库。
- 置信度标注：四段式=多仓库共识[规律]；速度-时长匹配=本仓库推导[规律]；
  轴线视觉机判=否决路线（决策记录在案）；禁忌之夏零运镜=[单例]待对比验证。

## 2026-10-11（下午） · 四层全量武装 v0.2.0
- 用户拍板"全都做，最好都能自我进化"。四层（人物/动作/场景/blocking）与运镜同构组装：
  sbSystem 约束 13~22 条 + sceneSpec/blocking/beats 字段 + shotlang 门禁 G/H/I/K 判据
  + 4 个新经验文件（gen-char/motion/scene/block.md）。
- **chars 锚点保持字符串**（NovelDirectService.runAssets 直接拿值拼定妆卡 prompt，
  改对象结构会打碎定妆链路）——人物层语义收紧（只写不可变锚定+禁状态词禁 no-X），
  状态段归 visual。
- **sceneSpec 并行对象表**（scenes ID 列表保持兼容）：runAssets 场景图 prompt 升级为
  location+时段+光源+天气+anchors 拼装。
- **--digest 进料口**：门禁输出按层聚合为可直接粘贴进 gen-*.md 的 [单例] 候选条目——
  经验沉淀从"人工观察"降为"跑一次门禁复制粘贴"。
- 门禁三路验证：禁忌之夏旧分镜 WARN 6 条不误伤（抓出 2 处从句代词）；坏输入注入
  4 FAIL 精准命中（K2/B/H2）；新格式好输入 0 FAIL（连测试句里的"她摔门而去"都被
  G2 抓住）。

## 2026-10-11（04:10） · 同项目 A/B 重拆验证 + 自进化首轮实转
- 用户要求同项目对比新旧提示词。id=7 悬挂态 PRODUCTION_RUNNING→JDBC 回写 DONE（SetStatus.java）
  → screenplay-confirm 重拆（旧分镜已备份 *.oldformat-20261011.json）。
- **v2（四层首跑）**：四层字段 100% 覆盖、prodline check PASS、门禁 0 FAIL；抓出三类新样本：
  A2 visual/cam 矛盾 9 镜、H4 示例污染（雪镇街口）、时长全顶格 144。
- **回注**：sbSystem 8b/12b/18 条 + 示例中性化（s01）+ 门禁 A2/H4 判据 → 打包部署。
- **v3（修复验证）**：污染清除✓ A2 清零✓；又抓出：示例 location 措辞仍被抄（污染升规律）、
  场景碎片化（一间卧室 8 个 ID）、时长改顶格 72（仍无分布）。
- **再回注**：12b 显式配比、18 条"一空间一 ID"、H4 扩词+H5 碎片化判据 → 打包部署。
- 另发现：分镜拆分 LLM JSON 解析失败无重试（v3 首跑死于"JSON 期望 ']'"，重试即过）——
  待办：SilflowLlm 加一次重试。
- **2026-10-11（W0/W1 落地）**：① SilflowLlm 全程重试 ×1 已修（含 6 调用点接线）；
  ② accept-lipsync 新增 [单例]「ffmpeg 帧移修 offset FAIL 实测证伪」——三种物理正确的帧移
  均不能让 gate offset 线性回零，A 档降级实验档（accept_loop.py --experimental 门）。
- **2026-10-11（W2 自进化内建落地）**：① shotlang_check `--store` 自动进料——条目落盘
  `_inbox/<layer>.md`（同轮/跨轮/已回注三层去重）+ `stats.json` 跨源签名计数（单源连发不刷数）；
  ② evolve.py——status 列 ≥2 源升级候选，propose 出回注 unified diff 预览（只预览不落地，人工闸）；
  ③ accept_dashboard.py——一次通过率/翻转率/误报率（>15% 告警）HTML 看板；
  ④ flow novel-adapt/v1 加 g0lang 阶段（gates.shotlangWarn）——A~K 判据 WARN 观察段，脚本从
  gateScript 反推 drama-ext、存量 profile 零新增绑定，任何异常永不阻断；e2e 实测好工单 0 误伤、
  坏工单 FAIL 全抓获。禁忌之夏 v3 进料 10 条（H4/H5 二次实锤 + K5 场景未定场 7 镜新规律候选）。
