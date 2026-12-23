package com.bidpulse.infra.redis;

import com.bidpulse.entity.Ad;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.bidpulse.infra.redis.BudgetKeys.DATE_FMT;
import static com.bidpulse.infra.redis.BudgetKeys.budgetKey;
import static com.bidpulse.infra.redis.BudgetKeys.spentKey;

/**
 * 检索阶段批量预热预算 key（纯 Redis，不访问 DB）。
 *
 * <p><b>安全不变量</b>：绝不单独按「整笔日预算」创建 budget key。
 * <ul>
 *   <li>spent 存在但 budget 缺失：由 SEED 脚本按「日预算 − spent」反推，
 *       补 key 不丢已消耗额度；以负数哨兵传入，若 spent 在竞态中先消失则放弃写入；</li>
 *   <li>spent 缺失（双 key 丢失或遗留 budget-only）：预热不做任何写入，
 *       交给扣减路径的 {@code NEEDS_SEED} 在 billing deadline 内按 DB 账单重建——
 *       既保证正确性，也避免在热路径检索阶段引入 DB 查询。</li>
 * </ul>
 *
 * <p>本地 {@code warmedEpochDay} 按天去重，避免每个请求对同一批候选重复 MGET；
 * 只有本次批量读取/补齐全部成功后才记为已预热，Redis 抖动时下次请求会重试。
 */
final class BudgetWarmup {

    private static final int WARMED_CACHE_MAX = 1_000_000;

    /** 统一走 BudgetService 的 SEED_SCRIPT 播种入口。 */
    @FunctionalInterface
    interface Seeder {
        Long seed(Long adId, BigDecimal dailyBudget, long spentCents, LocalDate date);
    }

    private final StringRedisTemplate redis;
    private final Seeder seeder;

    /** 已预热的广告 + 预热日期（epochDay）。 */
    private final Map<Long, Integer> warmedEpochDay = new ConcurrentHashMap<>();

    BudgetWarmup(StringRedisTemplate redis, Seeder seeder) {
        this.redis = redis;
        this.seeder = seeder;
    }

    public void warm(List<Ad> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        LocalDate todayDate = LocalDate.now();
        int today = (int) todayDate.toEpochDay();

        if (warmedEpochDay.size() > WARMED_CACHE_MAX) {
            warmedEpochDay.clear();
        }

        List<Ad> toWarm = new ArrayList<>(candidates.size());
        for (Ad ad : candidates) {
            if (ad == null || ad.getId() == null || ad.getDailyBudget() == null) {
                continue;
            }
            Integer warmedDay = warmedEpochDay.get(ad.getId());
            if (!Integer.valueOf(today).equals(warmedDay)) {
                toWarm.add(ad);
            }
        }
        if (toWarm.isEmpty()) {
            return;
        }

        String date = todayDate.format(DATE_FMT);

        // 一次性取回 budget/spent 两个 key，仅检测、不查 DB
        List<String> redisKeys = new ArrayList<>(toWarm.size() * 2);
        for (Ad ad : toWarm) {
            redisKeys.add(budgetKey(ad.getId(), date));
            redisKeys.add(spentKey(ad.getId(), date));
        }
        List<String> values = redis.opsForValue().multiGet(redisKeys);
        if (values == null) {
            throw new IllegalStateException("预算预热批量读取无返回");
        }

        for (int i = 0; i < toWarm.size(); i++) {
            int base = i * 2;
            String bal = base < values.size() ? values.get(base) : null;
            String spent = base + 1 < values.size() ? values.get(base + 1) : null;
            // 仅修复「spent 可信、budget 缺失」；spent 缺失时不写入，交给扣减路径 NEEDS_SEED。
            // 传入负数哨兵：MGET 后 spent 若在播种前恰好丢失，脚本放弃写入而不是按 0 播种。
            if (bal == null && spent != null) {
                Ad ad = toWarm.get(i);
                Long remain = seeder.seed(ad.getId(), ad.getDailyBudget(), -1L, todayDate);
                if (remain == null) {
                    throw new IllegalStateException("预算预热播种无返回 adId=" + ad.getId());
                }
            }
        }

        for (Ad ad : toWarm) {
            warmedEpochDay.put(ad.getId(), today);
        }
    }
}
