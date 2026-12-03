<template>
  <div class="ai-insights-page">
    <header class="insights-header glass-card">
      <div class="insights-header-left">
        <button type="button" class="insights-back-btn" @click="goBack" aria-label="返回 AI 助手">
          <el-icon :size="16"><ArrowLeft /></el-icon>
        </button>
        <div class="insights-title-group">
          <h1>AI 探店指标与 Badcase 看板</h1>
          <p>聚合观测延迟、工具命中、推荐转化漏斗与点踩回流样本</p>
        </div>
      </div>
      <div class="insights-header-actions">
        <el-button size="small" round @click="loadAll" :loading="loading">
          <el-icon><RefreshRight /></el-icon>
          <span>刷新</span>
        </el-button>
        <el-button type="primary" size="small" round @click="exportJsonl" :loading="exporting">
          <el-icon><Download /></el-icon>
          <span>导出 JSONL</span>
        </el-button>
      </div>
    </header>

    <section class="insights-kpi-grid">
      <article class="kpi-card glass-card">
        <span class="kpi-label">总问答轮次</span>
        <strong class="kpi-value">{{ summary.totalQueries }}</strong>
        <span class="kpi-sub">成功 {{ summary.successQueries }} · 异常 {{ summary.errorQueries }}</span>
      </article>
      <article class="kpi-card glass-card">
        <span class="kpi-label">实时工具命中率</span>
        <strong class="kpi-value">{{ summary.toolHitRate }}%</strong>
        <span class="kpi-sub">命中 {{ summary.toolHitCount }} 次 · RAG {{ summary.ragHitRate }}%</span>
      </article>
      <article class="kpi-card glass-card">
        <span class="kpi-label">推荐卡片点击率 CTR</span>
        <strong class="kpi-value is-brand">{{ summary.cardCtr }}%</strong>
        <span class="kpi-sub">曝光 {{ summary.cardExposedCount }} 轮 · 点击 {{ summary.totalCardClicks }} 次</span>
      </article>
      <article class="kpi-card glass-card">
        <span class="kpi-label">用户好评率</span>
        <strong class="kpi-value is-success">{{ summary.positiveRate }}%</strong>
        <span class="kpi-sub">👍 {{ summary.thumbsUpCount }} · 👎 {{ summary.thumbsDownCount }}</span>
      </article>
      <article class="kpi-card glass-card">
        <span class="kpi-label">首字延迟 TTFT P95</span>
        <strong class="kpi-value">{{ formatSec(summary.ttftP95Ms) }}</strong>
        <span class="kpi-sub">P50 {{ formatSec(summary.ttftP50Ms) }}</span>
      </article>
      <article class="kpi-card glass-card">
        <span class="kpi-label">端到端耗时 P95</span>
        <strong class="kpi-value">{{ formatSec(summary.totalP95Ms) }}</strong>
        <span class="kpi-sub">P50 {{ formatSec(summary.totalP50Ms) }}</span>
      </article>
    </section>

    <section class="insights-panel glass-card">
      <div class="panel-head">
        <h2>推荐 → 转化漏斗</h2>
        <span class="panel-note">基于服务端防幻觉商铺卡片曝光与进店点击埋点</span>
      </div>
      <div class="funnel-list">
        <div class="funnel-row">
          <div class="funnel-meta">
            <span>1. AI 探店提问</span>
            <strong>{{ summary.totalQueries }} 轮 (100%)</strong>
          </div>
          <div class="funnel-track">
            <div class="funnel-bar" style="width: 100%"></div>
          </div>
        </div>
        <div class="funnel-row">
          <div class="funnel-meta">
            <span>2. 确定性商铺卡片曝光</span>
            <strong>{{ summary.cardExposedCount }} 轮 ({{ summary.cardExposureRate }}%)</strong>
          </div>
          <div class="funnel-track">
            <div class="funnel-bar is-mid" :style="{ width: clampPct(summary.cardExposureRate) }"></div>
          </div>
        </div>
        <div class="funnel-row">
          <div class="funnel-meta">
            <span>3. 卡片点击进店转化</span>
            <strong>{{ summary.cardClickedTurns }} 轮 (CTR {{ summary.cardCtr }}%)</strong>
          </div>
          <div class="funnel-track">
            <div class="funnel-bar is-convert" :style="{ width: clampPct(summary.cardCtr) }"></div>
          </div>
        </div>
      </div>
    </section>

    <section class="insights-two-col">
      <div class="insights-panel glass-card">
        <div class="panel-head">
          <h2>工具调用分布</h2>
        </div>
        <EmptyState v-if="!summary.toolBreakdown?.length" text="暂无工具调用记录" />
        <div v-else class="bar-list">
          <div v-for="item in summary.toolBreakdown" :key="item.tool" class="bar-row">
            <span class="bar-name">{{ formatToolName(item.tool) }}</span>
            <div class="bar-track">
              <div
                class="bar-fill"
                :style="{ width: barWidth(item.count, maxToolCount) }"
              ></div>
            </div>
            <span class="bar-count">{{ item.count }}</span>
          </div>
        </div>
      </div>

      <div class="insights-panel glass-card">
        <div class="panel-head">
          <h2>Badcase 归因分布</h2>
        </div>
        <EmptyState v-if="!summary.reasonBreakdown?.length" text="暂无点踩归因记录" />
        <div v-else class="bar-list">
          <div v-for="item in summary.reasonBreakdown" :key="item.reason" class="bar-row">
            <span class="bar-name">{{ item.reason }}</span>
            <div class="bar-track">
              <div
                class="bar-fill is-danger"
                :style="{ width: clampPct(item.ratio) }"
              ></div>
            </div>
            <span class="bar-count">{{ item.count }} ({{ item.ratio }}%)</span>
          </div>
        </div>
      </div>
    </section>

    <section class="insights-panel glass-card">
      <div class="panel-head">
        <div>
          <h2>脱敏 Badcase 回流池</h2>
          <span class="panel-note">自动脱敏手机号与身份标识，支持一键导出 JSONL 纳入回归评测集</span>
        </div>
        <div class="scope-switch">
          <button
            type="button"
            class="scope-chip"
            :class="{ 'is-active': scope === 'demo' }"
            @click="switchScope('demo')"
          >
            脱敏聚合
          </button>
          <button
            type="button"
            class="scope-chip"
            :class="{ 'is-active': scope === 'mine' }"
            @click="switchScope('mine')"
          >
            仅看本人
          </button>
        </div>
      </div>

      <div class="reason-filter-row">
        <button
          type="button"
          class="filter-chip"
          :class="{ 'is-active': selectedReason === '' }"
          @click="filterByReason('')"
        >
          全部
        </button>
        <button
          v-for="r in reasonOptions"
          :key="r"
          type="button"
          class="filter-chip"
          :class="{ 'is-active': selectedReason === r }"
          @click="filterByReason(r)"
        >
          {{ r }}
        </button>
      </div>

      <EmptyState v-if="!badcases.length" text="当前筛选下暂无点踩 Badcase，去对话页点踩一条即可体验回流" />
      <div v-else class="badcase-list">
        <article v-for="bc in badcases" :key="bc.messageId" class="badcase-item">
          <div class="badcase-top">
            <span class="badcase-reason-tag">{{ bc.feedbackReason }}</span>
            <span class="badcase-time">{{ formatTime(bc.createTime) }}</span>
          </div>
          <div class="badcase-q"><strong>问：</strong>{{ bc.question }}</div>
          <div class="badcase-a"><strong>答：</strong>{{ bc.answer }}</div>
          <div v-if="bc.feedbackComment" class="badcase-note">
            <strong>用户补充：</strong>{{ bc.feedbackComment }}
          </div>
          <div class="badcase-meta">
            <span v-if="bc.toolsCalled?.length">工具：{{ bc.toolsCalled.join(', ') }}</span>
            <span v-if="bc.ragSources?.length">知识库：{{ bc.ragSources.join(' / ') }}</span>
            <span v-if="bc.totalMs">耗时：{{ formatSec(bc.totalMs) }}</span>
          </div>
        </article>
      </div>
    </section>
  </div>
