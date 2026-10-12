<template>
  <div class="page">
    <PageHeader title="小说直通" subtitle="① AI 写小说 → ② 生成编剧与分镜 → ③ 出素材 → ④ 出片，全程自动拉起/释放本地算力">
      <template #actions>
        <el-button :icon="TrendCharts" @click="router.push('/self-learning')">自学习看板</el-button>
      </template>
    </PageHeader>

    <el-tabs v-model="activeTab" class="nd-tabs">
      <!-- ══════════ 页签一：AI 生成小说 ══════════ -->
      <el-tab-pane label="AI 生成小说" name="gen">
        <!-- A. 输入 -->
        <el-card shadow="never" class="mb">
          <template #header><b>① 给主旨，出小说</b><span class="hint ml8">留空则由千问自定题材；本地千问自动启动、写完自动释放显存</span></template>
          <div class="gen-input-row">
            <el-input v-model="novelTheme" placeholder="（可选）主旨/梗概，如：雨夜天台，两个陌生人因为一把伞相识，藏着共同秘密" />
            <el-select v-model="novelMode" style="width:140px;flex-shrink:0;">
              <el-option label="完整短篇" value="full" />
              <el-option label="先出大纲" value="outline" />
            </el-select>
            <el-select v-model="reviewGen" style="width:170px;flex-shrink:0;" @change="persistReview('gen')">
              <el-option label="内容无审查" value="unrestricted" />
              <el-option label="番茄平台合规" value="platform" />
            </el-select>
            <el-select v-model="novelProvider" style="width:180px;flex-shrink:0;">
              <el-option label="本地千问 27B（默认）" value="local" />
              <el-option label="云端 Qwen2.5-72B（快）" value="cloud" />
            </el-select>
            <el-button type="primary" :loading="genNoveling" @click="onGenNovel" style="flex-shrink:0;">
              {{ genNoveling ? (usingLocal ? '本地千问写作中…（约30~50分钟）' : '云端写作中…') : (novelMode === 'outline' ? '生成大纲' : '生成小说') }}
            </el-button>
          </div>
        </el-card>

        <!-- B. 生成结果 -->
        <el-card v-if="genResult" shadow="never" class="mb">
          <template #header>
            <b>② 生成结果</b>
            <el-tag :type="genResult.provider === 'local' ? 'success' : 'info'" size="small" class="ml8">
              {{ genResult.provider === 'local' ? '本地千问' : '云端' }}</el-tag>
            <el-tag v-if="genResult.mode === 'serial'" type="warning" size="small" class="ml8">大纲模式</el-tag>
            <span class="hint ml8">已自动存入小说库（可修改后再用）</span>
          </template>
          <el-input v-model="genResult.title" placeholder="标题" maxlength="100" class="mb8" />
          <el-input v-model="genResult.novel" type="textarea" :rows="14" />
          <div class="actions">
            <el-button v-if="genResult.mode === 'serial'" type="primary" :loading="genChaptering" @click="onContinueResult">
              续写第 {{ (genResult.chapterCount || 0) + 1 }} 章
            </el-button>
            <el-button type="success" @click="useResultToAdapt">
              {{ genResult.mode === 'serial' ? '用当前手稿生成编剧' : '用这篇生成编剧' }}
            </el-button>
            <span class="hint">{{ (genResult.novel || '').length }} 字</span>
          </div>
        </el-card>

        <!-- C. 小说库 -->
        <el-card shadow="never">
          <template #header>
            <b>小说库</b><span class="hint ml8">AI 生成的小说自动入库，可查看、复用、删除</span>
            <el-button size="small" text type="primary" style="float:right;" @click="loadLibrary">刷新</el-button>
          </template>
          <el-table :data="library" size="small" v-loading="libraryLoading">
            <el-table-column prop="title" label="标题" min-width="160" show-overflow-tooltip />
            <el-table-column label="进度" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.mode === 'serial'" size="small" type="warning">
                  第 {{ row.chapterCount || 0 }} / {{ row.plannedChapters || '?' }} 章
                </el-tag>
                <el-tag v-else size="small" type="info">完整短篇</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="chars" label="字数" width="90" />
            <el-table-column label="来源" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.provider === 'local' ? 'success' : row.provider === 'cloud' ? 'info' : 'warning'">
                  {{ { local: '本地', cloud: '云端', manual: '手动' }[row.provider] || row.provider }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" label="时间" width="190" />
            <el-table-column label="操作" width="300" fixed="right">
              <template #default="{ row }">
                <el-button size="small" text type="primary" @click="viewLibrary(row)">查看</el-button>
                <el-button v-if="row.mode === 'serial'" size="small" text type="warning" :loading="continuing[row.id]" @click="continueLibrary(row)">
                  续写下一章
                </el-button>
                <el-button size="small" text type="success" @click="useLibraryToAdapt(row)">生成编剧</el-button>
                <el-popconfirm title="确定删除这篇小说？不可恢复" @confirm="removeLibrary(row)">
                  <template #reference><el-button size="small" text type="danger">删除</el-button></template>
                </el-popconfirm>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination v-if="libraryTotal > libraryPage.size" layout="prev, pager, next" :total="libraryTotal"
            :page-size="libraryPage.size" v-model:current-page="libraryPage.page" @current-change="loadLibrary" />
        </el-card>
      </el-tab-pane>

      <!-- ══════════ 页签二：生成编剧 ══════════ -->
      <el-tab-pane label="生成编剧" name="adapt">
        <!-- 步骤条：5 步，当前阶段高亮 -->
        <el-steps :active="currentStep" finish-status="success" align-center class="mb step-bar">
          <el-step title="① 输入" description="粘贴小说" />
          <el-step title="② 编剧" description="事件图谱" />
          <el-step title="③ 分镜" description="自校验" />
          <el-step title="④ 素材" description="角色卡/场景图" />
          <el-step title="⑤ 出片" description="ComfyUI" />
        </el-steps>

        <!-- 阶段卡片（折叠联动步骤条） -->
        <el-collapse v-model="stepOpen" class="step-collapse mb">
        <!-- ① 输入 -->
        <el-collapse-item :name="1">
          <template #title><b>① 输入小说</b><span class="hint ml8">粘贴小说正文，或从「AI 生成小说」页签点「生成编剧」带过来</span></template>
          <el-input v-model="title" placeholder="作品标题（可空，AI 会自拟）" maxlength="100" class="mb8" />
          <el-input v-model="novelText" type="textarea" :rows="10"
            placeholder="粘贴小说正文（一章或几章，最多 20 万字）…" />
          <div class="actions">
            <el-select v-model="reviewAdapt" style="width:170px;" @change="persistReview('adapt')">
              <el-option label="内容无审查" value="unrestricted" />
              <el-option label="红果短剧平台合规" value="platform" />
            </el-select>
            <el-button type="primary" :loading="creating" :disabled="!novelText.trim()" @click="onCreate">生成编剧</el-button>
            <span v-if="task && ['PENDING','SCREENPLAY_RUNNING','STORYBOARD_RUNNING','CHECKING','COMFY_BOOTING'].includes(task.status)" class="hint">
              {{ statusText }}（自动刷新中…）
            </span>
          </div>
        </el-collapse-item>
        </el-collapse>

        <!-- ② 编剧确认 -->
        <el-collapse v-if="detail && ['SCREENPLAY_RUNNING','SCREENPLAY_DONE','STORYBOARD_RUNNING'].includes(detail.status)" v-model="stepOpen" class="step-collapse mb">
        <el-collapse-item :name="2">
          <template #title>
            <b>② 编剧确认</b>
            <el-tag v-if="detail.status === 'SCREENPLAY_DONE'" type="warning" class="ml8">待确认</el-tag>
            <span class="hint ml8">{{ detail.summary }}</span>
          </template>
          <el-alert v-if="detail.status === 'SCREENPLAY_RUNNING'" type="info" :closable="false" class="mb8"
            title="AI 编剧中：拆解事件图谱（约 1~2 分钟）…" />
          <el-alert v-if="detail.status === 'STORYBOARD_RUNNING'" type="info" :closable="false" class="mb8"
            title="编剧已确认，AI 分镜拆分中（约 1~2 分钟）…" />
          <el-table v-if="events.length" :data="events" size="small" border class="mb8">
            <el-table-column prop="id" label="事件" width="70" />
            <el-table-column prop="title" label="标题" min-width="140" />
            <el-table-column prop="summary" label="剧情" min-width="260" show-overflow-tooltip />
            <el-table-column prop="chars" label="在场角色" min-width="120" show-overflow-tooltip />
          </el-table>
          <div class="actions" v-if="detail.status === 'SCREENPLAY_DONE'">
            <el-button type="primary" :loading="confirming" @click="onConfirmScreenplay">确认编剧，开始分镜拆分</el-button>
            <el-button plain :loading="rerunning === 'screenplay'" @click="onRerun('screenplay', '编剧')">不满意，重新编剧</el-button>
            <span class="hint">重新编剧会废弃事件图谱及后续全部分镜/素材/成片</span>
          </div>
        </el-collapse-item>
        </el-collapse>

        <!-- ③ 分镜自校验 -->
        <el-collapse v-if="detail && ['STORYBOARD_RUNNING','CHECKING','DONE','CONFIRMED','ASSETS_RUNNING','ASSETS_DONE','COMFY_BOOTING','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED','FAILED'].includes(detail.status)" v-model="stepOpen" class="step-collapse mb">
        <el-collapse-item :name="3">
          <template #title>
            <b>③ 分镜自校验</b>
            <el-tag :type="checkTagType" class="ml8" size="small">{{ detail.checkOverall || '进行中' }}</el-tag>
            <span class="hint ml8">prodline 门禁核验（结构/锚点/视觉依据/事件溯源）</span>
          </template>
          <template v-if="detail.check && detail.check.storyboard">
            <div class="check-line">
              分镜门禁：<el-tag :type="detail.check.storyboardStatus === 'PASS' ? 'success' : 'danger'" size="small">
                {{ detail.check.storyboardStatus }}</el-tag>
              <span class="hint ml8">共 {{ detail.check.storyboard.shots }} 镜 / {{ detail.check.storyboard.chars }} 个角色锚点</span>
            </div>
            <div class="check-line">
              事件图谱门禁：<el-tag :type="detail.check.eventsStatus === 'PASS' ? 'success' : 'danger'" size="small">
                {{ detail.check.eventsStatus || '—' }}</el-tag>
              <span v-if="detail.check.events" class="hint ml8">{{ detail.check.events.events }} 个事件</span>
            </div>
            <el-alert v-if="detail.check.storyboard && detail.check.storyboard.errors && detail.check.storyboard.errors.length" type="error" :closable="false" class="mb8"
              :title="`分镜未过门禁（${detail.check.storyboard.errors.length} 项）`">
              <div v-for="(e, i) in detail.check.storyboard.errors" :key="i">· {{ e }}</div>
            </el-alert>
            <el-alert v-if="detail.check.events && detail.check.events.errors && detail.check.events.errors.length" type="error" :closable="false" class="mb8"
              :title="`事件图谱未过门禁（${detail.check.events.errors.length} 项）`">
              <div v-for="(e, i) in detail.check.events.errors" :key="i">· {{ e }}</div>
            </el-alert>
            <el-alert v-if="detail.errorMsg && detail.status === 'FAILED'" type="error" :closable="false" :title="detail.errorMsg" class="mb8" />

            <!-- 外部导入：上传图检视（确认前必看） -->
            <template v-if="detail.importAssets">
              <div class="check-line" v-if="(detail.importAssets.charImages || []).length">
                <b>角色图检视：</b>
                <el-image v-for="f in detail.importAssets.charImages" :key="f.path" :src="ndRawUrl(f.path)"
                  :preview-src-list="[ndRawUrl(f.path)]" fit="cover"
                  style="width:72px;height:96px;margin-right:6px;border-radius:4px;" />
              </div>
              <div class="check-line" v-if="(detail.importAssets.shotImages || []).length">
                <b>镜关键帧检视（出视频首参考）：</b>
                <el-image v-for="f in detail.importAssets.shotImages" :key="f.path" :src="ndRawUrl(f.path)"
                  :preview-src-list="[ndRawUrl(f.path)]" fit="cover"
                  style="width:54px;height:96px;margin-right:6px;border-radius:4px;" />
              </div>
              <el-alert v-if="!importStagingEmpty" type="info" :closable="false" class="mb8"
                :title="'导入资产：角色图 ' + (detail.importAssets.charImages || []).length + ' 张、关键帧 '
                  + (detail.importAssets.shotImages || []).length + ' 张；素材环节将复用角色图，出片时关键帧作对应镜的首参考图'" />
            </template>
          </template>

          <el-table v-if="shots.length" :data="pagedShots" size="small" border class="mb8" :row-class-name="shotRowClass">
            <el-table-column prop="id" label="#" width="52" />
            <el-table-column prop="shot_id" label="镜号" width="80" />
            <el-table-column prop="visual" label="画面" min-width="260" show-overflow-tooltip />
            <el-table-column label="台词" min-width="180">
              <template #default="{ row }">
                <span v-if="(row.lines || []).length">{{ (row.lines || []).join(' / ') }}</span>
                <el-tag v-else size="small" type="info">无台词镜</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="frames" label="帧数" width="70" />
            <el-table-column prop="events" label="事件" width="110">
              <template #default="{ row }">{{ (row.events || []).join(',') }}</template>
            </el-table-column>
          </el-table>
          <el-pagination v-if="shots.length > pageSize" layout="prev, pager, next" :page-size="pageSize"
            :total="shots.length" v-model:current-page="page" class="mb8" />

          <div class="actions" v-if="detail.status === 'DONE'">
            <el-button v-if="detail.checkOverall === 'PASS'" type="success" :loading="confirming" @click="onConfirm">
              确认无误，进入下游制作
            </el-button>
            <el-button v-else type="warning" disabled>自校验未通过，确认已被拦截</el-button>
            <el-button v-if="detail.source !== 'IMPORT'" plain :loading="rerunning === 'storyboard'" @click="onRerun('storyboard', '分镜')">
              {{ detail.checkOverall === 'PASS' ? '不满意，重新生成分镜' : '重新生成分镜（门禁未过）' }}
            </el-button>
            <span class="hint">{{ detail.source === 'IMPORT' ? '导入分镜如需修改请改源 JSON 后重新导入' : '重新调用 LLM 拆分并再次自校验；已有分镜会被覆盖' }}</span>
          </div>
          <el-alert v-if="detail.status === 'CONFIRMED' && confirmResult" type="success" :closable="false"
            :title="'分镜已落盘：' + confirmResult.projectDir" class="mb8" />
        </el-collapse-item>
        </el-collapse>

        <!-- ④ 素材生成与验收 -->
        <el-collapse v-if="detail && ['CONFIRMED','ASSETS_RUNNING','ASSETS_DONE','COMFY_BOOTING','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED','FAILED'].includes(detail.status)" v-model="stepOpen" class="step-collapse mb">
        <el-collapse-item :name="4">
          <template #title>
            <b>④ 素材生成与验收</b>
            <el-tag v-if="detail.assets" :type="detail.assets.overall === 'PASS' ? 'success' : 'danger'" size="small" class="ml8">
              {{ detail.assets.overall || '—' }}</el-tag>
            <span class="hint ml8">角色定妆卡 / 场景图（ComfyUI Qwen-Image）</span>
          </template>
          <div class="actions" v-if="detail.status === 'CONFIRMED'">
            <el-button type="primary" :loading="asseting" @click="onGenAssets">自动出角色卡与场景图</el-button>
            <span class="hint">出完会生成素材验收清单，确认后才开跑成片</span>
          </div>
          <div v-if="detail.status === 'ASSETS_RUNNING'" class="mb8" style="display:flex;align-items:center;gap:12px;">
            <el-alert type="info" :closable="false" title="角色卡/场景图生成中（ComfyUI，逐张 1~3 分钟）…" style="flex:1;" />
            <el-button size="small" :loading="refreshing" @click="manualRefresh">刷新</el-button>
          </div>
          <el-alert v-if="detail.status === 'FAILED' && detail.errorMsg" type="error" :closable="false" class="mb8">
            <template #title>
              失败：{{ detail.errorMsg }}
              <el-button size="small" type="warning" style="margin-left:12px;" :loading="confirming" @click="onRetryAssets">重试生成素材</el-button>
            </template>
          </el-alert>

          <!-- 素材验收清单（二道门） -->
          <template v-if="detail.status === 'ASSETS_DONE' || (detail.assets && ['ASSETS_DONE','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED'].includes(detail.status))">
            <div class="check-line mb8">
              <b>素材验收清单</b>
              <el-tag :type="detail.assets?.overall === 'PASS' ? 'success' : 'danger'" size="small" class="ml8">
                {{ detail.assets?.overall || '—' }}</el-tag>
              <span class="hint ml8">逐张核对：角色定妆卡 / 场景图</span>
            </div>
            <el-row :gutter="12" class="mb8">
              <el-col v-for="a in allAssets" :key="a.file" :span="8" :lg="6">
                <el-card shadow="hover" body-style="padding:6px">
                  <el-image :src="assetSrc(a.file)" fit="cover" style="width:100%;height:160px"
                    :preview-src-list="[assetSrc(a.file)]" preview-teleported />
                  <div class="asset-name">
                    <el-tag size="small" :type="a.type === 'char' ? 'primary' : 'warning'">{{ a.type === 'char' ? '角色' : '场景' }}</el-tag>
                    {{ a.name }}
                    <el-tooltip v-if="a.variant" content="以该角色基准定妆卡为参考，用 Edit-2511 生成的一致性变体" placement="top">
                      <el-tag size="small" type="info">变体·{{ a.variant }}</el-tag>
                    </el-tooltip>
                    <el-tag v-if="a.source === 'user-upload'" size="small" type="success">已替换</el-tag>
                    <el-tag v-else-if="['ai-regenerated','ai-edit-regenerated'].includes(a.source)" size="small" type="warning">已重生成</el-tag>
                  </div>
                  <el-input v-model="assetPromptEdits[a.file]" type="textarea" :rows="2" size="small" class="mb4"
                    placeholder="提示词（可修改后点「重生成」）" />
                  <div class="asset-actions">
                    <el-button size="small" text type="primary" :loading="regeneratingFile === a.file"
                      @click="onRegenerateAsset(a)">
                      按提示词重生成
                    </el-button>
                    <el-upload :show-file-list="false" accept="image/png,image/jpeg"
                      :before-upload="(f) => onUploadAsset(a, f) || false">
                      <el-button size="small" text type="success" :loading="uploadingFile === a.file">上传替换</el-button>
                    </el-upload>
                  </div>
                </el-card>
              </el-col>
            </el-row>
            <div class="actions" v-if="detail.status === 'ASSETS_DONE'">
              <el-button v-if="detail.assets?.overall === 'PASS'" type="success" :loading="producing" @click="onProduce">
                确认素材，代填配置直接出片
              </el-button>
              <el-button v-else type="warning" :loading="rerunning === 'assets'" @click="onRerun('assets', '素材')">
                素材自校验未过，重新生成
              </el-button>
              <el-button v-if="detail.assets?.overall === 'PASS'" plain :loading="rerunning === 'assets'" @click="onRerun('assets', '素材')">
                不满意，整批重新生成素材
              </el-button>
            </div>
          </template>
        </el-collapse-item>
        </el-collapse>

        <!-- ⑤ 出片 -->
        <el-collapse v-if="detail && ['COMFY_BOOTING','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED'].includes(detail.status)" v-model="stepOpen" class="step-collapse mb">
        <el-collapse-item :name="5">
          <template #title>
            <b>⑤ 出片</b>
            <el-tag :type="detail.status === 'PRODUCTION_DONE' ? 'success' : 'warning'" size="small" class="ml8">
              {{ statusTextOf(detail.status) }}</el-tag>
          </template>
          <el-alert v-if="detail.status === 'COMFY_BOOTING'" type="info" :closable="false" class="mb8"
            title="成片模块（ComfyUI）冷启动中：约 1~3 分钟，就绪后自动继续出片（请勿重复点击）" />
          <el-alert v-if="detail.status === 'PRODUCTION_RUNNING'" type="success" :closable="false"
            :title="'分镜成片生产中：profile 已代填 ' + (detail.profilePath || '') + '，台账见 ' + runWatch" class="mb8" />
          <div v-if="['COMFY_BOOTING', 'PRODUCTION_RUNNING'].includes(detail.status)" class="actions mb8">
            <el-button type="danger" plain :loading="canceling" @click="onCancelProduction">取消出片</el-button>
            <span class="hint">中止当前出片并回退到素材已确认；若有多部排队，取消的这部会被跳过</span>
          </div>
          <el-alert v-if="detail.status === 'PRODUCTION_DONE'" type="success" :closable="false"
            title="成片已完成！可在「资产明细」页查看全部产出（单镜视频/成片/验收单）" class="mb8" />
          <el-alert v-if="detail.status === 'PRODUCTION_FAILED' && detail.errorMsg" type="error" :closable="false" :title="detail.errorMsg" class="mb8" />
          <!-- 验收分类决策面板（半自动闭环：机器分两档，人勾选重出/豁免） -->
          <div v-if="detail.status === 'PRODUCTION_FAILED'" class="accept-panel mb8">
            <el-button type="primary" :loading="classifying" @click="onAcceptClassify">验收分类</el-button>
            <span class="hint ml8">机器分析验收单，区分「需重出 / 可豁免 / 已通过」镜头，你只勾选拍板</span>

            <template v-if="classifyResult">
              <div class="mt8">
                <el-tag size="small" type="danger">需重出 {{ bShots.length }}</el-tag>
                <el-tag size="small" type="warning" class="ml8">已豁免 {{ cShots.length }}</el-tag>
                <el-tag size="small" type="success" class="ml8">通过 {{ passShots.length }}</el-tag>
                <el-tag size="small" type="info" class="ml8">无台词 {{ skipShots.length }}</el-tag>
                <span v-if="bShots.length" class="hint ml8">重出估算 ≈ {{ bShots.length * (classifyResult.regenMinPerShot || 38) }} 分钟 GPU</span>
              </div>

              <el-table v-if="bShots.length" :data="bShots" size="small" border class="mt8" @selection-change="onSelectionChange">
                <el-table-column type="selection" width="40" />
                <el-table-column prop="shot" label="镜号" width="80" />
                <el-table-column prop="text_verdict" label="台词门" width="80" />
                <el-table-column prop="similarity" label="相似度" width="80" />
                <el-table-column prop="lip_verdict" label="口型门" width="80" />
                <el-table-column prop="offset_frames" label="offset" width="80" />
                <el-table-column prop="face_rate" label="脸帧" width="80" />
                <el-table-column prop="reason" label="判定原因" min-width="220" show-overflow-tooltip />
                <el-table-column label="操作" width="80" align="center">
                  <template #default="{ row }">
                    <el-button size="small" text type="warning" :loading="waiving === row.shot" @click="onWaiveShot(row.shot)">豁免</el-button>
                  </template>
                </el-table-column>
              </el-table>

              <div v-if="bShots.length" class="actions mt8">
                <el-button type="danger" :loading="regening" :disabled="!selectedRegen.length" @click="onRegenShots">
                  重出勾选的 {{ selectedRegen.length }} 镜
                </el-button>
                <span class="hint">只重出勾选镜头，其余不动；重出后自动重走验收链</span>
              </div>

              <div v-if="cShots.length" class="mt8">
                <span class="hint">已豁免：{{ cShots.map((s) => s.shot).join('、') }}（留痕喂门槛校准）</span>
              </div>
            </template>
          </div>
          <div class="actions" v-if="['PRODUCTION_DONE', 'PRODUCTION_FAILED'].includes(detail.status)">
            <el-button plain :loading="rerunning === 'produce'" @click="onRerun('produce', '出片')">不满意，重新出片</el-button>
            <span class="hint">重新跑 prodline 全链（doctor + run），覆盖旧成片</span>
          </div>
        </el-collapse-item>
        </el-collapse>

      </el-tab-pane>
      <!-- ══════════ 页签三：外部导入（分镜提示 + 角色图）══════════ -->
      <el-tab-pane label="导入分镜" name="import">
        <el-card shadow="never" class="mb">
          <template #header><b>外部导入：分镜提示 + 角色图 → 检视 → 出视频</b>
            <span class="hint ml8">跳过 AI 编剧/分镜/出图；上传后自动跑结构自校验，检视确认后走同一条素材与出片链</span></template>
          <el-form label-width="90px">
            <el-form-item label="标题">
              <el-input v-model="impTitle" placeholder="如：颜良不想毁灭人类·黄金三章" maxlength="100" style="max-width:420px;" />
            </el-form-item>
            <el-form-item label="分镜 JSON">
              <input type="file" accept=".json,application/json" @change="onImpFile" />
              <div class="hint" style="width:100%;">prodline 分镜契约（chars/scenes/shots[]，每镜 visual 必填、frames=秒×24）；
                分镜提示词 md 请先用转换脚本转成 JSON 再上传</div>
            </el-form-item>
            <el-form-item label="角色图">
              <input type="file" accept="image/png,image/jpeg" multiple @change="onImpChars" />
              <div class="hint" style="width:100%;">文件名主名 = 角色名，如 颜良.png、周满仓.png（可多选；已有角色图导入后素材环节自动复用不再重生成）</div>
            </el-form-item>
            <el-form-item label="镜关键帧">
              <input type="file" accept="image/png,image/jpeg" multiple @change="onImpShots" />
              <div class="hint" style="width:100%;">文件名主名 = 镜号 shot_id，如 zd-01.png（可多选；出视频时作为该镜的首参考图）</div>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="importing" :disabled="!impTitle.trim() || !impStoryboardText" @click="onImport">
                上传并自校验
              </el-button>
              <span v-if="impStoryboardText" class="hint ml8">已选分镜 JSON（{{ impStoryboardText.length }} 字符）
                · 角色图 {{ impCharFiles.length }} 张 · 关键帧 {{ impShotFiles.length }} 张</span>
            </el-form-item>
          </el-form>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 小说查看弹窗 -->
    <el-dialog v-model="viewDialog" :title="viewItem.title" width="800px" top="5vh">
      <div class="hint mb8">
        主旨：{{ viewItem.theme || '（无）' }} · {{ (viewItem.content || '').length }} 字 · {{ viewItem.createdAt }}
        <el-tag v-if="viewItem.mode === 'serial'" size="small" type="warning" class="ml8">已写 {{ viewItem.chapterCount || 0 }} 章</el-tag>
      </div>
      <div v-if="viewItem.mode === 'serial' && viewItem.outline" class="mb8">
        <el-collapse>
          <el-collapse-item title="大纲与人设" name="outline">
            <div class="novel-view">{{ viewItem.outline }}</div>
          </el-collapse-item>
        </el-collapse>
      </div>
      <div v-if="viewItem.chapters && viewItem.chapters.length" class="mb8">
        <el-collapse>
          <el-collapse-item v-for="ch in viewItem.chapters" :key="ch.chapter" :title="ch.title" :name="String(ch.chapter)">
            <div class="hint mb4">第 {{ ch.chapter }} 章 · {{ ch.words }} 字</div>
            <div class="novel-view">{{ ch.content }}</div>
          </el-collapse-item>
        </el-collapse>
      </div>
      <div v-if="!viewItem.chapters || !viewItem.chapters.length" class="novel-view">{{ viewItem.content }}</div>
      <template #footer>
        <el-button v-if="viewItem.mode === 'serial'" type="primary" :loading="genChaptering" @click="continueViewed">
          续写下一章
        </el-button>
        <el-button type="success" @click="useViewedToAdapt">用这篇生成编剧</el-button>
      </template>
    </el-dialog>

  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { statusTextOf } from '@/utils/novelDirectStatus'
import { TrendCharts } from '@element-plus/icons-vue'

const activeTab = ref('gen')
const router = useRouter()

// ── 编剧 Tab 状态（原有逻辑）────────────────────────────────
const title = ref('')
const novelText = ref('')
const creating = ref(false)
const confirming = ref(false)
const task = ref(null)
const detail = ref(null)
const confirmResult = ref(null)
const page = ref(1)
const pageSize = 8
let timer = null
const route = useRoute()

const statusText = computed(() => statusTextOf(task.value?.status) === '—' ? '' : statusTextOf(task.value?.status))

const allAssets = computed(() => [
  ...((detail.value?.assets?.cards) || []),
  ...((detail.value?.assets?.scenes) || []),
])
const runWatch = computed(() => 'D:/project/code/ai-drama/ai-drama-backend/drama-server/runs')
const shots = computed(() => detail.value?.storyboard?.shots || [])
const pagedShots = computed(() => shots.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const checkTagType = computed(() => (detail.value?.checkOverall === 'PASS' ? 'success' : 'danger'))
const events = computed(() => detail.value?.events?.events || [])

const assetRefreshKey = ref(0)

function assetSrc(f) {
  return '/api/novel-direct/file?path=' + encodeURIComponent(f) + '&_r=' + assetRefreshKey.value
}

// ── 页签一：AI 生成小说 ────────────────────────────────────
const novelTheme = ref('')
const novelProvider = ref('local')
const novelMode = ref('full')
/** 页签一专属：内容审查工作流模式（unrestricted=无审查 / platform=番茄合规）。与页签二互不影响。 */
const reviewGen = ref(localStorage.getItem('nd_review_gen') || 'unrestricted')
const reviewAdapt = ref(localStorage.getItem('nd_review_adapt') || 'unrestricted')
/** 两个页签的审查模式各自持久化，互不读写对方的 key。 */
function persistReview(which) {
  if (which === 'gen') localStorage.setItem('nd_review_gen', reviewGen.value)
  else localStorage.setItem('nd_review_adapt', reviewAdapt.value)
}
const usingLocal = ref(true)
const genNoveling = ref(false)
const genChaptering = ref(false)
const genResult = ref(null)

async function onGenNovel() {
  genNoveling.value = true
  usingLocal.value = novelProvider.value === 'local'
  try {
    const model = novelProvider.value === 'cloud' ? 'Qwen/Qwen2.5-72B-Instruct' : ''
    const r = await novelDirectApi.generateNovel(novelTheme.value, model, novelMode.value, novelProvider.value, reviewGen.value)
    genResult.value = {
      title: r.title, novel: r.novel, provider: r.provider, libraryId: r.libraryId,
      mode: r.mode, plannedChapters: r.plannedChapters, chapterCount: r.chapterCount || 0, chapters: []
    }
    ElMessage.success((r.provider === 'local' ? '本地千问' : '云端') + '已生成' + (r.mode === 'serial' ? '大纲' : '《' + r.title + '》') + '，已存入小说库')
    loadLibrary()
  } finally {
    genNoveling.value = false
  }
}

async function onContinueResult() {
  if (!genResult.value || !genResult.value.libraryId) return
  genChaptering.value = true
  try {
    const r = await doContinue(genResult.value.libraryId)
    genResult.value.chapterCount = r.chapterCount
    genResult.value.novel = r.content
    ElMessage.success('已续写第 ' + r.chapter + ' 章')
    loadLibrary()
  } finally {
    genChaptering.value = false
  }
}

async function doContinue(libraryId) {
  const model = novelProvider.value === 'cloud' ? 'Qwen/Qwen2.5-72B-Instruct' : ''
  return await novelDirectApi.continueChapter(libraryId, model, novelProvider.value, reviewGen.value)
}

/** 生成结果 → 编剧页签（衔接）。 */
function useResultToAdapt() {
  if (!genResult.value) return
  title.value = genResult.value.title || ''
  novelText.value = genResult.value.novel || ''
  activeTab.value = 'adapt'
  ElMessage.success('已带入编剧页签，确认后点「生成编剧」')
}

// ── 小说库 ─────────────────────────────────────────────────
const library = ref([])
const libraryLoading = ref(false)
const libraryTotal = ref(0)
const libraryPage = ref({ page: 1, size: 20 })
const viewDialog = ref(false)
const viewItem = ref({})
const continuing = ref({})

async function loadLibrary() {
  libraryLoading.value = true
  try {
    const r = await novelDirectApi.listLibrary(libraryPage.value.page, libraryPage.value.size)
    library.value = r.items || []
    libraryTotal.value = r.total || 0
  } finally {
    libraryLoading.value = false
  }
}

function parseChapters(json) {
  try {
    return JSON.parse(json || '[]')
  } catch { return [] }
}

async function viewLibrary(row) {
  const d = await novelDirectApi.libraryDetail(row.id)
  viewItem.value = {
    ...d,
    theme: row.theme,
    createdAt: row.createdAt,
    chapters: parseChapters(d.chaptersJson)
  }
  viewDialog.value = true
}

async function continueLibrary(row) {
  continuing.value[row.id] = true
  try {
    const r = await doContinue(row.id)
    ElMessage.success('已续写《' + row.title + '》第 ' + r.chapter + ' 章')
    await loadLibrary()
    // 如果弹窗正打开，刷新详情
    if (viewDialog.value && viewItem.value.id === row.id) await viewLibrary(row)
  } finally {
    continuing.value[row.id] = false
  }
}

async function continueViewed() {
  if (!viewItem.value.id) return
  genChaptering.value = true
  try {
    const r = await doContinue(viewItem.value.id)
    ElMessage.success('已续写第 ' + r.chapter + ' 章')
    await viewLibrary({ id: viewItem.value.id })
    await loadLibrary()
  } finally {
    genChaptering.value = false
  }
}

async function useLibraryToAdapt(row) {
  const d = await novelDirectApi.libraryDetail(row.id)
  title.value = d.title || ''
  novelText.value = d.content || ''
  activeTab.value = 'adapt'
  ElMessage.success('已加载《' + (d.title || '') + '》，确认后点「生成编剧」')
}

function useViewedToAdapt() {
  viewDialog.value = false
  title.value = viewItem.value.title || ''
  novelText.value = viewItem.value.content || ''
  activeTab.value = 'adapt'
}

async function removeLibrary(row) {
  await novelDirectApi.deleteLibrary(row.id)
  ElMessage.success('已删除《' + row.title + '》')
  loadLibrary()
}

// ── 编剧流程（原有逻辑）─────────────────────────────────────
async function onConfirmScreenplay() {
  confirming.value = true
  try {
    await novelDirectApi.screenplayConfirm(task.value.id)
    ElMessage.success('编剧已确认，进入分镜拆分')
    poll(task.value.id)
  } finally {
    confirming.value = false
  }
}

async function onCreate() {
  creating.value = true
  try {
    const { id, title: t } = await novelDirectApi.create({ title: title.value, novelText: novelText.value, reviewMode: reviewAdapt.value })
    if (t && !title.value.trim()) title.value = t
    ElMessage.success('已提交，AI 编剧中')
    task.value = { id, status: 'PENDING' }
    detail.value = null
    confirmResult.value = null
    await poll(id)
  } finally {
    creating.value = false
  }
}

async function poll(id) {
  stopTimer()
  timer = setInterval(async () => {
    try {
      const d = await novelDirectApi.detail(id)
      detail.value = d
      task.value = d
      page.value = 1
      // 进行中状态持续轮询；PRODUCTION_RUNNING 也要轮（出片跑完要收到 PRODUCTION_DONE/FAILED）
      if (!['PENDING', 'SCREENPLAY_RUNNING', 'STORYBOARD_RUNNING', 'CHECKING', 'ASSETS_RUNNING', 'COMFY_BOOTING', 'PRODUCTION_RUNNING'].includes(d.status)) {
        stopTimer()
      }
    } catch (e) {
      // 轮询期间后端重启/网络抖动不重抛，保持轮询
    }
  }, 4000)
}

// ── 外部导入（分镜 JSON + 角色图/镜关键帧，2026-10-12）─────────
const impTitle = ref('')
const impStoryboardText = ref('')
const impCharFiles = ref([])
const impShotFiles = ref([])
const importing = ref(false)
/** 后端 /file-raw 预览 URL（projectsRoot 白名单内，含导入暂存区）。 */
const ndRawUrl = (p) => '/api/novel-direct/file-raw?path=' + encodeURIComponent(p)
const importStagingEmpty = computed(() => {
  const ia = detail.value?.importAssets
  if (!ia) return false
  return !(ia.charImages || []).length && !(ia.shotImages || []).length
})

function onImpFile(e) {
  const f = e.target.files && e.target.files[0]
  if (!f) return
  const rd = new FileReader()
  rd.onload = () => { impStoryboardText.value = String(rd.result || '') }
  rd.readAsText(f, 'utf-8')
}
function onImpChars(e) { impCharFiles.value = Array.from(e.target.files || []) }
function onImpShots(e) { impShotFiles.value = Array.from(e.target.files || []) }

async function onImport() {
  importing.value = true
  try {
    const fd = new FormData()
    fd.append('title', impTitle.value)
    fd.append('storyboard', impStoryboardText.value)
    for (const f of impCharFiles.value) fd.append('charImages', f)
    for (const f of impShotFiles.value) fd.append('shotImages', f)
    const d = await novelDirectApi.importProject(fd)
    ElMessage.success('导入完成，自校验 ' + (d.checkOverall || '—') + '，请在下方检视分镜与图片')
    task.value = { id: d.id, status: d.status }
    detail.value = d
    stepOpen.value = [3]
    stopTimer()
    activeTab.value = 'adapt'   // ③ 自校验/确认与 ④⑤ 段都在改编页签下方
    if (d.id) history.replaceState(null, '', '?id=' + d.id)
  } finally {
    importing.value = false
  }
}

function stopTimer() {
  if (timer) { clearInterval(timer); timer = null }
}

async function onConfirm() {
  confirming.value = true
  try {
    confirmResult.value = await novelDirectApi.confirm(task.value.id)
    ElMessage.success('分镜已确认落盘，可进入素材生成')
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
  } finally {
    confirming.value = false
  }
}

const asseting = ref(false)
const producing = ref(false)
const canceling = ref(false)
const refreshing = ref(false)
/** 当前正在重跑的节点（screenplay/storyboard/assets/produce），给对应按钮加 loading。 */
const rerunning = ref('')

/** 从指定节点重新执行（回退该节点及下游）。后端只允许非运行中的终态回退。 */
async function onRerun(stage, label) {
  const id = task.value?.id || detail.value?.id
  if (!id) return
  rerunning.value = stage
  try {
    await novelDirectApi.rerun(id, stage)
    ElMessage.success('已从「' + label + '」节点重新执行')
    poll(id)
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '重跑失败')
  } finally {
    rerunning.value = ''
  }
}

async function manualRefresh() {
  refreshing.value = true
  try {
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
  } finally {
    refreshing.value = false
  }
}

async function onRetryAssets() {
  confirming.value = true
  try {
    await novelDirectApi.generateAssets(task.value.id)
    ElMessage.success('已重新提交素材生成')
    poll(task.value.id)
  } finally {
    confirming.value = false
  }
}

async function onGenAssets() {
  asseting.value = true
  try {
    await novelDirectApi.generateAssets(task.value.id)
    ElMessage.success('素材生成已启动（ComfyUI 会自动拉起）')
    poll(task.value.id)
  } finally {
    asseting.value = false
  }
}

async function onProduce() {
  producing.value = true
  try {
    const r = await novelDirectApi.produce(task.value.id)
    ElMessage.success(r.status === 'COMFY_BOOTING' ? '成片模块冷启动中，就绪后自动继续出片' : '出片已启动（doctor 已过）')
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
    if (d.status === 'COMFY_BOOTING') poll(task.value.id)
  } finally {
    producing.value = false
  }
}

async function onCancelProduction() {
  const id = task.value?.id || detail.value?.id
  if (!id) return
  try {
    await ElMessageBox.confirm(
      '确定取消出片？会中止当前 run 进程并回退到「素材已确认」，之后可重新出片（已生成的单镜视频不删除）。',
      '取消出片', { type: 'warning', confirmButtonText: '取消出片', cancelButtonText: '再想想', confirmButtonClass: 'el-button--danger' },
    )
  } catch {
    return // 用户取消
  }
  canceling.value = true
  try {
    await novelDirectApi.cancelProduction(id)
    ElMessage.success('已取消出片，回退到素材已确认')
    const d = await novelDirectApi.detail(id)
    detail.value = d; task.value = d
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '取消出片失败')
  } finally {
    canceling.value = false
  }
}

