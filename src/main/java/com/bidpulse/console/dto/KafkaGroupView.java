package com.bidpulse.console.dto;

import java.util.List;

/**
 * 控制台消费组积压视图（与 infra 层的 KafkaLag 查询模型解耦）。
 *
 * @param exists         消费组是否已在 broker 注册；false 时 lag=0 不代表健康
 * @param partitionCount 已提交位点的分区数
 * @param totalLag       所有分区 lag 之和
 */
public record KafkaGroupView(
        String group,
        boolean exists,
        int partitionCount,
        long totalLag,
        List<KafkaPartitionView> partitions) {
}
