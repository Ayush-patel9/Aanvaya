# Security Guide

Aanvaya uses defense-in-depth across authentication, authorization, input validation, rate limiting, session cookies, and HTTP security headers. Core implementation lives in `backend/src/main/java/dev/releaselens/access/`.

## 1. Argon2id Password Authentication

User accounts are stored in the `users` table (`V12__security_users_api_keys_sessions.sql`) with a database constraint requiring `$argon2id$` PHC hashes.

- **Encoder**: `Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` (backed by BouncyCastle `bcprov-jdk18on`).
- **Password policy**: 12 to 128 characters, validated on bootstrap, user creation, and password rotation.
- **Timing protection**: Unknown usernames execute a dummy Argon2id verification to mitigate timing-based username enumeration.
- **Initial admin setup**:
  - Either set `RELEASELENS_ADMIN_USERNAME` and `RELEASELENS_ADMIN_PASSWORD` on startup (seeded only when the `users` table is empty), or
  - Use the one-time `POST /api/v1/auth/bootstrap` endpoint (or the console's first-run form). Once any user exists, bootstrap returns `409 Conflict`.

### Auth Endpoints

| Endpoint | Access | Behavior |
| --- | --- | --- |
| `GET /api/v1/auth/bootstrap-status` | Public | Returns `{ "initialized": boolean }` |
| `POST /api/v1/auth/bootstrap` | Public (only when empty) | Creates initial `ADMIN` user and starts a secure session |
| `POST /api/v1/auth/login` | Public | Verifies Argon2id password and sets session + CSRF cookies |
| `POST /api/v1/auth/logout` | Authenticated | Revokes server-side session and clears cookies |
| `GET /api/v1/auth/me` | Authenticated | Returns `{ username, role, authMethod }` |
| `PUT /api/v1/auth/password` | Authenticated (user accounts) | Verifies current password, updates Argon2id hash, revokes active sessions |

## 2. Server-Managed API Keys

API keys use the format `anv_<64 lowercase hex chars>` (256 bits of entropy). The server stores only the display prefix (`key_prefix`) and SHA-256 digest (`key_digest`) in `api_keys`.

- Send keys using either `Authorization: Bearer anv_...` or `X-API-Key: anv_...`.
- The plaintext secret is returned **once** on creation with `Cache-Control: no-store`.
- Keys support optional expiration (`expiresInDays`, 1–365) and immediate revocation (`DELETE /api/v1/api-keys/{keyId}`).
- **Privilege escalation guard**: Users can only create keys with a role equal to or lower than their own (`OPERATOR` cannot mint an `ADMIN` key).
- Legacy static tokens (`RELEASELENS_ADMIN_TOKEN`, `RELEASELENS_METRICS_TOKEN`) remain supported for automation and Prometheus scraping.

## 3. Role-Based Access Control (RBAC)

Spring Security enforces route-level rules in `ApiSecurity.java` alongside `@EnableMethodSecurity` (`@PreAuthorize`):

| Capability | `ADMIN` | `OPERATOR` | `VIEWER` | `METRICS` |
| --- | :---: | :---: | :---: | :---: |
| User management (`/api/v1/users/**`) | Yes | No | No | No |
| Create projects, services, environments; rotate ingestion tokens | Yes | No | No | No |
| Trigger briefs, GitHub issues, reviews, jobs, rollback policies | Yes | Yes | No | No |
| Read projects, deployments, investigations, status (`GET /api/v1/**`) | Yes | Yes | Yes | No |
| Manage own API keys (`/api/v1/api-keys/**`) | All keys | Own keys (`<= OPERATOR`) | Own keys (`VIEWER`) | No |
| Scrape Prometheus metrics (`/actuator/prometheus`) | No | No | No | Yes |

### Project-Scoped Access (`V15__project_access_memberships.sql`)

Non-`ADMIN` users are isolated per project via `project_memberships` and enforced by `ProjectAccessFilter` on `/api/v1/projects/{projectId}/**` and `/api/v1/knowledge/**?projectId=...`:

- **`PROJECT_VIEWER`**: Read deployments, investigations, evaluations, dependencies, knowledge, and rollback history.
- **`PROJECT_OPERATOR`**: All viewer reads plus outbox backfill, briefs, GitHub issues, evaluation reviews, and rollback evaluation/policies.
- **`PROJECT_ADMIN`**: All operator actions plus integration settings (GitHub webhooks, regression rules, ingestion token rotation, service/environment registration, and project membership management via `/api/v1/projects/{projectId}/members`).

Global `ADMIN` users retain cross-project access. `GET /api/v1/projects` automatically filters results to assigned projects for non-`ADMIN` users.

## 4. SQL Injection Protection

- Every database query in the API and pipeline workers uses Spring `JdbcClient` with bound named parameters (`:param`) — no string concatenation into SQL.
- Deployment search (`?q=...`) uses PostgreSQL `strpos(lower(...), lower(:query)) > 0` rather than `LIKE`, so `%` and `_` are treated as literal characters.
- All auth, user, API key, job, and rollback DTOs enforce strict Jakarta Bean Validation (`@Pattern`, `@Size`, `@Min`, `@Max`, `@DecimalMin`, `@DecimalMax`).

## 5. Rate Limiting

`RateLimitFilter` enforces fixed-window limits across stateless replicas using an atomic Redis Lua script (`INCR` + `PEXPIRE`), falling back to a bounded in-memory window if Redis is unavailable.

| Tier | Scope | Default Limit | Env Variable |
| --- | --- | --- | --- |
| `auth` | `/api/v1/auth/login`, `/api/v1/auth/bootstrap` | 10 / min per IP | `RELEASELENS_RATE_LIMIT_AUTH_PER_MINUTE` |
| `ingest` | `/api/v1/ingest/**` | 120 / min per IP | `RELEASELENS_RATE_LIMIT_INGEST_PER_MINUTE` |
| `write` | Mutating `/api/v1/**` | 60 / min per user/IP | `RELEASELENS_RATE_LIMIT_WRITE_PER_MINUTE` |
| `read` | Safe `GET /api/v1/**` | 180 / min per user/IP | `RELEASELENS_RATE_LIMIT_READ_PER_MINUTE` |

Every `/api/v1/**` response includes `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `X-RateLimit-Reset`. Throttled requests receive `429 Too Many Requests` with `Retry-After` and an RFC 7807 `ProblemDetail` body.

## 6. Secure Cookies, CSRF & Security Headers

- **Session cookies**: Opaque 256-bit tokens hashed with SHA-256 in `user_sessions`. Issued with `HttpOnly`, `SameSite=Lax`, `Path=/`, and configurable TTL (`RELEASELENS_SESSION_TTL_SECONDS`, default `43200s`).
- **HTTPS hardening**: When HTTPS is detected (or `RELEASELENS_COOKIE_SECURE=true`), cookies gain the `Secure` attribute and `__Host-` prefix (`__Host-aanvaya_session`).
- **CSRF protection**: Cookie-authenticated mutations (`POST`, `PUT`, `PATCH`, `DELETE`) must supply an `X-XSRF-TOKEN` header matching the `XSRF-TOKEN` cookie (constant-time `MessageDigest.isEqual`). Stateless `Bearer` / `X-API-Key` requests are exempt.
- **Security headers**: `Content-Security-Policy`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: strict-origin-when-cross-origin`, and `Permissions-Policy: geolocation=(), microphone=(), camera=()`.

## 7. Production Token Rotation & Secret Handling

Never commit `.env` files, private keys, or live tokens to Git. All examples below use placeholders only.

### Secret Storage Guidance

| Environment | Recommended Storage |
| --- | --- |
| GitHub Actions CI | Repository or environment encrypted secrets (`RELEASELENS_INGESTION_TOKEN`) |
| Docker Compose (single host) | Permission-restricted `.env` (`chmod 600 .env`) or Docker secrets mounted at `/run/secrets/*` |
| Production / Kubernetes | External secret manager (Vault, AWS Secrets Manager, GCP Secret Manager, Azure Key Vault) synced into runtime env/files |
| Operator consoles | Argon2id username/password sessions using `HttpOnly` + `Secure` cookies (never store tokens in `localStorage`) |

Generate 256-bit random tokens with `openssl rand -hex 32`. Never pass credentials in URL query parameters or log them.

### Rotation & Revocation Procedures

1. **Project ingestion token** (used by CI deployment reporting):
   ```sh
   curl -fsS -X POST \
     -H "Authorization: Bearer <ADMIN_TOKEN_OR_PROJECT_ADMIN_KEY>" \
     "https://<AANVAYA_HOST>/api/v1/projects/<PROJECT_ID>/ingestion-token"
   ```
   - Immediately updates `projects.ingestion_token_digest` (the previous token stops working at once).
   - Store the returned replacement in the repository's `RELEASELENS_INGESTION_TOKEN` secret before the next deployment workflow runs.

2. **Server-managed API keys (`anv_...`)** (zero-downtime rotation):
   - Create a replacement key via `POST /api/v1/api-keys` (with the minimum required role and an `expiresInDays` limit, e.g., `90`).
   - Deploy the new key to the consumer service and confirm traffic succeeds.
   - Revoke the old key immediately via `DELETE /api/v1/api-keys/<OLD_KEY_ID>`.

3. **Administrator token (`RELEASELENS_ADMIN_TOKEN`)**:
   - Prefer disabling the static env token once Argon2id `ADMIN` accounts and scoped `anv_...` API keys are active.
   - To rotate the static token: update the secret in your secret manager, perform a rolling restart of all `api` replicas behind Envoy (`compose.scale.yaml`), and verify the old token returns `401 Unauthorized`.

4. **Metrics scrape token (`RELEASELENS_METRICS_TOKEN`)**:
   - Rotate the secret in both the API and Prometheus (`/run/secrets/metrics_token`), ensuring it stays distinct from `RELEASELENS_ADMIN_TOKEN` (enforced at API startup).
   - Reload Prometheus and confirm the `releaselens-api` scrape target stays `UP`.

5. **GitHub webhook signing key (`RELEASELENS_GITHUB_WEBHOOK_KEY`)**:
   - Rotate the project binding via `POST /api/v1/projects/<PROJECT_ID>/github-webhook` and update the webhook secret in GitHub repository settings so deliveries continue passing HMAC verification.

6. **Rollback webhook signing key (`RELEASELENS_ROLLBACK_SIGNING_KEY`)**:
   - Update both the API secret and the receiver's `X-Aanvaya-Signature` verifier during a coordinated rollout.

7. **User passwords & compromised sessions**:
   - Users rotate their own password via `PUT /api/v1/auth/password`, which automatically revokes all existing sessions for that user.
   - Administrators can immediately disable a compromised account via `PATCH /api/v1/users/<USER_ID>/status` (`{"enabled": false}`), which revokes all active sessions.

### Incident Checklist for a Leaked Secret

1. Revoke or rotate the affected credential immediately using the steps above.
2. Check structured API logs (`X-Request-Id`, `principal`, `httpMethod`, `httpPath`) for unauthorized usage.
3. Audit `api_keys` (`last_used_at`), `rollback_events`, and recent `deployments` for unexpected mutations.
4. Rotate any downstream secrets that may have been exposed in the same environment.
