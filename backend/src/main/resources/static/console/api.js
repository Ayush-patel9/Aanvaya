function readCookie(name) {
  if (typeof document === 'undefined' || !document.cookie) return '';
  const prefix = name + '=';
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim();
    if (trimmed.startsWith(prefix)) {
      return decodeURIComponent(trimmed.slice(prefix.length));
    }
  }
  return '';
}

export function client(token = '') {
  async function request(path, options = {}) {
    const { body, method = 'GET', signal, credentials = 'same-origin' } = options;
    const headers = {
      Accept: 'application/json',
      ...(token && { Authorization: `Bearer ${token}` }),
      ...(body && { 'Content-Type': 'application/json' }),
    };
    if (!token && method !== 'GET' && method !== 'HEAD') {
      const xsrf = readCookie('XSRF-TOKEN');
      if (xsrf) headers['X-XSRF-TOKEN'] = xsrf;
    }
    const res = await fetch('/api/v1' + path, {
      method, signal, cache: 'no-store', credentials,
      headers,
      body: body ? JSON.stringify(body) : undefined,
    });
    if (!res.ok) {
      let detail = '';
      try {
        const problem = await res.json();
        detail = problem?.detail || '';
      } catch {}
      const error = new Error(
        res.status === 429
          ? (detail || 'Too many requests. Please wait a moment and try again.')
          : res.status === 401 || res.status === 403
            ? (detail || 'Authentication or permission required for this action.')
            : (detail || `Aanvaya could not complete this request (HTTP ${res.status}).`));
      error.status = res.status;
      throw error;
    }
    if (res.status === 204) return null;
    const items = await res.json();
    return options.page ? { items, more: res.headers.get('X-Has-More') === 'true' } : items;
  }
  const investigation = (project, id) => `/projects/${project}/deployments/${id}/investigation`;
  return {
    bootstrapStatus: () => request('/auth/bootstrap-status'),
    bootstrap: (username, password) => request('/auth/bootstrap', { method: 'POST', body: { username, password } }),
    login: (username, password) => request('/auth/login', { method: 'POST', body: { username, password } }),
    logout: () => request('/auth/logout', { method: 'POST' }),
    me: () => request('/auth/me'),
    apiKeys: () => request('/api-keys'),
    createApiKey: (name, role, expiresInDays) => request('/api-keys', {
      method: 'POST', body: { name, role, ...(expiresInDays ? { expiresInDays } : {}) },
    }),
    revokeApiKey: id => request(`/api-keys/${encodeURIComponent(id)}`, { method: 'DELETE' }),
    createProject: body => request('/projects', { method: 'POST', body }),
    registerTarget: (project, kind, key) => request(`/projects/${project}/${kind}`, {
      method: 'POST', body: { key },
    }),
    reportDeployment: (project, body) => request(`/ingest/projects/${project}/deployments`, {
      method: 'POST', body, credentials: 'omit',
    }),
    projects: signal => request('/projects?limit=100', { signal }),
    settings: () => request('/console/settings'),
    workspace: async (project, signal) => {
      const path = `/projects/${project}`;
      const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
      const [deployments, summaries, activity, services, environments, capabilities] = await Promise.all([
        request(path + '/deployments?limit=100', { signal }),
        request(path + '/investigations', { signal }),
        request(path + '/deployments/activity?' + new URLSearchParams({ zone }), { signal }),
        request(path + '/services?limit=100', { signal }),
        request(path + '/environments?limit=100', { signal }),
        request(path + '/members/capabilities', { signal }),
      ]);
      return { deployments, summaries, activity, services, environments, capabilities };
    },
    investigationSummaries: (project, ids, signal) => {
      const params = new URLSearchParams();
      for (const id of ids) params.append('deploymentId', id);
      return request(`/projects/${project}/investigations?${params}`, { signal });
    },
    searchDeployments: (project, { query, service, environment, limit, offset }, signal) => {
      const params = new URLSearchParams({ limit, offset });
      if (query) params.set('q', query);
      if (service) params.set('serviceKey', service);
      if (environment) params.set('environmentKey', environment);
      return request(`/projects/${project}/deployments?${params}`, { signal, page: true });
    },
    deployment: (project, id, signal) => request(`/projects/${project}/deployments/${encodeURIComponent(id)}`, { signal }),
    report: (project, id, signal) => request(`/projects/${project}/deployments/${id}/investigation`, { signal }),
    advanced: (project, id, signal) => request(investigation(project, id) + '/advanced', { signal }),
    generateBrief: (project, id) => request(investigation(project, id) + '/brief', { method: 'PUT' }),
    createIssue: (project, id) => request(investigation(project, id) + '/github-issue', { method: 'PUT' }),
    reviews: (project, id, signal) => request(`/projects/${project}/deployments/${id}/investigation/evaluation`, { signal }),
    review: (project, id, rank, body) => request(`/projects/${project}/deployments/${id}/investigation/evaluation/${rank}`, {
      method: 'PUT', body,
    }),
    evaluation: (project, range = {}, signal) => {
      const params = new URLSearchParams();
      if (range.from) params.set('from', range.from);
      if (range.to) params.set('to', range.to);
      const query = params.toString();
      return request(`/projects/${project}/evaluation${query ? `?${query}` : ''}`, { signal });
    },
  };
}
