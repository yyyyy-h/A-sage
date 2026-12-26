package com.notesagent.study.teach;

import com.notesagent.agent.llm.NodeReplyStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.audit.AuditPort;
import com.notesagent.chat.DialogueService;
import com.notesagent.goal.PlanPort;
import com.notesagent.retrieval.Material;
import com.notesagent.study.BudgetValidator;
import com.notesagent.study.ExplanationService;
import com.notesagent.study.StepRepository;
import com.notesagent.study.TeachingTask;
import com.notesagent.study.FormalNodeMemory;
import com.notesagent.study.TeachingSceneBridge;
import com.notesagent.terms.Term;
import com.notesagent.terms.TermNameNormalizer;
import com.notesagent.terms.TermRepository;
import com.notesagent.tenant.TenantContext;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Comparator;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * "让 Agent 讲解"（学习者视角的唯一入口）。
 *
 * <p>完整链路：**模型生成提案 → 内核校验 → 不合格则带原因重写 → 通过才落库**。
 * 一次性与流式两条路径共用同一套重试规则。
 */
@Service
public class TeachService {

    private static final int MAX_KERNEL_RETRIES = 2;

    private static final Logger log = LoggerFactory.getLogger(TeachService.class);

    /** 虚拟线程执行器：SSE 长连接不占用平台线程（Java 21）。 */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ObjectMapper mapper = new ObjectMapper();

    private final ObjectProvider<ExplanationProposer> proposerProvider;
    private final ObjectProvider<HttpTeachingClient> teachingClient;
    private final ExplanationService explanations;
    private final StepRepository steps;
    private final BudgetValidator budget;
    private final ObjectProvider<AuditPort> auditProvider;
    private final TermRepository terms;
    private final com.notesagent.retrieval.MaterialService materials;
    private final com.notesagent.study.TeachingTask.Reader tasks;
    private final TeachingSceneBridge scenes;
    private final FormalNodeMemory nodeMemory;

    public TeachService(ObjectProvider<ExplanationProposer> proposerProvider,
                        ObjectProvider<HttpTeachingClient> teachingClient,
                        ExplanationService explanations, StepRepository steps,
                        BudgetValidator budget, ObjectProvider<AuditPort> auditProvider,
                        TermRepository terms,
                        com.notesagent.retrieval.MaterialService materials,
                        com.notesagent.study.TeachingTask.Reader tasks, TeachingSceneBridge scenes,
                        FormalNodeMemory nodeMemory) {
        this.proposerProvider = proposerProvider;
        this.teachingClient = teachingClient;
        this.explanations = explanations;
        this.steps = steps;
        this.budget = budget;
        this.auditProvider = auditProvider;
        this.terms = terms;
        this.materials = materials;
        this.tasks = tasks;
        this.scenes = scenes;
        this.nodeMemory = nodeMemory;
    }

    // ---------- 一次性 ----------

    public Map<String, Object> teach(UUID termId) {
        UUID ownerId = TenantContext.require();
        HttpTeachingClient remote = teachingClient.getIfAvailable();
        ExplanationProposer proposer = remote == null ? requireProposer() : null;
        int remaining = remainingBudget(ownerId, termId);
        String termName = displayName(ownerId, termId);
        Term term = terms.findById(ownerId, termId)
                .orElseThrow(() -> new ApiException(404, "TERM_NOT_FOUND", "术语不存在"));
        var refs = remote == null ? materials.forQuery(termName, 3) : List.<Material>of();
        var anchors = remote == null ? List.<PlanPort.TermRef>of() : anchors(ownerId, termId, termName, null);
        var forbidden = remote == null ? List.<String>of() : forbiddenTerms(ownerId, termId, termName, null);

        String lastError = null;
        for (int attempt = 0; attempt <= MAX_KERNEL_RETRIES; attempt++) {
            ExplanationProposer.Proposal proposal =
                    remote == null ? proposer.propose(ownerId, termId, remaining, lastError, refs)
                            : remote.propose(term, termName, remaining, lastError, null, anchors, forbidden,
                                    null, null, null, ZoneOffset.UTC);
            try {
                Map<String, Object> result = commit(ownerId, termId, proposal, null, null);
                Map<String, Object> body = new LinkedHashMap<>(result);
                body.put("agentAttempts", attempt + 1);
                body.put("materials", materials.titles(refs));
                addReferences(body, proposal, refs);
                if (proposal.usage() != null && proposal.usage().isArray()) body.put("usage", proposal.usage());
                return body;
            } catch (ApiException e) {
                if (isRetryable(e.code())) {
                    lastError = e.code() + "：" + e.getMessage();
                    continue;
                }
                throw e;
            }
        }
        throw new ApiException(409, "AGENT_TEACH_FAILED",
                "Agent 连续 " + (MAX_KERNEL_RETRIES + 1) + " 次未能产出合规讲解。最后一次原因：" + lastError);
    }

