package com.bidpulse.console.query;

import com.bidpulse.console.dto.KafkaGroupView;
import com.bidpulse.console.dto.KafkaPartitionView;
import com.bidpulse.infra.kafka.KafkaLagQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 控制台消费组积压只读查询：把 infra 模型转换为控制台 DTO，避免 controller 直接依赖 infra。
 */
@Service
@RequiredArgsConstructor
public class ConsoleKafkaQueryService {

    private final KafkaLagQueryService kafkaLagQueryService;

    public List<KafkaGroupView> groups() {
        return kafkaLagQueryService.groups().stream()
                .map(group -> new KafkaGroupView(
                        group.group(),
                        group.exists(),
                        group.partitionCount(),
                        group.totalLag(),
                        group.partitions().stream()
                                .map(p -> new KafkaPartitionView(p.partition(), p.committed(), p.end(), p.lag()))
                                .toList()))
                .toList();
    }
}
