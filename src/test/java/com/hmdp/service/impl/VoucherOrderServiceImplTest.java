package com.hmdp.service.impl;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.SeckillConstants;
import com.hmdp.utils.UserHolder;

/**
 * VoucherOrderServiceImpl 单元测试：覆盖秒杀 Lua 脚本各返回码分支与订单支付校验。 通过 Mockito 隔离 Redis /
 * Redisson / 数据库依赖，不启动消费线程（@PostConstruct 不触发）。
 */
class VoucherOrderServiceImplTest {

    private VoucherOrderServiceImpl service;
    private StringRedisTemplate stringRedisTemplate;
    private RedisIdWorker redisIdWorker;
    private LambdaUpdateChainWrapper<VoucherOrder> updateChain;

    @BeforeEach
    void setUp() {
        service = spy(new VoucherOrderServiceImpl());
        stringRedisTemplate = mock(StringRedisTemplate.class);
        redisIdWorker = mock(RedisIdWorker.class);
        updateChain = mock(LambdaUpdateChainWrapper.class);
        when(updateChain.set(any(), any())).thenReturn(updateChain);
        when(updateChain.eq(any(), any())).thenReturn(updateChain);
        when(updateChain.update()).thenReturn(true);
        doReturn(updateChain).when(service).lambdaUpdate();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "redisIdWorker", redisIdWorker);

        UserDTO user = new UserDTO();
        user.setId(1L);
        UserHolder.saveUser(user);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    private void mockLuaResult(Long result) {
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(result);
    }

    // ==================== seckillVoucher：Lua 脚本返回码分支 ====================
    @Test
    void seckillVoucher_校验通过时返回订单ID() {
        mockLuaResult(0L);
        when(redisIdWorker.nextId("order")).thenReturn(123L);

        Result r = service.seckillVoucher(100L);

        assertTrue(r.getSuccess());
        // 订单 ID 以字符串返回，避免 19 位雪花号经 JSON number 传输时丢失 JS 精度
        assertEquals("123", r.getData());
    }

    @Test
    void seckillVoucher_库存不足时失败() {
        mockLuaResult(1L);

        Result r = service.seckillVoucher(100L);

        assertEquals("库存不足", r.getErrorMsg());
    }

    @Test
    void seckillVoucher_重复下单时失败() {
        mockLuaResult(2L);

        Result r = service.seckillVoucher(100L);

        assertEquals("不能重复下单", r.getErrorMsg());
    }

    @Test
    void seckillVoucher_秒杀未开始时失败() {
        mockLuaResult(3L);

        Result r = service.seckillVoucher(100L);

        assertEquals("秒杀尚未开始", r.getErrorMsg());
    }

    @Test
    void seckillVoucher_秒杀已结束时失败() {
        mockLuaResult(4L);

        Result r = service.seckillVoucher(100L);

        assertEquals("秒杀已经结束", r.getErrorMsg());
    }

    // ==================== payOrder：订单归属与状态校验 ====================
    @Test
    void payOrder_非本人订单时拒绝() {
        VoucherOrder order = new VoucherOrder();
        order.setId(10L);
        order.setUserId(999L);
        order.setStatus(1);
        doReturn(order).when(service).getById(10L);

        Result r = service.payOrder(10L);

        assertEquals("订单不存在", r.getErrorMsg());
    }

    @Test
    void payOrder_已支付订单时拒绝() {
        VoucherOrder order = new VoucherOrder();
        order.setId(10L);
        order.setUserId(1L);
        order.setStatus(2);
        doReturn(order).when(service).getById(10L);

        Result r = service.payOrder(10L);

        assertEquals("当前订单状态不可支付", r.getErrorMsg());
    }

    @Test
    void payOrder_未支付且本人订单时支付成功() {
        VoucherOrder order = new VoucherOrder();
        order.setId(10L);
        order.setUserId(1L);
        order.setStatus(1);
        doReturn(order).when(service).getById(10L);

        Result r = service.payOrder(10L);

        assertTrue(r.getSuccess());
        // 更新条件必须带上 status=1，防止并发下重复支付
        verify(updateChain).eq(any(), eq(1));
    }

