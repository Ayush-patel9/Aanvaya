import { client } from './api.js';
import { icon } from './icons.js';
import { sampleProject, sampleDeployments, sampleSummaries, sampleReport } from './sample.js';
import { activityChart, dependencyGraph } from './graphics.js';
import { pages, escape, route, overview, deployments, deploymentResults, investigations, dependencies, graphCalls, evaluation } from './views.js';

const app = document.querySelector('#app');
const dialog = document.querySelector('#dialog');
const sampleReviews = new Map();
const state = {
  projects: [sampleProject], project: sampleProject, deployments: sampleDeployments,
  summaries: new Map(sampleSummaries.map(s => [s.deploymentId, s])), evaluation: null,
  api: null, grafanaUrl: '', days: 7, service: '', environment: '', filter: '', queue: 'all',
  report: null, reviews: [], advanced: null, historicalRelease: null, detailError: '', workspaceError: '', node: null, menu: false,
};
let workspaceRequest;
let detailRequest;
let detailKey = '';
let toastTimer;
let frame;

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

function sampleEvaluation() {
  const all = [...sampleReviews.values()].flat();
  const top = all.filter(r => r.candidateRank === 1 && r.verdict !== 'UNSURE');
  const confirmed = top.filter(r => r.verdict === 'CONFIRMED').length;
  return { candidates: 4, reviewed: all.length, topCandidateDecisions: top.length,
    confirmed: all.filter(r => r.verdict === 'CONFIRMED').length,
    rejected: all.filter(r => r.verdict === 'REJECTED').length, unsure: all.filter(r => r.verdict === 'UNSURE').length,
    reviewCoverage: all.length / 4, topCandidateConfirmationRate: top.length ? confirmed / top.length : null };
}

function render() {
  const dailyCountsOpen = app.querySelector('.activity-details')?.open;
  const page = locationRoute();
  const selected = selectedDeployment(page);
  const current = pages[page.view][0];
  const project = state.project;
  const label = project?.name ?? 'No project selected';
  document.title = `${current} · ReleaseLens`;
  const views = { overview, deployments, investigations, dependencies, evaluation };
  const content = !project ? `<div class="heading"><div><div class="eyebrow">Workspace</div><h1>No projects yet</h1><p>Register a project and its deployment targets to start monitoring releases.</p></div></div>`
    : views[page.view](state, selected);

  app.innerHTML = `<div class="shell"><aside class="sidebar ${state.menu ? 'open' : ''}" id="sidebar" aria-label="Sidebar">
      <a class="brand" href="${route('overview')}"><img src="./mark.svg" alt="">ReleaseLens</a>
      <button class="workspace" type="button" data-action="workspace" aria-label="Switch project">
        <span class="avatar">${escape(label.split(' ').slice(0, 2).map(word => word[0]).join('').toUpperCase())}</span>
        <span><strong>${escape(label)}</strong><small>${escape(project?.repository ?? 'Select a project')}</small></span>${icon('down', 13)}
      </button>
      <div class="nav-label">WORKSPACE</div>
      <nav aria-label="Main navigation">${Object.entries(pages).map(([key, [name, glyph]]) =>
        `<a class="nav-link" href="${route(key)}" ${key === page.view ? 'aria-current="page"' : ''}>${icon(glyph, 16)}${name}</a>`).join('')}</nav>
      <div class="sidebar-footer"><div class="source-status"><span class="inline"><i class="dot ${state.api ? '' : 'demo'}"></i>${state.api ? 'Live workspace' : 'Sample workspace'}</span>
        <button type="button" data-action="connect">${state.api ? 'Manage' : 'Connect'}</button></div></div>
    </aside><div><header class="topbar"><div class="crumbs">
      <button class="btn icon-btn mobile-menu" data-action="menu" aria-label="Toggle navigation" aria-controls="sidebar" aria-expanded="${state.menu}">${icon('menu', 17)}</button>
      <span class="muted">${escape(label)}</span>${icon('right', 12)}<strong>${current}</strong></div>
      <div class="top-actions">${state.api ? '' : '<span class="badge info mobile-sample">Sample</span>'}<button class="btn search-button" data-action="search" aria-label="Search workspace">${icon('search', 15)}<span>Search</span><kbd class="kbd">⌘ K</kbd></button>
      ${state.api ? `<button class="btn icon-btn" data-action="refresh" aria-label="Refresh data" title="Refresh data">${icon('refresh', 16)}</button>`
        : `<button class="btn" data-action="connect" aria-label="Connect API">${icon('key', 15)}<span class="connect-label">Connect API</span></button>`}</div></header>
      <main id="main" class="content" tabindex="-1"><div class="page-enter">
      ${state.workspaceError ? `<div class="notice" role="alert">${escape(state.workspaceError)}</div>` : ''}${content}
      </div></main></div></div>`;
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
  if (!key) return;
  if (!state.api) {
    state.report = sampleReport(selected);
    state.reviews = sampleReviews.get(key) ?? [];
    return;
  }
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
      render();
      const advanced = await state.api.advanced(projectId, key, pending.signal).catch(() => null);
      if (!pending.signal.aborted) state.advanced = advanced;
    }
  } catch (error) {
    if (!pending.signal.aborted) state.detailError = error.message;
  }
  if (!pending.signal.aborted) render();
}

