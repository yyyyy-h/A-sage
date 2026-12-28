package com.notesagent.terms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.PasswordHasher;
import com.notesagent.auth.UserRepository;
import com.notesagent.support.PostgresTestContainer;
import com.notesagent.tenant.TenantAwareJdbc;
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
 * 术语模型端到端测试（切片 2）。
 *
 * <p>重点验证三件容易做错的事：
 * <ol>
 *   <li>名称唯一性（别名不能撞别人的规范名）；</li>
 *   <li>计划层边的类型校验、自环与成环拒绝；</li>
 *   <li>队列顺序持久化 + 重复入队拒绝。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
class TermModelTest {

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

    @Autowired
    private TenantAwareJdbc tenantJdbc;

    // ---------- helpers ----------

    private String newUsername(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String login(String username) throws Exception {
        return login(username, UUID.randomUUID());
    }

    private String login(String username, UUID ownerId) throws Exception {
        users.insert(ownerId, username, hasher.hash(PASSWORD));
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("token").asText();
    }

    private String createTerm(String token, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/terms")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"name\":\"%s\"}".formatted(name)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asText();
    }

    private MvcResult createEdge(String token, String from, String to, String type) throws Exception {
        return mvc.perform(post("/api/edges/plan")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"fromTermId\":\"%s\",\"toTermId\":\"%s\",\"type\":\"%s\"}"
                                .formatted(from, to, type)))
                .andReturn();
    }

    @Test
    void graphReturnsMoreThanFiveHundredNodes() throws Exception {
        UUID ownerId = UUID.randomUUID();
        String token = login(newUsername("large_graph"), ownerId);
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update("""
                with inserted as (
                    insert into app.terms (id, owner_id)
                    select gen_random_uuid(), ? from generate_series(1, 501)
                    returning id, owner_id
                )
                insert into app.term_names (id, owner_id, term_id, name_key, display, kind, normalizer_version)
                select gen_random_uuid(), owner_id, id, id::text, id::text, 'canonical', 1 from inserted
                """, ownerId));
        mvc.perform(get("/api/graph").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes.length()").value(501))
                .andExpect(jsonPath("$.layout").value("dependency"));
    }

    // ---------- 术语与名称 ----------

    @Test
    @DisplayName("创建术语：规范名入库，返回 status=unknown")
    void createsTerm() throws Exception {
        String token = login(newUsername("t1"));

        mvc.perform(post("/api/terms").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"name\":\"幂等\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("unknown"))
                .andExpect(jsonPath("$.names[0].display").value("幂等"))
                .andExpect(jsonPath("$.names[0].kind").value("canonical"));
    }

    @Test
    @DisplayName("重复规范名（含空白/大小写差异）→ 409")
    void duplicateCanonicalNameRejected() throws Exception {
        String token = login(newUsername("t2"));
        createTerm(token, "Idempotency");

        mvc.perform(post("/api/terms").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"name\":\"  idempotency  \"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TERM_NAME_CONFLICT"));
    }

    @Test
    @DisplayName("给 A 加别名时，若该名字已是 B 的规范名 → 409（同表唯一键的核心价值）")
    void aliasCollidingWithOtherCanonicalRejected() throws Exception {
        String token = login(newUsername("t3"));
        createTerm(token, "幂等");
        String other = createTerm(token, "重试");

        mvc.perform(post("/api/terms/" + other + "/aliases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"alias\":\"幂等\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TERM_NAME_CONFLICT"));
    }

    @Test
    @DisplayName("别名可以正常添加，且能随术语一起返回")
    void addsAlias() throws Exception {
        String token = login(newUsername("t4"));
        String id = createTerm(token, "幂等");

        mvc.perform(post("/api/terms/" + id + "/aliases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"alias\":\"idempotency\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names.length()").value(2));
    }

    // ---------- 边 ----------

