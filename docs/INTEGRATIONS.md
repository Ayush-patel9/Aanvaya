# GitHub and observability

Aanvaya accepts successful releases from a GitHub Actions job or GitHub's native deployment status webhook. Use one reporting path for a given rollout so its history contains one record.

## Credentials

| Credential | Where it is used |
| --- | --- |
| `RELEASELENS_ADMIN_TOKEN` | Bearer token for catalog, release history, and webhook configuration |
| Project ingestion token | GitHub Actions secret for submitting releases to one registered project |
| Project webhook secret | GitHub repository webhook setting used to sign delivery bodies |
| `RELEASELENS_GITHUB_WEBHOOK_KEY` | Server key for deriving project webhook secrets from stored rotation nonces |
| `RELEASELENS_METRICS_TOKEN` | Separate bearer token for the Prometheus scrape endpoint |

The admin, metrics, and webhook configuration keys use 64 lowercase hexadecimal characters. If you created `.env` before these integrations were added, generate values for the new keys with separate runs of `openssl rand -hex 32`. Keep the webhook key stable across server restarts. Replacing it requires reconfiguring the secrets in GitHub. Keep HTTPS at the ingress for GitHub deliveries and Actions requests.

## GitHub Actions

[Backend CI](../.github/workflows/backend.yml) builds the Java 21 backend for pull requests and pushes to `main`. Call the [release reporting workflow](../.github/workflows/report-deployment.yml) after your deployment job succeeds. Register the caller repository, service, and environment in Aanvaya, then store the project ingestion token as the caller repository secret `RELEASELENS_INGESTION_TOKEN`.

Add a job like this under `jobs` in the caller workflow. The existing `deploy` job should expose the rollout values as outputs from the successful deployment.

```yaml
report-release:
  needs: deploy
  uses: Ayush-patel9/Aanvaya/.github/workflows/report-deployment.yml@main
  with:
    base_url: ${{ vars.RELEASELENS_BASE_URL }}
    project_id: ${{ vars.RELEASELENS_PROJECT_ID }}
    service_key: ${{ vars.RELEASELENS_SERVICE_KEY }}
    environment_key: ${{ needs.deploy.outputs.environment }}
    rollout_id: ${{ needs.deploy.outputs.rollout_id }}
    version: ${{ needs.deploy.outputs.version }}
    commit_sha: ${{ needs.deploy.outputs.commit_sha }}
    deployed_at: ${{ needs.deploy.outputs.deployed_at }}
  secrets:
    ingestion_token: ${{ secrets.RELEASELENS_INGESTION_TOKEN }}
```

The API URL must be reachable from the runner over HTTPS. Keep the rollout ID and metadata stable if the reporting job is retried. Use the full commit SHA from the deployed artifact.

## Native GitHub deployment webhooks

1. Register the GitHub repository, its target service, and its environments in Aanvaya. GitHub's deployment status environment must match a registered key exactly.
2. Get the repository's numeric ID with `gh api "repos/$GITHUB_REPOSITORY" --jq .id`, where `GITHUB_REPOSITORY` contains the registered `owner/name`.
3. As an administrator, send `POST /api/v1/projects/{projectId}/github-webhook` with JSON fields `repositoryId` (number) and `serviceKey` (string). Save the returned `secret` and `path`.
4. In the GitHub repository's webhook settings, set the payload URL to your HTTPS API base URL plus the returned path. Use `application/json`, enter the returned secret, and subscribe to **Deployment statuses**.

Each webhook configuration binds one repository and one Aanvaya service to the project. Aanvaya accepts bodies up to 1 MiB, verifies the signature over the raw request body, and checks the repository name and numeric ID for deployment statuses. It uses the GitHub deployment ID as the rollout identity and the first received success status's creation timestamp as the rollout time. The full commit SHA is recorded as the version because a deployment status does not supply a Aanvaya version. Valid ping, non-success statuses, and recorded or replayed successes return HTTP `204`. GitHub can redeliver a failed request after you correct its cause.

Repeat the admin configuration request to rotate the webhook secret. Update GitHub immediately with the replacement.

