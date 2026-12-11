import { bindApi, callWindow, clusterRows, selectOptions } from './api.js';
import { detailPanel } from './details.js';
import { makeReader } from './reader.js';
import { resourceGroups } from './resources.js';
import { button, countSummary, hitScope, kinds, ms, node, number, reasons, scopeLabel, selectable, tokenTable, track } from './view.js';

const $ = selector => document.querySelector(selector);
const root = $('[data-execution-workspace]');
const base = root.dataset.api;
const api = bindApi(base, document.body.dataset.indexGeneration);
const detailLink = $('[data-analysis-detail]');
const listLink = $('[data-analysis-list]');
const analysis = new URL(location.href);
const previous = new URL(detailLink.href);
const oldKeys = ['back', 'call', 'execution', 'round', 'subagent', 'subagentround', 'subagent_round'];
for (const key of oldKeys) if (analysis.searchParams.has(key)) previous.searchParams.set(key, analysis.searchParams.get(key));
detailLink.href = previous.href;
const back = analysis.searchParams.get('back');
if (back?.startsWith('/sessions?')) listLink.href = back;

const status = $('[data-analysis-status]');
const refresh = $('[data-refresh]');
const timeForm = $('[data-time-form]');
const ledgerForm = $('[data-ledger-form]');
const searchForm = $('[data-search-form]');
const scopePick = $('[data-scope]');
const secondPick = $('[data-second-scope]');
const clusterPick = $('[data-cluster]');
const clusterScope = $('[data-cluster-scope]');
const timeView = $('[data-time-view]');
const ledgerSummary = $('[data-ledger-summary]');
const clusterView = $('[data-cluster-view]');
const searchView = $('[data-search-view]');
const comparison = $('[data-comparison]');
const scopes = new Map([['main', '主会话']]);

let stale = false;
let selection;
let timeEpoch = 0, ledgerEpoch = 0, searchEpoch = 0, compareEpoch = 0;
let timeWindow, ledgerWindow, compareFirst;
let rows = [];
let callHint = previous.searchParams.get('call');
const reader = makeReader(root, api, problem);
const resourcePanel = resourceGroups($('[data-resource-group]'), api, reader, () => timeWindow, problem);
const detail = detailPanel({
  host: $('[data-selection]'), reader, api, compare, detailLink, problem, resourcePanel
});
const windowMs = 15 * 60 * 1000;

function problem(error, host = status) {
  if (error.stale) {
    if (!stale) {
      stale = true;
      timeEpoch++;
      ledgerEpoch++;
      searchEpoch++;
      compareEpoch++;
      for (const region of [timeView, ledgerSummary, clusterView, searchView, comparison]) region.replaceChildren();
      resourcePanel.show(null);
      detail.selection(null);
    }
    refresh.hidden = false;
    status.textContent = error.message;
  } else {
    host.append(node('p', error.message, 'ea-muted'));
  }
}

function setSelected(entry, moveFocus) {
  selection = entry;
  for (const control of root.querySelectorAll('.ea-item')) {
    control.setAttribute('aria-pressed', String(control.dataset.anchor === selection?.key));
  }
  detail.selection(entry);
  if (moveFocus) $('#ea-inspector-label').focus({ preventScroll: true });
}

function sourceButton(label, entry) {
  const control = selectable(label, () => setSelected(entry, true), selection?.key === entry.key);
  control.dataset.anchor = entry.key;
  return control;
}

function refreshScopes() {
  const entries = Array.from(scopes);
  selectOptions(scopePick, entries);
  selectOptions(secondPick, [['', '不并列'], ...entries]);
  selectOptions(clusterScope, [['', '全部上下文'], ...entries]);
}

function rememberScopes(values) {
  for (const key of values || []) {
    if (key === 'main' || /^subagent:.+$/.test(key)) {
      if (!scopes.has(key)) scopes.set(key, '子 Agent ' + key.slice(9));
    }
  }
  refreshScopes();
}

async function participants(cursor) {
  try {
    const page = await api.request(api.path('collaboration', { view: 'participants', limit: 100, cursor }));
    if (stale) return;
    rememberScopes((page.items || []).filter(row => row.included).map(row => row.key));
    if (page.nextCursor) {
      const more = button('读取更多已采集 Agent 道', async () => {
        more.remove();
        await participants(page.nextCursor);
      });
      secondPick.closest('.ea-controls').append(more);
    }
  } catch (error) { problem(error); }
}

