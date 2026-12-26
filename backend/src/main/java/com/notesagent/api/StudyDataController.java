package com.notesagent.api;

import com.notesagent.agent.ToolHarness;
import com.notesagent.agent.ToolHarness.Tool;
import com.notesagent.study.StudyDataAccess;
import com.notesagent.library.LibraryAccess;
import com.notesagent.library.LibraryFiles;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/internal/study-data")
public class StudyDataController {
    private final ToolHarness dialogue = new ToolHarness(ToolHarness.Scope.DIALOGUE);
    private final ToolHarness teaching = new ToolHarness(ToolHarness.Scope.TEACHING);
    public static final String CAPABILITY = "X-Study-Data-Capability";
    public record Query(@NotBlank @Size(max = 200) String text) {}
    public record NoteDateQuery(java.time.LocalDate startDate, java.time.LocalDate endDate,
                                String field, String timeZone) {}
    public record NoteQuery(@Size(max = 200) String text, NoteDateQuery range, @Min(1) @Max(20) Integer count,
                            @Pattern(regexp = "all|personal") String scope) {}
    public record NoteRead(@NotNull java.util.UUID noteId, @Min(0) Integer offset, @Size(max = 120) String focus) {}
    public record NoteReads(@NotNull @Size(min = 1, max = 3) java.util.List<@Valid NoteRead> notes) {}
    private final StudyDataAccess data;
    private final LibraryAccess library;

    public StudyDataController(StudyDataAccess data, LibraryAccess library) {
        this.data = data;
        this.library = library;
    }

    public record LibraryRead(@NotNull java.util.UUID fileId, @Min(1) int page, @Min(1) @Max(6) int count) {}

    @PostMapping("/library/attachments")
    public java.util.List<LibraryFiles.File> libraryAttachments(@RequestHeader(LibraryAccess.HEADER) String capability) {
        return dialogue.read(Tool.LIBRARY, () -> library.attachments(capability));
    }

    @PostMapping("/library/search")
    public java.util.List<LibraryFiles.Page> librarySearch(@RequestHeader(LibraryAccess.HEADER) String capability,
                                                          @Valid @RequestBody Query query) {
        return dialogue.read(Tool.LIBRARY, () -> library.search(capability, query.text()));
    }

    @PostMapping("/library/read")
    public java.util.List<LibraryFiles.Page> libraryRead(@RequestHeader(LibraryAccess.HEADER) String capability,
                                                        @Valid @RequestBody LibraryRead read) {
        return dialogue.read(Tool.LIBRARY, () -> library.read(capability, read.fileId(), read.page(), read.count()));
    }

    @PostMapping("/library/image")
    public ResponseEntity<byte[]> libraryImage(@RequestHeader(LibraryAccess.HEADER) String capability,
                                               @Valid @RequestBody LibraryRead read) {
        var content = dialogue.read(Tool.LIBRARY, () -> library.renderSource(capability, read.fileId()));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.mime())).body(content.bytes());
    }

    @PostMapping("/library/document")
    public java.util.List<LibraryFiles.DocumentPage> libraryDocument(@RequestHeader(LibraryAccess.HEADER) String capability,
                                                                    @Valid @RequestBody LibraryRead read) {
        return dialogue.read(Tool.LIBRARY, () -> library.document(capability, read.fileId(), read.page()));
    }

    @PostMapping("/prerequisite")
    public StudyDataAccess.PrerequisiteData prerequisite(@RequestHeader(CAPABILITY) String capability,
                                                          @Valid @RequestBody Query query) {
        return teaching.read(Tool.PREREQUISITES, () -> data.prerequisite(capability, query.text()));
    }

    @PostMapping("/planning-dependencies")
    public StudyDataAccess.PlanningData planning(@RequestHeader(CAPABILITY) String capability,
                                                 @Valid @RequestBody Query query) {
        return teaching.read(Tool.PREREQUISITES, () -> data.planning(capability, query.text()));
    }

    @PostMapping("/notes")
    public StudyDataAccess.NoteData notes(@RequestHeader(CAPABILITY) String capability,
                                          @Valid @RequestBody NoteQuery query) {
        var dates = query.range();
        boolean personal = "personal".equals(query.scope());
        if (personal && (dates == null || (query.text() != null && !query.text().isBlank()))) {
            throw new ApiException(400, "INVALID_NOTE_QUERY", "个人近况查询需要日期范围");
        }
        if (dates == null && (query.text() == null || query.text().isBlank())) {
            throw new ApiException(400, "INVALID_NOTE_QUERY", "请提供检索主题或日期范围");
        }
        var range = dates == null ? null : com.notesagent.embedding.NoteDateRange.parse(
                dates.startDate(), dates.endDate(), dates.field(), dates.timeZone());
        return dialogue.read(Tool.NOTES, () -> data.notes(capability, query.text(), range, query.count(), personal,
                personal ? dates.endDate().minusDays(1) : null, personal ? dates.startDate() : null));
    }

    @PostMapping("/notes/read")
    public java.util.Map<String, java.util.List<StudyDataAccess.NotePage>> readNotes(@RequestHeader(CAPABILITY) String capability,
                                                              @Valid @RequestBody NoteReads request) {
        return dialogue.read(Tool.NOTES, () -> java.util.Map.of("notes", data.readNotes(capability, request.notes().stream().map(note ->
                new StudyDataAccess.NoteRead(note.noteId(), note.offset(), note.focus())).toList())));
    }
}
