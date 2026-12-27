import { client } from './api.js';
import { icon } from './icons.js';
import { debouncedSearch } from './search.js';
import { activityChart, dependencyGraph } from './graphics.js';
import { pages, escape, route, overview, deployments, deploymentResults, investigations, dependencies, graphCalls, evaluation } from './views.js';

const app = document.querySelector('#app');
const dialog = document.querySelector('#dialog');
const pageSize = 25;
const emptyHistory = () => ({ items: [], offset: 0, more: false, loading: false, error: '' });
const state = {
  projects: [], project: null, deployments: [], services: [], environments: [],
  summaries: new Map(), evaluation: null, history: emptyHistory(),
  api: null, authUser: null, authMode: 'password', needsBootstrap: false,
  grafanaUrl: '', days: 7, service: '', environment: '', filter: '', queue: 'all',
  report: null, reviews: [], advanced: null, historicalRelease: null, detailError: '', node: null, menu: false,
};
let workspaceRequest;
let detailRequest;
let detailKey = '';
let toastTimer;

function locationRoute() {
  const [, view, id] = location.hash.split('/');
  return { view: Object.hasOwn(pages, view) ? view : 'overview', id };
}

function selectedDeployment(page = locationRoute()) {
  const listed = state.deployments.find(d => encodeURIComponent(d.id) === page.id);
  if (page.id && state.api) {
    return listed ?? (state.historicalRelease?.id === page.id ? state.historicalRelease : undefined);
  }
  return listed ?? (page.view === 'investigations' && state.queue === 'regressions'
    ? state.deployments.find(d => state.summaries.get(d.id)?.regressionStatus === 'REGRESSION_DETECTED')
    : state.deployments[0]);
}

function toast(message) {
  document.querySelector('#toast').textContent = message;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { document.querySelector('#toast').textContent = ''; }, 3500);
}

function brand(lazy = false) {
  return `<a class="brand" href="${route('overview')}"><picture>
    <source srcset="./mark.webp" type="image/webp">
    <img src="./mark.svg" alt="" width="38" height="38" loading="${lazy ? 'lazy' : 'eager'}" decoding="async">
  </picture>Aanvaya</a>`;
}

function welcome() {
  const tokenMode = state.authMode === 'token';
  const bootstrap = !tokenMode && state.needsBootstrap;
  const heading = bootstrap ? 'Create administrator account' : 'Sign in to Aanvaya';
  const subtitle = bootstrap
    ? 'Set up your initial administrator account with an Argon2id-protected password (minimum 12 characters).'
    : tokenMode
      ? 'Use an API key or administrator token to connect.'
      : 'Sign in with your username and password. Sessions use HttpOnly secure cookies.';
  return `<main id="main" class="welcome" tabindex="-1">
    <div class="welcome-shell">
      <section class="welcome-form">
        ${brand()}
        <div class="welcome-copy">
          <h1>${heading}</h1>
          <p>${subtitle}</p>
        </div>
        <form id="connection-form">
          ${tokenMode ? `
            <label for="api-token">API key or administrator token</label>
            <input id="api-token" class="field" name="token" type="password" required autocomplete="off" spellcheck="false" placeholder="anv_... or token">
          ` : `
            <label for="auth-username">Username</label>
            <input id="auth-username" class="field" name="username" type="text" required autocomplete="username" spellcheck="false" placeholder="admin">
            <label for="auth-password">Password</label>
            <input id="auth-password" class="field" name="password" type="password" required minlength="${bootstrap ? 12 : 1}" autocomplete="${bootstrap ? 'new-password' : 'current-password'}" placeholder="${bootstrap ? 'At least 12 characters' : 'Enter your password'}">
          `}
          <p id="connection-error" role="alert"></p>
          <button class="btn primary" type="submit">${bootstrap ? 'Create account & sign in' : 'Connect workspace'} ${icon('arrow', 17)}</button>
        </form>
        <p class="connection-note">
          ${icon('key', 14)}
          <button type="button" class="btn ghost" data-action="toggle-auth-mode">${tokenMode ? 'Use username & password instead' : 'Use API key or token instead'}</button>
        </p>
      </section>
      <section class="welcome-flow" aria-labelledby="release-flow-title">
        <h2 id="release-flow-title">From rollout to evidence</h2>
        <ol class="release-flow">
          <li><span>${icon('deploy', 22)}</span><div><strong>Deploy</strong><p>Record successful rollouts from GitHub.</p></div></li>
          <li><span>${icon('pulse', 22)}</span><div><strong>Compare</strong><p>See what changed in errors and latency.</p></div></li>
          <li><span>${icon('graph', 22)}</span><div><strong>Investigate</strong><p>Follow traces and review suspected causes.</p></div></li>
        </ol>
      </section>
    </div>
  </main>`;
}

