import { icon } from './icons.js';

export const pages = {
  overview: ['Overview', 'overview'],
  deployments: ['Deployments', 'deploy'],
  investigations: ['Investigations', 'pulse'],
  dependencies: ['Dependencies', 'graph'],
  evaluation: ['Evaluation', 'review'],
};

export const escape = value => String(value ?? '').replace(/[&<>"']/g, letter =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[letter]);
export const route = (page, id, projectId) => '#/' + page
  + (id ? '/' + encodeURIComponent(id) : '')
  + (projectId ? '?project=' + encodeURIComponent(projectId) : '');
export const num = value => value == null ? '—' : Intl.NumberFormat().format(value);
export const pct = value => value == null ? '—' : `${(value * 100).toFixed(1)}%`;
const millis = value => value == null ? '—' : `${Math.round(value * 1000)} ms`;
const date = value => value ? new Date(value).toLocaleString(undefined,
  { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }) : '—';
const known = {
  REGRESSION_DETECTED: ['Regression', 'bad'], NO_REGRESSION_DETECTED: ['Stable', 'good'],
  INCONCLUSIVE: ['Inconclusive', 'wait'], PENDING: ['Analyzing', 'info'], NOT_QUEUED: ['Not queued', ''],
  COMPLETE: ['Complete', 'good'], PARTIAL: ['Partial evidence', 'wait'], COLLECTED: ['Collected', 'good'],
  UNAVAILABLE: ['Unavailable', 'bad'], HYPOTHESES_FOUND: ['Hypotheses found', 'info'],
  NO_TRACES: ['No traces', ''], NO_DEPENDENCIES_OBSERVED: ['No calls observed', ''],
  INSUFFICIENT_TRACE_EVIDENCE: ['Insufficient trace evidence', 'wait'], NOT_APPLICABLE: ['Not applicable', ''],
  CONFIRMED: ['Confirmed', 'good'], REJECTED: ['Rejected', 'bad'], UNSURE: ['Unsure', 'wait'],
};
function badge(value) {
  const [label, tone] = known[value] ?? [value ? value.toLowerCase().replaceAll('_', ' ') : 'Unknown', ''];
  return `<span class="badge ${tone}">${escape(label)}</span>`;
}
const button = (text, glyph, action, primary = false) =>
  `<button class="btn ${primary ? 'primary' : ''}" type="button" data-action="${action}">${icon(glyph, 15)}${escape(text)}</button>`;
const empty = (title, description = '') =>
  `<div class="empty"><strong>${escape(title)}</strong>${escape(description)}</div>`;
export function skeleton(label, kind = 'rows') {
  return `<div class="skeleton skeleton-${kind}" role="status">
    <span class="sr-only">${escape(label)}</span>
    <div class="skeleton-lines" aria-hidden="true"><i></i><i></i><i></i></div>
  </div>`;
}
const panelHead = (title, note = '', action = '') =>
  `<header class="panel-head"><div><h2>${escape(title)}</h2>${note ? `<p>${escape(note)}</p>` : ''}</div>${action}</header>`;
const heading = (title, support, action = '') =>
  `<div class="heading"><div><h1>${escape(title)}</h1><p>${escape(support)}</p></div>${action}</div>`;
const stat = (label, value, note, glyph, alert = false) =>
  `<article class="stat ${alert ? 'alert' : ''}"><span class="stat-icon">${icon(glyph, 16)}</span><div class="stat-label">${escape(label)}</div><strong>${escape(value)}</strong><small>${escape(note)}</small></article>`;
export const deploymentStatus = (state, deployment) => {
  const summary = state.summaries.get(deployment.id);
  return summary?.regressionStatus ?? summary?.status ?? null;
};
function releaseTable(state, releases) {
  return `<div class="table-scroll"><table><thead><tr><th scope="col">Service</th><th scope="col">Release</th><th scope="col">Environment</th><th scope="col">Investigation</th><th scope="col">Deployed</th><th scope="col"><span class="sr-only">Details</span></th></tr></thead><tbody>
    ${releases.map(deployment => `<tr>
      <td><a class="row-link" href="${route('investigations', deployment.id, state.project?.id)}"><span class="service-icon">${icon('deploy', 15)}</span>${escape(deployment.serviceKey)}</a></td>
      <td class="mono">${escape(deployment.version)} <small>${escape(deployment.commitSha?.slice(0, 7))}</small></td>
      <td><span class="environment">${escape(deployment.environmentKey)}</span></td>
      <td>${badge(deploymentStatus(state, deployment))}</td>
      <td class="muted numeric">${escape(date(deployment.deployedAt))}</td>
      <td><a class="btn ghost icon-btn" href="${route('investigations', deployment.id, state.project?.id)}" aria-label="Inspect ${escape(deployment.version)}">${icon('right', 15)}</a></td></tr>`).join('')}
    </tbody></table></div>`;
}

export function releaseActivity(state) {
  const today = state.activity?.today ? new Date(state.activity.today + 'T00:00:00') : new Date();
  const days = Array.from({ length: state.days }, (_, index) => {
    const date = new Date(today);
    date.setDate(today.getDate() - (state.days - 1 - index));
    date.setHours(0, 0, 0, 0);
    return { date, deployments: 0, regressions: 0 };
  });
  const byDay = new Map(days.map(day => [day.date.toDateString(), day]));
  const totals = { deployments: 0, regressions: 0, investigated: 0, services: new Set() };
  for (const activity of state.activity?.days ?? []) {
    const day = byDay.get(new Date(activity.day + 'T00:00:00').toDateString());
    if (!day) continue;
    day.deployments = activity.deployments;
    day.regressions = activity.regressions;
    totals.deployments += activity.deployments;
    totals.regressions += activity.regressions;
    totals.investigated += activity.investigated;
    for (const service of activity.services) totals.services.add(service);
  }
  const inPeriod = deployment => byDay.has(new Date(deployment.deployedAt).toDateString());
  return { days, totals, recent: state.deployments.filter(inPeriod),
    regressions: (state.activity?.regressions ?? []).filter(inPeriod) };
}

function dailyCounts(days) {
  const dateLabel = new Intl.DateTimeFormat(undefined, { weekday: 'short', month: 'short', day: 'numeric' });
  return `<details class="activity-details"><summary>Daily deployment counts</summary>
    <div class="table-scroll" tabindex="0" role="region" aria-label="Daily counts table"><table>
    <thead><tr><th scope="col">Date</th><th scope="col">Deployments</th><th scope="col">Regressions</th></tr></thead>
    <tbody>${[...days].reverse().map(day => `<tr><th scope="row">${escape(dateLabel.format(day.date))}</th>
      <td>${num(day.deployments)}</td><td>${num(day.regressions)}</td></tr>`).join('')}</tbody></table></div>
    </details>`;
}

export function overview(state) {
  const { days, totals, recent, regressions } = releaseActivity(state);
  const windowSelect = `<label class="inline"><span class="sr-only">Time period</span><select id="period"><option value="7" ${state.days === 7 ? 'selected' : ''}>Last 7 days</option><option value="14" ${state.days === 14 ? 'selected' : ''}>Last 14 days</option><option value="30" ${state.days === 30 ? 'selected' : ''}>Last 30 days</option></select></label>`;
  return `${heading('Release overview', 'Deployments, regressions, and investigation reports for this project.', windowSelect)}
    <section class="stats" aria-label="Release totals">
      ${stat('Deployments', num(totals.deployments), `Last ${state.days} days`, 'deploy')}
      ${stat('Regressions', num(totals.regressions), 'Detected after rollout', 'warning', totals.regressions > 0)}
      ${stat('Investigated', num(totals.investigated), 'Reports with terminal evidence', 'pulse')}
      ${stat('Services deployed', num(totals.services.size), 'Unique services in this period', 'stack')}
    </section>
    <div class="dashboard-grid">
      <section class="panel activity-panel">
        ${panelHead('Deployment activity', 'Daily counts for this period', '<div class="legend"><span><i class="dot deploy-dot"></i> Deployments</span><span><i class="dot regression-dot"></i> Regressions</span></div>')}
        <div class="chart-wrap" aria-hidden="true"><canvas class="chart"></canvas><div class="chart-tooltip"></div></div>
        ${dailyCounts(days)}
      </section>
      <section class="panel attention-panel">${panelHead('Needs attention', '', `<a class="btn ghost" href="${route('investigations', null, state.project?.id)}">${icon('arrow', 16)}<span class="sr-only">Investigations</span></a>`)}
        <div class="signal-list">${regressions.length ? regressions.slice(0, 4).map(d => `<a class="signal" href="${route('investigations', d.id, state.project?.id)}">
          <span class="service-icon alert">${icon('warning', 15)}</span><div><strong>${escape(d.serviceKey)}</strong>
          <small>${escape(d.version)} · ${escape(d.environmentKey)}</small></div>${badge('REGRESSION_DETECTED')}</a>`).join('')
          : empty(totals.deployments ? 'No regressions flagged' : 'No deployments in this period')}</div>
      </section>
    </div>
    <section class="panel">${panelHead('Recent deployments', '', `<a class="btn" href="${route('deployments', null, state.project?.id)}">View deployments ${icon('arrow', 14)}</a>`)}
      ${recent.length ? releaseTable(state, recent.slice(0, 5)) : empty('No recent deployments', 'Successful rollouts appear here once they are reported.')}</section>`;
}

export function deployments(state) {
  const options = (targets, selected, placeholder) => `<option value="">${placeholder}</option>` + targets
    .map(({ key }) => `<option value="${escape(key)}" ${key === selected ? 'selected' : ''}>${escape(key)}</option>`).join('');
  const actions = `<div class="inline deployment-actions">
    ${state.authUser?.role === 'ADMIN' || state.capabilities?.canManageTargets
      ? '<button type="button" class="btn" data-action="register-target">Register target</button>' : ''}
    ${state.services.length && state.environments.length
      ? '<button type="button" class="btn primary" data-action="report-deployment">Report deployment</button>' : ''}
  </div>`;
  return `${heading('Deployments', 'Find a rollout by service, environment, version, or commit.', actions)}
    <section class="panel">
    <div class="toolbar"><label class="filter-field">${icon('search', 17)}<input id="release-filter" class="field" type="search" aria-label="Search deployments" maxlength="150" placeholder="Search deployments" value="${escape(state.filter)}"></label>
      <select id="service-filter" aria-label="Service filter">${options(state.services, state.service, 'All services')}</select>
      <select id="env-filter" aria-label="Environment filter">${options(state.environments, state.environment, 'All environments')}</select></div>
    <div id="release-results" class="results-slot" aria-live="polite" aria-busy="${state.history.loading}">${deploymentResults(state)}</div></section>`;
}
export function deploymentResults(state) {
  const { items, offset, more, loading, error } = state.history;
  if (loading && !items.length) return skeleton('Loading deployments');
  if (error) return `<div class="panel-body"><p class="notice" role="alert">${escape(error)}</p>${button('Retry search', 'refresh', 'history-retry')}</div>`;
  const filtered = state.filter || state.service || state.environment;
  const body = items.length ? releaseTable(state, items)
    : filtered ? `<div class="empty"><strong>No matching deployments</strong><p>Try a different search or filter.</p>
        ${button('Clear filters', 'close', 'history-clear')}</div>`
      : empty('No deployments found', 'Report a successful rollout to start the deployment history.');
  if (!offset && !more) return body;
  return `${body}<div class="table-footer pager">
    <span>${items.length ? `${num(offset + 1)}–${num(offset + items.length)}` : 'No results on this page'}</span>
    <nav class="inline" aria-label="Deployment pages" ${loading ? 'inert' : ''}>${offset ? button('Previous', 'left', 'history-previous') : ''}
      ${more ? button('Next', 'right', 'history-next') : ''}</nav></div>`;
}

export function traceSettings(state, deployment) {
  return { base: state.grafanaUrl, uid: state.tempoDatasourceUid || 'releaselens-tempo',
    startsAt: state.report?.telemetry?.after?.startsAt ?? deployment?.deployedAt,
    endsAt: state.report?.telemetry?.after?.endsAt ?? deployment?.deployedAt };
}

export function faultTraceIds(report) {
  return new Set((report?.rootCauseAnalysis?.candidates ?? []).flatMap(candidate =>
    (candidate.releaseTraceIds ?? []).map(id => id.toLowerCase())));
}

export function sharesFaultTrace(edge, traceIds) {
  return edge.traceIds?.some(id => traceIds.has(id.toLowerCase())) ?? false;
}

function traceExplore({ base, uid, startsAt, endsAt } = {}, id) {
  if (!/^[0-9a-f]{16,32}$/i.test(id)) return '';
  try {
    const url = new URL(base);
    if (!['https:', 'http:'].includes(url.protocol)) return '';
    url.pathname = url.pathname.replace(/\/$/, '') + '/explore';
    const start = Date.parse(startsAt);
    const end = Date.parse(endsAt);
    const range = Number.isFinite(start) && Number.isFinite(end)
      ? { from: String(start - 900000), to: String(end + 900000) }
      : { from: 'now-72h', to: 'now' };
    url.search = new URLSearchParams({
      schemaVersion: '1',
      panes: JSON.stringify({ trace: {
        datasource: uid,
        queries: [{ refId: 'A', datasource: { type: 'tempo', uid }, queryType: 'traceql', query: id }],
        range,
      } }),
    });
    return url.href;
  } catch {
    return '';
  }
}

const traceLinks = (ids = [], settings) => ids.length ? `<div class="trace-list">${ids.slice(0, 5).map(id => {
  const url = traceExplore(settings, id);
  return `${url ? `<a class="btn" href="${escape(url)}" target="_blank" rel="noopener noreferrer">Open trace ${icon('external', 13)}</a>` : ''}
    <button type="button" class="btn mono" data-copy="${escape(id)}" title="Copy trace ID ${escape(id)}">${icon('copy', 12)}${escape(id.slice(0, 10))}…</button>`;
}).join('')}</div>` : '';
const reviewForm = (rank, review, pending) => `<form class="review-form" data-review="${rank}">
  <select name="verdict" ${pending ? 'disabled' : ''} aria-label="Verdict for hypothesis ${rank}" required>
    <option value="">Verdict</option>${['CONFIRMED', 'REJECTED', 'UNSURE'].map(verdict =>
    `<option value="${verdict}" ${verdict === review?.verdict ? 'selected' : ''}>${known[verdict][0]}</option>`).join('')}
  </select><input class="field" name="note" ${pending ? 'disabled' : ''} maxlength="2000" placeholder="Optional note…" aria-label="Review note" value="${escape(review?.note)}">
  <button type="submit" class="btn" ${pending ? 'disabled' : ''}>${pending ? 'Saving…' : 'Save review'}</button></form>`;

export function advancedEvidence(state) {
  const advanced = state.advanced;
  if (!advanced) return '';
  const issue = advanced.issue;
  return `<section class="evidence">
    <h3>Similar past incidents</h3>
    ${advanced.historicalIncidents.length ? `<ul class="files">${advanced.historicalIncidents.map(incident =>
      `<li><a class="row-link" href="${route('investigations', incident.deploymentId, state.project?.id)}">${escape(incident.version)}</a>
      · ${escape(incident.operation)} · ${escape(date(incident.deployedAt))}</li>`).join('')}</ul>`
      : '<p class="muted">No earlier confirmed incidents for this service and environment.</p>'}
  </section>
  ${advanced.brief || advanced.llmEnabled ? `<section class="evidence"><h3>AI investigation brief</h3>
    ${advanced.brief ? `<div data-ai-brief><p class="brief-text">${escape(advanced.brief.text)}</p><small>${escape(advanced.brief.model)}</small></div>`
      : state.authUser?.role === 'ADMIN' || state.capabilities?.canOperate ? button('Generate brief', 'pulse', 'generate-brief') : ''}
    ${state.briefError ? `<p class="notice" role="alert">${escape(state.briefError)}</p>` : ''}</section>` : ''}
  ${issue || (advanced.issuesEnabled && (state.authUser?.role === 'ADMIN' || state.capabilities?.canOperate) && state.report?.regression?.status === 'REGRESSION_DETECTED')
    ? `<section class="evidence"><h3>GitHub issue</h3>
      ${issue?.status === 'CREATED' && issue.url?.startsWith('https://github.com/')
        ? `<a class="btn" href="${escape(issue.url)}" target="_blank" rel="noopener noreferrer">View issue #${escape(issue.number)}</a>`
        : issue ? '<p class="muted">Check GitHub for an existing issue before filing another.</p>'
          : button('Create GitHub issue', 'external', 'create-issue')}</section>` : ''}`;
}

export function pipelineTimeline(report, release, processing) {
  if (!report || !release) return '';
  const terminal = report.status !== 'PENDING';
  const published = processing?.publishedAt ?? report.publishedAt;
  const stages = [
    [report.receivedAt ? 'Received' : 'Deployed', report.receivedAt ?? release.deployedAt, 'done'],
    ['Published', published, published ? 'done' : terminal ? 'unknown' : 'waiting'],
    ['Consumed', processing?.consumedAt, processing?.consumedAt ? 'done' : terminal ? 'unknown' : 'waiting'],
    ['Investigation', null, terminal ? 'done' : 'waiting'],
  ];
  return `<ol class="ingestion-track" aria-label="Deployment ingestion stages">${stages.map(([label, time, status]) =>
    `<li data-stage-status="${status}"><strong>${label}</strong><small>${time ? escape(date(time))
      : label === 'Investigation' ? badge(report.status) : status === 'waiting' ? 'Waiting' : 'No timestamp'}</small></li>`).join('')}</ol>`;
}

function investigationDetail(state, selected) {
  if (state.detailError) return `<div class="panel-body"><div class="notice">${escape(state.detailError)}</div>${button('Retry', 'refresh', 'reload-detail')}</div>`;
  if (!selected && !state.detailLoading) return empty('Select a deployment', 'Choose a release to inspect its investigation.');
  if (!state.report) return skeleton('Loading investigation evidence', 'detail');
  const { report } = state;
  const timeline = `<div id="pipeline-timeline">${pipelineTimeline(report, selected, state.advanced?.processing)}</div>`;
  if (report.status === 'PENDING') return `<div class="panel-body">${timeline}
    ${empty(report.overdue ? 'Investigation overdue' : 'Analysis in progress', ({ OUTBOX: 'Waiting for Kafka publication', KAFKA_CONSUMER: 'Waiting for the Kafka consumer',
      ASSEMBLY: 'Waiting for report assembly', EVIDENCE: 'Collecting evidence' })[report.phase])}
    ${report.receivedAt ? `<p class="muted">Received ${date(report.receivedAt)}${report.publishedAt ? ` · published ${date(report.publishedAt)}` : ''}</p>` : ''}
    ${report.evidence?.length ? `<ul>${report.evidence.map(job => `<li>${escape(job.kind)} · ${badge(job.status)}
      · ${num(job.attempts)} attempts · due ${date(job.availableAt)}
      ${job.waitsFor ? `· waiting for ${escape(job.waitsFor)}` : ''} ${escape(job.reason ?? '')}</li>`).join('')}</ul>` : ''}
    ${button('Check again', 'refresh', 'reload-detail')}</div>`;
  if (report.status === 'NOT_QUEUED') return empty('No investigation queued', 'This release predates investigation processing.');
  const before = report.telemetry?.before;
  const after = report.telemetry?.after;
  const errorSignal = report.regression?.signals?.serverErrorRate;
  const latencySignal = report.regression?.signals?.p95Latency;
  const baselineVersion = report.baseline?.version ?? before?.version;
  const releaseVersion = report.release?.version ?? after?.version;
  const candidates = report.rootCauseAnalysis?.candidates ?? [];
  const comparison = report.changes?.compareUrl;
  return `<div class="panel-body">${timeline}
      ${report.comparisonAmbiguity ? `<p class="notice">${escape(report.comparisonAmbiguity)}</p>` : ''}
      ${!report.comparisonAmbiguity && state.currentBaselineId !== undefined && state.currentBaselineId !== report.baselineDeploymentId
        ? '<p class="notice">Deployment history now shows a different predecessor than the baseline evaluated in this report.</p>' : ''}
      ${report.release ? `<p class="muted">Baseline ${escape(report.baseline?.version ?? 'Unavailable')} ${escape(report.baseline?.commitSha ?? '')}<br>
        Release ${escape(report.release.version)} ${escape(report.release.commitSha)}</p>` : ''}
      <section class="evidence"><div class="inline"><h3>Rollout signals</h3>${badge(report.regression?.status)}</div>
        ${before && after ? `<div class="table-scroll evidence-metrics"><table><thead><tr><th>Signal</th><th>Baseline${baselineVersion ? `<br><small>${escape(baselineVersion)}</small>` : ''}</th><th>After rollout${releaseVersion ? `<br><small>${escape(releaseVersion)}</small>` : ''}</th></tr></thead><tbody>
          <tr><td>HTTP 5xx rate</td><td>${pct(before.serverErrorRate)}</td><td>${pct(after.serverErrorRate)}</td></tr>
          <tr><td>p95 latency</td><td>${millis(before.p95LatencySeconds)}</td><td>${millis(after.p95LatencySeconds)}</td></tr>
          <tr><td>Estimated requests</td><td>${num(before.requestCount == null ? null : Math.round(before.requestCount))}</td><td>${num(after.requestCount == null ? null : Math.round(after.requestCount))}</td></tr></tbody></table></div>`
    : `<p class="muted">${escape(report.telemetry?.reason ?? report.regression?.reason ?? 'No matched telemetry windows are available.')}</p>`}
        ${before && after && report.telemetry.reason ? `<p class="muted">${escape(report.telemetry.reason)}</p>` : ''}
        ${errorSignal?.method === 'ONE_SIDED_TWO_PROPORTION_Z_TEST' ? `<p class="muted">HTTP 5xx ${badge(errorSignal.status)}
          ${escape(errorSignal.reason ?? (errorSignal.zScore == null ? '' : `One-sided z = ${errorSignal.zScore.toFixed(2)} · cutoff ${errorSignal.criticalZ.toFixed(2)}`))}</p>` : ''}
        ${latencySignal?.method === 'P95_THRESHOLD' ? `<p class="muted">p95 threshold ${badge(latencySignal.status)}</p>` : ''}
        ${before && after && report.regression?.reason && !report.comparisonAmbiguity
          ? `<p class="muted">${escape(report.regression.reason)}</p>` : ''}
      </section>
      <section class="evidence"><div class="inline"><h3>Ranked hypotheses</h3>${badge(report.rootCauseAnalysis?.status)}</div>
        ${report.rootCauseAnalysis?.traceEvidence?.status ? `<small>Tempo trace evidence: ${escape(report.rootCauseAnalysis.traceEvidence.status.replaceAll('_', ' ').toLowerCase())} (${num(report.rootCauseAnalysis.traceEvidence.baselineWindow?.traceCount ?? 0)} baseline · ${num(report.rootCauseAnalysis.traceEvidence.releaseWindow?.traceCount ?? 0)} release traces)</small>` : ''}
        ${report.rootCauseAnalysis?.rankingMethod === 'XGBOOST'
          ? `<small>XGBoost model ${escape(report.rootCauseAnalysis.modelVersion)}</small>` : ''}
        ${report.rootCauseAnalysis?.reason ? `<p class="muted">${escape(report.rootCauseAnalysis.reason)}</p>` : ''}
        ${candidates.length ? candidates.map((candidate, index) => `<div class="evidence">
          <div data-candidate-summary="${index}"><h3>${index + 1}. ${escape(candidate.operation)}</h3>
          <small>${num(candidate.releaseTraceCount)} matching release traces · ${num(candidate.baselineTraceCount)} in baseline · ${escape(candidate.signal?.replaceAll('_', ' ').toLowerCase())}</small></div>
          ${traceLinks(candidate.releaseTraceIds, traceSettings(state, selected))}
          ${!state.authUser || state.authUser.role === 'ADMIN' || state.capabilities?.canOperate
            ? reviewForm(index + 1, state.reviews.find(r => r.candidateRank === index + 1), state.pendingReviewRanks?.has(index + 1))
            : savedVerdict(state.reviews.find(r => r.candidateRank === index + 1))}
        </div>`).join('') : `<p class="muted">No ranked causes for this deployment.</p>`}</section>
      <section class="evidence"><div class="inline"><h3>Changed files</h3>
        ${badge(report.changes?.status)}
        ${comparison?.startsWith('https://github.com/') ? `<a class="btn ghost" href="${escape(comparison)}" target="_blank" rel="noopener noreferrer">Compare commits ${icon('external', 13)}</a>` : ''}</div>
        ${report.changes?.reason ? `<p class="muted">${escape(report.changes.reason)}</p>` : ''}
        ${report.changes?.files?.length ? `<ul class="files mono">${report.changes.files.map(f => `<li>${escape(f.path)}</li>`).join('')}</ul>` : '<p class="muted">No changed files in the report.</p>'}</section>
      <div id="advanced-evidence">${advancedEvidence(state)}</div>
      <a class="btn" href="${route('dependencies', selected.id, state.project?.id)}">${icon('graph', 15)} View dependencies</a>
    </div>`;
}

function savedVerdict(review) {
  if (!review) return '<p class="muted">Awaiting operator review</p>';
  return `<p class="muted">${badge(review.verdict)} ${escape(review.note ?? '')}</p>`;
}

export function investigations(state, selected) {
  const queue = state.queue === 'regressions' ? state.deployments.filter(d => deploymentStatus(state, d) === 'REGRESSION_DETECTED') : state.deployments;
  return `${heading('Investigations', 'Compare telemetry, inspect candidate causes, and record a verdict.')}
    <div class="detail-grid"><section class="panel">${panelHead('Deployments', `${queue.length} in this view`)}
      <div class="segment"><button class="btn ${state.queue === 'all' ? 'active' : ''}" data-queue="all">All</button>
      <button class="btn ${state.queue === 'regressions' ? 'active' : ''}" data-queue="regressions">Regressions</button></div>
      <div class="queue">${queue.length ? queue.map(d => `<a class="queue-link ${d.id === selected?.id ? 'selected' : ''}" href="${route('investigations', d.id, state.project?.id)}">
        <span class="service-icon">${icon('deploy', 14)}</span><span><strong>${escape(d.serviceKey)}</strong><small>${escape(d.version)} · ${escape(d.environmentKey)}</small></span>
        ${badge(deploymentStatus(state, d))}</a>`).join('') : empty('No matching releases', state.deployments.length ? 'Switch to All to see every recent deployment.' : 'Report a deployment to start collecting investigation evidence.')}</div></section>
      <section class="panel">${panelHead(selected?.serviceKey ?? 'Investigation', selected ? `${selected.version} · ${date(selected.deployedAt)}` : '', selected ? badge(deploymentStatus(state, selected)) : '')}
      <div class="investigation-slot" aria-busy="${Boolean(state.detailLoading)}">${investigationDetail(state, selected)}</div></section></div>`;
}

export function dependencies(state, selected) {
  const graph = state.report?.dependencyGraph;
  const faultIds = faultTraceIds(state.report);
  const linkedEdges = graph?.edges?.filter(edge => sharesFaultTrace(edge, faultIds)).length ?? 0;
  const releases = selected && !state.deployments.some(d => d.id === selected.id)
    ? [selected, ...state.deployments] : state.deployments;
  const select = `<select id="graph-release" aria-label="Release">${releases.length ? releases.map(d =>
    `<option value="${escape(d.id)}" ${d.id === selected?.id ? 'selected' : ''}>${escape(d.serviceKey)} · ${escape(d.version)}</option>`).join('') : '<option>No deployments</option>'}</select>`;
  return `${heading('Dependencies', 'Inspect service calls observed during a deployment window.', select)}
    ${state.detailError ? `<div class="notice">${escape(state.detailError)} ${button('Retry', 'refresh', 'reload-detail')}</div>` : ''}
    <div class="side-stack">
      ${selected && state.report ? `<section class="panel impact-summary">
        <div><h2>${escape(selected.serviceKey)} <small>${escape(selected.version)} / ${escape(selected.environmentKey)}</small></h2>
          <p>${badge(state.report.regression?.status ?? state.report.status)} ${linkedEdges
            ? `${num(linkedEdges)} ${linkedEdges === 1 ? 'connection shares' : 'connections share'} traces with ranked hypotheses.`
            : 'Connections reflect sampled calls during this rollout.'}</p></div>
        <a class="btn" href="${route('investigations', selected.id, state.project?.id)}">Open investigation</a></section>` : ''}
      <section class="panel graph-panel">${panelHead('Service graph', graph?.edges?.length
    ? `${graph.nodes.length} services · ${graph.edges.length} ${graph.edges.length === 1 ? 'edge' : 'edges'} · ${graph.sampledTraceCount} sampled traces` : '', graph ? badge(graph.status) : '')}
      ${state.detailLoading ? skeleton('Loading trace evidence', 'graph') : graph?.edges?.length ? `<div class="map-key"><span><i class="map-rollout"></i>Deployed service</span>
        ${linkedEdges ? '<span><i class="map-fault"></i>Shared hypothesis trace</span>' : ''}</div>
        <div class="graph-scroll"><div class="graph-stage" role="group" aria-label="Service dependency graph"><canvas class="graph-lines" aria-hidden="true"></canvas></div></div><div class="graph-caption" id="graph-selection-status" role="status" aria-live="polite" aria-atomic="true">${escape(graphSelectionStatus(graph, state.node))}</div>`
    : state.report?.status === 'PENDING' ? `<div class="panel-body">${empty('Trace evidence is pending')}${button('Check again', 'refresh', 'reload-detail')}</div>`
      : empty(state.report ? 'No service edges available' : 'No deployments to inspect',
        graph?.reason ?? '')}
      </section>
      ${graph?.edges?.length ? `<section class="panel">${panelHead('Observed calls')}<div id="graph-calls">${graphCalls(graph, state.node, traceSettings(state, selected), faultIds)}</div></section>` : ''}
    </div>`;
}
export function graphSelectionStatus(graph, node) {
  if (!graph?.edges?.length) return 'No service edges available.';
  if (!node) return `Showing all ${num(graph.edges.length)} observed edges across ${num(graph.nodes.length)} services. Use arrow keys or click a service to filter, Escape to reset.`;
  const incoming = graph.edges.filter(e => e.target === node).length;
  const outgoing = graph.edges.filter(e => e.source === node).length;
  return `Selected ${node}: ${incoming} incoming, ${outgoing} outgoing edge${incoming + outgoing === 1 ? '' : 's'}. Press Escape to show all edges.`;
}
export function graphCalls(graph, node, settings, traceIds = new Set()) {
  const edges = graph.edges.filter(e => !node || e.source === node || e.target === node);
  return `<div class="table-scroll"><table><thead><tr><th>Caller</th><th>Callee</th><th>Calls</th><th>Traces</th><th>Examples</th></tr></thead><tbody>
    ${edges.map(e => `<tr><td>${escape(e.source)}</td><td>${escape(e.target)}${sharesFaultTrace(e, traceIds) ? '<small class="fault-label">Shared hypothesis trace</small>' : ''}</td><td class="numeric">${num(e.observedCalls)}</td><td class="numeric">${num(e.traceCount)}</td><td>${traceLinks(e.traceIds, settings)}</td></tr>`).join('')}
    </tbody></table></div>`;
}
export function evaluation(state) {
  const s = state.evaluation ?? {};
  const total = s.candidates ?? 0;
  const reviewed = s.reviewed ?? 0;
  const unreviewed = Math.max(0, total - reviewed);
  const periodDays = Number(state.evaluationDays ?? 0);
  const periodLabel = periodDays ? `Last ${periodDays} days` : 'Across this project';
  const from = Date.parse(state.evaluationRange?.from ?? '');
  const to = Date.parse(state.evaluationRange?.to ?? '');
  const reviewable = state.deployments.filter(d => {
    const deployed = Date.parse(d.deployedAt);
    return (state.summaries.get(d.id)?.candidateCount ?? 0) > 0
      && (Number.isNaN(from) || (deployed >= from && deployed <= to));
  });
  const periodSelect = `<select id="evaluation-period" aria-label="Evaluation period">${[
    [0, 'All time'], [7, 'Last 7 days'], [30, 'Last 30 days'], [90, 'Last 90 days'],
  ].map(([value, label]) => `<option value="${value}" ${(state.evaluationPendingDays ?? periodDays) === value ? 'selected' : ''}>${label}</option>`).join('')}</select>`;
  const title = heading('Evaluation', 'Track human review of ranked root cause hypotheses.', periodSelect);
  if (state.evaluationPendingDays != null) return title + skeleton('Loading evaluation totals', 'detail');
  const error = state.evaluationError ? `<p class="notice" role="alert">${escape(state.evaluationError)}</p>` : '';
  if (!state.evaluation && error) return title + error;
  return `${title}${error}
    <section class="stats" aria-label="Evaluation totals">
      ${stat('Hypotheses', num(s.candidates), periodLabel, 'pulse')}
      ${stat('Reviewed', num(s.reviewed), `${unreviewed} awaiting review`, 'review')}
      ${stat('Review coverage', pct(s.reviewCoverage), 'Reviewed hypotheses / all hypotheses', 'stack')}
      ${stat('Top cause confirmed', pct(s.topCandidateConfirmationRate), `${s.topCandidateDecisions ?? 0} top-ranked verdicts`, 'check')}
    </section>
    <div class="dashboard-grid"><section class="panel">${panelHead('Verdict distribution', periodLabel)}
      <div class="panel-body">${[['Confirmed', s.confirmed], ['Rejected', s.rejected], ['Unsure', s.unsure], ['Unreviewed', unreviewed]].map(([label, value]) =>
        `<div class="evidence"><div class="inline"><span>${label}</span><strong>${num(value)}</strong></div><div class="progress"><span style="width:${total ? (value ?? 0) / total * 100 : 0}%"></span></div></div>`).join('')}</div></section>
      <section class="panel">${panelHead('Review deployments', 'Recent reports with candidate causes')}<div class="signal-list">
        ${reviewable.length ? reviewable.slice(0, 12).map(d => `<a class="signal" href="${route('investigations', d.id, state.project?.id)}"><span class="service-icon">${icon('review', 15)}</span><div><strong>${escape(d.serviceKey)}</strong><small>${escape(d.version)}</small></div><small>${state.summaries.get(d.id).candidateCount} candidates</small>${icon('right', 14)}</a>`).join('') : empty('No reviewable hypotheses', 'Ranked hypotheses will appear here when an investigation has trace evidence to review.')}
      </div></section></div>`;
}
