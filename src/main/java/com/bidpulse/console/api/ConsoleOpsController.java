package com.bidpulse.console.api;

import com.bidpulse.api.ApiResponse;
import com.bidpulse.api.BizException;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.console.command.ConsoleOpsCommandService;
import com.bidpulse.console.dto.DltMessageView;
import com.bidpulse.console.query.ConsoleOpsQueryService;
import com.bidpulse.recon.ReconReportStore;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 控制台异步运维：DLT 浏览/重放、预算对账状态与手动触发。
 *
 * <p>只依赖 console 的 query/command 服务，不直接触达 job 或 infra 实现。
 */
@RestController
@RequestMapping("/console-api/v1")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "bidpulse.console", name = "enabled", havingValue = "true")
public class ConsoleOpsController {

    private final ConsoleOpsQueryService opsQueryService;
    private final ConsoleOpsCommandService opsCommandService;
    private final BidPulseProperties props;

    @GetMapping("/dlt/messages")
    public ApiResponse<List<DltMessageView>> dltMessages(@RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(opsQueryService.dltMessages(limit));
    }

    @PostMapping("/dlt/replay")
    public ApiResponse<ConsoleOpsCommandService.ReplaySummary> replay(
            @RequestParam(defaultValue = "100") int maxRecords,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        requireWrite();
        return ApiResponse.ok(opsCommandService.replayDlt(maxRecords, idempotencyKey));
    }

    /**
     * 单条重放：返回投递结果；DLT 原记录保留，不推进定时任务位点。
     */
    @PostMapping("/dlt/replay-one")
    public ApiResponse<Map<String, Object>> replayOne(
            @RequestParam int partition,
            @RequestParam long offset,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        requireWrite();
        return ApiResponse.ok(opsCommandService.replayDltOne(partition, offset, idempotencyKey));
    }

    @GetMapping("/recon")
    public ApiResponse<ReconReportStore.ReconReport> recon() {
        return ApiResponse.ok(opsQueryService.recon());
    }

    @PostMapping("/recon/run")
    public ApiResponse<ReconReportStore.ReconReport> runRecon(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        requireWrite();
        return ApiResponse.ok(opsCommandService.runRecon(idempotencyKey));
    }

    private void requireWrite() {
        if (!props.getConsole().isAllowWrite()) {
            throw BizException.forbidden("控制台写操作已关闭（bidpulse.console.allow-write=false）");
        }
    }
}
