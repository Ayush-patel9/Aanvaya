import { client } from './api.js';
import { icon } from './icons.js';
import { debouncedSearch } from './search.js';
import { activityChart, dependencyGraph } from './graphics.js';
import { pages, escape, route, overview, deployments, deploymentResults, investigations, advancedEvidence, dependencies, graphCalls, graphSelectionStatus, evaluation, skeleton, pipelineTimeline, faultTraceIds, traceSettings } from './views.js';

const app = document.querySelector('#app');
const dialog = document.querySelector('#dialog');
const pageSize = 25;
const emptyHistory = () => ({ items: [], offset: 0, more: false, loading: false, error: '' });
const state = {
  projects: [], project: null, deployments: [], services: [], environments: [],
  summaries: new Map(), activity: null, evaluation: null, history: emptyHistory(),
  evaluationRange: {}, evaluationPendingDays: null, evaluationError: '',
  api: null, authUser: null, authMode: 'password', needsBootstrap: false,
  grafanaUrl: '', tempoDatasourceUid: '', capabilities: {}, connection: navigator.onLine ? 'Connected' : 'Offline', days: 7, evaluationDays: 0, service: '', environment: '', filter: '', queue: 'all',
  report: null, reviews: [], advanced: null, historicalRelease: null, detailLoading: false, detailError: '', node: null, menu: false,
};
let workspaceRequest;
let evaluationRequest;
let detailRequest;
let detailKey = '';
let detailPoll;
let toastTimer;
let restoringSession = true;
const pendingReviews = new Map();

function locationRoute() {
  const [path, query] = location.hash.split('?');
  const [, view, id] = path.split('/');
  return { view: Object.hasOwn(pages, view) ? view : 'overview', id,
    projectId: new URLSearchParams(query).get('project') };
}

