package dev.releaselens.access;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class UserService {
    public static final String USERNAME_PATTERN = "^[a-zA-Z0-9._-]{3,64}$";

    private final JdbcClient jdbc;
    private final Argon2PasswordEncoder passwordEncoder;
    private final String dummyHash;
    private final String bootstrapUsername;
    private final String bootstrapPassword;

    public UserService(
            JdbcClient jdbc,
            Argon2PasswordEncoder passwordEncoder,
            @Value("${releaselens.security.bootstrap-admin-username:}") String bootstrapUsername,
            @Value("${releaselens.security.bootstrap-admin-password:}") String bootstrapPassword) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.dummyHash = passwordEncoder.encode("aanvaya-constant-time-dummy-password");
        this.bootstrapUsername = bootstrapUsername == null ? "" : bootstrapUsername.strip();
        this.bootstrapPassword = bootstrapPassword == null ? "" : bootstrapPassword;
    }

    public record UserView(
            UUID id,
            String username,
            Role role,
            boolean enabled,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    private record UserAuthRow(UUID id, String username, String passwordHash, Role role, boolean enabled) {
    }

    @EventListener(ApplicationReadyEvent.class)
    void bootstrapAdminIfConfigured() {
        if (bootstrapUsername.isBlank() || bootstrapPassword.isBlank()) {
            return;
        }
        if (hasUsers()) {
            return;
        }
        validatePasswordStrength(bootstrapPassword);
        createUserInternal(bootstrapUsername, bootstrapPassword, Role.ADMIN);
    }

    public boolean hasUsers() {
        Long count = jdbc.sql("SELECT COUNT(*) FROM users").query(Long.class).single();
        return count != null && count > 0;
    }

    public UserView bootstrapFirstAdmin(String username, String password) {
        if (hasUsers()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Initial administrator already exists");
        }
        validatePasswordStrength(password);
        return createUserInternal(username, password, Role.ADMIN);
    }

    public Optional<UserView> authenticate(String username, String rawPassword) {
        if (username == null || rawPassword == null) {
            return Optional.empty();
        }
        Optional<UserAuthRow> row = jdbc.sql("""
                SELECT id, username, password_hash, role, enabled
                FROM users
                WHERE username = :username
                """)
                .param("username", username.strip())
                .query(UserAuthRow.class)
                .optional();

        if (row.isEmpty()) {
            // Perform dummy Argon2id verification to mitigate timing-based username enumeration.
            passwordEncoder.matches(rawPassword, dummyHash);
            return Optional.empty();
        }

        UserAuthRow user = row.get();
        if (!passwordEncoder.matches(rawPassword, user.passwordHash()) || !user.enabled()) {
            return Optional.empty();
        }

        return jdbc.sql("""
                SELECT id, username, role, enabled, created_at, updated_at
                FROM users WHERE id = :id
                """)
                .param("id", user.id())
                .query(UserView.class)
                .optional();
    }

    public UserView createUser(String username, String rawPassword, Role role) {
        validatePasswordStrength(rawPassword);
        return createUserInternal(username, rawPassword, role);
    }

    private UserView createUserInternal(String username, String rawPassword, Role role) {
        String hash = passwordEncoder.encode(rawPassword);
        return jdbc.sql("""
                INSERT INTO users (username, password_hash, role)
                VALUES (:username, :passwordHash, :role)
                ON CONFLICT (username) DO NOTHING
                RETURNING id, username, role, enabled, created_at, updated_at
                """)
                .param("username", username.strip())
                .param("passwordHash", hash)
                .param("role", role.name())
                .query(UserView.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Username already exists"));
    }

    public List<UserView> listUsers(int limit, int offset) {
        return jdbc.sql("""
                SELECT id, username, role, enabled, created_at, updated_at
                FROM users
                ORDER BY username
                LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(UserView.class)
                .list();
    }

    public UserView updateRole(UUID userId, Role role) {
        return jdbc.sql("""
                UPDATE users
                SET role = :role, updated_at = now()
                WHERE id = :id
                RETURNING id, username, role, enabled, created_at, updated_at
                """)
                .param("id", userId)
                .param("role", role.name())
                .query(UserView.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
    }

    public UserView setEnabled(UUID userId, boolean enabled) {
        return jdbc.sql("""
                UPDATE users
                SET enabled = :enabled, updated_at = now()
                WHERE id = :id
                RETURNING id, username, role, enabled, created_at, updated_at
                """)
                .param("id", userId)
                .param("enabled", enabled)
                .query(UserView.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
    }

    public void changePassword(UUID userId, String currentPassword, String newPassword) {
        validatePasswordStrength(newPassword);
        UserAuthRow user = jdbc.sql("""
                SELECT id, username, password_hash, role, enabled
                FROM users WHERE id = :id
                """)
                .param("id", userId)
                .query(UserAuthRow.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        if (!passwordEncoder.matches(currentPassword, user.passwordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Current password is incorrect");
        }

        String newHash = passwordEncoder.encode(newPassword);
        jdbc.sql("""
                UPDATE users
                SET password_hash = :passwordHash, updated_at = now()
                WHERE id = :id
                """)
                .param("id", userId)
                .param("passwordHash", newHash)
                .update();
    }

    public void deleteUser(UUID userId) {
        int deleted = jdbc.sql("DELETE FROM users WHERE id = :id")
                .param("id", userId)
                .update();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        }
    }

    private static void validatePasswordStrength(String password) {
        if (password == null || password.isBlank() || password.length() < 12 || password.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Password must be between 12 and 128 characters");
        }
    }
}
