export function node(tag, text, klass) {
  const element = document.createElement(tag);
  if (klass) element.className = klass;
  if (text != null) element.textContent = text;
  return element;
}

export function button(text, activate, klass) {
  const result = node('button', text, 'btn ' + (klass || ''));
  result.type = 'button';
  result.addEventListener('click', () => activate(result));
  return result;
}

export function selectable(text, activate, selected) {
  const result = button(text, activate, 'ea-item');
  result.setAttribute('aria-pressed', String(selected));
  return result;
}

export const number = value => value == null ? '未知' : new Intl.NumberFormat('zh').format(value);
export const ms = value => value == null ? '未计入' : number(value) + ' ms';
export const scopeLabel = value => value === 'main' ? '主会话' : value || '上下文未确认';
export function hitScope(anchor) {
  return anchor.scope === 'main' ? 'main'
    : anchor.scope === 'subagent' && anchor.executionId ? 'subagent:' + anchor.executionId : '';
}
export const percent = value => value == null ? '不适用' : new Intl.NumberFormat('zh', {
  style: 'percent', maximumFractionDigits: 2
}).format(value);
export const kinds = {
  confirmed_response: '客户端可确认的 LLM Call', local_record: '本地逻辑记录',
  tool: '工具', mcp: 'MCP', skill: 'Skill', markdown: 'Markdown', task: '原生任务'
};
export const reasons = {
  SOURCE_MISSING: '缺少来源', SOURCE_AMBIGUOUS: '来源不唯一', SCOPE_CONFLICT: '作用域冲突',
  ACTIVITY_MISMATCH: '活动不匹配', CLOCK_UNVERIFIED: '时钟不可核实',
  BOUNDARY_MISMATCH: '时间边界不匹配', START_MISSING: '缺开始', END_MISSING: '缺结束',
  REVERSED_INTERVAL: '结束早于开始', OUTSIDE_WINDOW: '窗外（非缺证）'
};

export function track(item, from, to) {
  const holder = node('span', null, 'ea-track');
  holder.setAttribute('aria-hidden', 'true');
  if (item.status !== 'POINT' && item.status !== 'INTERVAL') return holder;
  if (!Number.isSafeInteger(item.startMs) || item.startMs < from || item.startMs >= to) return holder;
  if (item.status === 'INTERVAL' && (!Number.isSafeInteger(item.endMs)
      || item.endMs < item.startMs || item.endMs > to)) return holder;
  function svg(tag, attributes) {
    const shape = document.createElementNS('http://www.w3.org/2000/svg', tag);
    for (const [key, value] of Object.entries(attributes)) shape.setAttribute(key, value);
    return shape;
  }
  const figure = svg('svg', { viewBox: '0 0 1000 16', preserveAspectRatio: 'none' });
  const x = (item.startMs - from) / (to - from) * 1000;
  const width = (item.endMs - item.startMs) / (to - from) * 1000;
  figure.append(item.status === 'INTERVAL' && width > 0
    ? svg('rect', { x, y: 3, width, height: 10 })
    : svg('line', { x1: x, x2: x, y1: 3, y2: 13 }));
  holder.append(figure);
  return holder;
}

export function countSummary(page) {
  const totals = page.summary.totals;
  const dist = page.distribution;
  const time = [
    '有效区间 ' + number(page.summary.counts.valid),
    '跨度 ' + ms(totals?.spanMs), '覆盖并集 ' + ms(totals?.coverageMs),
    '活动耗时和 ' + ms(totals?.activitySumMs), '跨度内未覆盖 ' + ms(totals?.uncoveredSpanMs)
  ];
  const chips = node('div', null, 'ea-chips');
  time.forEach(value => chips.append(node('span', value)));
  const distribution = node('p', '范围 ' + ms(dist.shortestMs) + ' – ' + ms(dist.longestMs)
    + ' · P50 ' + (dist.p50Ms == null ? '样本不足' : ms(dist.p50Ms))
    + ' · P95 ' + (dist.p95Ms == null ? '样本不足' : ms(dist.p95Ms)));
  const omitted = Object.entries(page.summary.counts.omitted || {}).map(([reason, count]) =>
    (reasons[reason] || reason) + ' ' + number(count));
  if (page.budgetLimited) omitted.push('达到来源预算，统计不是完整观测');
  if (page.unclassifiedRecords) omitted.push('身份无法分类 ' + number(page.unclassifiedRecords));
  return [chips, distribution, node('p', omitted.length ? omitted.join(' · ') : '无已知计时排除项', 'ea-muted')];
}

export function tokenTable(page, selected) {
  const fields = selected
    ? [['实报完整总量', 'total'], ['实报下限（分母缺失）', 'knownLowerBound'], ['残差', 'residual'],
      ['实报 fresh', 'fresh'], ['缓存读', 'cacheRead'], ['缓存写', 'cacheWrite'],
      ['实报推理子项', 'reasoning'], ['本地估算（不扣残差）', 'estimatedTokens']]
    : [['完整分母 / 记录数', d => number(d.completeRecords) + ' / ' + number(d.records)],
      ['分母缺测记录数', 'missingRecords'], ['实报完整总量', 'total'],
      ['精确片段归因', d => d.total == null ? '不适用' : number(d.located)],
      ['残差', 'residual'], ['精确覆盖率', d => percent(d.coverage)], ['不完整方向实报下限', 'partialKnown'],
      ['本地估算（不扣残差）', d => number(d.estimatedTokens) + '（' + number(d.estimatedRecords) + ' 条）']];
  const table = node('table', null, 'ea-table');
  const head = table.createTHead().insertRow();
  for (const label of ['Token 口径', 'Request', 'Response']) {
    const cell = node('th', label);
    cell.scope = 'col';
    head.append(cell);
  }
  const body = table.createTBody();
  for (const [label, accessor] of fields) {
    const tr = body.insertRow(), cell = node('th', label);
    cell.scope = 'row';
    tr.append(cell);
    for (const direction of [page.request, page.response]) {
      tr.insertCell().textContent = !direction ? '未知' : typeof accessor === 'function'
        ? accessor(direction) : number(direction[accessor]);
    }
  }
  return table;
}