function render() {
  if (!state.api) {
    document.title = 'Aanvaya';
    if (!app.querySelector('.welcome')) app.innerHTML = welcome();
    return;
  }

  const dailyCountsOpen = app.querySelector('.activity-details')?.open;
  const page = locationRoute();
  const selected = selectedDeployment(page);
  const current = pages[page.view][0];
  const project = state.project;
  const label = project?.name ?? 'No project selected';
  document.title = `${current} | Aanvaya`;
  const views = { overview, deployments, investigations, dependencies, evaluation };
  const content = project ? views[page.view](state, selected)
    : `<div class="heading"><div><h1>No projects yet</h1><p>Register a project and its deployment targets to start monitoring releases.</p></div></div>
      <a class="btn" href="https://github.com/Ayush-patel9/Aanvaya/blob/main/README.md#api">Project setup ${icon('external', 14)}</a>`;

  app.innerHTML = `<div class="shell"><aside class="sidebar ${state.menu ? 'open' : ''}" id="sidebar" aria-label="Sidebar">
      ${brand(true)}
      <button class="workspace" type="button" data-action="workspace" aria-label="Switch project, ${escape(label)}">
        <span class="avatar">${escape(label.trim().split(/\s+/).slice(0, 2).map(word => word[0]).join('').toUpperCase())}</span>
        <span><strong>${escape(label)}</strong><small>${escape(project?.repository ?? 'Workspace')}</small></span>${icon('down', 13)}
      </button>
      <nav aria-label="Main navigation">${Object.entries(pages).map(([key, [name, glyph]]) =>
        `<a class="nav-link" href="${route(key)}" ${key === page.view ? 'aria-current="page"' : ''}>${icon(glyph, 17)}${name}</a>`).join('')}</nav>
      <div class="sidebar-footer"><div class="source-status"><span class="inline"><i class="dot"></i>Connected</span>
        <button type="button" data-action="connect">Manage</button></div></div>
    </aside><div><header class="topbar"><div class="crumbs">
      <button class="btn icon-btn mobile-menu" data-action="menu" aria-label="Toggle navigation" aria-controls="sidebar" aria-expanded="${state.menu}">${icon('menu', 17)}</button>
      <span class="muted">${escape(label)}</span>${icon('right', 12)}<strong>${current}</strong></div>
      <div class="top-actions">
        <button class="btn search-button" data-action="search" aria-label="Search workspace">${icon('search', 16)}<span>Search workspace</span><kbd class="kbd">⌘ K</kbd></button>
        <button class="btn icon-btn" data-action="refresh" aria-label="Refresh data" title="Refresh data">${icon('refresh', 16)}</button>
      </div></header>
      <main id="main" class="content" tabindex="-1">${content}</main></div></div>`;
  if (dailyCountsOpen) app.querySelector('.activity-details')?.setAttribute('open', '');
  draw();
}

function draw() {
  const chart = app.querySelector('.chart');
  if (chart) activityChart(chart, state);
  const stage = app.querySelector('.graph-stage');
  if (stage) dependencyGraph(stage, state.report.dependencyGraph, state.node);
}

