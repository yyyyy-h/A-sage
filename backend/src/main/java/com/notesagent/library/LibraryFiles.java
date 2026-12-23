package com.notesagent.library;

import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class LibraryFiles {
    public static final int MAX_BYTES = 25 * 1024 * 1024;
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("txt", "text/plain"), Map.entry("pdf", "application/pdf"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"));

    public record File(UUID id, String name, String mime, int size, String status, int pageCount,
                       String warning, OffsetDateTime createdAt, UUID folderId) {}
    public record Content(String name, String mime, byte[] bytes) {}
    public record Page(UUID fileId, String name, String mime, int page, String text) {}
    public record DocumentPage(UUID fileId, String name, String mime, int page, String text, int pageCount, boolean hasMore) {}
    public record Job(UUID id, UUID owner, int attempt) {}
    public record Parsed(List<String> pages, byte[] previewPdf, String warning) {}

    private static final String COLUMNS = "id, name, mime, size, status, page_count, warning, created_at, folder_id";
    private final TenantAwareJdbc tenant;
    private final JdbcTemplate jdbc;

    public LibraryFiles(TenantAwareJdbc tenant, JdbcTemplate jdbc) {
        this.tenant = tenant;
        this.jdbc = jdbc;
    }

    public File store(UUID owner, String filename, byte[] bytes, UUID folderId) {
        String name = filename == null ? "" : filename.replace('\\', '/').replaceAll(".*/", "")
                .replaceAll("[\\p{Cntrl}]", "").strip();
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mime = TYPES.get(extension);
        if (name.lastIndexOf('.') <= 0 || name.length() > 240 || mime == null) {
            throw new ApiException(400, "LIBRARY_FILE_TYPE", "请选择 PDF、Word、PPT、Excel、TXT 或常见格式的图片");
        }
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new ApiException(400, "LIBRARY_FILE_SIZE", "文件需大于 0 字节且不超过 25 MB");
        }
        return tenant.inTenant(owner, sql -> {
            LibraryFolders.require(sql, owner, folderId);
            return sql.queryForObject("""
                    insert into app.library_files(id, owner_id, name, mime, bytes, size, folder_id)
                    values (?, ?, ?, ?, ?, ?, ?) returning
                    """ + COLUMNS, LibraryFiles::file, UUID.randomUUID(), owner, name, mime, bytes, bytes.length, folderId);
        });
    }

    public List<File> list(UUID owner, String query, int offset, UUID folderId, boolean unfiled) {
        return tenant.inTenant(owner, sql -> sql.query("select " + COLUMNS + """
                 from app.library_files f where f.owner_id = ?
                  and (not ? or f.folder_id is null)
                  and (cast(? as uuid) is null or f.folder_id = ?)
                  and (? = '' or strpos(lower(f.name),lower(?)) > 0 or exists (
                      select 1 from app.library_pages p where p.file_id = f.id
                        and strpos(lower(p.text),lower(?)) > 0))
                 order by created_at desc, id limit 51 offset ?
                """, LibraryFiles::file, owner, unfiled, folderId, folderId, query, query, query, offset));
    }

    public Optional<File> move(UUID owner, UUID id, UUID folderId) {
        return tenant.inTenant(owner, sql -> {
            LibraryFolders.require(sql, owner, folderId);
            return sql.query("""
                    update app.library_files set folder_id = ? where owner_id = ? and id = ? returning
                    """ + COLUMNS, LibraryFiles::file, folderId, owner, id).stream().findFirst();
        });
    }

    public Optional<File> info(UUID owner, UUID id) {
        return tenant.inTenant(owner, sql -> sql.query("select " + COLUMNS
                + " from app.library_files where owner_id = ? and id = ?", LibraryFiles::file, owner, id)
                .stream().findFirst());
    }

    public boolean available(UUID owner) {
        return Boolean.TRUE.equals(tenant.inTenant(owner, sql -> sql.queryForObject(
                "select exists(select 1 from app.library_files where owner_id = ? and status = 'ready')",
                Boolean.class, owner)));
    }

    public Optional<Content> content(UUID owner, UUID id, boolean preview) {
        return tenant.inTenant(owner, sql -> sql.query("""
                select name, mime, case when ? then coalesce(preview_pdf, bytes) else bytes end as data,
                    ? and preview_pdf is not null as pdf
                from app.library_files where owner_id = ? and id = ?
                """, (rs, row) -> new Content(rs.getString("name"), rs.getBoolean("pdf") ? "application/pdf"
                        : rs.getString("mime"), rs.getBytes("data")), preview, preview, owner, id).stream().findFirst());
    }

    public boolean delete(UUID owner, UUID id) {
        return tenant.inTenant(owner, sql -> sql.update(
                "delete from app.library_files where owner_id = ? and id = ?", owner, id)) > 0;
    }

    public boolean retry(UUID owner, UUID id) {
        return tenant.inTenant(owner, sql -> sql.update("""
                update app.library_files set status = 'pending', attempt = 0, next_attempt = now(), warning = null
                where owner_id = ? and id = ? and status = 'failed'
                """, owner, id)) > 0;
    }

    public List<Page> search(UUID owner, String query, int limit) {
        String[] terms = query.strip().split("[\\s，、,]+", 9);
        return tenant.inTenant(owner, sql -> sql.query("""
                select p.file_id, f.name, f.mime, p.page, left(p.text, 1800) as text
                from app.library_pages p join app.library_files f on f.id = p.file_id and f.owner_id = p.owner_id
                cross join lateral (
                    select count(*) filter (where strpos(lower(f.name),lower(word)) > 0) * 3
                        + count(*) filter (where strpos(lower(p.text),lower(word)) > 0) as score
                    from unnest(?::text[]) as terms(word) where word <> ''
                ) rank
                where p.owner_id = ? and f.status = 'ready' and rank.score > 0
                order by rank.score desc, f.created_at desc, f.id, p.page limit ?
                """, LibraryFiles::page, terms, owner, limit));
    }

    public List<Page> read(UUID owner, UUID fileId, int first, int count) {
        return tenant.inTenant(owner, sql -> sql.query("""
                select p.file_id, f.name, f.mime, p.page, p.text from app.library_pages p
                join app.library_files f on f.id = p.file_id and f.owner_id = p.owner_id
                where p.owner_id = ? and p.file_id = ? and p.page >= ? and f.status = 'ready'
                order by p.page limit ?
                """, LibraryFiles::page, owner, fileId, first, count));
    }

    public List<DocumentPage> document(UUID owner, UUID fileId, int first) {
        return tenant.inTenant(owner, sql -> sql.query("""
                select file_id, name, mime, page, text, page_count from (
                    select p.file_id, f.name, f.mime, p.page, p.text, f.page_count,
                        sum(octet_length(p.text) + 400) over (order by p.page) as bytes
                    from app.library_pages p join app.library_files f on f.id = p.file_id and f.owner_id = p.owner_id
                    where p.owner_id = ? and p.file_id = ? and p.page >= ? and f.status = 'ready'
                ) pages where bytes <= 90000 order by page
                """, (rs, row) -> new DocumentPage(rs.getObject("file_id", UUID.class), rs.getString("name"),
                        rs.getString("mime"), rs.getInt("page"), rs.getString("text"), rs.getInt("page_count"),
                        rs.getInt("page") < rs.getInt("page_count")), owner, fileId, first));
    }

    public Optional<Job> claim() {
        return jdbc.query("select * from app.claim_library_file()", (rs, row) -> new Job(
                rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getInt("attempt")))
                .stream().findFirst();
    }

    public void complete(Job job, Parsed parsed) {
        tenant.inTenant(job.owner(), sql -> {
            int changed = sql.update("""
                    update app.library_files set status = 'ready', page_count = ?, warning = ?, preview_pdf = ?
                    where owner_id = ? and id = ? and attempt = ? and status = 'processing'
                    """, parsed.pages().size(), parsed.warning(), parsed.previewPdf(), job.owner(), job.id(), job.attempt());
            if (changed == 0) return null;
            for (int i = 0; i < parsed.pages().size(); i++) {
                sql.update("insert into app.library_pages(file_id, owner_id, page, text) values (?, ?, ?, ?)",
                        job.id(), job.owner(), i + 1, parsed.pages().get(i));
            }
            return null;
        });
    }

    public void failure(Job job, String warning, boolean retry) {
        tenant.inTenant(job.owner(), sql -> sql.update("""
                update app.library_files set status = ?, warning = ?, next_attempt = now() + interval '10 seconds'
                where owner_id = ? and id = ? and attempt = ? and status = 'processing'
                """, retry ? "pending" : "failed", warning, job.owner(), job.id(), job.attempt()));
    }

    private static File file(ResultSet rs, int row) throws SQLException {
        return new File(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("mime"),
                rs.getInt("size"), rs.getString("status"), rs.getInt("page_count"), rs.getString("warning"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("folder_id", UUID.class));
    }

    private static Page page(ResultSet rs, int row) throws SQLException {
        return new Page(rs.getObject("file_id", UUID.class), rs.getString("name"), rs.getString("mime"),
                rs.getInt("page"), rs.getString("text"));
    }
}
