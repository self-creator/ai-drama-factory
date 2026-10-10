# directing 经验库 changelog

## 2026-10-11 · v0.1.0 初建

- 建 `SKILL.md`（读写纪律四护栏）+ accept-asr / accept-lipsync / gen-h3 / upscale 四文件。
- **首条规律级经验**（accept-asr）：whisper 繁体输出导致相似度虚低，6 条 FAIL 中 4 条误判
  （禁忌之夏 19 镜首轮验收实证，离线重放翻转 4/6）。已回注 `shot_accept.py`
  （transcribe initial_prompt + norm t2s 兜底映射表）。
- 首轮样本入库：台词门真 FAIL 2 镜（zd-08「妈……」→ASR「貓」、zd-10「吻我。」→「再持活我」）；
  口型门 7 镜 offset 超限（方向杂，判定为每镜独立抖动 [单例]，同向聚集才升级模板级）。
- 待办：opencc 引入后替换 _T2S_TABLE；「远景/背身镜豁免口型 offset」候选改进等第二部片验证。
