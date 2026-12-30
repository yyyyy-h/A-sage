package com.notesagent.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.support.PostgresTestContainer;
import com.notesagent.tenant.TenantAwareJdbc;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "ACCOUNT_KEY_ENCRYPTION_KEY=1122334455667788990011223344556677889900112233445566778899001122",
    "TEACHING_SCENE_TOKEN=account-fixture-gateway", "agent.enabled=true"
})
@AutoConfigureMockMvc
class AccountModelKeysTest {
    private static final String PATH = "/api/account/deepseek";
    private static final String FAKE_KEY = "sk-fixture-never-real-key";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PostgresTestContainer.registerProperties(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private AuthService auth;
    @Autowired private UserRepository users;
    @Autowired private PasswordHasher hasher;
    @Autowired private TenantAwareJdbc db;
    @Autowired private AccountModelKeys keys;
    @Autowired private ObjectMapper mapper;

    @Test
    void credentialsAreEncryptedOwnerScopedAndNeverReturned() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        String first = login(owner);
        String second = login(other);
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/conversations/respond").header("Authorization", second)
                .contentType(APPLICATION_JSON).content("{\"text\":\"可以回复吗\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_KEY_REQUIRED"));
        var saved = mvc.perform(put(PATH).header("Authorization", first).contentType(APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("model", "deepseek-v4-pro", "enabled", true, "apiKey", FAKE_KEY))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(saved).doesNotContain(FAKE_KEY, "encryptedKey");
        byte[] ciphertext = db.inTenant(owner, sql -> sql.queryForObject(
                "select encrypted_key from app.account_deepseek_keys where owner_id = ?", byte[].class, owner));
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain(FAKE_KEY);
        mvc.perform(get(PATH).header("Authorization", second)).andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));
        var headers = new HttpHeaders();
        keys.forward(headers, owner);
        assertThat(headers.getFirst("X-Account-DeepSeek-Key")).isEqualTo(FAKE_KEY);
        assertThat(headers.getFirst("X-Account-DeepSeek-Model")).isEqualTo("deepseek-v4-pro");
        var otherHeaders = new HttpHeaders();
        assertThatThrownBy(() -> keys.forward(otherHeaders, other)).isInstanceOfSatisfying(ApiException.class,
                err -> assertThat(err.code()).isEqualTo("ACCOUNT_KEY_REQUIRED"));
        assertThat(otherHeaders).isEmpty();
        mvc.perform(put(PATH).header("Authorization", first).contentType(APPLICATION_JSON)
                .content("{\"model\":\"deepseek-flash\",\"enabled\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(true));
        var disabled = new HttpHeaders();
        assertThatThrownBy(() -> keys.forward(disabled, owner)).isInstanceOfSatisfying(ApiException.class,
                err -> assertThat(err.code()).isEqualTo("ACCOUNT_KEY_REQUIRED"));
        assertThat(disabled).isEmpty();
        mvc.perform(delete(PATH).header("Authorization", first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));
    }

    @Test
    void endpointSwitchRequiresItsOwnKey() throws Exception {
        var owner=UUID.randomUUID();
        String authHeader=login(owner);
        keys.save(owner,"deepseek-flash",true,FAKE_KEY);
        String url="http://127.0.0.1:8317/v1";
        assertThatThrownBy(()->keys.save(owner,"gpt",true,null,url,"light")).isInstanceOf(ApiException.class);
        assertThat(keys.status(owner).enabled()).isTrue();
        assertThatThrownBy(()->keys.save(owner,"gpt",true,FAKE_KEY,url+"/private","light")).isInstanceOf(ApiException.class);
        mvc.perform(put(PATH).header("Authorization",authHeader).contentType(APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("model","gpt-test","baseUrl",url,"enabled",true,
                        "effort","light","apiKey","test-route-key"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.routes.length()").value(2));
        var headers=new HttpHeaders();
        keys.forward(headers,owner);
        assertThat(headers.getFirst("X-Account-Effort")).isEqualTo("light");
        assertThat(headers.getFirst("X-Account-DeepSeek-Key")).isEqualTo("test-route-key");
        keys.save(owner,"deepseek-flash",true,null);
        var original=new HttpHeaders();
        keys.forward(original,owner);
        assertThat(original.getFirst("X-Account-DeepSeek-Key")).isEqualTo(FAKE_KEY);
    }

    @Test
    void previewListsModelsWithoutSaving() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String url="http://127.0.0.1:"+server.getAddress().getPort()+"/v1";
        server.createContext("/v1/models",exchange->{
            byte[] data="""
                    {"data":[{"id":"gpt-fixture"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,data.length);
            try(var body=exchange.getResponseBody()){body.write(data);}
        });
        server.start();
        try {
            org.springframework.test.util.ReflectionTestUtils.setField(keys,"endpoints",url);
            var owner=UUID.randomUUID();
            mvc.perform(post(PATH+"/test").header("Authorization",login(owner)).contentType(APPLICATION_JSON)
                    .content(mapper.writeValueAsString(Map.of("model","preview","baseUrl",url,"enabled",false,"apiKey",FAKE_KEY))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.models[0]").value("gpt-fixture"));
            assertThat(keys.status(owner).configured()).isFalse();
        } finally {
            server.stop(0);
            org.springframework.test.util.ReflectionTestUtils.setField(keys,"endpoints","");
        }
    }

    private String login(UUID owner) {
        String username = "acct-" + owner.toString().substring(0, 8);
        String password = "account-fixture-password";
        users.insert(owner, username, hasher.hash(password));
        return "Bearer " + auth.login(username, password, "test").token();
    }
}
