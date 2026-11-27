package com.hmdp.service.impl;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.hmdp.dto.OrderVO;
import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.enums.OrderStatusEnum;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.SeckillConstants;
import com.hmdp.utils.UserHolder;

import cn.hutool.core.bean.BeanUtil;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>
 * 秒杀下单服务实现类：Lua 脚本原子校验库存/一人一单/时间窗后投递 Redis Stream， daemon
 * 消费线程池异步落库（编程式事务），启动自动建消费者组，关闭时优雅停机
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private VoucherMapper voucherMapper;

    @Resource
    private TransactionTemplate transactionTemplate;

    /**
     * 查询当前登录用户的秒杀订单列表，按下单时间倒序返回
     */
    @Override
    public Result queryMyOrders() {
        // 1.获取当前登录用户
        Long userId = UserHolder.getUser().getId();
        // 2.查询该用户的订单，按下单时间倒序
        List<VoucherOrder> orders = lambdaQuery()
                .eq(VoucherOrder::getUserId, userId)
                .orderByDesc(VoucherOrder::getCreateTime)
                .list();
        // 3.批量查询订单关联的代金券（一次 IN 查询，避免逐单 selectById 的 N+1）
        List<Long> voucherIds = orders.stream()
                .map(VoucherOrder::getVoucherId)
                .distinct()
                .toList();
        Map<Long, Voucher> voucherMap = voucherIds.isEmpty()
                ? Collections.emptyMap()
                : voucherMapper.selectBatchIds(voucherIds).stream()
                        .collect(Collectors.toMap(Voucher::getId, v -> v));
        // 4.组装订单展示对象，填充代金券标题与金额
        List<OrderVO> result = new ArrayList<>(orders.size());
        for (VoucherOrder order : orders) {
            OrderVO vo = new OrderVO();
            vo.setId(order.getId());
            vo.setVoucherId(order.getVoucherId());
            vo.setStatus(order.getStatus());
            vo.setCreateTime(order.getCreateTime());
            Voucher voucher = voucherMap.get(order.getVoucherId());
            if (voucher != null) {
                vo.setVoucherTitle(voucher.getTitle());
                vo.setPayValue(voucher.getPayValue());
            }
            result.add(vo);
        }
        return Result.ok(result);
    }

    /**
     * 模拟支付：校验本人 + 未支付状态后置为已支付（演示环境无真实支付通道）
     */
    @Override
    public Result payOrder(Long orderId) {
        // 1.获取当前登录用户
        Long userId = UserHolder.getUser().getId();
        // 2.查询订单并校验归属
        VoucherOrder order = getById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            return Result.fail("订单不存在");
        }
        // 3.仅未支付订单可支付
        if (order.getStatus() != OrderStatusEnum.UNPAID.getCode()) {
            return Result.fail("当前订单状态不可支付");
        }
        // 4.更新状态为已支付
        boolean isSuccess = lambdaUpdate()
                .set(VoucherOrder::getStatus, OrderStatusEnum.PAID.getCode())
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getStatus, OrderStatusEnum.UNPAID.getCode())
                .update();
        if (!isSuccess) {
            return Result.fail("支付失败，请重试");
        }
        return Result.ok();
    }

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    private static final DefaultRedisScript<Long> DLQ_TRANSFER_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);

        DLQ_TRANSFER_SCRIPT = new DefaultRedisScript<>();
        DLQ_TRANSFER_SCRIPT.setLocation(new ClassPathResource("dlq_transfer.lua"));
        DLQ_TRANSFER_SCRIPT.setResultType(Long.class);
    }

    /**
     * pending 消息最大连续非瞬态失败次数，超过后原子移入死信队列并确认原消息
     */
    static final int MAX_PENDING_RETRY = 3;
    /**
     * 每轮主循环最多处理的 pending 消息数，避免故障消息永久饿死新消息
     */
    static final int MAX_PENDING_PER_ROUND = 10;
    /**
     * 单次启动/循环最多连续拉取的 pending 批次数
     */
    static final int MAX_PENDING_BATCHES_PER_DRAIN = 5;

    /**
     * 订单异步消费结果
     */
    enum OrderConsumeOutcome {
        CREATED,
        ALREADY_EXISTS_SAME_ORDER,
        CONFLICT_DUPLICATE_USER_VOUCHER,
        DB_STOCK_EXHAUSTED
    }

    /**
     * 分布式锁短暂不可得异常（属于可恢复依赖竞争，保留在 pending 重试）
     */
    static class OrderLockAcquireException extends RuntimeException {
        OrderLockAcquireException(String message) {
            super(message);
        }
    }

    /**
     * 记录每条 pending 消息的非瞬态失败次数（key: Redis Stream 消息 id）
     */
    private final Map<String, Integer> pendingRetryCount = new ConcurrentHashMap<>();

    /**
     * 秒杀订单异步处理线程池。 使用 daemon 线程：应用关闭（Spring 销毁 Redis 连接工厂）后， 即使消费线程仍处于
     * while(true) 循环中，也不会阻止 JVM 退出， 避免 "LettuceConnectionFactory was destroyed"
     * 错误持续刷屏和僵尸进程残留。
     */
    private static final ExecutorService SECKILL_ORDER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "seckill-order-handler");
        t.setDaemon(true);
        return t;
    });

    @PostConstruct
    private void init() {
        // 确保 Stream 和消费者组存在（明确从 0-0 起点建组，避免跳过已有未消费消息）
        ensureStreamGroup();
        SECKILL_ORDER_EXECUTOR.submit(new VoucherOrderHandler());
    }

    @PreDestroy
    private void destroy() {
        // 应用关闭时中断消费线程，配合 daemon 线程确保 JVM 正常退出
        SECKILL_ORDER_EXECUTOR.shutdownNow();
    }

    void ensureStreamGroup() {
        try {
            StreamInfo.XInfoGroups groups = stringRedisTemplate.opsForStream().groups(SeckillConstants.STREAM_ORDERS);
            boolean groupExists = groups != null && groups.stream()
                    .anyMatch(g -> SeckillConstants.STREAM_GROUP.equals(g.groupName()));
            if (!groupExists) {
                stringRedisTemplate.opsForStream().createGroup(
                        SeckillConstants.STREAM_ORDERS,
                        ReadOffset.from("0-0"),
                        SeckillConstants.STREAM_GROUP);
                log.info("创建消费者组 {} 成功（起点 0-0）", SeckillConstants.STREAM_GROUP);
            }
        } catch (Exception e) {
            if (isBusyGroupException(e)) {
                return;
            }
            // Stream 可能尚未创建，尝试显式从 0-0 创建消费者组（Spring Data Redis 默认 MKSTREAM）
            try {
                stringRedisTemplate.opsForStream().createGroup(
                        SeckillConstants.STREAM_ORDERS,
                        ReadOffset.from("0-0"),
                        SeckillConstants.STREAM_GROUP);
                log.info("创建 Stream 和消费者组 {} 成功（起点 0-0）", SeckillConstants.STREAM_GROUP);
            } catch (Exception ex) {
                if (!isBusyGroupException(ex)) {
                    log.warn("初始化消费者组失败，将在后台消费循环中重试: {}", ex.getMessage());
                }
            }
        }
    }

    private class VoucherOrderHandler implements Runnable {

        @Override
        public void run() {
            // 启动先主动消化历史 pending，不依赖后续新消息异常才触发
            safeDrainPendingOnStartup();
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    // 1.每轮给予有上限的 pending 恢复机会，再拉取新消息，避免故障消息饿死新消息
                    drainPendingBatch(MAX_PENDING_PER_ROUND);
                    pollNewBatch();
                } catch (Exception e) {
                    if (isNoGroupException(e)) {
                        log.warn("检测到 Stream 或消费者组 {} 缺失，尝试重建并退避", SeckillConstants.STREAM_GROUP);
                        ensureStreamGroup();
                    } else {
                        log.error("秒杀订单消费循环异常，退避后继续", e);
                    }
                    sleepQuietly(1000L);
                }
            }
        }

        private void safeDrainPendingOnStartup() {
            try {
                drainPendingBatch(MAX_PENDING_PER_ROUND);
            } catch (Exception e) {
                if (isNoGroupException(e)) {
                    log.warn("启动恢复 pending 时检测到组缺失，尝试建组: {}", e.getMessage());
                    ensureStreamGroup();
                } else {
                    log.warn("启动恢复 pending 异常，将在主循环继续重试: {}", e.getMessage());
                }
                sleepQuietly(500L);
            }
        }
    }

    /**
     * 有上限地处理 pending 队列（供启动恢复、正常循环及单测调用）。
     * 每批最多读取 {@code maxCount} 条，最多连续执行 {@link #MAX_PENDING_BATCHES_PER_DRAIN} 批；
     * 若本批存在仍保留在 pending 的消息（如短暂 DB 故障），立即结束本轮避免原地自旋。
     *
     * @return 本轮确认或转入死信的已收敛消息数
     */
    int drainPendingBatch(int maxCount) {
        int handled = 0;
        int batches = 0;
        while (!Thread.currentThread().isInterrupted() && batches < MAX_PENDING_BATCHES_PER_DRAIN) {
            batches++;
            List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                    Consumer.from(SeckillConstants.STREAM_GROUP, SeckillConstants.STREAM_CONSUMER),
                    StreamReadOptions.empty().count(maxCount),
                    StreamOffset.create(SeckillConstants.STREAM_ORDERS, ReadOffset.from("0"))
            );
            if (list == null || list.isEmpty()) {
                break;
            }
            boolean allResolved = true;
            for (MapRecord<String, Object, Object> record : list) {
                if (handleRecord(record, true)) {
                    handled++;
                } else {
                    allResolved = false;
                }
            }
            if (!allResolved || list.size() < maxCount) {
                break;
            }
        }
        return handled;
    }

    /**
     * 拉取并处理一批新消息（阻塞最多 2 秒），供主循环与单元测试调用。
     *
     * @return 本批已收敛（ACK 或进死信）的消息数
     */
    int pollNewBatch() {
        List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                Consumer.from(SeckillConstants.STREAM_GROUP, SeckillConstants.STREAM_CONSUMER),
                StreamReadOptions.empty().count(10).block(Duration.ofSeconds(2)),
                StreamOffset.create(SeckillConstants.STREAM_ORDERS, ReadOffset.lastConsumed())
        );
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int handled = 0;
        for (MapRecord<String, Object, Object> record : list) {
            if (handleRecord(record, false)) {
                handled++;
            }
        }
        return handled;
    }

    /**
     * 处理单条 Stream 消息：区分坏消息、幂等重投、同用户不同订单冲突、库存不足、瞬态依赖故障与永久失败。
     *
     * @return true 表示消息已收敛（已 XACK 或已原子转入 DLQ）；false 表示保留在 pending 等待退避重投
     */
    boolean handleRecord(MapRecord<String, Object, Object> record, boolean fromPending) {
        String recordId = record.getId().getValue();
        Map<Object, Object> value = record.getValue();
        VoucherOrder voucherOrder = parseOrderRecord(value);
        if (voucherOrder == null) {
            log.error("订单消息载荷非法，立即转入死信队列: id={}, payload={}", recordId, value);
            return moveToDlq(record, null, SeckillConstants.DLQ_CATEGORY_MALFORMED, "订单消息字段缺失或格式非法");
        }
        try {
            OrderConsumeOutcome outcome = createVoucherOrder(voucherOrder);
            switch (outcome) {
                case CREATED -> {
                    ackRecord(record);
                    pendingRetryCount.remove(recordId);
                    return true;
                }
                case ALREADY_EXISTS_SAME_ORDER -> {
                    log.info("订单已落库（幂等确认）: orderId={}, messageId={}, fromPending={}",
                            voucherOrder.getId(), recordId, fromPending);
                    ackRecord(record);
                    pendingRetryCount.remove(recordId);
                    return true;
                }
                case CONFLICT_DUPLICATE_USER_VOUCHER -> {
                    // 不同订单 ID 命中同一用户+券唯一约束：不冒充已成功，记录冲突并原子转入 DLQ 以便核对
                    log.error("订单冲突（同用户同券存在不同订单）: orderId={}, userId={}, voucherId={}, messageId={}",
                            voucherOrder.getId(), voucherOrder.getUserId(), voucherOrder.getVoucherId(), recordId);
                    return moveToDlq(record, voucherOrder, SeckillConstants.DLQ_CATEGORY_CONFLICT,
                            "同一用户和优惠券已存在其他订单，禁止冒充成功");
                }
                case DB_STOCK_EXHAUSTED -> {
                    log.error("数据库库存不足（与 Redis 预扣存在偏差）: orderId={}, voucherId={}, messageId={}",
                            voucherOrder.getId(), voucherOrder.getVoucherId(), recordId);
                    return moveToDlq(record, voucherOrder, SeckillConstants.DLQ_CATEGORY_STOCK_EXHAUSTED,
                            "数据库库存不足，需人工核对预留");
                }
            }
            return false;
        } catch (Exception e) {
            if (isNoGroupException(e)) {
                throw e;
            }
            if (isTransientException(e)) {
                // 短暂依赖故障（DB 不可用、连接超时、锁竞争）保留 pending，不计入永久坏消息
                log.warn("订单处理遇到可恢复依赖故障，保留 pending 等待重试: orderId={}, messageId={}, err={}",
                        voucherOrder.getId(), recordId, e.getMessage());
                return false;
            }
            int count = pendingRetryCount.merge(recordId, 1, Integer::sum);
            log.error("订单处理发生非瞬态异常（第 {}/{} 次）: orderId={}, messageId={}",
                    count, MAX_PENDING_RETRY, voucherOrder.getId(), recordId, e);
            if (count >= MAX_PENDING_RETRY) {
                return moveToDlq(record, voucherOrder, SeckillConstants.DLQ_CATEGORY_PERMANENT,
                        "连续非瞬态失败 " + count + " 次: " + safeMessage(e));
            }
            return false;
        }
    }

    private void ackRecord(MapRecord<String, Object, Object> record) {
        stringRedisTemplate.opsForStream().acknowledge(
                SeckillConstants.STREAM_ORDERS,
                SeckillConstants.STREAM_GROUP,
                record.getId());
    }

    /**
     * 原子转移死信并确认原消息（同一 Lua 脚本内校验、去重写入 DLQ 并 XACK，防止写 DLQ 后 ACK 失败产生重复死信）
     */
    boolean moveToDlq(MapRecord<String, Object, Object> record, VoucherOrder order, String category, String reason) {
        String recordId = record.getId().getValue();
        String orderId = order != null && order.getId() != null ? String.valueOf(order.getId()) : "";
        String userId = order != null && order.getUserId() != null ? String.valueOf(order.getUserId()) : "";
        String voucherId = order != null && order.getVoucherId() != null ? String.valueOf(order.getVoucherId()) : "";
        String payload = String.valueOf(record.getValue());
        if (payload.length() > 512) {
            payload = payload.substring(0, 512);
        }
        String safeReason = reason == null ? "" : (reason.length() > 256 ? reason.substring(0, 256) : reason);
        try {
            Long res = stringRedisTemplate.execute(
                    DLQ_TRANSFER_SCRIPT,
                    List.of(SeckillConstants.STREAM_ORDERS,
                            SeckillConstants.STREAM_ORDERS_DLQ,
                            SeckillConstants.STREAM_ORDERS_DLQ_SEEN),
                    SeckillConstants.STREAM_GROUP,
                    recordId,
                    orderId,
                    userId,
                    voucherId,
                    category,
                    safeReason,
                    String.valueOf(System.currentTimeMillis()),
                    payload
            );
            if (res != null && res > 0) {
                pendingRetryCount.remove(recordId);
                log.error("订单消息已原子转入死信队列 {}: id={}, orderId={}, category={}, dedupStatus={}",
                        SeckillConstants.STREAM_ORDERS_DLQ, recordId, orderId, category, res);
                return true;
            }
            log.error("死信转移脚本返回异常结果，保留原消息待重试: id={}, res={}", recordId, res);
            return false;
        } catch (Exception ex) {
            log.error("订单消息原子转入死信队列失败，保留原消息不 ACK: id={}, orderId={}", recordId, orderId, ex);
            return false;
        }
    }

    VoucherOrder parseOrderRecord(Map<Object, Object> value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        Long orderId = parsePositiveLong(value.get("id"));
        Long userId = parsePositiveLong(value.get("userId"));
        Long voucherId = parsePositiveLong(value.get("voucherId"));
        if (orderId == null || userId == null || voucherId == null) {
            return null;
        }
        VoucherOrder order = new VoucherOrder();
        order.setId(orderId);
        order.setUserId(userId);
        order.setVoucherId(voucherId);
        return order;
    }

    private Long parsePositiveLong(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            long val = Long.parseLong(String.valueOf(raw).trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    OrderConsumeOutcome createVoucherOrder(VoucherOrder voucherOrder) {
        Long orderId = voucherOrder.getId();
        Long userId = voucherOrder.getUserId();
        Long voucherId = voucherOrder.getVoucherId();
        RLock redisLock = redissonClient.getLock(RedisConstants.LOCK_ORDER_KEY + userId);
        boolean isLock;
        try {
            isLock = redisLock.tryLock(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("获取分布式锁被中断, orderId={}, userId={}, voucherId={}", orderId, userId, voucherId, e);
            throw new OrderLockAcquireException("获取分布式锁被中断，消息等待重新投递");
        }
        if (!isLock) {
            log.warn("获取分布式锁失败，消息保留 pending 等待重试: orderId={}, userId={}, voucherId={}",
                    orderId, userId, voucherId);
            throw new OrderLockAcquireException("获取分布式锁失败，等待重试: orderId=" + orderId);
        }

        try {
            try {
                OrderConsumeOutcome outcome = transactionTemplate.execute(status -> {
                    // 1.优先按同订单 ID 幂等检查（如 DB 提交成功但 XACK 失败或重启重投）
                    if (orderId != null && getById(orderId) != null) {
                        return OrderConsumeOutcome.ALREADY_EXISTS_SAME_ORDER;
                    }
                    // 2.校验同用户+同券是否已有其他订单（禁止不同订单 ID 冒充原订单成功）
                    VoucherOrder existing = lambdaQuery()
                            .eq(VoucherOrder::getUserId, userId)
                            .eq(VoucherOrder::getVoucherId, voucherId)
                            .one();
                    if (existing != null) {
                        return Objects.equals(existing.getId(), orderId)
                                ? OrderConsumeOutcome.ALREADY_EXISTS_SAME_ORDER
                                : OrderConsumeOutcome.CONFLICT_DUPLICATE_USER_VOUCHER;
                    }
                    // 3.乐观锁扣减数据库库存
                    boolean stockUpdated = seckillVoucherService.lambdaUpdate()
                            .setSql("stock = stock - 1")
                            .eq(SeckillVoucher::getVoucherId, voucherId)
                            .gt(SeckillVoucher::getStock, 0)
                            .update();
                    if (!stockUpdated) {
                        return OrderConsumeOutcome.DB_STOCK_EXHAUSTED;
                    }
                    // 4.落库订单并严格校验返回值（save 返回 false 时必须抛异常触发事务回滚）
                    boolean saved = save(voucherOrder);
                    if (!saved) {
                        throw new IllegalStateException("保存秒杀订单返回 false，触发事务回滚: orderId=" + orderId);
                    }
                    return OrderConsumeOutcome.CREATED;
                });
                if (outcome == null) {
                    throw new IllegalStateException("订单事务返回空结果: orderId=" + orderId);
                }
                return outcome;
            } catch (DuplicateKeyException dupEx) {
                // 并发下撞唯一键：事务已回滚，在独立读中区分“同订单重投”与“不同订单冲突”
                if (orderId != null && getById(orderId) != null) {
                    return OrderConsumeOutcome.ALREADY_EXISTS_SAME_ORDER;
                }
                return OrderConsumeOutcome.CONFLICT_DUPLICATE_USER_VOUCHER;
            }
        } finally {
            if (redisLock.isHeldByCurrentThread()) {
                redisLock.unlock();
            }
        }
    }

    static boolean isNoGroupException(Throwable throwable) {
        Throwable cur = throwable;
        for (int i = 0; i < 10 && cur != null; i++, cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg != null && msg.toUpperCase().contains("NOGROUP")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBusyGroupException(Throwable throwable) {
        Throwable cur = throwable;
        for (int i = 0; i < 10 && cur != null; i++, cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg != null && msg.toUpperCase().contains("BUSYGROUP")) {
                return true;
            }
        }
        return false;
    }

    static boolean isTransientException(Throwable throwable) {
        Throwable cur = throwable;
        for (int i = 0; i < 10 && cur != null; i++, cur = cur.getCause()) {
            if (cur instanceof OrderLockAcquireException
                    || cur instanceof TransientDataAccessException
                    || cur instanceof DataAccessResourceFailureException
                    || cur instanceof QueryTimeoutException
                    || cur instanceof RedisConnectionFailureException
                    || cur instanceof SQLTransientException
                    || cur instanceof SQLRecoverableException
                    || cur instanceof SQLNonTransientConnectionException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof ConnectException) {
                return true;
            }
            if (cur instanceof RedisSystemException) {
                String msg = cur.getMessage();
                if (msg != null && !msg.toUpperCase().contains("NOGROUP")) {
                    String lower = msg.toLowerCase();
                    if (lower.contains("timeout") || lower.contains("connection") || lower.contains("closed")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String safeMessage(Throwable throwable) {
        String msg = throwable.getMessage();
        return msg != null && !msg.isBlank() ? msg : throwable.getClass().getSimpleName();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    int getPendingRetryCount(String messageId) {
        return pendingRetryCount.getOrDefault(messageId, 0);
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");
        // 1.执行lua脚本
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId)
        );
        int r = result.intValue();
        // 2.判断结果是否为0（返回码语义见 SeckillConstants，与 seckill.lua return 值一一对应）
        if (r == SeckillConstants.SECKILL_STOCK_NOT_ENOUGH) {
            return Result.fail("库存不足");
        }
        if (r == SeckillConstants.SECKILL_REPEAT_ORDER) {
            return Result.fail("不能重复下单");
        }
        if (r == SeckillConstants.SECKILL_NOT_BEGIN) {
            return Result.fail("秒杀尚未开始");
        }
        if (r == SeckillConstants.SECKILL_ENDED) {
            return Result.fail("秒杀已经结束");
        }
        // 3.返回订单id（字符串，避免 19 位雪花号在 JSON number 传输中被 JS 截断精度）
        return Result.ok(Long.toString(orderId));
    }
}