// ── 出片验收分类决策面板（半自动闭环：机器分两档，人勾选重出/豁免）──────────────
const classifying = ref(false)
const classifyResult = ref(null)   // { available, classify:{tiers:{B,C,pass,skip}}, regenMinPerShot }
const regening = ref(false)
const selectedRegen = ref([])      // 勾选要重出的镜号
const waiving = ref('')            // 正在豁免的镜号

const tiers = computed(() => classifyResult.value?.classify?.tiers || {})
const bShots = computed(() => tiers.value.B || [])
const cShots = computed(() => tiers.value.C || [])
const passShots = computed(() => tiers.value.pass || [])
const skipShots = computed(() => tiers.value.skip || [])

async function onAcceptClassify() {
  const id = task.value?.id || detail.value?.id
  if (!id) return
  classifying.value = true
  try {
    const r = await novelDirectApi.acceptClassify(id)
    classifyResult.value = r
    selectedRegen.value = []
    if (!r.available) ElMessage.warning(r.note || '无验收单，无法分类')
    else ElMessage.success('验收分类完成（重出 ' + bShots.value.length + ' 镜）')
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '验收分类失败')
  } finally {
    classifying.value = false
  }
}

function onSelectionChange(rows) {
  selectedRegen.value = rows.map((r) => r.shot)
}

