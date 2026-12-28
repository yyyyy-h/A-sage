package com.notesagent.study;

import com.notesagent.api.ApiException;
import com.notesagent.chat.UserMemory;
import com.notesagent.notes.NoteRepository;
import com.notesagent.embedding.NoteDateRange;
import com.notesagent.retrieval.Material;
import com.notesagent.retrieval.MaterialService;
import com.notesagent.tenant.TenantContext;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

@Service
public class StudyDataAccess {
    private record Scope(UUID owner) {}
    public record NoteData(List<Material> materials, boolean hasMore, List<java.util.Map<String, Object>> recentMemory) {}
    public record NoteRead(UUID noteId, Integer offset, String focus) {}
    public record NotePage(UUID noteId, String source, String text, int offset, int totalChars, boolean truncated) {}
    private record ReadScope(UUID owner, Set<UUID> notes, boolean personal) {}

    public final class Grant implements AutoCloseable {
        private final String token;

        private Grant(Scope scope) {
            token = UUID.randomUUID() + "." + UUID.randomUUID();
            grants.put(token, scope);
        }

        public String token() {
            return token;
        }

        @Override
        public void close() {
            grants.remove(token);
            noteReads.remove(token);
        }
    }

    private final ConcurrentHashMap<String, Scope> grants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReadScope> noteReads = new ConcurrentHashMap<>();
    private final MaterialService materials;
    private final NoteRepository notes;
    private final UserMemory memory;

    public StudyDataAccess(MaterialService materials,
                           NoteRepository notes, UserMemory memory) {
        this.materials = materials;
        this.notes = notes;
        this.memory = memory;
    }

    public Grant allowNotes(UUID owner) {
        return new Grant(new Scope(owner));
    }

    private Scope authorize(String token) {
        Scope scope = token == null ? null : grants.get(token);
        if (scope == null || !grants.remove(token, scope)) {
            throw ApiException.unauthorized("笔记访问已失效");
        }
        return scope;
    }

    public NoteData notes(String capability, String query, NoteDateRange range, Integer count, boolean personal,
                          java.time.LocalDate lastDay, java.time.LocalDate firstDay) {
        UUID owner = authorize(capability).owner();
        TenantContext.set(owner);
        try {
            boolean dateOnly = query == null || query.isBlank();
            int limit = count != null ? count : (dateOnly ? 20 : 3);
            var hits = personal ? materials.personalNotes(range, limit + 1)
                    : materials.indexedNotesForQuery(query, limit + 1, range);
            var returned = hits.stream().limit(limit).toList();
            noteReads.put(capability, new ReadScope(owner, returned.stream().map(Material::noteId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()), personal));
            var recent = personal ? memory.confirmedRecent(owner, lastDay).stream()
                    .filter(entry -> !entry.observedOn().isBefore(firstDay)).limit(10)
                    .map(UserMemory::agentContext).toList() : List.<java.util.Map<String, Object>>of();
            return new NoteData(returned, hits.size() > limit, recent);
        } finally {
            TenantContext.clear();
        }
    }

    public List<NotePage> readNotes(String capability, List<NoteRead> requests) {
        ReadScope scope = capability == null ? null : noteReads.remove(capability);
        if (scope == null || requests.stream().anyMatch(read -> !scope.notes().contains(read.noteId()))) {
            throw ApiException.unauthorized("只能查看本次检索返回的笔记");
        }
        return requests.stream().map(read -> notes.findById(scope.owner(), read.noteId())
                .filter(note -> "active".equals(note.status()) && (!scope.personal() || memory.allowsPersonalNote(note)))
                .map(note -> {
                    String text = org.springframework.web.util.HtmlUtils.htmlUnescape(
                            note.body().replaceAll("<[^>]*>", " ")).strip();
                    int total = text.codePointCount(0, text.length());
                    int start = Math.min(total, read.offset() == null ? 0 : read.offset());
                    if (read.focus() != null && !read.focus().isBlank()) {
                        int match = text.indexOf(read.focus().strip());
                        if (match >= 0) start = Math.max(0, text.codePointCount(0, match) - 300);
                    }
                    int end = Math.min(total, start + 4000);
                    return new NotePage(note.id(), note.title(), text.substring(text.offsetByCodePoints(0, start),
                            text.offsetByCodePoints(0, end)), start, total, start > 0 || end < total);
                })).flatMap(Optional::stream).toList();
    }

}
