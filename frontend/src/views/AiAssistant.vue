<template>
  <div class="ai-page-root">
    <div class="ai-page-inner">
      <div class="ai-page-card">
        <header class="ai-chat-header">
          <div class="ai-chat-header-left">
            <div class="ai-brand">
              <el-icon :size="20"><Service /></el-icon>
            </div>
            <div class="ai-header-title">
              <span>探味 AI 助手</span>
              <span>多维选店 · 口碑总结 · 实时查券</span>
            </div>
          </div>
          <div class="ai-chat-header-actions">
            <button
              v-if="isLoggedIn"
              class="ai-icon-button"
              @click="goToInsights"
              title="AI 指标与 Badcase 看板"
              aria-label="打开 AI 指标看板"
            >
              <el-icon :size="16"><DataAnalysis /></el-icon>
            </button>
            <button
              class="ai-icon-button"
              @click="startNewConversation"
              :disabled="isLoading"
              title="开启新对话"
              aria-label="开启新对话"
            >
              <el-icon :size="16"><Plus /></el-icon>
            </button>
            <button
              class="ai-close-button"
              @click="handleClose"
              title="返回上一页"
              aria-label="关闭并返回"
            >
              <el-icon :size="18"><Close /></el-icon>
            </button>
          </div>
        </header>

        <main class="ai-chat-body" ref="chatContainer" @scroll="handleChatScroll">
          <div v-if="!isLoggedIn" class="ai-auth-banner">
            <div class="ai-auth-banner-text">
              <strong>登录后使用探味 AI 助手</strong>
              <span>对话按账号隔离保存，支持多轮筛选、口碑总结、防幻觉商铺卡片与实时查券</span>
            </div>
            <el-button type="primary" size="small" round @click="goToLogin">去登录</el-button>
          </div>

          <div
            v-for="(message, index) in messages"
            :key="message.localId || index"
            class="ai-message-row"
            :class="{ 'ai-right': message.role === 'user' }"
          >
            <div class="ai-avatar">
              <el-icon :size="18">
                <User v-if="message.role === 'user'" /><Service v-else />
              </el-icon>
            </div>

            <div class="ai-message-stack">
              <div class="ai-message-bubble">
                <div v-if="message.role === 'assistant' && message.isLoading && !message.content" class="ai-status-loading">
                  <div class="ai-typing-dots">
                    <span></span><span></span><span></span>
                  </div>
                  <span v-if="message.statusLabel" class="ai-status-text">{{ message.statusLabel }}</span>
                </div>

                <div v-else-if="message.role === 'assistant'" class="ai-md-body">
                  <div v-if="message.isStreaming && message.statusLabel" class="ai-stream-status-pill">
                    <el-icon :size="12" class="is-loading"><Loading /></el-icon>
                    <span>{{ message.statusLabel }}</span>
                  </div>
                  <div v-html="renderSimpleMarkdown(message.content)"></div>
                  <span v-if="message.isStreaming" class="ai-stream-cursor" aria-hidden="true"></span>

                  <!-- 服务端来源引用与可观测性标签 -->
                  <div
                    v-if="!message.isStreaming && (message.toolsCalled?.length || message.ragSources?.length || message.totalMs)"
                    class="ai-grounding-bar"
                  >
                    <span
                      v-for="tool in message.toolsCalled || []"
                      :key="'t-' + tool"
                      class="ai-source-pill ai-source-tool"
                    >
                      实时工具 · {{ formatToolName(tool) }}
                    </span>
                    <span
                      v-for="src in (message.ragSources || []).slice(0, 2)"
                      :key="'r-' + src"
                      class="ai-source-pill ai-source-rag"
                    >
                      知识库 · {{ src }}
                    </span>
                    <span v-if="message.totalMs" class="ai-latency-tag">
                      首字 {{ formatSeconds(message.ttftMs) }} · 共 {{ formatSeconds(message.totalMs) }}
                    </span>
                  </div>

                  <!-- 操作栏：复制 + 点赞 / 点踩反馈 -->
                  <div
                    v-if="!message.isStreaming && message.content && index > 0"
                    class="ai-msg-actions"
                  >
                    <button
                      type="button"
                      class="ai-copy-btn"
                      @click="copyReply(message.content)"
                    >
                      复制
                    </button>
                    <template v-if="message.messageId">
                      <button
                        type="button"
                        class="ai-fb-btn"
                        :class="{ 'is-active-up': message.feedback === 1 }"
                        @click="handleThumbsUp(message)"
                        title="回答有帮助"
                      >
                        👍 有帮助
                      </button>
                      <button
                        type="button"
                        class="ai-fb-btn"
                        :class="{ 'is-active-down': message.feedback === -1 }"
                        @click="toggleThumbsDownPanel(message)"
                        title="反馈问题（进入 Badcase 迭代池）"
                      >
                        👎 待改进
                      </button>
                    </template>
                  </div>

                  <!-- 点踩归因选择面板 -->
                  <div v-if="message.showFeedbackPanel" class="ai-feedback-panel">
                    <div class="ai-feedback-title">哪里可以做得更好？反馈将用于评测迭代</div>
                    <div class="ai-feedback-reasons">
                      <button
                        v-for="reason in feedbackReasons"
                        :key="reason"
                        type="button"
                        class="ai-reason-chip"
                        :class="{ 'is-selected': message.selectedReason === reason }"
                        @click="message.selectedReason = reason"
                      >
                        {{ reason }}
                      </button>
                    </div>
                    <div class="ai-feedback-submit-row">
                      <input
                        v-model="message.feedbackComment"
                        type="text"
                        class="ai-feedback-input"
                        maxlength="200"
                        placeholder="可选补充说明（如具体哪家店价格不对）"
                      />
                      <button
                        type="button"
                        class="ai-feedback-submit"
                        :disabled="message.submittingFeedback"
                        @click="submitThumbsDown(message)"
                      >
                        {{ message.submittingFeedback ? '提交中...' : '提交反馈' }}
                      </button>
                    </div>
                  </div>
                </div>

                <div v-else>{{ message.content }}</div>
              </div>

              <!-- 服务端确定性防幻觉商铺 & 优惠券卡片 -->
              <div
                v-if="message.role === 'assistant' && !message.isStreaming && message.cards && (message.cards.shops?.length || message.cards.vouchers?.length)"
                class="ai-cards-section"
              >
                <div class="ai-cards-caption">
                  <span>实时核验商铺直达（点击进店抢券）</span>
                </div>
                <div v-if="message.cards.shops?.length" class="ai-shop-card-list">
                  <button
                    v-for="shop in message.cards.shops"
                    :key="shop.id"
                    type="button"
                    class="ai-shop-card"
                    @click="openShopCard(message, shop)"
                  >
                    <img
                      v-if="shop.coverImage"
                      :src="shop.coverImage"
                      :alt="shop.name"
                      class="ai-shop-thumb"
                      loading="lazy"
                    />
                    <div v-else class="ai-shop-thumb ai-shop-thumb-fallback">店</div>
                    <div class="ai-shop-meta">
                      <div class="ai-shop-name-row">
                        <span class="ai-shop-name">{{ shop.name }}</span>
                        <span class="ai-shop-score">{{ Number(shop.score || 0).toFixed(1) }}分</span>
                      </div>
                      <div class="ai-shop-sub">
                        <span v-if="shop.typeName">{{ shop.typeName }}</span>
                        <span v-if="shop.area">· {{ shop.area }}</span>
                        <span v-if="shop.avgPrice">· 人均 ¥{{ shop.avgPrice }}</span>
                      </div>
                      <div class="ai-shop-foot">
                        <span class="ai-shop-hours">{{ shop.openHours || shop.address }}</span>
                        <span class="ai-shop-cta">进店 →</span>
                      </div>
                    </div>
                  </button>
                </div>

                <div v-if="message.cards.vouchers?.length" class="ai-voucher-strip">
                  <button
                    v-for="voucher in message.cards.vouchers"
                    :key="voucher.id"
                    type="button"
                    class="ai-voucher-pill"
                    @click="openVoucherCard(message, voucher)"
                  >
                    <span class="ai-voucher-tag">{{ voucher.type === 1 ? '秒杀券' : '代金券' }}</span>
                    <span class="ai-voucher-title">{{ voucher.title }}</span>
                    <span class="ai-voucher-price">¥{{ voucher.payValue }} 抵 ¥{{ voucher.actualValue }}</span>
                  </button>
                </div>
              </div>
            </div>
          </div>

          <div v-if="isLoggedIn && messages.length <= 1 && !isLoading" class="ai-quick-prompts">
            <button
              v-for="prompt in quickPrompts"
              :key="prompt"
              type="button"
              class="ai-quick-chip"
              @click="useQuickPrompt(prompt)"
            >
              {{ prompt }}
            </button>
          </div>
        </main>

        <footer class="ai-chat-footer">
          <textarea
            ref="textarea"
            v-model="userInput"
            class="ai-input"
            rows="1"
            :disabled="!isLoggedIn"
            :placeholder="isLoggedIn ? '试试问我：杭州人均100以内的高分美食，或者总结103茶餐厅的口碑？' : '请先登录后再提问...'"
            @keydown.enter.exact.prevent="sendMessage"
            @input="adjustTextareaHeight"
          ></textarea>
          <button
            class="ai-send-button"
            @click="isLoading ? stopResponse() : sendMessage()"
            :disabled="!isLoggedIn || (!isLoading && !userInput.trim())"
            :title="isLoading ? '停止回答' : '发送'"
            aria-label="发送消息"
          >
            <el-icon :size="20">
              <SwitchButton v-if="isLoading" /><Promotion v-else />
            </el-icon>
          </button>
        </footer>
      </div>
    </div>
  </div>