async function loadDetail(force = false) {
  const page = locationRoute();
  const selected = selectedDeployment(page);
  const show = ['investigations', 'dependencies'].includes(page.view);
  const linkedId = state.api && /^[0-9a-f-]{36}$/i.test(page.id ?? '') ? page.id : '';
  const key = show ? selected?.id ?? linkedId : '';
  if (!force && key === detailKey) return;
  detailKey = key;
  detailRequest?.abort();
  Object.assign(state, { report: null, reviews: [], advanced: null, historicalRelease: null, currentBaselineId: undefined, detailError: '', node: null });
  if (!key || !state.api || !state.project) return;
  const pending = new AbortController();
  detailRequest = pending;
  try {
    const projectId = state.project.id;
    const historicalRequest = state.deployments.some(deployment => deployment.id === key)
      ? null : state.api.deployment(projectId, key, pending.signal);
    const [report, historical] = await Promise.all([
      state.api.report(projectId, key, pending.signal), historicalRequest,
    ]);
    const [reviews, current] = await Promise.all([
      report.rootCauseAnalysis?.candidates?.length ? state.api.reviews(projectId, key, pending.signal) : [],
      historical ?? (Object.hasOwn(report, 'baselineDeploymentId')
        ? state.api.deployment(projectId, key, pending.signal).catch(() => null) : null),
    ]);
    if (!pending.signal.aborted) {
      Object.assign(state, { report, reviews, historicalRelease: historical?.deployment ?? null,
        currentBaselineId: current?.previousDeploymentId });
      state.summaries.set(key, {
        deploymentId: key, status: report.status, regressionStatus: report.regression?.status,
        candidateCount: report.rootCauseAnalysis?.candidates?.length ?? 0,
        dependencyStatus: report.dependencyGraph?.status,
      });
      async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
      const advanced = await state.api.advanced(projectId, key, pending.signal).catch(() => null);
      if (!pending.signal.aborted) state.advanced = advanced;
    }
  } catch (error) {
    if (!pending.signal.aborted) state.detailError = error.message;
  }
  if (!pending.signal.aborted) async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
}

function disconnect() {
  workspaceRequest?.abort();
  detailRequest?.abort();
  historySearch.cancel();
  quickSearch.cancel();
  detailKey = '';
  Object.assign(state, { api: null, project: null, projects: [], deployments: [], services: [], environments: [],
    summaries: new Map(), evaluation: null, history: emptyHistory(), grafanaUrl: '', queue: 'all',
    report: null, reviews: [], advanced: null, historicalRelease: null, detailError: '',
    filter: '', service: '', environment: '', node: null, menu: false });
  location.hash = route('overview');
  async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
  app.querySelector('#api-token')?.focus();
}

async function loadWorkspace(project, api = state.api, projects = state.projects) {
  workspaceRequest?.abort();
  const request = new AbortController();
  workspaceRequest = request;
  const result = project ? await api.workspace(project.id, request.signal)
    : { deployments: [], summaries: [], evaluation: null, services: [], environments: [] };
  if (request.signal.aborted) return;
  detailRequest?.abort();
  historySearch.cancel();
  detailKey = '';
  if (project?.id !== state.project?.id) {
    Object.assign(state, { filter: '', service: '', environment: '', queue: 'all', history: emptyHistory() });
  }
  Object.assign(state, { api, project, projects, deployments: result.deployments,
    services: result.services, environments: result.environments,
    summaries: new Map(result.summaries.map(s => [s.deploymentId, s])), evaluation: result.evaluation,
    report: null, reviews: [], advanced: null, historicalRelease: null, detailError: '' });
  if (dialog.open) dialog.close();
  loadDetail();
  async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
  if (locationRoute().view === 'deployments') requestHistory(state.history.offset, true);
}

