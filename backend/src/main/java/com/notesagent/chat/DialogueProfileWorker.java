package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.notesagent.api.ApiException;
import com.notesagent.auth.AccountModelKeys;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true")
public class DialogueProfileWorker {
    private static final Logger log = LoggerFactory.getLogger(DialogueProfileWorker.class);
    private final DialogueProfileJobs jobs;
    private final AccountModelKeys accountKeys;
    private final RestClient agent;
    private final boolean enabled;
    // Keep model waits off the foreground executor and the scheduler shared by note/index maintenance.
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("dialogue-profile-", 0).factory());

    public DialogueProfileWorker(DialogueProfileJobs jobs, AccountModelKeys accountKeys,
                                 @Value("${agent.base-url}") String baseUrl,
                                 @Value("${agent.timeout-seconds:60}") int timeout,
                                 @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.jobs = jobs;
        this.accountKeys = accountKeys;
        this.enabled = !token.isBlank();
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(Math.min(230, timeout * 2L + 5)));
        this.agent = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @PostConstruct
    void start() {
        if (enabled) scheduler.scheduleWithFixedDelay(this::pollSafely, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    public void poll() {
        jobs.claim().ifPresent(this::analyze);
    }

    private void pollSafely() {
        try {
            poll();
        } catch (RuntimeException error) {
            log.warn("对话分析队列暂不可用，错误类型 {}", error.getClass().getSimpleName());
        }
    }

    private void analyze(DialogueProfileJobs.Job job) {
        try {
            // An interrupted worker may disappear without closing its last lease.
            if (job.attempts() > DialogueProfileJobs.MAX_ATTEMPTS) {
                jobs.retry(job, "lease_expired");
                return;
            }
            var input = jobs.read(job);
            if (input.isEmpty()) {
                jobs.skip(job, "source_unavailable");
                return;
            }
            var result = agent.post().uri("/internal/profile-analysis/dialogue")
                    .headers(headers -> accountKeys.forward(headers, job.owner()))
                    .body(input.get()).retrieve().body(JsonNode.class);
            if (result == null) throw new IllegalArgumentException("Missing profile analysis result");
            jobs.complete(job, input.get(), result);
        } catch (ApiException error) {
            if ("ACCOUNT_KEY_REQUIRED".equals(error.code())) jobs.skip(job, "account_key_required");
            else jobs.retry(job, "account_key_unavailable");
        } catch (RestClientResponseException error) {
            jobs.retry(job, "agent_http_" + error.getStatusCode().value());
        } catch (IllegalArgumentException error) {
            jobs.retry(job, "invalid_result");
        } catch (RuntimeException error) {
            log.warn("对话分析任务将重试，错误类型 {}", error.getClass().getSimpleName());
            jobs.retry(job, "analysis_unavailable");
        }
    }
}