async function onRegenShots() {
  const id = task.value?.id || detail.value?.id
  if (!id) return
  if (!selectedRegen.value.length) { ElMessage.warning('请先勾选要重出的镜头'); return }
  regening.value = true
  try {
    // 镜号可能是 "1" 或 "zd-08"，提取数字给后端 gen.only
    const shots = selectedRegen.value
      .map((s) => parseInt(String(s).replace(/\D/g, ''), 10))
      .filter((n) => !isNaN(n))
    await novelDirectApi.regenShots(id, shots)
    ElMessage.success('已提交单镜重出（' + shots.length + ' 镜），重走验收链')
    classifyResult.value = null
    poll(id)
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '单镜重出失败')
  } finally {
    regening.value = false
  }
}

async function onWaiveShot(shot) {
  const id = task.value?.id || detail.value?.id
  if (!id) return
  let reason = '人工判定可接受'
  try {
    const r = await ElMessageBox.prompt('为什么豁免这镜？（留痕喂门槛校准）', '豁免镜头 ' + shot, {
      confirmButtonText: '确认豁免', cancelButtonText: '取消', inputValue: reason,
    })
    reason = r.value || reason
  } catch {
    return // 用户取消
  }
  waiving.value = shot
  try {
    await novelDirectApi.waiveShot(id, shot, reason)
    ElMessage.success('已豁免 ' + shot + '（留痕）')
    const t = classifyResult.value?.classify?.tiers
    if (t) {
      t.B = (t.B || []).filter((e) => e.shot !== shot)
      if (!t.C) t.C = []
      t.C.push({ shot, waived: true })
    }
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '豁免失败')
  } finally {
    waiving.value = ''
  }
}

