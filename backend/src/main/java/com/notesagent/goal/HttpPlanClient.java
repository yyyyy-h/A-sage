package com.notesagent.goal;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.study.LearningPreferences;
import com.notesagent.study.StudyDataAccess;
import com.notesagent.api.StudyDataController;
import com.notesagent.chat.UserMemory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 通过 HTTP 调 Python 的 `/v1/plan`。
 *
 * <p>**内核在这里不做推理**：它只把"已有图谱"作为事实传过去，拿回提案。
 * 所有校验在 {@link GoalService} 里做（节点数、边类型、环、顺序）。
 */
@Component
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true")
public class HttpPlanClient implements PlanPort {
    private final LearningPreferences.Store preferences;
    private final StudyDataAccess studyData;
    private final UserMemory userMemory;

    private static final Logger log = LoggerFactory.getLogger(HttpPlanClient.class);

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();

    private final AccountModelKeys accountKeys;

    public HttpPlanClient(LearningPreferences.Store preferences, StudyDataAccess studyData, UserMemory userMemory, AccountModelKeys accountKeys,
                          @Value("${agent.base-url:http://127.0.0.1:8001}") String baseUrl,
                          @Value("${agent.timeout-seconds:60}") int timeoutSeconds) {
        this.accountKeys = accountKeys;
        this.preferences = preferences;
        this.studyData = studyData;
        this.userMemory = userMemory;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds * 2L + 5));
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public Plan propose(UUID ownerId, String goal, List<TermRef> existingTerms,
                        List<EdgeRef> existingEdges) {
        return propose(ownerId, goal, existingTerms, existingEdges, List.of());
    }

    @Override
    public Plan propose(UUID ownerId, String goal, List<TermRef> existingTerms,
                        List<EdgeRef> existingEdges, List<com.notesagent.retrieval.Material> materials) {
        return propose(ownerId, goal, existingTerms, existingEdges, materials, null);
    }

    @Override
    public Plan propose(UUID ownerId, String goal, List<TermRef> existingTerms, List<EdgeRef> existingEdges,
                        List<com.notesagent.retrieval.Material> materials, JsonNode learningIntent) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", UUID.randomUUID().toString());
        body.put("role", "plan");
        body.put("locale", "zh-CN");
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("term", Map.of("name", goal));
        preferences.addTo(ownerId, facts);
        var relevant = userMemory.relevant(ownerId, null, goal);
        var memory = relevant.stream().filter(e -> !"recent".equals(e.kind())).limit(40).map(UserMemory::agentContext).toList();
        if (!memory.isEmpty()) facts.put("user_memory", memory);
        var recent = relevant.stream().filter(e -> "recent".equals(e.kind())).limit(8).map(UserMemory::agentContext).toList();
        if (!recent.isEmpty()) facts.put("recent_status", recent);
        facts.put("anchors", existingTerms.stream().limit(32)
                .map(t -> Map.of("name", t.name(), "status", t.status())).toList());
        if (learningIntent != null) facts.put("learning_intent", learningIntent);
        if (!materials.isEmpty()) {
            facts.put("materials", materials.stream()
                    .map(m -> Map.of("source", m.source(), "text", m.text(), "score", m.score()))
                    .toList());
        }
        body.put("facts", facts);
        body.put("constraints", Map.of("max_new_terms", 5));

        try (var grant = studyData.allowPlanning(ownerId)) {
            String raw = restClient.post()
                    .uri("/v1/plan")
                    .headers(headers -> accountKeys.forward(headers, ownerId))
                    .header(StudyDataController.CAPABILITY, grant.token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);

            JsonNode root = mapper.readTree(raw);
            String status = root.path("status").asText();
            if (!"ok".equals(status)) {
                throw new ApiException(503, "AGENT_PLAN_FAILED",
                        "规划服务未返回结果: " + root.path("error").path("message").asText());
            }
            Plan plan = readPlan(root.path("payload"));
            JsonNode trace = root.path("tool_trace");
            JsonNode baseline = root.path("baseline_plan");
            return new Plan(plan.goal(), plan.nodes(), plan.edges(), plan.order(), plan.rationale(),
                    trace.isObject() ? trace : null, baseline.isObject() ? readPlan(baseline) : null,
                    root.path("model_calls"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("规划服务调用失败: {}", e.getClass().getSimpleName());
            throw new ApiException(503, "AGENT_UNAVAILABLE", "规划服务暂时不可用，请重试");
        }
    }

    private Plan readPlan(JsonNode payload) {
        List<Node> nodes = new ArrayList<>();
        payload.path("nodes").forEach(n -> nodes.add(new Node(
                n.path("name").asText(), n.path("status").asText("unknown"),
                n.path("why").asText(null), n.path("focus").asText(null), n.path("nextUse").asText(null))));

        List<Edge> edges = new ArrayList<>();
        payload.path("edges").forEach(e -> edges.add(new Edge(
                e.path("from").asText(), e.path("to").asText(),
                e.path("type").asText(), e.path("why").asText(null))));

        List<String> order = new ArrayList<>();
        payload.path("order").forEach(o -> order.add(o.asText()));

        return new Plan(payload.path("goal").asText(""), nodes, edges, order, payload.path("rationale").asText(null));
    }
}
