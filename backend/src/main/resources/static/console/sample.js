const day = 86_400_000;
const now = Date.now();
export const sampleProject = { id: 'sample', name: 'Commerce Platform', slug: 'commerce', repository: 'acme/commerce' };
const services = ['checkout-api', 'inventory', 'payments', 'edge-gateway', 'notifications'];
const releases = [
  ['checkout-api', 'v2.14.0', 'production', .12, '8f2b9a1'],
  ['inventory', 'v1.8.3', 'production', .25, 'ba40df7'],
  ['payments', 'v3.2.1', 'production', .45, 'cfe218a'],
  ['edge-gateway', 'v0.19.2', 'staging', .61, '814ec2d'],
  ['checkout-api', 'v2.13.8', 'production', 1.1, 'e904cad'],
  ['notifications', 'v1.1.4', 'production', 1.4, 'a93e80f'],
  ['inventory', 'v1.8.2', 'staging', 1.65, 'c29edc6'],
  ['payments', 'v3.2.0', 'production', 2.2, 'd55b219'],
  ['edge-gateway', 'v0.19.1', 'production', 2.5, 'a413d6e'],
  ['checkout-api', 'v2.13.7', 'production', 3.25, 'b15d973'],
  ['inventory', 'v1.8.1', 'production', 3.5, 'f8113fa'],
  ['notifications', 'v1.1.3', 'staging', 3.8, 'e9ae1c3'],
  ['payments', 'v3.1.8', 'production', 4.25, 'd19c4ca'],
  ['checkout-api', 'v2.13.6', 'staging', 4.5, 'db05cd8'],
  ['edge-gateway', 'v0.18.9', 'production', 5.2, '1192e2c'],
  ['inventory', 'v1.8.0', 'production', 6.3, '804fff3'],
  ['payments', 'v3.1.7', 'production', 7.4, 'b72a3d9'],
  ['checkout-api', 'v2.13.5', 'production', 9.2, 'b461e08'],
];
export const sampleDeployments = releases.map(([serviceKey, version, environmentKey, age, commitSha], index) => ({
  id: `rel-${3037 - index}`, serviceKey, version, environmentKey, commitSha, provider: 'github-actions',
  deployedAt: new Date(now - age * day).toISOString(),
}));
export const sampleSummaries = sampleDeployments.map(({ id }, index) => ({
  deploymentId: id, status: index === 3 ? 'PENDING' : index === 5 ? 'PARTIAL' : 'COMPLETE',
  regressionStatus: [0, 7].includes(index) ? 'REGRESSION_DETECTED' : index === 5 ? 'INCONCLUSIVE' : index === 3 ? null : 'NO_REGRESSION_DETECTED',
  candidateCount: [0, 7].includes(index) ? 2 : 0, dependencyStatus: 'COLLECTED',
}));
const traceIds = ['de529b2bb12547649af38c19ed6ab134', '2a81d9a1ffe3475a92d93dabe82150c4'];
export function sampleReport(deployment) {
  const entry = sampleSummaries.find(row => row.deploymentId === deployment.id);
  const regressed = entry.regressionStatus === 'REGRESSION_DETECTED';
  return {
    deploymentId: deployment.id, status: entry.status,
    regression: { status: entry.regressionStatus, baselineRate: .004, releaseRate: regressed ? .037 : .005 },
    telemetry: { status: 'COLLECTED',
      before: { serverErrorRate: .004, p95LatencySeconds: .184, requestCount: 8200 },
      after: { serverErrorRate: regressed ? .037 : .005, p95LatencySeconds: regressed ? .427 : .192, requestCount: 9100 } },
    changes: { status: 'COLLECTED', totalCommits: 3,
      files: [{ path: 'src/checkout/reserve.java', status: 'modified', additions: 32, deletions: 9 },
        { path: 'src/checkout/InventoryClient.java', status: 'modified', additions: 18, deletions: 4 }] },
    rootCauseAnalysis: { status: regressed ? 'HYPOTHESES_FOUND' : 'NOT_APPLICABLE', candidates: regressed ? [
      { operation: 'POST /inventory/reserve', signal: 'ERROR_SPAN', releaseTraceCount: 17, baselineTraceCount: 2, releaseTraceIds: traceIds },
      { operation: 'POST /payments/authorize', signal: 'SLOW_SPAN', releaseTraceCount: 9, baselineTraceCount: 1, releaseTraceIds: traceIds.slice(1) },
    ] : [] },
    dependencyGraph: { status: 'COLLECTED', nodes: services, sampledTraceCount: 20, edges: [
      { source: 'edge-gateway', target: 'checkout-api', observedCalls: 20, traceCount: 20 },
      { source: 'checkout-api', target: 'inventory', observedCalls: 17, traceCount: 15 },
      { source: 'checkout-api', target: 'payments', observedCalls: 13, traceCount: 12 },
      { source: 'payments', target: 'notifications', observedCalls: 7, traceCount: 7 },
    ].map(edge => ({ ...edge, traceIds })) },
  };
}
