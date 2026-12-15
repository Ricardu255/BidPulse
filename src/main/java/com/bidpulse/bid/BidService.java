package com.bidpulse.bid;

import com.bidpulse.api.dto.BidRequest;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 竞价主链路编排器。
 *
 * <p>链路：候选检索（{@link CandidateRetriever}）→ 二价计费（{@link AuctionBillingService}）
 * → 响应/兜底拼装 → 旁路记录（{@link BidEventRecorder}）。
 *
 * <p><b>职责边界</b>：本类只负责请求级编排、超时预算与结果拼装；检索缓存/熔断、
 * 预算扣减/二价定价、Outbox/明细记录分别由上述协作者承载。
 */
@Slf4j
@Service
public class BidService {

    private final BidPulseProperties props;
    private final FallbackAdProvider fallbackAdProvider;
    private final CandidateRetriever candidateRetriever;
    private final AuctionBillingService billingService;
    private final BidEventRecorder eventRecorder;

    public BidService(BidPulseProperties props,
                      FallbackAdProvider fallbackAdProvider,
                      CandidateRetriever candidateRetriever,
                      AuctionBillingService billingService,
                      BidEventRecorder eventRecorder) {
        this.props = props;
        this.fallbackAdProvider = fallbackAdProvider;
        this.candidateRetriever = candidateRetriever;
        this.billingService = billingService;
        this.eventRecorder = eventRecorder;
    }

    /**
     * 执行一次竞价。任何「不该打 / 打失败 / 超时 / 预算耗尽」都统一收敛到兜底广告。
     */
    public BidRequest.Result bid(BidRequest req) {
        return bid(req, false);
    }

    /**
     * 执行一次竞价。
     *
     * @param captureTrace 是否采集决策轨迹。只有控制台入口传 true。
     */
    public BidRequest.Result bid(BidRequest req, boolean captureTrace) {
        String requestId = UUID.randomUUID().toString().replace("-", "");
        long startNanos = System.nanoTime();
        long deadline = startNanos + props.getTimeout().getTotalMs() * 1_000_000L;
        int candidateCostMs = 0;
        int billCostMs = 0;
        BidTraceBuilder trace = captureTrace ? new BidTraceBuilder(requestId) : null;

        // 强制兜底（演示/复现开关）
        if (props.getFallback().isForce()) {
            BidRequest.Result r = buildFallback(requestId);
            int total = ms(startNanos, System.nanoTime());
            finishFallbackTrace(trace, r, total, "FORCE", 0);
            eventRecorder.emit(requestId, req, r, total, 0, 0);
            return r;
        }

        // ① 候选检索
        long cStart = System.nanoTime();
        List<Ad> candidates = candidateRetriever.retrieve(req);
        candidateCostMs = ms(cStart, System.nanoTime());
        if (candidates == null) {
            BidRequest.Result r = buildFallback(requestId);
            int total = ms(startNanos, System.nanoTime());
            if (trace != null) {
                trace.retrieveFailed(candidateCostMs);
            }
            finishFallbackTrace(trace, r, total, "DB_UNAVAILABLE", 0);
            eventRecorder.emit(requestId, req, r, total, candidateCostMs, 0);
            return r;
        }
        if (trace != null) {
            trace.retrieved(candidates.size(), candidateCostMs);
        }

        // ② 定向过滤已在 SQL 完成，这里仅作拷贝占位
        List<Ad> matched = new ArrayList<>(candidates);
        if (trace != null) {
            trace.matched(matched.size());
        }
        if (matched.isEmpty()) {
            BidRequest.Result r = buildFallback(requestId);
            int total = ms(startNanos, System.nanoTime());
            finishFallbackTrace(trace, r, total, "NO_CANDIDATE", 0);
            eventRecorder.emit(requestId, req, r, total, candidateCostMs, 0);
            return r;
        }

        // ③ 二价计费 + fall-through
        AuctionBillingService.BillingOutcome outcome =
                billingService.bill(requestId, req.getUserId(), matched, deadline, trace);
        billCostMs = outcome.billCostMs();

        if (outcome.winner() == null) {
            BidRequest.Result r = buildFallback(requestId);
            int total = ms(startNanos, System.nanoTime());
            String reason = outcome.fallbackReason();
            if (reason == null) {
                if (outcome.insufficient() > 0 && outcome.freqCapped() > 0) {
                    reason = "BUDGET_AND_FREQ_EXHAUSTED";
                } else if (outcome.insufficient() > 0) {
                    reason = "BUDGET_EXHAUSTED";
                } else if (outcome.freqCapped() > 0) {
                    reason = "FREQ_CAPPED";
                } else {
                    reason = "NO_PAYABLE_CANDIDATE";
                }
            }
            finishFallbackTrace(trace, r, total, reason, billCostMs);
            eventRecorder.emit(requestId, req, r, total, candidateCostMs, billCostMs);
            return r;
        }

        BidRequest.Result r = buildResult(requestId, candidates, matched,
                outcome.winner(), outcome.payPrice(), outcome.priceMode());
        int total = ms(startNanos, System.nanoTime());
        if (trace != null) {
            trace.won(outcome.winner().getId(), outcome.winner().getBid(),
                    outcome.payPrice(), outcome.priceMode(), billCostMs);
            r.setTrace(trace.build(total));
        }
        eventRecorder.emit(requestId, req, r, total, candidateCostMs, billCostMs);
        return r;
    }