</template>

<script setup>
// 探味 AI 探店助手：标准 SSE 事件流（status / delta / cards / done / error）、
// 服务端防幻觉商铺/优惠券直达卡片、点击转化埋点、点赞/点踩归因反馈与指标看板入口
import { ref, computed, nextTick, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { aiApi } from '@/api/ai'
import { renderSimpleMarkdown } from '@/utils/markdown'

const router = useRouter()
const userStore = useUserStore()

const isLoggedIn = computed(() => userStore.isLoggedIn || !!sessionStorage.getItem('token'))
const quickPrompts = [
  '杭州人均100以内有哪些高分美食？帮我挑2家',
  '总结一下103茶餐厅的探店口碑和在售优惠券',
  '秒杀券下单提示已受理但订单页还没看到怎么办？',
]
const feedbackReasons = ['信息不准', '推荐不符', '没查到券', '响应太慢', '其他']

const messages = ref([])
const userInput = ref('')
const isLoading = ref(false)
const sessionId = ref(createSessionId())
const controller = ref(null)
const chatContainer = ref(null)
const textarea = ref(null)
const autoScrollEnabled = ref(true)
let scrollRafId = null
let localSeq = 1

function nextLocalId() {
  return 'm-' + Date.now() + '-' + localSeq++
}

function createSessionId() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const chars = 'abcdefghijklmnopqrstuvwxyz0123456789'
  let out = ''
  for (let i = 0; i < 32; i++) {
    out += chars[Math.floor(Math.random() * chars.length)]
  }
  return out
}