    // ---------- 流式（SSE） ----------

    public SseEmitter streamTeach(UUID termId, UUID conversationId) {
        return streamTeach(termId, conversationId, null, ZoneOffset.UTC, false);
    }

    public SseEmitter streamTeach(UUID termId, UUID conversationId, DialogueService.NodeModel model, ZoneId zone,
                                  boolean reteach) {
        final UUID ownerId = TenantContext.require();
        SseEmitter emitter = new SseEmitter(180_000L);

        executor.execute(() -> {
            TenantContext.set(ownerId);
            try {
                streamTeachCore(ownerId, termId, conversationId, model, zone, reteach,
                        (name, data) -> sendEvent(emitter, name, data));
                emitter.complete();
            } catch (Exception e) {
                log.warn("流式讲解失败: {}", e.getMessage());
                sendEvent(emitter, "error", Map.of(
                        "code", "AGENT_STREAM_FAILED",
                        "message", String.valueOf(e.getMessage())));
                emitter.complete();
            } finally {
                TenantContext.clear();
            }
        });

        return emitter;
    }

    /** 事件出口：SSE 适配器与测试共用。 */
    public interface TeachSink {
        void send(String name, Map<String, Object> data);
    }

    /**
     * 流式讲解的**核心**（同步、可测）：草稿 → 内核校验 → 不合格带原因重写。
     *
     * <p>事件序列：retry / done / audit / error。正文只随 done 发送。
     */
    public void streamTeachCore(UUID ownerId, UUID termId, TeachSink sink) {
        streamTeachCore(ownerId, termId, null, null, ZoneOffset.UTC, false, sink);
    }

    private void streamTeachCore(UUID ownerId, UUID termId, UUID conversationId,
                                 DialogueService.NodeModel model, ZoneId zone, boolean reteach, TeachSink sink) {
        HttpTeachingClient remote = teachingClient.getIfAvailable();
        ExplanationProposer proposer = remote == null ? proposerProvider.getIfAvailable() : null;
        if (remote == null && proposer == null) {
            sink.send("error", Map.of(
                    "code", "AGENT_DISABLED",
                    "message", "教学 Agent 未启用（需要 LLM_ENABLED=true 与有效密钥）"));
            return;
        }

        // 先查状态：不是 queued 就直接拒绝，不要先跑一遍模型再报错
        String status = terms.findStatus(ownerId, termId).orElse(null);
        if (status == null) {
            sink.send("error", Map.of("code", "TERM_NOT_FOUND", "message", "术语不存在"));
            return;
        }
        if (!(reteach ? "explained" : "queued").equals(status)) {
            sink.send("error", Map.of("code", "INVALID_TRANSITION",
                    "message", "只有待解释（queued）的术语可以讲解，当前状态: " + status));
            return;
        }

        int remaining = remainingBudget(ownerId, termId);
        String name = displayName(ownerId, termId);
        Term term = terms.findById(ownerId, termId).orElseThrow();
        var refs = remote == null ? materials.forQuery(name, 3, conversationId) : List.<Material>of();
        var task = tasks.find(ownerId, conversationId, name);
        var understanding = remote == null ? null : nodeMemory.read(ownerId, conversationId, termId).understanding();
        var scene = scenes.activeKey(ownerId, conversationId, termId);
        var replacement = reteach ? steps.findOpen(ownerId, termId).orElse(null) : null;
        if (reteach && (scene.isEmpty() || replacement == null)) {
            sink.send("error", Map.of("code", "STUDY_STATE_CHANGED", "message", "当前学习节点已变化，请刷新后重试。"));
            return;
        }
        var anchors = remote == null ? List.<PlanPort.TermRef>of() : anchors(ownerId, termId, name, task);
        var forbidden = remote == null ? List.<String>of() : forbiddenTerms(ownerId, termId, name, task);
        String lastError = null;
        String lastCode = "AGENT_TEACH_FAILED";
        var usage = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();

        for (int attempt = 0; attempt <= MAX_KERNEL_RETRIES; attempt++) {
            if (attempt > 0) {
                sink.send("retry", Map.of("attempt", attempt));
            }

            try {
                ExplanationProposer.Proposal proposal;
                if (remote != null) {
                    proposal = remote.propose(term, name, remaining, lastError, task, anchors, forbidden,
                            understanding, conversationId, model, zone,
                            stage -> sink.send("stage", Map.of("stage", stage)),
                            new NodeReplyStream.LivePreview(delta -> sink.send(delta == null ? "preview-reset" : "delta",
                                    delta == null ? Map.of() : Map.of("text", delta)), fragment -> sink.send("reasoning", Map.of("text", fragment))));
                } else {
                    String raw = proposer.streamPropose(ownerId, termId, remaining, lastError, refs, task);
                    try {
                        proposal = proposer.parseProposal(raw);
                    } catch (IllegalStateException invalid) {
                        lastError = "请返回包含非空 explanation 的 JSON 对象。";
                        continue;
                    }
                }
                if (proposal.usage() != null && proposal.usage().isArray()) proposal.usage().forEach(usage::add);
                Map<String, Object> result = commit(ownerId, termId, proposal, replacement,
                        scene.map(TeachingSceneBridge.SceneKey::session).orElse(null));
                scene.ifPresent(key -> scenes.save(key, new TeachingSceneBridge.Scene(proposal.explanation(), task)));
                Map<String, Object> done = new LinkedHashMap<>(result);
                done.put("status", "explained");
                done.put("agentAttempts", attempt + 1);
                done.put("materials", materials.titles(refs));
                addReferences(done, proposal, refs);
                if (!usage.isEmpty()) done.put("usage", usage);
                sink.send("done", done);

                // 审计放在 done 之后：不拖慢用户看到讲解，失败也不影响
                emitAudit(ownerId, termId, proposal.explanation(),
                        proposal.newTerms().stream()
                                .map(ExplanationProposer.DeclaredTerm::name).toList(),
                        sink);
                return;
            } catch (ApiException e) {
                if (isRetryable(e.code())) {
                    lastError = e.code() + "：" + e.getMessage();
                    lastCode = e.code();
                    log.info("讲解被内核拒绝，准备重写（第 {} 次）：{}", attempt + 1, e.code());
                    continue;
                }
                sink.send("error", Map.of("code", e.code(), "message", e.getMessage()));
                return;
            }
        }

        sink.send("error", Map.of(
                "code", "AGENT_TEACH_FAILED",
                "reason", lastCode,
                "message", "多次尝试后仍未生成通过检查的讲解，请重试"));
    }

