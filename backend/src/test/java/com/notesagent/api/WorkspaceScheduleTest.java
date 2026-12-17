package com.notesagent.api;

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
    private static final String TASKS = "/api/workspace/tasks";
    private static final String EVENTS = "/api/workspace/events";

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
                chiefMessage(first, "Deep work is easier in the morning."),
                chiefMessage(UUID.randomUUID().toString(), "When should I rehearse?"),
                chiefMessage(first, "Deep work is easier in the morning.")
        )) {
            var request = mvc.perform(post(chat).header("Authorization", mine).contentType(APPLICATION_JSON).content(body))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        }

        mvc.perform(get(chat).header("Authorization", mine)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].question").value("Deep work is easier in the morning."))
                .andExpect(jsonPath("$[0].progress[0].text").value("整理对话上下文"))
                .andExpect(jsonPath("$[0].progress[2].detail").value(org.hamcrest.Matchers.containsString("近期对话 0 轮")))
                .andExpect(jsonPath("$[0].progress[3].text").value("组织回复"))
                .andExpect(jsonPath("$[0].progress[3].elapsedMs").isNumber())
                .andExpect(jsonPath("$[0].progress[4].text").value("输出正文"))
                .andExpect(jsonPath("$[1].answer").value("Schedule a buffer."))
                .andExpect(jsonPath("$[2]").doesNotExist());
        mvc.perform(get(chat).header("Authorization", other)).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        org.assertj.core.api.Assertions.assertThat(contexts).hasSize(2);
        org.assertj.core.api.Assertions.assertThat(contexts.get(1)).contains("Deep work is easier in the morning.");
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
            mvc.perform(asyncDispatch(change)).andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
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

    private String chiefMessage(String id, String text) throws Exception {
        return json.writeValueAsString(java.util.Map.of("id", id, "text", text, "today", "2026-12-09"));
    }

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
        return "Bearer " + json.readTree(response.getResponse().getContentAsString()).get("token").asText();
    }
}