const AI_STATE_STORAGE_KEY = 'ai_chat_state'

onMounted(() => {
  if (isLoggedIn.value && restoreConversationState()) {
    scheduleScrollToBottom(true)
    nextTick(focusTextarea)
    return
  }
  startNewConversation()
  if (isLoggedIn.value) {
    nextTick(focusTextarea)
  }
})

function saveConversationState() {
  if (!isLoggedIn.value) return
  try {
    const snapshot = {
      sessionId: sessionId.value,
      messages: messages.value
        .filter((m) => !m.isLoading && m.content)
        .slice(-20)
        .map((m) => ({
          localId: m.localId || nextLocalId(),
          role: m.role,
          content: m.content,
          messageId: m.messageId || null,
          cards: m.cards || null,
          toolsCalled: m.toolsCalled || [],
          ragSources: m.ragSources || [],
          ttftMs: m.ttftMs || null,
          totalMs: m.totalMs || null,
          feedback: m.feedback || 0,
          selectedReason: m.selectedReason || '',
          feedbackComment: m.feedbackComment || '',
          showFeedbackPanel: false,
          isLoading: false,
          isStreaming: false,
        })),
    }
    sessionStorage.setItem(AI_STATE_STORAGE_KEY, JSON.stringify(snapshot))
  } catch (e) {
    // 忽略存储空间限制错误
  }
}

