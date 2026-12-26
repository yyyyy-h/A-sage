package com.notesagent.notes;

import com.notesagent.chat.MemoryWriter;

import com.notesagent.api.ApiException;
import com.notesagent.auth.AccountModelKeys;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true")
public class NoteMemoryWorker {
    private static final Logger log = LoggerFactory.getLogger(NoteMemoryWorker.class);
    private record Result(List<MemoryWriter.NoteSignal> entries) {}
    private final NoteMemoryJobs jobs;
    private final AccountModelKeys accountKeys;
    private final RestClient client;

    public NoteMemoryWorker(NoteMemoryJobs jobs, AccountModelKeys accountKeys, @Value("${agent.base-url}") String baseUrl,
                            @Value("${agent.timeout-seconds:60}") int timeout,
                            @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.jobs = jobs;
        this.accountKeys = accountKeys;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(timeout * 2L + 5));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    @Scheduled(fixedDelay = 2000)
    public void poll() {
        jobs.claim().ifPresent(job -> {
            try {
                var input = jobs.read(job);
                if (input.isEmpty()) {
                    jobs.complete(job, List.of());
                    return;
                }
                var result = client.post().uri("/internal/profile-analysis/note").header("X-Owner-Id", job.owner().toString())
                        .headers(headers -> accountKeys.forward(headers, job.owner()))
                        .body(input.get()).retrieve().body(Result.class);
                if (result == null || result.entries() == null) throw new IllegalStateException("Missing memory result");
                jobs.complete(job, result.entries());
            } catch (ApiException error) {
                if ("ACCOUNT_KEY_REQUIRED".equals(error.code())) jobs.complete(job, List.of());
                else jobs.retry(job);
            } catch (RuntimeException error) {
                log.warn("笔记记忆任务将重试，错误类型 {}", error.getClass().getSimpleName());
                jobs.retry(job);
            }
        });
    }
}
