package com.drama.server.kernel;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 内核的"到底有哪些东西"的唯一权威目录：**19 个能力接口 + 11 道工序 + 4 个定时任务**。
 *
 * <p>关键设计：这里只声明**需求**（哪个工序依赖哪些能力），不声明"谁来提供"。
 * "谁来提供"永远从内核实际注册结果推导（复盘 §2.1）。
 */
@Component
public class CapabilityCatalog {

    /** 4 个定时任务：与工序共用同一套"依赖就绪才激活"的语义。 */
    public enum JobKey {
        /** 定时发布（每 15 秒扫一次待发布的排期单） */
        PUBLISH_DUE("publishDue", "定时发布"),
        /** 指标回传（把各平台指标拉回来落快照） */
        SYNC_METRICS("syncMetrics", "指标回传"),
        /** 市场看盘采集 */
        MARKET_COLLECT("marketCollect", "市场看盘采集"),
        /** 自有发行每日观察（正反馈层） */
        OWN_OBSERVE("ownObserve", "自有发行观察");

        private final String key;
        private final String displayName;

        JobKey(String key, String displayName) {
            this.key = key;
            this.displayName = displayName;
        }

        public String key() {
            return key;
        }

        public String displayName() {
            return displayName;
        }
    }

    /**
     * 一道工序需要哪些能力才能跑。
     *
     * <p>顺序即"缺哪个先报哪个"的报错顺序。空列表 = 该工序是纯本地计算（如 QUALITY 的规则打分）。
     */
    public List<Capability> requiredCapabilities(StageKey stage) {
        return switch (stage) {
            case SCRIPT -> List.of(Capability.SCRIPT_GENERATOR);
            // 合规必须真的检查过：LLM 调用失败要抛异常，"未完成检查"≠"检查通过"（复盘 §4）
            case COMPLIANCE -> List.of(Capability.COMPLIANCE_CHECKER);
            case CHARACTER -> List.of(Capability.CHARACTER_DESIGNER);
            case STORYBOARD -> List.of(Capability.STORYBOARD_GENERATOR);
            case IMAGE -> List.of(Capability.IMAGE_GENERATOR);
            // VIDEO 硬依赖 VideoGenerator；LipSyncProcessor 是可选增强，不列为硬依赖
            case VIDEO -> List.of(Capability.VIDEO_GENERATOR);
            case QUALITY -> List.of(Capability.QUALITY_INSPECTOR);
            case TTS -> List.of(Capability.TTS_ENGINE);
            case BGM -> List.of(Capability.BGM_PROVIDER);
            case SUBTITLE -> List.of(Capability.SUBTITLE_GENERATOR);
            // COMPOSE 是最后一道，也是前面所有钱花完之后最容易"静默出坏片"的一道
            case COMPOSE -> List.of(Capability.VIDEO_COMPOSER);
        };
    }

    /** 定时任务需要的能力。 */
    public List<Capability> requiredCapabilities(JobKey job) {
        return switch (job) {
            case PUBLISH_DUE -> List.of(Capability.DISTRIBUTION_PLATFORM);
            case SYNC_METRICS -> List.of(Capability.ANALYTICS_PROVIDER);
            case MARKET_COLLECT -> List.of(Capability.MARKET_DATA_PROVIDER);
            // 自有发行观察是本地计算 + 可能读分析数据，不硬依赖外部能力
            case OWN_OBSERVE -> List.of();
        };
    }

    /** 需求单元总数：11 + 4 = 15，与启动日志一致。 */
    public int unitCount() {
        return StageKey.values().length + JobKey.values().length;
    }

    /** 能力接口总数：19。 */
    public int capabilityCount() {
        return Capability.values().length;
    }

    public List<StageKey> stages() {
        return StageKey.ordered();
    }

    public List<JobKey> jobs() {
        return List.of(JobKey.values());
    }
}
