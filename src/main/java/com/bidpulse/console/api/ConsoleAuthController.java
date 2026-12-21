package com.bidpulse.console.api;

import com.bidpulse.api.ApiResponse;
import com.bidpulse.api.BizException;
import com.bidpulse.audit.AuditService;
import com.bidpulse.auth.AuthPrincipal;
import com.bidpulse.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 控制台认证入口：登录换双令牌（access + refresh），之后由 {@code TokenAuthFilter} 验签。
 *
 * <p>登录/刷新/注销都写审计；失败只记录用户名，不记录密码与令牌。
 * refresh/logout 不需要 access（refresh 本身就是凭据），由安全层放行、自行校验。
 */
@RestController
@RequestMapping("/console-api/v1/auth")
@ConditionalOnProperty(prefix = "bidpulse.console", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ConsoleAuthController {

    private final AuthService authService;
    private final AuditService auditService;

    @PostMapping("/login")
    public ApiResponse<AuthService.LoginResult> login(@Valid @RequestBody LoginRequest request,
                                                      HttpServletRequest http) {
        String username = request.username() == null ? "" : request.username().trim();
        try {
            AuthService.LoginResult result = authService.login(username, request.password());
            auditService.record(result.username(), result.role(), "LOGIN", http.getRequestURI(),
                    200, AuditService.clientIp(http), "username=" + username);
            return ApiResponse.ok(result);
        } catch (BizException e) {
            auditService.record("anonymous", "ANONYMOUS", "LOGIN", http.getRequestURI(),
                    e.getStatus(), AuditService.clientIp(http), "username=" + username);
            throw e;
        }
    }

    @GetMapping("/me")
    public ApiResponse<Map<String, String>> me(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw BizException.unauthorized("未登录或登录已过期");
        }
        return ApiResponse.ok(Map.of(
                "username", principal.username(),
                "role", principal.role().name()));
    }

    /** 用 refresh 换新令牌对（轮转：旧 jti 作废）。 */
    @PostMapping("/refresh")
    public ApiResponse<AuthService.LoginResult> refresh(@Valid @RequestBody RefreshRequest request,
                                                        HttpServletRequest http) {
        try {
            AuthService.LoginResult result = authService.refresh(request.refreshToken());
            auditService.record(result.username(), result.role(), "REFRESH", http.getRequestURI(),
                    200, AuditService.clientIp(http), null);
            return ApiResponse.ok(result);
        } catch (BizException e) {
            auditService.record("anonymous", "ANONYMOUS", "REFRESH", http.getRequestURI(),
                    e.getStatus(), AuditService.clientIp(http), null);
            throw e;
        }
    }

    /** 注销：撤销 refresh 白名单。幂等；已失效的 refresh 返回 401（与刷新同一语义）。 */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(@Valid @RequestBody RefreshRequest request,
                                    HttpServletRequest http) {
        try {
            authService.logout(request.refreshToken());
        } catch (BizException e) {
            // 注销动作本身必须留审计；令牌无效也记一次（可能是在重放/探测）
            auditService.record("unknown", "ANONYMOUS", "LOGOUT", http.getRequestURI(),
                    e.getStatus(), AuditService.clientIp(http), null);
            throw e;
        } catch (RuntimeException e) {
            auditService.record("unknown", "ANONYMOUS", "LOGOUT", http.getRequestURI(),
                    500, AuditService.clientIp(http), null);
            throw e;
        }
        auditService.record("unknown", "ANONYMOUS", "LOGOUT", http.getRequestURI(),
                200, AuditService.clientIp(http), null);
        return ApiResponse.ok(null);
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }
}
