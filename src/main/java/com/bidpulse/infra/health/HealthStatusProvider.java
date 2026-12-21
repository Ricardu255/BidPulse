package com.bidpulse.infra.health;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Actuator 健康状态只读探针：把 Spring Boot Actuator API 隔离在基础设施层，
 * 控制台查询服务只依赖本类的稳定快照模型。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HealthStatusProvider {

    private final HealthEndpoint healthEndpoint;

    public HealthSnapshot snapshot() {
        try {
            HealthDescriptor component = healthEndpoint.health();
            if (component == null) {
                // Actuator 在端点未就绪时可能返回 null；概览降级为 UNKNOWN 而不是抛 NPE。
                return HealthSnapshot.unknown();
            }
            Map<String, String> details = new LinkedHashMap<>();
            if (component instanceof CompositeHealthDescriptor composite && composite.getComponents() != null) {
                composite.getComponents().forEach((name, detail) ->
                        details.put(name, detail.getStatus().getCode()));
            }
            return new HealthSnapshot(component.getStatus().getCode(), details);
        } catch (Exception e) {
            log.warn("概览查询健康状态失败: {}", e.getMessage());
            return HealthSnapshot.unknown();
        }
    }

    public record HealthSnapshot(String overall, Map<String, String> components) {
        public static HealthSnapshot unknown() {
            return new HealthSnapshot("UNKNOWN", Map.of());
        }
    }
}
