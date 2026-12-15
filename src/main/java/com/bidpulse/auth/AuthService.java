package com.bidpulse.auth;

import com.bidpulse.api.BizException;
import com.bidpulse.config.BidPulseProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 控制台双令牌认证（RS256 + 刷新令牌白名单）。
 *
 * <p><b>双令牌设计</b>（吸收自 zhiguang 的认证系统）：
 * <ul>
 *   <li><b>access（15 分钟）</b>：RS256 签名的 JWT 形态 token，无状态验签——
 *       请求路径不碰存储；短有效期兜住泄露窗口；</li>
 *   <li><b>refresh（7 天）</b>：同样 RS256 签名，但 {@code jti} 必须命中 Redis 白名单
 *       （{@link RefreshTokenStore}）才能换新——撤销 = 一次 DEL，即时生效；</li>
 *   <li><b>轮转</b>：每次刷新作废旧 jti、签发新对——refresh 单次有效，
 *       被偷的 refresh 在合法用户下次刷新时必然失效。</li>
 * </ul>
 *
 * <p><b>签名</b>：JDK {@code SHA256withRSA}，常量时间比较（{@link MessageDigest#isEqual}）；
 * token 是标准三段式 {@code base64url(header).base64url(payload).base64url(sig)}，
 * 载荷 {@code sub/role/typ/jti/exp/iat}，验签覆盖全部字段，客户端无法把 VIEWER 改成 ADMIN。
 *
 * <p><b>失败语义</b>：刷新白名单校验 fail-closed（Redis 故障时拒绝刷新而不是放行）；
 * 登录白名单写入失败按 503 处理——发一张不可撤销的 7 天门票比「暂不可登录」更危险。
 *
 * <p><b>密码来源</b>：{@code application.yml} 只声明账号和角色，密码通过
 * {@code BIDPULSE_*_PASSWORD} 环境变量注入；未配置时本地启动生成一次性随机密码并提示到日志。
 * 仓库中不保存任何真实密码，启动后也只保留 BCrypt 哈希。
 */
@Slf4j
@Service
public class AuthService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] PASSWORD_ALPHABET =
            "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final String TYPE_ACCESS = "access";
    private static final String TYPE_REFRESH = "refresh";

    /** 未知用户也走一次 BCrypt，避免通过响应时间枚举用户名 */
    private final String dummyHash;

    private final Map<String, Account> accounts;
    private final Duration accessTtl;
    private final Duration refreshTtl;
    private final RefreshTokenStore refreshTokenStore;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final Rs256TokenCodec tokenCodec;

    public AuthService(BidPulseProperties props, Rs256TokenCodec tokenCodec,
                       RefreshTokenStore refreshTokenStore) {
        this.tokenCodec = tokenCodec;
        this.refreshTokenStore = refreshTokenStore;
        this.dummyHash = encoder.encode("not-a-real-password");

        BidPulseProperties.Auth cfg = props.getAuth();
        this.accessTtl = Duration.ofSeconds(Math.max(60, cfg.getAccessTokenTtlSeconds()));
        this.refreshTtl = Duration.ofSeconds(Math.max(120, cfg.getRefreshTokenTtlSeconds()));
        this.accounts = buildAccounts(cfg.getUsers());

        if (accounts.isEmpty()) {
            log.warn("bidpulse.auth.users 为空，控制台将无法登录");
        }
    }

    /** 登录成功返回双令牌；用户名不存在或密码错误统一返回 401，不区分具体原因。 */
    public LoginResult login(String username, String rawPassword) {
        String name = username == null ? "" : username.trim();
        Account account = accounts.get(name);
        String hash = account == null ? dummyHash : account.passwordHash();
        boolean matched = encoder.matches(rawPassword == null ? "" : rawPassword, hash);
        if (account == null || !matched) {
            throw BizException.unauthorized("用户名或密码错误");
        }
        return issuePair(name, account.role());
    }

    /**
     * 用 refresh 换新令牌对（轮转）。
     *
     * <p>校验顺序：验签 → typ=refresh → 未过期 → <b>白名单原子轮转</b>。
     * 轮转未命中（过期/已用/已撤销/伪造）统一 401，不区分原因，避免向攻击者泄露可分辨信号。
     */
    public LoginResult refresh(String refreshToken) {
        Rs256TokenCodec.TokenPayload payload = tokenCodec.parse(refreshToken, TYPE_REFRESH);
        if (!refreshTokenStore.rotate(payload.jti(), payload.sub())) {
            throw BizException.unauthorized("刷新令牌已失效或已撤销，请重新登录");
        }
        Account account = accounts.get(payload.sub());
        if (account == null) {
            throw BizException.unauthorized("刷新令牌已失效或已撤销，请重新登录");
        }
        log.debug("刷新令牌轮转成功 username={} oldJti={}", payload.sub(), payload.jti());
        return issuePair(payload.sub(), account.role());
    }

    /** 注销：撤销 refresh 的白名单 jti。best-effort，幂等；access 在 ≤15 分钟内自然过期。 */
    public void logout(String refreshToken) {
        Rs256TokenCodec.TokenPayload payload = tokenCodec.parse(refreshToken, TYPE_REFRESH);
        refreshTokenStore.revoke(payload.jti());
        log.info("注销成功 username={} jti={}", payload.sub(), payload.jti());
    }

    /** 验签、解析并检查 access 的过期时间；任何一步失败都返回 empty，由安全层统一转 401。 */
    public Optional<AuthPrincipal> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Rs256TokenCodec.TokenPayload payload = tokenCodec.parse(token, TYPE_ACCESS);
            Role role = Role.from(payload.role());
            if (role == null || payload.sub() == null || payload.sub().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(payload.sub(), role));
        } catch (BizException e) {
            log.debug("令牌校验失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private LoginResult issuePair(String username, Role role) {
        long accessExp = Instant.now().getEpochSecond() + accessTtl.getSeconds();
        long refreshExp = Instant.now().getEpochSecond() + refreshTtl.getSeconds();
        // access 不入白名单（无状态验签）；refresh 的 jti 必须登记，且写入失败拒绝登录（fail-closed）
        String accessJti = UUID.randomUUID().toString();
        String refreshJti = UUID.randomUUID().toString();
        if (!refreshTokenStore.put(refreshJti, username, refreshTtl)) {
            throw BizException.unavailable("登录服务暂不可用（刷新令牌白名单写入失败），请稍后重试");
        }
        try {
            String accessToken = tokenCodec.issue(TYPE_ACCESS, username, role.name(), accessJti, accessExp);
            String refreshToken = tokenCodec.issue(TYPE_REFRESH, username, role.name(), refreshJti, refreshExp);
            return new LoginResult(accessToken, refreshToken, username, role.name(),
                    Instant.ofEpochSecond(accessExp).toString(),
                    Instant.ofEpochSecond(refreshExp).toString());
        } catch (Exception e) {
            // 签发失败：白名单里已经登记的 refresh jti 必须撤掉，不留幽灵令牌
            refreshTokenStore.revoke(refreshJti);
            throw new IllegalStateException("签发双令牌失败", e);
        }
    }

    private Map<String, Account> buildAccounts(Map<String, BidPulseProperties.AuthUser> users) {
        Map<String, Account> out = new LinkedHashMap<>();
        if (users == null) {
            return out;
        }
        users.forEach((username, user) -> {
            if (username == null || username.isBlank() || user == null) {
                return;
            }
            Role role = Role.from(user.getRole());
            if (role == null) {
                log.warn("账号 {} 的角色 {} 非法，降级为 VIEWER", username, user.getRole());
                role = Role.VIEWER;
            }
            String raw = user.getPassword();
            if (raw == null || raw.isBlank()) {
                raw = randomPassword();
                log.warn("账号 {} 未配置密码，已生成一次性演示密码：{}（仅本地演示；生产请设置环境变量）",
                        username, raw);
            }
            out.put(username, new Account(encoder.encode(raw), role));
        });
        return out;
    }

    private static String randomPassword() {
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            sb.append(PASSWORD_ALPHABET[RANDOM.nextInt(PASSWORD_ALPHABET.length)]);
        }
        return sb.toString();
    }

    private record Account(String passwordHash, Role role) {
    }

    /**
     * 双令牌登录结果。
     *
     * @param accessToken      15 分钟无状态访问令牌（Authorization: Bearer）
     * @param refreshToken     7 天轮转刷新令牌，jti 在 Redis 白名单
     * @param accessExpiresAt  access 过期时间（ISO-8601）
     * @param refreshExpiresAt refresh 过期时间（ISO-8601）
     */
    public record LoginResult(String accessToken, String refreshToken, String username, String role,
                              String accessExpiresAt, String refreshExpiresAt) {
    }
}