    @Test
    @DisplayName("计划层边：合法类型可创建")
    void createsPlanEdge() throws Exception {
        String token = login(newUsername("e1"));
        String from = createTerm(token, "重试");
        String to = createTerm(token, "幂等");

        MvcResult r = createEdge(token, from, to, "prerequisite");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.get("typeDisplay").asText()).isEqualTo("前提");
    }

    @Test
    @DisplayName("只允许知识层的类型（如 used_for）不能建计划边 → 400")
    void rejectsTypeNotAllowedOnPlanLayer() throws Exception {
        String token = login(newUsername("e2"));
        String from = createTerm(token, "A");
        String to = createTerm(token, "B");

        MvcResult r = createEdge(token, from, to, "used_for");
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString())
                .get("code").asText()).isEqualTo("EDGE_TYPE_INVALID");
    }

    @Test
    @DisplayName("自环被拒绝")
    void rejectsSelfLoop() throws Exception {
        String token = login(newUsername("e3"));
        String a = createTerm(token, "A");

        MvcResult r = createEdge(token, a, a, "prerequisite");
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString())
                .get("code").asText()).isEqualTo("EDGE_SELF_LOOP");
    }

    @Test
    @DisplayName("重复的边被拒绝")
    void rejectsDuplicateEdge() throws Exception {
        String token = login(newUsername("e4"));
        String a = createTerm(token, "A");
        String b = createTerm(token, "B");

        assertThat(createEdge(token, a, b, "prerequisite").getResponse().getStatus()).isEqualTo(200);
        MvcResult dup = createEdge(token, a, b, "prerequisite");
        assertThat(dup.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(dup.getResponse().getContentAsString())
                .get("code").asText()).isEqualTo("EDGE_DUPLICATE");
    }

    @Test
    @DisplayName("成环被拒绝：A→B、B→C 之后再建 C→A")
    void rejectsCycle() throws Exception {
        String token = login(newUsername("e5"));
        String a = createTerm(token, "A");
        String b = createTerm(token, "B");
        String c = createTerm(token, "C");

        assertThat(createEdge(token, a, b, "prerequisite").getResponse().getStatus()).isEqualTo(200);
        assertThat(createEdge(token, b, c, "prerequisite").getResponse().getStatus()).isEqualTo(200);

        MvcResult cycle = createEdge(token, c, a, "prerequisite");
        assertThat(cycle.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(cycle.getResponse().getContentAsString())
                .get("code").asText()).isEqualTo("EDGE_CYCLE");
    }

    // ---------- 队列 ----------

    @Test
    @DisplayName("术语同样受租户隔离：B 看不到 A 的术语，也不能拿 A 的术语建边")
    void termsAreIsolated() throws Exception {
        String alice = login(newUsername("isoA"));
        String bob = login(newUsername("isoB"));
        String aliceTerm = createTerm(alice, "A 的术语");

        mvc.perform(get("/api/terms").header("Authorization", "Bearer " + bob))
                .andExpect(jsonPath("$.total").value(0));

        mvc.perform(get("/api/terms/" + aliceTerm).header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());

        String bobTerm = createTerm(bob, "B 的术语");
        MvcResult r = createEdge(bob, bobTerm, aliceTerm, "prerequisite");
        assertThat(r.getResponse().getStatus()).isEqualTo(404);
    }

    // ---------- 繁简同形（R36）----------

    @Test
    @DisplayName("繁简同形：用繁体「冪等」也能查到简体「幂等」")
    void traditionalLookupHitsSimplified() throws Exception {
        String token = login(newUsername("sc1"));
        String id = createTerm(token, "幂等");

        mvc.perform(get("/api/terms/lookup").param("name", "冪等")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    @DisplayName("从一句话里认出已有术语（对LightRAG做一下展开 → LightRAG）")
    void resolveFromSentence() throws Exception {
        String token = login(newUsername("rs1"));
        String lightrag = createTerm(token, "LightRAG");
        createTerm(token, "RAG");

        mvc.perform(get("/api/terms/resolve").param("text", "对LightRAG做一下展开")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.display").value("LightRAG"))
                .andExpect(jsonPath("$.termId").value(lightrag));
    }
}
