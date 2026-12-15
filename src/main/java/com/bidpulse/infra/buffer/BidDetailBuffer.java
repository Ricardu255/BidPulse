package com.bidpulse.infra.buffer;

import com.bidpulse.entity.BidLog;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * M7 · 竞价明细异步落库缓冲。
 *
 * <p><b>职责</b>：承接主链路 {@code /bid} 在 return 前 enqueue 的 {@link BidLog}，
 * 由 {@link BatchedFlusher} 攒批（{@code BATCH_SIZE} 条或 {@code FLUSH_MS} 毫秒触发其一）后
 * 批量 INSERT 进 {@code bid_log}。
 *
 * <p><b>为什么不用同步单条 INSERT</b>：M1 基线每条竞价都同步写一行，写入延迟直接计入链路；
 * 明细属于「可丢、可采样」数据（见《数据库设计说明》§四），没必要为它阻塞主链路。
 * 改成内存队列 + 批量刷盘后，主链路只做一次 {@code offer()}（µs 级），写入吞吐由后台线程决定。
 * （M1 基线的对照测量已随 sync-insert 开关移除；需要复现基线时 checkout 历史版本。）
 *
 * <p><b>队列满的处理</b>：队列有界（{@code QUEUE_CAP}），满时直接丢弃这条明细（可采样），
 * <b>绝不阻塞、绝不抛异常</b>。兜底 / 空广告这类低价值明细本就是最先可丢的；
 * 正常负载（数十 QPS）下队列几乎不会满。
 *
 * <p><b>与 billing_event 的分级</b>：计费事件走 outbox → Kafka（不可丢），竞价明细走本地队列（可丢）。
 * 同一份数据按「丢了有没有业务后果」分两条不同的管道，这是本项目最核心的设计取舍。
 */
@Slf4j
@Component
public class BidDetailBuffer implements InitializingBean, DisposableBean {

    /** 队列容量：有界，防止流量尖峰把内存打爆 */
    private static final int QUEUE_CAP = 10_000;
    /** 攒够这么多条就触发一次批量刷盘 */
    private static final int BATCH_SIZE = 500;
    /** 或最多等这么久（毫秒）也触发一次刷盘，避免低流量时尾部明细迟迟不落库 */
    private static final long FLUSH_MS = 200;

    private final JdbcTemplate jdbc;

    private final BatchedFlusher<BidLog> flusher;

    /**
     * 批量写入 SQL。
     *
     * <p>用 {@code INSERT IGNORE} 而不是普通 INSERT：{@code bid_log} 上有 {@code uk_request}，
     * 一条重复的 request_id 会让 MySQL 拒绝整条多值语句，把「丢一条」放大成「丢一批 500 条」。
     * IGNORE 让重复行单独跳过，其余照常落库。
     */
    private static final String SQL =
            "INSERT IGNORE INTO bid_log (request_id, ad_id, advertiser_id, slot_code, region, age, gender, interests, "
                    + "candidate_cnt, match_cnt, has_ad, win_bid, pay_price, "
                    + "cost_ms, candidate_cost, filter_cost, sort_cost, bill_cost, bid_at, trace_json) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    public BidDetailBuffer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.flusher = new BatchedFlusher<>("bid-detail-flusher", QUEUE_CAP, BATCH_SIZE, FLUSH_MS,
                false, this::flush);
    }

    @Override
    public void afterPropertiesSet() {
        flusher.start();
    }

    @Override
    public void destroy() {
        flusher.shutdown();
    }

    /** 主链路调用：入队一条竞价明细。队列满则丢弃（可采样），恒不阻塞主链路。 */
    public void enqueue(BidLog detail) {
        flusher.enqueue(detail);
    }

    /** 暴露给 Actuator / 控制台观测的计数 */
    public long droppedTotal() {
        return flusher.droppedTotal();
    }

    public long flushedTotal() {
        return flusher.flushedTotal();
    }

    /** 单条明细 → INSERT 参数数组（批量刷盘共用） */
    private Object[] toParams(BidLog l) {
        return new Object[]{
                l.getRequestId(), l.getAdId(), l.getAdvertiserId(), l.getSlotCode(),
                l.getRegion(), l.getAge(), l.getGender(), l.getInterests(),
                l.getCandidateCnt(), l.getMatchCnt(), l.getHasAd(),
                l.getWinBid(), l.getPayPrice(),
                l.getCostMs(), l.getCandidateCost(), l.getFilterCost(), l.getSortCost(), l.getBillCost(),
                l.getBidAt(), l.getTraceJson()
        };
    }

    /** 批量落库动作：失败抛给骨架（记日志 + 丢本批），明细可丢，不影响主链路 */
    private void flush(List<BidLog> batch) {
        List<Object[]> params = batch.stream().map(this::toParams).toList();
        jdbc.batchUpdate(SQL, params);
    }
}
