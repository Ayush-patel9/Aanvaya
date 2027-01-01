import test from 'node:test';
import assert from 'node:assert/strict';
import { escape, route, deploymentResults, deploymentStatus, investigations, overview, pages, dependencies, graphSelectionStatus, evaluation } from '../../backend/src/main/resources/static/console/views.js';
import { debouncedSearch } from '../../backend/src/main/resources/static/console/search.js';
import { client } from '../../backend/src/main/resources/static/console/api.js';
import { dependencyGraph } from '../../backend/src/main/resources/static/console/graphics.js';

function workspace() {
  const releases = [
    { id: 'release-2', serviceKey: 'checkout', environmentKey: 'production', version: 'v2', commitSha: 'a'.repeat(40), deployedAt: new Date().toISOString() },
    { id: 'release-1', serviceKey: 'inventory', environmentKey: 'staging', version: 'v1', commitSha: 'b'.repeat(40), deployedAt: new Date().toISOString() },
  ];
  return { deployments: releases, summaries: new Map(), days: 7, service: '', environment: '', filter: '',
    history: { items: releases, offset: 0, more: false, loading: false, error: '' } };
}

test('navigation exposes the five console pages and encodes identifiers', () => {
  assert.deepEqual(Object.keys(pages), ['overview', 'deployments', 'investigations', 'dependencies', 'evaluation']);
  assert.equal(route('investigations', 'a/b'), '#/investigations/a%2Fb');
});

test('untrusted text is escaped in HTML', () => {
  assert.equal(escape('<script>"&\''), '&lt;script&gt;&quot;&amp;&#39;');
  const state = workspace();
  state.history.items = [{ id: 'x', serviceKey: '<img>', version: 'v1', environmentKey: 'prod' }];
  const html = deploymentResults(state);
  assert.ok(html.includes('&lt;img&gt;'));
  assert.ok(!html.includes('<img>'));
});

test('deployment search sends literal text, project filters, pagination, and an abort signal', async t => {
  const signal = new AbortController().signal;
  t.mock.method(globalThis, 'fetch', async (target, options) => {
    const url = new URL(target, 'https://aanvaya.test');
    assert.equal(url.pathname, '/api/v1/projects/p/deployments');
    assert.deepEqual(Object.fromEntries(url.searchParams), {
      q: 'v1+test_%', serviceKey: 'checkout', environmentKey: 'production', limit: '25', offset: '25',
    });
    assert.equal(options.signal, signal);
    return { ok: true, headers: new Headers({ 'X-Has-More': 'true' }), json: async () => [] };
  });
  assert.deepEqual(await client('test').searchDeployments('p', {
    query: 'v1+test_%', service: 'checkout', environment: 'production', limit: 25, offset: 25,
  }, signal), { items: [], more: true });
});

test('deployment results show the requested page and meaningful empty results', () => {
  const state = workspace();
  Object.assign(state.history, { offset: 25, more: true });
  assert.match(deploymentResults(state), /26–27/);
  assert.match(deploymentResults(state), /Previous/);
  assert.match(deploymentResults(state), /Next/);
  Object.assign(state.history, { items: [], offset: 0, more: false });
  state.filter = 'missing';
  assert.match(deploymentResults(state), /Try a different search or filter/);
});

test('search coalesces keystrokes and aborts in-flight queries when replaced', async () => {
  const calls = [];
  const search = debouncedSearch((value, signal) => calls.push({ value, signal }), 5);
  search.request('c');
  search.request('check');
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(calls.map(item => item.value), ['check']);
  assert.equal(calls[0].signal.aborted, false);
  search.request('checkout', true);
  assert.equal(calls[0].signal.aborted, true);
  assert.equal(calls[1].value, 'checkout');
  search.cancel();
  assert.equal(calls[1].signal.aborted, true);
});