    /** 统一收尾「没成交」的轨迹：兜底广告记 FALLBACK，兜底关闭时记 EMPTY。 */
    private void finishFallbackTrace(BidTraceBuilder trace, BidRequest.Result r,
                                     int totalMs, String reason, int billMs) {
        if (trace == null) {
            return;
        }
        if (Boolean.TRUE.equals(r.getFallback())) {
            trace.fallback(reason, billMs);
        } else {
            trace.empty(reason, billMs);
        }
        r.setTrace(trace.build(totalMs));
    }

    private static int ms(long fromNanos, long toNanos) {
        return (int) ((toNanos - fromNanos) / 1_000_000);
    }

    /** 兜底广告出口：Redis 优先，失败回退静态常量。hasAd=1、fallback=true、不计二价。 */
    private BidRequest.Result buildFallback(String requestId) {
        if (!fallbackAdProvider.enabled()) {
            BidRequest.Result empty = new BidRequest.Result();
            empty.setRequestId(requestId);
            empty.setHasAd(false);
            empty.setFallback(false);
            empty.setPriceMode(2);
            empty.setCandidateCnt(0);
            empty.setMatchCnt(0);
            empty.setTopCandidates(List.of());
            return empty;
        }
        Ad ad = fallbackAdProvider.current();
        BidRequest.Result r = new BidRequest.Result();
        r.setRequestId(requestId);
        r.setHasAd(true);
        r.setFallback(true);
        r.setPriceMode(2);          // 2 = 兜底，区别于 0 一价 / 1 二价
        r.setPayPrice(null);        // 兜底不计费
        r.setCandidateCnt(0);
        r.setMatchCnt(0);
        r.setTopCandidates(List.of());

        BidRequest.AdInfo info = new BidRequest.AdInfo();
        info.setAdId(ad.getId());
        info.setAdvertiserId(ad.getAdvertiserId());
        info.setTitle(ad.getTitle());
        info.setCategoryCode(ad.getCategoryCode());
        info.setBid(ad.getBid());
        r.setWinner(info);
        return r;
    }

    private BidRequest.Result buildResult(String requestId, List<Ad> candidates,
                                          List<Ad> matched, Ad winner, BigDecimal payPrice,
                                          int priceMode) {
        BidRequest.Result r = new BidRequest.Result();
        r.setRequestId(requestId);
        r.setHasAd(winner != null);
        r.setFallback(false);
        r.setCandidateCnt(candidates.size());
        r.setMatchCnt(matched.size());
        r.setPriceMode(priceMode);
        r.setPayPrice(payPrice);

        if (winner != null) {
            r.setWinner(toAdInfo(winner));
        }

        // 出价前 N 条，演示时展示「为什么是它赢」
        int topN = Math.min(10, matched.size());
        List<BidRequest.AdInfo> tops = new ArrayList<>(topN);
        for (int i = 0; i < topN; i++) {
            tops.add(toAdInfo(matched.get(i)));
        }
        r.setTopCandidates(tops);
        return r;
    }

    private static BidRequest.AdInfo toAdInfo(Ad ad) {
        BidRequest.AdInfo info = new BidRequest.AdInfo();
        info.setAdId(ad.getId());
        info.setAdvertiserId(ad.getAdvertiserId());
        info.setTitle(ad.getTitle());
        info.setCategoryCode(ad.getCategoryCode());
        info.setBid(ad.getBid());
        return info;
    }
}