function routedProject(projects) {
  return projects.find(project => project.id === locationRoute().projectId);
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
  return `<a class="brand" href="${route('overview', null, state.project?.id)}"><picture>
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

const evidenceRoots = [];
let unmountBrief;
let investigationModule;

function loadInvestigationModule() {
  investigationModule ??= import('./investigation-react.js').catch(() => null);
  return investigationModule;
}

function render() {
  for (const unmount of evidenceRoots.splice(0)) unmount();
  unmountBrief?.();
  unmountBrief = undefined;
  if (restoringSession && !state.api) {
    if (!app.firstElementChild) app.innerHTML = `<main class="welcome" id="main">
      <div class="welcome-shell session-shell"><section class="welcome-form">
        ${brand()}${skeleton('Checking your session', 'detail')}
      </section><div class="welcome-flow" aria-hidden="true"></div></div>
    </main>`;
    return;
  }
  if (!state.api) {
    document.title = 'Aanvaya';
    if (!app.querySelector('#connection-form')) app.innerHTML = welcome();
    return;
  }

  const dailyCountsOpen = app.querySelector('.activity-details')?.open;
  const page = locationRoute();
  const selected = selectedDeployment(page);
  const current = pages[page.view][0];
  const project = state.project;
  const label = project?.name ?? 'No project selected';
  const otherProject = page.projectId && page.projectId !== project?.id;
  document.title = `${current} | Aanvaya`;
  const views = { overview, deployments, investigations, dependencies, evaluation };
  const pending = [...pendingReviews.values()].filter(save => save.api === state.api && save.deployment === selected?.id);
  const viewState = pending.length ? { ...state, pendingReviewRanks: new Set(pending.map(save => save.draft.candidateRank)),
    reviews: [...pending.map(save => save.draft), ...state.reviews.filter(review =>
      !pending.some(save => save.draft.candidateRank === review.candidateRank))] } : state;
  let content;
  if (otherProject) {
    content = routedProject(state.projects) ? skeleton('Loading project', 'detail')
      : `<div class="heading"><div><h1>Project unavailable</h1><p>This link points to a project you cannot open in this session.</p></div></div>
        <a class="btn" href="${route('overview', null, project?.id)}">Back to overview ${icon('arrow', 14)}</a>`;
  } else {
    content = project ? views[page.view](viewState, selected)
    : `<div class="heading"><div><h1>No projects yet</h1><p>Register a project and its deployment targets to start monitoring releases.</p></div></div>
      ${state.authUser?.role === 'ADMIN' ? '<button type="button" class="btn primary" data-action="create-project">Create project</button>'
        : '<p class="muted">A workspace administrator can register a project and grant access.</p>'}`;
  }

  app.innerHTML = `<div class="shell"><aside class="sidebar ${state.menu ? 'open' : ''}" id="sidebar" aria-label="Sidebar">
      ${brand(true)}
      <button class="workspace" type="button" data-action="workspace" aria-label="Switch project, ${escape(label)}">
        <span class="avatar">${escape(label.trim().split(/\s+/).slice(0, 2).map(word => word[0]).join('').toUpperCase())}</span>
        <span><strong>${escape(label)}</strong><small>${escape(project?.repository ?? 'Workspace')}</small></span>${icon('down', 13)}
      </button>
      <nav aria-label="Main navigation">${Object.entries(pages).map(([key, [name, glyph]]) =>
        `<a class="nav-link" href="${route(key, null, project?.id)}" ${key === page.view ? 'aria-current="page"' : ''}>${icon(glyph, 17)}${name}</a>`).join('')}</nav>
      <div class="sidebar-footer"><div class="source-status"><span class="inline" id="connection-status" role="status" data-status="${state.connection}"><i class="dot"></i>${state.connection}</span>
        <button type="button" data-action="connect">Manage</button></div></div>
    </aside><div><header class="topbar"><div class="crumbs">
      <button class="btn icon-btn mobile-menu" data-action="menu" aria-label="Toggle navigation" aria-controls="sidebar" aria-expanded="${state.menu}">${icon('menu', 17)}</button>
      <span class="muted">${escape(label)}</span>${icon('right', 12)}<strong>${current}</strong></div>
      <div class="top-actions">
        <button class="btn search-button" data-action="search" aria-label="Search workspace">${icon('search', 16)}<span>Search workspace</span><kbd class="kbd">${/Mac|iPhone|iPad/.test(navigator.platform) ? '⌘ K' : 'Ctrl K'}</kbd></button>
        <button class="btn icon-btn" data-action="refresh" aria-label="Refresh data" title="Refresh data">${icon('refresh', 16)}</button>
      </div></header>
      <main id="main" class="content" tabindex="-1">${content}</main></div></div>`;
  if (dailyCountsOpen) app.querySelector('.activity-details')?.setAttribute('open', '');
  draw();
  const metrics = app.querySelector('.evidence-metrics');
  const candidates = [...app.querySelectorAll('[data-candidate-summary]')];
  if (metrics || candidates.length) {
    const report = state.report;
    loadInvestigationModule().then(module => {
      if (!module || report !== state.report) return;
      if (metrics?.isConnected) evidenceRoots.push(module.mountMetrics(metrics, report));
      for (const candidate of candidates) {
        if (!candidate.isConnected) continue;
        const index = Number(candidate.dataset.candidateSummary);
        evidenceRoots.push(module.mountCandidate(candidate, report.rootCauseAnalysis.candidates[index], index + 1));
      }
    });
  }
  mountBrief();
}

function draw() {
  const chart = app.querySelector('.chart');
  if (chart) activityChart(chart, state);
  const stage = app.querySelector('.graph-stage');
  if (stage) dependencyGraph(stage, state.report.dependencyGraph, state.node, selectedDeployment()?.serviceKey, faultTraceIds(state.report));
}

function renderAdvancedEvidence() {
  const timeline = app.querySelector('#pipeline-timeline');
  if (timeline) timeline.innerHTML = pipelineTimeline(state.report, selectedDeployment(), state.advanced?.processing);
  const evidence = app.querySelector('#advanced-evidence');
  if (!evidence) return;
  unmountBrief?.();
  unmountBrief = undefined;
  evidence.innerHTML = advancedEvidence(state);
  mountBrief();
}

function mountBrief() {
  const container = app.querySelector('[data-ai-brief]');
  const brief = state.advanced?.brief;
  if (!container || !brief) return;
  loadInvestigationModule().then(module => {
    if (module && container.isConnected && brief === state.advanced?.brief) {
      unmountBrief = module.mountBrief(container, brief);
    }
  });
}

async function loadDetail(force = false, background = false) {
  const page = locationRoute();
  const selected = selectedDeployment(page);
  const show = ['investigations', 'dependencies'].includes(page.view);
  const inProject = !page.projectId || page.projectId === state.project?.id;
  const linkedId = state.api && /^[0-9a-f-]{36}$/i.test(page.id ?? '') ? page.id : '';
  const key = show && inProject ? selected?.id ?? linkedId : '';
  if (!force && key === detailKey) return;
  clearTimeout(detailPoll);
  detailKey = key;
  detailRequest?.abort();
  if (!background) Object.assign(state, { report: null, reviews: [], advanced: null, historicalRelease: null, currentBaselineId: undefined, detailError: '', node: null, briefError: '' });
  const canLoad = Boolean(key && state.api && state.project);
  state.detailLoading = canLoad && !background;
  if (!canLoad) return;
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
      Object.assign(state, { detailLoading: false, report, reviews, historicalRelease: historical?.deployment ?? null,
        currentBaselineId: current?.previousDeploymentId, detailError: '' });
      if (historical?.deployment) {
        state.deployments = [...state.deployments, historical.deployment]
          .sort((left, right) => Date.parse(right.deployedAt) - Date.parse(left.deployedAt));
      }
      state.summaries.set(key, {
        deploymentId: key, status: report.status, regressionStatus: report.regression?.status,
        candidateCount: report.rootCauseAnalysis?.candidates?.length ?? 0,
        dependencyStatus: report.dependencyGraph?.status,
      });
      render();
      if (report.status === 'PENDING') detailPoll = setTimeout(() => loadDetail(true, true), 5000);
      else if (background) loadEvaluation();
      const advanced = await state.api.advanced(projectId, key, pending.signal).catch(() => null);
      if (!pending.signal.aborted) {
        state.advanced = advanced;
        renderAdvancedEvidence();
      }
      return;
    }
  } catch (error) {
    if (!pending.signal.aborted && background) {
      detailPoll = setTimeout(() => loadDetail(true, true), 10000);
      return;
    }
    if (!pending.signal.aborted) state.detailError = error.message;
  }
  if (!pending.signal.aborted) { state.detailLoading = false; render(); }
}

function connectionStatus(status) {
  state.connection = status;
  const indicator = app.querySelector('#connection-status');
  if (indicator) {
    indicator.dataset.status = status;
    indicator.lastChild.textContent = status;
  }
}

window.addEventListener('offline', () => connectionStatus('Offline'));
window.addEventListener('online', () => connectionStatus('Reconnecting'));

function disconnect() {
  clearTimeout(detailPoll);
  if (dialog.open) dialog.close();
  dialog.replaceChildren();
  workspaceRequest?.abort();
  evaluationRequest?.abort();
  clearTimeout(detailPoll);
  detailRequest?.abort();
  historySearch.cancel();
  quickSearch.cancel();
  detailKey = '';
  pendingReviews.clear();
  Object.assign(state, { api: null, project: null, projects: [], deployments: [], services: [], environments: [],
    summaries: new Map(), activity: null, evaluation: null, history: emptyHistory(), grafanaUrl: '', queue: 'all',
    evaluationDays: 0, evaluationRange: {}, evaluationPendingDays: null, evaluationError: '',
    report: null, reviews: [], advanced: null, historicalRelease: null, detailLoading: false, detailError: '',
    filter: '', service: '', environment: '', node: null, menu: false });
  location.hash = route('overview');
  render();
  app.querySelector('#api-token')?.focus();
}

async function loadWorkspace(project, api = state.api, projects = state.projects, routeProjectId) {
  workspaceRequest?.abort();
  const request = new AbortController();
  workspaceRequest = request;
  const result = project ? await api.workspace(project.id, request.signal)
    : { deployments: [], summaries: [], activity: null, services: [], environments: [] };
  if (request.signal.aborted || (routeProjectId && locationRoute().projectId !== routeProjectId)) return;
  clearTimeout(detailPoll);
  detailRequest?.abort();
  historySearch.cancel();
  detailKey = '';
  if (project?.id !== state.project?.id) {
    Object.assign(state, { filter: '', service: '', environment: '', queue: 'all', history: emptyHistory() });
    Object.assign(state, { evaluation: null, evaluationDays: 0, evaluationRange: {},
      evaluationPendingDays: null, evaluationError: '' });
  }
  connectionStatus('Connected');
  Object.assign(state, { api, project, projects, capabilities: result.capabilities ?? {}, deployments: result.deployments,
    services: result.services, environments: result.environments, activity: result.activity,
    summaries: new Map(result.summaries.map(s => [s.deploymentId, s])),
    report: null, reviews: [], advanced: null, historicalRelease: null, detailLoading: false, detailError: '' });
  if (dialog.open) dialog.close();
  loadDetail();
  loadEvaluation();
  render();
  if (locationRoute().view === 'deployments') requestHistory(state.history.offset, true);
}

async function loadEvaluation(days = state.evaluationPendingDays ?? state.evaluationDays) {
  evaluationRequest?.abort();
  const { api, project } = state;
  if (!api || !project) return;
  const request = new AbortController();
  evaluationRequest = request;
  const now = Date.now();
  const range = days > 0
    ? { from: new Date(now - days * 86_400_000).toISOString(), to: new Date(now).toISOString() }
    : {};
  const renderEvaluation = () => {
    if (locationRoute().view !== 'evaluation') return;
    const focused = document.activeElement?.id === 'evaluation-period';
    render();
    if (focused) app.querySelector('#evaluation-period')?.focus();
  };
  Object.assign(state, { evaluationPendingDays: days, evaluationError: '' });
  renderEvaluation();
  try {
    const stats = await api.evaluation(project.id, range, request.signal);
    if (!request.signal.aborted) {
      Object.assign(state, { evaluation: stats, evaluationDays: days, evaluationRange: range });
    }
  } catch (error) {
    if (!request.signal.aborted) state.evaluationError = error.message;
  } finally {
    if (!request.signal.aborted) {
      state.evaluationPendingDays = null;
      renderEvaluation();
    }
  }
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
    : '<p class="muted">No registered projects.</p>'}</div>
    ${state.authUser?.role === 'ADMIN' ? '<div class="dialog-actions"><button class="btn primary" data-action="create-project">Create project</button></div>' : ''}`);
}

