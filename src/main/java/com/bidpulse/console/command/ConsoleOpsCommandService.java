package com.bidpulse.console.command;

import com.bidpulse.api.BizException;
import com.bidpulse.job.BudgetReconJob;
import com.bidpulse.job.DltReplayJob;
import com.bidpulse.recon.ReconReportStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 控制台运维写操作编排：写开关/角色由 controller 校验，本类负责幂等、任务调用与异常翻译。
 *
 * <p>controller 不再直接依赖 {@code job} 包，避免 HTTP 边界与后台任务实现耦合。
 */
@Service
@RequiredArgsConstructor
public class ConsoleOpsCommandService {

    private final DltReplayJob dltReplayJob;
    private final DltReplayAdminService dltReplayAdminService;
    private final BudgetReconJob budgetReconJob;
    private final IdempotencyService idempotencyService;

    public ReplaySummary replayDlt(int maxRecords, String idempotencyKey) {
        idempotencyService.requireFresh("dlt-replay", idempotencyKey);
        int cap = Math.max(1, Math.min(maxRecords, 1000));
        try {
            DltReplayJob.ReplayStats stats = dltReplayJob.replayOnce(cap);
            return new ReplaySummary(stats.replayed(), stats.skippedInvalid(), stats.skippedExhausted());
        } catch (Exception e) {
            throw BizException.unavailable("DLT 重放失败: " + e.getMessage());
        }
    }

    public Map<String, Object> replayDltOne(int partition, long offset, String idempotencyKey) {
        idempotencyService.requireFresh("dlt-replay-one", idempotencyKey);
        DltReplayJob.ReplayOutcome outcome = dltReplayAdminService.replayOne(partition, offset);
        return Map.of(
                "partition", partition,
                "offset", offset,
                "outcome", outcome.name());
    }

    public ReconReportStore.ReconReport runRecon(String idempotencyKey) {
        idempotencyService.requireFresh("recon-run", idempotencyKey);
        try {
            return budgetReconJob.runOnce();
        } catch (Exception e) {
            throw BizException.unavailable("预算对账失败: " + e.getMessage());
        }
    }

    /** 批量 DLT 重放统计（字段名与前端契约一致，避免 controller 暴露 job 类型）。 */
    public record ReplaySummary(int replayed, int skippedInvalid, int skippedExhausted) {
    }
}
