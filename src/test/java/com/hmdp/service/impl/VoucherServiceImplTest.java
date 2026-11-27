package com.hmdp.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.utils.RedisConstants;

/**
 * VoucherServiceImpl 单元测试：覆盖启动预热 S9 边界（库存缺失补写、已有库存不覆盖、下单集合恢复与时间窗口刷新）。
 */
class VoucherServiceImplTest {

    @BeforeAll
    static void initMybatisTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                VoucherOrder.class);
    }

    private VoucherServiceImpl service;
    private ISeckillVoucherService seckillVoucherService;
    private StringRedisTemplate stringRedisTemplate;
    private ValueOperations<String, String> valueOps;
    private SetOperations<String, String> setOps;
    private VoucherOrderMapper voucherOrderMapper;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new VoucherServiceImpl();
        seckillVoucherService = mock(ISeckillVoucherService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        setOps = mock(SetOperations.class);
        voucherOrderMapper = mock(VoucherOrderMapper.class);

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(stringRedisTemplate.opsForSet()).thenReturn(setOps);

        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "voucherOrderMapper", voucherOrderMapper);
    }

    @Test
    void initSeckillCache_库存与下单集合缺失时从DB恢复_已有库存不覆盖() {
        SeckillVoucher missingStock = new SeckillVoucher();
        missingStock.setVoucherId(10L);
        missingStock.setStock(50);
        missingStock.setBeginTime(LocalDateTime.now().minusHours(1));
        missingStock.setEndTime(LocalDateTime.now().plusHours(1));

        SeckillVoucher existingStock = new SeckillVoucher();
        existingStock.setVoucherId(11L);
        existingStock.setStock(100);
        existingStock.setBeginTime(LocalDateTime.now().minusHours(1));
        existingStock.setEndTime(LocalDateTime.now().plusHours(1));

        when(seckillVoucherService.list()).thenReturn(List.of(missingStock, existingStock));

        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_STOCK_KEY + 10L)).thenReturn(false);
        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_ORDER_KEY + 10L)).thenReturn(false);
        when(voucherOrderMapper.selectObjs(any())).thenReturn(List.of(1001L, 1002L));

        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_STOCK_KEY + 11L)).thenReturn(true);
        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_ORDER_KEY + 11L)).thenReturn(true);

        service.initSeckillCache();

        // 10L 缺失库存与集合：补写库存和已下单集合
        verify(valueOps).set(RedisConstants.SECKILL_STOCK_KEY + 10L, "50");
        verify(setOps).add(RedisConstants.SECKILL_ORDER_KEY + 10L, "1001", "1002");

        // 11L 已存在库存与集合：不覆盖，保留已扣减进度
        verify(valueOps, never()).set(eq(RedisConstants.SECKILL_STOCK_KEY + 11L), anyString());
        verify(setOps, never()).add(eq(RedisConstants.SECKILL_ORDER_KEY + 11L), any(String[].class));

        // 时间窗口无条件刷新
        verify(valueOps).set(eq(RedisConstants.SECKILL_BEGIN_KEY + 10L), anyString());
        verify(valueOps).set(eq(RedisConstants.SECKILL_END_KEY + 10L), anyString());
        verify(valueOps).set(eq(RedisConstants.SECKILL_BEGIN_KEY + 11L), anyString());
        verify(valueOps).set(eq(RedisConstants.SECKILL_END_KEY + 11L), anyString());
    }
}
