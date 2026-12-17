package com.notesagent.auth;

import com.notesagent.api.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * 认证服务：登录、登出、改密码、会话解析。
 *
 * <p>时间来源：注入 {@link Clock}，既避免直接调用 `Instant.now()`（可测），
 * 也符合"M3 内核不读时钟、由调用方注入"的总体原则——这里是服务层，允许有 Clock。
 */
@Service
public class AuthService {

    /** 会话有效期。个人系统 30 天足够，且到期强制重新登录。 */
    public static final Duration SESSION_TTL = Duration.ofDays(7);

    /** 登录结果：token 明文只出现这一次。 */
    public record LoginResult(String token, Instant expiresAt, UUID userId, String username) {
    }

    private final UserRepository users;
    private final SessionRepository sessions;
    private final PasswordHasher hasher;
    private final Clock clock;

    public AuthService(UserRepository users, SessionRepository sessions, PasswordHasher hasher, Clock clock) {
        this.users = users;
        this.sessions = sessions;
        this.hasher = hasher;
        this.clock = clock;
    }

    public LoginResult login(String username, String rawPassword, String userAgent) {
        Optional<UserRepository.UserRow> found = users.findByUsername(username);

        if (found.isEmpty()) {
            // 跑一次假校验，抹平"用户不存在"与"密码错"的时间差
            hasher.dummyVerify();
            throw ApiException.invalidCredentials();
        }

        UserRepository.UserRow user = found.get();
        if (!"active".equals(user.status()) || !hasher.matches(rawPassword, user.passwordHash())) {
            throw ApiException.invalidCredentials();
        }

        String token = SessionToken.generate();
        Instant expiresAt = clock.instant().plus(SESSION_TTL);
        sessions.insert(UUID.randomUUID(), user.id(), SessionToken.hash(token), expiresAt, userAgent);
        return new LoginResult(token, expiresAt, user.id(), user.username());
    }

    /** 解析 token；无效/过期/已吊销一律返回 empty（不区分原因，防枚举）。 */
    public Optional<UUID> resolveUserId(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return sessions.findActiveByTokenHash(SessionToken.hash(token))
                .map(SessionRepository.SessionRow::userId);
    }

    public String currentUsername(UUID id) {
        return users.findById(id).filter(user -> "active".equals(user.status()))
                .map(UserRepository.UserRow::username)
                .orElseThrow(() -> ApiException.unauthorized("请先登录"));
    }

    /** 登出：吊销当前 token 对应的会话。已失效也不报错（幂等）。 */
    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        sessions.findActiveByTokenHash(SessionToken.hash(token))
                .ifPresent(s -> sessions.revoke(s.id()));
    }

    /** 改密码：校验旧密码 → 更新哈希 → 吊销该用户全部会话（含当前会话）。 */
    public void changePassword(UUID userId, String oldPassword, String newPassword) {
        UserRepository.UserRow user = users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("请先登录"));

        if (!hasher.matches(oldPassword, user.passwordHash())) {
            throw ApiException.badRequest("OLD_PASSWORD_MISMATCH", "原密码不正确");
        }
        if (newPassword == null || newPassword.length() < 8) {
            throw ApiException.badRequest("WEAK_PASSWORD", "新密码至少 8 位");
        }
        if (oldPassword.equals(newPassword)) {
            throw ApiException.badRequest("SAME_PASSWORD", "新密码不能与原密码相同");
        }

        users.updatePassword(userId, hasher.hash(newPassword));
        sessions.revokeAllForUser(userId);
    }
}