const uploadingFile = ref('')
const regeneratingFile = ref('')
const assetPromptEdits = ref({})

function syncAssetPrompts() {
  for (const a of allAssets.value) {
    if (assetPromptEdits.value[a.file] === undefined) {
      assetPromptEdits.value[a.file] = a.prompt || ''
    }
  }
}

function onUploadAsset(asset, file) {
  uploadingFile.value = asset.file
  novelDirectApi.upload(task.value.id || detail.value.id, asset.file, file)
    .then((d) => {
      detail.value = d; task.value = d
      assetRefreshKey.value++
      ElMessage.success('已替换：' + asset.name + '（原图留了 .bak 备份）')
    })
    .finally(() => { uploadingFile.value = '' })
  return false
}

async function onRegenerateAsset(asset) {
  regeneratingFile.value = asset.file
  try {
    const prompt = assetPromptEdits.value[asset.file] || ''
    const d = await novelDirectApi.regenerateAsset(task.value.id || detail.value.id, asset.file, prompt)
    detail.value = d; task.value = d
    assetRefreshKey.value++
    ElMessage.success('已重生成：' + asset.name + '（原图留了 .bak 备份）')
  } finally {
    regeneratingFile.value = ''
  }
}

function shotRowClass({ row }) {
  const ev = row.events || []
  return ev.length === 0 ? 'shot-no-events' : ''
}

