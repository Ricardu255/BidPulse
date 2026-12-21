package com.bidpulse.infra.kafka;

import com.bidpulse.config.BidPulseProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Outbox 中继发送器的单测。
 *
 * <p>契约：sendAsync 只有拿到 broker 确认才返回 true（中继据此删除 outbox 行）；
 * 超时/异常返回 false 且失败计数 +1，让「Kafka 链路故障」可被监控发现。
 */
class BidEventPublisherTest {

    private static final String TOPIC = "bid_event";

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    void sendAsync_brokerConfirmed_returnsTrue() throws Exception {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        Boolean sent = new BidEventPublisher(kafkaTemplate, meterRegistry, props())
                .sendAsync("1001", "{\"eventId\":\"evt-1\"}", 1000)
                .get(1, java.util.concurrent.TimeUnit.SECONDS);

        assertTrue(sent);
        assertEquals(0.0, failureCount());
    }

    @Test
    void sendAsync_timeoutReturnsFalseAndCountsFailure() throws Exception {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(new CompletableFuture<>());

        Boolean sent = new BidEventPublisher(kafkaTemplate, meterRegistry, props())
                .sendAsync("1001", "{\"eventId\":\"evt-1\"}", 50)
                .get(2, java.util.concurrent.TimeUnit.SECONDS);

        assertFalse(sent);
        assertEquals(1.0, failureCount());
    }

    @Test
    void sendAsync_asyncFailure_returnsFalseAndCountsFailure() throws Exception {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));

        Boolean sent = new BidEventPublisher(kafkaTemplate, meterRegistry, props())
                .sendAsync("1001", "{\"eventId\":\"evt-1\"}", 1000)
                .get(1, java.util.concurrent.TimeUnit.SECONDS);

        assertFalse(sent);
        assertEquals(1.0, failureCount());
    }

    private static BidPulseProperties props() {
        BidPulseProperties props = new BidPulseProperties();
        props.getKafka().setTopic(TOPIC);
        return props;
    }

    private double failureCount() {
        return meterRegistry.counter(BidEventPublisher.PUBLISH_FAILURES_METRIC).count();
    }
}
