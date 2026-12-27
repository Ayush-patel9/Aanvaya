import test from 'node:test';
import assert from 'node:assert/strict';
import { escape, route, deploymentResults, deploymentStatus, investigations, overview, pages } from '../../backend/src/main/resources/static/console/views.js';
import { sampleProject, sampleDeployments, sampleSummaries } from '../../backend/src/main/resources/static/console/sample.js';
import { client } from '../../backend/src/main/resources/static/console/api.js';

function workspace() {
  return { project: sampleProject, deployments: sampleDeployments,
    summaries: new Map(sampleSummaries.map(s => [s.deploymentId, s])),
    days: 7, service: '', environment: '', filter: '' };
}

test('navigation exposes the five console pages and encodes identifiers', () => {
  assert.deepEqual(Object.keys(pages), ['overview', 'deployments', 'investigations', 'dependencies', 'evaluation']);
  assert.equal(route('investigations', 'a/b'), '#/investigations/a%2Fb');
});

test('untrusted text is escaped in HTML', () => {
  assert.equal(escape('<script>"&\''), '&lt;script&gt;&quot;&amp;&#39;');
  const state = workspace();
  state.deployments = [{ id: 'x', serviceKey: '<img>', version: 'v1', environmentKey: 'prod' }];
  const html = deploymentResults(state);
  assert.ok(html.includes('&lt;img&gt;'));
  assert.ok(!html.includes('<img>'));
});

test('deployment filtering combines service and environment', () => {
  const state = workspace();
  const first = state.deployments[0];
  state.service = first.serviceKey;
  state.environment = first.environmentKey;
  state.filter = first.version;
  assert.ok(deploymentResults(state).includes(first.version));
  state.filter = 'no-such-release-xyz';
  assert.match(deploymentResults(state), /No deployments found/);
});

test('overview and status tolerate missing investigation summaries', () => {
  const state = workspace();
  state.summaries.clear();
  assert.equal(deploymentStatus(state, state.deployments[0]), null);
  assert.match(overview(state), /Release overview/);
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
