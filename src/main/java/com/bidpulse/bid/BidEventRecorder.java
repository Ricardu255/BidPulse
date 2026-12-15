package com.bidpulse.bid;

import com.bidpulse.api.dto.BidRequest;
import com.bidpulse.entity.BidLog;
import com.bidpulse.event.BidEvent;
import com.bidpulse.infra.buffer.BidDetailBuffer;
import com.bidpulse.infra.buffer.BidEventOutboxBuffer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 竞价旁路记录器：把一次竞价结果同时写入计费事件 Outbox（不可丢）与竞价明细缓冲（可丢）。
 *
 * <p>从 {@link BidService} 拆出，让主链路编排不直接关心 Event/BidLog 字段拼装、
 * 序列化异常隔离与缓冲入队细节；任何失败都只记日志，绝不影响竞价返回。
 */
@Slf4j
@Component
public class BidEventRecorder {

    private final BidEventOutboxBuffer bidEventOutboxBuffer;
    private final BidDetailBuffer bidDetailBuffer;
    private final ObjectMapper objectMapper;

    public BidEventRecorder(BidEventOutboxBuffer bidEventOutboxBuffer,
                            BidDetailBuffer bidDetailBuffer,
                            ObjectMapper objectMapper) {
        this.bidEventOutboxBuffer = bidEventOutboxBuffer;
        this.bidDetailBuffer = bidDetailBuffer;
        this.objectMapper = objectMapper;
    }

    /**
     * 主链路每个 return 前调用一次：先写计费事件 Outbox，再投递竞价明细。
     *
     * @param costMs          整条链路总耗时（ms）
     * @param candidateCostMs 候选检索耗时（ms）
     * @param billCostMs      计费耗时（ms）
     */
    public void emit(String requestId, BidRequest req, BidRequest.Result r,
                     int costMs, int candidateCostMs, int billCostMs) {
        recordBidEvent(requestId, req.getRegion(), req.getUserId(), r);
        recordDetail(requestId, req, r, costMs, candidateCostMs, billCostMs);
    }

    /** 构造竞价事件并写入 Outbox 缓冲；失败只记日志，绝不抛给主链路。 */
    private void recordBidEvent(String requestId, String region, String userId, BidRequest.Result r) {
        try {
            BidEvent e = BidEvent.builder()
                    .eventId(UUID.randomUUID().toString().replace("-", ""))
                    .requestId(requestId)
                    .ts(System.currentTimeMillis())
                    .region(region)
                    .userId(userId)
                    .adId(r.getWinner() != null ? r.getWinner().getAdId() : null)
                    .advertiserId(r.getWinner() != null ? r.getWinner().getAdvertiserId() : null)
                    .winBid(r.getWinner() != null ? r.getWinner().getBid() : null)
                    .payPrice(r.getPayPrice())
                    .fallback(Boolean.TRUE.equals(r.getFallback()))
                    .hasAd(Boolean.TRUE.equals(r.getHasAd()))
                    .priceMode(r.getPriceMode() == null ? 0 : r.getPriceMode())
                    .build();
            bidEventOutboxBuffer.enqueue(e);
        } catch (Exception ex) {
            log.warn("发布竞价事件失败（忽略，不影响竞价返回）requestId={}: {}", requestId, ex.getMessage());
        }
    }

    /** 竞价明细入本地有界队列；构造/入队失败只记日志。 */
    private void recordDetail(String requestId, BidRequest req, BidRequest.Result r,
                              int costMs, int candidateCostMs, int billCostMs) {
        try {
            BidLog detail = new BidLog();
            detail.setRequestId(requestId);
            detail.setAdId(r.getWinner() != null ? r.getWinner().getAdId() : null);
            detail.setAdvertiserId(r.getWinner() != null ? r.getWinner().getAdvertiserId() : null);
            detail.setSlotCode(req.getSlotCode());
            detail.setRegion(req.getRegion());
            detail.setAge(req.getAge());
            // bid_log.gender 是 NOT NULL，0 表示「未知」；age 列可空，不伪造 age=0
            detail.setGender(req.getGender() != null ? req.getGender() : 0);
            detail.setInterests(req.getInterests() != null ? req.getInterests() : "");
            detail.setCandidateCnt(r.getCandidateCnt());
            detail.setMatchCnt(r.getMatchCnt());
            detail.setHasAd(Boolean.TRUE.equals(r.getHasAd()) ? 1 : 0);
            detail.setWinBid(r.getWinner() != null ? r.getWinner().getBid() : null);
            detail.setPayPrice(r.getPayPrice());
            detail.setCostMs(costMs);
            detail.setCandidateCost(candidateCostMs);
            // 定向过滤与排序已下推 SQL，不单独计时
            detail.setFilterCost(0);
            detail.setSortCost(0);
            detail.setBillCost(billCostMs);
            detail.setBidAt(LocalDateTime.now());
            // 轨迹序列化失败不能拖累明细落库
            if (r.getTrace() != null) {
                try {
                    detail.setTraceJson(objectMapper.writeValueAsString(r.getTrace()));
                } catch (Exception ex) {
                    log.warn("轨迹序列化失败（丢弃 trace，明细照常入库）requestId={}: {}",
                            requestId, ex.getMessage());
                }
            }
            bidDetailBuffer.enqueue(detail);
        } catch (Exception ex) {
            log.warn("构造/入队竞价明细失败（忽略，不影响竞价返回）requestId={}: {}", requestId, ex.getMessage());
        }
    }
}
