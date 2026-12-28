package com.notesagent.chat;

import com.notesagent.embedding.EmbeddingPort;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class ProfileRecall {
    private final EmbeddingPort embeddings;
    private record Key(UUID owner, String content) {}
    private final Map<Key, EmbeddingPort.Result> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Key, EmbeddingPort.Result> entry) {
                    return size() > 2048;
                }
            });

    final MemoryPolicy policy;
    public ProfileRecall(EmbeddingPort embeddings) {
        this.embeddings = embeddings;
        this.policy = new MemoryPolicy(embeddings);
    }

    List<UserMemory.Entry> rank(UUID owner, String question, List<UserMemory.Entry> entries) {
        return rank(owner, question, entries, null);
    }

    List<UserMemory.Entry> rank(UUID owner, String question, List<UserMemory.Entry> entries,
                                EmbeddingPort.Result prepared) {
        if (entries.isEmpty() || question.isBlank()) return entries;
        if (embeddings.enabled()) {
            try {
                var query = prepared != null ? prepared : embeddings.embed(question);
                var missing = new ArrayList<Key>();
                var scores = new HashMap<String, Double>();
                for (String content : entries.stream().map(UserMemory.Entry::content).distinct().toList()) {
                    var key = new Key(owner, content);
                    var vector = cache.get(key);
                    if (vector == null || !vector.model().equals(query.model())) missing.add(key);
                    else scores.put(content, similarity(query, vector));
                }
                for (int i = 0; i < missing.size(); i += 32) {
                    var batch = missing.subList(i, Math.min(missing.size(), i + 32));
                    var vectors = embeddings.embedBatch(batch.stream().map(Key::content).toList());
                    for (int j = 0; j < batch.size(); j++) {
                        var key = batch.get(j);
                        scores.put(key.content(), similarity(query, vectors.get(j)));
                        cache.put(key, vectors.get(j));
                    }
                }
                return entries.stream().sorted(Comparator.comparingDouble(
                        (UserMemory.Entry entry) -> scores.get(entry.content())).reversed()).toList();
            } catch (RuntimeException unavailable) {
                // A temporary embedding outage must not prevent the dialogue from continuing.
            }
        }
        return lexical(question, entries);
    }

    static List<UserMemory.Entry> compact(String question, List<UserMemory.Entry> entries) {
        var terms = pairs(question);
        // No semantic confidence: do not fill unused slots with unrelated records.
        return lexical(question, entries.stream().filter(entry ->
                !Collections.disjoint(terms, pairs(entry.content()))
                || entry.profileTopic() != null && !Collections.disjoint(terms, pairs(entry.profileTopic())))
                .toList());
    }

    static List<UserMemory.Entry> lexical(String question, List<UserMemory.Entry> entries) {
        var words = pairs(question);
        return entries.stream().sorted(Comparator.comparingLong((UserMemory.Entry entry) ->
                pairs(entry.content()).stream().filter(words::contains).count()).reversed()).toList();
    }

    // Keep only the closest day match ahead of other hits. Historical records
    // remain available for comparison, including earlier plans and corrections.
    static List<UserMemory.Entry> contextual(String question, java.time.LocalDate day,
                                               List<UserMemory.Entry> ranked) {
        if (day != null && (question.contains("今天") || question.contains("昨天"))) {
            var target = question.contains("今天") ? day : day.minusDays(1);
            // A day alone is not evidence that an unrelated older preference applies.
            var match = ranked.stream().filter(e -> "confirmed".equals(e.state()) && "recent".equals(e.kind())
                    && target.equals(e.observedOn())).findFirst();
            if (match.isPresent() && ranked.getFirst() != match.get()) {
                ranked = new ArrayList<>(ranked);
                ranked.remove(match.get());
                ranked.addFirst(match.get());
            }
        }
        return ranked;
    }

    // Caller supplies only accessible records. Keep input recency order within each tier.
    static List<UserMemory.Entry> search(String query, List<UserMemory.Entry> visible) {
        String phrase = ContextBuilder.comparisonKey(query);
        if (phrase.isBlank()) return List.of();
        var terms = List.of(phrase.split(" "));
        record Hit(UserMemory.Entry entry, int tier) {}
        var hits = new ArrayList<Hit>();
        for (var entry : visible) {
            String text = ContextBuilder.comparisonKey(entry.content());
            String topic = entry.profileTopic() == null ? "" : ContextBuilder.comparisonKey(entry.profileTopic());
            if (text.contains(phrase)) hits.add(new Hit(entry, 0));
            else if (terms.stream().allMatch(text::contains)) hits.add(new Hit(entry, 1));
            else if (terms.stream().allMatch(term -> text.contains(term) || topic.contains(term)))
                hits.add(new Hit(entry, 2));
        }
        return hits.stream().sorted(Comparator.comparingInt(Hit::tier)).map(Hit::entry).toList();
    }

    static Set<String> pairs(String text) {
        var pairs = new HashSet<String>();
        var lower = text.toLowerCase(Locale.ROOT);
        for (int i = 1; i < lower.length(); i++)
            if (Character.isLetterOrDigit(lower.charAt(i - 1)) && Character.isLetterOrDigit(lower.charAt(i)))
                pairs.add(lower.substring(i - 1, i + 1));
        return pairs;
    }

    static double similarity(EmbeddingPort.Result query, EmbeddingPort.Result entry) {
        var a = query.vector();
        var b = entry.vector();
        if (!query.model().equals(entry.model()) || a.length != b.length) throw new IllegalStateException();
        double dot = 0, aa = 0, bb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i]; aa += a[i] * a[i]; bb += b[i] * b[i];
        }
        return dot / Math.max(1e-12, Math.sqrt(aa * bb));
    }
}
