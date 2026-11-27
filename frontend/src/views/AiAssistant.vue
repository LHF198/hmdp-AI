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
              <span>AI探店助手</span>
              <span>AI探店助手陪您一起解锁探店新思路</span>
            </div>
          </div>
          <div class="ai-chat-header-actions">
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
              <strong>登录后使用 AI 探店助手</strong>
              <span>对话记录将按您的账号隔离保存，支持多轮探店推荐与实时查券</span>
            </div>
            <el-button type="primary" size="small" round @click="goToLogin">去登录</el-button>
          </div>

          <div
            v-for="(message, index) in messages"
            :key="index"
            class="ai-message-row"
            :class="{ 'ai-right': message.role === 'user' }"
          >
            <div class="ai-avatar">
              <el-icon :size="18">
                <User v-if="message.role === 'user'" /><Service v-else />
              </el-icon>
            </div>
            <div class="ai-message-bubble">
              <div v-if="message.role === 'assistant' && message.isLoading" class="ai-typing-dots">
                <span></span><span></span><span></span>
              </div>
              <div
                v-else-if="message.role === 'assistant'"
                class="ai-md-body"
              >
                <div v-html="renderSimpleMarkdown(message.content)"></div>
                <span v-if="message.isStreaming" class="ai-stream-cursor" aria-hidden="true"></span>
                <div
                  v-if="!message.isStreaming && message.content && index > 0"
                  class="ai-msg-actions"
                >
                  <button
                    type="button"
                    class="ai-copy-btn"
                    @click="copyReply(message.content)"
                  >
                    复制回答
                  </button>
                </div>
              </div>
              <div v-else>{{ message.content }}</div>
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
            :placeholder="isLoggedIn ? '有什么可以帮您的吗？试试问我：杭州有什么好吃的？' : '请先登录后再提问...'"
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
// AI 探店助手：登录后使用的 SSE 纯文本流逐字渲染（GET /api/ai/chat/stream）、
// AbortController 停止回答、安全 Markdown 渲染、快捷提问、401 自动转登录与卸载中断流
import { ref, computed, nextTick, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { renderSimpleMarkdown } from '@/utils/markdown'

const router = useRouter()
const userStore = useUserStore()

const isLoggedIn = computed(() => userStore.isLoggedIn || !!sessionStorage.getItem('token'))
const quickPrompts = [
  '103茶餐厅有哪些正在上架的优惠券？',
  '运河上街有哪些评分高的美食店铺？',
  '推荐一家杭州适合聚会的 KTV',
]

const messages = ref([])
const userInput = ref('')
const isLoading = ref(false)
const sessionId = ref(createSessionId())
const controller = ref(null)
const chatContainer = ref(null)
const textarea = ref(null)
const autoScrollEnabled = ref(true)
let scrollRafId = null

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
          role: m.role,
          content: m.content,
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
  // SPA 路由切换不会触发 beforeunload，必须在卸载时中断流式请求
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
  // SPA 内优先回退到来源页；无历史记录时回首页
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
    role: 'assistant',
    content: '你好！我是您的专属 AI 探店助手，可以帮您查店铺评分、找商圈美食、查实时优惠券，请问有什么能帮到您？',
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
  if (!el) {
    return
  }
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 200) + 'px'
}

function scheduleScrollToBottom(force = false) {
  if (!force && !autoScrollEnabled.value) {
    return
  }
  if (scrollRafId !== null) {
    return
  }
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
    ElMessage.warning('请先登录后再使用 AI 探店助手')
    goToLogin()
    return
  }
  if (!userInput.value.trim() || isLoading.value) {
    return
  }
  _sendMessage()
}

async function _sendMessage() {
  if (controller.value) {
    controller.value.abort()
  }
  controller.value = typeof AbortController !== 'undefined' ? new AbortController() : null
  autoScrollEnabled.value = true

  const userMessage = {
    role: 'user',
    content: userInput.value.trim(),
    isLoading: false,
    isStreaming: false,
  }
  messages.value.push(userMessage)

  const assistantMessage = {
    role: 'assistant',
    content: '',
    isLoading: true,
    isStreaming: false,
  }
  messages.value.push(assistantMessage)

  const question = userInput.value.trim()
  userInput.value = ''
  adjustTextareaHeight()
  scheduleScrollToBottom(true)
  isLoading.value = true

  try {
    const options = { method: 'GET', headers: {} }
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

    const messageIndex = messages.value.length - 1
    const reader = response.body && response.body.getReader ? response.body.getReader() : null

    if (!reader) {
      const text = await response.text()
      try {
        const jsonResp = JSON.parse(text)
        if (jsonResp.success === false && jsonResp.errorMsg) {
          messages.value[messageIndex].content = '抱歉，AI服务暂时不可用：' + jsonResp.errorMsg
        } else {
          messages.value[messageIndex].content = text
        }
      } catch (e) {
        messages.value[messageIndex].content = text
      }
    } else {
      const decoder = new TextDecoder('utf-8')
      let buffer = ''
      messages.value[messageIndex].isLoading = false
      messages.value[messageIndex].isStreaming = true

      while (true) {
        const { done, value } = await reader.read()
        if (done) {
          messages.value[messageIndex].isStreaming = false
          if (buffer.startsWith('{"success":false')) {
            try {
              const jsonErr = JSON.parse(buffer)
              if (jsonErr.errorMsg) {
                messages.value[messageIndex].content = '抱歉，AI服务暂时不可用：' + jsonErr.errorMsg
              }
            } catch (e) {
              // 保持原内容
            }
          }
          break
        }
        buffer += decoder.decode(value, { stream: true })
        if (buffer.startsWith('{"success":false')) {
          messages.value[messageIndex].isStreaming = false
          try {
            const jsonErr = JSON.parse(buffer)
            if (jsonErr.errorMsg) {
              messages.value[messageIndex].content = '抱歉，AI服务暂时不可用：' + jsonErr.errorMsg
            }
          } catch (e) {
            // 保持原内容
          }
          break
        }
        messages.value[messageIndex].content = buffer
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
      }
    }
  } finally {
    isLoading.value = false
    if (messages.value.length) {
      const finalMessage = messages.value[messages.value.length - 1]
      finalMessage.isLoading = false
      finalMessage.isStreaming = false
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
  }
}
</script>
