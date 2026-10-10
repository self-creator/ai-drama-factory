<template>
  <div class="page">
    <PageHeader title="小说直通" subtitle="① AI 写小说 → ② 生成编剧与分镜 → ③ 出素材 → ④ 出片，全程自动拉起/释放本地算力" />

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
        <!-- 步骤条：6 步，当前阶段高亮 -->
        <el-steps :active="currentStep" finish-status="success" align-center class="mb step-bar">
          <el-step title="① 输入" description="粘贴小说" />
          <el-step title="② 编剧" description="事件图谱" />
          <el-step title="③ 分镜" description="自校验" />
          <el-step title="④ 素材" description="角色卡/场景图" />
          <el-step title="⑤ 出片" description="ComfyUI" />
          <el-step title="⑥ 资产" description="产出明细" />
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
            <span class="hint">确认后进入分镜环节；不满意可修改小说后重新生成编剧</span>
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
            <template v-else>
              <el-button type="warning" disabled>自校验未通过，确认已被拦截</el-button>
              <el-button type="primary" :loading="confirming" @click="onRetryStoryboard" plain>重新生成分镜</el-button>
              <span class="hint">会重新调用 LLM 拆分并再次自校验；已有产物会被覆盖</span>
            </template>
          </div>
          <el-alert v-if="detail.status === 'CONFIRMED' && confirmResult" type="success" :closable="false"
            :title="'分镜已落盘：' + confirmResult.projectDir" class="mb8" />
        </el-collapse-item>
        </el-collapse>

        <!-- ④ 素材生成与验收 -->
        <el-collapse v-if="detail && ['CONFIRMED','ASSETS_RUNNING','ASSETS_DONE','COMFY_BOOTING','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED'].includes(detail.status)" v-model="stepOpen" class="step-collapse mb">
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
                    <el-tag v-if="a.source === 'user-upload'" size="small" type="success">已替换</el-tag>
                    <el-tag v-else-if="a.source === 'ai-regenerated'" size="small" type="warning">已重生成</el-tag>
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
              <el-button v-else type="warning" disabled>素材自校验未过（有缺图），请重试生成</el-button>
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
          <el-alert v-if="detail.status === 'PRODUCTION_DONE'" type="success" :closable="false"
            title="成片已完成！可在下方「产出资产明细」查看全部产出（单镜视频/成片/验收单）" class="mb8" />
          <el-alert v-if="detail.status === 'PRODUCTION_FAILED' && detail.errorMsg" type="error" :closable="false" :title="detail.errorMsg" class="mb8" />
        </el-collapse-item>
        </el-collapse>

        <!-- ══════════ 项目存档区（与在跑流程分开） ══════════ -->
        <el-divider content-position="left"><b>项目存档</b><span class="hint ml8">过程数据全透明，有明细可查</span></el-divider>

        <!-- 产出资产明细（过程数据透明） -->
        <el-card v-if="detail && detail.projectDir" shadow="never" class="mb">
          <template #header>
            <b>产出资产明细</b>
            <el-tag size="small" type="info" class="ml8">{{ artifacts.totalCount || 0 }} 项 / {{ fmtSize(artifacts.totalSize || 0) }}</el-tag>
            <span class="hint ml8">扫描项目目录全部产出（含 ComfyUI 单镜视频、验收单、分镜、角色卡等），过程数据全透明</span>
            <el-button size="small" text type="primary" style="float:right;" :loading="artifactsLoading" @click="rescanArtifacts">重扫盘</el-button>
          </template>
          <el-collapse v-model="artifactOpen">
            <el-collapse-item v-for="g in artifactGroups" :key="g.key" :name="g.key">
              <template #title>
                <b>{{ g.label }}</b>
                <el-tag size="small" class="ml8">{{ g.items.length }}</el-tag>
                <span v-if="g.items.length === 0" class="hint ml8">暂无</span>
              </template>
              <el-row :gutter="10">
                <el-col v-for="a in g.items" :key="a.path" :xs="24" :sm="12" :md="8" :lg="6" class="mb8">
                  <el-card shadow="hover" body-style="padding:6px" class="artifact-card" @click="onPreviewArtifact(a)">
                    <!-- 图片：缩略 -->
                    <el-image v-if="a.kind === 'image'" :src="rawUrl(a.path)" fit="cover"
                      style="width:100%;height:120px" :preview-src-list="[rawUrl(a.path)]" preview-teleported
                      @click.stop />
                    <!-- 视频：内嵌缩略 -->
                    <video v-else-if="a.kind === 'video'" :src="rawUrl(a.path)"
                      style="width:100%;height:120px;object-fit:cover" preload="metadata" controls @click.stop />
                    <!-- 音频：内嵌控件 -->
                    <div v-else-if="a.kind === 'audio'" class="audio-thumb">
                      <el-icon size="32"><Headset /></el-icon>
                      <audio :src="rawUrl(a.path)" controls style="width:100%" @click.stop />
                    </div>
                    <!-- JSON/MD/文本：图标 + 行数提示 -->
                    <div v-else class="text-thumb">
                      <el-icon size="32"><Document /></el-icon>
                      <span class="hint">{{ a.kind }}</span>
                    </div>
                    <div class="artifact-meta">
                      <span class="artifact-name" :title="a.name">{{ a.name }}</span>
                      <span class="artifact-size">{{ fmtSize(a.size) }}</span>
                    </div>
                    <div v-if="a.shot" class="artifact-meta">
                      <el-tag size="small" type="primary">{{ a.shot }}</el-tag>
                      <span class="hint ml8">{{ a.mtime }}</span>
                    </div>
                  </el-card>
                </el-col>
              </el-row>
            </el-collapse-item>
          </el-collapse>
        </el-card>

        <!-- 历史任务 -->
        <el-card shadow="never">
          <template #header>
            <b>历史任务</b>
            <span class="hint ml8">按创建时间倒序，最新在最前；带 ⟳ 的是正在跑的任务</span>
            <el-button size="small" text type="primary" style="float:right;" @click="loadHistory">刷新</el-button>
          </template>
          <el-table :data="history" size="small" @row-click="openHistory">
            <el-table-column prop="id" label="#" width="60" />
            <el-table-column prop="title" label="标题" min-width="140" />
            <el-table-column prop="status" label="状态" width="160">
              <template #default="{ row }">
                <el-tag size="small" :type="statusType(row.status)" :effect="isRunning(row.status) ? 'dark' : 'light'">
                  {{ isRunning(row.status) ? '⟳ ' : '' }}{{ statusTextOf(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="checkOverall" label="自校验" width="90" />
            <el-table-column prop="summary" label="摘要" min-width="200" show-overflow-tooltip />
            <el-table-column prop="createdAt" label="创建时间" width="170">
              <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="80" align="center">
              <template #default="{ row }">
                <el-button size="small" text type="danger" @click.stop="onDeleteHistory(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty>
              <span class="hint">暂无历史任务</span>
            </template>
          </el-table>
          <el-pagination v-if="historyTotal > 0" class="mt8" background
            layout="total, sizes, prev, pager, next, jumper" :total="historyTotal"
            :page-sizes="[10, 20, 50, 100]" :page-size="historyPage.size"
            v-model:current-page="historyPage.page" @current-change="loadHistory"
            @size-change="onHistorySizeChange" />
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

    <!-- 产出资产文件内容预览（JSON/MD/TXT） -->
    <el-dialog v-model="previewVisible" :title="previewArtifact?.name" width="820px" top="5vh" destroy-on-close>
      <div class="hint mb8">
        {{ previewArtifact?.rel }} · {{ fmtSize(previewArtifact?.size || 0) }} · {{ previewArtifact?.mtime }}
      </div>
      <div v-loading="previewLoading" class="preview-content">{{ previewContent }}</div>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Document, Headset } from '@element-plus/icons-vue'

const activeTab = ref('gen')

// ── 编剧 Tab 状态（原有逻辑）────────────────────────────────
const title = ref('')
const novelText = ref('')
const creating = ref(false)
const confirming = ref(false)
const task = ref(null)
const detail = ref(null)
const confirmResult = ref(null)
const history = ref([])
const historyTotal = ref(0)
const historyPage = ref({ page: 1, size: 20 })
const page = ref(1)
const pageSize = 8
let timer = null

// ── 状态中文文案 ────────────────────────────────────────────
// 后端存的是枚举名，列表里统一转中文；带 ⟳ 前缀的是「进行中」。
const STATUS_TEXT = {
  PENDING: '排队中',
  SCREENPLAY_RUNNING: 'AI 编剧中',
  SCREENPLAY_DONE: '编剧已就绪，待确认',
  STORYBOARD_RUNNING: 'AI 分镜拆分中',
  RUNNING: 'AI 编剧与分镜拆分中',
  CHECKING: '自校验中',
  DONE: '待确认',
  CONFIRMED: '已确认',
  ASSETS_RUNNING: '素材生成中',
  ASSETS_DONE: '素材待验收',
  COMFY_BOOTING: '成片模块启动中',
  PRODUCTION_RUNNING: '成片生产中',
  PRODUCTION_DONE: '成片已完成',
  FAILED: '失败',
  PRODUCTION_FAILED: '成片失败',
}
// 进行中：删除会打断后台线程，列表要标出来、删除要二次确认
const RUNNING_STATUS = new Set([
  'PENDING', 'SCREENPLAY_RUNNING', 'STORYBOARD_RUNNING', 'RUNNING',
  'CHECKING', 'ASSETS_RUNNING', 'COMFY_BOOTING', 'PRODUCTION_RUNNING',
])
const isRunning = (s) => RUNNING_STATUS.has(s)
const statusTextOf = (s) => STATUS_TEXT[s] || s || '—'
/** 后端给的是 Instant（UTC 带 T/Z），转本地时间；空值显示 — */
const fmtTime = (v) => {
  if (!v || v === 'null') return '—'
  const d = new Date(v)
  return isNaN(d.getTime()) ? String(v).slice(0, 19) : d.toLocaleString('zh-CN', { hour12: false })
}
const statusType = (s) =>
  isRunning(s) ? 'warning'
    : (s === 'FAILED' || s === 'PRODUCTION_FAILED') ? 'danger'
      : (s === 'CONFIRMED' || s === 'PRODUCTION_DONE') ? 'success'
        : 'info'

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
    // 新任务排在最前，回第 1 页并刷新，免得列表里看不到刚建的
    await loadHistory(1)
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
      if (!['PENDING', 'SCREENPLAY_RUNNING', 'STORYBOARD_RUNNING', 'CHECKING', 'ASSETS_RUNNING', 'COMFY_BOOTING'].includes(d.status)) {
        stopTimer()
      }
    } catch (e) {
      // 轮询期间后端重启/网络抖动不重抛，保持轮询
    }
  }, 4000)
}

