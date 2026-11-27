-- 原子死信转移脚本：
-- KEYS[1] = 主消费 Stream（如 stream.orders）
-- KEYS[2] = 死信队列 Stream（如 stream.orders.dlq）
-- KEYS[3] = 死信去重集合（如 seckill:dlq:seen）
-- ARGV[1] = 消费者组名
-- ARGV[2] = 原 Stream 消息 ID
-- ARGV[3] = orderId
-- ARGV[4] = userId
-- ARGV[5] = voucherId
-- ARGV[6] = failureCategory
-- ARGV[7] = reason
-- ARGV[8] = failedAtEpochMs
-- ARGV[9] = rawPayload
-- 返回值：1 = 首次写入 DLQ 并完成 XACK；2 = DLQ 已存在该原消息 ID，幂等跳过写入并完成 XACK

if not KEYS[1] or not KEYS[2] or not KEYS[3] then
    return redis.error_reply('ERR missing keys for dlq_transfer')
end
if not ARGV[1] or ARGV[1] == '' or not ARGV[2] or ARGV[2] == '' then
    return redis.error_reply('ERR missing group or originalMessageId')
end

local seen = redis.call('sismember', KEYS[3], ARGV[2])
if seen == 0 then
    redis.call('xadd', KEYS[2], '*',
        'originalMessageId', ARGV[2],
        'orderId', ARGV[3] or '',
        'userId', ARGV[4] or '',
        'voucherId', ARGV[5] or '',
        'failureCategory', ARGV[6] or '',
        'reason', ARGV[7] or '',
        'failedAt', ARGV[8] or '',
        'rawPayload', ARGV[9] or ''
    )
    redis.call('sadd', KEYS[3], ARGV[2])
    redis.call('expire', KEYS[3], 604800)
end

redis.call('xack', KEYS[1], ARGV[1], ARGV[2])
if seen == 0 then
    return 1
end
return 2
