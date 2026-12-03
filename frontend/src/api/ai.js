import http from './http'

/**
 * AI 探店助手反馈、卡片点击转化与评测指标看板 API
 * 路径说明：http baseURL 为 /api，最终请求 /api/ai/*（nginx 与 Vite 代理均保留 /api/ai 前缀）
 */
export const aiApi = {
  /** 提交点赞/点踩及归因标签 */
  submitFeedback: (payload) => http.post('/ai/feedback', payload),

  /** 上报商铺/优惠券推荐卡片点击转化 */
  recordCardClick: (payload) => http.post('/ai/card-click', payload),

  /** 获取 AI 探店指标聚合概览（调用量、TTFT/总耗时 P50/P95、CTR、好评率、Badcase 分布） */
  insightsSummary: () => http.get('/ai/insights/summary'),

  /** 获取脱敏 Badcase 列表 */
  listBadcases: (params = {}) => http.get('/ai/insights/badcases', { params }),

  /** 获取脱敏 Badcase JSONL 导出下载地址（附带 token 由 fetch 触发下载） */
  exportBadcasesUrl: (scope = 'mine') =>
    `/api/ai/insights/badcases/export?scope=${encodeURIComponent(scope)}`,
}
