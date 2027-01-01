import React from 'react';
import { createRoot } from 'react-dom/client';

function RolloutMetrics({ before, after, baselineVersion, releaseVersion }) {
  const percent = value => value == null ? '—' : `${(value * 100).toFixed(1)}%`;
  const millis = value => value == null ? '—' : `${Math.round(value * 1000)} ms`;
  const count = value => value == null ? '—' : Math.round(value).toLocaleString();
  const metrics = [
    ['HTTP 5xx rate', 'serverErrorRate', percent],
    ['p95 latency', 'p95LatencySeconds', millis],
    ['Estimated requests', 'requestCount', count],
  ];
  return <table>
    <thead><tr>
      <th scope="col">Signal</th>
      <th scope="col">Baseline{baselineVersion && <><br/><small>{baselineVersion}</small></>}</th>
      <th scope="col">After rollout{releaseVersion && <><br/><small>{releaseVersion}</small></>}</th>
    </tr></thead>
    <tbody>{metrics.map(([label, field, format]) => <tr key={field}>
      <th scope="row">{label}</th>
      <td>{format(before[field])}</td>
      <td>{format(after[field])}</td>
    </tr>)}</tbody>
  </table>;
}

function Candidate({ candidate, rank }) {
  const count = value => value == null ? '—' : value.toLocaleString();
  return <><h3 data-react-evidence="candidate">{rank}. {candidate.operation}</h3>
    <small>{count(candidate.releaseTraceCount)} matching release traces · {count(candidate.baselineTraceCount)} in baseline · {candidate.signal?.replaceAll('_', ' ').toLowerCase()}</small></>;
}

export function mountCandidate(container, candidate, rank) {
  return mount(container, <Candidate candidate={candidate} rank={rank}/>);
}

export function mountBrief(container, brief) {
  return mount(container, <><p className="brief-text" data-react-evidence="brief">{brief.text}</p><small>{brief.model}</small></>);
}

export function mountMetrics(container, report) {
  const { before, after } = report.telemetry;
  return mount(container, <RolloutMetrics before={before} after={after}
    baselineVersion={report.baseline?.version ?? before.version}
    releaseVersion={report.release?.version ?? after.version}/>);
}

function mount(container, content) {
  const root = createRoot(container);
  root.render(content);
  return () => root.unmount();
}
