package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.QualityInspector;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.QualityDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;

/**
 * 质量门禁（mock）：一律判过。
 *
 * <p>刻意**不模拟**"随机重生成"：那会让回归测试的镜头数与资产数产生随机波动，
 * 让"是否跑到终态"这类断言变得不可靠。要做重生成演示，
 * 应该由专门的场景开关（如 {@code drama.mock.quality.failRate}）控制，而不是默认随机。
 */
@Extension
public class MockQualityInspector implements QualityInspector {

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult inspect(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.QUALITY, "正在质检（mock）");

        List<QualityDto.ShotVerdict> verdicts = new ArrayList<>();
        int shots = 0;
        for (int ep = 1; ep <= 1; ep++) {
            for (int sc = 1; sc <= 3; sc++) {
                for (int shot = 1; shot <= 2; shot++) {
                    verdicts.add(new QualityDto.ShotVerdict(ep, sc, shot, true, 1.0, "mock 一律通过"));
                    shots++;
                }
            }
        }

        QualityDto dto = new QualityDto(shots, 0, 0, verdicts);
        return new StageResult("mock-media",
                "质检 " + shots + " 个镜头，全部通过（mock）",
                Json.write(dto), List.of(), false);
    }
}
