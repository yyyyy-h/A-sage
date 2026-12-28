package com.notesagent.notes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.PasswordHasher;
import com.notesagent.auth.UserRepository;
import com.notesagent.support.PostgresTestContainer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 笔记草稿与"采用入图谱"。
 *
 * <p>断言重点：采用是一个事务的四件事——笔记转正、概念入图谱、关系入图谱、冲突不覆盖。
 */
@SpringBootTest(properties = "agent.enabled=true")
@AutoConfigureMockMvc
@Import(NoteAdoptTest.StubConfig.class)
class NoteAdoptTest {

    static class StubNote implements NotePort {
        final AtomicInteger calls = new AtomicInteger();
        Draft next = new Draft(
                "幂等",
                "**结论：** 同一请求重复执行，状态不变。\n\n### 要点\n- 用于兜住重试",
                List.of(new Concept("幂等", "重复执行结果不变"),
                        new Concept("幂等键", "用于识别同一请求的标识")),
                List.of(new Relation("幂等键", "幂等", "used_for", "用幂等键去重")),
                "note-system-v2", "stub-model", new ToolRun(UUID.randomUUID(), 1, 18), null,
                new ObjectMapper().valueToTree(java.util.Map.of("topic", "幂等", "branches", List.of(
                        java.util.Map.of("label", "用法", "items", List.of("安全重试")),
                        java.util.Map.of("label", "实现", "items", List.of("用幂等键去重"))))));

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public Draft generate(String termName, String explanation, List<String> anchors) {
            calls.incrementAndGet();
            return next;
        }
    }

    @TestConfiguration
    static class StubConfig {
        @Bean
        @Primary
        StubNote stubNote() {
            return new StubNote();
        }
    }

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
    private StubNote stub;
    @Autowired
    private com.notesagent.tenant.TenantAwareJdbc tenantJdbc;
    @Autowired
    private NoteDraftOperations operations;
    @Autowired
    private com.notesagent.chat.ConversationRepository conversations;

    private java.util.UUID ownerId;

    private String login() throws Exception {
        String username = "nd_" + UUID.randomUUID().toString().substring(0, 8);
        ownerId = UUID.randomUUID();
        users.insert(ownerId, username, hasher.hash(PASSWORD));
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("token").asText();
    }

