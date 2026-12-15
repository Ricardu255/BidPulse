package com.bidpulse.infra.redis;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.bidpulse.infra.redis.BudgetAmounts.toCents;
import static com.bidpulse.infra.redis.BudgetKeys.DATE_FMT;
import static com.bidpulse.infra.redis.BudgetKeys.budgetKey;
import static com.bidpulse.infra.redis.BudgetKeys.keys;
import static com.bidpulse.infra.redis.BudgetKeys.spentKey;
import static com.bidpulse.infra.redis.BudgetLuaScripts.SEED_SCRIPT;

/**
 * 检索阶段批量预热预算 key。
 *
 * <p><b>安全不变量</b>：绝不单独按「整笔日预算」创建 budget key。缺 spent 时无法知道
 * 当天已经花掉多少，必须先用 {@code billing_event} 当日汇总重建（与扣减路径的
 * {@code NEEDS_SEED} 是同一条恢复规则）；缺 budget 但 spent 还在时由 SEED 脚本按
 * 「日预算 − spent」反推。这样无论 Redis 丢 key、历史版本遗留 budget-only 状态，
 * 还是应用与 Redis 同时重启，都不会把已消耗额度重新放出来。
 *
 * <p>本地 {@code warmedEpochDay} 按天去重；只有本次批量检测/播种全部成功后才把广告记为
 * 已预热，避免 Redis 抖动导致当天不再重试。预热失败不影响正确性，计费阶段 Lua 仍会返回
 * NEEDS_SEED 并走同一套 DB 重建路径。
 */
final class BudgetWarmup {

    private static final int WARMED_CACHE_MAX = 1_000_000;

    /** 批量查询指定广告在指定日期的 billing_event 已消耗（分）。 */
    @FunctionalInterface
    interface SpentLoader {
        Map<Long, Long> loadSpent(List<Long> adIds, LocalDate date);
    }

    private final StringRedisTemplate redis;
    private final BidPulseProperties props;
    private final SpentLoader spentLoader;

    /** 已预热的广告 + 预热日期（epochDay）。 */
    private final Map<Long, Integer> warmedEpochDay = new ConcurrentHashMap<>();

    BudgetWarmup(StringRedisTemplate redis, BidPulseProperties props, SpentLoader spentLoader) {
        this.redis = redis;
        this.props = props;
        this.spentLoader = spentLoader;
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
        long ttl = Math.max(1, props.getBudget().getKeyTtlSeconds());

        // 1) 只做批量读取与缺失检测：一次性取回 budget/spent 两个 key
        List<String> redisKeys = new ArrayList<>(toWarm.size() * 2);
        for (Ad ad : toWarm) {
            redisKeys.add(budgetKey(ad.getId(), date));
            redisKeys.add(spentKey(ad.getId(), date));
        }
        List<String> values = redis.opsForValue().multiGet(redisKeys);
        if (values == null) {
            throw new IllegalStateException("预算预热批量读取无返回");
        }

        List<Ad> needSeed = new ArrayList<>();
        List<Long> needDbSpentIds = new ArrayList<>();
        for (int i = 0; i < toWarm.size(); i++) {
            int base = i * 2;
            String bal = base < values.size() ? values.get(base) : null;
            String spent = base + 1 < values.size() ? values.get(base + 1) : null;
            if (bal == null || spent == null) {
                Ad ad = toWarm.get(i);
                needSeed.add(ad);
                if (spent == null) {
                    needDbSpentIds.add(ad.getId());
                }
            }
        }

        // 2) 缺失状态统一走 SEED 脚本恢复：spent 缺失才查 DB 账单，budget 单独缺失由 spent 反推
        if (!needSeed.isEmpty()) {
            Map<Long, Long> dbSpent = needDbSpentIds.isEmpty()
                    ? Map.of()
                    : spentLoader.loadSpent(needDbSpentIds, todayDate);
            if (dbSpent == null) {
                dbSpent = Map.of();
            }
            for (Ad ad : needSeed) {
                long spentCents = Math.max(0L, dbSpent.getOrDefault(ad.getId(), 0L));
                Long remain = redis.execute(SEED_SCRIPT, keys(ad.getId(), todayDate),
                        String.valueOf(toCents(ad.getDailyBudget())),
                        String.valueOf(spentCents),
                        String.valueOf(ttl));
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
