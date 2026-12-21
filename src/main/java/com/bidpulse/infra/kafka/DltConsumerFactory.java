package com.bidpulse.infra.kafka;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * DLT 浏览 / 重放用的临时 KafkaConsumer 工厂。
 *
 * <p>这三条路径（控制台浏览、单条重放、定时批量重放）都使用短生命周期 consumer，
 * 统一在这里构造：始终关闭自动提交，并复用 Spring Boot 的 Kafka 消费配置。
 * 业务代码不再直接依赖 {@code KafkaConfigBuilder} / {@code KafkaProperties} 的细节。
 */
@Component
public class DltConsumerFactory {

    /** DLT 定时重放专用消费组，控制台浏览已提交位点时复用同一常量。 */
    public static final String REPLAY_GROUP = "dlt-replay";

    private final KafkaProperties kafkaProperties;

    public DltConsumerFactory(KafkaProperties kafkaProperties) {
        this.kafkaProperties = kafkaProperties;
    }

    /**
     * 创建一个关闭自动提交的临时 consumer，调用方用 try-with-resources 关闭。
     *
     * @param groupId         group.id（即使仅 assign 不 subscribe，Kafka 仍要求提供）
     * @param autoOffsetReset 如 {@code "earliest"}；传 null 表示不显式设置
     * @param maxPollRecords  单次 poll 上限；传 null 表示沿用全局配置
     */
    public KafkaConsumer<String, String> create(String groupId, String autoOffsetReset,
                                                Integer maxPollRecords) {
        Map<String, Object> conf = consumerProperties();
        conf.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        conf.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        if (autoOffsetReset != null) {
            conf.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, autoOffsetReset);
        }
        if (maxPollRecords != null) {
            conf.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        }
        return new KafkaConsumer<>(conf);
    }

    /** 暴露同一套消费配置快照，供测试或需要手工拼装的场景复用。 */
    public Map<String, Object> consumerProperties() {
        return new HashMap<>(KafkaConfigBuilder.of(kafkaProperties).consumer().build());
    }
}
