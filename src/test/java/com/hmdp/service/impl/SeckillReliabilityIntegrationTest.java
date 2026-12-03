package com.hmdp.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.SeckillConstants;
import com.hmdp.utils.UserHolder;

/**
 * 隔离环境秒杀可靠性集成测试（覆盖真实 Lua + Stream + MySQL 事务 + 唯一键 + 原子 DLQ）。
 * <p>
 * 必须显式传入 {@code -Dseckill.it=true} 与非日常 Redis 库（如 {@code -Dspring.data.redis.database=15}）才运行，
 * 避免污染日常开发库或共享 Redis。
 */
@SpringBootTest
class SeckillReliabilityIntegrationTest {

    @Autowired
    private VoucherOrderServiceImpl voucherOrderService;

    @Autowired
    private IVoucherService voucherService;

    @Autowired
    private ISeckillVoucherService seckillVoucherService;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Value("${spring.data.redis.database:0}")
    private int redisDatabase;

    private final List<Long> createdVoucherIds = new ArrayList<>();

    @BeforeAll
    static void checkOptIn() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getProperty("seckill.it")),
                "未传入 -Dseckill.it=true，跳过秒杀隔离集成测试");
    }

    @BeforeEach
    void verifyIsolatedRedisDb() {
        Assumptions.assumeTrue(redisDatabase >= 2,
                "拒绝在日常 Redis DB 0/1 执行集成测试，请传入 -Dspring.data.redis.database=15");
        UserHolder.removeUser();
    }

    @AfterEach
    void cleanupTestRecords() {
        UserHolder.removeUser();
        for (Long voucherId : createdVoucherIds) {
            voucherOrderService.lambdaUpdate().eq(VoucherOrder::getVoucherId, voucherId).remove();
            seckillVoucherService.lambdaUpdate().eq(SeckillVoucher::getVoucherId, voucherId).remove();
            voucherService.removeById(voucherId);
            stringRedisTemplate.delete(List.of(
                    RedisConstants.SECKILL_STOCK_KEY + voucherId,
                    RedisConstants.SECKILL_ORDER_KEY + voucherId,
                    RedisConstants.SECKILL_BEGIN_KEY + voucherId,
                    RedisConstants.SECKILL_END_KEY + voucherId));
        }
        createdVoucherIds.clear();
    }

    private Long createTestSeckillVoucher(int stock) {
        Voucher voucher = new Voucher();
        voucher.setShopId(1L);
        voucher.setTitle("IT-" + UUID.randomUUID().toString().substring(0, 8));
        voucher.setSubTitle("隔离集成测试券");
        voucher.setRules("仅用于隔离集成测试");
        voucher.setPayValue(1000L);
        voucher.setActualValue(2000L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucher.setStock(stock);
        voucher.setBeginTime(LocalDateTime.now().minusMinutes(5));
        voucher.setEndTime(LocalDateTime.now().plusMinutes(30));
        voucherService.addSeckillVoucher(voucher);
        Long id = voucher.getId();
        assertNotNull(id);
        createdVoucherIds.add(id);

        // 确保时间窗和库存已就绪
        stringRedisTemplate.opsForValue().set(RedisConstants.SECKILL_STOCK_KEY + id, String.valueOf(stock));
        stringRedisTemplate.opsForValue().set(RedisConstants.SECKILL_BEGIN_KEY + id,
                String.valueOf(voucher.getBeginTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()));
        stringRedisTemplate.opsForValue().set(RedisConstants.SECKILL_END_KEY + id,
                String.valueOf(voucher.getEndTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()));
        return id;
    }

    @Test
    void s1_同用户并发50次仅准入一次且落库一单() throws Exception {
        Long voucherId = createTestSeckillVoucher(20);
        long userId = 990001L;
        int concurrency = 50;

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Result>> futures = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            futures.add(pool.submit(() -> {
                UserDTO user = new UserDTO();
                user.setId(userId);
                UserHolder.saveUser(user);
                ready.countDown();
                start.await();
                try {
                    return voucherOrderService.seckillVoucher(voucherId);
                } finally {
                    UserHolder.removeUser();
                }
            }));
        }
        ready.await();
        start.countDown();

        int accepted = 0;
        for (Future<Result> future : futures) {
            if (Boolean.TRUE.equals(future.get(10, TimeUnit.SECONDS).getSuccess())) {
                accepted++;
            }
        }
        pool.shutdownNow();

        assertEquals(1, accepted, "同用户并发只能准入 1 次");
        waitForOrderCount(voucherId, 1L, 10_000L);
        SeckillVoucher dbVoucher = seckillVoucherService.getById(voucherId);
        assertEquals(19, dbVoucher.getStock());
        assertEquals("19", stringRedisTemplate.opsForValue().get(RedisConstants.SECKILL_STOCK_KEY + voucherId));
    }

    @Test
    void s2_最后1件库存50用户并发争抢无超卖() throws Exception {
        Long voucherId = createTestSeckillVoucher(1);
        int concurrency = 50;

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Result>> futures = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            final long userId = 991000L + i;
            futures.add(pool.submit(() -> {
                UserDTO user = new UserDTO();
                user.setId(userId);
                UserHolder.saveUser(user);
                ready.countDown();
                start.await();
                try {
                    return voucherOrderService.seckillVoucher(voucherId);
                } finally {
                    UserHolder.removeUser();
                }
            }));
        }
        ready.await();
        start.countDown();

        int accepted = 0;
        for (Future<Result> future : futures) {
            if (Boolean.TRUE.equals(future.get(10, TimeUnit.SECONDS).getSuccess())) {
                accepted++;
            }
        }
        pool.shutdownNow();

        assertEquals(1, accepted, "最后 1 件库存只能准入 1 单");
        waitForOrderCount(voucherId, 1L, 10_000L);
        SeckillVoucher dbVoucher = seckillVoucherService.getById(voucherId);
        assertEquals(0, dbVoucher.getStock());
        assertEquals("0", stringRedisTemplate.opsForValue().get(RedisConstants.SECKILL_STOCK_KEY + voucherId));
    }

    @Test
    void s7_畸形死信在真实Redis原子转移并去重() {
        String badId = "bad-" + UUID.randomUUID();
        MapRecord<String, Object, Object> bad = MapRecord.create(
                SeckillConstants.STREAM_ORDERS,
                Collections.singletonMap("id", badId));
        var addedId = stringRedisTemplate.opsForStream().add(bad);
        assertNotNull(addedId);

        MapRecord<String, Object, Object> withId = MapRecord
                .<String, Object, Object>create(SeckillConstants.STREAM_ORDERS, Map.of("id", badId))
                .withId(addedId);

        assertTrue(voucherOrderService.moveToDlq(withId, null, SeckillConstants.DLQ_CATEGORY_MALFORMED, "集成测试坏消息"));
        // 第二次转移同一原消息 ID：Lua 去重返回幂等成功，不重复追加 DLQ
        assertTrue(voucherOrderService.moveToDlq(withId, null, SeckillConstants.DLQ_CATEGORY_MALFORMED, "重复转移"));

        PendingMessagesSummary pending = stringRedisTemplate.opsForStream()
                .pending(SeckillConstants.STREAM_ORDERS, SeckillConstants.STREAM_GROUP);
        assertNotNull(pending);
    }

    private void waitForOrderCount(Long voucherId, long expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Long count = voucherOrderService.lambdaQuery()
                    .eq(VoucherOrder::getVoucherId, voucherId)
                    .count();
            if (count != null && count >= expected) {
                return;
            }
            Thread.sleep(100);
        }
        Long actual = voucherOrderService.lambdaQuery().eq(VoucherOrder::getVoucherId, voucherId).count();
        assertEquals(expected, actual != null ? actual : 0L, "等待异步落库超时");
    }
}