watch(() => detail.value?.assets, () => syncAssetPrompts(), { deep: true })

// ── 页签二状态：步骤推导 + 折叠联动 ────────────────────────
/** 根据 detail.status 推导当前在第几步（0=输入 1=编剧 2=分镜 3=素材 4=出片）。 */
const currentStep = computed(() => {
  const s = detail.value?.status || task.value?.status
  if (!s || s === 'PENDING') return 0
  if (['SCREENPLAY_RUNNING', 'SCREENPLAY_DONE'].includes(s)) return 1
  if (['STORYBOARD_RUNNING', 'CHECKING', 'DONE'].includes(s)) return 2
  if (['CONFIRMED', 'ASSETS_RUNNING', 'ASSETS_DONE', 'FAILED'].includes(s)) return 3
  if (['COMFY_BOOTING', 'PRODUCTION_RUNNING', 'PRODUCTION_FAILED', 'PRODUCTION_DONE'].includes(s)) return 4
  return 0
})
/** 折叠面板展开项：默认展开当前步骤（+1 因为 el-collapse-item 的 name 从 1 开始）。 */
const stepOpen = ref([])
watch(currentStep, (v) => { stepOpen.value = [v + 1] }, { immediate: true })

/** 从「历史任务·查看流程」/站内通知跳进来时，按 URL ?id= 载入指定任务（否则空白新建）。 */
function initFromRoute() {
  const qid = route.query.id ? Number(route.query.id) : null
  if (!qid) return
  // 带 id 跳入 = 查看某个任务的流程，直接落到「生成编剧」页签，别再停在「AI 生成小说」
  activeTab.value = 'adapt'
  novelDirectApi.detail(qid).then((d) => {
    detail.value = d
    task.value = d
    page.value = 1
    if (['PENDING', 'SCREENPLAY_RUNNING', 'STORYBOARD_RUNNING', 'CHECKING', 'ASSETS_RUNNING', 'COMFY_BOOTING', 'PRODUCTION_RUNNING'].includes(d.status)) {
      poll(qid)
    }
  }).catch(() => {})
}