function applyTime(fromMs, toMs) {
  if (stale) return;
  if (!Number.isSafeInteger(fromMs) || !Number.isSafeInteger(toMs) || toMs <= fromMs) {
    status.textContent = '请选择有效的 UTC 半开时间窗（开始早于结束）。';
    return;
  }
  status.textContent = '';
  const applied = { fromMs, toMs };
  timeWindow = applied;
  resourcePanel.refresh();
  timeForm.elements.from.value = new Date(fromMs).toISOString().slice(0, -1);
  timeForm.elements.to.value = new Date(toMs).toISOString().slice(0, -1);
  compareFirst = null;
  compareEpoch++;
  comparison.replaceChildren();
  const epoch = ++timeEpoch;
  const scopes = [...new Set([scopePick.value, secondPick.value].filter(Boolean))];
  const axis = node('p', new Date(fromMs).toISOString().slice(11, 23) + ' → '
    + new Date(toMs).toISOString().slice(11, 23) + ' UTC', 'ea-axis');
  timeView.replaceChildren(axis);
  for (const scope of scopes) {
    const host = node('section', null, 'ea-lane');
    host.append(node('h3', scopeLabel(scope)));
    const controls = node('div');
    controls.textContent = '正在读取可信时间证据…';
    const timeline = { available: node('div'), excluded: node('div'), rows: [] };
    timeline.excluded.hidden = true;
    timeline.excluded.append(node('p', '以下没有可核实的时间位置：', 'ea-muted'));
    host.append(timeline.available, timeline.excluded, controls);
    timeView.append(host);
    timePage(scope, applied, epoch, host, timeline, controls);
  }
}

async function timePage(scope, applied, epoch, host, timeline, controls, cursor) {
  try {
    const page = await api.request(api.path('evidence/timeline', { ...applied, scope, cursor }));
    if (epoch !== timeEpoch) return;
    if (!cursor) {
      host.insertBefore(node('p', number(page.total) + ' 项 · 共享尺度 · ' +
        (page.summary.cohort.window.clock || '时钟未确认'), 'ea-muted'), timeline.available);
      for (const part of countSummary(page)) host.insertBefore(part, timeline.available);
    }
    let firstAdded;
    for (const item of page.activities || []) {
      const activity = item.activity;
      const row = node('div', null, 'ea-activity');
      if (activity.ownerScope !== scope) continue;
      const key = JSON.stringify(['time', applied.fromMs, applied.toMs, scope, activity.activityId]);
      const label = (kinds[activity.kind] || activity.kind) + ' · ' + activity.activityId
        + ' · ' + (item.status === 'INTERVAL' ? ms(item.durationMs)
          : item.status === 'POINT' ? '可信点，缺结束' : reasons[item.reason] || '未计入');
      row.append(sourceButton(label, { key, activity: item, from: applied.fromMs, to: applied.toMs }),
        track(item, applied.fromMs, applied.toMs));
      firstAdded ||= row.querySelector('button');
      if (item.status !== 'EXCLUDED' && Number.isSafeInteger(item.startMs)) {
        timeline.rows.push({ row, start: item.startMs });
      } else {
        timeline.excluded.hidden = false;
        timeline.excluded.append(row);
      }
    }
    timeline.rows.sort((a, b) => a.start - b.start);
    timeline.available.replaceChildren(...timeline.rows.map(item => item.row));
    if (!page.total) timeline.available.append(node('p', page.budgetLimited
      ? '当前窗暂无可绘记录，来源预算已达上限。' : '当前窗没有可展示的已观察活动。'));
    const footer = node('div');
    if (page.nextCursor) footer.append(button('下一页活动 · ' + scopeLabel(scope), trigger => {
      trigger.disabled = true;
      timePage(scope, applied, epoch, host, timeline, footer, page.nextCursor);
    }));
    controls.replaceWith(footer);
    if (cursor) (firstAdded || footer.querySelector('button'))?.focus();
  } catch (error) {
    if (epoch === timeEpoch) {
      controls.replaceChildren();
      problem(error, controls);
      if (!stale) controls.append(button('重试此活动页', retry => {
        retry.disabled = true;
        timePage(scope, applied, epoch, host, timeline, controls, cursor);
      }));
    }
  }
}