See [GitHub webhook signature validation](https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries), [deployment status payloads](https://docs.github.com/en/webhooks/webhook-events-and-payloads#deployment_status), and [reusing GitHub Actions workflows](https://docs.github.com/en/actions/how-tos/reuse-automations/reuse-workflows).

## Local telemetry

Set the metrics token in `.env` and start the stack from the repository root.

```sh
docker compose -f compose.yaml -f compose.observability.yaml up -d --build
```

The stack runs PostgreSQL, the API, the OpenTelemetry Collector, Tempo, Prometheus, and Grafana. The API, OTLP HTTP receiver, and Prometheus bind to loopback on ports 8080, 4318, and 9090 by default. Set `RELEASELENS_PORT`, `OTLP_HTTP_PORT`, `PROMETHEUS_PORT`, or `POSTGRES_PORT` if a port is occupied. Compose stores its PostgreSQL, Tempo, and Prometheus data in named volumes.

- Prometheus scrapes authenticated API metrics and metrics exported by the Collector. Open [Prometheus targets](http://127.0.0.1:9090/targets) and query `up{job="releaselens-api"}` or `http_server_requests_seconds_count`.
- The API exports sampled traces using OTLP over HTTP. The Collector forwards traces to Tempo on the Compose network.
- Monitored local applications can send OTLP metrics and traces with `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf` and `OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:4318`. Set their Aanvaya project ID, service name, version, and deployment environment so telemetry can be tied to releases later.

Grafana runs at [localhost:3000](http://localhost:3000) with Tempo and Prometheus already provisioned. Set `GRAFANA_PORT` to change the port and `GRAFANA_ADMIN_PASSWORD` before the first start to set the initial password for `admin`. The local default is `admin`. Open Explore, choose **Aanvaya Tempo**, and search by a trace ID from the investigation. [Tempo data source provisioning](https://grafana.com/docs/grafana/latest/datasources/tempo/configure-tempo-data-source/provision/)

For a native API process, set `RELEASELENS_METRICS_TOKEN` before starting it. To send its traces to an existing OTLP receiver, set `RELEASELENS_OTLP_ENABLED=true` and `RELEASELENS_OTLP_TRACES_ENDPOINT` to the full HTTP traces URL, including `/v1/traces`. The native default sampling rate is 10 percent. The local Compose stack samples every request by default.

See [Spring Boot tracing](https://docs.spring.io/spring-boot/4.1/reference/actuator/tracing.html) and [Collector configuration](https://opentelemetry.io/docs/collector/configuration/).

## Brotli at the HTTP edge

Add `compose.edge.yaml` after the stack overlays to put Envoy between clients and Spring Boot. It publishes the same `RELEASELENS_PORT` on loopback and keeps the API on the Compose network. If you use the pipeline or AI overlays, include those before the edge overlay.

```sh
docker compose -f compose.yaml -f compose.observability.yaml -f compose.edge.yaml up -d --build
```

Envoy negotiates Brotli when a client sends `Accept-Encoding: br` and the GET response has a compressible content type. Other clients can use the identity response. The proxy skips small fixed-length responses, WebP assets, and write responses such as newly issued credentials. Put the public HTTPS ingress in front of this loopback listener for GitHub deliveries. [Envoy HTTP compression](https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_filters/compressor_filter.html)

## End-to-end live deployment validation

To validate [Issue #1](https://github.com/Ayush-patel9/Aanvaya/issues/1) against a real GitHub deployment:

1. Expose the API behind a reachable HTTPS endpoint (for example, your TLS ingress or tunnel in front of `compose.edge.yaml`).
2. Store `RELEASELENS_INGESTION_TOKEN` as a repository secret and call `.github/workflows/report-deployment.yml` with your HTTPS `base_url`, `project_id`, `service_key`, `environment_key`, `rollout_id`, `version`, `commit_sha`, and `deployed_at`.
3. After the workflow completes, run the validation helper to confirm attribute alignment across the release record, telemetry, and Tempo trace evidence and generate Markdown links for Issue #1:

```sh
python3 scripts/validate-live-deployment.py \
  --base-url https://aanvaya.example.com \
  --project-id "$PROJECT_ID" \
  --token "$RELEASELENS_ADMIN_TOKEN" \
  --service-key checkout \
  --environment-key production \
  --version v1.2.3
```
