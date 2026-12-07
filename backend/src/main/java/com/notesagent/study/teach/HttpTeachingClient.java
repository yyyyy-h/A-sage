package com.notesagent.study.teach;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.study.LearningPreferences;

import com.fasterxml.jackson.databind.JsonNode;
import com.notesagent.agent.llm.NodeReplyStream;
import com.notesagent.library.LibraryAccess;
import com.notesagent.api.ApiException;
import com.notesagent.api.StudyDataController;
import com.notesagent.chat.ConversationRepository;
import com.notesagent.chat.DialogueService;
import com.notesagent.chat.UserMemory;
import com.notesagent.goal.PlanPort;
import com.notesagent.study.StudyDataAccess;
import com.notesagent.study.TeachingTask;
import com.notesagent.study.FormalNodeMemory;
import com.notesagent.terms.Term;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Python 节点 Agent 生成首讲提案，正式校验和提交由 TeachService 负责。 */
@Component
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true")
public class HttpTeachingClient {
    private final LearningPreferences.Store preferences;
    private final UserMemory userMemory;
    private final StudyDataAccess studyData;
    private final ConversationRepository conversations;
    private final RestClient client;
    private final LibraryAccess library;

    private final AccountModelKeys accountKeys;

    public HttpTeachingClient(LearningPreferences.Store preferences, UserMemory userMemory,
                              StudyDataAccess studyData, ConversationRepository conversations, LibraryAccess library, AccountModelKeys accountKeys,
                              @Value("${agent.base-url:http://127.0.0.1:8001}") String baseUrl,
                              @Value("${agent.timeout-seconds:60}") int timeoutSeconds,
                              @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.accountKeys = accountKeys;
        this.preferences = preferences;
        this.userMemory = userMemory;
        this.studyData = studyData;
        this.conversations = conversations;
        this.library = library;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds * 6L + 10));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    public ExplanationProposer.Proposal propose(Term term, String name, int remaining, String feedback,
                                                TeachingTask task, List<PlanPort.TermRef> anchors, List<String> forbiddenTerms,
                                                FormalNodeMemory.Understanding understanding, UUID conversationId,
                                                DialogueService.NodeModel model, ZoneId zone) {
        return propose(term, name, remaining, feedback, task, anchors, forbiddenTerms, understanding, conversationId,
                model, zone, null, null);
    }

    public ExplanationProposer.Proposal propose(Term term, String name, int remaining, String feedback,
                                                TeachingTask task, List<PlanPort.TermRef> anchors, List<String> forbiddenTerms,
                                                FormalNodeMemory.Understanding understanding, UUID conversationId,
                                                DialogueService.NodeModel model, ZoneId zone, Consumer<String> progress,
                                                Consumer<String> preview) {
        UUID owner = term.ownerId();
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("name", name);
        node.put("phase", term.status());
        node.put("definition", term.definition());
        node.put("task", task);
        node.put("understanding", understanding);
        node.put("newTermsRemaining", Math.max(0, Math.min(2, remaining)));
        Map<String, Object> lesson = new LinkedHashMap<>();
        lesson.put("anchors", anchors);
        lesson.put("forbiddenTerms", forbiddenTerms);
        if (feedback != null) lesson.put("revisionFeedback",
                feedback.substring(0, feedback.offsetByCodePoints(0, Math.min(2000, feedback.codePointCount(0, feedback.length())))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", UUID.randomUUID());
        body.put("text", "开始讲解「" + name + "」");
        body.put("studyNode", node);
        body.put("firstLesson", lesson);
        body.put("nodeModel", model);
        preferences.addTo(owner, body);
        LocalDate today = LocalDate.now(zone);
        body.put("localDate", today.toString());
        body.put("timeZone", zone.getId());
        var relevantMemory = userMemory.relevant(owner, today, name);
        userMemory.addNodeContext(body, relevantMemory);
        body.put("personalNotesAvailable", userMemory.hasPersonalNotebooks(owner)
                || !userMemory.confirmedRecent(owner, today).isEmpty());
        if (conversationId != null) {
            conversations.title(owner, conversationId)
                    .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));
            body.put("conversationId", conversationId);
            body.put("topicId", term.id());
            body.put("recent", conversations.messagesForLesson(owner, conversationId, term.id()).stream()
                    .filter(message -> ("you".equals(message.role()) || "agent".equals(message.role()))
                            && !message.content().isBlank())
                    .map(message -> Map.of("role", message.role(), "text", message.content(), "id", message.id()))
                    .toList());
        }
        JsonNode response;
        try (var notes = studyData.allowNotes(owner);
             var prerequisite = studyData.allowPrerequisite(owner, term.id());
             var documents = library == null ? null : library.allow(owner, List.of())) {
            var request = client.post().uri(progress == null
                            ? "/internal/teaching/dialogue" : "/internal/teaching/dialogue/stream")
                    .header("X-Owner-Id", owner.toString())
                    .headers(headers -> accountKeys.forward(headers, owner))
                    .header(StudyDataController.CAPABILITY, notes.token())
                    .header("X-Prerequisite-Capability", prerequisite.token());
            if (documents != null) request.header(LibraryAccess.HEADER, documents.token());
            var prepared = request.body(body);
            response = progress == null ? prepared.retrieve().body(JsonNode.class) : prepared.exchange((ignored, stream) -> {
                if (!stream.getStatusCode().is2xxSuccessful()) {
                    throw new ApiException(503, "AGENT_TEACH_UNAVAILABLE", "教学服务暂时不可用，请重试");
                }
                return NodeReplyStream.read(stream.getBody(), progress, preview);
            });
        } catch (RestClientException e) {
            throw new ApiException(503, "AGENT_TEACH_UNAVAILABLE", "教学服务暂时不可用，请重试");
        }
        if (response == null || !"reply".equals(response.path("action").asText())) {
            throw new ApiException(503, "AGENT_TEACH_UNAVAILABLE", "教学服务本次未生成有效讲解，请重试");
        }
        String explanation = response.path("answer").asText("");
        JsonNode newTerms = response.path("declaredTerms");
        if (explanation.isBlank() || !newTerms.isArray() || newTerms.size() > 2) {
            throw new ApiException(503, "AGENT_TEACH_UNAVAILABLE", "教学服务返回的讲解格式有误");
        }
        List<ExplanationProposer.DeclaredTerm> declared = new ArrayList<>();
        for (JsonNode item : newTerms) {
            String termName = item.path("name").asText("");
            if (termName.isBlank()) throw new ApiException(503, "AGENT_TEACH_UNAVAILABLE", "教学服务返回的术语格式有误");
            declared.add(new ExplanationProposer.DeclaredTerm(termName, item.path("definition").asText(null)));
        }
        return new ExplanationProposer.Proposal(explanation, declared, response.path("usage"),
                response.path("materialReferences"), response.path("webReferences"), response.path("toolTrace"),
                response.path("libraryReferences"));
    }
}
