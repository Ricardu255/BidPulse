package com.bidpulse.bid;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 候选检索读缓存：定向签名 → 候选列表（吸收自 zhiguang 的 Feed 三级缓存设计，
 * 取其「TTL 抖动 + single-flight + 写后失效」三板斧中最贴合本域的三件）。
 *
 * <p><b>为什么只缓存这一层</b>：/bid 的 DB 热点就是 findCandidates 这一条 SQL；
 * 预算/频次在 Redis、计费是纯函数，都不需要缓存。缓存键 = 定向签名
 * （region/age/gender/category/limit），命中的请求完全跳过 DB。
 *
 * <p><b>三板斧分别解决什么</b>：
 * <ul>
 *   <li><b>TTL 确定性抖动</b>：实际 TTL = 基准 × (100%~130%)，由缓存键哈希决定——
 *       同一键的 TTL 恒定（便于推理），不同键的 TTL 错开，防止同一时刻大面积过期雪崩；</li>
 *   <li><b>single-flight</b>：同一签名并发 miss 时只放一个请求回源 DB，其余等它写回缓存，
 *       防击穿惊群。锁在 finally 里释放——异常路径绝不残留失效锁；</li>
 *   <li><b>写后失效</b>：管理端增删改广告在<b>事务 afterCommit</b> 全量失效。
 *       提交前检索读到的仍是旧缓存/旧 DB（未提交数据对其它事务不可见），
 *       提交后失效保证下一个请求必然回源新数据。</li>
 * </ul>
 *
 * <p><b>两个有意的「不缓存失效」</b>（诚实标注）：
 * <ul>
 *   <li>耗尽状态（status 1→3）不触发失效：ExhaustedBuffer 每 50ms 可能批量回写，
 *       全量失效会把缓存打空变成「永远 miss」。3s TTL 内过期广告最多多走一次
 *       Lua 扣减失败 fall-through——正确性由 Redis Lua 保证，缓存只影响检索效率；</li>
 *   <li>日复位任务（status 3→1）做一次全量失效：每天 00:05 一次，成本可忽略，
 *       让恢复投放的广告立刻可被检索。</li>
 * </ul>
 *
 * <p><b>失败不缓存</b>：loader 抛出的任何异常（熔断短路/SQL 超时/DB 异常）直接上抛给
 * 调用方走兜底，Caffeine 不会缓存异常结果——坏结果绝不进缓存。
 */
@Slf4j
@Component
public class AdCandidateCache {

    /** 缓存名（Micrometer 指标前缀） */
    static final String CACHE_NAME = "ad-candidates";

    private final BidPulseProperties props;
    private final Cache<String, List<Ad>> cache;
    /** single-flight 锁表：签名 → 监视器对象 */
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();
    /**
     * 写缓存/失效护栏：串行化「比较版本 + 写回」与 invalidateAll，杜绝
     * 「loader 读到旧数据 → 管理端提交并清缓存 → loader 把旧数据写回」的竞态。
     */
    private final Object writeLock = new Object();
    /** 失效代数：每次全量失效递增；加载前捕获，写回前再次核对。 */
    private final AtomicLong generation = new AtomicLong();

    public AdCandidateCache(BidPulseProperties props, MeterRegistry meterRegistry) {
        this.props = props;
        long ttl = props.getBid().getCandidateCache().getTtlMs();
        this.cache = Caffeine.newBuilder()
                .maximumSize(500)
                // Caffeine 不支持每条目独立 TTL 常规配置；用 Expiry 按键哈希做确定性抖动：
                // 同一键 TTL 恒定、不同键错开 100%~130%，防雪崩且便于推理。
                .expireAfter(new Expiry<String, List<Ad>>() {
                    @Override
                    public long expireAfterCreate(String key, List<Ad> value, long now) {
                        return jitteredTtl(key, ttl) * 1_000_000L; // 纳秒
                    }
                    @Override
                    public long expireAfterUpdate(String key, List<Ad> value, long now, long currentDuration) {
                        return jitteredTtl(key, ttl) * 1_000_000L;
                    }
                    @Override
                    public long expireAfterRead(String key, List<Ad> value, long now, long currentDuration) {
                        return currentDuration; // 读不续期：TTL 语义保持「写后固定过期」
                    }
                })
                .recordStats()
                .build();
        // 接入 Micrometer：hit/miss/eviction/load 指标随 /actuator/prometheus 暴露
        CaffeineCacheMetrics.monitor(meterRegistry, cache, CACHE_NAME);
    }