function restoreConversationState() {
  try {
    const raw = sessionStorage.getItem(AI_STATE_STORAGE_KEY)
    if (!raw) return false
    const parsed = JSON.parse(raw)
    if (parsed && parsed.sessionId && Array.isArray(parsed.messages) && parsed.messages.length > 0) {
      sessionId.value = parsed.sessionId
      messages.value = parsed.messages
      return true
    }
  } catch (e) {
    // 损坏数据忽略
  }
  return false
}

function clearConversationState() {
  sessionStorage.removeItem(AI_STATE_STORAGE_KEY)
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

function formatSeconds(ms) {
  if (!ms || ms <= 0) return '-'
  return (ms / 1000).toFixed(1) + 's'
}

function goToInsights() {
  router.push('/ai/insights')
}

function openShopCard(message, shop) {
  if (message.messageId && shop.id) {
    aiApi.recordCardClick({ messageId: message.messageId, shopId: shop.id }).catch(() => {})
  }
  router.push(`/shop/${shop.id}`)
}

function openVoucherCard(message, voucher) {
  if (message.messageId && voucher.shopId) {
    aiApi
      .recordCardClick({
        messageId: message.messageId,
        shopId: voucher.shopId,
        voucherId: voucher.id,
      })
      .catch(() => {})
  }
  router.push(`/shop/${voucher.shopId}`)
}

async function handleThumbsUp(message) {
  if (!message.messageId) return
  const nextVal = message.feedback === 1 ? 0 : 1
  try {
    await aiApi.submitFeedback({ messageId: message.messageId, feedback: nextVal })
    message.feedback = nextVal
    message.showFeedbackPanel = false
    saveConversationState()
    if (nextVal === 1) {
      ElMessage.success('感谢点赞反馈！')
    }
  } catch (err) {
    ElMessage.error(typeof err === 'string' ? err : '提交反馈失败')
  }
}

function toggleThumbsDownPanel(message) {
  if (!message.messageId) return
  message.showFeedbackPanel = !message.showFeedbackPanel
  if (message.showFeedbackPanel && !message.selectedReason) {
    message.selectedReason = feedbackReasons[0]
  }
}

async function submitThumbsDown(message) {
  if (!message.messageId || message.submittingFeedback) return
  message.submittingFeedback = true
  try {
    await aiApi.submitFeedback({
      messageId: message.messageId,
      feedback: -1,
      reason: message.selectedReason || '其他',
      comment: (message.feedbackComment || '').trim(),
    })
    message.feedback = -1
    message.showFeedbackPanel = false
    saveConversationState()
    ElMessage.success('已记录该条 Badcase，可在评测看板导出回流')
  } catch (err) {
    ElMessage.error(typeof err === 'string' ? err : '提交反馈失败')
  } finally {
    message.submittingFeedback = false
  }
}

function copyReply(text) {
  const notify = () => ElMessage.success('已复制回答内容')
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(notify).catch(() => fallbackCopy(text, notify))
  } else {
    fallbackCopy(text, notify)
  }
}

function fallbackCopy(text, notify) {
  const ta = document.createElement('textarea')
  ta.value = text
  ta.style.position = 'fixed'
  ta.style.opacity = '0'
  document.body.appendChild(ta)
  ta.select()
  try {
    if (document.execCommand('copy')) notify()
  } catch (e) {
    // 忽略复制失败
  }
  document.body.removeChild(ta)
}

onBeforeUnmount(() => {
  if (scrollRafId !== null) {
    cancelAnimationFrame(scrollRafId)
    scrollRafId = null
  }
  stopResponse()
})

function goToLogin() {
  sessionStorage.setItem('login_from', location.pathname + location.search)
  router.push('/login')
}

function handleChatScroll() {
  const container = chatContainer.value
  if (!container) return
  const distanceFromBottom = container.scrollHeight - container.scrollTop - container.clientHeight
  autoScrollEnabled.value = distanceFromBottom < 48
}

