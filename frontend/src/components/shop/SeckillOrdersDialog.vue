<template>
  <!-- 我的秒杀订单弹窗（append-to-body 挂载到 body，样式必须放在本组件 scoped 中） -->
  <el-dialog
    title="我的秒杀订单"
    :model-value="modelValue"
    @update:model-value="$emit('update:modelValue', $event)"
    width="90%"
    append-to-body
  >
    <div class="orders-toolbar">
      <span class="orders-hint">秒杀请求受理后异步落库，若刚抢购可刷新确认状态</span>
      <el-button size="small" round :loading="loading" @click="$emit('refresh')">
        刷新状态
      </el-button>
    </div>

    <div v-if="showPendingBanner" class="orders-pending-banner">
      订单 {{ pendingOrderId }} 正在异步落库，系统正在自动刷新...
    </div>

    <EmptyState v-if="!loading && orders.length === 0" size="compact" text="暂无订单" />
    <div v-else-if="loading && orders.length === 0" class="orders-empty">
      正在查询最新订单状态...
    </div>

    <div
      v-for="o in orders"
      :key="o.id"
      class="order-item"
      :class="{ 'order-item--highlight': pendingOrderId && String(o.id) === String(pendingOrderId) }"
    >
      <div class="order-title">
        {{ o.voucherTitle || '代金券 ' + o.voucherId }}
      </div>
      <div class="order-meta">
        订单号：{{ o.id }}
        <span v-if="o.payValue"> | ￥{{ formatPrice(o.payValue) }}</span>
        | {{ orderStatus(o.status) }}
      </div>
      <div class="order-time">
        下单时间：{{ formatTime(o.createTime) }}
      </div>
      <div class="order-actions">
        <el-button
          v-if="o.status === ORDER_STATUS.UNPAID"
          size="small"
          type="danger"
          round
          @click="$emit('pay', o)"
        >模拟支付</el-button>
        <span
          v-if="o.status === ORDER_STATUS.PAID || o.status === ORDER_STATUS.USED"
          class="order-code"
        >核销码：{{ o.id }}</span>
      </div>
    </div>
  </el-dialog>
</template>

<script setup>
// 我的秒杀订单弹窗：展示受理落库订单、自动轮询新受理订单提示、支持手动刷新与模拟支付
import { computed } from 'vue'
import EmptyState from '@/components/EmptyState.vue'
import { ORDER_STATUS, ORDER_STATUS_TEXT } from '@/utils/order-status'
import { formatPrice } from '@/utils/format'

const props = defineProps({
  // 弹窗开关（v-model）
  modelValue: { type: Boolean, default: false },
  orders: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  pendingOrderId: { type: String, default: '' },
})

defineEmits(['update:modelValue', 'pay', 'refresh'])

const showPendingBanner = computed(
  () =>
    !!props.pendingOrderId &&
    !props.orders.some((o) => String(o.id) === String(props.pendingOrderId))
)

function orderStatus(s) {
  return ORDER_STATUS_TEXT[s] || '未知'
}

function formatTime(t) {
  // 兼容 LocalDateTime 数组 [y,m,d,h,mi,s] 与字符串
  if (!t) return ''
  if (Array.isArray(t)) {
    const p = (n) => (n < 10 ? '0' + n : '' + n)
    return `${t[0]}-${p(t[1])}-${p(t[2])} ${p(t[3] || 0)}:${p(t[4] || 0)}`
  }
  return String(t).replace('T', ' ').split('.')[0].substring(0, 16)
}
</script>

<style scoped>
.orders-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding-bottom: var(--space-3);
  margin-bottom: var(--space-2);
  border-bottom: 1px solid var(--divider);
}

.orders-hint {
  font-size: 12px;
  color: var(--text-muted);
}

.orders-empty {
  text-align: center;
  color: var(--text-muted);
  padding: 16px 0;
  font-size: 13px;
}

.order-item {
  border-bottom: 1px solid var(--divider);
  padding: 10px 6px;
  border-radius: var(--radius-sm);
}

.order-item--highlight {
  background: var(--brand-weak);
  border: 1px solid var(--brand-border);
  margin-bottom: 4px;
}

.orders-pending-banner {
  padding: 8px 12px;
  margin-bottom: 8px;
  border-radius: var(--radius-sm);
  background: var(--brand-weak);
  border: 1px solid var(--brand-border);
  color: var(--brand-strong);
  font-size: 12px;
}

.order-item:last-child {
  border-bottom: none;
}

.order-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-strong);
}

.order-meta {
  font-size: 12px;
  color: var(--text-muted);
  margin-top: 4px;
}

.order-time {
  font-size: 12px;
  color: var(--text-muted);
  margin-top: 2px;
}

.order-actions {
  margin-top: 6px;
}

.order-code {
  font-size: 12px;
  color: var(--brand);
  font-weight: 600;
}
</style>