    // ---------- 内部 ----------

    private ExplanationProposer requireProposer() {
        ExplanationProposer proposer = proposerProvider.getIfAvailable();
        if (proposer == null) {
            throw new ApiException(503, "AGENT_DISABLED",
                    "教学 Agent 未启用（需要 LLM_ENABLED=true 与有效密钥）");
        }
        return proposer;
    }

    private int remainingBudget(UUID ownerId, UUID termId) {
        int alreadyUsed = steps.findOpen(ownerId, termId)
                .map(StepRepository.OpenStep::newTermCount).orElse(0);
        return budget.maxNewTermsPerSegment() - alreadyUsed;
    }

    private List<TermRepository.UnconfirmedName> knownNames(UUID ownerId) {
        return terms.listAllNames(ownerId).stream()
                .filter(n -> "confirmed".equals(n.status()) || "declared_known".equals(n.status()))
                .toList();
    }

    private List<PlanPort.TermRef> anchors(UUID ownerId, UUID termId, String name, TeachingTask task) {
        String context = contextKey(name, task);
        return knownNames(ownerId).stream()
                .filter(n -> !termId.equals(n.termId()))
                .sorted(Comparator.comparing((TermRepository.UnconfirmedName n) -> !context.contains(n.nameKey()))
                        .thenComparing(TermRepository.UnconfirmedName::nameKey))
                .limit(32)
                .map(n -> new PlanPort.TermRef(n.display(), n.status()))
                .toList();
    }

    private List<String> forbiddenTerms(UUID ownerId, UUID termId, String name, TeachingTask task) {
        String context = contextKey(name, task);
        return terms.listAllNames(ownerId).stream()
                .filter(n -> !termId.equals(n.termId()) && !"confirmed".equals(n.status())
                        && !"declared_known".equals(n.status()))
                .sorted(Comparator.comparing((TermRepository.UnconfirmedName n) -> !context.contains(n.nameKey()))
                        .thenComparing(TermRepository.UnconfirmedName::nameKey))
                .map(TermRepository.UnconfirmedName::display)
                .limit(200)
                .toList();
    }

    private String contextKey(String name, TeachingTask task) {
        return TermNameNormalizer.key(name + " " + (task == null ? "" : task));
    }

