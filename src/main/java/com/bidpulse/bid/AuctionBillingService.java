package com.bidpulse.bid;

import com.bidpulse.breaker.BreakerGate;
import com.bidpulse.breaker.BreakerOpenException;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import com.bidpulse.infra.buffer.ExhaustedBuffer;
import com.bidpulse.infra.redis.BudgetService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 二价计费（Vickrey）+ fall-through 引擎。
 *
 * <p>从 {@link BidService} 拆出：负责预算预热、候选扣减循环、二价「次高有效出价」计算、
 * Redis 熔断/冷启动重建，以及把余额不足的广告投递到 {@link ExhaustedBuffer}。
 * 返回结构化的 {@link BillingOutcome}，请求编排与响应拼装留在 {@code BidService}。
 */
@Slf4j
@Service
public class AuctionBillingService {

    /**
     * 二价定价时向后确认「竞争者是否付得起」的最大条数。
     * 窗口内余额用一次只读 {@code MGET} 批量取回，不是逐条 GET。
     */
    private static final int SECOND_PRICE_LOOKAHEAD = 5;

    /** 最低可计费出价（元）：低于 1 分按分向下取整后成交价为 0，不能参与竞价。 */
    private static final BigDecimal MIN_BILLABLE_BID = new BigDecimal("0.01");

    private final BudgetService budgetService;
    private final ExhaustedBuffer exhaustedBuffer;
    private final BreakerGate redisBreaker;
    private final BidPulseProperties props;

    public AuctionBillingService(BudgetService budgetService,
                                 ExhaustedBuffer exhaustedBuffer,
                                 @Qualifier("redisBreakerGate") BreakerGate redisBreaker,
                                 BidPulseProperties props) {
        this.budgetService = budgetService;
        this.exhaustedBuffer = exhaustedBuffer;
        this.redisBreaker = redisBreaker;
        this.props = props;
    }

    /**
     * 计费结果。
     *
     * @param winner         胜出广告；无候选可支付时为 null
     * @param payPrice       成交价
     * @param priceMode      1 二价 / 0 一价 / 2 兜底
     * @param fallbackReason 循环内提前终止的原因；正常走完为 null
     * @param insufficient   余额不足候选数
     * @param freqCapped     频次超限候选数
     * @param billCostMs     计费阶段耗时（ms）
     */
    public record BillingOutcome(Ad winner, BigDecimal payPrice, int priceMode,
                                 String fallbackReason, int insufficient, int freqCapped,
                                 int billCostMs) {
    }

    private record SecondPrice(BigDecimal secondBid, boolean competitive) {
    }