    /** 建词 + 入队 + 讲解（笔记草稿需要讲解原文）。 */
    private String explainedTerm(String token, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/terms").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"name\":\"%s\"}".formatted(name)))
                .andExpect(status().isOk()).andReturn();
        String id = objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asText();
        tenantJdbc.inTenant(ownerId, sql -> sql.update("""
                insert into app.session_steps(id,owner_id,objective_term_id,seq,explanation_text)
                values (?,?,?,1,?)
                """, UUID.randomUUID(), ownerId, UUID.fromString(id), "讲解原文"));
        return id;
    }

    private String createDraft(String token, String termId) throws Exception {
        MvcResult r = mvc.perform(post("/api/terms/" + termId + "/note-draft")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("noteId").asText();
    }

    @Test
    void conversationNoteMindMapSurvivesAdoptionAndCanBeReplayed() throws Exception {
        String token = login();
        var created = mvc.perform(post("/api/conversations").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"title\":\"重试讨论\"}"))
                .andExpect(status().isOk()).andReturn();
        var conversation = UUID.fromString(objectMapper.readTree(created.getResponse().getContentAsString()).path("id").asText());
        UUID requestId = UUID.randomUUID();
        conversations.appendMessage(ownerId, conversation, UUID.randomUUID(), "agent", "重复执行产生相同结果。", null);
        conversations.appendMessage(ownerId, conversation, requestId, "you", "生成笔记和思维导图", null);
        var request = post("/api/notes/conversation-draft").header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", UUID.randomUUID()).contentType(APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(java.util.Map.of(
                        "conversationId", conversation, "sourceMessageId", requestId)));
        var draft = mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.mindMap.branches.length()").value(2)).andReturn();
        var noteId = objectMapper.readTree(draft.getResponse().getContentAsString()).path("noteId").asText();
        mvc.perform(post("/api/notes/" + noteId + "/adopt").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/notes/" + noteId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mindMap.topic").value("幂等"));
        mvc.perform(patch("/api/notes/" + noteId).header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"body\":\"<p>更新后的正文</p>\",\"bodyFormat\":\"html\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body").value("<p>更新后的正文</p>"))
                .andExpect(jsonPath("$.mindMap.branches[0].items[0]").value("安全重试"));
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.noteId").value(noteId));
    }

    @Test
    void recoversCommittedDraftWithoutGeneratingAgain() throws Exception {
        String token = login();
        String term = explainedTerm(token, "幂等");
        UUID operation = UUID.randomUUID();
        var request = post("/api/terms/" + term + "/note-draft")
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", operation);
        int callsBefore = stub.calls.get();
        String first = mvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString()).isEqualTo(first));
        assertThat(stub.calls.get()).isEqualTo(callsBefore + 1);
        UUID noteId = UUID.fromString(objectMapper.readTree(first).path("noteId").asText());
        String provenance = tenantJdbc.readInTenant(ownerId, jdbc -> jdbc.queryForObject(
                "select provenance::text from app.notes where owner_id = ? and id = ?",
                String.class, ownerId, noteId));
        JsonNode metadata = objectMapper.readTree(provenance);
        assertThat(metadata.path("operation_id").asText()).isEqualTo(operation.toString());
        assertThat(metadata.at("/tool/call_id").asText()).isEqualTo(stub.next.toolRun().callId().toString());
        mvc.perform(post("/api/terms/" + UUID.randomUUID() + "/note-draft")
                        .header("Authorization", "Bearer " + token).header("Idempotency-Key", operation))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOTE_OPERATION_CONFLICT"));
    }

    @Test
    void replacesExpiredLeaseAndRollsBackReceiptWhenDraftInsertFails() throws Exception {
        String token = login();
        String term = explainedTerm(token, "幂等");
        UUID operation = UUID.randomUUID();
        UUID firstLease = operations.claim(ownerId, operation, UUID.fromString(term), null).leaseId();
        var request = post("/api/terms/" + term + "/note-draft")
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", operation);
        mvc.perform(request).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOTE_OPERATION_RUNNING"));
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update("""
                update app.note_draft_operations set lease_until = now() - interval '1 second'
                where owner_id = ? and operation_id = ?
                """, ownerId, operation));
        UUID newLease = operations.claim(ownerId, operation, UUID.fromString(term), null).leaseId();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> operations.complete(ownerId, operation, firstLease, UUID.randomUUID(), () -> {}))
                .isInstanceOf(com.notesagent.api.ApiException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> operations.complete(ownerId, operation, newLease, UUID.randomUUID(),
                        () -> { throw new IllegalStateException("insert failed"); }))
                .isInstanceOf(IllegalStateException.class);
        operations.release(ownerId, operation, newLease);
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("draft"));
    }

    @Test
    @DisplayName("采用：笔记转正 + 概念入图谱 + 关系入图谱（同一事务）")
    void adoptPromotesNoteAndGraph() throws Exception {
        String token = login();
        String term = explainedTerm(token, "幂等");
        String note = createDraft(token, term);

        mvc.perform(post("/api/notes/" + note + "/adopt").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.createdTerms").value(1))
                .andExpect(jsonPath("$.createdEdges").value(1));

        // 概念进了图谱（幂等键）
        MvcResult terms = mvc.perform(get("/api/terms").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        assertThat(objectMapper.readTree(terms.getResponse().getContentAsString())
                .get("total").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("重复采用是幂等的")
    void adoptTwiceIsIdempotent() throws Exception {
        String token = login();
        String term = explainedTerm(token, "幂等");
        String note = createDraft(token, term);

        mvc.perform(post("/api/notes/" + note + "/adopt").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(post("/api/notes/" + note + "/adopt").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyAdopted").value(true));
    }

    @Test
    @DisplayName("与已有关系方向相反 → 跳过并报告冲突，不覆盖")
    void reversedRelationIsReportedNotOverwritten() throws Exception {
        String token = login();
        String term = explainedTerm(token, "幂等");
        // 先手工建立相反方向：幂等 -[used_for]-> 幂等键
        // knowledge 层还没有对外 HTTP 入口（切片 2 只开放 plan 层），测试里直接写库造冲突
        String keyTerm = UUID.randomUUID().toString();
        tenantJdbc.inTenant(ownerId, jdbc -> {
            jdbc.update("insert into app.terms (id, owner_id) values (?, ?)",
                    UUID.fromString(keyTerm), ownerId);
            jdbc.update("insert into app.term_names "
                            + "(id, owner_id, term_id, name_key, display, kind, normalizer_version) "
                            + "values (?, ?, ?, ?, ?, 'canonical', 1)",
                    UUID.randomUUID(), ownerId, UUID.fromString(keyTerm),
                    "幂等键", "幂等键");
            jdbc.update("insert into app.edges "
                            + "(id, owner_id, layer, type_code, from_term_id, to_term_id, created_by) "
                            + "values (?, ?, 'knowledge', 'used_for', ?, ?, 'user')",
                    UUID.randomUUID(), ownerId, UUID.fromString(term),
                    UUID.fromString(keyTerm));
            return null;
        });

        String note = createDraft(token, term);
        MvcResult r = mvc.perform(post("/api/notes/" + note + "/adopt")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();

        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.get("createdEdges").asInt()).isZero();
        assertThat(body.get("conflicts").size()).isEqualTo(1);
    }
}
