# 标准工作流 novel-adapt/v1 节点详查报告 —— 兼论「节点 Skill 正向循环」

> 依据：`prodline-engine/flows/novel-adapt.v1.json`（唯一源版）、`prodline-capability` 各插件源码、
> 正在跑的项目 `20261010-214051-禁忌之夏` 的工单 profile 与实际产物（2026-10-11 02:28 取证）。

---

## 0. 现场快照：这条流现在跑到哪了

| 项 | 值 |
|---|---|
| 项目 | 禁忌之夏（19 镜单集，zd-01 ~ zd-19） |
| 标准流 | `novel-adapt/v1`（挂 g4 参考图台账扩展位） |
| gen 出片 | **已完成**：19 镜三件套（无声 mp4 + 带音轨 -audio.mp4 + 首帧 png），末镜 02:17 |
| accept 验收 | 02:20 出单，**总判 FAIL**（fail-fast） |
| 引擎进程 | 已退出 —— **这是门禁生效，不是故障**：验收不过挡在合片/超分前，没白烧 GPU |
| 本轮 FAIL 分布 | 台词 6 镜 FAIL（zd-08/10/12/14/15/17，ASR 相似度 < 0.4）；口型 7 镜 FAIL（offset 超 ±1 帧，最大 ±15；zd-06/12 脸帧占比不足）；无台词镜 5 镜 SKIP（设计豁免） |
| 验收单修复指令 | 口型门自带方向：如 zd-01「画面需前移 11 帧」——是可执行的修复参数，不是一句"不合格" |

---

## 1. 全景 DAG（一条线 + 两个旁路）

```
source ─▶ graph ─▶ g0 ─▶ boot ─▶ preflight ─▶ gen ─▶ g1 ─▶ accept ─▶ qc
                                                                    │
                     ┌──────────────────────────────────────────────┘
                     ▼
   muxaudio ─▶ assemble ─▶ upscale ─▶ normalize ─▶ srcheck ─▶ subtitle ─▶ burn ─▶ final
                                                                                │
                                                review（人工签核）◀─────────────┘
                                                g4（参考图台账，g1 后并行）
                                                archive / archive_audio（final 后归档）
```

三段式心智模型：**前门 5 关（不烧卡先拦）→ 出片 1 关（唯一烧 GPU 的生成）→ 验收 3 关（不白烧后处理）→ 交付链 8 关**。

---

## 2. 节点详表

### 2.1 前门段（source → preflight，零 GPU）

| 节点 | 动作 | 驱动 | 功能 | 检验内容（不过即拒跑） |
|---|---|---|---|---|
| **source** | `gates.requires` | 纯文件检查 | 模块间交接物齐备 | novelEvents 事件图谱、storyboard 分镜、角色卡目录、场景库四件实存，缺一列清单拒跑 |
| **graph** | `gates.eventGraph` | 纯 JSON 核验 | 分镜事件溯源 | 每镜必须声明 `events`（改编自哪些事件 id）且引用落在图谱内；缺声明/引到不存在 id 即 FAIL。未覆盖事件记 `uncovered` 只记账。**这是"改编自哪段"的机判证据链** |
| **g0** | `gates.storyboard` | 纯文件+JSON | 分镜前置门禁 | 锚点齐备 + visualBasis/角色卡/场景图实存 + 参考图槽位逐张核验；chars 键与角色卡文件词干全等——**无定妆图的角色不得混进 chars**（prompt 可出场，锚点必须真实） |
| **boot** | `drama.comfyBootCheck` | 读 ComfyUI 进程命令行 | 启动参数必选项门禁 | 禁 `--lowvram/--novram/--cpu`；必含大内存三件套 `--disable-mmap --disable-fast-disk --high-ram`（实测缺后两者 25.45GB vs 齐 42.9GB 显存外杠杆）。参数走 drama 插件缺省单一事实源 |
| **preflight** | `drama.genPreflight` | 模板两段式解析演练 | 出片前配置预检 | 模板占位替换后可解析 + 必需变量在位 + 音频真实接入视频容器（防"只出哑片"）+ 双版本后缀非空且不同名（防 muxaudio 拼错轨） |

### 2.2 出片段（gen，唯一烧生成 GPU 的节点）

| 节点 | 动作 | 驱动模型 | 功能 |
|---|---|---|---|
| **gen** | `h3native.generateBatch` | **MiniMax H3**（ComfyUI 工作流）：主模型 `minimax_h3_ref2va_int8_convrot.safetensors`（参考图→视频+音频，int8 量化）+ `minimax_h3_turbo_v4_step600_ema.safetensors`（加速蒸馏）+ **Qwen3-VL 32B**（`nvfp4_awq` 量化，文本编码器）+ audio VAE fp32 / video VAE fp16 | 按 storyboard 批量出片：576×1024@24fps 原生，主文件无声、音轨在 `-audio.mp4`。**参考图按镜自动选 1ref/2ref/3ref 模板**（本片 refMap 双主角林婉/苏青/陈宇定妆照）；`injectLines=true` 把台词逐字注入 prompt——生成期就让 H3 按词发声+配口型（否则后面 ASR/口型验收必挂）；`skipExisting` 断点续传 |

