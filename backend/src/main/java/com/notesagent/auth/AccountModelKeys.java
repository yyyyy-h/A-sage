package com.notesagent.auth;

import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

@Service
public class AccountModelKeys {
    public static final String BASE_URL = "https://api.deepseek.com";
    private static final String DEFAULT_MODEL = "deepseek-flash";
    private static final int NONCE_BYTES = 12;
    private final TenantAwareJdbc db;
    private final SecretKeySpec encryptionKey;
    private final String gatewayToken;
    private final SecureRandom random = new SecureRandom();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    private static final String LOCAL = "http://127.0.0.1:8317/v1";
    @Value("${ACCOUNT_MODEL_ENDPOINTS:}")
    private String endpoints = "";

    public record Route(String baseUrl, String model, String effort) {}
    public record Status(boolean available, boolean configured, boolean enabled, String model, String baseUrl, String effort, java.util.List<Route> routes) {}
    private record Stored(byte[] encrypted, String model, boolean enabled, String baseUrl, String effort) {}

    public AccountModelKeys(TenantAwareJdbc db, @Value("${ACCOUNT_KEY_ENCRYPTION_KEY:}") String encryptionKey,
                            @Value("${TEACHING_SCENE_TOKEN:}") String gatewayToken) {
        this.db = db;
        this.gatewayToken = gatewayToken;
        if (!encryptionKey.isBlank() && !encryptionKey.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("ACCOUNT_KEY_ENCRYPTION_KEY 必须是 64 位十六进制字符");
        }
        this.encryptionKey = encryptionKey.isBlank() ? null : new SecretKeySpec(HexFormat.of().parseHex(encryptionKey), "AES");
    }

    public Status status(UUID owner) {
        return db.readInTenant(owner, sql -> {
            var routes = sql.query("select base_url,model,effort from app.account_deepseek_keys where owner_id=? order by selected desc,base_url",
                    (rs,i)->new Route(rs.getString(1),rs.getString(2),rs.getString(3)),owner);
            if (routes.isEmpty()) return new Status(available(),false,false,DEFAULT_MODEL,BASE_URL,"",routes);
            var current=routes.getFirst();
            boolean enabled=Boolean.TRUE.equals(sql.queryForObject(
                    "select bool_or(selected and enabled) from app.account_deepseek_keys where owner_id=?",Boolean.class,owner));
            return new Status(available(),true,enabled,current.model(),current.baseUrl(),current.effort(),routes);
        });
    }

    private String target(String url) {
        if (LOCAL.equals(url)) return java.nio.file.Files.exists(java.nio.file.Path.of("/.dockerenv"))
                ? "http://host.docker.internal:8317/v1" : LOCAL;
        if (BASE_URL.equals(url) || "https://api.openai.com/v1".equals(url)
                || Arrays.stream(endpoints.split(",")).map(String::strip).anyMatch(url::equals)) return url;
        throw new ApiException(400,"MODEL_ENDPOINT","服务地址未获授权，请在 ACCOUNT_MODEL_ENDPOINTS 中添加该地址。");
    }

    public Status save(UUID owner, String model, boolean enabled, String apiKey) {
        return save(owner,model,enabled,apiKey,BASE_URL,"");
    }

    public Status save(UUID owner,String model,boolean enabled,String apiKey,String baseUrl,String effort) {
        requireAvailable();
        String url=baseUrl==null ? BASE_URL : baseUrl.replaceAll("/+$","");
        target(url);
        if (BASE_URL.equals(url) && !model.matches("deepseek-flash|deepseek-v4-pro"))
            throw new ApiException(400,"MODEL_INVALID","请选择有效的 DeepSeek 模型");
        String level=effort==null || BASE_URL.equals(url) ? "" : effort;
        db.inTenant(owner,sql->{
            sql.queryForList("select pg_advisory_xact_lock(hashtextextended(?::text,72))",owner);
            sql.update("update app.account_deepseek_keys set selected=false, enabled=false where owner_id=? and selected",owner);
            if (apiKey==null || apiKey.isEmpty()) {
                if (sql.update("""
                        update app.account_deepseek_keys set model=?,enabled=?,effort=?,selected=true
                        where owner_id=? and base_url=?
                        """,model,enabled,level,owner,url)==0)
                    throw new ApiException(400,"ACCOUNT_KEY_REQUIRED","请填写该服务的 API Key");
            } else {
                sql.update("""
                        insert into app.account_deepseek_keys(owner_id,encrypted_key,model,enabled,base_url,effort)
                        values (?,?,?,?,?,?) on conflict(owner_id,base_url) do update set
                        encrypted_key=excluded.encrypted_key,model=excluded.model,enabled=excluded.enabled,
                        effort=excluded.effort,selected=true
                        """,owner,encrypt(owner,apiKey),model,enabled,url,level);
            }
            return true;
        });
        return status(owner);
    }

