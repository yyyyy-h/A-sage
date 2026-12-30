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
import com.notesagent.support.PostgresTestContainer;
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
    @Autowired AgentRuns runs;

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
    private com.notesagent.tenant.TenantAwareJdbc tenantJdbc;

    @Autowired
    private ConversationRepository conversations;

    @Autowired
    private com.notesagent.terms.TermRepository terms;
    @Autowired
    private com.notesagent.study.StepRepository steps;
    @Autowired
    private com.notesagent.study.StudyDataAccess studyData;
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
    private com.notesagent.notes.NoteDraftOperations draftOperations;
    @Test
    void independentExperiencesSupportBothChatsUntilRevoked(@org.springframework.beans.factory.annotation.Autowired
            org.springframework.jdbc.core.JdbcTemplate jdbc) throws Exception {
        var owner=UUID.randomUUID();
        var conversation=UUID.fromString(createConversation(login(owner)));
        var message=UUID.randomUUID();
        var day=LocalDate.now(ZoneOffset.UTC);
        conversations.appendMessage(owner,conversation,message,"you","我会在晚上把推迟的任务做完",null);
        var signal=objectMapper.readTree("""
                {"kind":"preference","evidence":"晚上把推迟的任务做完","content":"晚上补完推迟的任务"}
                """);
        assertThat(writer.decide(owner,message,"我会在晚上把推迟的任务做完",day,signal,false).outcome()).isEqualTo("inserted");
        assertThat(writer.decide(owner,message,"我会在晚上把推迟的任务做完",day,signal,false).reason()).isEqualTo("duplicate");
        var task=UUID.randomUUID();
        var event=UUID.randomUUID();
        tenantJdbc.inTenant(owner,sql->{
            sql.update("insert into app.workspace_tasks(id,owner_id,title,status) values(?,?,'练习','todo')",task,owner);
            sql.update("""
                    insert into app.workspace_events(id,owner_id,task_id,title,starts_at,ends_at,all_day,outcome)
                    values (?,?,?,'中午练习',current_date-4,current_date-3,false,'postponed'),
                           (?, ?,null,'晚上补写报告',current_date-2,current_date-1,false,'done')
                    """,UUID.randomUUID(),owner,task,event,owner);
            return sql.update("update app.workspace_tasks set status='done' where id=?",task);
        });
        var models=new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var split=new java.util.concurrent.atomic.AtomicBoolean(true);
        models.addBean("model",(com.notesagent.agent.llm.LlmClient)(system,input)->{
            try {
                var data=objectMapper.readTree(input);
                if (data.has("proposed")) return new com.notesagent.agent.llm.LlmClient.Completion(
                        "{\"approved\":[0]}",1,1,"test");
                var bySource=new java.util.HashMap<String,Integer>();
                for (var x:data.path("experiences")) bySource.putIfAbsent(x.path("source").asText(),x.path("index").asInt());
                assertThat(data.path("candidates").get(0).path("index").asInt(-1)).isZero();
                var same=bySource.get("task");
                var records=data.path("experiences");
                var postponed=java.util.stream.IntStream.range(0,records.size())
                        .filter(i->records.get(i).path("detail").asText().contains("postponed")).findFirst().orElseThrow();
                assertThat(records.get(same).path("episode")).isEqualTo(records.get(postponed).path("episode"));
                var groups=split.get()? "["+postponed+"],["+same+"]":"["+postponed+","+same+"]";
                return new com.notesagent.agent.llm.LlmClient.Completion("""
                        {"pairs":[],"patterns":[{"candidate":0,"episodes":[[%d],%s,[%d]]}]}
                        """.formatted(bySource.get("dialogue"),groups,bySource.get("event")),1,1,"test");
            } catch (java.io.IOException error) { throw new IllegalArgumentException(error); }
        });
        var service=new ProfileReflection(tenantJdbc,userMemory,
                models.getBeanProvider(com.notesagent.agent.llm.LlmClient.class),objectMapper,jdbc);
        service.review(owner);
        assertThat(userMemory.confirmed(owner)).isEmpty();
        split.set(false);
        service.review(owner);
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::knowledge).containsExactly("observed_pattern");
        assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("support")).hasSize(4);
        for (var audience:java.util.List.of(ContextBuilder.Audience.DIALOGUE,ContextBuilder.Audience.CHIEF))
            assertThat(userMemory.snapshot(owner,day,audience,"晚上",ContextBuilder.Task.OVERVIEW).stable()).hasSize(1);
        split.set(true);
        service.review(owner);
        assertThat(userMemory.confirmed(owner)).isEmpty();
        split.set(false);
        service.review(owner);
        assertThat(userMemory.confirmed(owner)).hasSize(1);
        tenantJdbc.inTenant(owner,sql->sql.update("update app.workspace_events set outcome=null where id=?",event));
        assertThat(userMemory.confirmed(owner)).isEmpty();
        for (var audience:java.util.List.of(ContextBuilder.Audience.DIALOGUE,ContextBuilder.Audience.CHIEF))
            assertThat(userMemory.snapshot(owner,day,audience,"晚上",ContextBuilder.Task.OVERVIEW).stable()).isEmpty();
    }

    @Test
    void reflectionReviewsVisibleFactsWithoutChangingThem(@org.springframework.beans.factory.annotation.Autowired
            org.springframework.jdbc.core.JdbcTemplate jdbc) throws Exception {
        UUID owner=UUID.randomUUID(), other=UUID.randomUUID();
        login(owner);
        login(other);
        var day = LocalDate.now(ZoneOffset.UTC);
        userMemory.save(owner,null,"preference","平时喜欢独自写作",day.minusDays(30),null);
        userMemory.save(owner,null,"preference","赶稿时更喜欢两人一起写",day,null);
        userMemory.save(owner,null,"recent","临时有事",day,null);
        userMemory.save(other,null,"interest","喜欢绘画",day,null);
        var models = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var calls=new AtomicInteger();
        models.addBean("model",(com.notesagent.agent.llm.LlmClient)(system,input) -> {
            calls.incrementAndGet();
            assertThat(input).contains("\"index\":0","\"index\":1").doesNotContain("\"index\":2").contains("独自写作","赶稿").doesNotContain("临时有事","绘画");
            assertThat(com.notesagent.tenant.TenantContext.require()).isEqualTo(owner);
            return new com.notesagent.agent.llm.LlmClient.Completion("""
                    {"pairs":[{"earlier":1,"later":0,"kind":"boundary"}]}
                    """,1,1,"test");
        });
        var service = new ProfileReflection(tenantJdbc,userMemory,
                models.getBeanProvider(com.notesagent.agent.llm.LlmClient.class),objectMapper,jdbc);
        var original=userMemory.confirmed(owner);
        service.enable(owner,true);
        service.poll();
        assertThat(calls.get()).isOne();
        var comparisons=objectMapper.valueToTree(userMemory.settings(owner)).path("comparisons");
        assertThat(comparisons).hasSize(1);
        assertThat(comparisons.get(0).path("kind").asText()).isEqualTo("boundary");
        for (var audience : java.util.List.of(ContextBuilder.Audience.DIALOGUE,ContextBuilder.Audience.CHIEF)) {
            var snapshot=userMemory.snapshot(owner,day,audience,"写作",ContextBuilder.Task.OVERVIEW);
            var input=new java.util.HashMap<String,Object>();
            if (audience==ContextBuilder.Audience.DIALOGUE) snapshot.forDialogue(input);
            else snapshot.forChief(input);
            var entries=objectMapper.valueToTree(input.get(audience==ContextBuilder.Audience.DIALOGUE
                    ? "userMemory" : "confirmedProfile"));
            assertThat(entries).hasSize(2);
            entries.forEach(entry -> assertThat(entry.path("needsCheck").asBoolean()).isTrue());
        }
        assertThat(userMemory.settings(other).get("comparisons")).isEqualTo(java.util.List.of());
        tenantJdbc.inTenant(owner,sql->sql.update("update app.profile_reflection set due=now() where owner_id=?",owner));
        service.poll();
        assertThat(calls.get()).isOne();
        service.dismiss(owner,UUID.fromString(comparisons.get(0).path("id").asText()));
        service.review(owner);
        assertThat(userMemory.settings(owner).get("comparisons")).isEqualTo(java.util.List.of());
        assertThat(userMemory.confirmed(owner)).isEqualTo(original);
        assertThat(userMemory.snapshot(owner,day,ContextBuilder.Audience.CHIEF,"写作",ContextBuilder.Task.OVERVIEW)
                .pending()).isEmpty();
        var later=UUID.fromString(comparisons.get(0).path("later").asText());
        userMemory.save(owner,later,"preference","赶稿时更喜欢两人一起写初稿",day,null);
        service.review(owner);
        assertThat(objectMapper.valueToTree(userMemory.settings(owner)).path("comparisons")).hasSize(1);
        userMemory.save(owner,later,"preference","赶稿时更喜欢两人一起写第二稿",day,null);
        assertThat(userMemory.settings(owner).get("comparisons")).isEqualTo(java.util.List.of());
        service.enable(owner,false);
    }

    @Test
    void reclassifyOnlyVisibleUnlabelledLongTermMemory() throws Exception {
        UUID owner=UUID.randomUUID(), other=UUID.randomUUID();
        login(owner);
        login(other);
        var day = LocalDate.now();
        userMemory.save(owner,null,"preference","向同事核对后选择方案",day,null);
        userMemory.save(owner,null,"recent","这几天想休息",day,null);
        userMemory.save(other,null,"interest","喜欢绘画",day,null);
        var rows = userMemory.unlabelled(owner);
        assertThat(rows).hasSize(1);
        var models = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var reply = new AtomicReference<>("[{\"index\":0,\"dimensions\":[\"invalid\"]}]");
        models.addBean("model",(com.notesagent.agent.llm.LlmClient)(system,input) -> {
            assertThat(input).contains("核对").doesNotContain("绘画","休息",owner.toString());
            return new com.notesagent.agent.llm.LlmClient.Completion(reply.get(),1,1,"test");
        });
        var service = new ProfileRelabel(userMemory,models.getBeanProvider(com.notesagent.agent.llm.LlmClient.class),objectMapper);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.run(owner))
                .isInstanceOf(com.notesagent.api.ApiException.class);
        reply.set("[{\"index\":0,\"dimensions\":[\"decisions\"]}]");
        assertThat(service.run(owner)).isEqualTo(new ProfileRelabel.Batch(1,1));
        assertThat(service.run(owner).processed()).isZero();
        assertThat(userMemory.unlabelled(other)).hasSize(1);
        var entry=userMemory.confirmed(owner).stream().filter(e->e.id().equals(rows.getFirst().id())).findFirst().orElseThrow();
        assertThat(ProfileDimensions.Dimension.DECISIONS.matches(entry)).isTrue();
        assertThat(ProfileDimensions.Dimension.RELATIONSHIPS.matches(entry)).isFalse();
        assertThat(entry.knowledge()).isEqualTo("user_confirmed");
        var stale=userMemory.unlabelled(other);
        userMemory.save(other,stale.getFirst().id(),"interest","喜欢看电影",day,null);
        assertThat(userMemory.labelVisible(other,stale,java.util.List.of(objectMapper.readTree("[]")))).isZero();
    }

    @Test
    void historyCombinesBothSourcesOnceAndPreservesDates() throws Exception {
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        login(other);
        UUID message = UUID.randomUUID();
        conversations.appendMessage(owner,conversation,message,"you","以前喜欢长跑",null);
        conversations.appendMessage(owner,conversation,UUID.randomUUID(),"agent","助手内容",null);
        tenantJdbc.inTenant(owner,sql -> {
            sql.update("update app.conversation_messages set created_at=now()-interval '3 days' where owner_id=?",owner);
            return sql.update("""
                    insert into app.chief_of_staff_turns(owner_id,id,question,answer,created_at)
                    values (?,gen_random_uuid(),'周末通常去游泳','回复',now()-interval '2 days')
                    """,owner);
        });
        assertThat(profileJobs.history(other,ZoneOffset.UTC,false).available()).isZero();
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,false).available()).isEqualTo(2);
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,true).pending()).isEqualTo(2);
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,true).available()).isZero();
        var job = tenantJdbc.inTenant(owner,sql -> sql.queryForObject("""
                update app.dialogue_profile_jobs set lease_id=gen_random_uuid(),lease_until=now()+interval '1 minute'
                where owner_id=? and message_id=? returning observed_on,lease_id
                """,(r,i)->new DialogueProfileJobs.Job(owner,message,r.getObject(1,LocalDate.class),
                    r.getObject(2,UUID.class),1),owner,message));
        assertThat(job.observedOn()).isEqualTo(LocalDate.now(ZoneOffset.UTC).minusDays(3));
        profileJobs.complete(job,profileJobs.read(job).orElseThrow(),objectMapper.readTree("""
                {"memorySignals":[{"kind":"recent","basis":"self_statement","content":"近期跑步","evidence":"喜欢长跑"},
                {"kind":"interest","explicit":true,"content":"喜欢长跑","evidence":"喜欢长跑"}],
                "diagnostics":{"proposed":2,"accepted":2,"rejected":0,"reasons":{}}}
                """));
        assertThat(userMemory.confirmed(owner)).isEmpty();
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,false).saved()).isOne();
        String trace=tenantJdbc.inTenant(owner,sql->sql.queryForObject(
                "select diagnostics::text from app.dialogue_profile_jobs where message_id=?",String.class,message));
        assertThat(trace).contains("historical_recent","inserted").doesNotContain("长跑");
        tenantJdbc.inTenant(owner,sql -> sql.update("""
                update app.dialogue_profile_jobs set outcome='failed' where owner_id=? and outcome='pending'
                """,owner));
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,false).failed()).isOne();
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,true).pending()).isOne();
        assertThat(profileJobs.history(owner,ZoneOffset.UTC,false).saved()).isOne();
    }

    @Test
    void reviewedPatternNeedsIndependentSourcesAcrossTime() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), turn = UUID.randomUUID();
        conversations.appendMessage(owner, conversation, first, "you", "设计首页先打样", null);
        conversations.appendMessage(owner, conversation, second, "you", "设计侧栏先做原型", null);
        var day = LocalDate.now(ZoneOffset.UTC);
        String words = "设计日历先画草图";
        tenantJdbc.inTenant(owner,sql -> sql.update("""
                insert into app.chief_of_staff_turns(owner_id,id,question,answer,created_at)
                values (?,?,?,'ok',now()+interval '2 days')
                """,owner,turn,words));
        profileJobs.enqueueChief(owner,turn,day,words);
        var job = tenantJdbc.inTenant(owner,sql -> sql.queryForObject("""
                update app.dialogue_profile_jobs set lease_id=gen_random_uuid(),lease_until=now()+interval '1 minute'
                where owner_id=? returning message_id,lease_id
                """,(rs,i)->new DialogueProfileJobs.Job(owner,rs.getObject(1,UUID.class),day,rs.getObject(2,UUID.class),1),owner));
        var input = profileJobs.read(job).orElseThrow();
        assertThat(input.profileSources()).hasSize(2);
        profileJobs.complete(job,input,objectMapper.readTree("""
                {"memorySignals":[{"kind":"tendency","basis":"contextual_pattern","content":"设计时先打样",
                "evidence":"先画草图","inference":{"topic":"设计习惯","supporting":[
                {"messageId":"%s","quote":"先打样"},{"messageId":"%s","quote":"先做原型"}]}}],
                "stableIndices":[0],"diagnostics":{"proposed":1,"accepted":1,"rejected":0,"reasons":{}}}
                """.formatted(first,second)));
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::knowledge).containsExactly("observed_pattern");
    }

    @Test
    void chiefProfileUsesOnlySavedUserWordsAndSharedQueue() throws Exception {
        var owner = UUID.randomUUID();
        var other = UUID.randomUUID();
        login(owner);
        login(other);
        var day = LocalDate.now(ZoneOffset.UTC);
        var turn = UUID.randomUUID();
        String words = "以后请记住我喜欢先做原型";
        tenantJdbc.inTenant(owner,sql -> sql.update("""
                insert into app.chief_of_staff_turns(owner_id,id,question,answer) values (?,?,?,?)
                """,owner,turn,words,"这是助手生成的文字"));
        profileJobs.enqueueChief(other,turn,day,words);
        profileJobs.enqueueChief(owner,turn,day,words);
        profileJobs.enqueueChief(owner,turn,day,words);
        var job = tenantJdbc.inTenant(owner,sql -> sql.queryForObject("""
                update app.dialogue_profile_jobs set lease_id=gen_random_uuid(),lease_until=now()+interval '1 minute'
                where owner_id=? returning message_id,lease_id
                """,(rs,i)->new DialogueProfileJobs.Job(owner,rs.getObject(1,UUID.class),day,rs.getObject(2,UUID.class),1),owner));
        assertThat(job.message()).isNotEqualTo(turn);
        var input = profileJobs.read(job).orElseThrow();
        assertThat(input.text()).isEqualTo(words);
        profileJobs.complete(job,input,objectMapper.readTree("""
            {"memorySignals":[{"kind":"preference","content":"喜欢先做原型","evidence":"喜欢先做原型","explicit":true,"dimensions":["decisions"]},
            {"kind":"interest","content":"不应保存","evidence":"助手生成的文字","explicit":true}],
            "diagnostics":{"proposed":2,"accepted":2,"rejected":0,"reasons":{}}}
            """));
        assertThat(userMemory.confirmed(owner)).extracting(UserMemory.Entry::content).containsExactly("喜欢先做原型");
        var entry = userMemory.confirmed(owner).getFirst();
        assertThat(ProfileDimensions.Dimension.DECISIONS.matches(entry)).isTrue();
        var snapshot = ContextBuilder.build(ContextBuilder.Audience.CHIEF,day,java.util.List.of(entry))
                .withCoverage(java.util.List.of(entry),java.util.Map.of());
        assertThat(snapshot.coverage()).containsEntry("decisions","limited").containsEntry("goals","unknown");
        assertThat(userMemory.confirmed(other)).isEmpty();
        tenantJdbc.inTenant(owner,sql -> sql.update("delete from app.chief_of_staff_turns where owner_id=?",owner));
        assertThat(userMemory.confirmed(owner)).isEmpty();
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
            userMemory.addConversationContext(input, owner, day, "", "");
            assertThat(input.get("planningRules")).isEqualTo(value.isEmpty() ? null : List.of(value));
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
        // This test container shares the global queue with other tests, including chief chat.
        for (var prior = profileJobs.claim(); prior.isPresent(); prior = profileJobs.claim()) {
            // Hold existing leases until this isolated worker finishes.
        }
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
            var gateway = new DialogueService(conversations, objectMapper, studyData,
                    userMemory, null, keys, profileJobs, reads, true, baseUrl, 10, "test-token");
            var worker = new DialogueProfileWorker(profileJobs, keys, baseUrl, 10, "test-token");
            try {
                var reply = requests.submit(() -> gateway.respondToMessage(owner, conversation, message, text,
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
        var gateway = new DialogueService(conversations, objectMapper, studyData,
                userMemory, null, org.mockito.Mockito.mock(AccountModelKeys.class),
                org.mockito.Mockito.mock(DialogueProfileJobs.class), reads, true, "http://127.0.0.1:" + server.getAddress().getPort(), 3, "test-token");
        var service = new DialogueTurns(tenantJdbc, gateway,
                new com.notesagent.notes.NoteDraftService(port, notes, terms, steps, draftOperations, conversations),
                objectMapper, runs);
        String history = "/api/conversations/" + conversation + "/messages";
        String task = "$.tasks['" + message + "']";
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            // Leave the emitter unattached to simulate a viewer that navigated away.
            service.stream(conversation, message, "UTC",
                    new DialogueService.NodeModel("deepseek-v4-pro", false, new java.math.BigDecimal("0.7"), null));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            mvc.perform(get(history).header("Authorization", "Bearer " + token)).andExpect(status().isOk())
                    .andExpect(jsonPath(task + ".state").value("running"))
                    .andExpect(jsonPath(task + ".stage").value("note"))
                    .andExpect(jsonPath(task + ".stages[0]").value("planner"))
                    .andExpect(jsonPath(task + ".stages[1]").value("profile_recall"))
                    .andExpect(jsonPath(task + ".stages[2]").value("node"))
                    .andExpect(jsonPath(task + ".elapsedMs").isNumber());
            com.notesagent.tenant.TenantContext.set(owner);
            service.stream(conversation, message, "UTC");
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
            service.stream(conversation, message, "UTC");
            assertThat(drafts.get()).isEqualTo(1);
        } finally {
            release.countDown();
            com.notesagent.tenant.TenantContext.clear();
            server.stop(0);
        }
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

    @Test
    void syntheticRevision() throws Exception {
        var rows = MemoryRecallEvalTest.rows("events");
        var owner = UUID.randomUUID();
        var conversation = UUID.fromString(createConversation(login(owner)));
        String prior = null;
        UUID candidate = null;
        for (int id : new int[]{26, 27}) {
            var event = rows.stream().filter(e -> e.get("id").asInt() == id).findFirst().orElseThrow();
            var day = java.time.OffsetDateTime.parse(event.get("at").asText()).toLocalDate();
            String text = event.get("content").asText();
            var message = UUID.randomUUID();
            conversations.appendMessage(owner, conversation, message, "you", text, null);
            var signal = objectMapper.createObjectNode().put("kind", "recent").put("evidence", text)
                    .put("content", text).put("basis", candidate == null ? "contextual_clue" : "self_statement");
            if (candidate != null) signal.put("revises", candidate.toString());
            writer.recordSignal(owner, message, text, day, signal);
            writer.recordSignal(owner, message, text, day, signal);
            var visible = userMemory.relevant(owner, day, "紧张");
            if (candidate == null) {
                assertThat(userMemory.confirmedRecent(owner, day)).isEmpty();
                assertThat(visible).singleElement().extracting(UserMemory.Entry::state).isEqualTo("candidate");
                candidate = visible.getFirst().id();
                prior = text;
            } else {
                assertThat(visible).extracting(UserMemory.Entry::content).containsExactly(text).doesNotContain(prior);
                assertThat(userMemory.confirmedRecent(owner, day)).extracting(UserMemory.Entry::content).containsExactly(text);
                assertThat(userMemory.confirmedRecent(owner, day.plusDays(7))).isEmpty();
            }
        }
    }

    @Test
    void sharedRuntimeFencesStaleWorkersAndSeparatesAgents() throws Exception {
        assertThat(AgentRuns.Handler.class.isAssignableFrom(DialogueTurns.class)).isTrue();
        assertThat(AgentRuns.Handler.class.isAssignableFrom(ChiefOfStaffChat.class)).isTrue();
        UUID owner = UUID.randomUUID();
        login(owner);
        UUID id = UUID.randomUUID();
        var key = new AgentRuns.Key(owner,id,"dialogue");
        var busy = new com.notesagent.api.ApiException(409,"BUSY","busy");
        var first = runs.begin(key,java.util.Map.of(),busy);
        var chief = runs.begin(new AgentRuns.Key(owner,id,"chief"),java.util.Map.of(),busy);
        try {
            runs.track(first, () -> {
                runs.saveGraph(first.lease(),new AgentRuns.GraphState(6,0,false));
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        runs.saveGraph(first.lease(),new AgentRuns.GraphState(7,0,true)))
                        .isInstanceOf(com.notesagent.api.ApiException.class);
                return null;
            });
            var next = tenantJdbc.inTenant(owner,sql -> {
                sql.update("update app.agent_runs set expires=now()-interval '1 second' where owner_id=? and kind='dialogue'",owner);
                return runs.claim(key);
            });
            assertThat(next.attempts()).isEqualTo(2);
            assertThat(objectMapper.readTree(next.graphState()).path("reads").asInt()).isEqualTo(6);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> runs.track(first, () -> {
                runs.saveGraph(first.lease(),new AgentRuns.GraphState(5,0,false));
                return null;
            })).isInstanceOf(com.notesagent.api.ApiException.class);
            assertThat(runs.claim(key)).isNull();
            runs.finish(first);
            assertThat(runs.active(owner,id,"dialogue")).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> tenantJdbc.inTenant(owner,sql -> {
                runs.lock(sql,first);
                return null;
            })).isInstanceOf(org.springframework.dao.EmptyResultDataAccessException.class);
            runs.finish(next);
            assertThat(runs.active(owner,id,"dialogue")).isFalse();
            assertThat(runs.active(owner,id,"chief")).isTrue();
        } finally {
            runs.finish(chief);
            runs.finish(first);
        }
    }

    @Test
    void recoveredMessageCommitsOneReplyAndIgnoresDuplicateSubmission() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.fromString(createConversation(login(owner)));
        UUID message = UUID.randomUUID();
        conversations.appendMessage(owner,conversation,message,"you","今天先做一题",null);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/dialogue/stream", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                writeJson(exchange, """
                        {"result":{"action":"reply","answer":"可以从第一题开始。","discussion":{},"usage":[]}}
                        """);
            }
        });
        server.start();
        com.notesagent.tenant.TenantContext.set(owner);
        try {
            var gateway = new DialogueService(conversations, objectMapper, studyData,
                    userMemory, null, org.mockito.Mockito.mock(AccountModelKeys.class),
                    org.mockito.Mockito.mock(DialogueProfileJobs.class), reads, true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), 3, "test-token");
            var handler = new DialogueTurns(tenantJdbc,gateway,null,objectMapper,runs);
            var key = new AgentRuns.Key(owner,message,handler.kind());
            var first = runs.begin(key,Map.of("conversation",conversation,"zone","UTC"),
                    new com.notesagent.api.ApiException(409,"BUSY","busy"));
            var next = tenantJdbc.inTenant(owner,sql -> {
                sql.update("update app.conversation_messages set task_attempt=?, task_started_at=now() where id=?",first.lease(),message);
                sql.update("update app.agent_runs set expires=now()-interval '1 second' where owner_id=?",owner);
                return runs.claim(key);
            });
            handler.resume(next,TurnHarness.background(objectMapper));
            assertThat(runs.active(owner,message,handler.kind())).isFalse();
            handler.stream(conversation,message,"UTC");
            Integer rows = tenantJdbc.readInTenant(owner,sql -> sql.queryForObject(
                    "select count(*) from app.conversation_messages where conversation_id=?",Integer.class,conversation));
            assertThat(rows).isEqualTo(2);
            String action = tenantJdbc.readInTenant(owner,sql -> sql.queryForObject(
                    "select task_result->>'action' from app.conversation_messages where id=?",String.class,message));
            assertThat(action).isEqualTo("reply");
        } finally {
            server.stop(0);
            com.notesagent.tenant.TenantContext.clear();
        }
    }

    @Test
    void unknownCallWithoutCommitFencesLateReceiptAndOtherTurns() throws Exception {
        UUID owner = UUID.randomUUID();
        login(owner);
        var busy = new com.notesagent.api.ApiException(409,"BUSY","busy");
        var run = runs.begin(new AgentRuns.Key(owner,UUID.randomUUID(),"dialogue"),Map.of(),busy);
        var other = runs.begin(new AgentRuns.Key(owner,UUID.randomUUID(),"chief"),Map.of(),busy);
        UUID id = UUID.randomUUID();
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("command".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        try {
            runs.track(run, () -> {
                var begin = new ToolLedger.Event(id,"submit",digest,"begin");
                runs.toolCall(run.lease(),begin);
                var reconcile = new ToolLedger.Event(id,null,null,"reconcile");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> runs.track(other, () ->
                        runs.toolCall(other.lease(),reconcile))).isInstanceOf(com.notesagent.api.ApiException.class);
                var unknown = runs.toolCall(run.lease(),new ToolLedger.Event(id,null,null,"unknown"));
                assertThat(unknown.path("state").asText()).isEqualTo("UNKNOWN");
                assertThat(runs.toolCall(run.lease(),reconcile).path("state").asText()).isEqualTo("FAILED");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tenantJdbc.inTenant(owner,sql -> {
                    runs.lock(sql,run);
                    runs.ledger.receipt(sql,run,id,"command",Map.of("status","APPLIED"));
                    return null;
                })).isInstanceOf(com.notesagent.api.ApiException.class);
                return null;
            });
        } finally {
            runs.finish(run);
            runs.finish(other);
        }
    }

    @Test
    void sharedTraceIsScopedToOwnerAndEntry() throws Exception {
        UUID owner = UUID.randomUUID();
        String token = login(owner);
        String other = login(UUID.randomUUID());
        UUID id = UUID.randomUUID();
        for (String kind : java.util.List.of("dialogue","chief")) {
            var run = runs.begin(new AgentRuns.Key(owner,id,kind),Map.of(),new com.notesagent.api.ApiException(409,"BUSY","busy"));
            try {
                runs.track(run, () -> {
                    runs.trace(run.lease(),new AgentRuns.Trace("decide","",0,
                            new AgentRuns.GraphState(40,0,true,49,50,3,0,12345L)));
                    runs.saveGraph(run.lease(),new AgentRuns.GraphState(39,0,true,49,49,3,0,12345L));
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> runs.saveGraph(run.lease(),
                            new AgentRuns.GraphState(39,0,true,49,50,3,0,12345L)))
                            .isInstanceOf(com.notesagent.api.ApiException.class);
                    return null;
                });
            } finally {
                runs.finish(run);
            }
            String path = "/api/workspace/trace/"+kind+"/"+id;
            mvc.perform(get(path).header("Authorization","Bearer "+token)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.events.length()").value(1))
                    .andExpect(jsonPath("$.limits.calls").value(50))
                    .andExpect(jsonPath("$.events[0].stage").value("decide"));
            mvc.perform(get(path).header("Authorization","Bearer "+other)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.events.length()").value(0));
        }
    }
}