</template>

<script setup>
// AI 探店指标与 Badcase 看板页：展示平台聚合可观测指标、推荐转化漏斗、归因分布与 JSONL 一键回流导出
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { aiApi } from '@/api/ai'
import EmptyState from '@/components/EmptyState.vue'

const router = useRouter()
const loading = ref(false)
const exporting = ref(false)
const scope = ref('demo')
const selectedReason = ref('')
const reasonOptions = ['信息不准', '推荐不符', '没查到券', '响应太慢', '其他']

const summary = ref({
  totalQueries: 0,
  successQueries: 0,
  errorQueries: 0,
  toolHitCount: 0,
  toolHitRate: 0,
  ragHitCount: 0,
  ragHitRate: 0,
  cardExposedCount: 0,
  cardExposureRate: 0,
  cardClickedTurns: 0,
  totalCardClicks: 0,
  cardCtr: 0,
  thumbsUpCount: 0,
  thumbsDownCount: 0,
  ratedCount: 0,
  positiveRate: 0,
  ttftP50Ms: 0,
  ttftP95Ms: 0,
  totalP50Ms: 0,
  totalP95Ms: 0,
  reasonBreakdown: [],
  toolBreakdown: [],
})

const badcases = ref([])

const maxToolCount = computed(() => {
  const list = summary.value.toolBreakdown || []
  return list.reduce((acc, item) => Math.max(acc, item.count || 0), 1)
})

