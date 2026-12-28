CREATE TABLE project_memberships (
    project_id uuid NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role varchar(24) NOT NULL CHECK (role IN ('PROJECT_VIEWER', 'PROJECT_OPERATOR', 'PROJECT_ADMIN')),
    granted_by varchar(64),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, user_id)
);

CREATE INDEX project_memberships_user_idx ON project_memberships (user_id, project_id);