const setupField = (name, label, attributes = '') =>
  `<label>${label}<input class="field" name="${name}" ${attributes} required></label>`;

function setupDialog(action, title, fields) {
  openDialog(title, `<form id="setup-form" data-setup="${action}" class="setup-form">${fields}
    <p role="alert" class="setup-error"></p><button class="btn primary" type="submit">${title}</button></form>`);
}

function createProjectDialog() {
  setupDialog('project', 'Create project',
    setupField('name', 'Project name', 'maxlength="120"') +
    setupField('slug', 'Project slug', 'maxlength="63" pattern="[a-z0-9]+(?:-[a-z0-9]+)*"') +
    setupField('repository', 'GitHub repository (owner/name)', 'maxlength="150"'));
}

function targetDialog() {
  setupDialog('target', 'Register deployment target',
    '<label>Target type<select name="kind"><option value="services">Service</option><option value="environments">Environment</option></select></label>' +
    setupField('key', 'Target name', 'maxlength="63" pattern="[a-z0-9]+(?:-[a-z0-9]+)*"'));
}

function ingestDialog() {
  const select = (name, label, items) => `<label>${label}<select name="${name}" required>${items.map(({key}) =>
    `<option value="${escape(key)}">${escape(key)}</option>`).join('')}</select></label>`;
  setupDialog('deployment', 'Report deployment',
    select('serviceKey', 'Service', state.services) + select('environmentKey', 'Environment', state.environments) +
    setupField('externalDeploymentId', 'Deployment ID', 'maxlength="200"') +
    setupField('version', 'Release version', 'maxlength="150"') +
    setupField('commitSha', 'Commit SHA', 'pattern="[0-9a-fA-F]{40}|[0-9a-fA-F]{64}"') +
    setupField('deployedAt', 'Deployed at (ISO 8601 with time zone)', 'maxlength="40"') +
    setupField('token', 'Project ingestion token', 'type="password" autocomplete="off"'));
  dialog.querySelector('[name="deployedAt"]').value = new Date().toISOString();
}