onMounted(() => {
  if (!sessionStorage.getItem('token')) {
    sessionStorage.setItem('login_from', '/ai/insights')
    ElMessage.warning('请先登录后查看 AI 指标看板')
    router.push('/login')
    return
  }
  loadAll()
})

async function loadAll() {
  loading.value = true
  try {
    const [sumRes, bcRes] = await Promise.all([
      aiApi.insightsSummary(),
      aiApi.listBadcases({ scope: scope.value, reason: selectedReason.value }),
    ])
    if (sumRes && sumRes.data) {
      summary.value = { ...summary.value, ...sumRes.data }
    }
    badcases.value = Array.isArray(bcRes?.data) ? bcRes.data : []
  } catch (err) {
    ElMessage.error(typeof err === 'string' ? err : '加载 AI 看板数据失败')
  } finally {
    loading.value = false
  }
}

function switchScope(next) {
  if (scope.value === next) return
  scope.value = next
  loadAll()
}

function filterByReason(reason) {
  selectedReason.value = reason
  loadAll()
}

async function exportJsonl() {
  exporting.value = true
  try {
    const token = sessionStorage.getItem('token')
    const resp = await fetch(aiApi.exportBadcasesUrl(scope.value), {
      method: 'GET',
      headers: token ? { authorization: token } : {},
    })
    if (!resp.ok) {
      throw new Error('导出失败（HTTP ' + resp.status + '）')
    }
    const text = await resp.text()
    if (!text.trim()) {
      ElMessage.info('当前范围内暂无可导出的点踩 Badcase')
      return
    }
    const blob = new Blob([text], { type: 'application/x-ndjson;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `ai-badcases-${scope.value}.jsonl`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
    ElMessage.success('已导出 JSONL，可直接追加至 rag-eval 回归集')
  } catch (err) {
    ElMessage.error(err.message || '导出失败')
  } finally {
    exporting.value = false
  }
}

function goBack() {
  router.push('/ai')
}

function formatSec(ms) {
  if (!ms || ms <= 0) return '-'
  return (ms / 1000).toFixed(2) + 's'
}

function formatToolName(tool) {
  const map = {
    searchShops: '多条件筛店',
    queryShops: '商铺检索',
    queryVouchers: '实时查券',
    queryShopReviews: '口碑笔记',
  }
  return map[tool] || tool
}

function formatTime(raw) {
  if (!raw) return ''
  return String(raw).replace('T', ' ').slice(0, 16)
}

function clampPct(v) {
  const n = Math.max(0, Math.min(100, Number(v || 0)))
  return n + '%'
}

function barWidth(count, max) {
  const pct = max > 0 ? Math.round((count / max) * 100) : 0
  return Math.max(6, pct) + '%'
}
</script>