function handleClose() {
  if (isLoading.value) {
    stopResponse()
  }
  router.back()
  setTimeout(() => {
    if (window.location.pathname.endsWith('/ai')) {
      router.replace('/')
    }
  }, 300)
}

function startNewConversation() {
  stopResponse()
  clearConversationState()
  messages.value = []
  sessionId.value = createSessionId()
  autoScrollEnabled.value = true
  messages.value.push({
    localId: nextLocalId(),
    role: 'assistant',
    content:
      '你好！我是「探味 AI」本地生活助手，可以按城市/预算为你筛选高分好店、总结真实探店口碑、查询实时优惠券，并直接生成可点击的商铺卡片。请问今天想去哪儿逛吃？',
    isLoading: false,
    isStreaming: false,
  })
  scheduleScrollToBottom(true)
  if (isLoggedIn.value) {
    nextTick(focusTextarea)
  }
}

function useQuickPrompt(prompt) {
  if (!isLoggedIn.value) {
    goToLogin()
    return
  }
  userInput.value = prompt
  sendMessage()
}

function adjustTextareaHeight() {
  const el = textarea.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 200) + 'px'
}

function scheduleScrollToBottom(force = false) {
  if (!force && !autoScrollEnabled.value) return
  if (scrollRafId !== null) return
  scrollRafId = requestAnimationFrame(() => {
    scrollRafId = null
    const container = chatContainer.value
    if (container) {
      container.scrollTop = container.scrollHeight
    }
  })
}

function focusTextarea() {
  nextTick(() => {
    const el = textarea.value
    if (el) {
      el.focus()
      adjustTextareaHeight()
    }
  })
}

function sendMessage() {
  if (!isLoggedIn.value) {
    ElMessage.warning('请先登录后再使用探味 AI 助手')
    goToLogin()
    return
  }
  if (!userInput.value.trim() || isLoading.value) return
  _sendMessage()
}

/**
 * 解析标准 SSE 事件帧（event + data 行）并更新目标消息对象
 */
function applySseBlock(rawBlock, target) {
  const lines = rawBlock.split(/\r?\n/)
  let eventName = 'message'
  const dataLines = []
  for (const line of lines) {
    if (line.startsWith('event:')) {
      eventName = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).trimStart())
    }
  }
  if (dataLines.length === 0) return
  const rawData = dataLines.join('\n')
  let payload = null
  try {
    payload = JSON.parse(rawData)
  } catch (e) {
    payload = { text: rawData }
  }

  if (eventName === 'status') {
    target.statusLabel = payload.label || '正在处理...'
  } else if (eventName === 'delta') {
    if (payload.text) {
      target.isLoading = false
      target.isStreaming = true
      target.content += payload.text
    }
  } else if (eventName === 'cards') {
    target.cards = {
      shops: Array.isArray(payload.shops) ? payload.shops : [],
      vouchers: Array.isArray(payload.vouchers) ? payload.vouchers : [],
    }
  } else if (eventName === 'done') {
    target.isLoading = false
    target.isStreaming = false
    target.statusLabel = ''
    target.messageId = payload.messageId || null
    target.toolsCalled = Array.isArray(payload.toolsCalled) ? payload.toolsCalled : []
    target.ragSources = Array.isArray(payload.ragSources) ? payload.ragSources : []
    target.ttftMs = payload.ttftMs || null
    target.totalMs = payload.totalMs || null
  } else if (eventName === 'error') {
    target.isLoading = false
    target.isStreaming = false
    target.statusLabel = ''
    target.messageId = payload.messageId || null
    const errText = payload.message || '暂时无法回答，请稍后重试'
    target.content = target.content ? target.content + '\n\n' + errText : errText
  }
}

