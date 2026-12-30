package com.notesagent.api;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.llm.LlmClient;
import com.notesagent.auth.PasswordHasher;
import com.notesagent.chat.UserMemory;
import com.notesagent.notes.NoteRepository;
import com.notesagent.auth.UserRepository;
import com.notesagent.support.PostgresTestContainer;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class WorkspaceScheduleTest {
    @Autowired com.notesagent.chat.AgentRuns runs;
    private static final String TASKS = "/api/workspace/tasks";
    private static final String EVENTS = "/api/workspace/events";

    @Autowired com.notesagent.chat.DailyReviewWorker worker;
    @Autowired com.notesagent.chat.ChiefOfStaffChat chiefChat;
    @Autowired com.notesagent.tenant.TenantAwareJdbc db;
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired PasswordHasher hasher;
    @Autowired ObjectMapper json;
    @Autowired NoteRepository notes;
    @Autowired UserMemory memory;
    @org.springframework.test.context.bean.override.mockito.MockitoBean LlmClient model;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        PostgresTestContainer.registerProperties(registry);
    }

    @Test
    void stagesPreserveMonthlyAndWeeklyGoalsAcrossYearBoundary() throws Exception {
        String mine=auth(), other=auth(), url="/api/workspace/goal-periods", jan="?day=2027-01-01";
        String weekly="/api/workspace/weekly-goals"+jan;
        var week=mvc.perform(post(weekly).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Read","taskIds":[],"completed":true}
                """)).andExpect(status().isOk()).andReturn();
        var weekId=json.readTree(week.getResponse().getContentAsString()).at("/goals/0/id").asText();
        String phase="""
                {"title":"Learn","kind":"stage","starts":"2026-12-01","ends":"2027-02-01","actions":[]}
                """;
        var stage=mvc.perform(post(url).header("Authorization",mine).contentType(APPLICATION_JSON).content(phase))
                .andExpect(status().isOk()).andReturn();
        var id=json.readTree(stage.getResponse().getContentAsString()).at("/goals/0/id").asText();
        String month="""
                {"title":"Finish","kind":"month","starts":"2027-01-01","ends":"2027-01-01","parent":"%s",
                "completed":true,"actions":["%s"]}
                """.formatted(id,weekId);
        mvc.perform(post(url).header("Authorization",other).contentType(APPLICATION_JSON).content(month)).andExpect(status().isConflict());
        var saved=mvc.perform(post(url).header("Authorization",mine).contentType(APPLICATION_JSON).content(month))
                .andExpect(status().isOk()).andExpect(jsonPath("$.goals[0].achieved").value(1))
                .andExpect(jsonPath("$.goals[0].completed").value(false))
                .andExpect(jsonPath("$.goals[1].achieved").value(1)).andReturn();
        var monthId=json.readTree(saved.getResponse().getContentAsString()).at("/goals/1/id").asText();
        mvc.perform(post(url).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(month.replace("2027-01-01","2026-12-01"))).andExpect(status().isConflict());
        mvc.perform(put(url+"/"+id).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(phase.replace("2027-02-01","2026-12-01"))).andExpect(status().isConflict());
        mvc.perform(delete(url+"/"+id+jan).header("Authorization",mine)).andExpect(jsonPath("$.goals.length()").value(1))
                .andExpect(jsonPath("$.goals[0].parent").doesNotExist());
        mvc.perform(delete(url+"/"+monthId+jan).header("Authorization",mine)).andExpect(jsonPath("$.goals").isEmpty())
                .andExpect(jsonPath("$.actions[0].id").value(weekId)).andExpect(jsonPath("$.actions[0].parent").doesNotExist());
    }

    @Test
    void goalsTrackActualTimeIndependentlyAndProtectTaskLinks() throws Exception {
        String mine=auth(), other=auth(), base="/api/workspace/weekly-goals";
        var today=java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        var start=today.with(java.time.DayOfWeek.MONDAY);
        String query="?day="+today;
        mvc.perform(post(TASKS).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Read\"}")).andExpect(status().isNoContent());
        var board=mvc.perform(get(TASKS).header("Authorization",mine)).andReturn();
        String task=json.readTree(board.getResponse().getContentAsString()).at("/0/id").asText();
        String body="""
                {"title":"Finish book","budget":60,"taskIds":["%s"]}
                """.formatted(task);
        mvc.perform(post(base+query).header("Authorization",other).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isConflict());
        mvc.perform(get(base+query).header("Authorization",other)).andExpect(jsonPath("$.goals").isEmpty());
        var result=mvc.perform(post(base+query).header("Authorization",mine).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.start").value(start.toString())).andReturn();
        String id=json.readTree(result.getResponse().getContentAsString()).at("/goals/0/id").asText();
        mvc.perform(post(base+query).header("Authorization",mine).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/workspace/brief?zone=UTC").header("Authorization",mine))
                .andExpect(jsonPath("$.items[0].level").value("advance"));
        mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Read","taskId":"%s","startsAt":"%sT09:00","endsAt":"%sT09:30"}
                """.formatted(task,start,start))).andExpect(status().isNoContent());
        mvc.perform(get(base+query).header("Authorization",mine)).andExpect(jsonPath("$.goals[0].scheduledMinutes").value(30))
                .andExpect(jsonPath("$.goals[0].actualMinutes").value(0));
        var events=mvc.perform(get(EVENTS+"?from="+start+"&to="+start.plusDays(1)).header("Authorization",mine)).andReturn();
        var e=json.readTree(events.getResponse().getContentAsString()).get(0);
        mvc.perform(put("/api/workspace/planning-review").header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"marks":[{"id":"%s","version":"%s","outcome":"done","actualMinutes":65}]}
                """.formatted(e.get("id").asText(),e.get("feedbackVersion").asText()))).andExpect(status().isNoContent());
        mvc.perform(get(base+query).header("Authorization",mine)).andExpect(jsonPath("$.goals[0].actualMinutes").value(65))
                .andExpect(jsonPath("$.goals[0].scheduledMinutes").value(0)).andExpect(jsonPath("$.goals[0].completed").value(false));
        mvc.perform(get(base+"?day="+start.plusWeeks(1)).header("Authorization",mine)).andExpect(jsonPath("$.goals").isEmpty());
        mvc.perform(put(base+"/"+id+query).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(body.replace(":60,",":90,"))).andExpect(jsonPath("$.goals[0].budget").value(90));
        mvc.perform(delete(base+"/"+id+query).header("Authorization",other)).andExpect(status().isNotFound());
        mvc.perform(delete(base+"/"+id+query).header("Authorization",mine)).andExpect(jsonPath("$.goals").isEmpty());
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$[0].id").value(task));
    }

    @Test
    void briefCountsOverlapsOnceAndCreditsLinkedReservations() throws Exception {
        String mine=auth(), url="/api/workspace/brief?zone=UTC";
        var day=java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        mvc.perform(post(TASKS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Study","dueOn":"%s","estimatedMinutes":820}
                """.formatted(day))).andExpect(status().isNoContent());
        var board=mvc.perform(get(TASKS).header("Authorization",mine)).andReturn();
        String id=json.readTree(board.getResponse().getContentAsString()).at("/0/id").asText();
        for (String event : java.util.List.of("""
                {"title":"Today","startsAt":"%sT08:00","endsAt":"%sT22:00"}
                """.formatted(day.minusDays(1),day.minusDays(1)), """
                {"title":"Study","taskId":"%s","startsAt":"%sT08:00","endsAt":"%sT10:00"}
                """.formatted(id,day,day), """
                {"title":"Overlap","startsAt":"%sT09:00","endsAt":"%sT10:00"}
                """.formatted(day,day))) {
            mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content(event))
                    .andExpect(status().isNoContent());
        }
        mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.alerts").isEmpty());
        mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Lecture","startsAt":"%sT12:00","endsAt":"%sT13:00"}
                """.formatted(day,day))).andExpect(status().isNoContent());
        mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.alerts[0]").value(
                org.hamcrest.Matchers.containsString("700 分钟，日历空档约 660 分钟")));
    }

    @Test
    void briefRanksOpenTasksAndKeepsCorrectionsPrivate() throws Exception {
        var day=java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        String mine=auth(), other=auth(), path="/api/workspace/brief", url=path+"?zone=UTC";
        for (String input:java.util.List.of("""
                {"title":"Later"}
                ""","""
                {"title":"Urgent","dueOn":"%s","estimatedMinutes":1440}
                """.formatted(day),"""
                {"title":"Done","status":"done"}
                """)) {
            mvc.perform(post(TASKS).header("Authorization",mine).contentType(APPLICATION_JSON).content(input))
                    .andExpect(status().isNoContent());
        }
        var result=mvc.perform(get(url).header("Authorization",mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].title").value("Urgent"))
                .andExpect(jsonPath("$.items[0].level").value("focus"))
                .andExpect(jsonPath("$.alerts").isNotEmpty()).andReturn();
        var id=json.readTree(result.getResponse().getContentAsString()).at("/items/1/id").asText();
        when(model.complete(anyString(),anyString())).thenReturn(new LlmClient.Completion("""
                {"summary":"Plan","choices":[{"id":"%s","level":"wait","reason":"Waiting"}]}
                """.formatted(id),0,0,"fake"));
        mvc.perform(post(url).header("Authorization",mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[1].level").value("wait"));
        mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.analyzed").value(true));
        mvc.perform(post(url+"&automatic=true").header("Authorization",mine)).andExpect(jsonPath("$.analyzed").value(true));
        verify(model).complete(contains("决策简报"),anyString());
        String edit=path+"/"+id+"?zone=UTC&day="+day+"&level=";
        mvc.perform(put(edit+"advance").header("Authorization",other)).andExpect(status().isNotFound());
        mvc.perform(put(edit+"advance").header("Authorization",mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[1].manual").value(true)).andExpect(jsonPath("$.items[1].level").value("advance"));
        mvc.perform(put(edit+"auto").header("Authorization",mine)).andExpect(jsonPath("$.items[1].manual").value(false)).andExpect(jsonPath("$.items[1].level").value("wait"));
        mvc.perform(get(url).header("Authorization",other)).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void reflectionCanStandAloneAndSupportsQuestions() throws Exception {
        var owner=UUID.randomUUID();
        String mine=auth(owner),other=auth(),root="/api/workspace/planning-review";
        var day=java.time.LocalDate.now().minusDays(1);
        String url=root+"?day="+day;
        mvc.perform(put(root).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"day":"%s","marks":[],"reflection":"Moved study to evening and finished"}
                """.formatted(day))).andExpect(status().isNoContent());
        when(model.complete(anyString(),contains("Moved study"))).thenReturn(new LlmClient.Completion("""
                {"summary":"Finished later","question":"What changed?"}
                """,0,0,"fake"));
        db.inTenant(owner,sql -> sql.update("update app.daily_reviews set due=now() where owner_id=?",owner));
        worker.poll();
        var response=mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.daily[0].question").value("What changed?"))
                .andExpect(jsonPath("$.daily[0].result").value("Finished later")).andReturn();
        var path=root+"/questions/"+json.readTree(response.getResponse().getContentAsString()).at("/daily/0/questionId").asText();
        mvc.perform(delete(path).header("Authorization",other)).andExpect(status().isNoContent());
        mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.daily[0].question").exists());
        doAnswer(call -> {
            java.util.function.Consumer<String> emit=call.getArgument(2);
            emit.accept("Understood");
            return null;
        }).when(model).streamComplete(anyString(),contains("reviewDiscussion"),any());
        var req=mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(chiefMessage(UUID.randomUUID().toString(),"【复盘回应 "+path.substring(path.lastIndexOf('/')+1)+"】I had a meeting")))
                .andReturn();
        mvc.perform(asyncDispatch(req)).andExpect(content().string(org.hamcrest.Matchers.containsString("Understood")));
        mvc.perform(get(url).header("Authorization",mine)).andExpect(jsonPath("$.daily[0].question").doesNotExist());
        var check = "select count(*) from app.chief_memory_evidence where owner_id=? and review_evidence_id is not null";
        Integer linked = db.readInTenant(owner, sql -> sql.queryForObject(check,Integer.class,owner));
        assertThat(linked).isEqualTo(1);
        var contexts = new java.util.concurrent.CopyOnWriteArrayList<String>();
        doAnswer(call -> {
            contexts.add(call.getArgument(1));
            java.util.function.Consumer<String> emit = call.getArgument(2);
            emit.accept("Acknowledged");
            return null;
        }).when(model).streamComplete(anyString(), anyString(), any());
        String chat = "/api/workspace/chief-chat";
        var before = mvc.perform(post(chat).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(chiefMessage(UUID.randomUUID().toString(),"Talk about my preferences"))).andReturn();
        mvc.perform(asyncDispatch(before)).andExpect(status().isOk());
        assertThat(contexts.getLast()).contains("I had a meeting");
        mvc.perform(delete(root+"/daily/"+day).header("Authorization",mine)).andExpect(status().isNoContent());
        Integer revoked = db.readInTenant(owner, sql -> sql.queryForObject(check,Integer.class,owner));
        assertThat(revoked).isZero();
        var after = mvc.perform(post(chat).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(chiefMessage(UUID.randomUUID().toString(),"Talk about my preferences again"))).andReturn();
        mvc.perform(asyncDispatch(after)).andExpect(status().isOk());
        assertThat(contexts).hasSize(2);
        assertThat(contexts.getLast()).doesNotContain("I had a meeting", "What changed?", "Understood");
        mvc.perform(get("/api/workspace/chief-chat").header("Authorization",mine))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("I had a meeting")));
    }

    @Test
    void dailyReviewUsesOnlyMarkedRowsAndInvalidatesCorrections() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner), other = auth();
        var day = java.time.LocalDate.now().minusDays(1);
        String review = "/api/workspace/planning-review", summary = review+"?day="+day;
        for (String title : java.util.List.of("Reading","Private")) {
            mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"%s","startsAt":"%sT09:00","endsAt":"%sT10:00"}
                """.formatted(title,day,day))).andExpect(status().isNoContent());
        }
        String range = EVENTS+"?from="+day+"&to="+day.plusDays(1);
        when(model.complete(anyString(),anyString())).thenReturn(new LlmClient.Completion("阅读已完成。",0,0,"test"));
        for (String outcome : java.util.List.of("done","missed")) {
            var rows = json.readTree(mvc.perform(get(range).header("Authorization",mine)).andReturn().getResponse().getContentAsString());
            var e = rows.get(0).get("title").asText().equals("Reading") ? rows.get(0) : rows.get(1);
            mvc.perform(put(review).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"zone":"Asia/Shanghai","marks":[{"id":"%s","version":"%s","outcome":"%s"}]}
                """.formatted(e.get("id").asText(),e.get("feedbackVersion").asText(),outcome))).andExpect(status().isNoContent());
            mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.daily[0].status").value("pending"))
                    .andExpect(jsonPath("$.daily[0].result").doesNotExist());
            if (outcome.equals("missed")) break;
            db.inTenant(owner,sql -> sql.update("update app.daily_reviews set due=now() where owner_id=?",owner));
            worker.poll();
            worker.poll();
            verify(model).complete(contains("复盘一天"),contains("Reading"));
            verify(model,org.mockito.Mockito.never()).complete(anyString(),contains("Private"));
            mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.daily[0].result").value("阅读已完成。"));
            mvc.perform(get(summary).header("Authorization",other)).andExpect(jsonPath("$.daily").isEmpty());
        }
        String daily = review+"/daily/"+day;
        mvc.perform(post(daily).header("Authorization",other)).andExpect(status().isConflict());
        when(model.complete(anyString(),anyString())).thenThrow(new IllegalStateException("offline"))
                .thenReturn(new LlmClient.Completion("已修正。",0,0,"test"));
        mvc.perform(post(daily).header("Authorization",mine)).andExpect(status().isAccepted());
        org.awaitility.Awaitility.await().untilAsserted(() -> mvc.perform(get(summary).header("Authorization",mine))
                .andExpect(jsonPath("$.daily[0].status").value("retry")));
        mvc.perform(post(daily).header("Authorization",mine)).andExpect(status().isAccepted());
        mvc.perform(post(daily).header("Authorization",mine)).andExpect(status().isConflict());
        org.awaitility.Awaitility.await().untilAsserted(() -> mvc.perform(get(summary).header("Authorization",mine))
                .andExpect(jsonPath("$.daily[0].result").value("已修正。")));
        mvc.perform(delete(review+"/daily/"+day).header("Authorization",mine)).andExpect(status().isNoContent());
        mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.daily").isEmpty());
    }

    @Test
    void feedbackIsPrivateVersionedAndCorrectable() throws Exception {
        String mine = auth(), other = auth(), review = "/api/workspace/planning-review";
        for (int day = 11; day <= 13; day++) {
            mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON).content("""
                {"title":"Lab","startsAt":"2026-12-%dT09:00","endsAt":"2026-12-%dT10:00"}
                """.formatted(day,day))).andExpect(status().isNoContent());
        }
        String range = EVENTS+"?from=2026-12-11&to=2026-12-14";
        var events = json.readTree(mvc.perform(get(range).header("Authorization", mine)).andReturn().getResponse().getContentAsString());
        var batch = json.createObjectNode();
        var marks = batch.putArray("marks");
        for (var e : events) {
            marks.addObject().put("id",e.get("id").asText()).put("version",e.get("feedbackVersion").asText())
                    .put("outcome","done").put("actualMinutes",90);
        }
        for (String key : java.util.List.of(other,mine,mine)) {
            var result = mvc.perform(put(review).header("Authorization",key).contentType(APPLICATION_JSON).content(batch.toString()));
            result.andExpect(status().is(key.equals(other) || marks.size()==1 ? 409 : 204));
            if (key.equals(mine)) while (marks.size()>1) marks.remove(1);
        }
        String summary = review+"?day=2026-12-13";
        mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.patterns.length()").value(2));
        mvc.perform(get(summary).header("Authorization",other)).andExpect(jsonPath("$.patterns").isEmpty());
        mvc.perform(put(review+"/setting").header("Authorization",mine).contentType(APPLICATION_JSON)
                .content("""
                    {"key":"energy:2026-12-13","value":"疲惫"}
                    """)).andExpect(status().isNoContent());
        mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.energy").value("疲惫"));
        mvc.perform(get(summary).header("Authorization",other)).andExpect(jsonPath("$.energy").value(""));
        var latest = json.readTree(mvc.perform(get(range).header("Authorization",mine)).andReturn().getResponse().getContentAsString());
        marks.removeAll();
        marks.addObject().put("id",latest.get(0).get("id").asText()).put("version",latest.get(0).get("feedbackVersion").asText());
        mvc.perform(put(review).header("Authorization",mine).contentType(APPLICATION_JSON).content(batch.toString()))
                .andExpect(status().isNoContent());
        mvc.perform(get(summary).header("Authorization",mine)).andExpect(jsonPath("$.patterns").isEmpty());
    }

    @Test
    void taskToCalendarLifecycleAndAccountIsolation() throws Exception {
        String mine = auth();
        String other = auth();
        mvc.perform(post(TASKS).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Prepare slides\"}")).andExpect(status().isNoContent());
        var board = mvc.perform(get(TASKS).header("Authorization", mine))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("todo"))
                .andExpect(jsonPath("$[0].scheduled").value(false)).andReturn();
        String id = json.readTree(board.getResponse().getContentAsString()).get(0).get("id").asText();
        mvc.perform(patch(TASKS + "/" + id + "/status").header("Authorization", mine).contentType(APPLICATION_JSON)
                .content("{\"status\":\"doing\"}")).andExpect(status().isNoContent());
        mvc.perform(put(TASKS + "/" + id).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Prepare slides\",\"dueOn\":\"2026-12-15\"}")).andExpect(status().isNoContent());
        String event = """
                {"title":"Prepare slides","taskId":"%s","startsAt":"2026-12-11T00:00","endsAt":"2026-12-12T00:00","allDay":true}
                """.formatted(id);
        mvc.perform(post(EVENTS).header("Authorization", other).contentType(APPLICATION_JSON).content(event))
                .andExpect(status().isNotFound());
        mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON).content(event))
                .andExpect(status().isNoContent());
        mvc.perform(get(TASKS).header("Authorization", mine)).andExpect(jsonPath("$[0].scheduled").value(true))
                .andExpect(jsonPath("$[0].status").value("doing")).andExpect(jsonPath("$[0].dueOn").value("2026-12-15"));
        String visible = EVENTS + "?from=2026-12-11&to=2026-12-12";
        mvc.perform(get(visible).header("Authorization", other)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(EVENTS + "?from=2026-12-12&to=2026-12-13").header("Authorization", mine))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(delete(TASKS + "/" + id).header("Authorization", mine)).andExpect(status().isNoContent());
        mvc.perform(get(visible).header("Authorization", mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Prepare slides")).andExpect(jsonPath("$[0].taskId").doesNotExist());
    }

    @Test
    void tasksSortByDueDateAndPersistOptionalEstimates() throws Exception {
        String key = auth();
        for (String input : new String[] {
                "{\"title\":\"Sooner\",\"dueOn\":\"2026-12-13\",\"estimatedMinutes\":90}",
                "{\"title\":\"No deadline\"}",
                "{\"title\":\"Later\",\"dueOn\":\"2026-12-31\"}"
        }) {
            mvc.perform(post(TASKS).header("Authorization", key).contentType(APPLICATION_JSON).content(input))
                    .andExpect(status().isNoContent());
        }
        var board = mvc.perform(get(TASKS).header("Authorization", key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Sooner"))
                .andExpect(jsonPath("$[1].title").value("Later"))
                .andExpect(jsonPath("$[2].title").value("No deadline"))
                .andExpect(jsonPath("$[0].estimatedMinutes").value(90))
                .andExpect(jsonPath("$[2].estimatedMinutes").doesNotExist()).andReturn();
        String id = json.readTree(board.getResponse().getContentAsString()).get(0).get("id").asText();
        mvc.perform(put(TASKS + "/" + id).header("Authorization", key).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Sooner\",\"dueOn\":\"2026-12-13\",\"estimatedMinutes\":0}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put(TASKS + "/" + id).header("Authorization", key).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Sooner\",\"dueOn\":\"2026-12-13\",\"estimatedMinutes\":null}"))
                .andExpect(status().isNoContent());
        mvc.perform(get(TASKS).header("Authorization", key)).andExpect(jsonPath("$[0].estimatedMinutes").doesNotExist());
    }

    @Test
    void chiefOfStaffSavesOnlyGroundedCandidatesAndAcceptsIntoBoard() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner);
        String other = auth();
        UUID allowed = UUID.randomUUID();
        UUID privateNote = UUID.randomUUID();
        notes.insert(allowed, owner, "Weekly review", "The presentation has no rehearsal.");
        notes.insert(privateNote, owner, "Private journal", "Private contents");
        memory.setNote(owner, allowed, true);
        String base = "/api/workspace/task-suggestions";
        String analyze = base + "/analyze?today=2026-12-09";
        mvc.perform(post(TASKS).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content("""
                        {"title":"Prepare slides"}
                        """)).andExpect(status().isNoContent());
        when(model.complete(anyString(), anyString())).thenReturn(new LlmClient.Completion("""
                [
                  {"title":"Book a rehearsal","reason":"The presentation is getting close","noteId":"%s","evidence":"has no rehearsal"},
                  {"title":"Ask for feedback","reason":"Get another perspective","noteId":"%s","evidence":"has no rehearsal"},
                  {"title":"Invented suggestion","reason":"Invented reason","noteId":"%s","evidence":"made up"},
                  {"title":"Private suggestion","reason":"Should never be saved","noteId":"%s","evidence":"Private contents"},
                  {"title":"Prepare slides","reason":"Already on the board","noteId":"%s","evidence":"has no rehearsal"}
                ]
                """.formatted(allowed, allowed, allowed, privateNote, allowed), 0, 0, "fake"));
        mvc.perform(post(analyze).header("Authorization", mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$.added").value(2));
        verify(model).complete(anyString(), contains("The presentation has no rehearsal."));
        verify(model, org.mockito.Mockito.never()).complete(anyString(), contains("Private contents"));

        var list = mvc.perform(get(base).header("Authorization", mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].noteTitle").value("Weekly review"))
                .andExpect(jsonPath("$[0].evidence").value("has no rehearsal")).andReturn();
        var candidates = json.readTree(list.getResponse().getContentAsString());
        String first = candidates.get(0).get("id").asText();
        String second = candidates.get(1).get("id").asText();
        mvc.perform(get(base).header("Authorization", other)).andExpect(jsonPath("$").isEmpty());
        mvc.perform(post(base + "/" + first + "/accept").header("Authorization", mine)).andExpect(status().isNoContent());
        mvc.perform(post(base + "/" + first + "/accept").header("Authorization", mine)).andExpect(status().isNotFound());
        mvc.perform(get(TASKS).header("Authorization", mine)).andExpect(jsonPath("$[0].title").value("Book a rehearsal"))
                .andExpect(jsonPath("$[0].status").value("todo"));
        mvc.perform(post(analyze).header("Authorization", mine)).andExpect(jsonPath("$.added").value(0));

        memory.setNote(owner, allowed, false);
        mvc.perform(get(base).header("Authorization", mine)).andExpect(jsonPath("$").isEmpty());
        mvc.perform(post(base + "/" + second + "/accept").header("Authorization", mine)).andExpect(status().isNotFound());
    }

    @Test
    void chiefChatStreamsAndContinuesOnePrivateHistory() throws Exception {
        String mine = auth();
        String other = auth();
        String chat = "/api/workspace/chief-chat";
        java.util.List<String> contexts = new java.util.concurrent.CopyOnWriteArrayList<>();
        doAnswer(call -> {
            contexts.add(call.getArgument(1));
            java.util.function.Consumer<String> emit = call.getArgument(2);
            emit.accept("Schedule");
            emit.accept(" a buffer.");
            return null;
        }).when(model).streamComplete(anyString(), anyString(), any());

        String first = UUID.randomUUID().toString();
        for (String body : java.util.List.of(
                chiefMessage(first, "我习惯上午学习。"),
                chiefMessage(UUID.randomUUID().toString(), "When should I rehearse?"),
                chiefMessage(first, "我习惯上午学习。")
        )) {
            var request = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(body))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        }

        mvc.perform(get(chat + "/" + first).header("Authorization", mine))
                .andExpect(jsonPath("$.running").value(false))
                .andExpect(jsonPath("$.turn.id").value(first));
        mvc.perform(get(chat + "/" + first).header("Authorization", other))
                .andExpect(jsonPath("$.running").value(false))
                .andExpect(jsonPath("$.turn").doesNotExist());
        mvc.perform(get(chat).header("Authorization", mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].question").value("我习惯上午学习。"))
                .andExpect(jsonPath("$[0].progress[0].text").value("整理对话上下文"))
                .andExpect(jsonPath("$[0].progress[2].text").value("组织回复"))
                .andExpect(jsonPath("$[0].progress[2].elapsedMs").isNumber())
                .andExpect(jsonPath("$[0].progress[3].text").value("输出正文"))
                .andExpect(jsonPath("$[2]").doesNotExist());
        mvc.perform(get(chat).header("Authorization", other)).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        org.assertj.core.api.Assertions.assertThat(contexts).hasSize(2);
        org.assertj.core.api.Assertions.assertThat(json.readTree(contexts.get(1))
                .at("/recentConversation/0/question").asText()).isEqualTo("我习惯上午学习。");
        assertThat(json.readTree(contexts.get(1)).path("memoryScope").asText()).isEqualTo("ON_DEMAND");
        org.assertj.core.api.Assertions.assertThat(contexts.get(1)).contains("我习惯上午学习。");
    }

    @Test
    void dayPlanKeepsDraftsSeparateAndChecksTheCalendarAtConfirmation() throws Exception {
        String mine = auth();
        String other = auth();
        var today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        var day = today.plusDays(1);
        String base = "/api/workspace/day-plans/" + day;
        String zone = "?zone=UTC";
        String events = EVENTS + "?from=" + day + "&to=" + day.plusDays(1);
        String initial = """
                {"blocks":[
                  {"start":"09:00","end":"10:00","title":"Prepare talk","kind":"task","taskId":null,"reason":"Focus"},
                  {"start":"11:00","end":"12:00","title":"Review notes","kind":"task","taskId":null,"reason":"Prepare"}
                ],"deferred":[{"title":"Follow up","reason":"Wait for feedback"}]}
                """;
        when(model.complete(anyString(), anyString())).thenReturn(new LlmClient.Completion(initial, 0, 0, "fake"));
        var created = mvc.perform(post(base + "/generate" + zone).header("Authorization", mine)
                        .contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.draft.applied").value(false)).andReturn();
        var draft = json.readTree(created.getResponse().getContentAsString()).get("draft");
        String first = draft.get("revision").asText();
        mvc.perform(get(events).header("Authorization", mine)).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(base + zone).header("Authorization", other)).andExpect(jsonPath("$.draft").doesNotExist());
        mvc.perform(get("/api/workspace/day-plans/" + today + zone).header("Authorization", mine))
                .andExpect(jsonPath("$.draft").doesNotExist());

        mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON).content("""
                {"title":"Existing meeting","startsAt":"%sT11:30","endsAt":"%sT12:30","allDay":false}
                """.formatted(day, day))).andExpect(status().isNoContent());
        String firstRevision = json.writeValueAsString(java.util.Map.of("revision", first));
        mvc.perform(get(events).header("Authorization", mine)).andExpect(jsonPath("$[0].title").value("Existing meeting"))
                .andExpect(jsonPath("$[1]").doesNotExist());

        var saved = mvc.perform(put(base + zone).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("revision", first, "contents",
                        json.readTree(initial.replace("11:00", "11:15"))))))
                .andExpect(status().isOk()).andReturn();
        String latest = json.readTree(saved.getResponse().getContentAsString()).get("draft").get("revision").asText();
        mvc.perform(post(base + "/apply" + zone).header("Authorization", mine)
                .contentType(APPLICATION_JSON).content(firstRevision)).andExpect(status().isConflict());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(base + "/apply" + zone).header("Authorization", mine).contentType(APPLICATION_JSON)
                            .content(json.writeValueAsString(java.util.Map.of("revision", latest))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.draft.applied").value(true));
        }
        mvc.perform(get(events).header("Authorization", mine))
                .andExpect(jsonPath("$[0].title").value("Prepare talk"))
                .andExpect(jsonPath("$[1].title").value("Review notes"))
                .andExpect(jsonPath("$[2]").doesNotExist());
    }

    @Test
    void chiefChatUsesTheApprovedReplyToUpdateOnlyTheDraft() throws Exception {
        String mine = auth();
        String other = auth();
        String chat = "/api/workspace/chief-chat";
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String proposalId = UUID.randomUUID().toString();
        propose(mine, day, proposalId, """
                {"blocks":[{"start":"14:00","end":"14:30","title":"练习演示","kind":"task","taskId":null,"reason":""}],"deferred":[]}
                """);
        mvc.perform(get(chat).header("Authorization", mine))
                .andExpect(jsonPath("$[0].outcome").value("PROPOSAL"))
                .andExpect(jsonPath("$[0].answer").value("安排如下"))
                .andExpect(jsonPath("$[0].proposal.day").value(day.toString()))
                .andExpect(jsonPath("$[0].proposal.contents.blocks[0].start").value("14:00"));
        org.mockito.Mockito.clearInvocations(model);
        var body = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "好，就这样安排把",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "updatePlan", true, "proposalId", proposalId));
        var foreign = mvc.perform(post(chat).header("Authorization", other).contentType(APPLICATION_JSON).content(body)).andReturn();
        mvc.perform(asyncDispatch(foreign)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")));
        var confirmed = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(body)).andReturn();
        mvc.perform(asyncDispatch(confirmed)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        mvc.perform(get("/api/workspace/day-plans/" + day + "?zone=UTC").header("Authorization", mine))
                .andExpect(jsonPath("$.draft.applied").value(false))
                .andExpect(jsonPath("$.draft.contents.blocks[0].title").value("练习演示"))
                .andExpect(jsonPath("$.calendar").isEmpty());
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @Test
    void chatConfirmationOverridesConflictsAndPreservesAdjacentEvents() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String base = "/api/workspace/day-plans/" + day;
        String zone = "?zone=UTC";
        String chat = "/api/workspace/chief-chat";
        String original = """
                {"blocks":[{"start":"09:00","end":"10:00","title":"Old plan","kind":"task","taskId":null,"reason":""}],"deferred":[]}
                """;
        String replacement = original.replace("Old plan", "New plan").replace("10:00", "10:30");
        when(model.complete(anyString(), anyString())).thenReturn(new LlmClient.Completion(original, 0, 0, "fake"));
        var generated = mvc.perform(post(base + "/generate" + zone).header("Authorization", mine)
                .contentType(APPLICATION_JSON).content("{}")).andExpect(status().isOk()).andReturn();
        String revision = json.readTree(generated.getResponse().getContentAsString()).path("draft").path("revision").asText();
        mvc.perform(post(base + "/apply" + zone).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("revision", revision))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.calendar[0].replaceable").value(true));
        mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("title", "Fixed meeting", "description", "",
                        "startsAt", day + "T10:15", "endsAt", day + "T11:00", "allDay", false)))).andExpect(status().isNoContent());

        mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("title", "Adjacent", "description", "",
                        "startsAt", day + "T10:30", "endsAt", day + "T11:30", "allDay", false)))).andExpect(status().isNoContent());
        String badId = UUID.randomUUID().toString();
        String overlapping = replacement.replace("}]", "}," + json.readTree(original).path("blocks").get(0) + "]");
        propose(mine, day, badId, overlapping);
        var invalid = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "采用这版",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "applyPlan", true, "proposalId", badId));
        var rejected = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(invalid)).andReturn();
        mvc.perform(asyncDispatch(rejected)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")));
        mvc.perform(get(base + zone).header("Authorization", mine))
                .andExpect(jsonPath("$.draft.revision").value(revision))
                .andExpect(jsonPath("$.calendar[0].title").value("Old plan"))
                .andExpect(jsonPath("$.calendar[1].title").value("Fixed meeting"));

        String goodId = UUID.randomUUID().toString();
        propose(mine, day, goodId, replacement);
        org.mockito.Mockito.clearInvocations(model);
        var scheduled = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "采用这版",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "applyPlan", true, "proposalId", goodId));
        for (int i = 0; i < 2; i++) {
            var change = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(scheduled)).andReturn();
            mvc.perform(asyncDispatch(change)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("\"outcome\":\"APPLIED\"")));
        }
        mvc.perform(get(base + zone).header("Authorization", mine))
                .andExpect(jsonPath("$.draft.applied").value(true))
                .andExpect(jsonPath("$.calendar[0].title").value("New plan"))
                .andExpect(jsonPath("$.calendar[0].endsAt").value(org.hamcrest.Matchers.startsWith(day + "T10:30")))
                .andExpect(jsonPath("$.calendar[1].title").value("Adjacent"))
                .andExpect(jsonPath("$.calendar[2]").doesNotExist());
        mvc.perform(get(EVENTS + "?from=" + day + "&to=" + day.plusDays(1)).header("Authorization", mine))
                .andExpect(jsonPath("$[0].title").value("New plan"))
                .andExpect(jsonPath("$[1].title").value("Adjacent"))
                .andExpect(jsonPath("$[2]").doesNotExist());
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @Test
    void confirmationKeepsAllDayAndOutsideDayPortions() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String base = "/api/workspace/day-plans/" + day;
        for (boolean allDay : new boolean[]{true, false}) {
            mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON)
                    .content(json.writeValueAsString(java.util.Map.of("title", allDay ? "Holiday" : "Trip",
                            "startsAt", allDay ? day + "T00:00" : day.minusDays(1) + "T22:00",
                            "endsAt", day.plusDays(1) + (allDay ? "T00:00" : "T02:00"), "allDay", allDay))))
                    .andExpect(status().isNoContent());
        }
        when(model.complete(anyString(), anyString())).thenReturn(new LlmClient.Completion("""
                {"blocks":[{"start":"09:00","end":"10:00","title":"Talk","kind":"task","taskId":null,"reason":""}],"deferred":[]}
                """, 0, 0, "fake"));
        var generated = mvc.perform(post(base + "/generate?zone=UTC").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content("{}")).andExpect(status().isOk()).andReturn();
        var revision = json.readTree(generated.getResponse().getContentAsString()).path("draft").path("revision");
        mvc.perform(post(base + "/apply?zone=UTC").header("Authorization", mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("revision", revision))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.calendar[0].endsAt").value(org.hamcrest.Matchers.startsWith(day + "T09:00")))
                .andExpect(jsonPath("$.calendar[1].title").value("Holiday"))
                .andExpect(jsonPath("$.calendar[2].title").value("Talk"));
        mvc.perform(get(EVENTS + "?from=" + day.plusDays(1) + "&to=" + day.plusDays(2)).header("Authorization", mine))
                .andExpect(jsonPath("$[0].title").value("Trip"))
                .andExpect(jsonPath("$[0].startsAt").value(org.hamcrest.Matchers.startsWith(day.plusDays(1) + "T00:00")))
                .andExpect(jsonPath("$[0].endsAt").value(org.hamcrest.Matchers.startsWith(day.plusDays(1) + "T02:00")));
    }

    @Test
    void editedDraftInvalidatesEarlierProposal() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String base = "/api/workspace/day-plans/" + day;
        String id = UUID.randomUUID().toString();
        String contents = """
                {"blocks":[{"start":"14:00","end":"14:30","title":"Original","kind":"task","reason":""}],"deferred":[]}
                """;
        propose(mine, day, id, contents);
        when(model.complete(anyString(), anyString())).thenReturn(
                new LlmClient.Completion(contents.replace("Original", "Changed"), 0, 0, "fake"));
        mvc.perform(post(base + "/generate?zone=UTC").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content("{}")).andExpect(status().isOk());
        var body = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "采用这版",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "applyPlan", true, "proposalId", id));
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content(body)).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")));
        mvc.perform(get(base + "?zone=UTC").header("Authorization", mine))
                .andExpect(jsonPath("$.draft.contents.blocks[0].title").value("Changed"))
                .andExpect(jsonPath("$.calendar").isEmpty());
    }

    @Test
    void partialConfirmationMovesByIdAndPreservesOtherChiefEvents() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String base = "/api/workspace/day-plans/" + day;
        String chat = "/api/workspace/chief-chat";
        String initial = """
                {"blocks":[
                 {"start":"09:00","end":"10:00","title":"Focus","kind":"task","reason":"Keep notes"},
                 {"start":"11:00","end":"12:00","title":"Focus","kind":"task","reason":""},
                 {"start":"13:00","end":"14:00","title":"Cancel","kind":"task","reason":""},
                 {"start":"15:00","end":"16:00","title":"Conflict","kind":"task","reason":""}],"deferred":[]}
                """;
        when(model.complete(anyString(), anyString())).thenReturn(new LlmClient.Completion(initial, 0, 0, "fake"));
        var draft = mvc.perform(post(base + "/generate?zone=UTC").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content("{}")).andReturn();
        var rev = json.readTree(draft.getResponse().getContentAsString()).at("/draft/revision");
        var applied = mvc.perform(post(base + "/apply?zone=UTC").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of("revision", rev))))
                .andExpect(status().isOk()).andReturn();
        var events = json.readTree(applied.getResponse().getContentAsString()).path("calendar");
        String id = UUID.randomUUID().toString();
        propose(mine, day, id, """
                [{"action":"move","eventId":"%s","start":"15:30","end":"16:30"},
                 {"action":"cancel","eventId":"%s"},{"action":"add","title":"Walk","start":"17:00","end":"17:30"}]
                """.formatted(events.at("/0/id").asText(), events.at("/2/id").asText()));
        mvc.perform(get(chat).header("Authorization", mine))
                .andExpect(jsonPath("$[0].proposal.patch.conflicts[0].title").value("Conflict"));
        String body = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "确认",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "applyPlan", true, "proposalId", id));
        org.mockito.Mockito.clearInvocations(model);
        for (int i = 0; i < 2; i++) {
            var request = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(body)).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        }
        org.mockito.Mockito.verifyNoInteractions(model);
        mvc.perform(get(base + "?zone=UTC").header("Authorization", mine))
                .andExpect(jsonPath("$.calendar.length()").value(3))
                .andExpect(jsonPath("$.calendar[0].id").value(events.at("/1/id").asText()))
                .andExpect(jsonPath("$.calendar[1].id").value(events.at("/0/id").asText()))
                .andExpect(jsonPath("$.calendar[2].title").value("Walk"))
                .andExpect(jsonPath("$.draft.contents.blocks[1].start").value("15:30"))
                .andExpect(jsonPath("$.draft.contents.blocks[1].reason").value("Keep notes"));
    }

    @Test
    void partialConfirmationRejectsNewConflictsWithoutDeletingThem() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1);
        String id = UUID.randomUUID().toString();
        propose(mine, day, id, """
                [{"action":"add","title":"Walk","start":"17:00","end":"17:30"}]
                """);
        mvc.perform(post(EVENTS).header("Authorization", mine).contentType(APPLICATION_JSON).content("""
                {"title":"New meeting","startsAt":"%sT17:15","endsAt":"%sT18:00","allDay":false}
                """.formatted(day, day))).andExpect(status().isNoContent());
        var body = json.writeValueAsString(java.util.Map.of("id", UUID.randomUUID(), "text", "确认",
                "today", day.minusDays(1), "planDay", day, "zone", "UTC", "applyPlan", true, "proposalId", id));
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content(body)).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")));
        mvc.perform(get("/api/workspace/day-plans/" + day + "?zone=UTC").header("Authorization", mine))
                .andExpect(jsonPath("$.calendar.length()").value(1))
                .andExpect(jsonPath("$.calendar[0].title").value("New meeting"));
    }

    private void propose(String mine, java.time.LocalDate day, String id, String contents) throws Exception {
        doAnswer(call -> {
            java.util.function.Consumer<String> emit = call.getArgument(2);
            var sink = (LlmClient.ContextStream) emit;
            mvc.perform(post("/internal/workspace/read")
                    .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owners.get(mine))
                    .contentType(APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of(
                            "action","eventList","from",day.toString()))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.planningDay").value(day.toString()))
                    .andExpect(jsonPath("$.dayView.calendar").isArray());
            emit.accept("安排如下<sche");
            emit.accept("dule>" + json.writeValueAsString(java.util.Map.of("day", day.toString(),
                    contents.strip().startsWith("[") ? "changes" : "contents", json.readTree(contents))) + "</schedule>");
            return null;
        }).when(model).streamComplete(anyString(), anyString(), any());
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization", mine)
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of(
                        "id", id, "text", "明天怎么排？", "today", day.minusDays(1), "zone", "UTC")))).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("<sche"))));
    }

    @Test
    void directCalendarImportChecksIntentAndDeduplicatesAcrossDates() throws Exception {
        String mine = auth();
        var day = java.time.LocalDate.now().plusDays(30);
        var next = day.plusDays(1);
        doAnswer(call -> {
            java.util.function.Consumer<String> emit = call.getArgument(2);
            emit.accept("""
                    <schedule>{"createEvents":[
                    {"title":"Math","description":"Room 103","startsAt":"%1$sT08:00","endsAt":"%1$sT09:30"},
                    {"title":"History","startsAt":"%2$sT10:00","endsAt":"%2$sT12:00"}]}</schedule>
                    """.formatted(day, next));
            return null;
        }).when(model).streamComplete(anyString(), anyString(), any());
        String path = EVENTS + "?from=" + day + "&to=" + next.plusDays(1);
        sendChief(mine, "能写入日程吗？");
        mvc.perform(get(path).header("Authorization", mine)).andExpect(jsonPath("$").isEmpty());
        String old = confirmation(sendChief(mine, "给我写入日程"));
        sendChief(mine, "不要写入");
        assertThat(sendChief(mine, old)).contains("失效");
        String preview = sendChief(mine, "给我写入日程");
        mvc.perform(get(path).header("Authorization", mine)).andExpect(jsonPath("$").isEmpty());
        String confirm = confirmation(preview);
        assertThat(sendChief(auth(), confirm)).contains("失效");
        sendChief(mine, confirm);
        assertThat(sendChief(mine, confirm)).contains("失效");
        sendChief(mine, confirmation(sendChief(mine, "再导入一次")));
        mvc.perform(get(path).header("Authorization", mine)).andExpect(jsonPath("$.length()").value(2));
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).complete(anyString(), anyString());
        command(mine,"{\"action\":\"undo\"}");
        mvc.perform(get(EVENTS + "?from=" + day + "&to=" + next.plusDays(1)).header("Authorization", mine))
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void writeObservationIsBoundToTurnAndCanBeCheckedBeforeReply() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner);
        doAnswer(call -> {
            LlmClient.ContextStream sink = call.getArgument(2);
            String writeKey = sink.writeCapability();
            for (int i = 0; i < 3; i++) {
                var result = mvc.perform(post("/internal/workspace/submit")
                        .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owner)
                        .header("X-Workspace-Write", i == 0 ? UUID.randomUUID().toString() : writeKey)
                        .contentType("text/plain;charset=UTF-8").content("""
                            <schedule>{"intent":{"mode":"execute","evidence":"请帮我新增任务Essay，然后重新查询任务列表核对该任务是否存在。"},"tool":{"action":"taskAdd","title":"Essay"}}</schedule>
                            """)).andExpect(status().is(i == 1 ? 200 : 403));
                if (i == 1) result.andExpect(jsonPath("$.status").value("APPLIED"));
            }
            mvc.perform(post("/internal/workspace/read").header("X-Workspace-Read", sink.readCapability())
                    .header("X-Owner-Id", owner).contentType(APPLICATION_JSON).content("""
                        {"action":"taskList"}
                        """)).andExpect(jsonPath("$.result").value(org.hamcrest.Matchers.containsString("Essay")));
            sink.accept("核对完成");
            return null;
        }).when(model).streamComplete(anyString(),anyString(),any());
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                .contentType(APPLICATION_JSON).content(chiefMessage(UUID.randomUUID().toString(),"请帮我新增任务Essay，然后重新查询任务列表核对该任务是否存在。"))).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/workspace/chief-chat").header("Authorization",mine))
                .andExpect(jsonPath("$[0].answer").value(org.hamcrest.Matchers.containsString("核对完成")))
                .andExpect(jsonPath("$[0].undoable").value(true));
    }

    @Test
    void sequentialWritesShareUndoAndCompensateOnFailure() throws Exception {
        for (boolean fail : java.util.List.of(false, true)) {
            UUID owner = UUID.randomUUID();
            String mine = auth(owner);
            String text = "新增任务Essay，然后把Essay标为已完成";
            var completed = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                LlmClient.ContextStream sink = call.getArgument(2);
                var ids = new java.util.HashMap<Integer,UUID>();
                String lease = sink.graphHeader().split("/")[0];
                for (int step : java.util.List.of(1, 1, 2)) {
                    String tool = step == 1 ? "{\"action\":\"taskAdd\",\"title\":\"Essay\"}"
                            : fail ? "{\"action\":\"invalid\"}"
                            : "{\"action\":\"taskEdit\",\"title\":\"Essay\",\"status\":\"done\"}";
                    String command = "<schedule>{\"intent\":{\"mode\":\"execute\",\"evidence\":\"" + text
                            + "\"},\"tool\":" + tool + "}</schedule>";
                    if (!ids.containsKey(step)) {
                        UUID id = UUID.randomUUID();
                        ids.put(step,id);
                        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                                .digest(command.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        mvc.perform(post("/internal/workspace/tool-call").header("X-Graph-Lease",lease)
                                .contentType(APPLICATION_JSON).content(json.writeValueAsBytes(java.util.Map.of(
                                        "id",id,"operation","submit","fingerprint",digest,"phase","begin"))))
                                .andExpect(jsonPath("$.state").value("RUNNING"));
                    }
                    mvc.perform(post("/internal/workspace/submit").header("X-Tool-Call",ids.get(step))
                            .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owner)
                            .header("X-Workspace-Write", sink.writeCapability()).header("X-Workspace-Step", step)
                            .contentType("text/plain;charset=UTF-8").content(command))
                            .andExpect(jsonPath("$.status").value(fail && step == 2 ? "ROLLED_BACK" : "APPLIED"));
                    for (String phase : java.util.List.of("unknown","reconcile")) {
                        mvc.perform(post("/internal/workspace/tool-call").header("X-Graph-Lease",lease)
                                .contentType(APPLICATION_JSON).content(json.writeValueAsBytes(java.util.Map.of(
                                        "id",ids.get(step),"phase",phase))))
                                .andExpect(jsonPath("$.result.status").value(fail && step == 2 ? "ROLLED_BACK" : "APPLIED"));
                    }
                }
                completed.set(true);
                sink.accept("检查结束");
                return null;
            }).when(model).streamComplete(anyString(),anyString(),any());
            var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                    .contentType(APPLICATION_JSON).content(chiefMessage(UUID.randomUUID().toString(),text))).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
            assertThat(completed.get()).isTrue();
            if (!fail) {
                mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1))
                        .andExpect(jsonPath("$[0].status").value("done"));
                var undo = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                        .contentType(APPLICATION_JSON).content(chiefMessage(UUID.randomUUID().toString(),"撤销"))).andReturn();
                mvc.perform(asyncDispatch(undo)).andExpect(content().string(org.hamcrest.Matchers.containsString("UNDONE")));
            }
            mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$").isEmpty());
        }
    }

    @Test
    void resumeAfterModelProcessLossContinuesFromCommittedStep() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner);
        String text = "新增任务Essay，然后把Essay标为已完成";
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var done = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            LlmClient.ContextStream sink = call.getArgument(2);
            int step = calls.incrementAndGet();
            if (step == 2) {
                var state = json.readTree((String)call.getArgument(1));
                assertThat(state.path("completedOperations").size()).isEqualTo(1);
                assertThat(state.path("previousReceipt").asText()).contains("Essay");
            }
            String tool = step == 1 ? "{\"action\":\"taskAdd\",\"title\":\"Essay\"}"
                    : "{\"action\":\"taskEdit\",\"title\":\"Essay\",\"status\":\"done\"}";
            String command = "<schedule>{\"intent\":{\"mode\":\"execute\",\"evidence\":\"" + text
                    + "\"},\"tool\":" + tool + "}</schedule>";
            mvc.perform(post("/internal/workspace/submit")
                    .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owner)
                    .header("X-Workspace-Write", sink.writeCapability()).header("X-Workspace-Step", step)
                    .contentType("text/plain;charset=UTF-8").content(command))
                    .andExpect(jsonPath("$.status").value("APPLIED"));
            if (step == 1) throw new com.notesagent.agent.llm.LlmUnavailableException("stream lost");
            sink.accept("续跑核对完成");
            done.countDown();
            return null;
        }).when(model).streamComplete(anyString(),anyString(),any());
        var id = UUID.randomUUID();
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                .contentType(APPLICATION_JSON).content(chiefMessage(id.toString(),text))).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("CHIEF_CHAT_BUSY")));
        assertThat(chiefChat.recover(owner,id).running()).isTrue();
        db.inTenant(owner,sql -> sql.update("update app.agent_runs set expires=now()-interval '1 second' where kind='chief' and owner_id=?",owner));
        runs.recoverExpired();
        assertThat(done.await(8, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        for (int i=0; i<80 && chiefChat.recover(owner,id).running(); i++) Thread.sleep(50);
        assertThat(chiefChat.recover(owner,id).turn().answer()).contains("续跑核对完成");
        assertThat(calls.get()).isEqualTo(2);
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("done"));
    }

    @Test
    void committedReceiptSurvivesModelDisconnect() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner);
        doAnswer(call -> {
            LlmClient.ContextStream sink = call.getArgument(2);
            mvc.perform(post("/internal/workspace/submit")
                    .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owner)
                    .header("X-Workspace-Write", sink.writeCapability())
                    .contentType("text/plain;charset=UTF-8").content("""
                        <schedule>{"intent":{"mode":"execute","evidence":"请帮我新增任务Essay"},"tool":{"action":"taskAdd","title":"Essay"}}</schedule>
                        """)).andExpect(jsonPath("$.status").value("APPLIED"));
            throw new IllegalStateException("lost stream");
        }).when(model).streamComplete(anyString(),anyString(),any());
        String body = chiefMessage(UUID.randomUUID().toString(),"请帮我新增任务Essay");
        for (int i = 0; i < 2; i++) {
            var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                    .contentType(APPLICATION_JSON).content(body)).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("APPLIED")));
        }
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void workspaceReadsExpireWithTheTurnAndCannotWrite() throws Exception {
        UUID owner = UUID.randomUUID();
        String mine = auth(owner);
        var key = new java.util.concurrent.atomic.AtomicReference<String>();
        String path = "/internal/workspace/read";
        doAnswer(call -> {
            LlmClient.ContextStream sink = call.getArgument(2);
            key.set(sink.readCapability());
            mvc.perform(post(path).header("X-Workspace-Read", key.get()).header("X-Owner-Id", UUID.randomUUID())
                    .contentType(APPLICATION_JSON).content("{\"action\":\"taskList\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(post(path).header("X-Workspace-Read", key.get()).header("X-Owner-Id", owner)
                    .contentType(APPLICATION_JSON).content("{\"action\":\"undo\"}"))
                    .andExpect(status().isForbidden());
            for (int i = 0; i <= 40; i++) {
                mvc.perform(post(path).header("X-Workspace-Read", key.get()).header("X-Owner-Id", owner)
                        .contentType(APPLICATION_JSON).content("{\"action\":\"taskList\"}"))
                        .andExpect(status().is(i < 40 ? 200 : 403));
            }
            sink.accept("查询结束");
            return null;
        }).when(model).streamComplete(anyString(),anyString(),any());
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                .contentType(APPLICATION_JSON).content(chiefMessage(UUID.randomUUID().toString(),"查看任务"))).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        mvc.perform(post(path).header("X-Workspace-Read", key.get()).header("X-Owner-Id", owner)
                .contentType(APPLICATION_JSON).content("{\"action\":\"taskList\"}")).andExpect(status().isForbidden());
    }

    @Test
    void mixedWorkspaceBatchIsAtomicAndUndoable() throws Exception {
        String mine = auth();
        mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Exam","startsAt":"2030-01-01T10:00","endsAt":"2030-01-01T11:00","allDay":false}
                """)).andExpect(status().isNoContent());
        String batch = """
            [{"action":"taskAdd","title":"Essay"},{"action":"eventEdit","title":"Exam",
              "from":"2030-01-01","startsAt":"2030-01-01T13:00","endsAt":"2030-01-01T14:00"}]
            """;
        assertThat(command(mine, batch.replace("Exam", "Missing"))).contains("整组未执行");
        assertThat(command(mine, batch.replace("14:00", "12:00"))).contains("未通过操作校验");
        assertThat(command(mine, batch, "先不要改")).contains("未执行");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).doesNotContain("Essay");
        assertThat(command(mine, batch)).contains("整组撤销", "\"undoable\":true", "13:00");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).contains("Essay");
        assertThat(command(mine, "{\"action\":\"undo\"}")).contains("已撤销");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).doesNotContain("Essay");
        assertThat(command(mine, "{\"action\":\"eventList\"}")).contains("10:00").doesNotContain("13:00");
    }

    @Test
    void batchCanAddTaskAndCalendarSlot() throws Exception {
        String mine = auth();
        String batch = """
            [{"action":"taskAdd","title":"Report"},{"action":"eventAdd","title":"Writing",
              "startsAt":"2035-01-01T13:00","endsAt":"2035-01-01T14:00"}]
            """;
        assertThat(command(mine, batch.replace("14:00","12:00"))).contains("未通过操作校验");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).doesNotContain("Report");
        assertThat(command(mine, batch)).contains("整组撤销", "Report", "Writing");
        assertThat(command(mine, "{\"action\":\"undo\"}")).contains("已撤销");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).doesNotContain("Report");
        assertThat(command(mine, "{\"action\":\"eventList\"}")).doesNotContain("Writing");
    }

    @Test
    void rejectsBatchWithDuplicateTargetOrEmbeddedUndo() throws Exception {
        String mine = auth();
        command(mine, "{\"action\":\"taskAdd\",\"title\":\"Read\"}");
        String same = """
            [{"action":"taskEdit","title":"Read","status":"done"},{"action":"taskDelete","title":"Read"}]
            """;
        assertThat(command(mine, same)).contains("合并");
        assertThat(command(mine, same.replace("taskDelete", "undo"))).contains("未通过操作校验");
        assertThat(command(mine, "{\"action\":\"taskList\"}")).contains("Read","待办");
    }

    private String command(String mine, String action) throws Exception {
        var data = json.readTree(action);
        String title = data.path("title").asText();
        String text = switch (data.path("action").asText()) {
            case "undo" -> "撤销";
            case "taskDelete" -> "删除任务" + title;
            case "taskAdd" -> "新增任务" + title;
            case "taskEdit" -> "完成任务" + title;
            default -> "按这份明细执行";
        };
        String reply = command(mine, action, text);
        return reply.contains("确认执行 ") ? sendChief(mine, confirmation(reply)) : reply;
    }

    private String confirmation(String response) {
        var match = java.util.regex.Pattern.compile("确认执行 [0-9a-f]{8}").matcher(response);
        assertThat(match.find()).isTrue();
        return match.group();
    }

    @Test
    void directTaskWriteChecksActualInstructionWithoutSecondModelCall() throws Exception {
        String mine = auth();
        String action = "{\"action\":\"taskAdd\",\"title\":\"Essay\"}";
        for (var text : java.util.List.of("不要新增任务Essay","新增任务Essay吗？","新增任务Other","执行操作")) {
            command(mine, action, text);
            mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$").isEmpty());
        }
        assertThat(command(mine,action,"请帮我新增任务Essay")).contains("\"undoable\":true");
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1));
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).complete(anyString(), anyString());
    }

    private String command(String mine, String action, String text) throws Exception {
        doAnswer(call -> {
            java.util.function.Consumer<String> emit = call.getArgument(2);
            if (java.util.Set.of("eventList", "taskList").contains(json.readTree(action).path("action").asText())) {
                var sink = (LlmClient.ContextStream) emit;
                var result = mvc.perform(post("/internal/workspace/read")
                        .header("X-Workspace-Read", sink.readCapability()).header("X-Owner-Id", owners.get(mine))
                        .contentType(APPLICATION_JSON).content(action)).andExpect(status().isOk()).andReturn();
                sink.accept(json.readTree(result.getResponse().getContentAsByteArray()).get("result").asText());
                return null;
            }
            String field = action.stripLeading().startsWith("[") ? "tools" : "tool";
            String intent = json.writeValueAsString(java.util.Map.of("mode","execute","evidence",text));
            emit.accept("<schedule>{\"intent\":" + intent + ",\"" + field + "\":" + action + "}</schedule>");
            return null;
        }).when(model).streamComplete(anyString(),anyString(),any());
        return sendChief(mine, text);
    }

    @Test
    void naturalEventRequestChecksConflictsBeforeWriting() throws Exception {
        String mine = auth();
        String event = """
                {"action":"eventAdd","title":"体检","startsAt":"2030-05-02T09:00","endsAt":"2030-05-02T11:00"}
                """;
        String request = "2030-05-02 上午九点我要去体检，帮我在日历上留两小时";
        assertThat(command(mine, event, request)).contains("日历新增 1 项");
        String preview = command(mine, event.replace("体检","例会"), request.replace("体检","例会"));
        assertThat(preview).contains("重叠","确认执行");
        String path = EVENTS + "?from=2030-05-02&to=2030-05-03";
        mvc.perform(get(path).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(1));
        sendChief(mine, confirmation(preview));
        mvc.perform(get(path).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(2));
    }

    private String sendChief(String mine, String text) throws Exception {
        var request = mvc.perform(post("/api/workspace/chief-chat").header("Authorization",mine)
                .contentType(APPLICATION_JSON).content(chiefMessage(UUID.randomUUID().toString(),text))).andReturn();
        return mvc.perform(asyncDispatch(request)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void tasksAndCalendarCommandsWithOwnerScopedUndo() throws Exception {
        String mine = auth();
        String other = auth();
        assertThat(command(mine,"{\"action\":\"taskAdd\",\"title\":\"Essay\",\"estimatedMinutes\":30}")).contains("\"undoable\":true");
        assertThat(command(other,"{\"action\":\"taskList\"}")).doesNotContain("Essay");
        assertThat(command(mine,"{\"action\":\"taskEdit\",\"title\":\"Essay\",\"status\":\"done\"}")).contains("已完成");
        command(mine,"{\"action\":\"taskDelete\",\"title\":\"Essay\"}");
        assertThat(command(mine,"{\"action\":\"taskList\"}")).doesNotContain("Essay");
        command(mine,"{\"action\":\"undo\"}");
        assertThat(command(mine,"{\"action\":\"taskList\"}")).contains("Essay","30 分钟","已完成");
        command(mine,"{\"action\":\"undo\"}");
        assertThat(command(mine,"{\"action\":\"taskList\"}")).contains("待办");
        mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Exam","startsAt":"2030-01-01T10:00","endsAt":"2030-01-01T11:00","allDay":false}
                """)).andExpect(status().isNoContent());
        assertThat(command(mine,"""
                {"action":"eventEdit","title":"Exam","from":"2030-01-01","startsAt":"2030-02-02T12:00"}
                """)).contains("13:00");
        command(mine,"""
                {"action":"eventDelete","title":"Exam","from":"2030-02-02"}
                """);
        assertThat(command(mine,"{\"action\":\"eventList\"}")).doesNotContain("Exam");
        command(mine,"{\"action\":\"undo\"}");
        command(mine,"{\"action\":\"undo\"}");
        assertThat(command(mine,"{\"action\":\"eventList\",\"from\":\"2030-01-01\"}")).contains("Exam","10:00");
    }

    @Test
    void undoRestoresLinksAndRefusesToOverwriteManualChanges() throws Exception {
        String mine = auth();
        String weekly = "/api/workspace/weekly-goals?day=" + java.time.LocalDate.now();
        String chat = "/api/workspace/chief-chat";
        command(mine,"{\"action\":\"taskAdd\",\"title\":\"Read\"}");
        var board = mvc.perform(get(TASKS).header("Authorization",mine)).andReturn();
        String task = json.readTree(board.getResponse().getContentAsString()).at("/0/id").asText();
        mvc.perform(post(weekly).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Books","taskIds":["%s"]}
                """.formatted(task))).andExpect(status().isOk());
        mvc.perform(post(EVENTS).header("Authorization",mine).contentType(APPLICATION_JSON).content("""
                {"title":"Read","taskId":"%s","startsAt":"2030-01-01T10:00","endsAt":"2030-01-01T11:00"}
                """.formatted(task))).andExpect(status().isNoContent());
        command(mine,"{\"action\":\"taskDelete\",\"title\":\"Read\"}");
        command(mine,"{\"action\":\"undo\"}");
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$[0].scheduled").value(true));
        mvc.perform(get(weekly).header("Authorization",mine)).andExpect(content().string(org.hamcrest.Matchers.containsString(task)));
        command(mine,"{\"action\":\"taskEdit\",\"title\":\"Read\",\"status\":\"done\"}");
        var history = mvc.perform(get(chat).header("Authorization",mine)).andReturn();
        var turns = json.readTree(history.getResponse().getContentAsString());
        String edit = turns.get(turns.size()-1).path("id").asText();
        mvc.perform(put(TASKS+"/"+task).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content("{\"title\":\"Manual\"}")).andExpect(status().isNoContent());
        var undo = mvc.perform(post(chat).header("Authorization",mine).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("id",UUID.randomUUID(),"text","撤销这次操作",
                        "today",java.time.LocalDate.now(),"undoId",edit)))).andReturn();
        mvc.perform(asyncDispatch(undo)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")));
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$[0].title").value("Manual"));
        command(mine,"{\"action\":\"taskAdd\",\"title\":\"Manual\"}");
        assertThat(command(mine,"{\"action\":\"taskDelete\",\"title\":\"Manual\"}")).contains("同名");
        mvc.perform(get(TASKS).header("Authorization",mine)).andExpect(jsonPath("$.length()").value(2));
    }

    private String chiefMessage(String id, String text) throws Exception {
        return json.writeValueAsString(java.util.Map.of("id", id, "text", text, "today", "2026-12-09"));
    }

    private final java.util.Map<String, UUID> owners = new java.util.HashMap<>();

    private String auth() throws Exception {
        return auth(UUID.randomUUID());
    }

    private String auth(UUID owner) throws Exception {
        String username = "schedule-" + UUID.randomUUID().toString().substring(0, 8);
        String password = "schedule-test-123";
        users.insert(owner, username, hasher.hash(password));
        var response = mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andReturn();
        String token = "Bearer " + json.readTree(response.getResponse().getContentAsString()).get("token").asText();
        owners.put(token, owner);
        return token;
    }
}
