package com.bidpulse.auth;

import com.bidpulse.api.BizException;
import com.bidpulse.config.BidPulseProperties;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("登录成功返回可验签的 access 与 refresh 双令牌")
    void loginReturnsVerifiableTokenPair() {
        AuthService service = service();
        AuthService.LoginResult result = service.login("admin", "admin-pass");

        assertEquals("admin", result.username());
        assertEquals("ADMIN", result.role());
        assertTrue(result.refreshToken().length() > 0);
        AuthPrincipal principal = service.verify(result.accessToken()).orElseThrow();
        assertEquals("admin", principal.username());
        assertEquals(Role.ADMIN, principal.role());
    }

    @Test
    @DisplayName("密码错误与用户不存在都返回 401")
    void badCredentialsReturn401() {
        AuthService service = service();

        assertEquals(401, assertThrows(BizException.class,
                () -> service.login("admin", "wrong")).getStatus());
        assertEquals(401, assertThrows(BizException.class,
                () -> service.login("nobody", "admin-pass")).getStatus());
    }

    @Test
    @DisplayName("篡改 access 无法通过验签")
    void tamperedTokenRejected() {
        AuthService service = service();
        String token = service.login("viewer", "viewer-pass").accessToken();

        assertEquals(service.verify(token).isPresent(), true);
        // token 是 base64url 三段式，改第一段任意字符都会破坏签名
        String tampered = (token.charAt(0) == 'a' ? 'b' : 'a') + token.substring(1);
        assertTrue(service.verify(tampered).isEmpty());
        assertTrue(service.verify(token + "x").isEmpty());
        assertTrue(service.verify("").isEmpty());
        assertTrue(service.verify(null).isEmpty());
    }

    @Test
    @DisplayName("refresh 换新令牌对，且轮转后旧 refresh 立即失效（单次有效）")
    void refreshRotatesAndInvalidatesOldToken() {
        AuthService service = service();
        AuthService.LoginResult first = service.login("admin", "admin-pass");

        AuthService.LoginResult second = service.refresh(first.refreshToken());
        assertNotEquals(first.accessToken(), second.accessToken());
        assertNotEquals(first.refreshToken(), second.refreshToken());
        assertEquals("admin", service.verify(second.accessToken()).orElseThrow().username());

        // 旧 refresh 的 jti 已被轮转作废：再次刷新必须 401
        assertEquals(401, assertThrows(BizException.class,
                () -> service.refresh(first.refreshToken())).getStatus());
        // 新的仍可用
        AuthService.LoginResult third = service.refresh(second.refreshToken());
        assertEquals("admin", third.username());
    }

    @Test
    @DisplayName("access 当 refresh 用被拒绝（令牌类型不匹配）")
    void accessTokenCannotBeUsedAsRefresh() {
        AuthService service = service();
        AuthService.LoginResult result = service.login("admin", "admin-pass");

        assertEquals(401, assertThrows(BizException.class,
                () -> service.refresh(result.accessToken())).getStatus());
    }

    @Test
    @DisplayName("注销后 refresh 立即失效，access 仍可用到自然过期")
    void logoutRevokesRefreshOnly() {
        AuthService service = service();
        AuthService.LoginResult result = service.login("admin", "admin-pass");

        service.logout(result.refreshToken());

        assertEquals(401, assertThrows(BizException.class,
                () -> service.refresh(result.refreshToken())).getStatus());
        // access 是无状态验签：撤销 refresh 不影响它，短有效期是兜底
        assertTrue(service.verify(result.accessToken()).isPresent());
    }

    @Test
    @DisplayName("白名单写入失败（Redis 故障）时登录必须失败（fail-closed）")
    void loginFailsWhenWhitelistUnavailable() {
        AuthService service = authService(props(), failingStore());

        assertEquals(503, assertThrows(BizException.class,
                () -> service.login("admin", "admin-pass")).getStatus());
    }

    @Test
    @DisplayName("白名单校验失败（Redis 故障）时刷新必须失败，绝不放行")
    void refreshFailsWhenWhitelistUnavailable() {
        AuthService service = service();
        AuthService.LoginResult result = service.login("admin", "admin-pass");
        AuthService broken = authService(props(), failingStore());

        assertEquals(401, assertThrows(BizException.class,
                () -> broken.refresh(result.refreshToken())).getStatus());
    }

    @Test
    @DisplayName("非法角色降级为 VIEWER")
    void invalidRoleFallsBackToViewer() {
        BidPulseProperties props = props();
        props.getAuth().getUsers().get("viewer").setRole("ROOT");
        AuthService service = authService(props, new InMemoryRefreshTokenStore());

        assertEquals("VIEWER", service.login("viewer", "viewer-pass").role());
    }

    private AuthService service() {
        return authService(props(), new InMemoryRefreshTokenStore());
    }

    private AuthService authService(BidPulseProperties props, RefreshTokenStore store) {
        return new AuthService(props, new Rs256TokenCodec(props, mapper), store);
    }

    private static BidPulseProperties props() {
        BidPulseProperties props = new BidPulseProperties();
        props.getAuth().setAccessTokenTtlSeconds(900);
        props.getAuth().setRefreshTokenTtlSeconds(604800);

        Map<String, BidPulseProperties.AuthUser> users = new LinkedHashMap<>();
        users.put("admin", user("admin-pass", "ADMIN"));
        users.put("operator", user("operator-pass", "OPERATOR"));
        users.put("viewer", user("viewer-pass", "VIEWER"));
        props.getAuth().setUsers(users);
        return props;
    }

    private static BidPulseProperties.AuthUser user(String password, String role) {
        BidPulseProperties.AuthUser user = new BidPulseProperties.AuthUser();
        user.setPassword(password);
        user.setRole(role);
        return user;
    }

    private static RefreshTokenStore failingStore() {
        return new RefreshTokenStore() {
            @Override
            public boolean put(String jti, String username, Duration ttl) {
                return false;
            }

            @Override
            public boolean rotate(String jti, String username) {
                return false;
            }

            @Override
            public void revoke(String jti) {
            }
        };
    }

    /** 测试用内存白名单：put/rotate/revoke 与 Redis 版语义一致 */
    static class InMemoryRefreshTokenStore implements RefreshTokenStore {
        private final Map<String, String> entries = new HashMap<>();

        @Override
        public boolean put(String jti, String username, Duration ttl) {
            entries.put(jti, username);
            return true;
        }

        @Override
        public boolean rotate(String jti, String username) {
            return username.equals(entries.remove(jti));
        }

        @Override
        public void revoke(String jti) {
            entries.remove(jti);
        }
    }
}