test('overview and status tolerate missing investigation summaries', () => {
  const state = workspace();
  state.summaries.clear();
  assert.equal(deploymentStatus(state, state.deployments[0]), null);
  assert.match(overview(state), /Release overview/);
});

test('overview shows daily counts and excludes deployments beyond its calendar window', () => {
  const state = workspace();
  state.deployments = [
    { id: 'today', serviceKey: 'checkout', version: 'v1', deployedAt: '2026-01-15T12:00:00' },
    { id: 'tomorrow', serviceKey: 'checkout', version: 'v2', deployedAt: '2026-01-16T12:00:00' },
  ];
  state.activity = {
    today: '2026-01-15',
    days: [
      { day: '2026-01-07', deployments: 20, regressions: 0, investigated: 9, services: ['payments'] },
      { day: '2026-01-14', deployments: 3, regressions: 0, investigated: 1, services: ['checkout'] },
      { day: '2026-01-15', deployments: 101, regressions: 8, investigated: 95, services: ['checkout', 'inventory'] },
    ],
    regressions: [state.deployments[0]],
  };
  const html = overview(state);
  assert.match(html, /<summary>Daily deployment counts<\/summary>/);
  assert.equal((html.match(/<th scope="row">/g) ?? []).length, 7);
  assert.match(html, /<td>101<\/td>\s*<td>8<\/td>/);
  assert.match(html, /Deployments<\/div><strong>104<\/strong>/);
  assert.match(html, /Investigated<\/div><strong>96<\/strong>/);
  assert.match(html, /Services deployed<\/div><strong>2<\/strong>/);
  assert.doesNotMatch(html, /investigations\/tomorrow/);
});

test('dependency graph draws separate paths for calls in both directions', () => {
  const originalWindow = globalThis.window;
  const originalStyle = globalThis.getComputedStyle;
  const paths = [];
  const context = {
    scale() {}, beginPath() {}, lineTo() {}, moveTo() {}, stroke() {}, setLineDash() {},
    bezierCurveTo(...points) { paths.push(points); },
  };
  const stage = {
    style: {}, parentElement: { clientWidth: 600 },
    querySelector: () => ({ getContext: () => context }),
    querySelectorAll: () => [], insertAdjacentHTML() {},
  };
  try {
    globalThis.window = { devicePixelRatio: 1 };
    globalThis.getComputedStyle = () => ({ getPropertyValue: () => '#2859d4' });
    dependencyGraph(stage, { nodes: ['checkout', 'inventory'], edges: [
      { source: 'checkout', target: 'inventory' }, { source: 'inventory', target: 'checkout' },
    ] });
    assert.equal(paths.length, 2);
    assert.notDeepEqual(paths[0].slice(0, 4), [...paths[1].slice(2, 4), ...paths[1].slice(0, 2)]);
  } finally {
    globalThis.window = originalWindow;
    globalThis.getComputedStyle = originalStyle;
  }
});

test('investigation shows the compared versions and statistical decision', () => {
  const state = workspace();
  state.report = {
    status: 'COMPLETE',
    baseline: { version: 'base<old>' },
    release: { version: 'new' },
    telemetry: { before: { serverErrorRate: 0.02 }, after: { serverErrorRate: 0.20 } },
    regression: {
      status: 'REGRESSION_DETECTED',
      signals: {
        serverErrorRate: {
          status: 'REGRESSION_DETECTED', method: 'ONE_SIDED_TWO_PROPORTION_Z_TEST',
          zScore: 5, criticalZ: 1.6448536269514722,
        },
      },
    },
  };
  const release = state.deployments[0];
  const html = investigations(state, release);
  assert.match(html, /base&lt;old&gt;/);
  assert.match(html, /One-sided z = 5\.00/);
  assert.match(html, /20\.0%/);
  state.report.regression = { status: 'REGRESSION_DETECTED' };
  assert.match(investigations(state, release), /20\.0%/);
});