async function saveSetup(action, data) {
  const { api, project } = state;
  if (action === 'project') {
    const next = await api.createProject(data);
    if (api !== state.api) return;
    const projects = [...state.projects, next.project];
    let setupReady = false;
    try {
      await loadWorkspace(next.project, api, projects);
      setupReady = state.project?.id === next.project.id;
      if (setupReady) location.hash = route('overview', null, next.project.id);
    } catch {
      if (api !== state.api) return;
      state.projects = projects;
      render();
    }
    if (api !== state.api) return;
    openDialog('Project created', `<p>Copy this ingestion token now to use in your deployment workflow or to report a deployment here.</p>
      <input class="field" aria-label="New ingestion token" readonly value="${escape(next.ingestionToken)}">
      ${setupReady ? '<div class="dialog-actions"><button class="btn" data-action="register-target">Register deployment target</button></div>'
        : '<p>Close this dialog and use the project switcher to resume setup.</p>'}`);
    return;
  }
  if (action === 'target') {
    await api.registerTarget(project.id, data.kind, data.key);
    if (api !== state.api || project.id !== state.project?.id) return;
    await loadWorkspace(project);
    toast('Deployment target registered');
  } else {
    const { token, ...deployment } = data;
    const saved = await client(token.trim()).reportDeployment(project.id, { ...deployment, repository: project.repository });
    if (api !== state.api || project.id !== state.project?.id) return;
    await loadWorkspace(project);
    location.hash = route('investigations', saved.id, project.id);
    toast('Deployment recorded');
  }
}

