package com.notesagent.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.notesagent.auth.AccountModelKeys;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/account/deepseek")
public class AccountModelController {
    public record Input(@NotNull @Pattern(regexp = "[a-zA-Z0-9._:/+~-]{1,128}") String model,
                        @Pattern(regexp = "https?://[a-zA-Z0-9.:/_~-]{1,240}") String baseUrl,
                        @Pattern(regexp = "|none|minimal|light|low|medium|high|xhigh|max") String effort,
                        @NotNull Boolean enabled,
                        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                        @Pattern(regexp = "(?:[A-Za-z0-9._~-]{8,256})?") String apiKey) {
        @Override public String toString() { return "AccountModelInput[model=" + model + ", enabled=" + enabled + "]"; }
    }

    private final AccountModelKeys keys;

    public AccountModelController(AccountModelKeys keys) { this.keys = keys; }

    @GetMapping
    public ResponseEntity<AccountModelKeys.Status> status() {
        return noStore(keys.status(TenantContext.require()));
    }

    @PutMapping
    public ResponseEntity<AccountModelKeys.Status> save(@RequestBody @Valid Input input) {
        return noStore(keys.save(TenantContext.require(), input.model(), input.enabled(), input.apiKey(), input.baseUrl(), input.effort()));
    }

    @DeleteMapping
    public ResponseEntity<AccountModelKeys.Status> delete() {
        return noStore(keys.delete(TenantContext.require()));
    }

    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> test(@RequestBody(required=false) @Valid Input input) {
        var models=keys.test(TenantContext.require(),input==null ? null : input.baseUrl(),input==null ? null : input.apiKey());
        return noStore(Map.of("ok",true,"models",models));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