    /**
     * 执行预算预热 + 计费循环。
     *
     * @param requestId 用于日志关联
     * @param userId    请求用户标识（可空；用于实时频次控制）
     * @param matched   按出价降序的候选列表
     * @param deadline  本次竞价总超时截止时刻（{@link System#nanoTime()}）
     * @param trace     决策轨迹构建器（可空）
     */
    public BillingOutcome bill(String requestId, String userId, List<Ad> matched,
                               long deadline, BidTraceBuilder trace) {
        // 检索阶段预算预热：纯 Redis 补齐缺失 budget（spent 可信时）；spent 缺失不查 DB，
        // 交给下方扣减循环的 NEEDS_SEED 在 deadline/DB 超时边界内按账单重建。
        try {
            budgetService.warmBudgets(matched);
            if (trace != null) {
                trace.warmed(matched.size());
            }
        } catch (Exception e) {
            log.warn("预算预热失败（忽略，计费时惰性兜底）requestId={}: {}", requestId, e.getMessage());
        }

        long bStart = System.nanoTime();
        Ad winner = null;
        BigDecimal payPrice = null;
        int priceMode = 1;
        List<Long> exhaustedToMark = new ArrayList<>();
        Map<Long, BigDecimal> balanceCache = new HashMap<>();
        String fallbackReason = null;
        int insufficient = 0;
        int freqCapped = 0;

        for (int i = 0; i < matched.size(); i++) {
            // 整体超时预算耗尽 → 放弃后续计费，兜底收尾
            if (System.nanoTime() > deadline) {
                fallbackReason = "DEADLINE_EXCEEDED";
                break;
            }
            Ad candidate = matched.get(i);
            // 不足 1 分的候选直接跳过，不参与选择与二价计算
            if (!isBillableBid(candidate.getBid())) {
                continue;
            }
            SecondPrice secondPrice;
            try {
                secondPrice = nextPayableBid(matched, i, candidate, deadline, balanceCache);
            } catch (BreakerOpenException e) {
                log.warn("Redis 余额查询熔断短路（未放行），走兜底");
                fallbackReason = "REDIS_UNAVAILABLE";
                if (trace != null) {
                    trace.candidate(candidate.getId(), candidate.getBid(), null, "REDIS_ERROR");
                }
                break;
            }
            if (secondPrice == null) {
                fallbackReason = "DEADLINE_EXCEEDED";
                break;
            }
            // 显式量化到分（向下取整），保证返回价 / 事件金额 / Redis 扣减口径一致
            BigDecimal price = PricingPolicy.secondPrice(
                            candidate.getBid(), secondPrice.secondBid(), props.getMinIncrement())
                    .setScale(2, RoundingMode.DOWN);

            BudgetService.DeductResult result;
            try {
                result = redisBreaker.call(() -> budgetService.deductResult(
                        candidate.getId(), candidate.getDailyBudget(), price, userId));
            } catch (BreakerOpenException e) {
                log.warn("Redis 计费熔断短路（未放行），走兜底");
                fallbackReason = "REDIS_UNAVAILABLE";
                if (trace != null) {
                    trace.candidate(candidate.getId(), candidate.getBid(), price, "REDIS_ERROR");
                }
                break;
            } catch (Exception e) {
                log.warn("Redis 计费失败（超时/异常），跳过剩余候选走兜底: {} - {}",
                        e.getClass().getSimpleName(), e.getMessage());
                fallbackReason = "REDIS_UNAVAILABLE";
                if (trace != null) {
                    trace.candidate(candidate.getId(), candidate.getBid(), price, "REDIS_ERROR");
                }
                break;
            }

            if (result == BudgetService.DeductResult.NEEDS_SEED) {
                if (System.nanoTime() > deadline) {
                    fallbackReason = "DEADLINE_EXCEEDED";
                    if (trace != null) {
                        trace.candidate(candidate.getId(), candidate.getBid(), price, "NEEDS_SEED");
                    }
                    break;
                }
                try {
                    budgetService.seedFromDb(candidate.getId(), candidate.getDailyBudget());
                } catch (Exception e) {
                    log.warn("预算冷启动重建失败（DB 查询/写入异常），跳过剩余候选走兜底 adId={}: {} - {}",
                            candidate.getId(), e.getClass().getSimpleName(), e.getMessage());
                    fallbackReason = "BUDGET_SEED_FAILED";
                    if (trace != null) {
                        trace.candidate(candidate.getId(), candidate.getBid(), price, "NEEDS_SEED");
                    }
                    break;
                }
                try {
                    result = redisBreaker.call(() -> budgetService.deductResult(
                            candidate.getId(), candidate.getDailyBudget(), price, userId));
                } catch (BreakerOpenException e) {
                    log.warn("Redis 计费熔断短路（未放行），走兜底");
                    fallbackReason = "REDIS_UNAVAILABLE";
                    if (trace != null) {
                        trace.candidate(candidate.getId(), candidate.getBid(), price, "REDIS_ERROR");
                    }
                    break;
                } catch (Exception e) {
                    log.warn("Redis 计费失败（重建后重试，超时/异常），走兜底: {} - {}",
                            e.getClass().getSimpleName(), e.getMessage());
                    fallbackReason = "REDIS_UNAVAILABLE";
                    if (trace != null) {
                        trace.candidate(candidate.getId(), candidate.getBid(), price, "REDIS_ERROR");
                    }
                    break;
                }
                if (result == BudgetService.DeductResult.NEEDS_SEED) {
                    log.warn("预算重建后仍无法扣减，跳过剩余候选走兜底 adId={}", candidate.getId());
                    fallbackReason = "BUDGET_SEED_FAILED";
                    if (trace != null) {
                        trace.candidate(candidate.getId(), candidate.getBid(), price, "NEEDS_SEED");
                    }
                    break;
                }
            }

            if (result == BudgetService.DeductResult.SUCCESS) {
                winner = candidate;
                payPrice = price;
                priceMode = secondPrice.competitive() ? 1 : 0;
                break;
            }
            // 只收集「Redis 正常返回余额不足」的候选；频次超限是正常业务结果，不能标成耗尽
            if (result == BudgetService.DeductResult.INSUFFICIENT) {
                insufficient++;
                exhaustedToMark.add(candidate.getId());
                if (trace != null) {
                    trace.candidate(candidate.getId(), candidate.getBid(), price, "INSUFFICIENT");
                }
            } else if (result == BudgetService.DeductResult.FREQ_CAPPED) {
                freqCapped++;
                if (trace != null) {
                    trace.candidate(candidate.getId(), candidate.getBid(), price, "FREQ_CAPPED");
                }
            }
        }

        int billCostMs = ms(bStart, System.nanoTime());
        // 计费相位之外投递余额不足广告，后台批量回写 status=3
        for (Long id : exhaustedToMark) {
            exhaustedBuffer.enqueue(id);
        }
        return new BillingOutcome(winner, payPrice, priceMode, fallbackReason,
                insufficient, freqCapped, billCostMs);
    }

