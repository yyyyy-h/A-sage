package com.notesagent.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.support.PostgresTestContainer;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 认证与租户隔离的端到端测试（对应验收剧本 P2 的第 4–5 步）。
 *
 * <p>覆盖：登录、错误口令、账号枚举防护、未认证访问、登出、改密后会话全失效、
 * 以及"注册接口根本不存在"。
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthFlowTest {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        PostgresTestContainer.registerProperties(registry);
    }

    private static final String PASSWORD = "correct-horse-1";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserRepository users;

    @Autowired
    private PasswordHasher hasher;

    @Autowired
    private ObjectMapper objectMapper;

    private String createUser(String username) {
        UUID id = UUID.randomUUID();
        users.insert(id, username, hasher.hash(PASSWORD));
        return username;
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password)))
                .andExpect(status().isOk())
                .andReturn();
        var body = objectMapper.readTree(result.getResponse().getContentAsString());
        var expiry = java.time.Instant.parse(body.get("expiresAt").asText());
        assertThat(java.time.Duration.between(java.time.Instant.now(), expiry).toSeconds())
                .isBetween(604740L, 604800L);
        return body.get("token").asText();
    }

    @Test
    void browserSessionSurvivesNewRequestsAndRequiresExplicitHeader() throws Exception {
        String username = createUser("cookie_login");
        var result = mvc.perform(post("/api/auth/login").header("X-Notes-Session", "cookie")
                .contentType(APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(java.util.Map.of("username", username, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(result.getHeader("Set-Cookie")).contains("HttpOnly", "SameSite=Strict", "Max-Age=604800", "Path=/api");
        assertThat(objectMapper.readTree(result.getContentAsString()).has("token")).isFalse();
        var cookie = result.getCookie("notes_session");
        mvc.perform(get("/api/auth/me").cookie(cookie)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").cookie(cookie).header("X-Notes-Session", "cookie")).andExpect(status().isOk());
        var logout = mvc.perform(post("/api/auth/logout").cookie(cookie).header("X-Notes-Session", "cookie"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(logout.getHeader("Set-Cookie")).contains("Max-Age=0");
        mvc.perform(get("/api/auth/me").cookie(cookie).header("X-Notes-Session", "cookie")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("登录成功 → 拿到 token → /api/me 返回本人")
    void loginThenMe() throws Exception {
        String username = createUser("alice_login");
        String token = login(username, PASSWORD);

        assertThat(token).isNotBlank();

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(username))
                .andExpect(jsonPath("$.status").value("active"));
    }

    @Test
    @DisplayName("没有 token 访问受保护端点 → 401 AUTH_REQUIRED")
    void meWithoutTokenIsUnauthorized() throws Exception {
        mvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    @Test
    @DisplayName("伪造的 token → 401")
    void bogusTokenIsUnauthorized() throws Exception {
        mvc.perform(get("/api/me").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    @Test
    @DisplayName("口令错误与账号不存在返回同一个错误码（防账号枚举）")
    void wrongPasswordAndUnknownUserLookIdentical() throws Exception {
        String username = createUser("bob_login");

        mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"wrong-password\"}".formatted(username)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"nobody_here\",\"password\":\"whatever-1\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    @DisplayName("登出后 token 立即失效")
    void logoutRevokesToken() throws Exception {
        String username = createUser("carol_login");
        String token = login(username, PASSWORD);

        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("改密码后：旧会话全部失效，旧口令登不上，新口令能登")
    void changePasswordRevokesAllSessions() throws Exception {
        String username = createUser("dave_login");
        String token1 = login(username, PASSWORD);
        String token2 = login(username, PASSWORD);

        mvc.perform(post("/api/auth/password")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(APPLICATION_JSON)
                        .content("{\"oldPassword\":\"%s\",\"newPassword\":\"brand-new-pass-2\"}".formatted(PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reauthRequired").value(true));

        // 两个旧会话都应失效
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token2))
                .andExpect(status().isUnauthorized());

        // 旧口令失效、新口令可用
        mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD)))
                .andExpect(status().isUnauthorized());

        String newToken = login(username, "brand-new-pass-2");
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + newToken))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("注册接口不存在（D9：关闭注册）")
    void registerEndpointDoesNotExist() throws Exception {
        mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"eve\",\"password\":\"whatever-1\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    @DisplayName("健康检查仍然公开，不受认证影响")
    void healthStaysPublic() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
    }
}