test('API client sends bearer auth and surfaces authorization failures', async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async (path, options) => {
      assert.equal(path, '/api/v1/projects?limit=100');
      assert.equal(options.headers.Authorization, 'Bearer test-token');
      return { ok: false, status: 403 };
    };
    await assert.rejects(client('test-token').projects(), error => error.status === 403);
  } finally {
    globalThis.fetch = original;
  }
});

test('review requests use PUT with a JSON body', async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async (path, options) => {
      assert.equal(path, '/api/v1/projects/p/deployments/d/investigation/evaluation/1');
      assert.equal(options.method, 'PUT');
      assert.deepEqual(JSON.parse(options.body), { verdict: 'CONFIRMED' });
      return { ok: true, json: async () => ({ saved: true }) };
    };
    assert.deepEqual(await client('test').review('p', 'd', 1, { verdict: 'CONFIRMED' }), { saved: true });
  } finally {
    globalThis.fetch = original;
  }
});

test('advanced investigation links reviewed history and escapes model output', () => {
  const state = workspace();
  state.report = {
    status: 'COMPLETE',
    regression: { status: 'REGRESSION_DETECTED' },
    rootCauseAnalysis: { rankingMethod: 'XGBOOST', modelVersion: 'reviewed-v1' },
  };
  state.advanced = {
    historicalIncidents: [{ deploymentId: 'older', version: 'v1', operation: 'reserve' }],
    brief: { model: 'local-model', text: '<img src=x>' },
    issue: { status: 'CREATED', number: 42, url: 'https://github.com/owner/project/issues/42' },
  };
  const html = investigations(state, state.deployments[0]);
  assert.match(html, /#\/investigations\/older/);
  assert.match(html, /XGBoost model reviewed-v1/);
  assert.match(html, /&lt;img src=x&gt;/);
  assert.match(html, /github\.com\/owner\/project\/issues\/42/);
});

test('API investigation opens the candidate trace in Grafana and renders the saved verdict', () => {
  const state = workspace();
  const id = '0123456789abcdef0123456789abcdef';
  Object.assign(state, {
    api: true, grafanaUrl: 'https://staging.example/grafana/',
    report: { status: 'COMPLETE', rootCauseAnalysis: {
      status: 'HYPOTHESES_FOUND', candidates: [{ operation: 'inventory.reserve', releaseTraceIds: [id] }],
    } },
    reviews: [{ candidateRank: 1, verdict: 'CONFIRMED' }],
  });
  const html = investigations(state, state.deployments[0]);
  const href = html.match(/href="(https:\/\/staging\.example[^"]+)"/)[1].replaceAll('&amp;', '&');
  const url = new URL(href);
  assert.equal(url.pathname, '/grafana/explore');
  const { trace } = JSON.parse(url.searchParams.get('panes'));
  assert.equal(trace.queries[0].query, id);
  assert.equal(trace.queries[0].queryType, 'traceql');
  assert.match(html, /value="CONFIRMED" selected/);
  state.authUser = { role: 'VIEWER' };
  assert.doesNotMatch(investigations(state, state.deployments[0]), /Save review/);
  state.capabilities = { canOperate: true };
  assert.match(investigations(state, state.deployments[0]), /Save review/);
  state.grafanaUrl = 'javascript:alert(1)';
  assert.doesNotMatch(investigations(state, state.deployments[0]), /Open trace/);
});

test('pending investigations show retry context and escape failure reasons', () => {
  const state = workspace();
  state.report = {
    status: 'PENDING', phase: 'EVIDENCE',
    evidence: [{ kind: 'telemetry', status: 'RETRY_SCHEDULED', attempts: 1,
      availableAt: '2026-01-01T00:00:00Z', reason: 'Prometheus <timeout>' }],
  };
  const html = investigations(state, state.deployments[0]);
  assert.match(html, /Collecting evidence/);
  assert.match(html, /1 attempts/);
  assert.match(html, /Prometheus &lt;timeout&gt;/);
});

