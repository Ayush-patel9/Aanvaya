import assert from 'node:assert/strict';
import { chromium } from 'playwright';

const { CONSOLE_BASE_URL, CONSOLE_TOKEN, CONSOLE_PROJECT_ID, CONSOLE_DEPLOYMENT_ID } = process.env;
const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL });
try {
  const context = await browser.newContext();
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const route = `/console/index.html#/investigations/${CONSOLE_DEPLOYMENT_ID}?project=${CONSOLE_PROJECT_ID}`;
  await page.goto(new URL(route, CONSOLE_BASE_URL).href);
  await page.getByRole('button', { name: /Use API key or token instead/i }).click();
  await page.locator('#api-token').fill(CONSOLE_TOKEN);
  await page.getByRole('button', { name: 'Connect workspace' }).click();
  const row = page.getByRole('row', { name: /HTTP 5xx rate/ });
  await row.getByRole('rowheader', { name: 'HTTP 5xx rate' }).waitFor();
  assert.deepEqual(await row.getByRole('cell').allTextContents(), ['2.0%', '20.0%']);
  await page.getByRole('heading', { name: '1. reserve', exact: true }).and(page.locator('[data-react-evidence=candidate]')).waitFor();
  const trace = await page.getByRole('link', { name: 'Open trace', exact: true }).first().getAttribute('href');
  assert.match(trace, /explore/);
  const brief = page.locator('.brief-text[data-react-evidence=brief]');
  await brief.waitFor();
  assert.ok((await brief.innerText()).trim().length > 0, 'Expected a persisted LangGraph brief');
  assert.deepEqual(errors, []);
  console.log('Browser verified React rollout metrics, the ranked trace candidate, and the saved LangGraph brief.');
} finally {
  await browser.close();
}
