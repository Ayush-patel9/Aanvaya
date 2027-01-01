import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const staticDir = path.join(root, 'backend/src/main/resources/static/console');
const screenshotDir = path.join(root, 'tests/console/screenshots');
const token = process.env.CONSOLE_TOKEN || 'smoke-test-token';

const mimeTypes = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.webp': 'image/webp',
};

function startStubServer() {
  const projectId = '11111111-2222-3333-4444-555555555555';
  const secondProjectId = '21111111-2222-3333-4444-555555555555';
  const deploymentId = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';
  const oldId = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee1';
  const secondId = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee2';
  const deployment = {
    id: deploymentId,
    projectId,
    serviceKey: 'checkout',
    environmentKey: 'production',
    provider: 'github_actions',
    externalDeploymentId: 'smoke-1',
    version: 'v2.4.0',
    commitSha: 'a'.repeat(40),
    deployedAt: new Date().toISOString(),
  };
  const olderDeployment = { ...deployment, id: oldId, version: 'v1-historical' };
  const secondDeployment = { ...deployment, id: secondId, projectId: secondProjectId, version: 'v3-catalog' };
  const summary = { status: 'COMPLETE', regressionStatus: 'REGRESSION_DETECTED',
    candidateCount: 1, dependencyStatus: 'COLLECTED' };

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    if (url.pathname === '/' || url.pathname === '/console' || url.pathname === '/console/') {
      res.writeHead(302, { Location: '/console/index.html' });
      res.end();
      return;
    }
    if (url.pathname === '/api/v1/auth/bootstrap-status') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ initialized: true }));
      return;
    }
    if (url.pathname === '/api/v1/auth/me') {
      if (req.headers.authorization === `Bearer ${token}`) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ username: 'smoke-admin', role: 'ADMIN', authMethod: 'api_key' }));
      } else {
        res.writeHead(401);
        res.end();
      }
      return;
    }
    if (url.pathname.startsWith('/api/v1/')) {
      if (req.headers.authorization !== `Bearer ${token}`) {
        res.writeHead(401);
        res.end();
        return;
      }
      const send = body => {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify(body));
      };
      if (url.pathname === '/api/v1/projects') return send([
        { id: projectId, slug: 'demo', name: 'Demo Store', repository: 'acme/demo' },
        { id: secondProjectId, slug: 'catalog', name: 'Catalog Store', repository: 'acme/catalog' },
      ]);
      if (url.pathname === '/api/v1/console/settings') return send({ grafanaUrl: 'http://127.0.0.1:3000' });
      if (url.pathname.endsWith('/deployments/activity')) {
        const release = url.pathname.includes(secondProjectId) ? secondDeployment : deployment;
        const today = release.deployedAt.slice(0, 10);
        return send({ today, days: [{ day: today, deployments: 104, regressions: 1, investigated: 1,
          services: [release.serviceKey] }], regressions: [release] });
      }
      if (url.pathname.endsWith('/deployments')) {
        if (url.pathname.includes(secondProjectId)) return send([secondDeployment]);
        return send(url.searchParams.get('q') === olderDeployment.version ? [olderDeployment] : [deployment]);
      }
      if (url.pathname.endsWith('/deployments/' + oldId)) return send({ deployment: olderDeployment });
      if (url.pathname.endsWith('/services')) return send([{ key: 'checkout' }]);
      if (url.pathname.endsWith('/environments')) return send([{ key: 'production' }]);
      if (url.pathname.endsWith('/investigations')) {
        if (url.searchParams.getAll('deploymentId').includes(oldId)) return send([{ deploymentId: oldId, ...summary }]);
        return send([{ deploymentId: url.pathname.includes(secondProjectId) ? secondId : deploymentId, ...summary }]);
      }
      if (url.pathname.endsWith('/investigation/evaluation')) return send([]);
      if (url.pathname.endsWith('/evaluation')) {
        const from = url.searchParams.get('from');
        return send({ candidates: from ? 1 : 2, reviewed: 0, topCandidateConfirmationRate: null });
      }
      if (url.pathname.endsWith('/investigation/advanced')) {
        return send({ historicalIncidents: [], kafkaReceipt: null, llmEnabled: true });
      }
      if (url.pathname.endsWith('/investigation/brief') && req.method === 'PUT') {
        return send({ text: 'The observed reserve calls support the investigation.', model: 'test-fixture' });
      }
      if (url.pathname.endsWith('/investigation')) {
        const release = url.pathname.includes(secondId) ? secondDeployment
          : url.pathname.includes(oldId) ? olderDeployment : deployment;
        return send({
          deploymentId: release.id,
          status: 'COMPLETE',
          release,
          telemetry: { status: 'COLLECTED',
            before: { requestCount: 500, serverErrorRate: 0.02, p95LatencySeconds: 0.2 },
            after: { requestCount: 500, serverErrorRate: 0.20, p95LatencySeconds: 0.4 },
          },
          changes: { status: 'COLLECTED', files: [] },
          regression: { status: release.id === oldId ? 'REGRESSION_DETECTED' : 'NO_REGRESSION_DETECTED' },
          rootCauseAnalysis: { status: 'HYPOTHESES_FOUND', candidates: [{ operation: 'reserve', releaseTraceCount: 2 }] },
          dependencyGraph: {
            status: 'COLLECTED',
            nodes: ['checkout', 'inventory'],
            sampledTraceCount: 2,
            edges: [{ source: 'checkout', target: 'inventory', observedCalls: 4, traceCount: 2, traceIds: ['0123456789abcdef'] }],
          },
        });
      }
      return send({});
    }
    if (url.pathname.startsWith('/console/')) {
      const rel = url.pathname.slice('/console/'.length);
      const target = rel === 'investigation-react.js' && process.env.CONSOLE_REACT_BUNDLE
        ? process.env.CONSOLE_REACT_BUNDLE : path.join(staticDir, rel);
      try {
        const content = await fs.readFile(target);
        res.writeHead(200, { 'Content-Type': mimeTypes[path.extname(target)] || 'application/octet-stream' });
        res.end(content);
      } catch {
        res.writeHead(404);
        res.end();
      }
      return;
    }
    res.writeHead(404);
    res.end();
  });

  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function main() {
  const playwright = await import('playwright');

  const externalBaseUrl = process.env.CONSOLE_BASE_URL;
  const stub = externalBaseUrl ? null : await startStubServer();
  const baseUrl = externalBaseUrl || stub.baseUrl;
  const engine = process.env.PLAYWRIGHT_BROWSER || 'chromium';
  const browser = await playwright[engine].launch({ headless: true, channel: process.env.PLAYWRIGHT_CHANNEL });
  let page;

  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    page = await context.newPage();
    await page.goto(baseUrl, { waitUntil: 'networkidle' });

    // Switch to token login mode and connect with test token.
    await page.getByRole('button', { name: /Use API key or token instead/i }).click();
    await page.locator('#api-token').fill(token);
    await page.getByRole('button', { name: /Connect workspace/i }).click();

    await page.getByRole('heading', { name: 'Release overview' }).waitFor({ timeout: 10_000 });
    const overviewText = await page.textContent('main');
    assert.ok(overviewText.includes('checkout') || overviewText.includes('v2.4.0'),
      'Expected real deployment data on overview');

    // Navigate across all 5 console pages.
    const nav = page.getByRole('navigation', { name: 'Main navigation' });
    for (const [label, heading] of [
      ['Deployments', 'Deployments'],
      ['Investigations', 'Investigations'],
      ['Dependencies', 'Dependencies'],
      ['Evaluation', 'Evaluation'],
      ['Overview', 'Release overview'],
    ]) {
      await nav.getByRole('link', { name: label, exact: true }).click();
      await page.getByRole('heading', { name: heading }).waitFor({ timeout: 10_000 });
    }

    if (stub) {
      assert.equal(await page.getByLabel('Release totals').locator('.stat strong').first().textContent(), '104');
      await nav.getByRole('link', { name: 'Deployments', exact: true }).click();
      await page.getByRole('searchbox', { name: 'Search deployments' }).fill('v1-historical');
      const oldRow = page.getByRole('row').filter({ hasText: 'v1-historical' });
      await oldRow.getByText('Regression', { exact: true }).waitFor();
      await oldRow.getByRole('link', { name: 'Inspect v1-historical' }).click();
      await page.getByRole('heading', { name: 'Ranked hypotheses' }).waitFor();
      await page.getByRole('button', { name: 'Regressions', exact: true }).click();
      await page.locator('.queue-link').filter({ hasText: 'v1-historical' }).waitFor();
      await page.getByRole('button', { name: 'All', exact: true }).click();


      const advancedRequests = '**/investigation/advanced';
      let releaseAdvanced;
      const advancedReleased = new Promise(resolve => { releaseAdvanced = resolve; });
      await page.route(advancedRequests, async route => {
        await advancedReleased;
        await route.continue();
      });
      await nav.getByRole('link', { name: 'Investigations', exact: true }).click();
      const note = page.getByRole('textbox', { name: 'Review note' });
      try { await note.fill('Draft review'); }
      finally { releaseAdvanced(); }
      await page.getByRole('heading', { name: 'Similar past incidents' }).waitFor();
      await page.unroute(advancedRequests);
      assert.equal(await note.inputValue(), 'Draft review');
      if (process.env.CONSOLE_REACT_BUNDLE) {
        await page.locator('[data-react-evidence=candidate]').filter({ hasText: '1. reserve' }).waitFor();
        const row = page.getByRole('row', { name: /HTTP 5xx rate/ });
        await row.getByRole('rowheader', { name: 'HTTP 5xx rate' }).waitFor();
        assert.deepEqual(await row.getByRole('cell').allTextContents(), ['2.0%', '20.0%']);
      }
      await page.getByRole('button', { name: 'Generate brief' }).click();
      await page.locator('.brief-text').filter({ hasText: 'The observed reserve calls support the investigation.' }).waitFor();
      if (process.env.CONSOLE_REACT_BUNDLE) await page.locator('[data-react-evidence=brief]').waitFor();
      assert.equal(await note.inputValue(), 'Draft review');
    }

    if (stub) {
      let attempts = 0;
      await page.route('**/investigation', async request => {
        if (++attempts === 1) {
          await request.fulfill({ json: { status: 'PENDING', phase: 'EVIDENCE' } });
        } else await request.continue();
      });
      await nav.getByRole('link', { name: 'Deployments', exact: true }).click();
      await nav.getByRole('link', { name: 'Investigations', exact: true }).click();
      await page.getByText('Analysis in progress', { exact: true }).waitFor();
      await page.getByRole('heading', { name: 'Ranked hypotheses' }).waitFor({ timeout: 12000 });
      assert.ok(attempts >= 2, 'The pending investigation should refresh automatically');
      await page.unroute('**/investigation');
    }

    // Verify dependency graph keyboard selection and live-region announcement.
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await nav.getByRole('link', { name: 'Dependencies', exact: true }).click();
    const firstNode = page.locator('.graph-node').first();
    await firstNode.waitFor({ timeout: 10_000 });
    await firstNode.focus();
    await page.keyboard.press('ArrowRight');
    const secondNode = page.locator('.graph-node').nth(1);
    assert.ok(await secondNode.evaluate(el => el === document.activeElement), 'ArrowRight should move focus to next graph node');
    await page.keyboard.press('Enter');
    const liveStatus = await page.locator('#graph-selection-status').textContent();
    assert.match(liveStatus, /Selected /i);
    await page.keyboard.press('Escape');
    const resetStatus = await page.locator('#graph-selection-status').textContent();
    assert.match(resetStatus, /Showing all /i);

    // Verify evaluation time-window selector.
    await nav.getByRole('link', { name: 'Evaluation', exact: true }).click();
    await page.locator('#evaluation-period').selectOption('30');
    await page.getByLabel('Evaluation totals').getByText('Last 30 days').waitFor({ timeout: 10_000 });
    if (stub) {
      const hypotheses = page.getByLabel('Evaluation totals').locator('.stat strong').first();
      assert.equal(await hypotheses.textContent(), '1');
      await page.getByRole('button', { name: 'Refresh data' }).click();
      await page.getByText('Workspace refreshed', { exact: true }).waitFor();
      await hypotheses.waitFor();
      assert.equal(await hypotheses.textContent(), '1', 'Refresh should keep the filtered totals');

      const evaluationRequests = '**/evaluation?*';
      let releaseEarlierResponse;
      const earlierResponseReleased = new Promise(resolve => { releaseEarlierResponse = resolve; });
      let finishEarlierRequest;
      const earlierRequestFinished = new Promise(resolve => { finishEarlierRequest = resolve; });
      await page.route(evaluationRequests, async route => {
        const from = new URL(route.request().url()).searchParams.get('from');
        const earlier = Date.now() - Date.parse(from) > 80 * 86_400_000;
        if (earlier) await earlierResponseReleased;
        try { await route.fulfill({ json: { candidates: earlier ? 3 : 1, reviewed: 0 } }); }
        catch (error) { if (!earlier) throw error; }
        finally { if (earlier) finishEarlierRequest(); }
      });
      const earlierRequest = page.waitForRequest(url => url.url().includes('/evaluation?'));
      await page.getByLabel('Evaluation period').selectOption('90');
      await earlierRequest;
      await page.getByLabel('Evaluation period').selectOption('7');
      await page.getByLabel('Evaluation totals').getByText('Last 7 days').waitFor();
      releaseEarlierResponse();
      await earlierRequestFinished;
      await page.unroute(evaluationRequests);
      assert.equal(await hypotheses.textContent(), '1', 'An older response should never replace the latest totals');

      await page.getByRole('button', { name: /Switch project,/ }).click();
      await page.getByRole('button', { name: 'Catalog Store' }).click();
      await page.getByRole('link', { name: 'Inspect v3-catalog' }).click();
      const shared = await context.newPage();
      try {
        await shared.goto(page.url());
        await shared.getByRole('button', { name: /Use API key or token instead/i }).click();
        await shared.locator('#api-token').fill(token);
        await shared.getByRole('button', { name: /Connect workspace/i }).click();
        await shared.getByRole('button', { name: 'Switch project, Catalog Store' }).waitFor();
        await shared.locator('.detail-grid > section').last().getByText(/^v3-catalog ·/).waitFor();
      } finally {
        await shared.close();
      }
      await page.evaluate(() => {
        location.hash = '#/investigations/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee2?project=91111111-2222-3333-4444-555555555555';
      });
      await page.getByRole('heading', { name: 'Project unavailable' }).waitFor();
      await page.getByRole('link', { name: 'Back to overview' }).click();
      await page.getByRole('heading', { name: 'Release overview' }).waitFor();
    }

    // Verify mobile layout and navigation toggle.
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByRole('button', { name: /Toggle navigation/i }).click();
    const sidebarOpen = await page.locator('#sidebar').evaluate(el => el.classList.contains('open'));
    assert.ok(sidebarOpen, 'Mobile sidebar should open when toggle button is clicked');

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    assert.ok(overflow <= 2, `Unexpected horizontal overflow on mobile: ${overflow}px`);

    console.log('Browser smoke tests passed (navigation, data, interactions, and mobile layout).');
  } catch (error) {
    if (page) {
      await fs.mkdir(screenshotDir, { recursive: true });
      await page.screenshot({ path: path.join(screenshotDir, 'failure.png'), fullPage: true });
      console.error(`Saved failure screenshot to ${path.join(screenshotDir, 'failure.png')}`);
    }
    throw error;
  } finally {
    await browser.close();
    if (stub) {
      stub.server.close();
    }
  }
}

main();