test('completed reports flag a changed predecessor from current deployment history', () => {
  const state = workspace();
  state.report = { status: 'COMPLETE', baselineDeploymentId: 'original' };
  state.currentBaselineId = 'late-arrival';
  assert.match(investigations(state, state.deployments[0]), /different predecessor/);
  assert.equal(state.report.baselineDeploymentId, 'original');
});

test('evaluation view renders period selector and handles empty metrics cleanly', () => {
  const state = workspace();
  state.evaluationDays = 30;
  state.evaluation = { candidates: 0, reviewed: 0, confirmed: 0, rejected: 0, unsure: 0, reviewCoverage: null, topCandidateConfirmationRate: null };
  const html = evaluation(state);
  assert.match(html, /id="evaluation-period"/);
  assert.match(html, /value="30" selected/);
  assert.match(html, /Last 30 days/);
  assert.match(html, /No reviewable hypotheses/);
});

test('evaluation API sends optional from and to date bounds', async t => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async target => {
    calls.push(new URL(target, 'https://aanvaya.test'));
    return { ok: true, status: 200, headers: new Headers(), json: async () => ({ candidates: 0 }) };
  });
  await client('tok').evaluation('p1', { from: '2026-12-01T00:00:00Z', to: '2026-12-07T00:00:00Z' });
  assert.equal(calls[0].pathname, '/api/v1/projects/p1/evaluation');
  assert.equal(calls[0].searchParams.get('from'), '2026-12-01T00:00:00Z');
  assert.equal(calls[0].searchParams.get('to'), '2026-12-07T00:00:00Z');
});

test('dependency graph selection status announces node and edge details', () => {
  const graph = {
    nodes: ['checkout', 'inventory'],
    edges: [{ source: 'checkout', target: 'inventory', observedCalls: 4, traceCount: 2, traceIds: ['abcd'] }],
  };
  assert.match(graphSelectionStatus(graph, null), /Showing all 1 observed edges across 2 services/);
  assert.match(graphSelectionStatus(graph, 'checkout'), /Selected checkout: 0 incoming, 1 outgoing edge\./);
  assert.match(graphSelectionStatus(graph, 'inventory'), /Selected inventory: 1 incoming, 0 outgoing edge\./);
});

test('dependency map labels only connections that share a ranked trace', () => {
  const state = workspace();
  const traceId = '0123456789abcdef0123456789abcdef';
  state.grafanaUrl = 'https://grafana.example';
  state.tempoDatasourceUid = 'custom-tempo';
  state.report = {
    status: 'COMPLETE',
    rootCauseAnalysis: { candidates: [{ releaseTraceIds: [traceId.toUpperCase()] }] },
    dependencyGraph: {
      nodes: ['checkout', 'inventory', 'ledger'], sampledTraceCount: 2,
      edges: [
        { source: 'checkout', target: 'inventory', observedCalls: 4, traceCount: 1, traceIds: [traceId] },
        { source: 'checkout', target: 'ledger', observedCalls: 2, traceCount: 1, traceIds: [] },
      ],
    },
  };
  const html = dependencies(state, state.deployments[0]);
  assert.equal((html.match(/class="fault-label"/g) ?? []).length, 1);
  assert.match(html, /<td>inventory<small class="fault-label">/);
  assert.match(html, /custom-tempo/);
  assert.match(html, /Open trace/);
});

test('deployment intake sends its project token without the workspace session cookie', async t => {
  let request;
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    request = { path, ...options };
    return { ok: true, status: 201, json: async () => ({ id: 'rollout' }) };
  });
  await client('ingestion-token').reportDeployment('project', { version: 'v2' });
  assert.equal(request.path, '/api/v1/ingest/projects/project/deployments');
  assert.equal(request.credentials, 'omit');
  assert.equal(request.headers.Authorization, 'Bearer ingestion-token');
});
