package com.bidpulse.console.query;

import com.bidpulse.api.BizException;
import com.bidpulse.console.dto.DltMessageView;
import com.bidpulse.recon.ReconReportStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 控制台异步运维只读查询：DLT 浏览与最近一次对账结果。
 *
 * <p>把异常翻译与数据来源收进 query 层，controller 只暴露 HTTP 契约。
 */
@Service
@RequiredArgsConstructor
public class ConsoleOpsQueryService {

    private final DltQueryService dltQueryService;
    private final ReconReportStore reconReportStore;

    public List<DltMessageView> dltMessages(int limit) {
        try {
            return dltQueryService.messages(limit);
        } catch (Exception e) {
            throw BizException.unavailable("浏览 DLT 消息失败: " + e.getMessage());
        }
    }

    /** 最近一次对账结果；从未执行过时为 null。 */
    public ReconReportStore.ReconReport recon() {
        return reconReportStore.last();
    }
}
