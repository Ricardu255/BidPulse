package com.bidpulse.console.dto;

import java.math.BigDecimal;

/**
 * 最近竞价列表行。
 *
 * <p>{@code bidAt} 直接返回格式化后的字符串，避免前端处理 Jackson 日期格式差异。
 *
 * @param fallback 是否为兜底广告（{@code has_ad=1 且 pay_price IS NULL}），
 *                 不依赖兜底广告 ID，运营替换 Redis {@code fallback:ad} 后仍准确
 * @param hasTrace 该竞价是否落有决策轨迹；true 时前端才展示「查看轨迹」入口
 */
public record RecentBidView(
        String requestId,
        Long adId,
        BigDecimal winBid,
        BigDecimal payPrice,
        boolean hasAd,
        boolean fallback,
        int costMs,
        String bidAt,
        boolean hasTrace) {
}
