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
  const deploymentId = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';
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
      if (url.pathname === '/api/v1/projects') return send([{ id: projectId, slug: 'demo', name: 'Demo Store', repository: 'acme/demo' }]);
      if (url.pathname === '/api/v1/console/settings') return send({ grafanaUrl: 'http://127.0.0.1:3000' });
      if (url.pathname.endsWith('/deployments')) return send([deployment]);
      if (url.pathname.endsWith('/services')) return send([{ key: 'checkout' }]);
      if (url.pathname.endsWith('/environments')) return send([{ key: 'production' }]);
      if (url.pathname.endsWith('/investigations')) {
        return send([{ deploymentId, status: 'COMPLETE', regressionStatus: 'NO_REGRESSION_DETECTED', candidateCount: 0, dependencyStatus: 'NO_DEPENDENCIES_OBSERVED' }]);
      }
      if (url.pathname.endsWith('/evaluation')) return send({ candidates: 0, reviewed: 0, topCandidateConfirmationRate: null });
      if (url.pathname.endsWith('/investigation/advanced')) return send({ historicalIncidents: [], kafkaReceipt: null });
      if (url.pathname.endsWith('/investigation')) {
        return send({
          deploymentId,
          status: 'COMPLETE',
          release: deployment,
          telemetry: { status: 'COLLECTED' },
          changes: { status: 'COLLECTED', files: [] },
          regression: { status: 'NO_REGRESSION_DETECTED' },
          rootCauseAnalysis: { status: 'NOT_APPLICABLE', candidates: [] },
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
      const target = path.join(staticDir, rel);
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
  let playwright;
  try {
    playwright = await import('playwright');
  } catch {
    console.log('Playwright not installed; skipping browser smoke test.');
    return;
  }

  const externalBaseUrl = process.env.CONSOLE_BASE_URL;
  const stub = externalBaseUrl ? null : await startStubServer();
  const baseUrl = externalBaseUrl || stub.baseUrl;
  const browser = await playwright.chromium.launch({ headless: true });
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

    // Verify mobile layout and navigation toggle.
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByRole('button', { name: /Toggle navigation/i }).click();
    const sidebarOpen = await page.locator('#sidebar').evaluate(el => el.classList.contains('open'));
    assert.ok(sidebarOpen, 'Mobile sidebar should open when toggle button is clicked');

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    assert.ok(overflow <= 2, `Unexpected horizontal overflow on mobile: ${overflow}px`);

    console.log('Browser smoke tests passed (desktop navigation, token connection, mobile layout).');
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
