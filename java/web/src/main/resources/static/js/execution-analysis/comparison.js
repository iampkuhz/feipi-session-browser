import { button, kinds, ms, node, reasons, scopeLabel } from './view.js';

export function timeComparison(api, problem) {
  const surfaces = new Map();
  let window, first, active, state = [], epoch = 0;

  function render() {
    for (const [name, { title, status, clear }] of surfaces) {
      status.setAttribute('aria-live', name === active ? 'polite' : 'off');
      status.replaceChildren(...state.map(line => node('p', line)));
      if (title) title.hidden = !state.length;
      clear.hidden = !state.length;
    }
  }

  function publish(name, ...lines) {
    active = name;
    state = lines;
    render();
  }

  function reset() {
    epoch++;
    first = null;
    publish(null);
  }

  function mount(name, host, { heading = null, returnFocus, clearLabel } = {}) {
    surfaces.delete(name);
    if (!host) return;
    const title = heading && node('h3', heading);
    const status = node('div');
    status.setAttribute('role', 'status');
    const clear = button(clearLabel, () => {
      reset();
      returnFocus?.focus({ preventScroll: true });
    });
    if (title) host.append(title);
    host.append(status, clear);
    surfaces.set(name, { title, status, clear });
    render();
  }

  function setWindow(next) {
    if (!sameWindow(window, next)) reset();
    window = next;
  }

  async function select(name, item, applied) {
    if (!sameWindow(window, applied)) {
      publish(name, '该项来自另一时间窗。请返回原窗口再比较。');
      return;
    }

    if (!first || first.activityId === item.activityId) {
      const duplicate = Boolean(first);
      first = item;
      epoch++;
      publish(name, '已选第一项：' + label(first) + ' · ' + first.activityId
        + (duplicate ? '。请选择不同的活动。' : '。可从时间线或任一资源组选择第二项。'));
      return;
    }

    const prior = first;
    first = null;
    const request = ++epoch;
    publish(name, '正在核验两端与共同时间窗…');
    try {
      const data = await api.request(api.path('evidence/timeline', {
        ...window, scope: prior.ownerScope, first: prior.activityId,
        secondScope: item.ownerScope, second: item.activityId
      }));
      if (request !== epoch) return;
      const evidence = data.comparisonEvidence, pair = data.comparison;
      if (!matches(evidence?.first, prior) || !matches(evidence?.second, item)) {
        throw new Error('比较结果的端点身份不符。');
      }
      publish(name, describe('第一端', evidence.first), describe('第二端', evidence.second),
        evidence.commonWindow && pair
          ? '两项重叠 ' + ms(pair.overlapMs) + ' · 并集 ' + ms(pair.coverageMs)
            + ' · 耗时和 ' + ms(pair.activitySumMs) + '。重叠不等于等待。'
          : '两项不可比较；没有两段可信的共同时间区间。');
    } catch (error) {
      if (request !== epoch) return;
      if (error.stale) problem(error);
      else publish(name, error.message);
    }
  }

  return { mount, setWindow, select };
}

function sameWindow(window, applied) {
  return window && applied && window.fromMs === applied.fromMs && window.toMs === applied.toMs;
}

function label(activity) {
  return (kinds[activity.kind] || activity.kind) + ' · ' + scopeLabel(activity.ownerScope);
}

function matches(result, expected) {
  const actual = result?.activity;
  return actual?.activityId === expected.activityId
    && actual.ownerScope === expected.ownerScope && actual.kind === expected.kind;
}

function describe(position, result) {
  return position + ' · ' + label(result.activity) + ' · ' + ms(result.durationMs)
    + ' · ' + result.activity.activityId
    + (result.reason ? ' · ' + (reasons[result.reason] || result.reason) : '');
}
