package com.notesagent.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.AccountModelKeys;
import com.notesagent.auth.PasswordHasher;
import com.notesagent.auth.UserRepository;
import com.notesagent.support.PythonWorkflowTestContainer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** 多会话：持久化、标题自动生成、跨用户隔离。 */
@SpringBootTest
@AutoConfigureMockMvc
class ConversationTest {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        PythonWorkflowTestContainer.registerProperties(registry);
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
    private com.notesagent.tenant.TenantAwareJdbc tenantJdbc;

    @Autowired
    private ConversationRepository conversations;

    @Autowired
    private com.notesagent.study.LearningPreferences.Store preferences;
    @Autowired
    private com.notesagent.study.LearningPreferenceEvidence learningEvidence;
    @Autowired
    private com.notesagent.study.SessionRepository studySessions;
    @Autowired
    private com.notesagent.study.StudyWorkflowClient workflow;
    @Autowired
    private com.notesagent.terms.TermRepository terms;
    @Autowired
    private com.notesagent.study.StudyDataAccess studyData;
    @Autowired
    private com.notesagent.ask.AskService studyAnswers;
    @Autowired
    private UserMemory userMemory;
    @Autowired
    private WorkspaceReads reads;
    @Autowired
    private MemoryWriter writer;
    @Autowired
    private DialogueProfileJobs profileJobs;

    @Autowired
    private com.notesagent.notes.NoteRepository notes;
    @Autowired
    private com.notesagent.study.StepRepository steps;
    @Autowired
    private com.notesagent.notes.NoteDraftOperations draftOperations;
    @Autowired
    private com.notesagent.goal.GoalService goals;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void planningContinuesWithoutAViewerAndPersistsOneRestorableCard(boolean manual) throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        String auth = "Bearer " + token;
        UUID conversation = UUID.fromString(createConversation(token));
        UUID message = UUID.randomUUID();
        UUID handoff = manual ? null : UUID.randomUUID();
        String goal = "可见性";
        conversations.appendMessage(owner, conversation, message, "you", manual ? goal : "我想系统学习可见性", null);
        var gateway = org.mockito.Mockito.mock(DialogueService.class);
        var planner = org.mockito.Mockito.mock(com.notesagent.goal.GoalService.class);
        if (!manual) {
            org.mockito.Mockito.when(gateway.respondToMessage(org.mockito.ArgumentMatchers.eq(owner),
                    org.mockito.ArgumentMatchers.eq(conversation), org.mockito.ArgumentMatchers.isNull(),
                    org.mockito.ArgumentMatchers.eq(message), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.eq("UTC"), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(java.util.Map.of(
                            "action", "study", "goal", goal, "studyHandoffId", handoff.toString()));
        }
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.when(planner.proposeForOwner(owner, goal, conversation, handoff)).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(8, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var node = new com.notesagent.goal.PlanPort.Node(goal, "unknown", "目标", "", "");
            return new com.notesagent.goal.PlanPort.Plan(goal, java.util.List.of(node), java.util.List.of(),
                    java.util.List.of(goal), "合成规划");
        });
        var service = new DialogueTurns(tenantJdbc, gateway, null, objectMapper, planner, conversations);
        String history = "/api/conversations/" + conversation + "/messages";
        String task = "$.tasks['" + message + "']";
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            service.stream(conversation, message, null, "UTC", null, manual);
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            mvc.perform(get(history).header("Authorization", auth)).andExpect(status().isOk())
                    .andExpect(jsonPath(task + ".stage").value("plan"));
            com.notesagent.tenant.TenantContext.set(owner);
            service.stream(conversation, message, null, "UTC", null, manual);
            release.countDown();
            JsonNode loaded = objectMapper.createObjectNode();
            for (int i = 0; i < 50; i++) {
                loaded = objectMapper.readTree(mvc.perform(get(history).header("Authorization", auth))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
                if ("completed".equals(loaded.path("tasks").path(message.toString()).path("state").asText())) break;
                Thread.sleep(50);
            }
            assertThat(loaded.path("items")).hasSize(2);
            var card = objectMapper.readTree(loaded.path("items").get(1).path("meta").asText());
            assertThat(card.path("state").asText()).isEqualTo("pending");
            assertThat(card.path("restorable").asBoolean()).isTrue();
            assertThat(card.path("sourceMessageId").asText()).isEqualTo(message.toString());
            if (!manual) {
                assertThat(card.at("/plan/studyHandoffId").asText()).isEqualTo(handoff.toString());
            } else {
                org.mockito.Mockito.verify(gateway).enqueueProfileAnalysis(
                        owner, message, LocalDate.now(ZoneOffset.UTC));
                org.mockito.Mockito.verifyNoMoreInteractions(gateway);
            }
            com.notesagent.tenant.TenantContext.set(owner);
            service.stream(conversation, message, null, "UTC", null, manual);
            org.mockito.Mockito.verify(planner).proposeForOwner(owner, goal, conversation, handoff);
        } finally {
            release.countDown();
            com.notesagent.tenant.TenantContext.clear();
        }
    }