function stopTimer() {
  if (timer) { clearInterval(timer); timer = null }
}

async function onConfirm() {
  confirming.value = true
  try {
    confirmResult.value = await novelDirectApi.confirm(task.value.id)
    ElMessage.success('分镜已确认落盘，可进入素材生成')
    await loadHistory()
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
  } finally {
    confirming.value = false
  }
}

const asseting = ref(false)
const producing = ref(false)
const refreshing = ref(false)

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

async function openHistory(row) {
  const d = await novelDirectApi.detail(row.id)
  detail.value = d
  task.value = d
  confirmResult.value = null
}

/** 取历史任务列表（可传页码；不传则用当前页）。 */
async function loadHistory(p) {
  if (typeof p === 'number') historyPage.value.page = p
  try {
    const r = await novelDirectApi.list(historyPage.value.page, historyPage.value.size)
    history.value = r.items || []
    historyTotal.value = r.total || 0
    // 页码越界（比如删光了最后一页）自动退回最后一页
    if (history.value.length === 0 && historyPage.value.page > 1) {
      historyPage.value.page = Math.max(1, Math.ceil(historyTotal.value / historyPage.value.size) || 1)
      const r2 = await novelDirectApi.list(historyPage.value.page, historyPage.value.size)
      history.value = r2.items || []
    }
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '历史任务加载失败')
  }
}

