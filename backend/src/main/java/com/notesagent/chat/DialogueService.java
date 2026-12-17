package com.notesagent.chat;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.study.LearningPreferences;
import com.notesagent.study.LearningPreferenceEvidence;
import com.notesagent.study.StudyDataAccess;
import com.notesagent.study.SessionRepository;
import com.notesagent.study.FormalNodeMemory;
import com.notesagent.ask.AskService;
import com.notesagent.ask.AnswerPort;
import com.notesagent.api.StudyDataController;
import com.notesagent.library.LibraryAccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantContext;
import com.notesagent.agent.llm.NodeReplyStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Java gateway for the Python conversational planner and node agent. */
@Service
public class DialogueService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DialogueService.class);
    public record NodeModel(
            @jakarta.validation.constraints.NotNull
            @jakarta.validation.constraints.Pattern(regexp = "deepseek-flash|deepseek-v4-pro") String model,
            @jakarta.validation.constraints.NotNull Boolean thinking,
            @jakarta.validation.constraints.DecimalMin("0") @jakarta.validation.constraints.DecimalMax("2")
            java.math.BigDecimal temperature,
            @jakarta.validation.constraints.Pattern(regexp = "low|high|max") String reasoningEffort) {}

    private final LearningPreferences.Store preferences;
    private final LearningPreferenceEvidence learningEvidence;
    private final ConversationRepository conversations;
    private final ObjectMapper mapper;
    private final RestClient client;
    private final boolean enabled;
    private final StudyDataAccess studyData;
    private final SessionRepository sessions;
    private final AskService studyAnswers;
    private final UserMemory userMemory;
    private final LibraryAccess library;

    private final AccountModelKeys accountKeys;
    private final DialogueProfileJobs profileJobs;

    public DialogueService(LearningPreferences.Store preferences, LearningPreferenceEvidence learningEvidence,
                           ConversationRepository conversations, ObjectMapper mapper, StudyDataAccess studyData,
                           SessionRepository sessions, AskService studyAnswers, UserMemory userMemory, LibraryAccess library,
                           AccountModelKeys accountKeys, DialogueProfileJobs profileJobs,
                           @Value("${agent.enabled:false}") boolean enabled,
                           @Value("${agent.base-url}") String baseUrl,
                           @Value("${agent.timeout-seconds:60}") int timeout,
                           @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.accountKeys = accountKeys;
        this.profileJobs = profileJobs;
        this.preferences = preferences;
        this.learningEvidence = learningEvidence;
        this.conversations = conversations;
        this.mapper = mapper;
        this.studyData = studyData;
        this.sessions = sessions;
        this.studyAnswers = studyAnswers;
        this.userMemory = userMemory;
        this.library = library;
        this.enabled = enabled && !token.isBlank();
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(timeout * 6L + 10));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    public Map<String, Object> respond(UUID conversation, UUID session, String text) {
        return respond(conversation, session, text, null);
    }

    public Map<String, Object> respond(UUID conversation, UUID session, String text, String timeZone) {
        return respond(conversation, session, text, timeZone, null);
    }

    public Map<String, Object> respond(UUID conversation, UUID session, String text, String timeZone, NodeModel nodeModel) {
        return respond(TenantContext.require(), conversation, session, text, timeZone, null, null,
                mapper.valueToTree(nodeModel), null);
    }

    public SseEmitter stream(UUID conversation, UUID session, String text, String timeZone, NodeModel nodeModel) {
        UUID owner = TenantContext.require();
        var emitter = new SseEmitter(0L);
        Thread.startVirtualThread(() -> {
            try {
                send(emitter, "ready", Map.of());
                var reply = respond(owner, conversation, session, text, timeZone,
                        stage -> send(emitter, "stage", stage), null, mapper.valueToTree(nodeModel),
                        new NodeReplyStream.LivePreview(textDelta -> send(emitter, textDelta == null ? "preview-reset" : "delta",
                                textDelta == null ? Map.of() : textDelta), fragment -> send(emitter, "reasoning", fragment)));
                send(emitter, "done", reply);
            } catch (ApiException error) {
                send(emitter, "error", Map.of("code", error.code(), "message", error.getMessage(), "status", error.status()));
            } catch (RuntimeException error) {
                send(emitter, "error", Map.of("code", "DIALOGUE_UNAVAILABLE", "message", unavailable().getMessage()));
            } finally {
                emitter.complete();
            }
        });
        return emitter;
    }

    private void send(SseEmitter emitter, String name, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(name).data(mapper.writeValueAsString(payload)));
        } catch (IOException | IllegalStateException ignored) {
            // The reply can still finish and be saved if the browser disconnects.
        }
    }

    Map<String, Object> respondToMessage(UUID owner, UUID conversation, UUID session, UUID message,
                                         String text, String timeZone, Consumer<String> progress, JsonNode nodeModel,
                                         Consumer<String> preview) {
        return respond(owner, conversation, session, text, timeZone, progress, message, nodeModel, preview);
    }

    void enqueueProfileAnalysis(UUID owner, UUID message, java.time.LocalDate observedOn) {
        if (message == null) return;
        try {
            profileJobs.enqueue(owner, message, observedOn);
        } catch (RuntimeException error) {
            log.warn("画像分析任务登记失败，错误类型 {}", error.getClass().getSimpleName());
        }
    }

    private Map<String, Object> respond(UUID owner, UUID conversation, UUID requestedSession,
                                        String text, String timeZone, Consumer<String> progress, UUID messageId,
                                        JsonNode nodeModel, Consumer<String> preview) {
        long startedAt = System.nanoTime();
        if (!enabled) throw unavailable();
        List<ConversationRepository.Message> messages = List.of();
        if (conversation != null) {
            conversations.title(owner, conversation)
                    .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));
            messages = conversations.messagesForDialogue(owner, conversation);
            if (messageId != null) {
                int end = 0;
                while (end < messages.size() && !messages.get(end).id().equals(messageId)) end++;
                if (end == messages.size()) {
                    throw new ApiException(409, "MESSAGE_OUTSIDE_CONTEXT", "原消息已超出可用上下文");
                }
                messages = messages.subList(0, end + 1);
            }
        }
        UUID sessionId = conversation == null ? requestedSession : conversations.studyState(owner, conversation)
                .map(ConversationRepository.StudyState::sessionId).orElse(null);
        if (requestedSession != null && !requestedSession.equals(sessionId)) {
            throw staleStudy();
        }
        var studySession = sessionId == null ? null : sessions.find(owner, sessionId).orElse(null);
        UUID currentTerm = studySession == null || !"active".equals(studySession.status())
                ? null : studySession.currentTermId();
        var lessonIds = lessonTerms(messages);
        UUID contextTerm = currentTerm != null ? currentTerm : lessonIds.stream().findFirst().orElse(null);
        var studyNode = contextTerm == null ? null
                : studyAnswers.prepareNode(owner, conversation, contextTerm, currentTerm == null ? "discussion" : null);
        var body = new LinkedHashMap<String, Object>();
        UUID requestId = UUID.randomUUID();
        body.put("requestId", requestId);
        body.put("conversationId", conversation);
        body.put("text", text);
        if (nodeModel != null && nodeModel.isObject()) body.put("nodeModel", nodeModel);
        java.time.ZoneId zone;
        try {
            zone = timeZone == null ? java.time.ZoneOffset.UTC : java.time.ZoneId.of(timeZone);
        } catch (java.time.DateTimeException e) {
            throw new ApiException(400, "INVALID_TIME_ZONE", "无法识别当前时区");
        }
        body.put("timeZone", zone.getId());
        var today = java.time.LocalDate.now(zone);
        body.put("localDate", today.toString());
        var relevantMemory = userMemory.relevant(owner, today, text + " " + messages.stream().filter(m -> "agent".equals(m.role())).reduce((a,b) -> b).map(m -> m.content().substring(0, Math.min(240, m.content().length()))).orElse(""));
        userMemory.addNodeContext(body, relevantMemory);
        body.put("personalNotesAvailable", userMemory.hasPersonalNotebooks(owner)
                || !userMemory.confirmedRecent(owner, today).isEmpty());
        if (studyNode != null) {
            var facts = mapper.valueToTree(studyNode.facts());
            var node = (com.fasterxml.jackson.databind.node.ObjectNode) facts;
            var diagram = com.notesagent.study.TeachingDiagram.fromExplanation(studyNode.facts().explanation());
            if (diagram != null) node.set("mechanismSteps", mapper.valueToTree(diagram.mechanismSteps()));
            node.put("previousLessonAvailable", lessonIds.stream().anyMatch(id -> !id.equals(contextTerm)));
            node.put("canDraftCurrent", studyNode.facts().explanation() != null
                    && !"queued".equals(studyNode.facts().phase()) && !"unknown".equals(studyNode.facts().phase()));
            body.put("studyNode", node);
        }
        preferences.addTo(owner, body);
        List<ConversationRepository.Message> currentTopic = messages;
        UUID topic = conversation;
        UUID nodeScope = null;
        UUID checkpoint = null;
        UUID sourceMessageId = null;
        boolean foundNodeBoundary = false;
        for (var message : messages.reversed()) {
            if (message.meta() == null || !("agent".equals(message.role()) || "plan".equals(message.role()))) continue;
            try {
                JsonNode meta = mapper.readTree(message.meta());
                if ("plan".equals(message.role()) && "done".equals(meta.path("state").asText())) {
                    if (checkpoint == null) checkpoint = message.id();
                    if (!foundNodeBoundary) {
                        currentTopic = messages.subList(messages.indexOf(message) + 1, messages.size());
                        topic = message.id();
                    }
                    break;
                }
                JsonNode previous = meta.path("discussion");
                if (!body.containsKey("previous") && "agent".equals(message.role()) && previous.isObject()) {
                    checkpoint = message.id();
                    body.put("previous", previous);
                    if (meta.path("nodeScope").isTextual()) {
                        nodeScope = UUID.fromString(meta.path("nodeScope").asText());
                    }
                    if (meta.path("nodeContext").isObject()) body.put("nodeContext", meta.path("nodeContext"));
                }
                if (!foundNodeBoundary && "agent".equals(message.role()) && meta.path("resetNode").asBoolean()) {
                    int start = messages.indexOf(message);
                    if (start > 0 && "you".equals(messages.get(start - 1).role())) start--;
                    currentTopic = messages.subList(start, messages.size());
                    topic = message.id();
                    foundNodeBoundary = true;
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException ignored) {
                // Historical metadata is optional.
            }
        }
        List<Map<String, String>> recent = new ArrayList<>();
        body.put("topicId", topic);
        if (nodeScope == null) nodeScope = topic;
        body.put("nodeScopeId", nodeScope);
        for (var message : currentTopic) {
            if (("you".equals(message.role()) || "agent".equals(message.role())) && !message.content().isBlank()) {
                recent.add(Map.of("role", message.role(), "text", message.content(), "id", message.id().toString()));
            }
        }
        if (!recent.isEmpty() && recent.getLast().get("role").equals("you")
                && recent.getLast().get("text").equals(text)) {
            sourceMessageId = UUID.fromString(recent.getLast().get("id"));
            body.put("sourceMessageId", sourceMessageId);
            recent.removeLast();
        }
        body.put("recent", recent);
        var attachment = attachedFiles(currentTopic);
        if (!attachment.ids().isEmpty()) {
            body.put("libraryAttached", true);
            body.put("libraryAttachmentPreview", attachment.fresh());
        }
        JsonNode response;
        var stages = new ArrayList<String>();
        try (var grant = studyData.allowNotes(owner);
             var prerequisite = currentTerm == null ? null : studyData.allowPrerequisite(owner, currentTerm);
             var documents = library == null ? null : library.allow(owner, attachment.ids())) {
            var request = client.post().uri(progress == null
                            ? "/internal/teaching/dialogue" : "/internal/teaching/dialogue/stream")
                    .header("X-Owner-Id", owner.toString())
                    .headers(headers -> accountKeys.forward(headers, owner))
                    .header(StudyDataController.CAPABILITY, grant.token());
            if (prerequisite != null) request.header("X-Prerequisite-Capability", prerequisite.token());
            if (documents != null) request.header(LibraryAccess.HEADER, documents.token());
            enqueueProfileAnalysis(owner, sourceMessageId, today);
            var prepared = request.body(body);
            response = progress == null
                    ? prepared.retrieve().body(JsonNode.class)
                    : prepared.exchange((ignored, stream) -> {
                        if (!stream.getStatusCode().is2xxSuccessful()) throw unavailable();
                        return NodeReplyStream.read(stream.getBody(), stage -> {
                            stages.add(stage);
                            progress.accept(stage);
                        }, preview);
                    });
        } catch (RestClientException e) {
            throw new ApiException(503, "DIALOGUE_UNAVAILABLE", "对话服务暂时不可用，请稍后重试（请求 " + requestId + "）");
        }
        if (response == null) throw unavailable();
        JsonNode usage = response.path("usage");
        if (!usage.isArray()) usage = mapper.createArrayNode();
        if (currentTerm != null && (!sessions.find(owner, sessionId).filter(studySession::equals).isPresent()
                || !studyAnswers.currentPhase(owner, currentTerm).equals(studyNode.facts().phase()))) {
            throw staleStudy();
        }
        if ("workflow".equals(response.path("action").asText()) && (studyNode != null
                || (conversation != null && sourceMessageId != null
                    && "note_conversation".equals(response.path("studyAction").asText())))) {
            String action = response.path("studyAction").asText();
            if (messageId != null && "note_conversation".equals(action)) {
                return noteIntent(text, response, usage, null);
            }
            if (messageId != null && ("note_current".equals(action) || "note_previous".equals(action))) {
                UUID term = "note_current".equals(action) ? contextTerm : lessonIds.stream()
                        .filter(id -> !id.equals(contextTerm)).findFirst().orElse(null);
                if (term == null || ("note_current".equals(action)
                        && (studyNode.facts().explanation() == null || "queued".equals(studyNode.facts().phase())
                            || "unknown".equals(studyNode.facts().phase())))) {
                    throw new ApiException(409, "NO_EXPLANATION", "没有找到要整理的节点讲解");
                }
                return noteIntent(text, response, usage, term);
            }
            return Map.of("action", "workflow", "studyAction", action, "usage", usage);
        }
        if ("study".equals(response.path("action").asText())) {
            String goal = limit(response.path("goal").asText("").strip(), 200);
            if (!goal.isBlank()) {
                var result = new LinkedHashMap<String, Object>();
                result.put("action", "study");
                result.put("goal", goal);
                result.put("requestId", requestId.toString());
                result.put("usage", usage);
                JsonNode intent = response.path("studyIntent");
                if (conversation != null && intent.isObject()) {
                    if (!conversations.saveStudyHandoff(owner, conversation, checkpoint, requestId, goal, intent.toString())) {
                        throw ApiException.conflict("DIALOGUE_STATE_CHANGED", "对话状态已更新，请重试这条消息。");
                    }
                    result.put("studyHandoffId", requestId.toString());
                    learningEvidence.record(owner, conversation, sourceMessageId, text,
                            LearningPreferenceEvidence.Signal.read(response.path("preferenceSignal")));
                }
                return result;
            }
        }
        if (!"reply".equals(response.path("action").asText())) throw unavailable();
        String answer = response.path("answer").asText("");
        JsonNode discussion = response.path("discussion");
        if (answer.isBlank() || !discussion.isObject()) throw unavailable();
        long replyReadyMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        JsonNode references = response.path("materialReferences");
        JsonNode webReferences = response.path("webReferences");
        JsonNode libraryReferences = response.path("libraryReferences");
        JsonNode toolTrace = response.path("toolTrace");
        String approach = limit(response.path("approach").asText("").strip(), 180);
        var studyMeta = new java.util.concurrent.atomic.AtomicReference<String>();
        if (conversation != null) {
            var meta = mapper.createObjectNode().put("dialogueRequestId", requestId.toString());
            meta.put("replyReadyMs", replyReadyMs);
            UUID nextScope = response.path("resetNode").asBoolean() ? requestId : nodeScope;
            if (nextScope != null) meta.put("nodeScope", nextScope.toString());
            meta.set("discussion", discussion);
            if (!usage.isEmpty()) meta.set("usage", usage);
            if (references.isArray() && !references.isEmpty()) meta.set("references", references);
            if (webReferences.isArray() && !webReferences.isEmpty()) meta.set("webReferences", webReferences);
            if (libraryReferences.isArray() && !libraryReferences.isEmpty()) meta.set("libraryReferences", libraryReferences);
            if (toolTrace.isObject()) meta.set("toolTrace", toolTrace);
            if (!approach.isBlank()) meta.put("approach", approach);
            if (!stages.isEmpty()) {
                meta.set("progressStages", mapper.valueToTree(stages));
            }
            if (response.path("nodeContext").isObject()) meta.set("nodeContext", response.path("nodeContext"));
            if (response.path("resetNode").asBoolean()) meta.put("resetNode", true);
            UUID learnerMessageId = sourceMessageId;
            if (!conversations.appendDialogueMessage(owner, conversation, checkpoint, UUID.randomUUID(), answer, () -> {
                if (currentTerm != null) {
                    String label = finishStudyAnswer(owner, conversation, learnerMessageId, text, response, studyNode, toolTrace);
                    studyMeta.set(label);
                    meta.put("meta", label);
                }
                return meta.toString();
            })) {
                throw ApiException.conflict("DIALOGUE_STATE_CHANGED", "对话状态已更新，请重试这条消息。");
            }
            if (currentTerm == null) learningEvidence.record(owner, conversation, sourceMessageId, text,
                    LearningPreferenceEvidence.Signal.read(response.path("preferenceSignal")));
        } else if (currentTerm != null) {
            studyMeta.set(finishStudyAnswer(owner, null, null, text, response, studyNode, toolTrace));
        }
        var result = new LinkedHashMap<String, Object>(Map.of(
                "action", "reply", "answer", answer, "requestId", requestId.toString(), "usage", usage,
                "replyReadyMs", replyReadyMs));
        if (references.isArray() && !references.isEmpty()) result.put("materialReferences", references);
        if (webReferences.isArray() && !webReferences.isEmpty()) result.put("webReferences", webReferences);
        if (libraryReferences.isArray() && !libraryReferences.isEmpty()) result.put("libraryReferences", libraryReferences);
        if (toolTrace.isObject()) result.put("toolTrace", toolTrace);
        if (!approach.isBlank()) result.put("approach", approach);
        if (studyMeta.get() != null) result.put("meta", studyMeta.get());
        return result;
    }

    private String finishStudyAnswer(UUID owner, UUID conversation, UUID source, String text,
                                     JsonNode response, AskService.StudyNode node, JsonNode toolTrace) {
        var correction = response.path("correction");
        var note = correction.isObject() ? new FormalNodeMemory.Correction(correction.path("evidence").asText(),
                correction.path("understood").asText(), correction.path("blocker").asText()) : null;
        String prerequisite = response.path("expandedPrerequisite").asText(null);
        var tool = toolTrace.isObject()
                ? new AnswerPort.ToolRun(toolTrace, prerequisite, prerequisite != null, List.of()) : null;
        var declarations = new ArrayList<String>();
        response.path("newTerms").forEach(item -> declarations.add(item.asText()));
        var answer = new AnswerPort.Answer(response.path("answer").asText(), declarations, null, note,
                response.path("resumeEvidence").asText(null),
                LearningPreferenceEvidence.Signal.read(response.path("preferenceSignal")), tool);
        // Streaming requests execute on a virtual thread. The response can also be non-streaming.
        boolean restoreTenant = TenantContext.current().isPresent();
        if (!restoreTenant) TenantContext.set(owner);
        try {
            var effects = studyAnswers.finish(owner, conversation, source,
                    text.replaceFirst("^(问|复述)[：:]\\s*", "").strip(), "brief", node, answer, List.of());
            List<String> labels = new ArrayList<>();
            labels.add(prerequisite == null ? "答疑 · 不影响学习进度" : "补充前置 · " + prerequisite);
            if (Boolean.TRUE.equals(effects.get("savedReturnPoint"))) labels.add("已保存补课返回点");
            if (Boolean.TRUE.equals(effects.get("resumedOriginalLesson"))) labels.add("已回到原问题");
            if (effects.containsKey("nodeCorrectionVersion")) labels.add("已记录节点纠正 v" + effects.get("nodeCorrectionVersion"));
            return String.join(" · ", labels);
        } finally {
            if (!restoreTenant) TenantContext.clear();
        }
    }

    private List<UUID> lessonTerms(List<ConversationRepository.Message> messages) {
        List<UUID> terms = new ArrayList<>();
        for (var message : messages.reversed()) {
            if (!"agent".equals(message.role()) || message.meta() == null) continue;
            try {
                var term = mapper.readTree(message.meta()).path("lessonTermId");
                if (term.isTextual()) terms.add(UUID.fromString(term.asText()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException ignored) {
                // Older messages may not have a usable associated lesson.
            }
        }
        return terms;
    }

    private record LibraryAttachment(List<UUID> ids, boolean fresh) {}

    private LibraryAttachment attachedFiles(List<ConversationRepository.Message> messages) {
        boolean latest = true;
        for (var message : messages.reversed()) {
            if (!"you".equals(message.role())) continue;
            if (message.meta() != null) try {
                var ids = new ArrayList<UUID>();
                for (JsonNode file : mapper.readTree(message.meta()).path("libraryAttachments")) {
                    if (ids.size() == 6) break;
                    if (file.path("id").isTextual()) {
                        try {
                            ids.add(UUID.fromString(file.path("id").textValue()));
                        } catch (IllegalArgumentException ignored) {
                            // Attachment metadata can be supplied by an older or custom client.
                        }
                    }
                }
                if (!ids.isEmpty()) return new LibraryAttachment(ids.stream().distinct().toList(), latest);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // Historical metadata is optional.
            }
            latest = false;
        }
        return new LibraryAttachment(List.of(), false);
    }

    public JsonNode trace(UUID requestId) {
        UUID owner = TenantContext.require();
        if (!enabled) throw unavailable();
        try {
            return client.get().uri("/internal/teaching/dialogue/traces/{request}", requestId)
                    .header("X-Owner-Id", owner.toString()).retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                throw new ApiException(404, "DIALOGUE_TRACE_NOT_FOUND", "对话调用记录不存在");
            }
            throw unavailable();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static Map<String, Object> noteIntent(String text, JsonNode response, JsonNode usage, UUID term) {
        String name = response.path("notebookName").asText("").strip();
        var result = new LinkedHashMap<String, Object>();
        result.put("action", "note");
        result.put("usage", usage);
        if (term != null) result.put("termId", term);
        result.put("notebookName", !name.isBlank() && name.length() <= 60 && text.contains(name) ? name : null);
        return result;
    }

    private static String limit(String value, int max) {
        return value.substring(0, value.offsetByCodePoints(0, Math.min(max, value.codePointCount(0, value.length()))));
    }

    private static ApiException unavailable() {
        return new ApiException(503, "DIALOGUE_UNAVAILABLE", "对话服务暂时不可用，请稍后重试");
    }

    private static ApiException staleStudy() {
        return ApiException.conflict("STUDY_STATE_CHANGED", "学习进度已更新，请重试这条消息。");
    }
}
