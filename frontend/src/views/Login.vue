<template>
  <div class="login-container">
    <div class="header">
      <div class="header-back-btn" @click="goBack">
        <el-icon :size="22"><ArrowLeft /></el-icon>
      </div>
      <div class="header-title">手机号码快捷登录&nbsp;&nbsp;&nbsp;</div>
    </div>
    <div class="content">
      <div class="login-form">
        <div class="form-row">
          <el-input class="phone-input" placeholder="请输入手机号" v-model="form.phone"> </el-input>
          <el-button class="code-btn" @click="sendCode" type="primary" :disabled="disabled">{{ codeBtnMsg }}</el-button>
        </div>

        <div class="form-gap"></div>
        <el-input placeholder="请输入验证码" v-model="form.code" @keyup.enter="login"> </el-input>
        <div class="form-tip">未注册的手机号码验证后自动创建账户</div>
        <el-button class="login-btn" type="primary" :loading="submitting" @click="login">
          {{ submitting ? '登录中...' : '登录' }}
        </el-button>
        <div class="form-right">
          <a href="/app/login2" @click.prevent="goPassword">密码登录</a>
        </div>
      </div>
      <div class="login-radio">
        <el-checkbox v-model="agreed" size="small" class="agree-checkbox">
          我已阅读并同意
          <a href="javascript:void(0)" @click.stop>《探味 AI 用户服务协议》</a>、
          <a href="javascript:void(0)" @click.stop>《隐私政策》</a>
          等，接受免除或者限制责任、诉讼管辖约定等粗体标示条款
        </el-checkbox>
      </div>
    </div>
  </div>
</template>

<script setup>
// 登录页：手机号+验证码登录（未注册自动注册），需勾选用户协议；登录成功回跳来源页
import { ref, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { userApi } from '@/api/user'
import { useUserStore } from '@/stores/user'
import { loginRedirectRoute } from '@/utils/date'

const router = useRouter()
const userStore = useUserStore()

const agreed = ref(false)
const submitting = ref(false)
const disabled = ref(false) // 发送短信按钮
const codeBtnMsg = ref('发送验证码') // 发送短信按钮提示
const form = ref({})

let countdownTask = null // 倒计时定时器（组件卸载时清理）
let resetTask = null // 按钮重置定时器（组件卸载时清理）

function login() {
  if (submitting.value) return
  if (!agreed.value) {
    ElMessage.error('请先确认阅读用户协议！')
    return
  }
  if (!form.value.phone || !form.value.code) {
    ElMessage.error('手机号和验证码不能为空！')
    return
  }
  submitting.value = true
  userApi
    .login(form.value)
    .then(({ data }) => {
      if (data) {
        // 保存用户信息到 session（与旧页面共用存储）
        userStore.setToken(data)
      }
      // SPA 路由平滑跳转来源页（避免整页白屏重载）
      router.replace(loginRedirectRoute())
    })
    .catch((err) => ElMessage.error(err))
    .finally(() => {
      submitting.value = false
    })
}

function goBack() {
  router.back()
}

function goPassword() {
  router.push('/login2')
}

function sendCode() {
  if (!form.value.phone) {
    ElMessage.error('手机号不能为空')
    return
  }
  // 发送验证码（演示环境直接回显验证码，免翻后端日志）
  userApi
    .sendCode(form.value.phone)
    .then(({ data }) => {
      // 演示环境（echo-code=true）后端回显验证码；生产环境仅提示已发送
      if (data) {
        ElMessage.success('验证码已发送：' + data + '（演示环境）')
      } else {
        ElMessage.success('验证码已发送，请注意查收')
      }
    })
    .catch((err) => {
      console.log(err)
      ElMessage.error(err)
    })
  // 禁用按钮
  disabled.value = true
  // 按钮倒计时
  let i = 59
  codeBtnMsg.value = i + '秒后可重发'
  countdownTask = setInterval(() => {
    i--
    codeBtnMsg.value = i + '秒后可重发'
  }, 1000)
  resetTask = setTimeout(() => {
    disabled.value = false
    clearInterval(countdownTask)
    codeBtnMsg.value = '发送验证码'
  }, 59000)
}

onUnmounted(() => {
  // 离开页面时清理倒计时，避免泄漏
  if (countdownTask) clearInterval(countdownTask)
  if (resetTask) clearTimeout(resetTask)
})
</script>

<style scoped>
/* 登录表单：手机号+验证码行布局 */
.form-row {
  display: flex;
  justify-content: space-between;
}
.phone-input {
  width: 60%;
}
.code-btn {
  width: 38%;
}
.form-gap {
  height: 5px;
}
.form-tip {
  text-align: center;
  color: var(--text-muted);
  margin: 5px 0;
}
.login-btn {
  width: 100%;
}
.form-right {
  text-align: right;
  color: var(--text-strong);
  margin: 5px 0;
}
.agree-checkbox {
  width: 100%;
  white-space: normal;
  line-height: 1.5;
  align-items: flex-start;
}
</style>