async function compare(entry) {
  if (stale || entry.from !== timeWindow?.fromMs || entry.to !== timeWindow?.toMs) {
    comparison.replaceChildren(node('p', '该项来自另一时间窗。请返回原窗口再比较。'));
    return;
  }
  const item = entry.activity.activity;
  if (!compareFirst) {
    compareFirst = item;
    comparison.replaceChildren(node('h3', '两段比较'),
      node('p', '已选第一端：' + scopeLabel(item.ownerScope) + ' · ' + item.activityId + '。请选择第二项。'),
      button('清除比较选择', () => { compareFirst = null; comparison.replaceChildren(); }));
    return;
  }
  const first = compareFirst;
  if (first.activityId === item.activityId) {
    comparison.append(node('p', '请选择不同且可唯一识别的活动。'));
    return;
  }
  compareFirst = null;
  const epoch = ++compareEpoch;
  comparison.replaceChildren(node('p', '正在核验证据与共同时间窗…'));
  try {
    const data = await api.request(api.path('evidence/timeline', {
      ...timeWindow, scope: first.ownerScope, first: first.activityId,
      secondScope: item.ownerScope, second: item.activityId
    }));
    if (epoch !== compareEpoch) return;
    const evidence = data.comparisonEvidence, pair = data.comparison;
    if (evidence?.first?.activity?.activityId !== first.activityId
        || evidence?.first?.activity?.ownerScope !== first.ownerScope
        || evidence?.second?.activity?.activityId !== item.activityId
        || evidence?.second?.activity?.ownerScope !== item.ownerScope) throw new Error('比较结果的端点身份不符。');
    comparison.replaceChildren(node('h3', '两段比较'),
      node('p', '第一端 · ' + scopeLabel(first.ownerScope) + ' · ' + ms(evidence.first.durationMs)
        + (evidence.first.reason ? ' · ' + (reasons[evidence.first.reason] || evidence.first.reason) : '')),
      node('p', '第二端 · ' + scopeLabel(item.ownerScope) + ' · ' + ms(evidence.second.durationMs)
        + (evidence.second.reason ? ' · ' + (reasons[evidence.second.reason] || evidence.second.reason) : '')),
      node('p', evidence.commonWindow && pair
        ? '重叠 ' + ms(pair.overlapMs) + ' · 并集 ' + ms(pair.coverageMs) + ' · 耗时和 '
          + ms(pair.activitySumMs) + '。重叠不等于等待。'
        : '不可比较：没有两段可信的共同时间区间；保留可验证的单项。'));
  } catch (error) {
    if (epoch === compareEpoch) {
      comparison.replaceChildren();
      problem(error, comparison);
    }
  }
}

function drawClusters() {
  const kind = clusterPick.value, scope = clusterScope.value;
  resourcePanel.show(kind, scope || scopePick.value);
  const visible = rows.filter(row => (!kind || row.kind === kind) && (!scope || row.scope === scope));
  clusterView.replaceChildren(node('p', '当前筛选 ' + number(visible.length) + ' / ' + number(rows.length)
    + ' 项（调用身份和可回读的来源观测分别计数）', 'ea-muted'));
  function append(offset, replacing) {
    const section = node('div', null, 'ea-stack');
    for (const row of visible.slice(offset, offset + 30)) section.append(sourceButton(
      '#' + row.call.callIndex + ' · ' + (kinds[row.kind] || row.kind)
        + (row.source ? ' · 片段 ' + row.source.part + '/' + row.source.fragment : ''),
      { key: row.key, row }));
    if (offset + 30 < visible.length) section.append(button('显示更多聚类项', trigger => append(offset + 30, trigger)));
    if (replacing) {
      replacing.replaceWith(section);
      section.querySelector('button')?.focus();
    } else clusterView.append(section);
  }
  append(0);
}

async function applyLedger(fromCall, toCall) {
  if (stale) return;
  if (!callWindow(fromCall, toCall)) {
    status.textContent = '调用窗必须从 1 或更大的序号开始、最多包含 100 个位置。';
    return;
  }
  status.textContent = '';
  ledgerWindow = { fromCall, toCall };
  ledgerForm.elements.first.value = fromCall;
  ledgerForm.elements.last.value = toCall;
  const epoch = ++ledgerEpoch;
  searchEpoch++;
  searchView.replaceChildren();
  clusterView.replaceChildren();
  ledgerSummary.textContent = '正在读取调用窗…';
  try {
    const page = await api.request(api.path('evidence/ledger', ledgerWindow));
    if (epoch !== ledgerEpoch) return;
    rows = clusterRows(page);
    rememberScopes(page.executionScopes);
    const counts = '客户端可确认的 LLM Call：' + number(page.confirmedResponses)
      + ' · 本地逻辑记录：' + number(page.logicalRecords) + ' · 子 Agent 执行上下文：'
      + number((page.executionScopes || []).filter(scope => scope !== 'main').length) + '（当前调用窗）';
    ledgerSummary.replaceChildren(node('p', counts),
      node('p', page.sourceLinksLimited ? '当前窗来源导航已截断；不等于未观察到。'
        : '当前窗未报告来源导航裁剪；不保证源端齐全。'),
      node('p', '可回读来源 ' + number(page.sourceLinks?.length || 0)
        + (!page.records?.length ? ' · 当前调用窗没有记录。' : '')),
      tokenTable(page), node('p', page.estimateBasis || '', 'ea-muted'));
    const byKind = new Map();
    for (const row of rows) byKind.set(row.kind, (byKind.get(row.kind) || 0) + 1);
    selectOptions(clusterPick, [['', '全部类型'], ...Array.from(byKind, ([kind, count]) =>
      [kind, (kinds[kind] || kind) + ' (' + count + ')'])]);
    if (callHint) {
      const row = rows.find(item => !item.source && item.call.callId === callHint);
      if (row) {
        setSelected({ key: row.key, row });
        callHint = null;
      } else ledgerSummary.append(node('p', '原入口的调用暂不在此窗；可调整调用窗或回 Session Detail 精确定位。'));
    }
    drawClusters();
  } catch (error) {
    if (epoch === ledgerEpoch) {
      ledgerSummary.replaceChildren();
      problem(error, ledgerSummary);
    }
  }
}

