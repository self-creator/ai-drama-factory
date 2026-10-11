<template>
  <div class="page" v-loading="loading">
    <PageHeader title="市场看盘" subtitle="每日雷达监测榜单变化 · 题材趋势 · 自有发行 ROI 正反馈">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button :icon="Download" :loading="collecting" @click="doCollect">触发采集</el-button>
      </template>
    </PageHeader>

    <!-- 数据源状态 -->
    <el-card shadow="never" class="card-gap">
      <template #header>
        <div class="card-header">
          <span>数据源</span>
          <el-tag v-if="sources?.jobActive" type="success" size="small">每日 06:30 采集任务已激活</el-tag>
          <el-tag v-else type="info" size="small">采集任务未激活</el-tag>
        </div>
      </template>
      <div class="source-row">
        <span class="muted">已加载数据源：</span>
        <el-tag
          v-for="p in sources?.providers || []"
          :key="p"
          size="small"
          :type="isSeedSource(p) ? 'danger' : 'success'"
          style="margin-right: 6px"
        >{{ marketSourceLabel(p) }}</el-tag>
        <span v-if="!(sources?.providers || []).length" class="muted">无</span>
      </div>

      <!-- 采集健康度：把「为什么没数据」直接摆在页面上，而不是只留一张空表 -->
      <div class="source-row" style="margin-top: 8px">
        <span class="muted">采集情况：</span>
        <template v-if="sources?.neverCollected">
          <el-tag type="warning" size="small">从未采集</el-tag>
          <span class="muted" style="font-size: 12px">{{ sources.hint }}</span>
        </template>
        <template v-else-if="sources?.latestCollectedDate">
          <el-tag :type="(sources.daysBehind ?? 0) <= 1 ? 'success' : 'warning'" size="small">
            最近 {{ sources.latestCollectedDate }} · {{ sources.latestItemCount }} 条
          </el-tag>
          <span class="muted" style="font-size: 12px">
            来源：{{ (sources.latestSources || []).map(marketSourceLabel).join('、') || '未知' }}
          </span>
        </template>
        <span v-else class="muted">—</span>
      </div>

      <el-alert v-if="sources?.empty" type="warning" :closable="false" show-icon style="margin-top: 8px">
        {{ sources.empty }}
      </el-alert>
    </el-card>

    <el-tabs v-model="tab">
      <!-- 雷达总览：每日监测的仪表盘 -->
      <el-tab-pane label="雷达总览" name="radar">
        <el-alert
          v-if="!radar || !radar.hasData"
          type="info"
          :closable="false"
          show-icon
        >
          {{ radar?.empty || '暂无市场数据' }}
        </el-alert>

        <template v-else>
          <!-- 数据新鲜度 -->
          <el-row :gutter="16">
            <el-col :span="6">
              <el-card shadow="never" class="kpi-card">
                <div class="mini-label">最近采集日</div>
                <div class="mini-value">{{ radar.freshness?.latestDate || '—' }}</div>
                <el-tag
                  :type="radar.freshness?.isFresh ? 'success' : 'warning'"
                  size="small"
                  style="margin-top: 6px"
                >
                  {{ radar.freshness?.isFresh ? '今日数据' : `已滞后 ${radar.freshness?.daysBehind} 天` }}
                </el-tag>
              </el-card>
            </el-col>
            <el-col :span="6">
              <el-card shadow="never" class="kpi-card">
                <div class="mini-label">榜单条数</div>
                <div class="mini-value">{{ radar.freshness?.itemCount ?? 0 }}</div>
                <div class="mini-label" style="margin-top: 6px">
                  {{ radar.platformBreakdown?.length || 0 }} 个赛道
                </div>
              </el-card>
            </el-col>
            <el-col :span="6">
              <el-card shadow="never" class="kpi-card">
                <div class="mini-label">数据源</div>
                <div class="mini-value" style="font-size: 15px">
                  <el-tag
                    v-for="s in radar.sources || []"
                    :key="s.sourceId"
                    :type="s.isSeed ? 'danger' : 'success'"
                    size="small"
                    style="margin: 2px 4px 2px 0"
                  >{{ s.label }}</el-tag>
                </div>
              </el-card>
            </el-col>
            <el-col :span="6">
              <el-card shadow="never" class="kpi-card">
                <div class="mini-label">题材数</div>
                <div class="mini-value">{{ radar.topGenres?.length ?? 0 }}</div>
                <div class="mini-label" style="margin-top: 6px">按主题材去重统计</div>
              </el-card>
            </el-col>
          </el-row>

          <!-- 种子数据警示：编造数据必须显眼 -->
          <el-alert
            v-if="radar.freshness?.usedSeed"
            type="error"
            :closable="false"
            show-icon
            style="margin-top: 16px"
            title="当前榜单来自演示种子数据（编造），不可用于决策"
          >
            请检查红果数据源是否可用（后端日志搜 <code>[market]</code>），
            或配置授权数据源。
          </el-alert>

          <!-- 原始数据置顶：先回答"市场现在长什么样"（当日静态快照），
               再回答"比上一个采集日变了什么"（对比派生结论）。
               题材分布 / 赛道条目是事实层，新上榜 / 掉榜 / 名次升降是分析层。 -->
          <el-row :gutter="16" style="margin-top: 16px">
            <el-col :span="14">
              <el-card shadow="never" class="card-primary">
                <template #header>题材分布（按主题材，已按剧名去重）</template>
                <el-table :data="radar.topGenres || []" size="small" stripe>
                  <el-table-column prop="genre" label="题材" width="120" />
                  <el-table-column prop="titles" label="上榜剧数" width="100" />
                  <el-table-column label="平均名次" width="110">
                    <template #default="{ row }">{{ row.avgRank }}</template>
                  </el-table-column>
                  <el-table-column label="热度占比" min-width="160">
                    <template #default="{ row }">
                      <div class="bar-wrap">
                        <div class="bar" :style="{ width: heatWidth(row.titles) }"></div>
                        <span class="bar-text">{{ row.titles }} 部</span>
                      </div>
                    </template>
                  </el-table-column>
                  <template #empty><div class="empty-note">暂无题材数据</div></template>
                </el-table>
              </el-card>
            </el-col>
            <el-col :span="10">
              <el-card shadow="never" class="card-primary">
                <template #header>赛道条目数</template>
                <el-table :data="radar.platformBreakdown || []" size="small">
                  <el-table-column label="赛道" min-width="150">
                    <template #default="{ row }">{{ row.label || marketPlatformLabel(row.platform) }}</template>
                  </el-table-column>
                  <el-table-column prop="count" label="条数" width="80" />
                  <template #empty><div class="empty-note">暂无数据</div></template>
                </el-table>
              </el-card>
            </el-col>
          </el-row>

          <!-- 分析后置：以下全部是"相对上一采集日"的对比结果，不是当日事实，故置于原始数据之后 -->
          <div class="section-divider">与上一采集日的变化（对比分析）</div>

          <!-- 新上榜 / 掉榜 -->
          <el-row :gutter="16">
            <el-col :span="12">
              <el-card shadow="never">
                <template #header>
                  <div class="card-header">
                    <span>新上榜（对比上一采集日）</span>
                    <el-tag size="small" type="success">{{ radar.newEntries?.length || 0 }}</el-tag>
                  </div>
                </template>
                <el-empty
                  v-if="!radar.newEntries?.length"
                  description="没有新上榜，或还没有可比对的前一日数据"
                  :image-size="50"
                />
                <el-table v-else :data="radar.newEntries" size="small" max-height="260">
                  <el-table-column prop="title" label="剧名" min-width="140" show-overflow-tooltip />
                  <el-table-column label="赛道" width="130">
                    <template #default="{ row }">{{ row.platformLabel || marketPlatformLabel(row.platform) }}</template>
                  </el-table-column>
                  <el-table-column prop="rank" label="名次" width="60" />
                  <el-table-column prop="genre" label="题材" width="110" show-overflow-tooltip />
                </el-table>
              </el-card>
            </el-col>

            <el-col :span="12">
              <el-card shadow="never">
                <template #header>
                  <div class="card-header">
                    <span>掉榜（上一采集日有、今日无）</span>
                    <el-tag size="small" type="info">{{ radar.droppedEntries?.length || 0 }}</el-tag>
                  </div>
                </template>
                <el-empty
                  v-if="!radar.droppedEntries?.length"
                  description="没有掉榜，或还没有可比对的前一日数据"
                  :image-size="50"
                />
                <el-table v-else :data="radar.droppedEntries" size="small" max-height="260">
                  <el-table-column prop="title" label="剧名" min-width="140" show-overflow-tooltip />
                  <el-table-column label="赛道" width="130">
                    <template #default="{ row }">{{ row.platformLabel || marketPlatformLabel(row.platform) }}</template>
                  </el-table-column>
                  <el-table-column prop="rank" label="名次" width="60" />
                  <el-table-column prop="genre" label="题材" width="110" show-overflow-tooltip />
                </el-table>
              </el-card>
            </el-col>
          </el-row>

          <!-- 名次升降 -->
          <el-row :gutter="16" style="margin-top: 16px">
            <el-col :span="12">
              <el-card shadow="never">
                <template #header>名次上升</template>
                <el-empty v-if="!radar.risers?.length" description="无上升" :image-size="50" />
                <el-table v-else :data="radar.risers" size="small" max-height="240">
                  <el-table-column prop="title" label="剧名" min-width="150" show-overflow-tooltip />
                  <el-table-column label="名次变化" width="110">
                    <template #default="{ row }">
                      <span class="rank-up">{{ row.fromRank }} → {{ row.toRank }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column label="↑" width="60">
                    <template #default="{ row }">{{ row.delta }}</template>
                  </el-table-column>
                </el-table>
              </el-card>
            </el-col>
            <el-col :span="12">
              <el-card shadow="never">
                <template #header>名次下降</template>
                <el-empty v-if="!radar.fallers?.length" description="无下降" :image-size="50" />
                <el-table v-else :data="radar.fallers" size="small" max-height="240">
                  <el-table-column prop="title" label="剧名" min-width="150" show-overflow-tooltip />
                  <el-table-column label="名次变化" width="110">
                    <template #default="{ row }">
                      <span class="rank-down">{{ row.fromRank }} → {{ row.toRank }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column label="↓" width="60">
                    <template #default="{ row }">{{ Math.abs(row.delta) }}</template>
                  </el-table-column>
                </el-table>
              </el-card>
            </el-col>
          </el-row>

          <!-- 口径说明：把"数据是怎么来的、缺什么"讲清楚 -->
          <el-card v-if="radar.notes?.length" shadow="never" style="margin-top: 16px">
            <template #header>数据口径与限制</template>
            <ul class="note-list">
              <li v-for="(n, i) in radar.notes" :key="i">{{ n }}</li>
            </ul>
          </el-card>
        </template>
      </el-tab-pane>

      <!-- 热榜 -->
      <el-tab-pane label="平台热榜" name="rankings">
        <el-card shadow="never">
          <el-form :inline="true" style="margin-bottom: 8px">
            <el-form-item label="平台">
              <el-select v-model="filter.platform" clearable placeholder="全部" style="width: 170px" @change="loadRankings">
                <el-option v-for="p in platformOptions" :key="p" :label="marketPlatformLabel(p)" :value="p" />
              </el-select>
            </el-form-item>
            <el-form-item label="题材">
              <el-select v-model="filter.genre" clearable placeholder="全部" style="width: 140px" @change="loadRankings">
                <el-option v-for="g in genreFilterOptions" :key="g" :label="g" :value="g" />
              </el-select>
            </el-form-item>
          </el-form>

          <!-- 筛选生效反馈：把"全量 N 条 → 命中 M 条"摆出来。
               之前筛选框点了没反应，用户根本无从判断是没数据还是参数没生效。 -->
          <div class="filter-summary">
            <span class="muted">
              采集日 {{ rankings.applied?.date || '—' }} ·
              该日全量 {{ rankings.totalBeforeFilter ?? 0 }} 条<template v-if="hasFilter"> ·
                <b>当前筛选命中 {{ rankings.count ?? 0 }} 条</b></template>
            </span>
            <el-button v-if="hasFilter" link type="primary" size="small" @click="clearFilter">
              清除筛选
            </el-button>
          </div>

          <el-alert v-if="!rankings.hasData" type="info" :closable="false" show-icon>
            {{ rankings.empty || '暂无热榜数据' }}
          </el-alert>
          <el-table v-else :data="rankings.items" size="small" stripe max-height="560">
            <el-table-column prop="rank" label="排名" width="70" />
            <el-table-column prop="title" label="剧名" min-width="180" show-overflow-tooltip />
            <el-table-column label="平台" width="150">
              <template #default="{ row }">{{ marketPlatformLabel(row.platform) }}</template>
            </el-table-column>
            <el-table-column prop="genre" label="题材" width="130" show-overflow-tooltip />
            <el-table-column prop="releaseDate" label="发行日期" width="120" />
            <el-table-column label="热度" width="110">
              <template #default="{ row }">{{ row.heat?.toFixed?.(0) ?? row.heat }}</template>
            </el-table-column>
            <el-table-column label="预估收入" width="120">
              <template #default="{ row }">¥{{ centsToYuan(row.revenueCents) }}</template>
            </el-table-column>
            <el-table-column prop="episodeCount" label="集数" width="70" />
          </el-table>
        </el-card>

        <!-- 分析后置：题材聚合是按平均热度排序的派生结论，放在热榜明细之后 -->
        <div class="section-divider">题材聚合（对比分析）</div>
        <el-card shadow="never" class="card-gap">
          <template #header>题材聚合（按平均热度排序）</template>
          <el-table :data="genresData" size="small" stripe>
            <el-table-column prop="genre" label="题材" width="140" />
            <el-table-column prop="titles" label="上榜剧数" width="110" />
            <el-table-column label="平均热度" width="120">
              <template #default="{ row }">{{ row.avgHeat?.toFixed?.(0) ?? row.avgHeat }}</template>
            </el-table-column>
            <el-table-column label="平均排名" width="110">
              <template #default="{ row }">{{ row.avgRank?.toFixed?.(1) ?? row.avgRank }}</template>
            </el-table-column>
            <el-table-column label="合计收入" width="130">
              <template #default="{ row }">¥{{ centsToYuan(row.revenueCents) }}</template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无题材数据</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 自有观察（正反馈层） -->
      <el-tab-pane label="自有发行观察" name="own">
        <!-- 数据来源必须在结论之上先说清楚：这一层的 ROI 是要拿去做下注决策的，
             混着演示值算出来却不标注，等于把"编的"当"量到的"用。 -->
        <el-alert v-if="roi.isMock" type="warning" :closable="false" show-icon class="card-gap">
          <template #title>
            含演示数据：{{ roi.note }}
          </template>
        </el-alert>
        <!-- 原数据置顶：先给"我到底记录了哪些发行事实"，再给聚合出的 ROI 结论。
             「记录观察」是新增原始数据的入口，跟着明细走，仍在首屏可见。 -->
        <el-card shadow="never" class="card-primary">
          <template #header>
            <div class="card-header">
              <span>观察记录明细</span>
              <el-button size="small" type="primary" @click="openObserve">记录观察</el-button>
            </div>
          </template>
          <el-table :data="ownList" size="small" stripe>
            <el-table-column label="所属剧目" min-width="170">
              <template #default="{ row }">{{ projectTitle(row.projectId) }}</template>
            </el-table-column>
            <el-table-column label="观察日期" width="155">
              <template #default="{ row }">
                {{ row.observeDate }}
                <el-tag v-if="row.isDemo" size="small" type="warning" effect="plain">演示</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="platform" label="平台" width="100" />
            <el-table-column prop="genre" label="题材" width="110" />
            <el-table-column label="播放" width="90">
              <template #default="{ row }">{{ row.views ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="完播率" width="90">
              <template #default="{ row }">
                {{ row.completionRate == null ? '—' : `${(row.completionRate * 100).toFixed(0)}%` }}
              </template>
            </el-table-column>
            <el-table-column label="营收" width="110">
              <template #default="{ row }">{{ row.revenueCents == null ? '—' : `¥${centsToYuan(row.revenueCents)}` }}</template>
            </el-table-column>
            <el-table-column label="成本" width="110">
              <template #default="{ row }">{{ row.costCents == null ? '—' : `¥${centsToYuan(row.costCents)}` }}</template>
            </el-table-column>
            <el-table-column label="ROI" width="90">
              <template #default="{ row }">
                <span v-if="row.roi == null" class="muted">不适用</span>
                <span v-else :class="row.roi >= 1 ? 'roi-good' : 'roi-bad'">{{ row.roi.toFixed(2) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="90">
              <template #default="{ row }">
                <el-button size="small" type="danger" plain @click="removeObserve(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无观察记录</div></template>
          </el-table>
        </el-card>

        <!-- 分析后置：ROI 是明细聚合出来的结论，不是事实本身 -->
        <div class="section-divider">ROI 汇总（对比分析）</div>
        <el-card shadow="never">
          <el-alert v-if="!roi.hasData" type="info" :closable="false" show-icon>
            {{ roi.empty || '暂无观察记录' }}
          </el-alert>
          <el-row v-else :gutter="16">
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">样本数</div>
                <div class="mini-value">{{ roi.samples }}</div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">总营收</div>
                <div class="mini-value">¥{{ centsToYuan(roi.totalRevenueCents) }}</div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">总成本</div>
                <div class="mini-value">
                  {{ roi.totalCostCents == null ? '未填成本' : `¥${centsToYuan(roi.totalCostCents)}` }}
                </div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">ROI</div>
                <div class="mini-value" :class="roiColor">
                  {{ roi.roi == null ? '不适用' : roi.roi.toFixed(2) }}
                </div>
              </div>
            </el-col>
          </el-row>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 记录观察 -->
    <el-dialog v-model="dialog" title="记录自有发行观察" width="520px">
      <el-form ref="formRef" :model="form" :rules="obRules" label-width="110px">
        <el-form-item label="所属剧目" prop="projectId">
          <el-select v-model="form.projectId" filterable placeholder="选择要观察的自有剧目" style="width: 100%">
            <el-option
              v-for="p in projects"
              :key="p.id"
              :label="`${p.title}（${p.status || '—'}）`"
              :value="p.id"
            />
          </el-select>
          <div class="muted" style="font-size: 12px">
            观察必须挂在真实剧目上，后端据此做 ROI 与题材正反馈分析
          </div>
        </el-form-item>
        <el-form-item label="平台" prop="platform">
          <el-select v-model="form.platform" filterable allow-create placeholder="选择或输入平台" style="width: 100%">
            <el-option v-for="p in platformOptions" :key="p" :label="marketPlatformLabel(p)" :value="p" />
            <el-option label="抖音" value="douyin" />
            <el-option label="快手" value="kuaishou" />
          </el-select>
        </el-form-item>
        <el-form-item label="题材">
          <el-select v-model="form.genre" clearable filterable allow-create placeholder="可选" style="width: 100%">
            <el-option v-for="g in genres" :key="g" :label="g" :value="g" />
          </el-select>
        </el-form-item>
        <el-form-item label="观察日期">
          <el-date-picker v-model="form.observeDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="发布时间">
          <el-date-picker v-model="form.releaseDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="播放量">
          <el-input-number v-model="form.views" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="完播率">
          <el-input-number
            v-model="form.completionRate"
            :min="0" :max="1" :step="0.01" :precision="2"
            style="width: 100%"
          />
          <div class="muted" style="font-size: 12px">0~1 的小数，如 0.35 表示 35%</div>
        </el-form-item>
        <el-form-item label="营收(分)">
          <el-input-number v-model="form.revenueCents" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="成本(分)">
          <el-input-number v-model="form.costCents" :min="0" style="width: 100%" />
          <div class="muted" style="font-size: 12px">留空则 ROI 显示为 null 而非 0（0 会被误读成刚好回本）</div>
        </el-form-item>
        <el-form-item label="观察窗口">
          <el-input-number v-model="form.windowDays" :min="1" style="width: 100%" />
          <div class="muted" style="font-size: 12px">数据覆盖发布后多少天，默认 1</div>
        </el-form-item>
        <el-form-item label="置信度">
          <el-select v-model="form.confidence" style="width: 100%">
            <el-option label="高" value="HIGH" />
            <el-option label="中" value="MEDIUM" />
            <el-option label="低" value="LOW" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.notes" type="textarea" :rows="2" placeholder="可选" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitObserve">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Download } from '@element-plus/icons-vue'
import { marketApi } from '@/api/market'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { centsToYuan } from '@/utils/format'
import { marketPlatformLabel, marketSourceLabel, isSeedSource } from '@/utils/constants'

const loading = ref(false)
const tab = ref('radar')
const sources = ref(null)
const radar = ref(null)
const rankings = ref({ hasData: false, items: [], availablePlatforms: [], availableGenres: [] })
const genresData = ref([])
const ownList = ref([])
const projects = ref([])
const roi = ref({ hasData: false })
const collecting = ref(false)
const dialog = ref(false)
const submitting = ref(false)
const formRef = ref()

const filter = reactive({ platform: '', genre: '' })
const form = reactive({
  projectId: '',
  platform: 'douyin',
  genre: '',
  observeDate: '',
  releaseDate: '',
  views: 0,
  completionRate: 0,
  revenueCents: 0,
  costCents: 0,
  windowDays: 1,
  confidence: 'MEDIUM',
  notes: '',
})

const obRules = {
  projectId: [{ required: true, message: '请选择所属剧目', trigger: 'change' }],
  platform: [{ required: true, message: '请输入平台', trigger: 'blur' }],
}

/** projectId → 剧目标题；观察记录表里只存 id，要显示成人看得懂的名字。 */
function projectTitle(id) {
  if (!id) return '—'
  return projects.value.find((p) => p.id === id)?.title || id
}

/**
 * 筛选下拉的可选项全集。
 *
 * 必须取自后端的 facets（该采集日**未筛选**的全量去重），不能像原来那样从
 * `rankings.items` 现算——那样一旦选中某个赛道，返回结果里就只剩这个赛道，
 * 下拉框随即塌缩成只有一个选项，用户想换赛道都换不了。
 */
const platformOptions = computed(() => rankings.value.availablePlatforms || [])
const genreFilterOptions = computed(() => rankings.value.availableGenres || [])

/** 观察记录弹窗里的题材候选：沿用题材聚合表（含上榜剧数，语义更丰富）。 */
const genres = computed(() => genresData.value.map((g) => g.genre).filter(Boolean))

/** 当前是否有生效的筛选条件（驱动"清除筛选"按钮与命中数提示）。 */
const hasFilter = computed(() => Boolean(filter.platform || filter.genre))

const roiColor = computed(() => {
  if (roi.value.roi == null) return ''
  return roi.value.roi >= 1 ? 'roi-good' : 'roi-bad'
})

/** 题材条形宽度：以"上榜剧数最多"的题材为 100%（避免引入图表库）。 */
const maxGenreTitles = computed(() =>
  Math.max(1, ...(radar.value?.topGenres || []).map((g) => g.titles || 0)),
)

function heatWidth(titles) {
  const pct = Math.round(((titles || 0) / maxGenreTitles.value) * 100)
  return `${Math.max(6, pct)}%`
}

async function load() {
  loading.value = true
  try {
    await Promise.all([
      loadSources(),
      loadRadar(),
      loadRankings(),
      loadGenres(),
      loadProjects(),
      loadOwn(),
      loadRoi(),
    ])
  } finally {
    loading.value = false
  }
}

const loadSources = () => marketApi.sources().then((d) => (sources.value = d)).catch(() => {})
const loadRadar = () => marketApi.radar().then((d) => (radar.value = d)).catch(() => (radar.value = null))
const loadGenres = () =>
  marketApi.genres().then((d) => (genresData.value = d?.genres || [])).catch(() => {})
/**
 * 所属剧目下拉：已从老 PF4J 剧集（dramaApi.list，用户已弃、下拉恒空）切到
 * novel-direct 任务。id 统一转字符串，与后端 MarketOwnObservation.projectId 对齐。
 */
const loadProjects = () =>
  novelDirectApi
    .list(1, 100)
    .then((d) => {
      const items = d?.items || []
      projects.value = items.map((p) => ({ id: String(p.id), title: p.title, status: p.status }))
    })
    .catch(() => {})
const loadOwn = () =>
  marketApi.ownList().then((d) => (ownList.value = Array.isArray(d) ? d : d?.items || [])).catch(() => {})
const loadRoi = () => marketApi.ownRoi().then((d) => (roi.value = d || { hasData: false })).catch(() => {})

/**
 * 拉取热榜。
 *
 * 只把**有值**的筛选条件发给后端：空串参数（`?genre=`）虽然在 URL 上无害，
 * 但会让"到底筛了什么"无法从网络面板一眼看出，也让后端的 null 判断多一种分支。
 */
function loadRankings() {
  const params = {}
  if (filter.platform) params.platform = filter.platform
  if (filter.genre) params.genre = filter.genre
  return marketApi
    .rankings(params)
    .then((d) => (rankings.value = d || { hasData: false, items: [], availablePlatforms: [], availableGenres: [] }))
    .catch(() => {})
}

/** 一键回到"该采集日全量"——筛选后最容易迷路的状态就是忘了自己筛过什么。 */
function clearFilter() {
  filter.platform = ''
  filter.genre = ''
  loadRankings()
}

/**
 * 触发采集。
 *
 * 注意这里的反馈不再是"已触发"——后端现在真的执行采集并把条数带回来。
 * 失败时（例如红果改版 + 没有兜底源）后端会返回 500 与原因，由 http 层统一弹出，
 * 所以这里**不重复提示错误**，只负责恢复按钮状态。
 */
async function doCollect() {
  collecting.value = true
  try {
    const d = await marketApi.collect({})
    const n = d?.fetched ?? 0
    if (d?.usedSeed) {
      ElMessage.warning(
        `采集到 ${n} 条，但来自**演示种子数据**（编造）——请检查红果源是否可用`,
      )
    } else {
      ElMessage.success(`采集完成：来自「${marketSourceLabel(d?.sourceId)}」，共 ${n} 条`)
    }
    await load()
  } catch (e) {
    // 错误消息已由 http 层弹出；这里只需保证按钮恢复
  } finally {
    collecting.value = false
  }
}

function openObserve() {
  dialog.value = true
  form.projectId = projects.value[0]?.id || ''
  form.platform = 'douyin'
  form.genre = ''
  form.observeDate = new Date().toISOString().slice(0, 10)
  form.releaseDate = ''
  form.views = 0
  form.completionRate = 0
  form.revenueCents = 0
  form.costCents = 0
  form.windowDays = 1
  form.confidence = 'MEDIUM'
  form.notes = ''
}

async function submitObserve() {
  await formRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    await marketApi.ownCreate({ ...form })
    ElMessage.success('已记录')
    dialog.value = false
    await Promise.all([loadOwn(), loadRoi()])
  } finally {
    submitting.value = false
  }
}

function removeObserve(row) {
  ElMessageBox.confirm('确定删除该观察记录？', '确认', { type: 'warning' })
    .then(async () => {
      await marketApi.ownRemove(row.id)
      ElMessage.success('已删除')
      await Promise.all([loadOwn(), loadRoi()])
    })
    .catch(() => {})
}

onMounted(load)
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
/*
 * 布局纪律：原数据置顶、分析后置。
 * 事实层卡片用主色左边条顶出来，分析层不描边——让"哪个是原始数据、
 * 哪个是派生结论"不靠读标题就能分辨，也让后置的分析自然弱一档。
 */
.card-primary {
  border-left: 3px solid var(--el-color-primary);
}
.section-divider {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 22px 0 12px;
  font-size: 12px;
  font-weight: 500;
  color: #909399;
  letter-spacing: 0.5px;
}
.section-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--el-border-color-lighter);
}
.source-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
/* 筛选反馈行：与表格同宽、贴近表格，"命中数"才容易被扫到 */
.filter-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  padding: 0 2px 8px;
}
.filter-summary b {
  color: var(--el-color-primary);
}
.mini-label {
  font-size: 12px;
  color: #909399;
}
.mini-value {
  font-size: 22px;
  font-weight: 600;
  margin-top: 4px;
}
.roi-good {
  color: #67c23a;
}
.roi-bad {
  color: #f56c6c;
}
.kpi-card {
  height: 100%;
}
.kpi-card .mini-value {
  font-size: 20px;
}
/* 名次变化：升绿降红（通用语义，非股市涨跌色） */
.rank-up {
  color: #67c23a;
  font-weight: 600;
}
.rank-down {
  color: #f56c6c;
  font-weight: 600;
}
.bar-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}
.bar {
  height: 14px;
  min-width: 6px;
  background: #409eff;
  border-radius: 3px;
}
.bar-text {
  font-size: 12px;
  color: #909399;
  white-space: nowrap;
}
.note-list {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
}
.note-list li {
  margin-bottom: 4px;
}
</style>