    private void addReferences(Map<String, Object> result, ExplanationProposer.Proposal proposal,
                               List<Material> refs) {
        result.put("materialReferences", proposal.materialReferences() != null && proposal.materialReferences().isArray()
                ? proposal.materialReferences() : materials.references(refs));
        if (proposal.webReferences() != null && proposal.webReferences().isArray()) {
            result.put("webReferences", proposal.webReferences());
        }
        if (proposal.libraryReferences() != null && proposal.libraryReferences().isArray()) {
            result.put("libraryReferences", proposal.libraryReferences());
        }
        if (proposal.toolTrace() != null && proposal.toolTrace().isObject()) result.put("toolTrace", proposal.toolTrace());
    }

    private Map<String, Object> commit(UUID ownerId, UUID termId, ExplanationProposer.Proposal proposal,
                                       StepRepository.OpenStep replacement, UUID sessionId) {
        var known = knownNames(ownerId).stream()
                .map(TermRepository.UnconfirmedName::nameKey).collect(Collectors.toSet());
        List<ExplanationService.NewTerm> declared = proposal.newTerms().stream()
                .filter(t -> !known.contains(TermNameNormalizer.key(t.name())))
                .map(t -> new ExplanationService.NewTerm(t.name(), t.definition()))
                .toList();
        Map<String, Object> result = replacement == null
                ? explanations.explain(termId, null, proposal.explanation(), declared)
                : explanations.revise(termId, sessionId, proposal.explanation(), declared, replacement);

        Map<String, Object> body = new LinkedHashMap<>(result);
        body.put("status", "explained");
        body.put("explanation", proposal.explanation());
        var diagram = com.notesagent.study.TeachingDiagram.fromExplanation(proposal.explanation());
        if (diagram != null) {
            if (proposal.usage() != null && !diagram.inline()) {
                diagram = new com.notesagent.study.TeachingDiagram("", diagram.mechanismSteps(), "", true);
            }
            body.put("diagram", diagram);
        }
        body.put("newTerms", declared.stream().map(ExplanationService.NewTerm::name).toList());
        return body;
    }

    private String displayName(UUID ownerId, UUID termId) {
        return terms.findById(ownerId, termId)
                .flatMap(t -> t.names().stream().filter(Term.Name::canonical)
                        .map(Term.Name::display).findFirst())
                .orElse("");
    }

    /** 讲解落库后审计：找出"被引入但没声明"的概念词，只提示不阻断。 */
    private void emitAudit(UUID ownerId, UUID termId, String explanation,
                           List<String> declaredNames, TeachSink sink) {
        AuditPort port = auditProvider.getIfAvailable();
        if (port == null || !port.enabled()) {
            return;
        }
        try {
            String termName = terms.findById(ownerId, termId)
                    .flatMap(t -> t.names().stream().filter(Term.Name::canonical)
                            .map(Term.Name::display).findFirst())
                    .orElse("");
            List<String> known = knownNames(ownerId).stream()
                    .map(TermRepository.UnconfirmedName::display)
                    .distinct()
                    .toList();
            List<AuditPort.Suspected> suspected =
                    port.audit(ownerId, termName, known, declaredNames, explanation);

            // 过滤噪音：目标术语自己的名字（含别名）、以及已声明的名字，都不该被"审计"出来
            java.util.Set<String> own = new java.util.HashSet<>();
            terms.findById(ownerId, termId).ifPresent(t -> t.names().forEach(
                    n -> own.add(com.notesagent.terms.TermNameNormalizer.key(n.display()))));
            suspected = suspected.stream()
                    .filter(su -> !own.contains(
                            com.notesagent.terms.TermNameNormalizer.key(su.name())))
                    .toList();

            if (!suspected.isEmpty()) {
                sink.send("audit", Map.of("suspected", suspected.stream()
                        .map(su -> Map.of(
                                "name", su.name(),
                                "why", su.why() == null ? "" : su.why()))
                        .toList()));
            }
        } catch (Exception e) {
            log.debug("审计跳过: {}", e.getMessage());
        }
    }

    private boolean isRetryable(String code) {
        return "TERM_UNDEFINED_USED".equals(code)
                || "TERM_ALREADY_KNOWN".equals(code)
                || "TERM_BUDGET_EXCEEDED".equals(code)
                || "DUPLICATE_DECLARATION".equals(code);
    }

    private void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(mapper.writeValueAsString(data)));
        } catch (Exception e) {
            log.debug("SSE 发送失败: {}", e.getMessage());
        }
    }
}
