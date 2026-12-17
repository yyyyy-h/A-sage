package com.notesagent.api;

import com.notesagent.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseCookie;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口。
 *
 * <p>注意：**没有注册接口**（D9 关闭注册）。账号只能由管理入口创建，
 * 见 {@code tools/CreateUserRunner}（profile=create-user）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    public record LoginRequest(
            @NotBlank @Size(min = 3, max = 64) String username,
            @NotBlank @Size(max = 200) String password) {
    }

    public record ChangePasswordRequest(
            @NotBlank String oldPassword,
            @NotBlank @Size(min = 8, max = 200) String newPassword) {
    }

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    private void writeCookie(HttpServletRequest http, HttpServletResponse response, String token) {
        var cookie = ResponseCookie.from(SessionAuthFilter.COOKIE, token)
                .httpOnly(true).secure(http.isSecure()).sameSite("Strict").path("/api")
                .maxAge(token.isEmpty() ? java.time.Duration.ZERO : AuthService.SESSION_TTL).build();
        response.addHeader("Set-Cookie", cookie.toString());
        response.setHeader("Cache-Control", "no-store");
    }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody LoginRequest request,
                                     HttpServletRequest http, HttpServletResponse response) {
        AuthService.LoginResult result =
                authService.login(request.username(), request.password(), http.getHeader("User-Agent"));

        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", result.userId().toString());
        user.put("username", result.username());

        Map<String, Object> body = new LinkedHashMap<>();
        if (SessionAuthFilter.browser(http)) writeCookie(http, response, result.token());
        else body.put("token", result.token());
        body.put("expiresAt", result.expiresAt().toString());
        body.put("user", user);
        return body;
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest http, HttpServletResponse response) {
        Object token = http.getAttribute(SessionAuthFilter.ATTR_TOKEN);
        authService.logout(token == null ? null : token.toString());
        if (SessionAuthFilter.browser(http)) writeCookie(http, response, "");
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Map<String, String> me() {
        return Map.of("username", authService.currentUsername(com.notesagent.tenant.TenantContext.require()));
    }

    @PostMapping("/password")
    public Map<String, Object> changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        authService.changePassword(
                com.notesagent.tenant.TenantContext.require(),
                request.oldPassword(),
                request.newPassword());
        // 改密后所有会话（含当前）已吊销，客户端必须重新登录
        return Map.of("ok", true, "reauthRequired", true);
    }
}