function onHistorySizeChange(size) {
  historyPage.value.size = size
  historyPage.value.page = 1
  loadHistory()
}

/** 删除一条历史任务。进行中的要二次确认并带 force=true；磁盘目录一律保留。 */
async function onDeleteHistory(row) {
  const running = isRunning(row.status)
  const name = row.title || ('#' + row.id)
  try {
    await ElMessageBox.confirm(
      running
        ? `《${name}》正在「${statusTextOf(row.status)}」，删除会打断后台执行。确定强制删除？`
        : `确定删除《${name}》？只删除这条记录，已落盘的素材/成片目录会保留。`,
      running ? '强制删除' : '删除确认',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消', confirmButtonClass: 'el-button--danger' },
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await novelDirectApi.remove(row.id, running)
    ElMessage.success('已删除任务 #' + row.id + (r?.projectDir ? `（磁盘目录保留：${r.projectDir}）` : ''))
    // 若删掉的正是当前打开的任务，顺手清空详情，避免残留一个已不存在的 id
    if (detail.value?.id === row.id) {
      detail.value = null
      task.value = null
      confirmResult.value = null
    }
    await loadHistory()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '删除失败')
  }
}

function shotRowClass({ row }) {
  const ev = row.events || []
  return ev.length === 0 ? 'shot-no-events' : ''
}

