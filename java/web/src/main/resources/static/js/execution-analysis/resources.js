import { button, countSummary, kinds, ms, node, number, reasons, scopeLabel, track } from './view.js';

export function resourceGroups(host, api, reader, getWindow, problem) {
  let revision = 0, group;
  const supports = kind => ['skill', 'markdown', 'mcp'].includes(kind);

  function show(kind, scope, key) {
    group = supports(kind) ? { resourceKind: kind, scope, resourceKey: key || null } : null;
    refresh();
  }

  function refresh() {
    const generation = ++revision;
    host.hidden = !group;
    host.replaceChildren();
    if (!group) return;
    const chosen = { ...group };
    host.append(node('h3', (kinds[chosen.resourceKind] || chosen.resourceKind)
      + (chosen.resourceKey ? ' · 所选具体资源' : ' · 类别整体') + '时间分布'));
    const window = getWindow();
    if (!window) {
      host.append(node('p', '先选择时间线共用的 UTC 时间窗。'));
      return;
    }
    const params = { ...window, ...chosen };
    host.append(node('p', scopeLabel(chosen.scope)
      + ' · 统计整个 UTC 时间窗，不随成员翻页变化，不混用 Agent 道或调用窗的总体。'));
    const summary = node('div'), members = node('div', null, 'ea-stack'), footer = node('div'), comparison = node('div');
    summary.textContent = '正在核对资源绑定…';
    host.append(summary, members, footer, comparison);
    let first = null, comparisonEpoch = 0;

    async function compare(timing) {
      const id = timing.activity.activityId;
      if (!first || first === id) {
        first = id;
        comparisonEpoch++;
        comparison.textContent = '已选第一项；选择组内另一个活动比较。';
        return;
      }
      const query = { ...params, first, second: id };
      const epoch = ++comparisonEpoch;
      first = null;
      try {
        const answer = await api.request(api.path('evidence/timeline', query));
        if (generation !== revision || epoch !== comparisonEpoch) return;
        const p = answer.comparison;
        const endpoints = answer.comparisonEvidence;
        if (endpoints?.first?.activity?.activityId !== query.first
            || endpoints?.second?.activity?.activityId !== query.second) throw new Error('比较的资源范围不一致。');
        comparison.textContent = p && endpoints.commonWindow
          ? '组内两项重叠 ' + ms(p.overlapMs) + ' · 并集 ' + ms(p.coverageMs)
            + ' · 耗时和 ' + ms(p.activitySumMs) + '。不代表等待。'
          : '组内两项不可比较；至少一项没有完整可信区间。';
      } catch (error) {
        if (generation === revision && epoch === comparisonEpoch) problem(error, comparison);
      }
    }
    function item(member) {
      const timing = member.timing, anchor = member.resource;
      const row = node('div');
      row.append(node('p', '采集事件 #' + member.captureEvent + ' · '
        + (timing.status === 'INTERVAL' ? ms(timing.durationMs) : reasons[timing.reason] || '未计入')));
      const plot = node('div', null, 'ea-activity');
      const locate = button('回读组内成员与计时来源', focus => reader.open('组内成员与计时来源', focus, async target => {
        const [resource, time] = await Promise.all([
          api.request(anchor.sourcePath), api.request(timing.sourcePaths[0])
        ]);
        if (resource.callId !== anchor.callId || resource.source?.part !== anchor.part
            || resource.source?.fragment !== anchor.fragment || resource.source?.scope !== chosen.scope
            || time.scope !== chosen.scope || time.eventIndex !== member.captureEvent) {
          throw new Error('成员或计时位置不符。');
        }
        target.replaceChildren(node('p', '资源事件 #' + resource.source.eventIndex + ' · 采集事件 #' + time.eventIndex),
          node('p', '来源开始 ' + stamp(time.startMs) + ' · 来源结束 ' + stamp(time.endMs)));
        if (resource.payloadPath) target.append(button('阅读来源载荷',
          trigger => reader.payload('原生资源的载荷', resource.payloadPath, trigger)));
      }));
      plot.append(locate, track(timing, params.fromMs, params.toMs));
      row.append(plot, button('选择组内比较活动 #' + member.captureEvent, () => compare(timing)));
      return row;
    }
    async function load(cursor, trigger) {
      if (trigger) trigger.disabled = true;
      try {
        const page = await api.request(api.path('evidence/timeline', { ...params, cursor }));
        if (generation !== revision) return;
        if (page.summary?.cohort?.ownerScope !== chosen.scope) throw new Error('资源组返回了错误的作用域。');
        if (!cursor) {
          summary.replaceChildren(node('p', page.observedObservations
            ? '快照内观测 ' + number(page.observedObservations) + ' · 未绑定可信计时 ' + number(page.unboundObservations)
              + (page.ambiguousObservations ? ' · 绑定冲突 ' + number(page.ambiguousObservations) : '')
            : page.budgetLimited ? '来源不完整，不能确认本机是否观测到。' : '当前快照没有本机资源观测；不等于从未执行。'));
          if (!page.summary.counts.valid && page.observedObservations)
            summary.append(node('p', '当前组没有可信时长；未知不是 0。'));
          summary.append(...countSummary(page));
        }
        const batch = page.members.map(item);
        members.append(...batch);
        footer.replaceChildren();
        if (page.nextCursor) footer.append(button('下一页资源成员', source => load(page.nextCursor, source)));
        if (cursor) batch[0]?.querySelector('button')?.focus();
      } catch (error) {
        if (generation === revision) {
          if (!cursor) summary.replaceChildren();
          problem(error, summary);
          if (trigger) trigger.disabled = false;
        }
      }
    }
    load(null);
  }
  return { show, refresh, supports };
}
function stamp(value) {
  return value == null ? '未知' : new Date(value).toISOString();
}
