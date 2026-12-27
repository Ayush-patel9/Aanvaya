package dev.releaselens.access;

import java.util.UUID;

public record AuthenticatedPrincipal(
        UUID userId,
        String username,
        Role role,
        String authMethod) {
}