watch(() => detail.value?.assets, () => syncAssetPrompts(), { deep: true })

// ── 页签二状态：步骤推导 + 折叠联动 ────────────────────────
/** 根据 detail.status 推导当前在第几步（0=输入 1=编剧 2=分镜 3=素材 4=出片 5=资产）。 */
const currentStep = computed(() => {
  const s = detail.value?.status || task.value?.status
  if (!s || s === 'PENDING') return 0
  if (['SCREENPLAY_RUNNING', 'SCREENPLAY_DONE'].includes(s)) return 1
  if (['STORYBOARD_RUNNING', 'CHECKING', 'DONE'].includes(s)) return 2
  if (['CONFIRMED', 'ASSETS_RUNNING', 'ASSETS_DONE', 'FAILED'].includes(s)) return 3
  if (['COMFY_BOOTING', 'PRODUCTION_RUNNING', 'PRODUCTION_FAILED'].includes(s)) return 4
  if (s === 'PRODUCTION_DONE') return 5
  return 0
})
/** 折叠面板展开项：默认展开当前步骤（+1 因为 el-collapse-item 的 name 从 1 开始）。 */
const stepOpen = ref([])
watch(currentStep, (v) => { stepOpen.value = [v + 1] }, { immediate: true })

// ── 产出资产明细（过程数据透明）──────────────────────────
const artifacts = ref({ totalCount: 0, totalSize: 0, groups: {} })
const artifactsLoading = ref(false)
/** 默认展开有内容的组；空组默认收起 */
const artifactOpen = ref([])
const previewArtifact = ref(null)  // 当前正在预览的 JSON/MD/文本文件
const previewVisible = ref(false)
const previewContent = ref('')
const previewLoading = ref(false)

const GROUP_ORDER = ['storyboard', 'events', 'chars', 'scenes', 'shots', 'edl', 'config', 'delivery', 'accept', 'qc']
const GROUP_LABELS = {
  storyboard: '分镜（含多版本）', events: '事件图谱', chars: '角色定妆图', scenes: '场景图',
  shots: '单镜视频/音频/首帧', edl: 'EDL/剪辑单', config: '流程配置',
  delivery: '交付产物（成片/字幕/验收单）', accept: '口型验收临时', qc: '分镜语言门禁',
}

const artifactGroups = computed(() => {
  const g = artifacts.value.groups || {}
  return GROUP_ORDER.filter(k => g[k]).map(k => ({ key: k, label: GROUP_LABELS[k] || k, items: (g[k].items || []) }))
})

async function loadArtifacts() {
  const id = detail.value?.id || task.value?.id
  if (!id) return
  artifactsLoading.value = true
  try {
    // 先 GET 查表（快）；表空则后端自动扫盘落库一次
    let r = await novelDirectApi.artifacts(id)
    artifacts.value = r
    // 默认展开有内容的组
    const opens = []
    for (const k of GROUP_ORDER) {
      const grp = (r.groups || {})[k]
      if (grp && grp.items && grp.items.length > 0) opens.push(k)
    }
    artifactOpen.value = opens
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '产出资产加载失败')
  } finally {
    artifactsLoading.value = false
  }
}