onMounted(() => { loadLibrary(); initFromRoute() })
onBeforeUnmount(() => stopTimer())
</script>

<style scoped>
.mb { margin-bottom: 16px; }
.mb8 { margin-bottom: 8px; }
.ml8 { margin-left: 8px; }
.actions { margin-top: 12px; display: flex; align-items: center; gap: 12px; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.check-line { line-height: 1.9; }
.asset-name { font-size: 12px; margin-top: 4px; display: flex; align-items: center; gap: 4px; }
.asset-actions { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; }
.mb4 { margin-bottom: 4px; }
.gen-input-row { display: flex; gap: 8px; flex-wrap: wrap; }
.gen-input-row .el-input { flex: 1; min-width: 260px; }
.novel-view { white-space: pre-wrap; line-height: 1.8; max-height: 60vh; overflow: auto; }
.nd-tabs :deep(.el-tabs__item) { font-size: 15px; }
.mt8 { margin-top: 8px; }
:deep(.shot-no-events) { background-color: var(--el-color-danger-light-9) !important; }

/* 产出资产明细（精选展示） */
.asset-section { margin-bottom: 20px; }
.asset-section-title { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; font-size: 14px; }
.artifact-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; font-size: 12px; }
.artifact-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 70%; }
.artifact-size { color: var(--el-text-color-secondary); flex-shrink: 0; }
.prompt-box {
  margin-top: 4px; font-size: 12px; color: var(--el-text-color-secondary);
  line-height: 1.5; display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden;
  word-break: break-all;
}
.json-view {
  white-space: pre-wrap; word-break: break-word; line-height: 1.6; max-height: 50vh; overflow: auto;
  font-family: 'Consolas', 'Microsoft YaHei', monospace; font-size: 13px;
  background: var(--el-fill-color-light); border-radius: 4px; padding: 10px; margin: 0;
}

/* 步骤条 + 阶段折叠 */
.step-bar { padding: 12px 0 0; }
.step-collapse { border: none; }
.step-collapse :deep(.el-collapse-item__header) { font-size: 15px; font-weight: 500; padding: 0 12px; }
.step-collapse :deep(.el-collapse-item__content) { padding: 12px; }
</style>