const historySearch = debouncedSearch(async ({ api, project, query, service, environment, offset }, signal) => {
  try {
    const { items, more } = await api.searchDeployments(project, { query, service, environment, limit: pageSize, offset }, signal);
    if (signal.aborted) return;
    const missing = items.filter(deployment => !state.summaries.has(deployment.id)).map(deployment => deployment.id);
    if (missing.length) {
      const summaries = await api.investigationSummaries(project, missing, signal);
      if (signal.aborted) return;
      for (const summary of summaries) state.summaries.set(summary.deploymentId, summary);
    }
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
  state.history = { ...state.history, loading: true, error: '' };
  updateHistory();
  historySearch.request({ api: state.api, project: state.project.id, query: state.filter.trim(),
    service: state.service, environment: state.environment, offset }, immediate);
}

function searchResults(query, releases) {
  const term = query.trim().toLowerCase();
  const links = Object.entries(pages).filter(([, [name]]) => name.toLowerCase().includes(term))
    .map(([key, [name, glyph]]) => `<a href="${route(key, null, state.project?.id)}">${icon(glyph, 16)}${name}</a>`).join('');
  const matches = releases.map(d => `<a href="${route('investigations', d.id, state.project?.id)}">${icon('deploy', 16)}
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
  if (!dialog.open) {
    quickSearch.cancel();
    dialog.replaceChildren();
  }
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
      state.briefError = '';
      state.advanced[action === 'generateBrief' ? 'brief' : 'issue'] = result;
      renderAdvancedEvidence();
    }
  } catch (error) {
    if (action === 'generateBrief' && api === state.api && project === state.project && deployment === detailKey) {
      state.briefError = error.message;
      renderAdvancedEvidence();
    } else toast(error.message);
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
  'create-project': createProjectDialog, 'register-target': targetDialog, 'report-deployment': ingestDialog,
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
    render();
    app.querySelector(state.menu ? '.nav-link[aria-current]' : '.mobile-menu')?.focus();
  },
  'reload-detail': () => { loadDetail(true); render(); },
  'history-retry': () => requestHistory(state.history.offset, true),
  'history-clear': () => {
    Object.assign(state, { filter: '', service: '', environment: '' });
    requestHistory(0, true);
    render();
    app.querySelector('#release-filter')?.focus();
  },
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
    catch (error) {
      if (error.name !== 'AbortError' && api === state.api) {
        connectionStatus(navigator.onLine ? 'Refresh failed' : 'Offline');
        toast(error.message);
      }
    }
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
    if (link.hash === location.hash && state.menu) { state.menu = false; render(); }
  }
  const projectButton = event.target.closest('[data-project]');
  if (projectButton) {
    dialog.close();
    if (state.api) location.hash = route('overview', null, projectButton.dataset.project);
    return;
  }
  const queue = event.target.closest('[data-queue]');
  if (queue) {
    state.queue = queue.dataset.queue;
    if (locationRoute().id) location.hash = route('investigations', null, state.project?.id);
    else { loadDetail(); render(); }
  }
  const node = event.target.closest('[data-node]');
  if (node) {
    const clicked = node.dataset.node;
    state.node = state.node === clicked ? null : clicked;
    draw();
    const newButton = [...app.querySelectorAll('[data-node]')].find(button => button.dataset.node === clicked);
    newButton?.focus({ preventScroll: true });
    app.querySelector('#graph-calls').innerHTML = graphCalls(state.report.dependencyGraph, state.node, traceSettings(state, selectedDeployment()), faultTraceIds(state.report));
    const status = app.querySelector('#graph-selection-status');
    if (status) status.textContent = graphSelectionStatus(state.report.dependencyGraph, state.node);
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
document.addEventListener('change', async event => {
  const { id, value } = event.target;
  if (id === 'period') { state.days = Number(value); render(); document.querySelector('#period')?.focus(); }
  if (id === 'evaluation-period') loadEvaluation(Number(value));
  if (id === 'service-filter' || id === 'env-filter') {
    state[id === 'service-filter' ? 'service' : 'environment'] = value;
    requestHistory(0, true);
  }
  if (id === 'graph-release' && value) location.hash = route('dependencies', value, state.project?.id);
});
async function saveReview({ api, projectId, deployment, rank, data, form }) {
  const key = `${projectId}/${deployment}/${rank}`;
  if (pendingReviews.has(key)) return;
  const save = { api, deployment, draft: { ...data, candidateRank: rank } };
  const previous = state.reviews.find(review => review.candidateRank === rank);
  const currentProject = () => state.api === api && state.project?.id === projectId;
  const currentDetail = () => currentProject() && detailKey === deployment;

  function updateForm(target, review, saving) {
    if (!target) return;
    target.elements.verdict.value = review?.verdict ?? '';
    target.elements.note.value = review?.note ?? '';
    for (const control of target.elements) control.disabled = saving;
    target.querySelector('button').textContent = saving ? 'Saving…' : 'Save review';
  }

  pendingReviews.set(key, save);
  updateForm(form, save.draft, true);
  let saved = false;
  let result;
  try {
    result = await api.review(projectId, deployment, rank, data);
    saved = true;
    if (currentDetail()) {
      state.reviews = [...state.reviews.filter(review => review.candidateRank !== rank), result];
    }
    if (currentProject()) toast('Review saved');
  } catch (error) {
    if (currentProject()) toast(`Review could not be saved. ${error.message}`);
  } finally {
    if (pendingReviews.get(key) === save) pendingReviews.delete(key);
    if (currentDetail()) updateForm(app.querySelector(`[data-review="${rank}"]`), saved ? result : previous, false);
  }

  if (saved && currentProject()) loadEvaluation();
}

document.addEventListener('submit', async event => {
  const form = event.target;
  if (form.id !== 'connection-form' && !form.dataset.review && !form.dataset.setup) return;
  event.preventDefault();
  const submit = form.querySelector('[type="submit"]');
  const data = Object.fromEntries(new FormData(form));
  submit.disabled = true;
  try {
    if (form.dataset.setup) {
      await saveSetup(form.dataset.setup, data);
    } else if (form.id === 'connection-form') {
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
      state.tempoDatasourceUid = settings.tempoDatasourceUid;
      await loadWorkspace(routedProject(projects) ?? projects[0], api, projects);
      window.scrollTo(0, 0);
      app.querySelector('#main')?.focus({ preventScroll: true });
      toast(`Signed in as ${profile.username} (${profile.role})`);
    } else {
      const rank = Number(form.dataset.review);
      const deployment = selectedDeployment();
      const project = state.project;
      const api = state.api;
      if (!api || !project || !deployment) return;
      await saveReview({ api, projectId: project.id, deployment: deployment.id, rank, data, form });
    }
  } catch (error) {
    const message = form.querySelector('#connection-error, .setup-error');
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
  } else if (event.target.matches?.('[data-node]') && ['ArrowRight', 'ArrowDown', 'ArrowLeft', 'ArrowUp', 'Home', 'End', 'Escape'].includes(event.key)) {
    const nodes = [...app.querySelectorAll('[data-node]')];
    if (!nodes.length) return;
    if (event.key === 'Escape') {
      if (state.node) {
        event.preventDefault();
        const previous = state.node;
        state.node = null;
        draw();
        const restored = [...app.querySelectorAll('[data-node]')].find(button => button.dataset.node === previous);
        restored?.focus({ preventScroll: true });
        const calls = app.querySelector('#graph-calls');
        if (calls) calls.innerHTML = graphCalls(state.report.dependencyGraph, null, traceSettings(state, selectedDeployment()), faultTraceIds(state.report));
        const status = app.querySelector('#graph-selection-status');
        if (status) status.textContent = graphSelectionStatus(state.report.dependencyGraph, null);
      }
      return;
    }
    event.preventDefault();
    const currentIndex = nodes.indexOf(event.target);
    let nextIndex = 0;
    if (event.key === 'ArrowRight' || event.key === 'ArrowDown') nextIndex = (currentIndex + 1) % nodes.length;
    else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') nextIndex = (currentIndex - 1 + nodes.length) % nodes.length;
    else if (event.key === 'End') nextIndex = nodes.length - 1;
    const nextButton = nodes[nextIndex];
    nextButton?.focus({ preventScroll: matchMedia('(prefers-reduced-motion: reduce)').matches });
  } else if (event.key === 'Escape' && state.menu && !dialog.open) {
    actions.menu();
  }
});
let resizeTimer;
window.addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(draw, 70); });
window.addEventListener('hashchange', async () => {
  state.menu = false;
  const project = routedProject(state.projects);
  if (project && project.id !== state.project?.id) {
    render();
    try { await loadWorkspace(project, state.api, state.projects, project.id); }
    catch (error) {
      if (error.name !== 'AbortError' && locationRoute().projectId === project.id) {
        location.hash = route('overview', null, state.project?.id);
        toast(error.message);
      }
    }
    return;
  }
  historySearch.cancel();
  loadDetail();
  render();
  if (locationRoute().view === 'deployments') requestHistory(state.history.offset, true);
  window.scrollTo(0, 0);
  if (state.api && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
    app.querySelector('#main')?.animate([{ opacity: 0.55 }, { opacity: 1 }], { duration: 150, easing: 'ease-out' });
  }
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
      state.tempoDatasourceUid = settings.tempoDatasourceUid;
    await loadWorkspace(routedProject(projects) ?? projects[0], api, projects);
  } catch {}
  restoringSession = false;
  if (!state.api) render();
}
render();
restoreSession();