/** "刷新"按钮：重扫盘 + upsert 落库（补新文件、更新 size/mtime）。 */
async function rescanArtifacts() {
  const id = detail.value?.id || task.value?.id
  if (!id) return
  artifactsLoading.value = true
  try {
    const r = await novelDirectApi.scanArtifacts(id)
    artifacts.value = r
    const opens = []
    for (const k of GROUP_ORDER) {
      const grp = (r.groups || {})[k]
      if (grp && grp.items && grp.items.length > 0) opens.push(k)
    }
    artifactOpen.value = opens
    ElMessage.success('已重扫盘并落库（' + (r.totalCount || 0) + ' 项）')
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '重扫失败')
  } finally {
    artifactsLoading.value = false
  }
}

/** 给后端 /file-raw 的 URL（带白名单 + 跨域 escape）。 */
function rawUrl(path) {
  return '/api/novel-direct/file-raw?path=' + encodeURIComponent(path)
}

/** 字节转可读大小。 */
function fmtSize(bytes) {
  if (!bytes) return '0 B'
  const u = ['B', 'KB', 'MB', 'GB']
  let i = 0, s = bytes
  while (s >= 1024 && i < u.length - 1) { s /= 1024; i++ }
  return s.toFixed(i === 0 ? 0 : 1) + ' ' + u[i]
}

/** 点击 JSON/MD/文本：弹窗显示内容。图片/视频/音频：默认行为（el-image preview / video controls）。 */
async function onPreviewArtifact(a) {
  if (['image', 'video', 'audio'].includes(a.kind)) return  // 已有原生预览，不弹窗
  if (a.size > 2_000_000) {
    ElMessage.warning('文件过大（' + fmtSize(a.size) + '），请在文件管理器中查看')
    return
  }
  previewArtifact.value = a
  previewVisible.value = true
  previewContent.value = ''
  previewLoading.value = true
  try {
    const r = await fetch(rawUrl(a.path))
    previewContent.value = await r.text()
  } catch (e) {
    previewContent.value = '读取失败：' + e.message
  } finally {
    previewLoading.value = false
  }
}

watch(() => detail.value?.id, () => {
  // 切换任务时清空产出明细，避免显示上一个项目的资产
  artifacts.value = { totalCount: 0, totalSize: 0, groups: {} }
  if (detail.value?.id && detail.value.projectDir) loadArtifacts()
})

/** 自校验未通过时：从 SCREENPLAY_DONE 重新跑分镜（保留已确认的编剧产物）。 */
async function onRetryStoryboard() {
  if (!task.value?.id) return
  confirming.value = true
  try {
    // 先重置状态回到 SCREENPLAY_DONE，再用 screenplayConfirm 触发重跑
    await novelDirectApi.screenplayConfirm(task.value.id)
    ElMessage.success('已重新提交分镜拆分，请等待自校验')
    poll(task.value.id)
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '重试失败')
  } finally {
    confirming.value = false
  }
}

onMounted(() => { loadHistory(); loadLibrary() })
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

/* 产出资产明细 */
.artifact-card { cursor: pointer; }
.artifact-card :deep(.el-card__body) { padding: 6px; }
.artifact-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; font-size: 12px; }
.artifact-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 70%; }
.artifact-size { color: var(--el-text-color-secondary); flex-shrink: 0; }
.audio-thumb, .text-thumb { height: 120px; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 6px; }
.preview-content { white-space: pre-wrap; word-break: break-word; line-height: 1.6; max-height: 65vh; overflow: auto; font-family: 'Consolas', 'Microsoft YaHei', monospace; font-size: 13px; }

/* 步骤条 + 阶段折叠 */
.step-bar { padding: 12px 0 0; }
.step-collapse { border: none; }
.step-collapse :deep(.el-collapse-item__header) { font-size: 15px; font-weight: 500; padding: 0 12px; }
.step-collapse :deep(.el-collapse-item__content) { padding: 12px; }
</style>
