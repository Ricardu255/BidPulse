package com.bidpulse.bid;

import com.bidpulse.api.dto.BidRequest;
import com.bidpulse.breaker.BreakerGate;
import com.bidpulse.breaker.BreakerOpenException;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import com.bidpulse.infra.persistence.AdMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 候选检索：定向签名缓存 + DB 熔断 + SQL 超时下沉。
 *
 * <p>从 {@link BidService} 拆出，只关心「拿到按出价降序的候选列表」；
 * 超时由 SQL hint(800ms) + MyBatis timeout(1s) 兜住，不引入应用级线程池。
 */
@Slf4j
@Component
public class CandidateRetriever {

    private final AdMapper adMapper;
    private final AdCandidateCache candidateCache;
    private final BreakerGate dbBreaker;
    private final BidPulseProperties props;

    public CandidateRetriever(AdMapper adMapper,
                              AdCandidateCache candidateCache,
                              @Qualifier("dbBreakerGate") BreakerGate dbBreaker,
                              BidPulseProperties props) {
        this.adMapper = adMapper;
        this.candidateCache = candidateCache;
        this.dbBreaker = dbBreaker;
        this.props = props;
    }

    /**
     * 检索候选：命中缓存直接返回；miss 时 single-flight 回源 DB。
     *
     * @return 候选列表；熔断/超时/异常时返回 {@code null}，由调用方走兜底
     */
    public List<Ad> retrieve(BidRequest req) {
        // 归一化后的参数同时用于缓存键与 SQL：空串统一成 null，避免「未传类目」与
        // 「category_code = ''」错误命中同一份缓存。
        String region = AdCandidateCache.normalize(req.getRegion());
        String ageBucket = AdCandidateCache.normalize(
                TargetingResolver.resolveAgeBucket(req.getAge(), req.getAgeBucket()));
        String gender = AdCandidateCache.normalize(TargetingResolver.toGender(req.getGender()));
        String categoryCode = AdCandidateCache.normalize(req.getCategoryCode());
        int limit = props.getBid().getCandidateLimit();
        String cacheKey = AdCandidateCache.key(region, ageBucket, gender, categoryCode, limit);
        try {
            return candidateCache.get(cacheKey, () -> {
                try {
                    return dbBreaker.call(() -> adMapper.findCandidates(
                            region, ageBucket, gender, categoryCode, limit));
                } catch (RuntimeException e) {
                    throw e; // BreakerOpenException 等 unchecked 异常原样上抛
                } catch (Exception e) {
                    // Supplier 不能声明受检异常：包装成 unchecked 穿透缓存层，由外层统一兜底
                    throw new IllegalStateException("候选检索失败", e);
                }
            });
        } catch (BreakerOpenException e) {
            log.warn("候选检索熔断短路（DB 未放行），走兜底");
            return null;
        } catch (Exception e) {
            // SQLTimeoutException / MySQL 3024 / 其它 DB 异常统一记失败
            log.warn("候选检索失败（超时/异常），走兜底: {} - {}",
                    e.getClass().getSimpleName(), e.getMessage());
            return null;
        }
    }
}
