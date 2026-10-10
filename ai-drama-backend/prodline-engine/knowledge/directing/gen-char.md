# gen · 人物形象层经验（ANCHOR/VARIABLE）

> sbSystem 约束：第 13~14 条（锚定段纯净 + 指名禁代词）｜门禁判据：G1/G2（shotlang_check.py）
> 闭环：本文件收 [单例]→[规律] 条目；规律级经验回注 SilflowNovelAdapter.sbSystem 才算闭环。
> 回注待消化时挂这里，注明"待回注"，回注后改"已回注+日期"。

## 方法论（已回注 sbSystem，勿删）

- **锚定段/状态段二分**（fal character-design 概念，ANCHOR/VARIABLE）：chars 锚点只写
  不可变身份（年龄/脸型/发型发色/体型/标志服装），表情/姿势/位置属每镜可变段写进 visual。
  身份漂了→加强锚点或换参考图工作流，**不是**加更多风格词。
- **no-X 负面词禁令**（nigo-studio/ai-film-skills MIT 实战）：「没有胡子的」会把胡子画进
  画面——要删某物就删掉引入它的那句话。门禁 G1 盯 visual 与锚点两处。
- **指名禁代词**（Replicate prompt-videos 概念）：visual 裸代词作主语开头=FAIL，
  从句代词=WARN。H3 与图像模型同样吃代词歧义——角色互换/脸漂的隐性诱因。

## 经验条目（digest 进料，过目后粘贴）

（暂无。首次跑带四层约束的工单后用
`python shotlang_check.py --storyboard 分镜.json --digest` 取条目贴这里。）
