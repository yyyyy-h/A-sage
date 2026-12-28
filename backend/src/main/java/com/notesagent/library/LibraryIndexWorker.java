package com.notesagent.library;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true")
public class LibraryIndexWorker {
    private final LibraryFiles files;
    private final RestClient client;
    private final AtomicBoolean running = new AtomicBoolean();

    public LibraryIndexWorker(LibraryFiles files, @Value("${agent.base-url}") String baseUrl,
                              @Value("${TEACHING_SCENE_TOKEN:}") String token) {
        this.files = files;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofMinutes(3));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    @Scheduled(fixedDelay = 1200)
    public void poll() {
        if (!running.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                files.claim().ifPresent(this::index);
            } finally {
                running.set(false);
            }
        });
    }

    private void index(LibraryFiles.Job job) {
        var content = files.content(job.owner(), job.id(), false).orElse(null);
        if (content == null) return;
        try {
            var parsed = client.post().uri("/internal/library/parse")
                    .header("X-Owner-Id", job.owner().toString())
                    .header("X-Library-File-Type", content.mime())
                    .contentType(MediaType.APPLICATION_OCTET_STREAM).body(content.bytes())
                    .retrieve().body(LibraryFiles.Parsed.class);
            if (parsed == null || parsed.pages() == null || parsed.pages().isEmpty()) {
                throw new IllegalStateException("Missing parsed pages");
            }
            files.complete(job, parsed);
        } catch (RestClientResponseException error) {
            boolean invalid = error.getStatusCode().value() == 422;
            files.failure(job, invalid ? "文件损坏、受到保护或超过解析范围"
                    : "解析服务暂时不可用", !invalid && job.attempt() < 3);
        } catch (RuntimeException error) {
            files.failure(job, "解析服务暂时不可用", job.attempt() < 3);
        }
    }
}
