package com.notesagent.api;

import com.notesagent.auth.AuthService;
import com.notesagent.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 会话认证过滤器。
 *
 * <p>职责很窄：**只解析 token 并建立租户上下文**，不做"要不要拦"的判断。
 * 是否必须登录由各控制器显式调用 {@link TenantContext#require()} 决定——
 * 这样"公开端点"与"受保护端点"的差异在校验点上一目了然，而不是藏在过滤器白名单里。
 *
 * <p>请求结束必定清除上下文（finally），避免线程复用导致串号。
 */
@Component
@Order(1)
public class SessionAuthFilter extends OncePerRequestFilter {

    /** 把原始 token 挂在请求上，供登出/改密码使用。 */
    public static final String ATTR_TOKEN = "notesagent.token";

    static final String COOKIE = "notes_session";

    // Only explicit same-origin API requests opt into ambient browser credentials.
    static boolean browser(HttpServletRequest request) {
        return "cookie".equals(request.getHeader("X-Notes-Session"));
    }

    private final AuthService authService;

    public SessionAuthFilter(AuthService authService) {
        this.authService = authService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = extractToken(request);
        if (token != null) {
            authService.resolveUserId(token).ifPresent(userId -> {
                TenantContext.set(userId);
                request.setAttribute(ATTR_TOKEN, token);
            });
        }
        try {
            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    private String extractToken(HttpServletRequest request) {
        if (browser(request)) {
            if (request.getCookies() != null) {
                for (var cookie : request.getCookies()) {
                    if (COOKIE.equals(cookie.getName())) return cookie.getValue();
                }
            }
            return null;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        String token = header.substring("Bearer ".length()).trim();
        return token.isEmpty() ? null : token;
    }
}