async function _sendMessage() {
  if (controller.value) {
    controller.value.abort()
  }
  controller.value = typeof AbortController !== 'undefined' ? new AbortController() : null
  autoScrollEnabled.value = true

  const question = userInput.value.trim()
  messages.value.push({
    localId: nextLocalId(),
    role: 'user',
    content: question,
    isLoading: false,
    isStreaming: false,
  })

  const assistantMessage = {
    localId: nextLocalId(),
    role: 'assistant',
    content: '',
    statusLabel: '正在连接探味 AI...',
    messageId: null,
    cards: null,
    toolsCalled: [],
    ragSources: [],
    ttftMs: null,
    totalMs: null,
    feedback: 0,
    selectedReason: '',
    feedbackComment: '',
    showFeedbackPanel: false,
    submittingFeedback: false,
    isLoading: true,
    isStreaming: false,
  }
  messages.value.push(assistantMessage)

  userInput.value = ''
  adjustTextareaHeight()
  scheduleScrollToBottom(true)
  isLoading.value = true

  try {
    const options = {
      method: 'GET',
      headers: { Accept: 'text/event-stream' },
    }
    const token = sessionStorage.getItem('token')
    if (token) {
      options.headers['authorization'] = token
    }
    if (controller.value && controller.value.signal) {
      options.signal = controller.value.signal
    }

    const response = await fetch(
      '/api/ai/chat/stream?message=' +
        encodeURIComponent(question) +
        '&conversationId=' +
        encodeURIComponent(sessionId.value),
      options
    )

    if (response.status === 401) {
      userStore.logout()
      clearConversationState()
      messages.value.pop()
      ElMessage.warning('登录状态已失效，请重新登录')
      goToLogin()
      return
    }

    if (!response.ok) {
      throw new Error('HTTP error! status: ' + response.status)
    }

    const target = messages.value[messages.value.length - 1]
    const contentType = response.headers.get('content-type') || ''
    const reader = response.body && response.body.getReader ? response.body.getReader() : null

    if (contentType.includes('application/json') || !reader) {
      const text = await response.text()
      try {
        const jsonResp = JSON.parse(text)
        if (jsonResp.success === false && jsonResp.errorMsg) {
          target.content = '抱歉，AI 服务暂时不可用：' + jsonResp.errorMsg
        } else {
          target.content = text
        }
      } catch (e) {
        target.content = text
      }
      target.isLoading = false
      target.isStreaming = false
      target.statusLabel = ''
    } else {
      const decoder = new TextDecoder('utf-8')
      let sseBuffer = ''

      while (true) {
        const { done, value } = await reader.read()
        if (done) {
          if (sseBuffer.trim()) {
            applySseBlock(sseBuffer, target)
          }
          target.isLoading = false
          target.isStreaming = false
          target.statusLabel = ''
          break
        }
        sseBuffer += decoder.decode(value, { stream: true })
        // 兼容异常时后端直接返回 JSON Result 错误体
        if (!target.content && sseBuffer.trimStart().startsWith('{"success":false')) {
          try {
            const jsonErr = JSON.parse(sseBuffer)
            if (jsonErr.errorMsg) {
              target.content = '抱歉，AI 服务暂时不可用：' + jsonErr.errorMsg
              target.isLoading = false
              target.isStreaming = false
              target.statusLabel = ''
              break
            }
          } catch (e) {
            // 等待后续字节
          }
        }
        const blocks = sseBuffer.split(/\r?\n\r?\n/)
        sseBuffer = blocks.pop() || ''
        for (const block of blocks) {
          if (block.trim()) {
            applySseBlock(block, target)
          }
        }
        scheduleScrollToBottom()
      }
    }
  } catch (error) {
    if (error.name !== 'AbortError') {
      console.error('请求出错:', error)
      const lastMessage = messages.value[messages.value.length - 1]
      if (lastMessage) {
        lastMessage.content = '抱歉，请求过程中出现错误: ' + error.message
        lastMessage.isLoading = false
        lastMessage.isStreaming = false
        lastMessage.statusLabel = ''
      }
    }
  } finally {
    isLoading.value = false
    if (messages.value.length) {
      const finalMessage = messages.value[messages.value.length - 1]
      finalMessage.isLoading = false
      finalMessage.isStreaming = false
      finalMessage.statusLabel = ''
    }
    controller.value = null
    saveConversationState()
    scheduleScrollToBottom()
  }
}

function stopResponse() {
  if (controller.value) {
    controller.value.abort()
  }
  controller.value = null
  isLoading.value = false
  if (messages.value.length) {
    const lastMessage = messages.value[messages.value.length - 1]
    lastMessage.isLoading = false
    lastMessage.isStreaming = false
    lastMessage.statusLabel = ''
  }
}
</script>
