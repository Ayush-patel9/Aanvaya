import { escape, releaseActivity, sharesFaultTrace } from './views.js';
import { icon } from './icons.js';

function canvasContext(canvas, width, height) {
  const density = window.devicePixelRatio || 1;
  canvas.width = Math.round(width * density);
  canvas.height = Math.round(height * density);
  const ctx = canvas.getContext('2d');
  ctx.scale(density, density);
  return ctx;
}

const theme = canvas => {
  const style = getComputedStyle(canvas);
  return name => style.getPropertyValue(name).trim();
};

export function activityChart(canvas, state) {
  const wrapper = canvas.parentElement;
  const tooltip = wrapper.querySelector('.chart-tooltip');
  const { days } = releaseActivity(state);
  const dateLabel = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric' });
  const width = wrapper.clientWidth;
  const height = wrapper.clientHeight;
  const ctx = canvasContext(canvas, width, height);
  const color = theme(canvas);
  const max = Math.max(4, ...days.map(d => d.deployments));
  const top = 12;
  const bottom = height - 29;
  const left = 28;
  const right = width - 12;
  const slot = (right - left) / days.length;
  const x = i => left + (i + .5) * slot;
  const y = count => bottom - (count / max) * (bottom - top);
  let hovered = -1;

  function draw() {
    ctx.clearRect(0, 0, width, height);
    ctx.font = '10px system-ui';
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';
    for (const value of [...new Set([0, Math.round(max / 4), Math.round(max / 2), Math.round(max * 3 / 4), max])]) {
      ctx.strokeStyle = color('--line');
      ctx.beginPath();
      ctx.moveTo(left, y(value));
      ctx.lineTo(right, y(value));
      ctx.stroke();
      ctx.fillStyle = color('--muted');
      ctx.fillText(value, left - 8, y(value));
    }
    days.forEach((day, index) => {
      const size = Math.min(slot * .41, 33);
      const value = day.deployments;
      if (value) {
        ctx.fillStyle = color(index === hovered ? '--accent-hover' : '--accent');
        ctx.beginPath();
        ctx.roundRect(x(index) - size / 2, y(value), size, bottom - y(value), [3, 3, 0, 0]);
        ctx.fill();
      }
      if (day.regressions) {
        ctx.fillStyle = color('--red');
        ctx.beginPath();
        ctx.arc(x(index), y(day.regressions), 3.6, 0, Math.PI * 2);
        ctx.fill();
      }
      if (index % Math.max(1, Math.ceil(days.length / Math.floor(Math.max(4, width / 60)))) === 0) {
        ctx.fillStyle = color('--muted');
        ctx.textAlign = 'center';
        ctx.fillText(dateLabel.format(day.date), x(index), bottom + 15);
      }
    });
    if (hovered >= 0) {
      ctx.strokeStyle = color('--muted');
      ctx.setLineDash([3, 4]);
      ctx.beginPath();
      ctx.moveTo(x(hovered), top);
      ctx.lineTo(x(hovered), bottom);
      ctx.stroke();
      ctx.setLineDash([]);
    }
  }
  canvas.onpointermove = event => {
    const index = Math.floor((event.offsetX - left) / slot);
    hovered = index >= 0 && index < days.length ? index : -1;
    tooltip.style.display = hovered === -1 ? 'none' : 'block';
    if (hovered >= 0) {
      const day = days[hovered];
      tooltip.textContent = `${dateLabel.format(day.date)} · ${day.deployments} deployed · ${day.regressions} flagged`;
      tooltip.style.left = Math.max(0, Math.min(width - tooltip.offsetWidth, x(hovered) + 8)) + 'px';
      tooltip.style.top = Math.max(0, Math.min(height - tooltip.offsetHeight, event.offsetY - 30)) + 'px';
    }
    draw();
  };
  canvas.onpointerleave = () => { hovered = -1; tooltip.style.display = 'none'; draw(); };
  draw();
}

