# upscale · 超分与空放大验收经验

> 节点：upscale（真 GAN 超分）→ normalize（30fps/码率规整）→ srcheck（空放大检测+规格体检）。

> 判据：PSNR 回缩比对，阈值自适应 `max(35, 基线-3)`（PSNR 越高越坏 = 空放大）；
> 规格体检 1080×1920 / ≥30fps / ≥5500kbps。逐帧监测见 `qc-frames.md`。

## [规律] 纯插值放大 = 空放大，PSNR 回缩是判据（跨片沉淀，来自 upscale 插件 README）

- **现象**（上一部片）：「画面模糊」的根因不是压缩，是低分辨率出片 + 纯插值放大。
- **已回注**：标准流新增 upscale（真 GAN 超分）→ normalize（30fps/8000k）→ srcheck（回缩比对）
  三节点；normalize 的 crf/码率参数、burn 的 crf=16（默认 19 重编码掉出 5500k 红线）都由此而来。
- **操作**：srcheck FAIL 先分清两种情况——PSNR 超阈值（超分臂退化成插值，查 UPSCALE_PROVIDER
  配置）vs 规格不达标（查 normalize 参数）。

## [单例] 整片超分禁止单镜超分（用户纠偏②）

- 单镜超分会引入镜间色调/纹理不一致；合片后整片一次超分（upscale 节点位置在 assemble 之后）。
