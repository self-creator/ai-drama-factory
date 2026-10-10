---
name: prodline-directing-node-skills
description: "出片链节点经验库：novel-adapt / drama-episode / drama-episode-refs-full 等标准流共用。每个文件对应一个节点/门禁，只沉淀可机判的结构化失败模式与修法映射（量化指标 + 处置动作），带置信度分级（单例观察 / 规律）。触发时机：某节点 FAIL 需要人工/agent 介入处理前，先读该节点对应文件；纯机判全 PASS 不读（零开销）。禁止一次性全量加载。"
version: 0.1.0
---

# 出片链节点经验库（directing）

> **定位**：与 `tomato/`（平台知识）不同，本库沉淀**产线节点自己的运行经验**——每轮出片的
> 门禁判定结果（验收单 JSON / qc.json / srcheck PSNR / gate_lipsync offset）都是结构化数据，
> 沉淀可以全自动；目的不是记录，是**回注**：把修法反哺到 gen 的模板/prompt/preset 参数。

## 资源地图

| 节点 | 文件 | 什么时候读 |
|---|---|---|
| accept·台词门 | `accept-asr.md` | 台词相似度 FAIL、重跑验收前 |
| accept·口型门 | `accept-lipsync.md` | offset 超限 / 脸帧占比不足、重出镜头前 |
| gen·H3 出片 | `gen-h3.md` | 批量重出、调模板/参考图/prompt 注入前 |
| gen·运镜语言 | `gen-cam.md` | 分镜运镜 FAIL/WARN、调 sbSystem 运镜约束、评估是否上视觉轴线机判前 |
| qc·逐帧监测 | `qc-frames.md` | 黑帧/静帧/冻结 FAIL 时 |
| upscale/srcheck | `upscale.md` | 空放大 FAIL、闪烁、超分参数调整前 |

## 读的纪律

1. **按节点读单个文件**，不整库加载（同 tomato 纪律）。
2. 每条经验带**置信度**：`[单例]` = 只见过一次，参考即可；`[规律]` = ≥2 次独立命中，处理时优先套用；`[已回注]` = 已经反哺到模板/参数，遇到同类 FAIL 先查回注是否生效。

## 写的纪律（四条护栏）

1. **只沉淀可机判的结构化经验**：offset/LSE/PSNR/相似度是数据；"感觉不好看"不入库（那是 review 人工签核的职责）。
2. **置信度分级**：单例不得直接驱动参数修改；同一模式第二次命中升级"规律"，第三次才值得改模板/preset——防止过拟合到某一部片。
3. **闭环 = 回注参数**：skill 里写"下次怎么办"不算完，真正的闭环是把结论回注到 gen 的模板/preset；只写不回注的条目会在定期归并时被清理。
4. **每次写入必须追加 `changelog.md`**（日期 + 节点 + 一句话）；同类条目 ≥3 条时归并成一条规律、原始条目移入 changelog 留痕。

## 数据源（自动可采）

| 指标 | 来源文件 |
|---|---|
| 台词相似度/ASR 文本 | `_delivery/分镜验收单.json` 的 `shots[].text` |
| 口型 offset/LSE-C/D/脸帧 | `_accept_tmp/lip_*.json` |
| 黑帧/冻结 | `_delivery/qc.json` |
| 空放大 PSNR/规格 | srcheck 阶段输出 |