export function dependencyGraph(stage, graph, selected, deployedService, faultIds = new Set()) {
  const nodes = graph.nodes;
  const edges = graph.edges;
  // A bounded three-column layout stays legible even when dependencies contain cycles.
  const incoming = new Set(edges.map(edge => edge.target));
  const outgoing = new Map();
  for (const { source, target } of edges) {
    if (!outgoing.has(source)) outgoing.set(source, new Set());
    outgoing.get(source).add(target);
  }
  const columns = [nodes.filter(n => !incoming.has(n)), nodes.filter(n => incoming.has(n) && outgoing.has(n)),
    nodes.filter(n => incoming.has(n) && !outgoing.has(n))];
  const activeColumns = columns.filter(column => column.length);
  const width = Math.max(stage.parentElement.clientWidth, activeColumns.length * 218);
  const height = Math.max(385, (Math.max(...columns.map(c => c.length)) + 1) * 62);
  stage.style.width = width + 'px';
  stage.style.height = height + 'px';
  const focused = stage.ownerDocument?.activeElement?.dataset?.node;
  const canvas = stage.querySelector('canvas');
  const ctx = canvasContext(canvas, width, height);
  const color = theme(canvas);
  const points = new Map();
  const connected = new Set([selected]);
  for (const edge of edges) {
    if (edge.source === selected) connected.add(edge.target);
    if (edge.target === selected) connected.add(edge.source);
  }
  const faultNodes = new Set(edges.filter(edge => sharesFaultTrace(edge, faultIds))
    .flatMap(edge => [edge.source, edge.target]));
  stage.querySelectorAll('.graph-node').forEach(node => node.remove());
  activeColumns.forEach((column, columnIndex) => column.forEach((name, row) => {
    const x = width * (columnIndex + .5) / activeColumns.length;
    const y = height * (row + 1) / (column.length + 1);
    const inCount = edges.filter(edge => edge.target === name).length;
    const outCount = edges.filter(edge => edge.source === name).length;
    points.set(name, { x, y });
    stage.insertAdjacentHTML('beforeend', `<button type="button" class="graph-node ${deployedService === name ? 'rollout-node' : ''} ${faultNodes.has(name) ? 'fault-node' : ''} ${selected === name ? 'active' : selected && !connected.has(name) ? 'deemphasized' : ''}"
      style="left:${x - 72}px;top:${y - 22}px" data-node="${escape(name)}" aria-pressed="${selected === name}"
      aria-label="${escape(`${name}: ${inCount} incoming, ${outCount} outgoing`)}">
      ${icon(deployedService === name ? 'deploy' : 'stack', 15)}<span><strong>${escape(name)}</strong>
      <small>${deployedService === name ? 'Deployed service' : `${inCount} in / ${outCount} out`}</small></span></button>`);
  }));
  [...stage.querySelectorAll('[data-node]')].find(node => node.dataset.node === focused)?.focus({ preventScroll: true });
  for (const edge of edges) {
    const start = points.get(edge.source);
    const end = points.get(edge.target);
    if (!start || !end) continue;
    const direction = end.x >= start.x ? 1 : -1;
    const from = start.x + direction * 72;
    const to = start.x === end.x ? end.x + 72 : end.x - direction * 72;
    const bend = Math.max(37, Math.abs(to - from) * .52);
    const last = start.x === end.x ? to + bend : to - direction * bend;
    const reciprocal = outgoing.get(edge.target)?.has(edge.source);
    const offset = reciprocal ? (edge.source < edge.target ? -9 : 9) : 0;
    const startY = start.y + offset;
    const endY = end.y + offset;
    const active = selected && [edge.source, edge.target].includes(selected);
    const fault = sharesFaultTrace(edge, faultIds);
    ctx.strokeStyle = color(selected && !active ? '--line' : fault ? '--map-fault' : active ? '--accent' : '--muted');
    ctx.lineWidth = active || fault ? 2 : 1.25;
    ctx.setLineDash(fault ? [5, 3] : []);
    ctx.beginPath();
    ctx.moveTo(from, startY);
    ctx.bezierCurveTo(from + direction * bend, startY, last, endY, to, endY);
    ctx.stroke();
    ctx.setLineDash([]);
    ctx.beginPath();
    ctx.moveTo(to, endY);
    ctx.lineTo(to + Math.sign(last - to) * 7, endY - 4);
    ctx.moveTo(to, endY);
    ctx.lineTo(to + Math.sign(last - to) * 7, endY + 4);
    ctx.stroke();
  }
}
