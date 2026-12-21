package com.bidpulse.console.dto;

/**
 * 控制台消费组积压视图中的单个分区明细。
 */
public record KafkaPartitionView(
        int partition,
        long committed,
        long end,
        long lag) {
}