### 2.3 验收段（g1 / accept / qc，烧的是检查算力）

| 节点 | 动作 | 驱动模型 | 检验内容 |
|---|---|---|---|
| **g1** | `gates.shotDurations` | ffprobe | 单镜实测时长 vs storyboard.frames/fps（24fps 口径）；片段时间戳全链共用的基准 |
| **accept** | `drama.shotAccept` | **whisper base**（ASR 转写）+ **SyncNet 系 gate_lipsync**（LatentSync venv，insightface 检脸） | ① 台词一致性：ASR 实测 vs 分镜 lines 归一化相似度 ≥0.4（无台词镜查 ASR 出字数）；② 口型匹配：offset 帧偏移 ±1 帧内 + 脸帧占比 ≥0.6，LSE-C/D 记录，**FAIL 附修复方向**（画面需前移/后移 N 帧）；③ 副产物：ASR 分段+镜偏移 → 字幕时间轴（subtitle 阶段的唯一合法来源） |
| **qc** | `exec.run`（项目侧 `_qc_frames.py`） | OpenCV 逐帧 | 黑帧/静帧/冻结检测——坏镜 FAIL 挡在合片前（不白烧超分 GPU） |

### 2.4 交付链（muxaudio → final）

| 节点 | 动作 | 驱动 | 功能与检验 |
|---|---|---|---|
| **muxaudio** | `exec.run`（`_mix_audio_from_edl.py`） | ffmpeg | 按 EDL 拼接各镜 `-audio.mp4` 音轨（H3 生成时自带场景音+对白，**无 TTS 分段**）；aac copy 零重编码；缺料 fail-closed 交人工 |
| **assemble** | `edit.assemble` | ffmpeg | 按 EDL 重编码拼画面（strip 各镜音轨）→ mux 整条音轨 → `assembled_raw.mp4`（576×1024@24fps 含音轨） |
| **upscale** | `exec.run`（upscale.py，provider=comfy） | **Real-ESRGAN**（comfy 臂；ncnn-vulkan 备臂） | 整片一步生成式超分到 1080×1920@24fps。**禁止单镜超分**；不保留音轨（normalize 阶段回 mux） |
| **normalize** | `exec.run`（ffmpeg） | ffmpeg lanczos | 交付规格硬门槛：24→**30fps**、码率 8000k（≥5500 红线）、yuv420p、faststart、音轨 192k AAC 回接 |
| **srcheck** | `upscale.srCheck` | ffmpeg+OpenCV 逐帧 | **空放大检测**（PSNR 回缩比对，阈值自适应：`max(35, 基线-3)`——证明真 GAN 超分非插值）+ 规格体检 1080×1920/≥30fps/≥5500kbps |
| **subtitle** | `subtitle.build` | 纯文本构建 | SRT 输出；时间轴**只许**来自 accept 的 ASR 产物（显式传入，不存在即 FAIL） |
| **burn** | `subtitle.burn` | ffmpeg subtitles 滤镜 | 烧录到 1080 版；**crf=16**（默认 19 重编码会掉到 5500kbps 红线下）；音频 copy 不动 |
| **final** | `gates.final` | ffprobe | G3 交付门禁：音画差 ≤0.5s、分辨率、素材版本戳、查对象=**烧录字幕后的成片**（闭环终点） |

### 2.5 扩展位（挂了 g4；review/archive 本次挂载）

| 节点 | 功能 |
|---|---|
| **review** | 人工签核：验收单记成片 SHA-256，成片重出后凭据自动失效必须重审——"AI 产出未经人验收不得外发"的机判落点 |
| **g4** | 参考图—分镜一致性台账（告警型不阻断），输出 shot→char/clip→shot 关系边表 |
| **archive / archive_audio** | 成片+混音归档到交付目录 |

---

## 3. 模型/工具驱动清单（速查）

| 环节 | 模型/工具 | 角色 |
|---|---|---|
| 出片 | MiniMax H3 ref2VA（int8_convrot）+ turbo_v4_step600 + Qwen3-VL 32B（nvfp4_awq） | 图→视频+同步语音，ComfyUI 编排 |
| 台词验收 | whisper base（CPU） | ASR 转写 vs 预期台词 |
| 口型验收 | SyncNet 系（自实现评估，insightface 检脸） | offset/LSE-C/D，25fps 16kHz |
| 逐帧 QC | OpenCV | 黑帧/静帧/冻结 |
| 超分 | Real-ESRGAN（comfy；ncnn-vulkan 备） | 576×1024 → 1080×1920 |
| 规整/合片/烧录 | ffmpeg | 拼接、fps/码率规整、字幕烧录 |
| 交付检验 | ffprobe + PSNR 回缩 | 规格 + 空放大检测 |