    /**
     * 为胜出候选确定二价的「次高有效出价」。
     *
     * <p>有效出价 = {@code min(候选出价, 当日剩余预算)}；只读余额受总 deadline 与
     * {@code redisBreaker} 约束，其他读取异常退回「采用第一个竞争者出价」的旧语义。
     *
     * @return 二价结果；只读查询已超期时返回 {@code null}
     */
    private SecondPrice nextPayableBid(List<Ad> matched, int winnerIdx, Ad winner,
                                       long deadline, Map<Long, BigDecimal> balanceCache) {
        int last = Math.min(matched.size() - 1, winnerIdx + SECOND_PRICE_LOOKAHEAD);

        List<Ad> toFetch = new ArrayList<>();
        for (int k = winnerIdx + 1; k <= last; k++) {
            Ad competitor = matched.get(k);
            // 二价只考虑可计费出价，避免不足 1 分的竞争者参与定价或余额查询
            if (isBillableBid(competitor.getBid()) && !balanceCache.containsKey(competitor.getId())) {
                toFetch.add(competitor);
            }
        }
        if (!toFetch.isEmpty()) {
            if (System.nanoTime() > deadline) {
                return null;
            }
            try {
                Map<Long, BigDecimal> fetched = redisBreaker.call(
                        () -> budgetService.peekBalances(toFetch));
                balanceCache.putAll(fetched);
            } catch (BreakerOpenException e) {
                throw e;
            } catch (Exception e) {
                log.debug("二价定价：读取竞争者余额失败，按第一个竞争者出价定价: {} - {}",
                        e.getClass().getSimpleName(), e.getMessage());
                for (int k = winnerIdx + 1; k <= last; k++) {
                    BigDecimal bid = matched.get(k).getBid();
                    if (isBillableBid(bid)) {
                        return new SecondPrice(bid, true);
                    }
                }
                return new SecondPrice(winner.getBid(), false);
            }
        }

        BigDecimal best = null;
        for (int k = winnerIdx + 1; k <= last; k++) {
            Ad competitor = matched.get(k);
            BigDecimal bid = competitor.getBid();
            if (!isBillableBid(bid)) {
                continue;
            }
            BigDecimal remain = balanceCache.get(competitor.getId());
            if (remain == null) {
                continue;
            }
            BigDecimal effective = PricingPolicy.effectiveBid(bid, remain);
            if (effective.signum() > 0 && (best == null || effective.compareTo(best) > 0)) {
                best = effective;
            }
        }
        return best == null
                ? new SecondPrice(winner.getBid(), false)
                : new SecondPrice(best, true);
    }

    private static boolean isBillableBid(BigDecimal bid) {
        return bid != null && bid.compareTo(MIN_BILLABLE_BID) >= 0;
    }

    private static int ms(long fromNanos, long toNanos) {
        return (int) ((toNanos - fromNanos) / 1_000_000);
    }
}
