export function client(token) {
  async function request(path, options = {}) {
    const { body, method = 'GET', signal } = options;
    const res = await fetch('/api/v1' + path, {
      method, signal, cache: 'no-store',
      headers: { Accept: 'application/json', Authorization: `Bearer ${token}`,
        ...(body && { 'Content-Type': 'application/json' }) },
      body: body ? JSON.stringify(body) : undefined,
    });
    if (!res.ok) {
      const error = new Error(res.status === 401 || res.status === 403
        ? 'This workspace requires a valid administrator token.'
        : `ReleaseLens could not complete this request (HTTP ${res.status}).`);
      error.status = res.status;
      throw error;
    }
    return res.json();
  }
  return {
    projects: signal => request('/projects?limit=100', { signal }),
    settings: () => request('/console/settings'),
    workspace: async (project, signal) => {
      const path = `/projects/${project}`;
      const [deployments, summaries, evaluation] = await Promise.all([
        request(path + '/deployments?limit=100', { signal }),
        request(path + '/investigations', { signal }),
        request(path + '/evaluation', { signal }),
      ]);
      return { deployments, summaries, evaluation };
    },
    deployment: (project, id, signal) => request(`/projects/${project}/deployments/${id}`, { signal }),
    report: (project, id, signal) => request(`/projects/${project}/deployments/${id}/investigation`, { signal }),
    reviews: (project, id, signal) => request(`/projects/${project}/deployments/${id}/investigation/evaluation`, { signal }),
    review: (project, id, rank, body) => request(`/projects/${project}/deployments/${id}/investigation/evaluation/${rank}`, {
      method: 'PUT', body,
    }),
    evaluation: project => request(`/projects/${project}/evaluation`),
  };
}