function openDialog(title, body) {
  if (dialog.open) dialog.close();
  dialog.innerHTML = `<header class="panel-head"><h2 id="dialog-title">${escape(title)}</h2>
    <button class="btn ghost icon-btn" type="button" data-action="dismiss" aria-label="Close">${icon('close', 17)}</button></header>
    <div class="panel-body">${body}</div>`;
  dialog.showModal();
}
function connectionDialog() {
  const user = state.authUser;
  const info = user
    ? `Signed in as <strong>${escape(user.username)}</strong> (${escape(user.role)}, via ${escape(user.authMethod)}).`
    : 'Disconnect to clear your credentials from this tab.';
  openDialog('Workspace connection', `<p class="muted">${info}</p>
    <div class="dialog-actions"><button class="btn" type="button" data-action="disconnect">Sign out</button></div>`);
}
function workspaceDialog() {
  openDialog('Switch project', `<div class="search-results">${state.projects.length ? state.projects.map(project =>
    `<button class="btn" data-project="${escape(project.id)}">${icon('stack', 15)} ${escape(project.name)}${project.id === state.project?.id ? icon('check', 14) : ''}</button>`).join(' ')
    : '<p class="muted">No registered projects.</p>'}</div>`);
}

const historySearch = debouncedSearch(async ({ api, project, query, service, environment, offset }, signal) => {
  try {
    const { items, more } = await api.searchDeployments(project, { query, service, environment, limit: pageSize, offset }, signal);
    if (signal.aborted) return;
    state.history = { items, more, offset, loading: false, error: '' };
  } catch (error) {
    if (signal.aborted) return;
    state.history = { ...emptyHistory(), offset, error: error.message };
  }
  updateHistory();
});

function updateHistory() {
  const results = document.querySelector('#release-results');
  if (!results) return;
  results.setAttribute('aria-busy', String(state.history.loading));
  results.innerHTML = deploymentResults(state);
}

function requestHistory(offset = 0, immediate = false) {
  if (!state.project || !state.api) return;
  state.history = { ...emptyHistory(), offset, loading: true };
  updateHistory();
  historySearch.request({ api: state.api, project: state.project.id, query: state.filter.trim(),
    service: state.service, environment: state.environment, offset }, immediate);
}

function searchResults(query, releases) {
  const term = query.trim().toLowerCase();
  const links = Object.entries(pages).filter(([, [name]]) => name.toLowerCase().includes(term))
    .map(([key, [name, glyph]]) => `<a href="${route(key)}">${icon(glyph, 16)}${name}</a>`).join('');
  const matches = releases.map(d => `<a href="${route('investigations', d.id)}">${icon('deploy', 16)}
    <span>${escape(d.serviceKey)} <small>${escape(d.version)} · ${escape(d.environmentKey)}</small></span></a>`).join('');
  return links + matches || '<p class="muted">No matches.</p>';
}

const quickSearch = debouncedSearch(async ({ api, project, query, results }, signal) => {
  try {
    const page = await api.searchDeployments(project, { query, limit: 8, offset: 0 }, signal);
    if (!signal.aborted) results.innerHTML = searchResults(query, page.items);
  } catch (error) {
    if (!signal.aborted) results.innerHTML = `<p class="notice" role="alert">${escape(error.message)}</p>`;
  } finally {
    if (!signal.aborted) results.setAttribute('aria-busy', 'false');
  }
});

function searchDialog() {
  if (!state.api) return;
  quickSearch.cancel();
  openDialog('Search workspace', `<input id="quick-search" class="field" type="search" aria-label="Search pages and deployments" maxlength="150" placeholder="Find a page or release…" autofocus>
    <div class="search-results" id="search-results" aria-live="polite">${searchResults('', state.deployments.slice(0, 5))}</div>`);
}

dialog.addEventListener('close', () => {
  if (!dialog.open) quickSearch.cancel();
});

