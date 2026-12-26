package com.notesagent.notes;

import com.notesagent.chat.MemoryWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.PasswordHasher;
import com.notesagent.auth.UserRepository;
import com.notesagent.chat.UserMemory;
import com.notesagent.support.PostgresTestContainer;
import com.notesagent.tenant.TenantAwareJdbc;
import java.time.LocalDate;
import java.util.List;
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
 * 笔记本：分层、计数、按笔记本过滤、删除后笔记回到"未分类"。
 */
@SpringBootTest
@AutoConfigureMockMvc
class NotebookTest {

    private static final String PASSWORD = "correct-horse-1";

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        PostgresTestContainer.registerProperties(registry);
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private UserRepository users;
    @Autowired
    private PasswordHasher hasher;
    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private NoteRepository notes;

    @Autowired
    private NoteMemoryJobs memoryJobs;
    @Autowired
    private UserMemory memory;
    @Autowired
    private TenantAwareJdbc tenantJdbc;

    private String login() throws Exception {
        return login(UUID.randomUUID());
    }

    private String login(UUID ownerId) throws Exception {
        String username = "nb_" + UUID.randomUUID().toString().substring(0, 8);
        users.insert(ownerId, username, hasher.hash(PASSWORD));
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(username, PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("token").asText();
    }

    private String createNotebook(String token, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/notebooks").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"name\":\"%s\"}".formatted(name)))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asText();
    }

    private void createNote(String token, String title, String notebookId) throws Exception {
        mvc.perform(post("/api/notes").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"title\":\"%s\",\"body\":\"x\",\"notebookId\":%s}"
                                .formatted(title,
                                        notebookId == null ? "null" : "\"" + notebookId + "\"")))
                .andExpect(status().isOk());
    }

    @Test
    void noteMemoryPublishesOnlyLatestAuthorizedVersionAndHonorsManualEdits() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID book = UUID.fromString(createNotebook(login(owner), "复盘"));
        UUID note = UUID.randomUUID();
        memory.setNotebook(owner, book, true);
        notes.insert(note, owner, "复盘", "晚上加班", book, "markdown", "Asia/Shanghai");
        assertThat(memoryJobs.claim()).isEmpty();

        memory.setAutomaticNotebook(owner, book, true);
        notes.update(owner, note, "复盘", "这周晚上加班", "markdown");
        var staleJob = claimMemory(owner, note);
        assertThat(memoryJobs.read(staleJob).orElseThrow().body()).isEqualTo("这周晚上加班");
        notes.update(owner, note, "复盘", "晚上继续加班", "markdown");
        var today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var signal = new MemoryWriter.NoteSignal("recent", "加班", "晚间无空", "晚上继续加班", today, today.plusDays(6), null);
        memoryJobs.complete(staleJob, List.of(signal));
        assertThat(memory.confirmedRecent(owner, today)).isEmpty();

        var current = claimMemory(owner, note);
        memoryJobs.complete(current, List.of(signal,
                new MemoryWriter.NoteSignal("preference", "举例", "喜欢先看例子", "喜欢先看例子", today, null, null)));
        var active = memory.confirmedRecent(owner, today).getFirst();
        assertThat(active.sourceNoteId()).isEqualTo(note);
        assertThat(active.expiresOn()).isEqualTo(today.plusDays(6));
        assertThat(memory.confirmedRecent(owner, today.plusDays(7))).isEmpty();
        assertThat(memory.confirmed(owner)).isEmpty();
        assertThat((List<?>) memory.settings(owner).get("entries")).hasSize(2);
        assertThat(memory.graphContext(owner)).singleElement().satisfies(entry -> {
            assertThat(entry).containsEntry("noteId", note).containsEntry("sourceVersion", current.revision());
            assertThat(entry).containsEntry("content", "晚间无空").doesNotContainKey("body");
        });

        UUID followUp = UUID.randomUUID();
        notes.insert(followUp, owner, "隔天", "加班结束了", book, "markdown", "Asia/Shanghai");
        var replacement = new MemoryWriter.NoteSignal("recent", "加班", "学习已恢复", "加班结束了", today,
                today.plusDays(6), active.id());
        memoryJobs.complete(claimMemory(owner, followUp), List.of(replacement));
        assertThat(memory.confirmedRecent(owner, today)).extracting(UserMemory.Entry::content)
                .containsExactly("学习已恢复");
        memory.pauseAutomaticNote(owner, followUp, true);
        assertThat(memory.confirmedRecent(owner, today)).extracting(UserMemory.Entry::content)
                .containsExactly("晚间无空");

        memory.save(owner, active.id(), "recent", "用户已纠正", today, note);
        notes.update(owner, note, "复盘", "晚上继续加班。", "markdown");
        memoryJobs.complete(claimMemory(owner, note), List.of(signal));
        assertThat(memory.confirmedRecent(owner, today)).extracting(UserMemory.Entry::content)
                .containsExactly("用户已纠正");
        memory.remove(owner, active.id());
        notes.update(owner, note, "复盘", "晚上继续加班！", "markdown");
        memoryJobs.complete(claimMemory(owner, note), List.of(signal));
        assertThat(memory.confirmedRecent(owner, today)).isEmpty();

        notes.update(owner, note, "复盘", "项目有了进展", "markdown");
        var revoked = claimMemory(owner, note);
        memory.setNote(owner, note, false);
        assertThat(memoryJobs.read(revoked)).isEmpty();
        memoryJobs.complete(revoked, List.of(new MemoryWriter.NoteSignal("recent", "项目", "项目有进展", "项目有了进展",
                today, today.plusDays(6), null)));
        assertThat(memory.confirmedRecent(owner, today)).isEmpty();
        assertThat(memory.graphContext(owner)).isEmpty();
        int graphJobs = tenantJdbc.inTenant(owner, sql -> sql.queryForObject(
                "select count(*) from app.profile_graph_jobs where owner_id = ?", Integer.class, owner));
        assertThat(graphJobs).isEqualTo(1);
    }

    private NoteMemoryJobs.Job claimMemory(UUID owner, UUID note) {
        int changed = tenantJdbc.inTenant(owner, sql -> sql.update("""
                update app.note_memory_jobs set next_attempt = now() where owner_id = ? and note_id = ?
                """, owner, note));
        assertThat(changed).isEqualTo(1);
        var job = memoryJobs.claim().orElseThrow();
        assertThat(job.note()).isEqualTo(note);
        return job;
    }

    @Test
    @DisplayName("笔记进笔记本后，按笔记本过滤只返回它")
    void notesAreFiledUnderNotebook() throws Exception {
        String token = login();
        String nb = createNotebook(token, "人际沟通");
        createNote(token, "对话开场", nb);
        createNote(token, "未分类的笔记", null);

        mvc.perform(get("/api/notes?notebookId=" + nb).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].title").value("对话开场"));

        mvc.perform(get("/api/notes?unfiled=true").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].title").value("未分类的笔记"));
    }

    @Test
    @DisplayName("笔记本列表带笔记数")
    void listCountsNotes() throws Exception {
        String token = login();
        String nb = createNotebook(token, "Agent 技术");
        createNote(token, "RAG", nb);
        createNote(token, "LightRAG", nb);

        mvc.perform(get("/api/notebooks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].name").value("Agent 技术"))
                .andExpect(jsonPath("$.items[0].noteCount").value(2));
    }

    @Test
    void agentCategoryIncludesOldAssignmentsAndExcludesDeletedNotes() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        String other = login();
        UUID note = UUID.randomUUID();
        String notebook = createNotebook(token, "个人笔记");
        createNote(token, "手写笔记", notebook);
        notes.insertDraft(note, owner, "Agent 笔记", "正文", null, "{}", "{}");
        notes.markActive(owner, note);
        notes.moveToNotebook(owner, note, UUID.fromString(notebook));

        mvc.perform(get("/api/notes?agentGenerated=true").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(note.toString()));
        mvc.perform(get("/api/notes?notebookId=" + notebook).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].source").value("user"));
        mvc.perform(get("/api/notebooks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentCount").value(1))
                .andExpect(jsonPath("$.items[0].noteCount").value(1));
        mvc.perform(delete("/api/notes/" + note).header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/notes/" + note).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/notes?agentGenerated=true").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/notebooks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentCount").value(0));
    }

    @Test
    @DisplayName("删除笔记本：笔记移到未分类，不消失")
    void deletingNotebookKeepsNotes() throws Exception {
        String token = login();
        String nb = createNotebook(token, "临时本");
        createNote(token, "重要笔记", nb);

        mvc.perform(delete("/api/notebooks/" + nb).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mvc.perform(get("/api/notes?unfiled=true").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].title").value("重要笔记"));
    }

    @Test
    @DisplayName("同一用户不能建重名笔记本")
    void duplicateNameRejected() throws Exception {
        String token = login();
        createNotebook(token, "重名");
        mvc.perform(post("/api/notebooks").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"name\":\"重名\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("移动笔记到另一个笔记本")
    void moveNoteBetweenNotebooks() throws Exception {
        String token = login();
        String a = createNotebook(token, "A 本");
        String b = createNotebook(token, "B 本");
        createNote(token, "会移动的笔记", a);

        MvcResult list = mvc.perform(get("/api/notes?notebookId=" + a)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        String noteId = objectMapper.readTree(list.getResponse().getContentAsString())
                .get("items").get(0).get("id").asText();

        mvc.perform(patch("/api/notes/" + noteId + "/notebook")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"notebookId\":\"" + b + "\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/notes?notebookId=" + b).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        assertThat(objectMapper.readTree(
                        mvc.perform(get("/api/notes?notebookId=" + a)
                                        .header("Authorization", "Bearer " + token))
                                .andReturn().getResponse().getContentAsString())
                .get("total").asInt()).isZero();
    }
}
