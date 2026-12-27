package dev.releaselens.access;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private final UserService users;
    private final SessionService sessions;

    AuthController(UserService users, SessionService sessions) {
        this.users = users;
        this.sessions = sessions;
    }

    record BootstrapStatus(boolean initialized) {
    }

    record Credentials(
            @NotBlank @Pattern(regexp = UserService.USERNAME_PATTERN) String username,
            @NotBlank @Size(min = 12, max = 128) String password) {
    }

    record LoginRequest(
            @NotBlank @Size(max = 64) String username,
            @NotBlank @Size(max = 128) String password) {
    }

    record PasswordChangeRequest(
            @NotBlank @Size(max = 128) String currentPassword,
            @NotBlank @Size(min = 12, max = 128) String newPassword) {
    }

    record AuthProfile(String username, Role role, String authMethod) {
    }

    @GetMapping("/bootstrap-status")
    BootstrapStatus bootstrapStatus() {
        return new BootstrapStatus(users.hasUsers());
    }

    @PostMapping("/bootstrap")
    ResponseEntity<AuthProfile> bootstrap(@Valid @RequestBody Credentials request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        UserService.UserView created = users.bootstrapFirstAdmin(request.username(), request.password());
        return issueSessionResponse(created, httpRequest, httpResponse, HttpStatus.CREATED);
    }

    @PostMapping("/login")
    ResponseEntity<AuthProfile> login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        UserService.UserView user = users.authenticate(request.username(), request.password())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid username or password"));
        return issueSessionResponse(user, httpRequest, httpResponse, HttpStatus.OK);
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        String rawSession = sessions.extractSessionCookie(httpRequest);
        if (rawSession != null) {
            sessions.revokeSession(rawSession);
        }
        httpResponse.addHeader(HttpHeaders.SET_COOKIE,
                sessions.buildSessionCookie("", httpRequest, 0).toString());
        httpResponse.addHeader(HttpHeaders.SET_COOKIE,
                sessions.buildCsrfCookie("", httpRequest, 0).toString());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/me")
    ResponseEntity<AuthProfile> me(@AuthenticationPrincipal AuthenticatedPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new AuthProfile(principal.username(), principal.role(), principal.authMethod()));
    }

    @PutMapping("/password")
    ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @Valid @RequestBody PasswordChangeRequest request) {
        if (principal.userId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Password change is only supported for user accounts");
        }
        users.changePassword(principal.userId(), request.currentPassword(), request.newPassword());
        sessions.revokeAllForUser(principal.userId());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<AuthProfile> issueSessionResponse(
            UserService.UserView user,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse,
            HttpStatus status) {
        SessionService.SessionTokens tokens = sessions.createSession(user.id(), httpRequest);
        httpResponse.addHeader(HttpHeaders.SET_COOKIE,
                sessions.buildSessionCookie(tokens.sessionToken(), httpRequest, tokens.ttlSeconds()).toString());
        httpResponse.addHeader(HttpHeaders.SET_COOKIE,
                sessions.buildCsrfCookie(tokens.csrfToken(), httpRequest, tokens.ttlSeconds()).toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(new AuthProfile(user.username(), user.role(), "cookie"));
    }
}
