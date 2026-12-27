package dev.releaselens.access;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import dev.releaselens.PageResponse;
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
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('ADMIN')")
class UserController {
    private final UserService users;
    private final SessionService sessions;

    UserController(UserService users, SessionService sessions) {
        this.users = users;
        this.sessions = sessions;
    }

    record CreateUserRequest(
            @NotBlank @Pattern(regexp = UserService.USERNAME_PATTERN) String username,
            @NotBlank @Size(min = 12, max = 128) String password,
            @NotNull Role role) {
    }

    record UpdateRoleRequest(@NotNull Role role) {
    }

    record UpdateStatusRequest(@NotNull Boolean enabled) {
    }

    @PostMapping
    ResponseEntity<UserService.UserView> create(@Valid @RequestBody CreateUserRequest request) {
        UserService.UserView created = users.createUser(request.username(), request.password(), request.role());
        return ResponseEntity.created(URI.create("/api/v1/users/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @GetMapping
    ResponseEntity<List<UserService.UserView>> list(
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(users.listUsers(limit + 1, offset), limit);
    }

    @PatchMapping("/{userId}/role")
    UserService.UserView updateRole(
            @PathVariable UUID userId,
            @Valid @RequestBody UpdateRoleRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        if (userId.equals(caller.userId()) && request.role() != Role.ADMIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Administrators cannot demote themselves");
        }
        return users.updateRole(userId, request.role());
    }

    @PatchMapping("/{userId}/status")
    UserService.UserView updateStatus(
            @PathVariable UUID userId,
            @Valid @RequestBody UpdateStatusRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        if (userId.equals(caller.userId()) && !request.enabled()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Administrators cannot disable themselves");
        }
        UserService.UserView updated = users.setEnabled(userId, request.enabled());
        if (!request.enabled()) {
            sessions.revokeAllForUser(userId);
        }
        return updated;
    }

    @DeleteMapping("/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable UUID userId, @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        if (userId.equals(caller.userId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Administrators cannot delete themselves");
        }
        users.deleteUser(userId);
    }
}
