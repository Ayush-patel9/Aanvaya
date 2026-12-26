import { deploymentStatus, escape } from './views.js';
import { icon } from './icons.js';

function canvasContext(canvas, width, height) {
  const density = window.devicePixelRatio || 1;
  canvas.width = Math.round(width * density);
  canvas.height = Math.round(height * density);
  const ctx = canvas.getContext('2d');
  ctx.scale(density, density);
  return ctx;
}

export function activityChart(canvas, state) {
  const wrapper = canvas.parentElement;
  const tooltip = wrapper.querySelector('.chart-tooltip');
  const days = Array.from({ length: state.days }, (_, i) => {
    const date = new Date();
    date.setDate(date.getDate() - (state.days - 1 - i));
    date.setHours(0, 0, 0, 0);
    return { date, deployments: 0, regressions: 0 };
  });
  const byDay = new Map(days.map(d => [d.date.toDateString(), d]));
  for (const deployment of state.deployments) {
    const day = byDay.get(new Date(deployment.deployedAt).toDateString());
    if (!day) continue;
    day.deployments++;
    if (deploymentStatus(state, deployment) === 'REGRESSION_DETECTED') day.regressions++;
  }
  const width = wrapper.clientWidth;
  const height = wrapper.clientHeight;
  const ctx = canvasContext(canvas, width, height);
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
      ctx.strokeStyle = '#303442';
      ctx.beginPath();
      ctx.moveTo(left, y(value));
      ctx.lineTo(right, y(value));
      ctx.stroke();
      ctx.fillStyle = '#919aaf';
      ctx.fillText(value, left - 8, y(value));
    }
    days.forEach((day, index) => {
      const size = Math.min(slot * .41, 33);
      const value = day.deployments;
      if (value) {
        const fill = ctx.createLinearGradient(0, y(value), 0, bottom);
        fill.addColorStop(0, index === hovered ? '#d5ffab' : '#b8ed7f');
        fill.addColorStop(1, '#4b7139');
        ctx.fillStyle = fill;
        ctx.beginPath();
        ctx.roundRect(x(index) - size / 2, y(value), size, bottom - y(value), [3, 3, 0, 0]);
        ctx.fill();
      }
      if (day.regressions) {
        ctx.fillStyle = '#ff9e98';
        ctx.beginPath();
        ctx.arc(x(index), y(day.regressions), 3.6, 0, Math.PI * 2);
        ctx.fill();
      }
      if (index % Math.max(1, Math.ceil(days.length / Math.floor(Math.max(4, width / 60)))) === 0) {
        ctx.fillStyle = '#9da5b8';
        ctx.textAlign = 'center';
        ctx.fillText(day.date.toLocaleDateString(undefined, { month: 'short', day: 'numeric' }), x(index), bottom + 15);
      }
    });
    if (hovered >= 0) {
      ctx.strokeStyle = '#a4d27c70';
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
      tooltip.textContent = `${day.deployments} deployed · ${day.regressions} flagged`;
      tooltip.style.left = Math.max(0, Math.min(width - tooltip.offsetWidth, x(hovered) + 8)) + 'px';
      tooltip.style.top = Math.max(0, Math.min(height - tooltip.offsetHeight, event.offsetY - 30)) + 'px';
    }
    draw();
  };
  canvas.onpointerleave = () => { hovered = -1; tooltip.style.display = 'none'; draw(); };
  draw();
}

export function dependencyGraph(stage, graph, selected) {
  const nodes = graph.nodes;
  const edges = graph.edges;
  // A bounded three-column layout stays legible even when dependencies contain cycles.
  const incoming = new Set(edges.map(edge => edge.target));
  const outgoing = new Set(edges.map(edge => edge.source));
  const columns = [nodes.filter(n => !incoming.has(n)), nodes.filter(n => incoming.has(n) && outgoing.has(n)),
    nodes.filter(n => !outgoing.has(n))];
  const activeColumns = columns.filter(column => column.length);
  const width = Math.max(stage.parentElement.clientWidth, activeColumns.length * 218);
  const height = Math.max(385, (Math.max(...columns.map(c => c.length)) + 1) * 62);
  stage.style.width = width + 'px';
  stage.style.height = height + 'px';
  const canvas = stage.querySelector('canvas');
  const ctx = canvasContext(canvas, width, height);
  const points = new Map();
  const connected = new Set([selected]);
  for (const edge of edges) {
    if (edge.source === selected) connected.add(edge.target);
    if (edge.target === selected) connected.add(edge.source);
  }
  stage.querySelectorAll('.graph-node').forEach(node => node.remove());
  activeColumns.forEach((column, columnIndex) => column.forEach((name, row) => {
    const x = width * (columnIndex + .5) / activeColumns.length;
    const y = height * (row + 1) / (column.length + 1);
    points.set(name, { x, y });
    stage.insertAdjacentHTML('beforeend', `<button type="button" class="graph-node ${selected === name ? 'active' : selected && !connected.has(name) ? 'deemphasized' : ''}"
      style="left:${x - 72}px;top:${y - 22}px" data-node="${escape(name)}" aria-pressed="${selected === name}">
      ${icon('deploy', 15)}<span>${escape(name)}</span></button>`);
  }));
  for (const edge of edges) {
    const start = points.get(edge.source);
    const end = points.get(edge.target);
    if (!start || !end) continue;
    const direction = end.x >= start.x ? 1 : -1;
    const from = start.x + direction * 72;
    const to = start.x === end.x ? end.x + 72 : end.x - direction * 72;
    const bend = Math.max(37, Math.abs(to - from) * .52);
    const last = start.x === end.x ? to + bend : to - direction * bend;
    const active = selected && [edge.source, edge.target].includes(selected);
    ctx.strokeStyle = active ? '#bef581' : selected ? '#3b4258' : '#8595bd';
    ctx.lineWidth = active ? 2 : 1.25;
    ctx.beginPath();
    ctx.moveTo(from, start.y);
    ctx.bezierCurveTo(from + direction * bend, start.y, last, end.y, to, end.y);
    ctx.lineTo(to + Math.sign(last - to) * 7, end.y - 4);
    ctx.moveTo(to, end.y);
    ctx.lineTo(to + Math.sign(last - to) * 7, end.y + 4);
    ctx.stroke();
  }
}
