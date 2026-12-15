package com.bidpulse.bid;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 候选缓存的语义测试：TTL 抖动确定性、single-flight 防击穿、
 * 管理端失效、失败不缓存、关闭开关时直读 DB。
 */
class AdCandidateCacheTest {

    private BidPulseProperties props;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        props = new BidPulseProperties();
        meterRegistry = new SimpleMeterRegistry();
    }

    private Ad ad(long id) {
        Ad ad = new Ad();
        ad.setId(id);
        ad.setBid(new java.math.BigDecimal("1.50"));
        return ad;
    }

    @Test
    @DisplayName("同一键第二次读取命中缓存，loader 只执行一次")
    void secondReadHitsCache() {
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        AtomicInteger loads = new AtomicInteger();

        List<Ad> first = cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(1));
        });
        List<Ad> second = cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(99));
        });

        assertEquals(1, loads.get());
        assertEquals(1L, first.get(0).getId());
        assertSame(first, second); // 同一份不可变缓存实例
    }

    @Test
    @DisplayName("并发 miss 同键只回源一次（single-flight 防击穿）")
    void concurrentMissLoadsOnce() throws Exception {
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<List<Ad>> loaded = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<List<Ad>>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    ready.await();
                    return cache.get("hot-key", () -> {
                        loads.incrementAndGet();
                        try {
                            // loader 慢一点，让并发请求都挤进 single-flight
                            Thread.sleep(100);
                        } catch (InterruptedException ignored) {
                        }
                        List<Ad> value = List.of(ad(1));
                        loaded.set(value);
                        return value;
                    });
                }));
            }
            ready.countDown();
            for (var f : futures) {
                assertNotNull(f.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loads.get(), "single-flight 应保证同一签名只回源一次");
            assertEquals(1L, loaded.get().get(0).getId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("invalidateAll 后重新回源（管理端写后失效语义）")
    void invalidateForcesReload() {
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        AtomicInteger loads = new AtomicInteger();

        cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(1));
        });
        cache.invalidateAll();
        List<Ad> reloaded = cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(2));
        });

        assertEquals(2, loads.get());
        assertEquals(2L, reloaded.get(0).getId());
    }

    @Test
    @DisplayName("loader 抛异常直接上抛，结果绝不写入缓存")
    void loaderFailureIsNotCached() {
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        AtomicInteger loads = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> cache.get("k", () -> {
            loads.incrementAndGet();
            throw new IllegalStateException("db down");
        }));
        // 失败后下一次调用仍会回源（失败不缓存）
        assertEquals(1L, cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(1));
        }).get(0).getId());
        assertEquals(2, loads.get());
    }

    @Test
    @DisplayName("关闭开关时直读 DB（M1 基线 A/B 对照）")
    void disabledPassesThrough() {
        props.getBid().getCandidateCache().setEnabled(false);
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        AtomicInteger loads = new AtomicInteger();

        cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(1));
        });
        cache.get("k", () -> {
            loads.incrementAndGet();
            return List.of(ad(2));
        });

        assertEquals(2, loads.get(), "关闭缓存时每次都直读 DB");
    }

    @Test
    @DisplayName("TTL 抖动由键哈希确定性决定（100%~130%），同一键恒定")
    void ttlJitterIsDeterministic() {
        long base = 3000;
        for (int i = 0; i < 20; i++) {
            String key = "key-" + i;
            long ttl = AdCandidateCache.jitteredTtl(key, base);
            assertTrue(ttl >= base && ttl <= base * 130 / 100,
                    "TTL 应在 100%~130% 之间: " + ttl);
            assertEquals(ttl, AdCandidateCache.jitteredTtl(key, base),
                    "同一键的抖动必须恒定（便于推理与测试）");
        }
        // 至少存在两个键抖动不同（否则抖动没有生效）
        boolean differs = false;
        for (int i = 1; i < 20; i++) {
            if (AdCandidateCache.jitteredTtl("key-" + i, base)
                    != AdCandidateCache.jitteredTtl("key-0", base)) {
                differs = true;
            }
        }
        assertTrue(differs, "不同键应有不同的抖动值（防雪崩）");
    }

    @Test
    @DisplayName("缓存键把 null 维度归一成 '-'，等价请求命中同一份缓存")
    void cacheKeyNormalizesNulls() {
        assertEquals(AdCandidateCache.key(null, null, null, null, 50),
                AdCandidateCache.key("", null, "", "", 50));
        assertEquals("CN|25-30|male|game|50",
                AdCandidateCache.key("CN", "25-30", "male", "game", 50));
    }

    @Test
    @DisplayName("请求维度归一化：null 与空白统一为 null，供缓存键与 SQL 共用")
    void normalizeBlankToNull() {
        assertEquals(null, AdCandidateCache.normalize(null));
        assertEquals(null, AdCandidateCache.normalize(""));
        assertEquals(null, AdCandidateCache.normalize("   "));
        assertEquals("game", AdCandidateCache.normalize("game"));
    }

    @Test
    @DisplayName("加载期间发生 invalidateAll：旧查询结果不会写回缓存")
    void invalidationDuringLoadDoesNotCacheStaleResult() throws Exception {
        AdCandidateCache cache = new AdCandidateCache(props, meterRegistry);
        CountDownLatch loaderStarted = new CountDownLatch(1);
        CountDownLatch allowReturn = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<List<Ad>> inFlight = pool.submit(() -> cache.get("k", () -> {
                loaderStarted.countDown();
                try {
                    assertTrue(allowReturn.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(ad(1)); // 旧数据
            }));

            assertTrue(loaderStarted.await(5, TimeUnit.SECONDS), "loader 应已开始");
            cache.invalidateAll();       // 模拟管理端提交后清缓存
            allowReturn.countDown();
            assertEquals(1L, inFlight.get(5, TimeUnit.SECONDS).get(0).getId());

            AtomicInteger loads = new AtomicInteger();
            List<Ad> fresh = cache.get("k", () -> {
                loads.incrementAndGet();
                return List.of(ad(2));
            });
            assertEquals(1, loads.get(), "失效期间加载的旧结果不得污染缓存，下一次读取应回源");
            assertEquals(2L, fresh.get(0).getId());
        } finally {
            pool.shutdownNow();
        }
    }
}
