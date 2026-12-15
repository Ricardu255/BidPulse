package com.bidpulse.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Redis 实现的刷新令牌白名单。
 *
 * <p><b>键设计</b>：{@code auth:rt:{jti}} → value = username，TTL = refresh 有效期。
 * value 存用户名而不存布尔，是为了让「轮转」能在 Lua 里原子完成
 * 「校验归属 + 删除」两步——校验和删除分离的话，并发两次刷新可能都读到
 * 「jti 还在」然后都放行，等于轮转失效。
 *
 * <p><b>轮转脚本</b>：GET == username 才 DEL 并返回 1；否则返回 0。
 * Redis 单线程执行脚本，两个并发刷新只有一个能拿到 1，另一个按「已失效」拒绝。
 */
@Slf4j
@Component
public class RedisRefreshTokenStore implements RefreshTokenStore {

    private static final String KEY_PREFIX = "auth:rt:";
    private static final String ROTATE_LUA =
            "if redis.call('GET', KEYS[1]) == ARGV[1] then\n"
            + "  redis.call('DEL', KEYS[1])\n"
            + "  return 1\n"
            + "end\n"
            + "return 0\n";

    private final StringRedisTemplate redis;
    private final RedisScript<Long> rotateScript;

    public RedisRefreshTokenStore(StringRedisTemplate redis) {
        this.redis = redis;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setResultType(Long.class);
        script.setScriptText(ROTATE_LUA);
        this.rotateScript = script;
    }

    @Override
    public boolean put(String jti, String username, Duration ttl) {
        try {
            redis.opsForValue().set(KEY_PREFIX + jti, username, ttl);
            return true;
        } catch (Exception e) {
            log.error("刷新令牌白名单写入失败（登录将失败，fail-closed）: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public boolean rotate(String jti, String username) {
        try {
            Long result = redis.execute(rotateScript, List.of(KEY_PREFIX + jti), username);
            return result != null && result == 1L;
        } catch (Exception e) {
            // 轮转校验必须命中白名单，Redis 故障时按「不在白名单」拒绝刷新——绝不能 fail-open
            log.error("刷新令牌轮转校验失败（按已失效拒绝）: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public void revoke(String jti) {
        try {
            redis.delete(KEY_PREFIX + jti);
        } catch (Exception e) {
            log.warn("刷新令牌撤销失败（best-effort，下次轮转仍会拦截）jti={}: {}", jti, e.getMessage());
        }
    }
}
