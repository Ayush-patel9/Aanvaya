package dev.releaselens.access;

public enum Role {
    ADMIN(3),
    OPERATOR(2),
    VIEWER(1);

    private final int level;

    Role(int level) {
        this.level = level;
    }

    public String authority() {
        return "ROLE_" + name();
    }

    public boolean canGrant(Role target) {
        return this.level >= target.level;
    }
}
