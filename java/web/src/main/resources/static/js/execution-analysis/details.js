import { button, hitScope, node, ms, kinds, reasons, scopeLabel, tokenTable } from './view.js';

const observations = {
  declared_name_only: '只观察到工具声明，不代表执行',
  catalog_in_context: '客户端上下文含目录，不代表激活',
  definition_in_context: '客户端上下文含定义，不代表采用',
  instruction_envelope_only: '观察到指令包装，不证明当次读取',
  advertised_definition: '只观察到目录声明，不代表执行',
  client_result_observed: '客户端记录了结果，不等同服务端执行或模型采用',
  not_confirmed: '执行或结果尚无充分证据'
};

export function detailPanel(env) {
  const { host, api, reader, compare, detailLink, problem, resourcePanel } = env;
  let serial = 0;

  function selection(entry) {
    const intent = ++serial;
    host.replaceChildren();
    if (!entry) {
      host.append(node('p', '选择时间线活动、调用、资源或检索命中。'));
      return;
    }
    const result = entry.activity;
    if (result) {
      const activity = result.activity;
      host.append(node('h3', kinds[activity.kind] || activity.kind),
        node('p', scopeLabel(activity.ownerScope) + ' · ' + activity.activityId),
        node('p', result.status === 'INTERVAL'
          ? '耗时 ' + ms(result.durationMs) + ' · 同层排它 ' + ms(result.exclusiveMs)
          : (result.status === 'POINT' ? '可信时间点 · ' : '未计入 · ') + (reasons[result.reason] || result.reason)),
        node('p', '选中项的时间窗：[' + new Date(entry.from).toISOString()
          + ', ' + new Date(entry.to).toISOString() + ')'));
      (result.sourcePaths || []).forEach((path, index) => host.append(button('回读原生时间证据 ' + (index + 1),
        focus => reader.open('原生时间证据', focus, async target => {
          const source = await api.request(path);
          if (source.scope !== activity.ownerScope) throw new Error('来源与选中活动的作用域不一致。');
          target.replaceChildren(node('p', scopeLabel(source.scope) + ' · 事件 #' + source.eventIndex
            + ' · ' + source.phase), node('p', '来源开始 ' + instant(source.startMs)
            + ' · 来源结束 ' + instant(source.endMs)));
        }))));
      host.append(button('加入两段比较', () => compare(entry)));
    } else if (entry.hit) {
      const hit = entry.hit, anchor = hit.anchor;
      host.append(node('h3', anchor.field === 'TOOL_RESULT' ? '工具结果命中' : anchor.field + ' 命中'),
        node('p', '记录 #' + anchor.callIndex + ' · ' + scopeLabel(hitScope(anchor))),
        node('p', '采集层：' + anchor.capture + ' · 片段 ' + anchor.part
          + (anchor.sourceRecord == null ? '' : ' · 来源事件 ' + anchor.sourceRecord)));
      if (hit.relationsPath) host.append(button('回读精确工具结果与引用',
        focus => reader.occurrence(hit.relationsPath, focus, hit)));
      else if (anchor.field !== 'TOOL_RESULT') host.append(button('回读所属调用载荷',
        focus => reader.payload('所属调用载荷 · ' + anchor.field, hit.payloadPath, focus, anchor)));
      else host.append(node('p', '未签发精确工具结果入口，不能以其他结果替代。'));
    } else {
      const row = entry.row;
      host.append(node('h3', kinds[row.kind] || row.kind),
        node('p', '记录 #' + row.call.callIndex + ' · ' + scopeLabel(row.scope)));
      if (row.path) {
        host.append(node('p', sourceDescription(row.source)));
        if (resourcePanel.supports(row.source.kind) && row.source.resourceKey) {
          host.append(button('查看此资源的时间分布', () => {
            resourcePanel.show(row.source.kind, row.scope, row.source.resourceKey);
            const panel = document.querySelector('[data-resource-group]');
            panel.focus();
          }));
        }
        host.append(button('回读资源来源', focus => reader.open('原生资源证据', focus, async target => {
          const data = await api.request(row.path);
          if (data.callId !== row.call.callId || data.source?.scope !== row.scope
              || data.source?.part !== row.source.part || data.source?.fragment !== row.source.fragment
              || data.source?.eventIndex !== row.source.eventIndex) {
            throw new Error('回读位置与当前选中来源不符。');
          }
          target.replaceChildren(node('p', scopeLabel(data.source.scope) + ' · ' + sourceDescription(data.source)));
          const observed = data.toolObservation;
          if (observed) {
            target.append(node('p', observations[observed.outcome] || '结果状态未确认。'));
            if (observed.serverExecution) target.append(node('p', '缺服务端证据。'));
            if (observed.markdownObservation) target.append(node('p', '客户端观察到文档读取结果。'));
            if (!observed.complete) target.append(node('p', '结果来源不完整，不能断言没有其他结果。'));
            (observed.occurrences || []).forEach((path, index) => target.append(button(
              '精确工具结果 ' + (index + 1), focus => reader.occurrence(path, focus))));
          }
          if (data.payloadPath) target.append(button('阅读来源载荷',
            focus => reader.payload('原生资源的载荷', data.payloadPath, focus)));
        })));
      } else {
        const usage = row.call.usage;
        host.append(tokenTable(usage, true));
        const source = usage.reasoningEvidence;
        if (source) {
          host.append(node('p', 'Claude Code ' + source.cliVersion + ' · 流式证据第 '
            + source.terminalLine + ' 行 · 未分类输出 ' + source.unclassifiedOutput));
        }
      }
    }
    renderRelations(entry, intent);
  }

  function renderRelations(entry, intent) {
    const result = entry.activity?.activity;
    const scope = result?.ownerScope || entry.row?.scope || (entry.hit && hitScope(entry.hit.anchor));
    const call = entry.row?.call.callId || entry.hit?.anchor.callId;
    const section = node('section', null, 'ea-support');
    section.append(node('h3', '有据关系'));
    const region = node('div');
    section.append(region);
    host.append(section);
    if (entry.hit?.relationsPath) {
      region.append(node('p', '工具结果的消费关系沿精确结果入口核对；不根据同文匹配。'));
    } else if (result) {
      region.append(node('p', '以下按活动所属上下文查看有据往来，不声称与该时间段存在因果。'));
    }
    if (!scope) return;
    const links = node('div');
    section.append(links);
    let found = 0;

    async function load(cursor, source) {
      source.disabled = true;
      try {
        const data = await api.request(api.path('collaboration', { view: 'exchanges', limit: 50, cursor }));
        if (intent !== serial) return;
        const matching = (data.items || []).filter(row => row.sourceLocator && (
          call ? row.actor === scope && row.callId === call : row.actor === scope || row.target === scope
        ));
        for (const row of matching) {
          const label = relationLabel(row);
          if (!label) continue;
          found++;
          const text = scopeLabel(row.actor) + ' → ' + label + ' → ' + scopeLabel(row.target);
          const fact = node('div');
          fact.append(node('p', text), node('p', '来源：' + row.sourceLocator, 'ea-muted'));
          if (row.callId) {
            const link = node('a', '在 Session Detail 定位该记录');
            const url = new URL(detailLink.href);
            const back = url.searchParams.get('back');
            url.search = '';
            if (back) url.searchParams.set('back', back);
            url.searchParams.set('call', row.callId);
            if (row.toolId) url.searchParams.set('execution', row.toolId);
            link.href = url.pathname + url.search;
            fact.append(link);
          }
          region.append(fact);
        }
        const note = node('p', found ? '仅列当前已核查的记录，不以重叠推断等待。'
          : '已读取的范围未提供可确认的关系，不代表历史中不存在。');
        links.replaceChildren(note);
        if (data.nextCursor) links.append(button('继续检查协作记录', button => load(data.nextCursor, button)));
        const focus = links.querySelector('button') || note;
        focus.tabIndex = 0;
        focus.focus({ preventScroll: true });
      } catch (error) {
        if (intent === serial) problem(error, links);
      } finally {
        source.disabled = false;
      }
    }
    links.append(button('读取选中项的协作来源', source => load(null, source)));
  }
  return { selection };
}

function instant(value) {
  return value == null ? '未知' : new Date(value).toISOString();
}

function sourceDescription(source) {
  return '事件 #' + (source.eventIndex >= 0 ? source.eventIndex : '未知') + ' · 片段 ' + source.part
    + '/' + source.fragment + ' · ' + (observations[source.observation] || source.observation)
    + '；只陈述客户端来源。';
}

function relationLabel(row) {
  if (row.joinObservation === 'reported_target_completed') return '等待工具报告本次目标完成';
  const explicitActor = row.actor === 'main' && row.actorIdentityReason === 'main_context'
    || row.actor?.startsWith('subagent:') && row.actorIdentityReason === 'explicit_instance';
  const target = /^subagent:(?!unknown-sidechain:).+/.test(row.target || '');
  if (!explicitActor || !target || row.parentIssue || !row.callId || !row.toolId) return null;
  if (row.kind === 'delegate' && row.phase === 'declaration' && row.childIncluded
      && ['explicit_parent_tool', 'child_candidate_available'].includes(row.reason)) return '明确委派记录';
  if (row.kind === 'input' && row.phase === 'declaration' && row.reason === 'explicit_target') {
    return '明确追加输入（不证明送达）';
  }
  return null;
}