function loadSample() {
  workspaceRequest?.abort();
  detailRequest?.abort();
  detailKey = '';
  Object.assign(state, { api: null, project: sampleProject, projects: [sampleProject], deployments: sampleDeployments,
    summaries: new Map(sampleSummaries.map(s => [s.deploymentId, s])), evaluation: sampleEvaluation(),
    report: null, reviews: [], advanced: null, historicalRelease: null, workspaceError: '', detailError: '', filter: '', service: '', environment: '' });
  location.hash = route('overview');
  render();
}

async function loadWorkspace(project, api = state.api, projects = state.projects) {
  workspaceRequest?.abort();
  const request = new AbortController();
  workspaceRequest = request;
  const result = project ? await api.workspace(project.id, request.signal) : { deployments: [], summaries: [], evaluation: null };
  if (request.signal.aborted) return;
  detailRequest?.abort();
  detailKey = '';
  Object.assign(state, { api, project, projects, deployments: result.deployments,
    summaries: new Map(result.summaries.map(s => [s.deploymentId, s])), evaluation: result.evaluation,
    report: null, reviews: [], advanced: null, historicalRelease: null, detailError: '', workspaceError: '' });
  if (dialog.open) dialog.close();
  loadDetail();
  render();
}

function openDialog(title, body) {
  if (dialog.open) dialog.close();
  dialog.innerHTML = `<header class="panel-head"><h2 id="dialog-title">${escape(title)}</h2>
    <button class="btn ghost icon-btn" type="button" data-action="dismiss" aria-label="Close">${icon('close', 17)}</button></header>
    <div class="panel-body">${body}</div>`;
  dialog.showModal();
}
function connectionDialog() {
  openDialog(state.api ? 'API connection' : 'Connect ReleaseLens',
    `<p class="muted">Enter the administrator token for this ReleaseLens server. Reloading the page clears the token.</p>
    <form id="connection-form"><label for="api-token">Administrator token</label><input id="api-token" class="field" name="token" type="password" required autocomplete="off" autofocus>
    <p id="connection-error" role="alert" class="muted"></p>
    <div class="dialog-actions">${state.api ? '<button class="btn" type="button" data-action="disconnect">Disconnect</button>' : ''}
    <button class="btn primary" type="submit">Connect</button></div></form>`);
}
function workspaceDialog() {
  openDialog('Switch project', `<div class="search-results">${state.projects.length ? state.projects.map(project =>
    `<button class="btn" data-project="${escape(project.id)}">${icon('stack', 15)} ${escape(project.name)}${project.id === state.project?.id ? icon('check', 14) : ''}</button>`).join(' ')
    : '<p class="muted">No registered projects.</p>'}</div>
    ${state.api ? '' : '<div class="dialog-actions"><button class="btn primary" data-action="connect">Connect API</button></div>'}`);
}
function searchResults(query = '') {
  const term = query.trim().toLowerCase();
  return Object.entries(pages).filter(([, [name]]) => name.toLowerCase().includes(term)).map(([key, [name, glyph]]) =>
    `<a href="${route(key)}">${icon(glyph, 15)}${name}</a>`).join('') + state.deployments
    .filter(d => `${d.serviceKey} ${d.version} ${d.commitSha}`.toLowerCase().includes(term)).slice(0, 8)
    .map(d => `<a href="${route('investigations', d.id)}">${icon('deploy', 15)}${escape(d.serviceKey)} <small>${escape(d.version)}</small></a>`).join('');
}
function searchDialog() {
  openDialog('Search workspace', `<input id="quick-search" class="field" type="search" aria-label="Search pages and deployments" placeholder="Find a page or release…" autofocus>
    <div class="search-results" id="search-results">${searchResults()}</div>`);
}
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
      render();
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
  dismiss: () => dialog.close(), disconnect: () => { dialog.close(); loadSample(); },
  menu: () => { state.menu = !state.menu; render(); app.querySelector('.mobile-menu')?.focus(); },
  'reload-detail': () => { loadDetail(true); render(); },
  refresh: async button => {
    button.disabled = true;
    try { await loadWorkspace(state.project); toast('Workspace refreshed'); }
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
    if (link.hash === location.hash && state.menu) { state.menu = false; render(); }
  }
  const projectButton = event.target.closest('[data-project]');
  if (projectButton) {
    if (!state.api) { dialog.close(); return; }
    projectButton.disabled = true;
    const project = state.projects.find(p => p.id === projectButton.dataset.project);
    try {
      await loadWorkspace(project);
      state.filter = state.service = state.environment = '';
      location.hash = route('overview');
      render();
    } catch (error) { toast(error.message); }
    finally { projectButton.disabled = false; }
  }
  const queue = event.target.closest('[data-queue]');
  if (queue) {
    state.queue = queue.dataset.queue;
    if (locationRoute().id) location.hash = route('investigations');
    else { loadDetail(); render(); }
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
  if (event.target.id === 'release-filter') {
    state.filter = event.target.value;
    document.querySelector('#release-results').innerHTML = deploymentResults(state);
  }
  if (event.target.id === 'quick-search') {
    document.querySelector('#search-results').innerHTML = searchResults(event.target.value) || '<p class="muted">No matches</p>';
  }
});
document.addEventListener('change', event => {
  const { id, value } = event.target;
  if (id === 'period') { state.days = Number(value); render(); document.querySelector('#period')?.focus(); }
  if (id === 'service-filter' || id === 'env-filter') {
    state[id === 'service-filter' ? 'service' : 'environment'] = value;
    document.querySelector('#release-results').innerHTML = deploymentResults(state);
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
      const api = client(data.token.trim());
      const projects = await api.projects();
      state.grafanaUrl = (await api.settings()).grafanaUrl;
      await loadWorkspace(projects[0], api, projects);
      toast('Connected to ReleaseLens');
    } else {
      const rank = Number(form.dataset.review);
      const deployment = selectedDeployment();
      const project = state.project;
      if (!deployment) return;
      if (state.api) {
        const api = state.api;
        const review = await api.review(project.id, deployment.id, rank, data);
        const stats = await api.evaluation(project.id);
        if (state.project?.id === project.id && state.api === api) {
          state.evaluation = stats;
          if (selectedDeployment()?.id === deployment.id) {
            state.reviews = [...state.reviews.filter(r => r.candidateRank !== rank), review];
          }
        }
      } else {
        const existing = sampleReviews.get(deployment.id) ?? [];
        const updated = [...existing.filter(r => r.candidateRank !== rank), { candidateRank: rank, ...data }];
        sampleReviews.set(deployment.id, updated);
        state.reviews = updated;
        state.evaluation = sampleEvaluation();
      }
      toast(state.api ? 'Review saved' : 'Sample review saved');
      render();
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
  if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault();
    searchDialog();
  } else if (event.target.id === 'quick-search' && event.key === 'Enter') {
    const match = document.querySelector('#search-results a');
    if (match) match.click();
  }
});
document.addEventListener('pointermove', event => {
  const hero = event.target.closest('.hero');
  if (!hero || event.pointerType !== 'mouse' || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  cancelAnimationFrame(frame);
  frame = requestAnimationFrame(() => {
    const rect = hero.getBoundingClientRect();
    hero.style.setProperty('--x', `${event.clientX - rect.left}px`);
    hero.style.setProperty('--y', `${event.clientY - rect.top}px`);
  });
});
let resizeTimer;
window.addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(draw, 70); });
window.addEventListener('hashchange', () => {
  state.menu = false;
  loadDetail();
  render();
  window.scrollTo(0, 0);
});
state.evaluation = sampleEvaluation();
loadDetail();
render();