async function runSearch(query, cursor, epoch, footer) {
  try {
    const page = await api.request(api.path('evidence/search'), { ...query, cursor });
    if (epoch !== searchEpoch) return;
    if (page.scope !== base || page.fromCall !== query.fromCall || page.toCall !== query.toCall) {
      throw new Error('检索回包不属于当前调用窗。');
    }
    if (!cursor) searchView.replaceChildren(node('p', '当前调用窗已定位 ' + number(page.matched) + ' 项。'),
      node('p', page.incomplete?.length ? '检索覆盖不完整：' + page.incomplete.join('、')
        : '命中数不代表全会话或外发内容。', 'ea-muted'));
    const hits = node('div', null, 'ea-stack');
    for (const hit of page.hits || []) {
      const anchor = hit.anchor;
      const key = JSON.stringify(['hit', anchor.callId, anchor.field, anchor.part, anchor.occurrenceId]);
      hits.append(sourceButton((anchor.field === 'TOOL_RESULT' ? '工具结果' : anchor.field)
        + ' · #' + anchor.callIndex + ' · ' + scopeLabel(hitScope(anchor))
        + ' · ' + (anchor.sourceRecord == null ? '片段 ' + anchor.part : '事件 ' + anchor.sourceRecord), { key, hit }));
    }
    const next = node('div');
    if (page.nextCursor) next.append(button('下一页命中', trigger => {
      trigger.disabled = true;
      runSearch(query, page.nextCursor, epoch, next);
    }));
    if (footer) {
      footer.replaceWith(hits, next);
      hits.querySelector('button')?.focus();
    } else searchView.append(hits, next);
  } catch (error) {
    if (epoch === searchEpoch) {
      (footer || searchView).replaceChildren();
      problem(error, footer || searchView);
    }
  }
}

timeForm.addEventListener('submit', event => {
  event.preventDefault();
  applyTime(Date.parse(timeForm.elements.from.value + 'Z'), Date.parse(timeForm.elements.to.value + 'Z'));
});
for (const pick of [scopePick, secondPick]) pick.addEventListener('change', () => {
  if (timeWindow) applyTime(timeWindow.fromMs, timeWindow.toMs);
});
for (const control of root.querySelectorAll('[data-time-step]')) control.addEventListener('click', () => {
  if (!timeWindow) return;
  const move = Number(control.dataset.timeStep) * (timeWindow.toMs - timeWindow.fromMs);
  applyTime(timeWindow.fromMs + move, timeWindow.toMs + move);
});
ledgerForm.addEventListener('submit', event => {
  event.preventDefault();
  applyLedger(Number(ledgerForm.elements.first.value), Number(ledgerForm.elements.last.value));
});
for (const control of root.querySelectorAll('[data-ledger-step]')) control.addEventListener('click', () => {
  if (!ledgerWindow) return;
  const width = ledgerWindow.toCall - ledgerWindow.fromCall;
  const from = Math.max(1, ledgerWindow.fromCall + Number(control.dataset.ledgerStep) * width);
  applyLedger(from, from + width);
});
for (const control of [clusterPick, clusterScope]) control.addEventListener('change', drawClusters);
searchForm.addEventListener('submit', event => {
  event.preventDefault();
  if (stale || !ledgerWindow) return;
  const field = searchForm.elements.field.value;
  const needle = searchForm.elements.needle.value;
  if (!needle.trim()) return;
  searchView.textContent = '正在检索当前调用窗…';
  runSearch({ ...ledgerWindow, fields: field ? [field] : ['REQUEST', 'RESPONSE', 'TOOL_RESULT'],
    needle, limit: 30 }, null, ++searchEpoch);
});
refresh.addEventListener('click', () => location.reload());

async function start() {
  try {
    const meta = await api.request(api.path('meta'));
    $('[data-topic]').textContent = meta.displayTitle?.text || '会话主题未记录';
    const from = Date.parse(meta.createdAt);
    if (!timeWindow) {
      if (Number.isSafeInteger(from)) applyTime(from, from + windowMs);
      else timeView.textContent = '没有已知的会话开始时间；请输入 UTC 时间范围。';
    }
    await Promise.all([ledgerWindow ? null : applyLedger(1, 101), participants()]);
  } catch (error) {
    problem(error);
  }
}
start();
reader.restoreDeepLink();