    @Test
    void graphReadsBothKindsInOneSnapshotWithSeparateLimits() throws Exception {
        UUID owner = UUID.randomUUID();
        login(owner);
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1);
        for (int i = 0; i < 41; i++)
            userMemory.save(owner, null, "preference", "习惯" + i, day, null);
        userMemory.save(owner, null, "recent", "当天进展", day, null);
        userMemory.save(owner, null, "recent", "过期进展", day.minusDays(30), null);
        var graph = userMemory.graphContext(owner);
        assertThat(graph).hasSize(41);
        assertThat(graph.getLast()).containsEntry("content", "当天进展");
        assertThat(graph.subList(0, 40)).allSatisfy(item -> assertThat(item).containsEntry("kind", "preference"));
    }

    @Test
    void sharedMemoryReflectsEditsAndHonorsPlanningScope() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        String key = "rule:" + UUID.randomUUID();
        userMemory.save(owner, null, "preference", "先处理重要事项", day, null);
        var id = userMemory.confirmed(owner).getFirst().id();
        for (var value : List.of("会议间隔十五分钟", "会议间隔半小时", "")) {
            mvc.perform(put("/api/workspace/planning-review/setting").header("Authorization", "Bearer " + token)
                    .contentType(APPLICATION_JSON).content(objectMapper.writeValueAsBytes(
                            java.util.Map.of("key", key, "value", value)))).andExpect(status().isNoContent());
            var input = new java.util.HashMap<String,Object>();
            userMemory.addConversationContext(input, owner, day, "", true);
            assertThat(input.get("planningRules")).isEqualTo(value.isEmpty() ? null : List.of(value));
            var study = new java.util.HashMap<String,Object>();
            userMemory.addConversationContext(study, owner, day, "", false);
            assertThat(study).doesNotContainKey("planningRules");
            assertThat(study.get("userMemory")).isEqualTo(input.get("userMemory"));
            assertThat(study.get("recentStatus")).isEqualTo(input.get("recentStatus"));
        }
        userMemory.save(owner, id, "preference", "上午留白", day, null);
        for (var audience : ContextBuilder.Audience.values()) {
            assertThat(userMemory.snapshot(owner, day, audience, "").stable())
                    .extracting(UserMemory.Entry::content).containsExactly("上午留白");
        }
        userMemory.remove(owner, id);
        for (var audience : ContextBuilder.Audience.values()) {
            assertThat(userMemory.snapshot(owner, day, audience, "").stable()).isEmpty();
        }
    }

    @Test
    void memoryCandidatesAreVisibleAfterFirstEvidenceAndNeedConfirmationToBeUsed() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID conversation = UUID.fromString(createConversation(token));
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        String text = "我喜欢做木工";
        var signal = objectMapper.createObjectNode().put("kind", "interest").put("content", "喜欢做木工")
                .put("evidence", text);
        conversations.appendMessage(owner, conversation, first, "you", text, null);
        writer.recordSignal(owner, first, text, today, signal);
        writer.recordSignal(owner, first, text, today, signal);
        var delayed = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, delayed, "you", text, null);
        assertThat(writer.recordSignal(owner, delayed, text, today.minusDays(1), signal)).isZero();
        mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].state").value("candidate"))
                .andExpect(jsonPath("$.entries[0].evidence").value(text));
        assertThat(userMemory.confirmed(owner)).isEmpty();
        String next = "最近做木工很开心";
        conversations.appendMessage(owner, conversation, second, "you", next, null);
        writer.recordSignal(owner, second, next, today, signal.put("evidence", next));
        assertThat(userMemory.confirmed(owner)).isEmpty();
        MvcResult listed = mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.entries[0].state").value("candidate")).andReturn();
        UUID id = UUID.fromString(objectMapper.readTree(listed.getResponse().getContentAsByteArray())
                .at("/entries/0/id").asText());
        userMemory.save(owner, id, "interest", "喜欢做木工", today, null);
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly("喜欢做木工");
        userMemory.remove(owner, id);
        assertThat(userMemory.confirmed(owner)).isEmpty();
    }

    @Test
    void dialogueRecentSelfReportIsUsableButIndirectClueNeedsConfirmation() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID conversation = UUID.fromString(createConversation(token));
        var today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        for (String basis : java.util.List.of("self_statement", "contextual_clue")) {
            UUID message = UUID.randomUUID();
            String text = basis.equals("self_statement") ? "我现在很痛苦" : "书摊开了好久，一页也没翻";
            conversations.appendMessage(owner, conversation, message, "you", text, null);
            var signal = objectMapper.createObjectNode().put("kind", "recent").put("content", text)
                    .put("basis", basis).put("evidence", text).put("explicit", false);
            writer.recordSignal(owner, message, text, today, signal);
            writer.recordSignal(owner, message, text, today, signal);
        }
        assertThat(userMemory.confirmedRecent(owner, today)).extracting(UserMemory.Entry::content)
                .containsExactly("我现在很痛苦");
        var clue = userMemory.relevant(owner, today, "读书").stream().filter(e -> "candidate".equals(e.state())).findFirst().orElseThrow();
        assertThat(UserMemory.graphEntry(clue)).containsEntry("preliminary", true);
        String correction = "是在等新版材料，今天能集中精神";
        var correctionId = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, correctionId, "you", correction, null);
        var corrected = objectMapper.createObjectNode().put("kind", "recent").put("basis", "self_statement")
                .put("evidence", correction).put("content", correction).put("revises", clue.id().toString());
        writer.recordSignal(owner, correctionId, correction, today, corrected);
        assertThat(userMemory.relevant(owner, today, "学习")).extracting(UserMemory.Entry::content)
                .contains(correction).doesNotContain(clue.content());
        assertThat(userMemory.confirmedRecent(owner, today.plusDays(7))).isEmpty();
        mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[?(@.state == 'candidate')]").isEmpty());
    }

    @Test
    void oppositeProfileAcrossTopicsRequiresExplicitVerifiedReplacement() throws Exception {
        var owner = UUID.randomUUID();
        var token = login(owner);
        var conversation = UUID.fromString(createConversation(token));
        var day = java.time.LocalDate.now();
        UUID previous = null;
        for (String text : List.of("我喜欢上午写作", "我不再喜欢上午写作")) {
            var message = UUID.randomUUID();
            conversations.appendMessage(owner, conversation, message, "you", text, null);
            var signal = objectMapper.createObjectNode().put("kind", "tendency").put("basis", "contextual_pattern")
                    .put("content", text).put("evidence", text);
            signal.putObject("inference").put("topic", previous == null ? "工作时段" : "写作习惯").putArray("supporting");
            assertThat(writer.recordSignal(owner, message, text, day, signal)).isOne();
            var row = userMemory.relevant(owner, day, text).stream()
                    .filter(e -> "candidate".equals(e.state())).findFirst().orElseThrow();
            if (previous == null) {
                previous = row.id();
                userMemory.save(owner, previous, "tendency", text, day, null);
                continue;
            }
            assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("changes").path(row.id().toString()).asText())
                    .isEqualTo(previous.toString());
            var context = new java.util.HashMap<String,Object>();
            userMemory.snapshot(owner, day, ContextBuilder.Audience.CHIEF, text).forChief(context);
            assertThat(context.toString()).contains("needsCheck=true").doesNotContain(text);
            var body = objectMapper.createObjectNode().put("kind", "tendency").put("content", text)
                    .put("observedOn", day.toString()).put("expectedMessage", message.toString())
                    .put("previous", previous.toString()).put("previousContent", "过期的原判断");
            String path = "/api/user-memory/" + row.id();
            mvc.perform(put(path).header("Authorization", "Bearer " + token).contentType("application/json")
                    .content(body.toString())).andExpect(status().isConflict());
            assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::id).containsExactly(previous);
            body.put("previousContent", "我喜欢上午写作");
            mvc.perform(put(path).header("Authorization", "Bearer " + token).contentType("application/json")
                    .content(body.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.changes").isEmpty());
            assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly(text);
            assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("versions")
                    .path(row.id().toString()).get(0).path("id").asText()).isEqualTo(previous.toString());
        }
    }

    @Test
    void reviewingAChangeKeepsPreviousWithoutBlockingFutureEvidence() throws Exception {
        var owner = UUID.randomUUID();
        var token = login(owner);
        var conversation = UUID.fromString(createConversation(token));
        var day = java.time.LocalDate.now();
        var signal = objectMapper.createObjectNode().put("kind", "tendency").put("basis", "contextual_pattern");
        signal.putObject("inference").put("topic","工作时段").putArray("supporting");
        UUID previous = null;
        for (String text : List.of("通常会上午写作", "晚上更容易开始", "下午写作更顺利")) {
            var message = UUID.randomUUID();
            conversations.appendMessage(owner, conversation, message, "you", text, null);
            assertThat(writer.recordSignal(owner, message, text, day, signal.put("content", text).put("evidence", text))).isOne();
            var row = userMemory.relevant(owner, day, text).stream()
                    .filter(e -> "candidate".equals(e.state())).findFirst().orElseThrow();
            if (previous == null) {
                previous = row.id();
                userMemory.save(owner, previous, "tendency", text, day, null);
                continue;
            }
            var changes = objectMapper.valueToTree(userMemory.settings(owner)).path("changes");
            assertThat(changes.path(row.id().toString()).asText()).isEqualTo(previous.toString());
            var context = new java.util.HashMap<String,Object>();
            userMemory.snapshot(owner, day, ContextBuilder.Audience.CHIEF, text).forChief(context);
            assertThat(context.toString()).contains("needsCheck=true").doesNotContain(text);
            var url = "/api/user-memory/" + row.id() + "/keep-previous?previous=" + previous + "&message=";
            mvc.perform(post(url + UUID.randomUUID()).header("Authorization", "Bearer " + token))
                    .andExpect(status().isConflict());
            mvc.perform(post(url + message).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.changes").isEmpty());
            assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::id).containsExactly(previous);
        }
    }

    @Test
    void topicCanEvolveAcrossThreeConfirmationsWithoutRestoringDismissedMemory() throws Exception {
        var owner = UUID.randomUUID();
        var conversation = UUID.fromString(createConversation(login(owner)));
        var day = java.time.LocalDate.now();
        var signal = objectMapper.createObjectNode().put("kind", "tendency").put("basis", "contextual_pattern");
        signal.putObject("inference").put("topic","工作时段").putArray("supporting");
        UUID latest = null;
        for (int i = 0; i < 3; i++) {
            var message = UUID.randomUUID();
            String text = "工作时段选择" + i;
            conversations.appendMessage(owner, conversation, message, "you", text, null);
            assertThat(writer.recordSignal(owner, message, text, day, signal.put("evidence", text).put("content", text))).isOne();
            var candidate = userMemory.relevant(owner, day, text).stream()
                    .filter(e -> "candidate".equals(e.state())).findFirst().orElseThrow();
            assertThat(candidate.knowledge()).isEqualTo("inference");
            latest = candidate.id();
            userMemory.save(owner, latest, "tendency", text, day, null);
            var active = userMemory.confirmed(owner);
            assertThat(active).extracting(UserMemory.Entry::content).containsExactly(text);
            assertThat(active.getFirst().knowledge()).isEqualTo("user_confirmed");
            assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("versions").path(latest.toString()).size()).isEqualTo(i);
            var index = objectMapper.valueToTree(userMemory.settings(owner)).path("profileIndex");
            assertThat(index.path("dimensions").size()).isEqualTo(7);
            assertThat(index.at("/dimensions/4/topics/0/confirmed/0").asText()).isEqualTo(latest.toString());
            assertThat(index.at("/dimensions/4/topics/0/confirmed").size()).isOne();
            assertThat(index.at("/dimensions/4/topics/0/understanding/level").asText()).isEqualTo("FACT");
            assertThat(index.at("/dimensions/4/topics/0/understanding/basisId").asText()).isEqualTo(latest.toString());
            assertThat(userMemory.searchConfirmed(owner, day, "工作时段")).hasSize(1);
            assertThat(userMemory.searchConfirmed(owner, day, "选择 工作")).hasSize(1);
            assertThat(userMemory.searchConfirmed(owner, day, "选择 午休")).isEmpty();
        }
        var late = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, late, "you", "过时的判断", null);
        assertThat(writer.recordSignal(owner, late, "过时的判断", day.minusDays(1),
                signal.put("evidence","过时的判断").put("content","过时的判断"))).isZero();
        userMemory.remove(owner, latest);
        assertThat(userMemory.confirmed(owner)).isEmpty();
        assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("versions").size()).isZero();
        var next = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, next, "you", "新的判断", null);
        assertThat(writer.recordSignal(owner, next, "新的判断", day,
                signal.put("evidence","新的判断").put("content","新的判断"))).isZero();
    }

    @Test
    void inferredTendencyCombinesIndependentRepliesAndRespectsRemoval() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        var today = java.time.LocalDate.now();
        UUID first = UUID.fromString(createConversation(token));
        UUID second = UUID.fromString(createConversation(token));
        var signal = objectMapper.createObjectNode().put("kind", "tendency").put("basis", "contextual_pattern");
        signal.putObject("inference").put("topic", "发布回退").putArray("supporting");
        String[] replies = {"我要先保留旧版本", "只是工作部署时需要回滚", "部署先保留旧版"};
        UUID id = null;
        for (int i = 0; i < replies.length; i++) {
            UUID conversation = i == 0 ? first : second;
            conversations.appendMessage(owner, conversation, UUID.randomUUID(), "agent", "直接部署还是准备回滚？", null);
            UUID message = UUID.randomUUID();
            conversations.appendMessage(owner, conversation, message, "you", replies[i], null);
            writer.recordSignal(owner, message, replies[i], today, signal.put("evidence", replies[i]).put("content", replies[i]));
            var ranked = userMemory.relevant(owner, today, "发布");
            if (i == 0) id = ranked.getFirst().id();
            if (i == 1) {
                var entry = ranked.getFirst();
                assertThat(entry.id()).isEqualTo(id);
                assertThat(entry.content()).isEqualTo(replies[1]);
                assertThat(UserMemory.graphEntry(entry)).containsEntry("evidenceConversationCount", 2);
                assertThat(entry.profileSources().size()).isEqualTo(2);
                userMemory.remove(owner, id);
            }
            if (i == 2) assertThat(ranked).isEmpty();
        }
    }

    @Test
    void inferredProfileFromOneConversationRequiresGroundingAndConfirmation() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID current = UUID.fromString(createConversation(token));
        UUID earlier = UUID.fromString(createConversation(token));
        UUID earlierMessage = UUID.randomUUID();
        UUID sameChatMessage = UUID.randomUUID();
        UUID currentMessage = UUID.randomUUID();
        var today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        String currentText = "我会先试一个月再考虑年付";
        String earlierText = "先做一个小样再投入";
        String sameChatText = "先试用看看";
        String topic = "不确定投入的决策习惯";
        String content = "涉及持续投入时，倾向先小规模试验";
        conversations.appendMessage(owner, earlier, earlierMessage, "you", earlierText, null);
        conversations.appendMessage(owner, current, sameChatMessage, "you", sameChatText, null);
        conversations.appendMessage(owner, current, currentMessage, "you", currentText, null);
        assertThat(userMemory.profileSources(owner, current, currentMessage)).containsExactly(
                java.util.Map.of("id", sameChatMessage.toString(), "text", sameChatText),
                java.util.Map.of("id", earlierMessage.toString(), "text", earlierText));

        var signal = objectMapper.createObjectNode().put("kind", "tendency").put("content", content)
                .put("evidence", currentText).put("explicit", true);
        var supporting = signal.putObject("inference").put("topic", topic)
                .putArray("supporting").addObject();
        supporting.put("messageId", sameChatMessage.toString()).put("quote", "这条原话不存在");
        writer.recordSignal(owner, currentMessage, currentText, today, signal);
        mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(0));
        supporting.put("quote", sameChatText);
        writer.recordSignal(owner, currentMessage, currentText, today, signal);
        writer.recordSignal(owner, currentMessage, currentText, today, signal);
        var snapshot = mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].state").value("candidate"))
                .andExpect(jsonPath("$.entries[0].profileTopic").value(topic))
                .andExpect(jsonPath("$.entries[0].profileSources[0].quote").value(currentText))
                .andExpect(jsonPath("$.entries[0].profileSources[1].quote").value(sameChatText))
                .andExpect(jsonPath("$.entries[0].profileSources[0].matchesClaim").value(true))
                .andExpect(jsonPath("$.entries[0].profileSources[0].claimHash").doesNotExist())
                .andReturn();
        assertThat(userMemory.confirmed(owner)).isEmpty();
        UUID id = UUID.fromString(objectMapper.readTree(snapshot.getResponse().getContentAsByteArray())
                .at("/entries/0/id").asText());
        userMemory.save(owner, id, "tendency", content + "已修改", today, null);
        assertThat(userMemory.confirmed(owner).getFirst().profileSources().get(0).path("matchesClaim").booleanValue()).isFalse();
        userMemory.save(owner, id, "tendency", content, today, null);
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly(content);

        UUID laterMessage = UUID.randomUUID();
        String laterText = "长期投入我先试一次，小额的可以直接决定";
        String revised = "长期投入前会先试一次，小额支出可以直接决定";
        conversations.appendMessage(owner, current, laterMessage, "you", laterText, null);
        ((com.fasterxml.jackson.databind.node.ArrayNode) signal.path("inference").path("supporting")).removeAll();
        writer.recordSignal(owner, laterMessage, laterText, today, signal.put("content", revised).put("evidence", laterText));
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly(content);
        var revisedSnapshot = objectMapper.valueToTree(userMemory.settings(owner));
        UUID revisedId = UUID.fromString(revisedSnapshot.path("entries").get(0).path("id").asText());
        userMemory.save(owner, revisedId, "tendency", revised, today, null);
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly(revised);
        conversations.delete(owner, current);
        assertThat(userMemory.confirmed(owner)).isEmpty();
        assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("profileIndex").toString())
                .doesNotContain(revisedId.toString());
    }

    @Test
    void dialogueReplyFinishesWhileProfileAnalysisIsStillRunning() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID conversation = UUID.fromString(createConversation(token));
        UUID previous = UUID.randomUUID();
        UUID message = UUID.randomUUID();
        String earlier = "整章一起复习时一直拖着";
        String text = "今天先做一题就开始了";
        String analysis = "复习任务较大时，先做一道题有助于开始";
        conversations.appendMessage(owner, conversation, previous, "you", earlier, null);
        conversations.appendMessage(owner, conversation, message, "you", text, null);

        var foregroundEntered = new CountDownLatch(1);
        var backgroundEntered = new CountDownLatch(1);
        var releaseAnalysis = new CountDownLatch(1);
        var capturedNode = new AtomicReference<JsonNode>();
        var capturedAnalysis = new AtomicReference<JsonNode>();
        var analysisCalls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(requests);
            server.createContext("/internal/dialogue", exchange -> {
                try (exchange) {
                    capturedNode.set(objectMapper.readTree(exchange.getRequestBody()));
                    foregroundEntered.countDown();
                    if (!await(backgroundEntered)) {
                        exchange.sendResponseHeaders(504, -1);
                        return;
                    }
                    writeJson(exchange, """
                            {"action":"reply","answer":"可以继续用一道小题启动。",
                             "discussion":{"originalQuestion":"今天先做一题就开始了"},
                             "memorySignal":{"kind":"interest","content":"过时的节点画像","evidence":"今天先做一题就开始了"}}
                            """);
                }
            });
            server.createContext("/internal/profile-analysis/dialogue", exchange -> {
                try (exchange) {
                    analysisCalls.incrementAndGet();
                    capturedAnalysis.set(objectMapper.readTree(exchange.getRequestBody()));
                    backgroundEntered.countDown();
                    if (!await(releaseAnalysis)) {
                        exchange.sendResponseHeaders(504, -1);
                        return;
                    }
                    var signal = objectMapper.createObjectNode().put("kind", "tendency").put("basis", "contextual_pattern")
                            .put("content", analysis).put("evidence", text);
                    signal.putObject("inference").put("topic", "复习怎样开始").putArray("supporting")
                            .addObject().put("messageId", previous.toString()).put("quote", earlier);
                    writeJson(exchange, objectMapper.writeValueAsString(Map.of("memorySignals", java.util.List.of(signal),
                            "diagnostics", Map.of("proposed", 1, "accepted", 1, "rejected", 0))));
                }
            });
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            var keys = org.mockito.Mockito.mock(AccountModelKeys.class);
            var gateway = new DialogueService(preferences, learningEvidence, conversations, objectMapper, studyData,
                    studySessions, studyAnswers, userMemory, null, keys, profileJobs, reads, true, baseUrl, 10, "test-token");
            var worker = new DialogueProfileWorker(profileJobs, keys, baseUrl, 10, "test-token");
            try {
                var reply = requests.submit(() -> gateway.respondToMessage(owner, conversation, null, message, text,
                        "UTC", null, null, null));
                assertThat(await(foregroundEntered)).isTrue();
                var analysisJob = requests.submit(worker::poll);
                assertThat(reply.get(5, TimeUnit.SECONDS)).containsEntry("answer", "可以继续用一道小题启动。");
                assertThat(analysisJob.isDone()).isFalse();
                assertThat(capturedNode.get().has("profileSources")).isFalse();
                assertThat(capturedNode.get().has("learning_preferences")).isFalse();
                assertThat(capturedNode.get().has("studyNode")).isFalse();
                assertThat(capturedAnalysis.get().path("sourceMessageId").asText()).isEqualTo(message.toString());
                assertThat(capturedAnalysis.get().path("profileSources").get(0).path("id").asText())
                        .isEqualTo(previous.toString());
                assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("entries")).isEmpty();

                releaseAnalysis.countDown();
                analysisJob.get(5, TimeUnit.SECONDS);
                profileJobs.enqueue(owner, message, LocalDate.now(ZoneOffset.UTC));
                worker.poll();
                assertThat(analysisCalls).hasValue(1);

                mvc.perform(get("/api/user-memory").header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.entries.length()").value(1))
                        .andExpect(jsonPath("$.entries[0].content").value(analysis))
                        .andExpect(jsonPath("$.entries[0].state").value("candidate"))
                        .andExpect(jsonPath("$.entries[0].sourceMessageId").value(message.toString()));
                var diagnostics = tenantJdbc.readInTenant(owner, sql -> sql.queryForMap("""
                        select outcome, (diagnostics->>'applied')::int as applied
                        from app.dialogue_profile_jobs where message_id = ? and owner_id = ?
                        """, message, owner));
                assertThat(diagnostics).containsEntry("outcome", "saved").containsEntry("applied", 1);
            } finally {
                releaseAnalysis.countDown();
                server.stop(0);
            }
        }
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void writeJson(HttpExchange exchange, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        exchange.getResponseBody().write(payload);
    }

    @Test
    void detachedNoteTurnIsRestoredAndReplayingTheOriginalMessageDoesNotGenerateAgain() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID conversation = UUID.fromString(createConversation(token));
        UUID message = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "agent", "Trace 关联多个步骤。", null);
        conversations.appendMessage(owner, conversation, message, "you", "整理成笔记，放到自省笔记本", null);
        tenantJdbc.inTenant(owner, sql -> sql.update("""
                update app.conversation_messages set task_note = '{"action":"note","usage":[]}'::jsonb,
                    task_error = '旧任务中断' where id = ? and owner_id = ?
                """, message, owner));

        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var drafts = new java.util.concurrent.atomic.AtomicInteger();
        var port = new com.notesagent.notes.NotePort() {
            public boolean enabled() { return true; }
            public Draft generate(String title, String content, java.util.List<String> anchors) {
                drafts.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                assertThat(content).contains("Trace 关联多个步骤。").doesNotContain("整理成笔记");
                var map = objectMapper.createObjectNode().put("topic", "Trace 排查");
                return new Draft("Trace 草稿", "合成笔记", java.util.List.of(), java.util.List.of(), "test",
                        "test", null, null, map);
            }
        };
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/dialogue/stream", exchange -> {
            try (exchange) {
                JsonNode request = objectMapper.readTree(exchange.getRequestBody());
                if (!message.toString().equals(request.path("sourceMessageId").asText())
                        || !"deepseek-v4-pro".equals(request.at("/nodeModel/model").asText())
                        || request.at("/nodeModel/thinking").asBoolean(true)
                        || request.at("/nodeModel/temperature").asDouble() != 0.7) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] reply = """
                        {"stage":"planner"}
                        {"stage":"profile_recall"}
                        {"stage":"node"}
                        {"result":{"action":"workflow","studyAction":"note_conversation","notebookName":"自省","usage":[]}}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        var gateway = new DialogueService(preferences, learningEvidence, conversations, objectMapper, studyData,
                studySessions, studyAnswers, userMemory, null, org.mockito.Mockito.mock(AccountModelKeys.class),
                org.mockito.Mockito.mock(DialogueProfileJobs.class), reads, true, "http://127.0.0.1:" + server.getAddress().getPort(), 3, "test-token");
        var service = new DialogueTurns(tenantJdbc, gateway,
                new com.notesagent.notes.NoteDraftService(port, notes, terms, steps, draftOperations, conversations),
                objectMapper, goals, conversations);
        String history = "/api/conversations/" + conversation + "/messages";
        String task = "$.tasks['" + message + "']";
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            // Leave the emitter unattached to simulate a viewer that navigated away.
            service.stream(conversation, message, null, "UTC",
                    new DialogueService.NodeModel("deepseek-v4-pro", false, new java.math.BigDecimal("0.7"), null), false);
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            mvc.perform(get(history).header("Authorization", "Bearer " + token)).andExpect(status().isOk())
                    .andExpect(jsonPath(task + ".state").value("running"))
                    .andExpect(jsonPath(task + ".stage").value("note"))
                    .andExpect(jsonPath(task + ".stages[0]").value("planner"))
                    .andExpect(jsonPath(task + ".stages[1]").value("profile_recall"))
                    .andExpect(jsonPath(task + ".stages[2]").value("node"))
                    .andExpect(jsonPath(task + ".elapsedMs").isNumber());
            com.notesagent.tenant.TenantContext.set(owner);
            service.stream(conversation, message, null, "UTC");
            release.countDown();
            JsonNode result = objectMapper.createObjectNode();
            for (int i = 0; i < 50; i++) {
                result = objectMapper.readTree(mvc.perform(get(history).header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                        .path("tasks").path(message.toString());
                if ("completed".equals(result.path("state").asText())) break;
                Thread.sleep(50);
            }
            assertThat(result.at("/result/draft/mindMap/topic").asText()).isEqualTo("Trace 排查");
            String noteId = result.at("/result/draft/noteId").asText();
            assertThat(noteId).isNotBlank();
            assertThat(result.at("/result/draft/notebookName").asText()).isEqualTo("自省");
            String adopt = "/api/notes/" + noteId + "/adopt";
            mvc.perform(post(adopt).header("Authorization", "Bearer " + token)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("NOTE_DESTINATION_NOT_FOUND"));
            mvc.perform(get("/api/notes/" + noteId).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("draft"));
            var book = mvc.perform(post("/api/notebooks").header("Authorization", "Bearer " + token)
                            .contentType(APPLICATION_JSON).content("{\"name\":\"自省\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            mvc.perform(post(adopt).header("Authorization", "Bearer " + token)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.notebookName").value("自省"));
            mvc.perform(get("/api/notes/" + noteId).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.notebookId").value(objectMapper.readTree(book).path("id").asText()));
            com.notesagent.tenant.TenantContext.set(owner);
            service.stream(conversation, message, null, "UTC");
            assertThat(drafts.get()).isEqualTo(1);
        } finally {
            release.countDown();
            com.notesagent.tenant.TenantContext.clear();
            server.stop(0);
        }
    }

    @Test
    void sendsFormalTurnsThroughTheSameGatewayAndKeepsTheSessionPosition() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        UUID term = UUID.randomUUID();
        terms.insertTerm(term, owner);
        terms.insertName(UUID.randomUUID(), owner, term, "线程", "线程", "canonical");
        UUID session;
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            session = UUID.fromString(workflow.start(term).get("sessionId").toString());
        } finally {
            com.notesagent.tenant.TenantContext.clear();
        }
        conversations.setStudyState(owner, conversation, session, null);
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "you", "线程和进程有什么关系", null);

        var received = new java.util.concurrent.atomic.AtomicReference<JsonNode>();
        var hasPrerequisiteGrant = new java.util.concurrent.atomic.AtomicBoolean();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/teaching/dialogue", exchange -> {
            try (exchange) {
                received.set(objectMapper.readTree(exchange.getRequestBody()));
                hasPrerequisiteGrant.set(exchange.getRequestHeaders().getFirst("X-Prerequisite-Capability") != null);
                byte[] response = """
                        {"action":"reply","answer":"线程属于进程。",
                         "approach":"先定位线程所在的进程。",
                         "discussion":{"originalQuestion":"线程和进程有什么关系"},"usage":[],
                         "webReferences":[{"url":"https://openjdk.org/jeps/444","title":"JEP 444"}],
                         "toolTrace":{"tool":"web_search","status":"ok","resultCount":1}}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            var gateway = new DialogueService(preferences, learningEvidence, conversations, objectMapper, studyData,
                    studySessions, studyAnswers, userMemory, null, org.mockito.Mockito.mock(AccountModelKeys.class),
                    org.mockito.Mockito.mock(DialogueProfileJobs.class), reads, true, "http://127.0.0.1:" + server.getAddress().getPort(), 3, "test-token");
            var reply = gateway.respond(conversation, session, "线程和进程有什么关系");
            assertThat(reply).containsEntry("answer", "线程属于进程。");
            assertThat(reply).containsEntry("approach", "先定位线程所在的进程。");
            assertThat(objectMapper.valueToTree(reply).at("/webReferences/0/url").asText())
                    .isEqualTo("https://openjdk.org/jeps/444");
            assertThat(received.get().at("/studyNode/name").asText()).isEqualTo("线程");
            assertThat(received.get().at("/studyNode/phase").asText()).isEqualTo("unknown");
            assertThat(received.get().has("materials")).isFalse();
            assertThat(hasPrerequisiteGrant.get()).isTrue();
            assertThat(studySessions.find(owner, session).orElseThrow().currentTermId()).isEqualTo(term);
            var stored = conversations.messages(owner, conversation, 10).getLast();
            assertThat(stored.content()).isEqualTo("线程属于进程。");
            var metadata = objectMapper.readTree(stored.meta());
            assertThat(metadata.path("approach").asText()).isEqualTo("先定位线程所在的进程。");
            assertThat(metadata.at("/webReferences/0/title").asText()).isEqualTo("JEP 444");
            assertThat(metadata.at("/toolTrace/tool").asText()).isEqualTo("web_search");
            assertThat(metadata.path("replyReadyMs").asLong(-1)).isNotNegative();
            assertThat(metadata.path("replyReadyMs").asLong()).isEqualTo((Long) reply.get("replyReadyMs"));
        } finally {
            com.notesagent.tenant.TenantContext.clear();
            server.stop(0);
        }
    }

    @Test
    void preferenceSuggestionsRequireIndependentCurrentEvidenceAndDoNotChangeSavedPreferences() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        UUID first = UUID.fromString(createConversation(token));
        UUID second = UUID.fromString(createConversation(token));
        String quote = "先看整体让我理清了关系";
        var positive = new com.notesagent.study.LearningPreferenceEvidence.Signal("overview_first", true, quote);
        for (UUID conv : java.util.List.of(first, first, second)) {
            UUID message = UUID.randomUUID();
            conversations.appendMessage(owner, conv, message, "you", quote, null);
            learningEvidence.record(owner, conv, message, quote, positive);
            if (conv.equals(first)) assertThat(learningEvidence.suggestions(owner)).isEmpty();
        }
        String path = "/api/learning-preferences/suggestions";
        mvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].conversations").value(2))
                .andExpect(jsonPath("$[0].field").value("structure"))
                .andExpect(jsonPath("$[0].evidence[0]").value(quote));
        assertThat(preferences.read(owner).structure()).isEmpty();
        mvc.perform(get(path).header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        UUID update = UUID.randomUUID();
        String latest = "先看整体反而看不懂";
        conversations.appendMessage(owner, first, update, "you", latest, null);
        learningEvidence.record(owner, first, update, latest,
                new com.notesagent.study.LearningPreferenceEvidence.Signal("overview_first", false, latest));
        assertThat(learningEvidence.suggestions(owner)).isEmpty();
    }

    @Test
    void explicitlySavedPreferencesAreAccountScopedAndCanBeCleared() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        String path = "/api/learning-preferences";
        mvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.structure").value(""));
        mvc.perform(put(path).header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON)
                        .content("{\"structure\":\"先看知识地图\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.structure").value("先看知识地图"));
        createConversation(token);
        createConversation(token);
        var facts = new java.util.HashMap<String, Object>();
        preferences.addTo(owner, facts);
        assertThat(facts).containsKey("learning_preferences");
        mvc.perform(get(path).header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.structure").value(""));
        mvc.perform(put(path).header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.structure").value(""));
        facts.clear();
        preferences.addTo(owner, facts);
        assertThat(facts).isEmpty();
    }

    @Test
    void contextSearchChecksOwnerAndCurrentNotePermission() throws Exception {
        UUID owner = UUID.randomUUID(), note = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "you", "晚上完成作业", null);
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "agent", "完成作业", null);
        notes.insert(note, owner, "本周", "晚上完成作业");
        userMemory.setNote(owner, note, true);
        var query = new WorkspaceReads.Search("notes", "完成作业");
        var zone = java.time.ZoneOffset.UTC;
        var tools = new com.notesagent.agent.ToolHarness(com.notesagent.agent.ToolHarness.Scope.CHIEF);
        try (var chief = reads.open(owner, tools, zone)) {
            assertThat(reads.search(chief.key, owner, new WorkspaceReads.Search("history", "完成作业"))).isEmpty();
        }
        var lease = reads.dialogue(owner, zone, null);
        try (lease) {
            var list = objectMapper.convertValue(java.util.Map.of("action", "taskList"), WorkspaceAction.class);
            org.junit.jupiter.api.Assertions.assertThrows(com.notesagent.api.ApiException.class,
                    () -> reads.read(lease.key, owner, list));
            assertThat(reads.search(lease.key, owner, new WorkspaceReads.Search("history", "完成作业"))).hasSize(1);
            org.junit.jupiter.api.Assertions.assertThrows(com.notesagent.api.ApiException.class,
                    () -> reads.search(lease.key, UUID.randomUUID(), query));
            assertThat(reads.search(lease.key, owner, query)).hasSize(1);
            userMemory.setNote(owner, note, false);
            assertThat(reads.search(lease.key, owner, query)).isEmpty();
        }
        org.junit.jupiter.api.Assertions.assertThrows(com.notesagent.api.ApiException.class,
                () -> reads.search(lease.key, owner, query));
    }

    @Test
    void situationRechecksAuthorizedNotesBeforeReuse() throws Exception {
        UUID owner = UUID.randomUUID(), note = UUID.randomUUID();
        login(owner);
        notes.insert(note, owner, "本周", "晚上完成作业");
        userMemory.setNote(owner, note, true);
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var day = java.time.LocalDate.now(zone);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/internal/profile-analysis/situation", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var data = objectMapper.readTree(exchange.getRequestBody());
                assertThat(data.path("today").asText()).isEqualTo(day.toString());
                assertThat(data.path("sources").get(0).path("day").asText()).isEqualTo(day.toString());
                assertThat(data.path("sources").size()).isEqualTo(1);
                assertThat(data.path("sources").get(0).has("id")).isFalse();
                if (calls.get() == 1) {
                    exchange.sendResponseHeaders(422, -1);
                    return;
                }
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                byte[] body = """
                        {"items":[{"kind":"focus","text":"已在晚上完成作业","evidence":[{"index":0,"quote":"晚上完成作业"}]}]}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var service = new RecentSituation(tenantJdbc, org.mockito.Mockito.mock(com.notesagent.auth.AccountModelKeys.class),
                "http://127.0.0.1:" + server.getAddress().getPort(), 5, true);
        try {
            assertThat(service.sources(owner, day, zone)).hasSize(1);
            assertThat(service.sources(UUID.randomUUID(), day, zone)).isEmpty();
            var view = service.read(owner, day, zone, null, false);
            for (int i = 0; i < 50 && view.state().equals("updating"); i++) {
                Thread.sleep(50);
                view = service.read(owner, day, zone, null, false);
            }
            assertThat(view.state()).isEqualTo("invalidInput");
            assertThat(service.read(owner, day, zone, null, true).state()).isEqualTo("updating");
            assertThat(service.read(owner, day, zone, null, false).state()).isEqualTo("updating");
            release.countDown();
            for (int i = 0; i < 50; i++) {
                view = service.read(owner, day, zone, null, false);
                if (!view.state().equals("updating")) break;
                Thread.sleep(50);
            }
            assertThat(view.state()).isEqualTo("ready");
            assertThat(view.items().getFirst().evidence().getFirst().kind()).isEqualTo("note");
            userMemory.setNote(owner, note, false);
            assertThat(service.read(owner, day, zone, null, false).items()).isEmpty();
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            release.countDown();
            service.close();
            server.stop(0);
        }
    }

    private String login() throws Exception {
        return login(UUID.randomUUID());
    }

    private String login(UUID ownerId) throws Exception {
        String username = "cv_" + UUID.randomUUID().toString().substring(0, 8);
        users.insert(ownerId, username, hasher.hash(PASSWORD));
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("token").asText();
    }

    private String createConversation(String token) throws Exception {
        MvcResult r = mvc.perform(post("/api/conversations")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asText();
    }

    @Test
    void dialogueReplyOnlyCommitsAgainstTheCheckpointItRead() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        UUID original = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        String meta = "{\"discussion\":{\"intent\":\"current\"}}";

        assertThat(conversations.appendDialogueMessage(owner, conversation, null, original, "draft", meta)).isTrue();
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "you", "change", null);
        assertThat(conversations.appendDialogueMessage(owner, conversation, original, newer, "updated", meta)).isTrue();
        assertThat(conversations.appendDialogueMessage(owner, conversation, original, UUID.randomUUID(),
                "stale", meta)).isFalse();
        assertThat(conversations.messages(owner, conversation, 10)).extracting(ConversationRepository.Message::content)
                .containsExactly("draft", "change", "updated");
    }

    private void append(String token, String id, String role, String content) throws Exception {
        mvc.perform(post("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                java.util.Map.of("role", role, "content", content))))
                .andExpect(status().isOk());
    }

    @Test
    void dialogueHistoryKeepsFullMessagesAcrossTheOldRowLimit() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(ownerId)));
        String content = "完整讲解".repeat(1200);
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update("""
                insert into app.conversation_messages (id, conversation_id, owner_id, role, content)
                select gen_random_uuid(), ?, ?, 'agent', ? from generate_series(1, 40)
                """, conversation, ownerId, content));
        assertThat(conversations.messagesForDialogue(ownerId, conversation))
                .hasSize(40)
                .allSatisfy(message -> assertThat(message.content()).isEqualTo(content));
    }

    @Test
    void lessonHistoryLeavesOutRoutedNoteRequestsAndTheLessonBeingRewritten() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        UUID term = UUID.randomUUID();
        UUID noteRequest = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "agent", "先前节点的讲解", null);
        conversations.appendMessage(owner, conversation, noteRequest, "you", "把上段存入笔记本", null);
        conversations.appendMessage(owner, conversation, UUID.randomUUID(), "agent", "旧的本节讲解",
                "{\"lessonTermId\":\"" + term + "\"}");
        tenantJdbc.inTenant(owner, sql -> sql.update("""
                update app.conversation_messages set task_note = '{"action":"note"}'::jsonb
                where owner_id = ? and id = ?
                """, owner, noteRequest));
        assertThat(conversations.messagesForLesson(owner, conversation, term))
                .extracting(ConversationRepository.Message::content).containsExactly("先前节点的讲解");
        assertThat(conversations.messagesForDialogue(owner, conversation)).hasSize(3);
    }

    @Test
    @DisplayName("新建对话 → 追加消息 → 读回来顺序一致")
    void persistsMessages() throws Exception {
        String token = login();
        String id = createConversation(token);

        append(token, id, "you", "我想学线程");
        append(token, id, "agent", "线程是进程内部的执行单元…");

        MvcResult r = mvc.perform(get("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        JsonNode items = objectMapper.readTree(r.getResponse().getContentAsString()).get("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.get(0).get("role").asText()).isEqualTo("you");
        assertThat(items.get(0).get("content").asText()).isEqualTo("我想学线程");
        assertThat(items.get(1).get("role").asText()).isEqualTo("agent");
    }

    @Test
    @DisplayName("第一条用户消息自动成为对话标题")
    void autoTitle() throws Exception {
        String token = login();
        String id = createConversation(token);
        append(token, id, "you", "我想学求导");

        MvcResult r = mvc.perform(get("/api/conversations")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        JsonNode list = objectMapper.readTree(r.getResponse().getContentAsString()).get("items");
        assertThat(list.get(0).get("title").asText()).isEqualTo("我想学求导");
        assertThat(list.get(0).get("messageCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("meta 能存 JSON（路径卡这类结构化消息）")
    void storesMeta() throws Exception {
        String token = login();
        String id = createConversation(token);

        mvc.perform(post("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"role\":\"plan\",\"content\":\"路径\",\"meta\":{\"goal\":\"线程\"}}"))
                .andExpect(status().isOk());

        MvcResult r = mvc.perform(get("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        JsonNode item = objectMapper.readTree(r.getResponse().getContentAsString()).get("items").get(0);
        assertThat(item.get("role").asText()).isEqualTo("plan");
        assertThat(item.get("meta").asText()).contains("线程");
    }

    @Test
    @DisplayName("别人的对话读不到、删不掉（跨用户隔离）")
    void isolatesAcrossUsers() throws Exception {
        String alice = login();
        String bob = login();
        String aliceConv = createConversation(alice);
        append(alice, aliceConv, "you", "alice 的秘密");

        mvc.perform(get("/api/conversations/" + aliceConv + "/messages")
                        .header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());

        mvc.perform(delete("/api/conversations/" + aliceConv)
                        .header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());

        // alice 自己还能读
        mvc.perform(get("/api/conversations/" + aliceConv + "/messages")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk());
    }

    @Test
    void createsConversationFromOwnedNoteAndPersistsExcerpt() throws Exception {
        String alice = login();
        String bob = login();
        MvcResult note = mvc.perform(post("/api/notes")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"title":"并发笔记","body":"导言。线程是进程中的执行单元。"}
                                """))
                .andExpect(status().isOk()).andReturn();
        String noteId = objectMapper.readTree(note.getResponse().getContentAsString()).get("id").asText();
        String excerpt = "线程是进程中的执行单元。";
        String source = objectMapper.writeValueAsString(java.util.Map.of("noteId", noteId, "excerpt", excerpt));
        mvc.perform(post("/api/conversations").header("Authorization", "Bearer " + bob)
                        .contentType(APPLICATION_JSON).content(source))
                .andExpect(status().isNotFound());

        MvcResult created = mvc.perform(post("/api/conversations").header("Authorization", "Bearer " + alice)
                        .contentType(APPLICATION_JSON).content(source))
                .andExpect(status().isOk()).andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(get("/api/conversations/" + id).header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.noteSource.noteId").value(noteId))
                .andExpect(jsonPath("$.noteSource.excerpt").value(excerpt));
        mvc.perform(get("/api/conversations/" + id + "/messages").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].content").value(excerpt));
    }

    @Test
    void loadsNewestMessagesInChronologicalOrder() throws Exception {
        String token = login();
        String id = createConversation(token);
        UUID conversationId = UUID.fromString(id);
        MvcResult me = mvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        UUID ownerId = UUID.fromString(
                objectMapper.readTree(me.getResponse().getContentAsString()).get("id").asText());
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update("""
                insert into app.conversation_messages (id, conversation_id, owner_id, role, content, created_at)
                select gen_random_uuid(), ?, ?, 'you', n::text, now() + n * interval '1 second'
                from generate_series(1, 501) n
                """, conversationId, ownerId));
        mvc.perform(get("/api/conversations/" + id + "/messages").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(500))
                .andExpect(jsonPath("$.items[0].content").value("2"))
                .andExpect(jsonPath("$.items[499].content").value("501"));
    }

    @Test
    void persistsPlanCancellation() throws Exception {
        String token = login();
        String id = createConversation(token);
        MvcResult created = mvc.perform(post("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON)
                        .content("""
                                {"role":"plan","content":"路径","meta":{"goal":"线程","state":"pending"}}
                                """))
                .andExpect(status().isOk()).andReturn();
        String messageId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(patch("/api/conversations/" + id + "/messages/" + messageId + "/plan-state")
                        .header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isNoContent());
        MvcResult history = mvc.perform(get("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        JsonNode message = objectMapper.readTree(history.getResponse().getContentAsString()).get("items").get(0);
        assertThat(objectMapper.readTree(message.get("meta").asText()).get("state").asText())
                .isEqualTo("cancelled");
    }

    @Test
    @DisplayName("重命名与删除")
    void renameAndDelete() throws Exception {
        String token = login();
        String id = createConversation(token);

        mvc.perform(patch("/api/conversations/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content("{\"title\":\"线程与进程\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("线程与进程"));

        mvc.perform(delete("/api/conversations/" + id)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("未知角色被拒")
    void rejectsUnknownRole() throws Exception {
        String token = login();
        String id = createConversation(token);
        mvc.perform(post("/api/conversations/" + id + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("{\"role\":\"robot\",\"content\":\"hi\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_ROLE"));
    }
}