    public Status delete(UUID owner) {
        db.inTenant(owner,sql->sql.update("""
                delete from app.account_deepseek_keys where owner_id=? and base_url=(
                    select base_url from app.account_deepseek_keys where owner_id=? order by selected desc,base_url limit 1)
                """,owner,owner));
        return status(owner);
    }

    public java.util.List<String> test(UUID owner,String address,String apiKey) {
        requireAvailable();
        String url=address==null ? status(owner).baseUrl() : address.replaceAll("/+$","");
        String endpoint=target(url);
        String key=apiKey;
        if (key==null || key.isEmpty()) {
            var encrypted=db.readInTenant(owner,sql->sql.query(
                    "select encrypted_key from app.account_deepseek_keys where owner_id=? and base_url=?",
                    (r,i)->r.getBytes(1),owner,url).stream().findFirst());
            key=decrypt(owner,encrypted.orElseThrow(()->new ApiException(400,"ACCOUNT_KEY_REQUIRED","请填写该服务的 API Key")));
        }
        try {
            var request = HttpRequest.newBuilder(URI.create(endpoint + "/models")).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + key).GET().build();
            var response = http.send(request,HttpResponse.BodyHandlers.ofByteArray());
            int status=response.statusCode();
            if (status==401 || status==403) throw new ApiException(422,"ACCOUNT_KEY_REJECTED","服务未接受此密钥");
            if (status!=200 || response.body().length>1048576) throw testUnavailable();
            var root=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
            if (root==null || !root.path("data").isArray()) throw testUnavailable();
            var ids=new java.util.LinkedHashSet<String>();
            for (var item:root.path("data")) {
                String id=item.path("id").asText("");
                if (id.matches("[a-zA-Z0-9._:/+~-]{1,128}")) ids.add(id);
            }
            return java.util.List.copyOf(ids);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw testUnavailable();
        } catch (java.io.IOException error) {
            throw testUnavailable();
        }

    }

    public void forward(HttpHeaders headers, UUID owner) {
        var stored = read(owner).filter(Stored::enabled).orElseThrow(() -> new ApiException(403,
                "ACCOUNT_KEY_REQUIRED", "请在用户中心保存并启用自己的 DeepSeek API Key 后重试。"));
        requireAvailable();
        if (!BASE_URL.equals(stored.baseUrl())) {
            headers.set("X-Account-Base-Url",target(stored.baseUrl()));
            if (!stored.effort().isEmpty()) headers.set("X-Account-Effort",stored.effort());
        }
        headers.setBearerAuth(gatewayToken);
        headers.set("X-Owner-Id", owner.toString());
        headers.set("X-Account-DeepSeek-Key", decrypt(owner, stored.encrypted()));
        headers.set("X-Account-DeepSeek-Model", stored.model());
    }

    public void forwardForGraphCleanup(HttpHeaders headers, UUID owner) {
        try {
            forward(headers, owner);
        } catch (ApiException error) {
            if (!"ACCOUNT_KEY_REQUIRED".equals(error.code())) throw error;
        }
    }

    private Optional<Stored> read(UUID owner) {
        return db.inTenant(owner, sql -> sql.query("""
                select encrypted_key,model,enabled,base_url,effort from app.account_deepseek_keys where owner_id = ? and selected
                """, (rs, i) -> new Stored(rs.getBytes("encrypted_key"), rs.getString("model"),
                rs.getBoolean("enabled"),rs.getString("base_url"),rs.getString("effort")), owner).stream().findFirst());
    }

    private byte[] encrypt(UUID owner, String value) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, owner, nonce, value.getBytes(StandardCharsets.US_ASCII));
        return ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
    }

    private String decrypt(UUID owner, byte[] value) {
        return new String(crypt(Cipher.DECRYPT_MODE, owner, Arrays.copyOf(value, NONCE_BYTES),
                Arrays.copyOfRange(value, NONCE_BYTES, value.length)), StandardCharsets.US_ASCII);
    }

    private byte[] crypt(int mode, UUID owner, byte[] nonce, byte[] value) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, encryptionKey, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(owner.toString().getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException error) {
            throw new ApiException(503, "ACCOUNT_KEY_UNAVAILABLE", "账户密钥暂时不可用");
        }
    }

    private boolean available() { return encryptionKey != null && !gatewayToken.isBlank(); }

    private void requireAvailable() {
        if (!available()) throw new ApiException(503, "ACCOUNT_KEY_DISABLED", "服务器尚未启用自带密钥");
    }

    private static ApiException testUnavailable() {
        return new ApiException(503, "ACCOUNT_KEY_TEST_FAILED", "暂时无法连接模型服务，请稍后重试");
    }
}
