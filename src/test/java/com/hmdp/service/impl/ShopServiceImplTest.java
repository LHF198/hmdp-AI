package com.hmdp.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisConstants;

/**
 * ShopServiceImpl 单元测试：覆盖互斥缓存委托、事务提交后删缓存/更新 GEO 与删缓存重试边界。
 */
class ShopServiceImplTest {

    @AfterEach
    void clearTransactionSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private ShopServiceImpl createService(StringRedisTemplate redisTemplate, CacheClient cacheClient) {
        ShopServiceImpl service = spy(new ShopServiceImpl());
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "cacheClient", cacheClient);
        return service;
    }

    @Test
    void queryById_委托CacheClient互斥模式() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        CacheClient cacheClient = mock(CacheClient.class);
        ShopServiceImpl service = createService(redisTemplate, cacheClient);
        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("103茶餐厅");
        when(cacheClient.queryWithMutex(eq(RedisConstants.CACHE_SHOP_KEY), eq(1L), eq(Shop.class),
                any(), eq(RedisConstants.CACHE_SHOP_TTL), eq(TimeUnit.MINUTES)))
                .thenReturn(shop);

        Result result = service.queryById(1L);

        assertTrue(result.getSuccess());
        assertEquals("103茶餐厅", ((Shop) result.getData()).getName());
    }

    @Test
    @SuppressWarnings("unchecked")
    void update_事务提交前不删缓存_提交后删缓存并清理旧类型GEO() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        CacheClient cacheClient = mock(CacheClient.class);
        ShopServiceImpl service = createService(redisTemplate, cacheClient);

        Shop oldShop = new Shop();
        oldShop.setId(1L);
        oldShop.setTypeId(1L);
        doReturn(oldShop).when(service).getById(1L);
        doReturn(true).when(service).updateById(any(Shop.class));

        Shop updated = new Shop();
        updated.setId(1L);
        updated.setTypeId(2L);
        updated.setX(120.15);
        updated.setY(30.33);

        TransactionSynchronizationManager.initSynchronization();
        Result result = service.update(updated);
        assertTrue(result.getSuccess());

        // 事务未提交（如回滚路径），缓存和 GEO 不应提前失效/变更
        verify(redisTemplate, never()).delete(anyString());
        verify(geoOps, never()).add(anyString(), any(Point.class), anyString());

        // 模拟事务提交触发 afterCommit
        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        syncs.forEach(TransactionSynchronization::afterCommit);

        verify(redisTemplate).delete(RedisConstants.CACHE_SHOP_KEY + 1L);
        verify(geoOps).remove(RedisConstants.SHOP_GEO_KEY + 1L, "1");
        verify(geoOps).add(RedisConstants.SHOP_GEO_KEY + 2L, new Point(120.15, 30.33), "1");
    }

    @Test
    void update_删缓存连续失败3次时降级不抛异常() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + 1L))
                .thenThrow(new RuntimeException("redis down"));
        CacheClient cacheClient = mock(CacheClient.class);
        ShopServiceImpl service = createService(redisTemplate, cacheClient);

        Shop oldShop = new Shop();
        oldShop.setId(1L);
        oldShop.setTypeId(1L);
        doReturn(oldShop).when(service).getById(1L);
        doReturn(true).when(service).updateById(any(Shop.class));

        Shop updated = new Shop();
        updated.setId(1L);
        Result result = service.update(updated);

        assertTrue(result.getSuccess());
        verify(redisTemplate, times(3)).delete(RedisConstants.CACHE_SHOP_KEY + 1L);
    }
}
