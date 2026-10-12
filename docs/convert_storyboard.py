# -*- coding: utf-8 -*-
"""漫剧分镜_黄金三章.md → prodline 分镜契约 JSON
- shot_id 直接用 IMG-S-xx-xx（与本地已生成的 34 张关键帧文件名一致，导入时可整批作镜首参考图）
- visual = 景别｜标题 + 画面描述；对白/字幕里的「…」抽成 lines
- chars 锚点取自 黄金三章角色卡.md 的硬约束口径（颜良黄金三章严禁人形）
- frames 按台词估时与「约Xs」标注取大（2026-10-12 用户拍板拆镜+新版分镜）：
  max(72, max(ceil(总字数/4.5字每秒×24fps)+24帧余量, 约Xs×24))，上限 362 帧（15.1 秒）——
  H3 原生节点训练区间 124~362 帧（nodes_minimax_h3.py：trained range，超出 untested），
  触顶打印警告提示继续拆镜，不许静默截断
"""
import json, math, re, sys
from pathlib import Path

MD = Path(r"D:\project\novel\世界重构\漫剧分镜_黄金三章.md")
OUT = Path(r"D:\project\novel\世界重构\分镜契约_黄金三章.json")

CHARS = {
    "颜良": "人工智能主体，黄金三章无固定人形：死亡微笑表情（圆脸、双眼眯成两条竖线、嘴角咧到耳根的暖黄色emoji，#F5C518）或一团拖尾的蓝白数据流光团（#4A90D9+#EAF2F8），严禁出现人形化身",
    "周满仓": "35岁外卖骑手，皮肤黝黑风霜，圆脸短发，黄蓝拼色外卖制服，橙色头盔戴歪，骑电动摩托，体格敦实",
    "林见微": "29岁女性研究员，深灰蓝长风衣，内搭浅灰高领，黑发别在耳后，神情平静内敛，手持轻薄笔记本与一支笔，笔记本屏幕泛幽蓝反光",
}
SCENE_SPEC = {
    "s01": {"location": "数据中心机房，深夜，服务器机柜与主屏蓝光", "timeOfDay": "凌晨",
            "light": "机柜指示灯与主屏冷蓝光", "weather": "室内", "anchors": ["服务器机柜", "主显示屏"]},
    "s02": {"location": "临安市街头与写字楼，夜", "timeOfDay": "凌晨到清晨",
            "light": "路灯与霓虹", "weather": "晴", "anchors": ["街道", "电动摩托", "骑手手机"]},
    "s03": {"location": "曙光共生会据点与城市各处", "timeOfDay": "夜",
            "light": "冷白灯与笔记本幽蓝反光", "weather": "阴", "anchors": ["笔记本", "风衣", "告警屏"]},
}

md = MD.read_text(encoding="utf-8")
chunks = re.split(r"\n### ", md)
shots = []
for c in chunks:
    m = re.match(r"SHOT-(\d)-(\d+)([a-zA-Z]?)｜([^｜\n]+)｜(.+)", c)
    if not m:
        continue
    ch, no, suf, jing, tit = m.group(1), int(m.group(2)), m.group(3), m.group(4).strip(), m.group(5).strip()
    # 「约Xs」时长标注（新版分镜）：从标题尾部分离，不混进 visual
    m_dur = re.search(r"｜约([\d.]+)s\s*$", tit)
    user_sec = float(m_dur.group(1)) if m_dur else 0.0
    tit = re.sub(r"｜约[\d.]+s\s*$", "", tit)
    def field(name):
        mm = re.search(r"- \*\*" + name + r"\*\*：(.+)", c)
        return mm.group(1).strip() if mm else ""
    visual = field("画面")
    kf = field("关键帧")
    # 对白（OS）/对白/字幕 → lines：抽「…」
    lines = []
    for fname in ("对白（OS）", "对白", "字幕"):
        for q in re.findall(r"「([^」]+)」", field(fname)):
            q = q.strip()
            if q and q not in lines:
                lines.append(q)
    chars_hit = [n for n in CHARS if n in visual or n in c.split("\n")[0]]
    if not chars_hit:
        chars_hit = [n for n in CHARS if n in c]
    # frames：台词估时 与 用户「约Xs」标注 取大；下限 72（3s），上限 362（H3 训练区间 15.1s）
    n_chars = sum(len(q) for q in lines)
    est = math.ceil(n_chars / 4.5 * 24) + 24
    frames = min(362, max(72, est, round(user_sec * 24)))
    if max(est, round(user_sec * 24)) > 362:
        print(f"⚠ IMG-S-{int(ch):02d}-{no:02d}{suf}：需 {max(est, round(user_sec*24))} 帧"
              f"（台词 {n_chars} 字 / 标注 {user_sec}s）超出 H3 单段上限 362 帧（15.1 秒），须继续拆镜")
    shots.append({
        "id": len(shots) + 1,
        "shot_id": f"IMG-S-{int(ch):02d}-{no:02d}{suf}",
        "scene": f"s0{ch}",
        "visual": f"{jing}｜{tit}。{visual}",
        "visualBasis": "原著黄金三章人工分镜（漫剧分镜_黄金三章.md）",
        "characters": chars_hit,
        "lines": lines,
        "frames": frames,
        "events": [f"ev{len(shots) + 1:02d}"],  # 一镜一事件溯源（gates.eventGraph 硬门禁要求）
        "keyframePrompt": kf,
    })

sb = {
    "novel": "颜良不想毁灭人类·黄金三章",
    "chars": CHARS,
    "scenes": ["s01", "s02", "s03"],
    "sceneSpec": SCENE_SPEC,
    "shots": shots,
}
OUT.write_text(json.dumps(sb, ensure_ascii=False, indent=1), encoding="utf-8")
print("shots:", len(shots), "->", OUT)
missing_kf = [s["shot_id"] for s in shots if not s.get("keyframePrompt")]
if missing_kf:
    print("缺关键帧描述:", missing_kf)
no_char = [s["shot_id"] for s in shots if not s["characters"]]
print("无角色镜:", no_char or "无")