---

## 4. 「每个节点做一个 Skill、经验沉淀、正向循环」—— 可行，且引擎已有先例

### 4.1 结论先行

**可行，机制不用发明** —— 引擎里已经跑着一个完整先例：`knowledge/tomato/`（番茄爆款知识库）。
它是标准的 skill 形态：`SKILL.md`（资源地图）+ 52 份 references 七大组 + 22 个诊断脚本 +
changelog + 月度自动进化 + **"按需读取、禁止一次性全量加载"的纪律**。tomato.knowledge 这个
action 已经证明：引擎节点可以"先读 skill 再干活"。缺的只是把这套形态**复制到出片链路的节点上**。

### 4.2 为什么会形成正向循环（不是自嗨）

正向循环的燃料是**结构化的失败数据**，而出片链恰好全都有：

- accept 每镜输出 FAIL 原因 + **修复参数**（offset +11 → 前移 11 帧）；
- gate_lipsync 输出 LSE-C/D/脸帧占比（可归因：糊片裁脸 vs 真脱同步）；
- srcheck 输出 PSNR/基线（空放大的量化判据）；
- qc 输出黑帧/冻结镜号。

本次 19 镜就是现成样本：7 镜口型 offset 超限（最大 ±15 帧）、6 镜台词相似度不足——**这两类失败
模式高度重复**，且根因大多在 gen 期（H3 即兴发声 vs 台词），不在验收期。经验沉淀后真正的价值
是**反哺 gen 节点的 prompt 注入与模板参数**，而不是让验收一直当守门员。

### 4.3 落地设计（最小改动版）

```
prodline-engine/knowledge/
├── tomato/                    ← 已有先例
└── directing/                 ← 新增：出片链节点 skill
    ├── SKILL.md               ← 资源地图：节点 → 经验文件
    ├── gen.md                 ← H3 出片经验（prompt 注入/refMap 选卡/时长帧数口径）
    ├── accept-lipsync.md      ← 口型 FAIL 模式 → 修法映射（offset 超限/脸帧不足/糊片裁脸）
    ├── accept-asr.md          ← 台词相似度 FAIL 模式（方言/长句/短句"妈……"）
    ├── upscale.md             ← 空放大/闪烁案例 + 阈值教训
    └── changelog.md           ← 每次沉淀留痕（学 tomato）
```

**读的时机**：agent/人工介入某节点处理 FAIL 时，先读该节点经验文件（几分钟内带来全部历史教训）；
纯机判通过的节点不读（零成本）。**不建议让引擎每节点无条件加载**——91% 的镜是 PASS 的，
强制读是纯开销。

**写的时机**：每次验收单/门禁产出后，把 FAIL 条目以固定格式追加（镜号、FAIL 类型、量化指标、
采用的修法、修后结果）。**这一步可以全自动**——所有数据源都是 JSON。

### 4.4 四条护栏（防退化成垃圾抽屉）

1. **只沉淀可机判的结构化经验**：offset/LSE/PSNR/相似度是数据；"感觉不好看"不入库（那是 review 人工签核的事）。
2. **经验条目带置信度**：首次观察标"单例"，同一模式第二次命中才升级为"规律"，第三次才值得改模板/prompt 参数——单例教训直接改参数会过拟合到某一部片。
3. **经验必须回注参数才闭环**：skill 文件里写"下次怎么办"，但真正的闭环是把结论回注到 gen 的模板/preset（如 offset 系统性 +15 帧 → 说明 H3 生成期的发声起点偏移是模板级问题，该改模板而不是每镜手工前移）。**只写不用的 skill 库不会让质量变好。**
4. **changelog + 定期合并**：经验条目按主题归并（学 tomato 的月度进化），超过 N 条同类合并成一条规律，原始条目归档。

### 4.5 建议的起步顺序

1. **先做 accept-lipsync / accept-asr 两个 skill**（数据最结构化、失败最重复、本次就有 13 条现成样本）；
2. gen 经验文件随之建立（由 accept 的根因分析反推）；
3. 门禁类（g0/graph/g1）经验价值低（判定口径是死的）——**不铺**，避免为铺而铺；
4. 沉淀动作先手动（每轮出片后由我整理追加），跑两轮验证格式有效后再考虑自动化挂钩。

---

*报告生成：2026-10-11 02:28+08:00。本次验收 FAIL 的修复决策（重出哪些镜、是否先修 offset 口径）待用户拍板。*