async function updateInvestigation(button, action) {
  const { api, project, advanced } = state;
  const deployment = detailKey;
  if (!api || !advanced || !deployment) return;
  if (action === 'createIssue' && !window.confirm(
    `Create an issue in ${advanced.repository} with the service, release, environment, and deployment ID?`
  )) return;
  button.disabled = true;
  try {
    const result = await api[action](project.id, deployment);
    if (api === state.api && project === state.project && deployment === detailKey && state.advanced) {
      state.advanced[action === 'generateBrief' ? 'brief' : 'issue'] = result;
      async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
    }
  } catch (error) {
    toast(error.message);
    if (action === 'createIssue' && api === state.api && project === state.project && deployment === detailKey) {
      await loadDetail(true);
    }
  } finally {
    button.disabled = false;
  }
}

const actions = {
  'generate-brief': button => updateInvestigation(button, 'generateBrief'),
  'create-issue': button => updateInvestigation(button, 'createIssue'),
  connect: connectionDialog, workspace: workspaceDialog, search: searchDialog,
  'toggle-auth-mode': () => {
    state.authMode = state.authMode === 'token' ? 'password' : 'token';
    const welcomeEl = app.querySelector('.welcome');
    if (welcomeEl) welcomeEl.outerHTML = welcome();
  },
  dismiss: () => dialog.close(),
  disconnect: async () => {
    const api = state.api;
    dialog.close();
    try { await api?.logout(); } catch {}
    state.authUser = null;
    disconnect();
  },
  menu: () => {
    state.menu = !state.menu;
    async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
    app.querySelector(state.menu ? '.nav-link[aria-current]' : '.mobile-menu')?.focus();
  },
  'reload-detail': () => { loadDetail(true); async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession(); },
  'history-retry': () => requestHistory(state.history.offset, true),
  'history-previous': () => requestHistory(Math.max(0, state.history.offset - pageSize), true),
  'history-next': () => requestHistory(state.history.offset + pageSize, true),
  refresh: async button => {
    button.disabled = true;
    const api = state.api;
    try {
      const projects = await api.projects();
      if (api !== state.api) return;
      const project = projects.find(item => item.id === state.project?.id) ?? projects[0];
      await loadWorkspace(project, api, projects);
      toast('Workspace refreshed');
    }
    catch (error) { if (error.name !== 'AbortError') toast(error.message); }
    finally { button.disabled = false; }
  },
};
document.addEventListener('click', async event => {
  if (event.target.closest('.skip-link')) {
    event.preventDefault();
    document.querySelector('#main')?.focus();
    return;
  }
  const action = event.target.closest('[data-action]');
  if (action) { actions[action.dataset.action]?.(action); return; }
  const link = event.target.closest('a');
  if (link?.hash?.startsWith('#/')) {
    if (dialog.open) dialog.close();
    if (link.hash === location.hash && state.menu) { state.menu = false; async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession(); }
  }
  const projectButton = event.target.closest('[data-project]');
  if (projectButton) {
    if (!state.api) { dialog.close(); return; }
    projectButton.disabled = true;
    const project = state.projects.find(p => p.id === projectButton.dataset.project);
    try {
      await loadWorkspace(project);
      location.hash = route('overview');
      async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
    } catch (error) { toast(error.message); }
    finally { projectButton.disabled = false; }
  }
  const queue = event.target.closest('[data-queue]');
  if (queue) {
    state.queue = queue.dataset.queue;
    if (locationRoute().id) location.hash = route('investigations');
    else { loadDetail(); async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession(); }
  }
  const node = event.target.closest('[data-node]');
  if (node) {
    const clicked = node.dataset.node;
    state.node = state.node === clicked ? null : clicked;
    draw();
    const newButton = [...app.querySelectorAll('[data-node]')].find(button => button.dataset.node === clicked);
    newButton?.focus({ preventScroll: true });
    app.querySelector('#graph-calls').innerHTML = graphCalls(state.report.dependencyGraph, state.node);
  }
  const copy = event.target.closest('[data-copy]');
  if (copy) {
    try { await navigator.clipboard.writeText(copy.dataset.copy); toast('Trace ID copied'); }
    catch { toast(`Trace ID ${copy.dataset.copy}`); }
  }
});
document.addEventListener('input', event => {
  if (event.isComposing) return;
  if (event.target.id === 'release-filter') {
    state.filter = event.target.value;
    requestHistory();
  }
  if (event.target.id === 'quick-search') {
    const query = event.target.value.trim();
    const results = document.querySelector('#search-results');
    quickSearch.cancel();
    if (!query || !state.project) {
      results.setAttribute('aria-busy', 'false');
      results.innerHTML = searchResults(query, query ? [] : state.deployments.slice(0, 5));
      return;
    }
    results.setAttribute('aria-busy', 'true');
    results.innerHTML = '<p class="muted">Searching deployments…</p>';
    quickSearch.request({ api: state.api, project: state.project.id, query, results });
  }
});
document.addEventListener('change', event => {
  const { id, value } = event.target;
  if (id === 'period') { state.days = Number(value); async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession(); document.querySelector('#period')?.focus(); }
  if (id === 'service-filter' || id === 'env-filter') {
    state[id === 'service-filter' ? 'service' : 'environment'] = value;
    requestHistory(0, true);
  }
  if (id === 'graph-release' && value) location.hash = route('dependencies', value);
});
document.addEventListener('submit', async event => {
  const form = event.target;
  if (form.id !== 'connection-form' && !form.dataset.review) return;
  event.preventDefault();
  const submit = form.querySelector('[type="submit"]');
  const data = Object.fromEntries(new FormData(form));
  submit.disabled = true;
  try {
    if (form.id === 'connection-form') {
      let api;
      let profile;
      if (state.authMode === 'token') {
        api = client(data.token.trim());
        profile = await api.me();
      } else {
        api = client();
        profile = state.needsBootstrap
          ? await api.bootstrap(data.username.trim(), data.password)
          : await api.login(data.username.trim(), data.password);
        state.needsBootstrap = false;
      }
      state.authUser = profile;
      const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
      state.grafanaUrl = settings.grafanaUrl;
      await loadWorkspace(projects[0], api, projects);
      window.scrollTo(0, 0);
      app.querySelector('#main')?.focus({ preventScroll: true });
      toast(`Signed in as ${profile.username} (${profile.role})`);
    } else {
      const rank = Number(form.dataset.review);
      const deployment = selectedDeployment();
      const project = state.project;
      const api = state.api;
      if (!api || !project || !deployment) return;
      const review = await api.review(project.id, deployment.id, rank, data);
      const stats = await api.evaluation(project.id);
      if (state.project?.id === project.id && state.api === api) {
        state.evaluation = stats;
        if (selectedDeployment()?.id === deployment.id) {
          state.reviews = [...state.reviews.filter(r => r.candidateRank !== rank), review];
        }
        toast('Review saved');
      }
      async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
    }
  } catch (error) {
    const message = form.querySelector('#connection-error');
    if (message) message.textContent = error.message;
    else toast(error.message);
  } finally {
    submit.disabled = false;
  }
});
document.addEventListener('keydown', event => {
  if (state.api && (event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault();
    searchDialog();
  } else if (event.target.id === 'quick-search' && event.key === 'Enter' && !event.isComposing) {
    const match = document.querySelector('#search-results a');
    if (match) match.click();
  } else if (event.key === 'Escape' && state.menu && !dialog.open) {
    actions.menu();
  }
});
let resizeTimer;
window.addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(draw, 70); });
window.addEventListener('hashchange', () => {
  state.menu = false;
  historySearch.cancel();
  loadDetail();
  async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
  if (locationRoute().view === 'deployments') requestHistory(state.history.offset, true);
  window.scrollTo(0, 0);
});
async function restoreSession() {
  const api = client();
  try {
    const status = await api.bootstrapStatus();
    state.needsBootstrap = !status.initialized;
  } catch {}
  try {
    const profile = await api.me();
    state.authUser = profile;
    const [projects, settings] = await Promise.all([api.projects(), api.settings()]);
    state.grafanaUrl = settings.grafanaUrl;
    await loadWorkspace(projects[0], api, projects);
    return;
  } catch {}
  render();
}
restoreSession();
