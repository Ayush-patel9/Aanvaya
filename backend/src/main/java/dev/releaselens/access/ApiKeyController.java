package dev.releaselens.access;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/api-keys")
class ApiKeyController {
    private final ApiKeyService apiKeys;

    ApiKeyController(ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    record CreateApiKeyRequest(
            @NotBlank @Size(max = 100) @Pattern(regexp = "[^\\p{Cntrl}]+") String name,
            @NotNull Role role,
            @Min(1) @Max(365) Integer expiresInDays) {
    }

    @PostMapping
    ResponseEntity<ApiKeyService.CreatedApiKey> create(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @Valid @RequestBody CreateApiKeyRequest request) {
        ApiKeyService.CreatedApiKey created = apiKeys.create(
                principal, request.name(), request.role(), request.expiresInDays());
        return ResponseEntity.created(URI.create("/api/v1/api-keys/" + created.key().id()))
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @GetMapping
    ResponseEntity<List<ApiKeyService.ApiKeySummary>> list(@AuthenticationPrincipal AuthenticatedPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(apiKeys.list(principal));
    }

    @DeleteMapping("/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@AuthenticationPrincipal AuthenticatedPrincipal principal, @PathVariable UUID keyId) {
        apiKeys.revoke(principal, keyId);
    }
}
