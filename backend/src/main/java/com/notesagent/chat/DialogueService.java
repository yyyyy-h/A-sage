package com.notesagent.chat;

import static com.notesagent.agent.AgentBudget.LIMITS;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.study.StudyDataAccess;
import com.notesagent.api.StudyDataController;
import com.notesagent.library.LibraryAccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantContext;
import com.notesagent.agent.llm.NodeReplyStream;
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

    private final ConversationRepository conversations;
    private final ObjectMapper mapper;
    private final RestClient client;
    private final boolean enabled;
    private final WorkspaceReads reads;
    private final StudyDataAccess studyData;
    private final UserMemory userMemory;
    private final LibraryAccess library;

    private final AccountModelKeys accountKeys;
    private final DialogueProfileJobs profileJobs;

    public DialogueService(
                           ConversationRepository conversations, ObjectMapper mapper, StudyDataAccess studyData,
                           UserMemory userMemory, LibraryAccess library,
                           AccountModelKeys accountKeys, DialogueProfileJobs profileJobs, WorkspaceReads reads,
                           @Value("${agent.enabled:false}") boolean enabled,
                           @Value("${agent.base-url}") String baseUrl,
                           @Value("${agent.timeout-seconds:60}") int timeout,
                           @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.accountKeys = accountKeys;
        this.profileJobs = profileJobs;
        this.reads = reads;
        this.conversations = conversations;
        this.mapper = mapper;
        this.studyData = studyData;
        this.userMemory = userMemory;
        this.library = library;
        this.enabled = enabled && !token.isBlank();
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(Math.max(timeout * 6L + 10, LIMITS.seconds() + 30L)));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    public Map<String, Object> respond(UUID conversation, String text) {
        return respond(conversation, text, null);
    }

    public Map<String, Object> respond(UUID conversation, String text, String timeZone) {
        return respond(conversation, text, timeZone, null);
    }

    public Map<String, Object> respond(UUID conversation, String text, String timeZone, NodeModel nodeModel) {
        return respond(TenantContext.require(), conversation, text, timeZone, null, null,
                mapper.valueToTree(nodeModel), null, Runnable::run, null);
    }

    public SseEmitter stream(UUID conversation, String text, String timeZone, NodeModel nodeModel) {
        UUID owner = TenantContext.require();
        return TurnHarness.start(owner, mapper, 0L, "DIALOGUE_UNAVAILABLE",
                unavailable().getMessage(), () -> {}, emitter -> {
            emitter.send("ready", Map.of());
            var reply = respond(owner, conversation, text, timeZone,
                    stage -> emitter.send("stage", stage), null, mapper.valueToTree(nodeModel),
                    emitter.preview(), Runnable::run, null);
            emitter.send("done", reply);
        });
    }

    Map<String, Object> respondToMessage(UUID owner, UUID conversation, UUID message,
                                         String text, String timeZone, Consumer<String> progress, JsonNode nodeModel,
                                         Consumer<String> preview) {
        return respondToMessage(owner, conversation, message, text, timeZone, progress, nodeModel, preview, Runnable::run, null);
    }

    Map<String, Object> respondToMessage(UUID owner, UUID conversation, UUID message,
                                         String text, String timeZone, Consumer<String> progress, JsonNode nodeModel,
                                         Consumer<String> preview, Consumer<Runnable> defer, String graphHeader) {
        return respond(owner, conversation, text, timeZone, progress, message, nodeModel, preview, defer, graphHeader);
    }

    void enqueueProfileAnalysis(UUID owner, UUID message, java.time.LocalDate observedOn) {
        if (message == null) return;
        try {
            profileJobs.enqueue(owner, message, observedOn);
        } catch (RuntimeException error) {
            log.warn("画像分析任务登记失败，错误类型 {}", error.getClass().getSimpleName());
        }
    }

    private Map<String, Object> respond(UUID owner, UUID conversation,
                                        String text, String timeZone, Consumer<String> progress, UUID messageId,
                                        JsonNode nodeModel, Consumer<String> preview, Consumer<Runnable> defer, String graphHeader) {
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
        var lastAnswer = messages.stream().filter(m -> "agent".equals(m.role())).reduce((a,b) -> b)
                .map(m -> m.content().substring(0, Math.min(240, m.content().length()))).orElse("");
        var previousInput = messages.reversed().stream()
                .filter(m -> "you".equals(m.role()) && !m.id().equals(messageId) && !text.equals(m.content()))
                .findFirst().map(ConversationRepository.Message::content).orElse(lastAnswer);
        var scope = userMemory.addConversationContext(body, owner, today, text, previousInput);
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
        if (scope.preload()) userMemory.addSituation(body, owner, today, zone, sourceMessageId);
        var attachment = attachedFiles(currentTopic);
        if (!attachment.ids().isEmpty()) {
            body.put("libraryAttached", true);
            body.put("libraryAttachmentPreview", attachment.fresh());
        }
        JsonNode response;
        var stages = new ArrayList<String>();
        try (var context = scope.allowsReads() ? reads.dialogue(owner, zone, sourceMessageId) : null;
             var grant = scope.allowsReads() ? studyData.allowNotes(owner) : null;
             var documents = library == null ? null : library.allow(owner, attachment.ids())) {
            if (context != null) context.seed(body);
            String endpoint = "/internal/dialogue";
            var request = client.post().uri(endpoint + (progress == null ? "" : "/stream"))
                    .header("X-Owner-Id", owner.toString())
                    .headers(headers -> accountKeys.forward(headers, owner));
            if (graphHeader != null) request.header("X-Graph-Run", graphHeader);
            if (grant != null) request.header(StudyDataController.CAPABILITY, grant.token());
            if (context != null) request.header("X-Workspace-Read", context.key.toString());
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
        if ("workflow".equals(response.path("action").asText()) && conversation != null && sourceMessageId != null
                && "note_conversation".equals(response.path("studyAction").asText())) {
            String action = response.path("studyAction").asText();
            if (messageId != null && "note_conversation".equals(action)) {
                return noteIntent(text, response, usage, null);
            }
            return Map.of("action", "workflow", "studyAction", action, "usage", usage);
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
        if (conversation != null) {
            var meta = mapper.createObjectNode().put("dialogueRequestId", requestId.toString());
            meta.put("replyReadyMs", replyReadyMs);
            if (messageId != null) meta.put("traceId", messageId.toString());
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
            UUID expected = checkpoint;
            defer.accept(() -> {
                if (!conversations.appendDialogueMessage(owner, conversation, expected, UUID.randomUUID(), answer, meta::toString)) {
                    throw ApiException.conflict("DIALOGUE_STATE_CHANGED", "对话状态已更新，请重试这条消息。");
                }
            });
        }
        var result = new LinkedHashMap<String, Object>(Map.of(
                "action", "reply", "answer", answer, "requestId", requestId.toString(), "usage", usage,
                "replyReadyMs", replyReadyMs));
        if (references.isArray() && !references.isEmpty()) result.put("materialReferences", references);
        if (webReferences.isArray() && !webReferences.isEmpty()) result.put("webReferences", webReferences);
        if (libraryReferences.isArray() && !libraryReferences.isEmpty()) result.put("libraryReferences", libraryReferences);
        if (toolTrace.isObject()) result.put("toolTrace", toolTrace);
        if (!approach.isBlank()) result.put("approach", approach);
        return result;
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
            return client.get().uri("/internal/dialogue/traces/{request}", requestId)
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

}
