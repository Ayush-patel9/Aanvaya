package dev.releaselens.access;

public enum ProjectRole {
    PROJECT_VIEWER(1),
    PROJECT_OPERATOR(2),
    PROJECT_ADMIN(3);

    private final int level;

    ProjectRole(int level) {
        this.level = level;
    }

    public boolean satisfies(ProjectRole required) {
        return this.level >= required.level;
    }
}