    /**
     * 按缓存键的哈希做确定性 TTL 抖动：100% ~ 130%。
     * 用键哈希而不是随机数，保证同一键每次写入的 TTL 一致（结果可推理、测试可断言）。
     */
    static long jitteredTtl(String key, long baseTtlMs) {
        int h = (key == null ? 0 : key.hashCode());
        int spread = Math.abs(h % 31); // 0~30
        return baseTtlMs * (100 + spread) / 100;
    }

    /**
     * 请求维度归一化：null / 空串（含纯空白）统一收敛为 null。
     *
     * <p>缓存键与回源 SQL <b>必须共用这一份归一化结果</b>：MyBatis 的
     * {@code <if test="categoryCode != null">} 只把 null 当作「未传」，空串会被当成
     * {@code category_code = ''} 过滤条件；若缓存键把空串归一成 '-'、SQL 却收到空串，
     * 两种请求就会错误复用同一份缓存。
     */
    static String normalize(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * 组装缓存键：定向签名。
     * null 维度归一成 '-'，保证「没传」与「传空串」命中同一份缓存。
     */
    public static String key(String region, String ageBucket, String gender,
                             String categoryCode, int limit) {
        return dash(region) + "|"
                + dash(ageBucket) + "|"
                + dash(gender) + "|"
                + dash(categoryCode) + "|"
                + limit;
    }

    private static String dash(String value) {
        String normalized = normalize(value);
        return normalized == null ? "-" : normalized;
    }

    /**
     * 读候选：命中直接返回（µs 级）；miss 时 single-flight 回源 DB 并写回缓存。
     *
     * @param loader DB 回源函数；抛出的异常原样上抛（熔断/超时语义由调用方定义），结果不缓存
     * @return 候选列表（不可变）；绝不返回 null
     */
    public List<Ad> get(String key, Supplier<List<Ad>> loader) {
        if (!props.getBid().getCandidateCache().isEnabled()) {
            // A/B 对照：关闭时直读 DB，保持 M1 基线行为
            List<Ad> fresh = loader.get();
            return fresh == null ? List.of() : List.copyOf(fresh);
        }

        List<Ad> cached = cache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        // single-flight：同一签名并发 miss 只放一个请求回源，其余等待后重查缓存
        Object lock = singleFlight.computeIfAbsent(key, k -> new Object());
        try {
            synchronized (lock) {
                cached = cache.getIfPresent(key);
                if (cached != null) {
                    return cached;
                }
                long gen = generation.get();
                List<Ad> loaded = loader.get();
                List<Ad> value = loaded == null ? List.of() : List.copyOf(loaded);
                synchronized (writeLock) {
                    // 加载期间发生过失效：结果可能是旧数据，宁可不缓存也不污染后续请求
                    if (generation.get() == gen) {
                        cache.put(key, value);
                    } else {
                        log.debug("候选缓存加载期间发生失效，跳过写回 key={}", key);
                    }
                }
                return value;
            }
        } finally {
            // finally 释放：回源抛异常（熔断/超时）也绝不残留失效锁
            singleFlight.remove(key, lock);
        }
    }

    /** 管理端写路径 / 日复位后的全量失效（afterCommit 调用；无事务上下文时直接失效） */
    public void invalidateAll() {
        synchronized (writeLock) {
            generation.incrementAndGet();
            cache.invalidateAll();
        }
        log.debug("候选缓存已全量失效");
    }

    /** 暴露给控制台/观测的快照统计 */
    public CacheStats stats() {
        return cache.stats();
    }

    /** 当前缓存键数量（观测用） */
    public long estimatedSize() {
        return cache.estimatedSize();
    }
}
