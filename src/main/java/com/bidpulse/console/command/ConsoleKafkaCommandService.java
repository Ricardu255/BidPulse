package com.bidpulse.console.command;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.stereotype.Service;

/**
 * 控制台消费端运维写操作：暂停/恢复全部监听容器。
 *
 * <p>幂等占位与 Kafka 容器操作收在 command 层，controller 不再直接依赖 Spring Kafka 容器。
 */
@Service
@RequiredArgsConstructor
public class ConsoleKafkaCommandService {

    private final KafkaListenerEndpointRegistry registry;
    private final IdempotencyService idempotencyService;

    public void pause(String idempotencyKey) {
        idempotencyService.requireFresh("kafka-pause", idempotencyKey);
        registry.getAllListenerContainers().forEach(container -> container.pause());
    }

    public void resume(String idempotencyKey) {
        idempotencyService.requireFresh("kafka-resume", idempotencyKey);
        registry.getAllListenerContainers().forEach(container -> container.resume());
    }
}