    @Test
    void payOrder_更新失败时返回失败() {
        VoucherOrder order = new VoucherOrder();
        order.setId(10L);
        order.setUserId(1L);
        order.setStatus(1);
        doReturn(order).when(service).getById(10L);
        when(updateChain.update()).thenReturn(false);

        Result r = service.payOrder(10L);

        assertEquals("支付失败，请重试", r.getErrorMsg());
    }

    // ==================== Stream 建组、Pending 恢复、幂等与原子死信 ====================

    @SuppressWarnings("unchecked")
    private StreamOperations<String, Object, Object> mockStreamOps() {
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(stringRedisTemplate.opsForStream()).thenReturn(streamOps);
        return streamOps;
    }

    private void wireOrderDependencies(boolean lockAcquired, boolean txRunsDirect) throws InterruptedException {
        RedissonClient redissonClient = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(1L, TimeUnit.SECONDS)).thenReturn(lockAcquired);
        when(lock.isHeldByCurrentThread()).thenReturn(lockAcquired);
        ReflectionTestUtils.setField(service, "redissonClient", redissonClient);

        if (txRunsDirect) {
            TransactionTemplate txTemplate = mock(TransactionTemplate.class);
            when(txTemplate.execute(any())).thenAnswer(inv -> {
                TransactionCallback<?> cb = inv.getArgument(0);
                return cb.doInTransaction(mock(TransactionStatus.class));
            });
            ReflectionTestUtils.setField(service, "transactionTemplate", txTemplate);
        }
    }

    @SuppressWarnings("unchecked")
    private void stubNoExistingOrderAndStockSuccess(boolean stockSuccess, boolean saveSuccess) {
        doReturn(null).when(service).getById(any());
        LambdaQueryChainWrapper<VoucherOrder> orderQuery = mock(LambdaQueryChainWrapper.class);
        when(orderQuery.eq(any(), any())).thenReturn(orderQuery);
        when(orderQuery.one()).thenReturn(null);
        doReturn(orderQuery).when(service).lambdaQuery();

        ISeckillVoucherService seckillVoucherService = mock(ISeckillVoucherService.class);
        LambdaUpdateChainWrapper<SeckillVoucher> stockUpdate = mock(LambdaUpdateChainWrapper.class);
        when(stockUpdate.setSql(anyString())).thenReturn(stockUpdate);
        when(stockUpdate.eq(any(), any())).thenReturn(stockUpdate);
        when(stockUpdate.gt(any(), any())).thenReturn(stockUpdate);
        when(stockUpdate.update()).thenReturn(stockSuccess);
        when(seckillVoucherService.lambdaUpdate()).thenReturn(stockUpdate);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);

        doReturn(saveSuccess).when(service).save(any(VoucherOrder.class));
    }

    private MapRecord<String, Object, Object> recordOf(String msgId, Map<Object, Object> payload) {
        return MapRecord.create(SeckillConstants.STREAM_ORDERS, payload).withId(RecordId.of(msgId));
    }

    @Test
    void ensureStreamGroup_组不存在时显式从0_0创建() {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        StreamInfo.XInfoGroups emptyGroups = mock(StreamInfo.XInfoGroups.class);
        when(emptyGroups.stream()).thenReturn(java.util.stream.Stream.empty());
        when(streamOps.groups(SeckillConstants.STREAM_ORDERS)).thenReturn(emptyGroups);

        service.ensureStreamGroup();

        verify(streamOps).createGroup(
                SeckillConstants.STREAM_ORDERS,
                ReadOffset.from("0-0"),
                SeckillConstants.STREAM_GROUP);
    }

    @Test
    void drainPendingBatch_启动或正常轮询无需异常即可恢复历史pending() throws Exception {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        wireOrderDependencies(true, true);
        stubNoExistingOrderAndStockSuccess(true, true);

        MapRecord<String, Object, Object> pendingRecord = recordOf("1000-0",
                Map.of("id", "9001", "userId", "1", "voucherId", "10"));
        when(streamOps.read(
                any(Consumer.class),
                any(StreamReadOptions.class),
                any(StreamOffset.class)))
                .thenReturn(List.of(pendingRecord))
                .thenReturn(Collections.emptyList());

        int handled = service.drainPendingBatch(10);

        assertEquals(1, handled);
        verify(service).save(any(VoucherOrder.class));
        verify(streamOps).acknowledge(
                SeckillConstants.STREAM_ORDERS,
                SeckillConstants.STREAM_GROUP,
                pendingRecord.getId());
    }

    @Test
    void handleRecord_畸形载荷立即原子转入死信队列() {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        MapRecord<String, Object, Object> bad = recordOf("1001-0",
                Map.of("id", "not-a-number", "userId", "1", "voucherId", "10"));
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(1L);

        boolean converged = service.handleRecord(bad, true);

        assertTrue(converged);
        verify(stringRedisTemplate).execute(
                any(RedisScript.class),
                eq(List.of(SeckillConstants.STREAM_ORDERS,
                        SeckillConstants.STREAM_ORDERS_DLQ,
                        SeckillConstants.STREAM_ORDERS_DLQ_SEEN)),
                eq(SeckillConstants.STREAM_GROUP),
                eq("1001-0"),
                eq(""),
                eq(""),
                eq(""),
                eq(SeckillConstants.DLQ_CATEGORY_MALFORMED),
                anyString(),
                anyString(),
                anyString());
        verify(streamOps, never()).acknowledge(anyString(), anyString(), any(RecordId.class));
    }

    @Test
    void handleRecord_同订单重投走幂等ACK且不重复扣DB库存() throws Exception {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        wireOrderDependencies(true, true);
        VoucherOrder existing = new VoucherOrder();
        existing.setId(9002L);
        existing.setUserId(1L);
        existing.setVoucherId(10L);
        doReturn(existing).when(service).getById(9002L);

        ISeckillVoucherService seckillVoucherService = mock(ISeckillVoucherService.class);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);

        MapRecord<String, Object, Object> dup = recordOf("1002-0",
                Map.of("id", "9002", "userId", "1", "voucherId", "10"));

        assertTrue(service.handleRecord(dup, true));
        verify(seckillVoucherService, never()).lambdaUpdate();
        verify(streamOps).acknowledge(
                SeckillConstants.STREAM_ORDERS,
                SeckillConstants.STREAM_GROUP,
                dup.getId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleRecord_同用户同券不同订单ID记录冲突进死信而不冒充成功() throws Exception {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        wireOrderDependencies(true, true);
        doReturn(null).when(service).getById(9003L);

        VoucherOrder otherOrder = new VoucherOrder();
        otherOrder.setId(8888L);
        otherOrder.setUserId(1L);
        otherOrder.setVoucherId(10L);
        LambdaQueryChainWrapper<VoucherOrder> orderQuery = mock(LambdaQueryChainWrapper.class);
        when(orderQuery.eq(any(), any())).thenReturn(orderQuery);
        when(orderQuery.one()).thenReturn(otherOrder);
        doReturn(orderQuery).when(service).lambdaQuery();

        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(1L);

        MapRecord<String, Object, Object> conflict = recordOf("1003-0",
                Map.of("id", "9003", "userId", "1", "voucherId", "10"));

        assertTrue(service.handleRecord(conflict, false));
        verify(stringRedisTemplate).execute(
                any(RedisScript.class),
                eq(List.of(SeckillConstants.STREAM_ORDERS,
                        SeckillConstants.STREAM_ORDERS_DLQ,
                        SeckillConstants.STREAM_ORDERS_DLQ_SEEN)),
                eq(SeckillConstants.STREAM_GROUP),
                eq("1003-0"),
                eq("9003"),
                eq("1"),
                eq("10"),
                eq(SeckillConstants.DLQ_CATEGORY_CONFLICT),
                anyString(),
                anyString(),
                anyString());
        verify(streamOps, never()).acknowledge(anyString(), anyString(), any(RecordId.class));
    }

    @Test
    void handleRecord_瞬态DB故障保留pending不进死信_恢复后正常落库ACK() throws Exception {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        wireOrderDependencies(true, false);
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        ReflectionTestUtils.setField(service, "transactionTemplate", txTemplate);

        when(txTemplate.execute(any()))
                .thenThrow(new DataAccessResourceFailureException("db connection refused"))
                .thenThrow(new DataAccessResourceFailureException("db connection refused"))
                .thenThrow(new DataAccessResourceFailureException("db connection refused"))
                .thenReturn(VoucherOrderServiceImpl.OrderConsumeOutcome.CREATED);

        MapRecord<String, Object, Object> record = recordOf("1004-0",
                Map.of("id", "9004", "userId", "2", "voucherId", "10"));

        // 连续 3 次瞬态故障：始终返回 false（留 pending），不进 DLQ
        for (int i = 0; i < 3; i++) {
            assertFalse(service.handleRecord(record, true));
        }
        assertEquals(0, service.getPendingRetryCount("1004-0"));
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(streamOps, never()).acknowledge(anyString(), anyString(), any(RecordId.class));

        // 第 4 次依赖恢复：成功落库并 ACK
        assertTrue(service.handleRecord(record, true));
        verify(streamOps).acknowledge(
                SeckillConstants.STREAM_ORDERS,
                SeckillConstants.STREAM_GROUP,
                record.getId());
    }

    @Test
    void handleRecord_save返回false时回滚不ACK_非瞬态失败3次后原子转DLQ并清理计数() throws Exception {
        StreamOperations<String, Object, Object> streamOps = mockStreamOps();
        wireOrderDependencies(true, true);
        stubNoExistingOrderAndStockSuccess(true, false);

        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(1L);

        MapRecord<String, Object, Object> record = recordOf("1005-0",
                Map.of("id", "9005", "userId", "3", "voucherId", "10"));

        assertFalse(service.handleRecord(record, false));
        assertEquals(1, service.getPendingRetryCount("1005-0"));
        assertFalse(service.handleRecord(record, true));
        assertEquals(2, service.getPendingRetryCount("1005-0"));
        assertTrue(service.handleRecord(record, true));
        // 移入 DLQ 后清理进程内计数器，防止内存长期增长
        assertEquals(0, service.getPendingRetryCount("1005-0"));

        verify(stringRedisTemplate, times(1)).execute(
                any(RedisScript.class),
                eq(List.of(SeckillConstants.STREAM_ORDERS,
                        SeckillConstants.STREAM_ORDERS_DLQ,
                        SeckillConstants.STREAM_ORDERS_DLQ_SEEN)),
                eq(SeckillConstants.STREAM_GROUP),
                eq("1005-0"),
                eq("9005"),
                eq("3"),
                eq("10"),
                eq(SeckillConstants.DLQ_CATEGORY_PERMANENT),
                anyString(),
                anyString(),
                anyString());
        verify(streamOps, never()).acknowledge(anyString(), anyString(), any(RecordId.class));
    }

    @Test
    void handleRecord_NOGROUP异常向上抛出以便主循环重建组() throws Exception {
        mockStreamOps();
        wireOrderDependencies(true, true);
        doReturn(null).when(service).getById(any());
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenThrow(new RedisSystemException("NOGROUP No such key", new RuntimeException()));
        ReflectionTestUtils.setField(service, "transactionTemplate", txTemplate);

        MapRecord<String, Object, Object> record = recordOf("1006-0",
                Map.of("id", "9006", "userId", "4", "voucherId", "10"));

        assertThrows(RedisSystemException.class, () -> service.handleRecord(record, false));
    }

    @Test
    void createVoucherOrder_并发撞唯一键时区分同订单幂等与不同订单冲突() throws Exception {
        wireOrderDependencies(true, false);
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenThrow(new DuplicateKeyException("uk_user_voucher"));
        ReflectionTestUtils.setField(service, "transactionTemplate", txTemplate);

        VoucherOrder order = new VoucherOrder();
        order.setId(9007L);
        order.setUserId(5L);
        order.setVoucherId(10L);

        // 情形 1：同订单 ID 已在 DB，属于幂等成功
        doReturn(order).when(service).getById(9007L);
        assertEquals(VoucherOrderServiceImpl.OrderConsumeOutcome.ALREADY_EXISTS_SAME_ORDER,
                service.createVoucherOrder(order));

        // 情形 2：DB 中不是该订单 ID，属于同用户同券不同订单冲突
        doReturn(null).when(service).getById(9007L);
        assertEquals(VoucherOrderServiceImpl.OrderConsumeOutcome.CONFLICT_DUPLICATE_USER_VOUCHER,
                service.createVoucherOrder(order));
    }
}
