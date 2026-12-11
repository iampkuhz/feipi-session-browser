  function createCallRecords(base, params) {
    var panel = qs(document, '[data-call-records]');
    var legacy = qs(document, '[data-legacy-records]');
    var tbody = qs(panel, 'tbody');
    var paging = qs(panel, '[data-call-pagination]');
    var isCodex = qs(document, 'meta[name="session-source"]')?.content === 'codex';
    var forcedLegacy = ['records', 'round', 'subagent', 'subagentround', 'subagent_round',
      'execution', 'trace_status'].some(function (name) {
      if (name === 'records') return params.get(name) === 'legacy';
      if (name === 'trace_status') return ['failed', 'low-cache'].includes(params.get(name));
      return Boolean(params.get(name));
    });
    var url = new URL(location.href);
    ['records', 'round', 'subagent', 'subagentround', 'subagent_round', 'execution', 'trace_status', 'call'].forEach(function (key) {
      url.searchParams.delete(key);
    });
    url.hash = 'session-records';
    var returnLink = qs(legacy, '[data-record-view="calls"]');
    returnLink.href = url.href;
    returnLink.hidden = !(isCodex && forcedLegacy);
    url.searchParams.set('records', 'legacy');
    qs(panel, '[data-record-view="legacy"]').href = url.href;

    var endpoint = base + '/calls?limit=25';
    var rendered = null;
    var openedLegacy = forcedLegacy;
    function showLegacy() {
      openedLegacy = true;
      panel.hidden = true;
      legacy.hidden = false;
      if (rendered?.callCount) returnLink.hidden = false;
    }
    function append(part, fresh) {
      if (fresh) {
        tbody.replaceChildren();
        rendered = part;
      }
      part.calls.forEach(function (call) { tbody.append(callRecordRow(call)); });
      var offset = rendered.offset;
      var total = rendered.callCount;
      var count = tbody.childElementCount;
      qs(panel, '[data-call-count]').textContent = '模型调用（已确认）：' + formatNumber(total);
      qs(panel, '[data-call-coverage]').textContent =
        (rendered.evidenceCoverage.complete ? '身份已覆盖' : '仅列可确认身份；请求尝试次数未知')
        + (rendered.legacyRecordCount ? ' · 另有未确认调用身份的旧记录' : '');
      var previous = qs(paging, '[data-content-pagination]');
      if (offset || part.nextCursor || previous) {
        var pager = contentPager(paging, '模型调用', count, total, part.nextCursor, function (cursor) {
          var current = rendered;
          return readSessionContentPage(endpoint + '&' + new URLSearchParams({ cursor: cursor })).then(function (next) {
            if (current === rendered) append(next, false);
          });
        }, previous);
        if (offset) {
          pager.firstElementChild.textContent = '模型调用 · 第 ' + (offset + 1) + '–' + (offset + count) + ' 条 / ' + total + ' ';
          var first = makeEl('a', 'sd-btn sd-btn--secondary sd-btn--sm', '返回调用清单首段');
          first.href = returnLink.href;
          pager.prepend(first);
        }
      }
      var showCalls = total > 0 && !openedLegacy;
      panel.hidden = !showCalls;
      legacy.hidden = showCalls;
    }
    return {
      useCalls: isCodex && !forcedLegacy,
      initialUrl: endpoint,
      showLegacy: showLegacy,
      apply: function (part) { append(part, true); },
      async locate(target, current) {
        if (openedLegacy || rendered?.callCount === 0) return false;
        var part;
        try {
          part = await readSessionContentPage(endpoint + '&' + new URLSearchParams({ target: target }));
        } catch (error) {
          if (!current()) return true;
          if (error.httpStatus === 404) return false;
          throw error;
        }
        if (!current()) return true;
        var exact = part.calls[0];
        if (!exact || (exact.identity !== target && exact.callId !== target)) {
          throw new Error('调用定位返回了不同身份的记录');
        }
        if (exact.scope === 'subagent' && exact.identity !== target) return false;
        append(part, true);
        var row = tbody.firstElementChild;
        row.tabIndex = -1;
        row.focus({ preventScroll: true });
        scrollTraceTarget(row, false);
        return true;
      }
    };
  }

  function callRecordRow(call) {
    var tr = makeEl('tr', 'sd-call-row');
    tr.dataset.callIdentity = call.identity;
    var identity = makeEl('td');
    identity.append(makeEl('strong', '', call.callKey), makeEl('div', 'sd-trace-sub', call.responseId));
    var scope = { main: '主 Agent', subagent: '子 Agent', auxiliary: '辅助请求' }[call.scope] || '归属未知';
    var owner = makeEl('td');
    owner.append(makeEl('span', '', scope), makeEl('div', 'sd-trace-sub', call.model || '模型未记录'));
    var usage = call.usage;
    var amount = isMeasuredToken(usage.total) ? formatNumber(usage.total) + ' · 实报'
      : isMeasuredToken(usage.knownTotal) ? formatNumber(usage.knownTotal) + ' · 已知部分'
        : usage.status === 'conflict' ? '来源计量冲突' : '未上报';
    var time = makeEl('td', '', localTime(call.timestamp) || '未记录');
    var actions = makeEl('td');
    var group = makeEl('div', 'sd-attribution-actions');
    var request = exactCallPayloadButton(call, 'request', 'Request');
    var response = exactCallPayloadButton(call, 'response', 'Response');
    group.append(request, response);
    (call.localTools || []).forEach(function (tool) {
      if (tool.resultUrl) {
        var result = toolPayloadLink(tool.id, 'result', tool.name, response, call.callKey, tool.name || '工具');
        result.textContent = 'Tool Result · ' + (tool.name || '未命名工具');
        result.dataset.payloadUrl = tool.resultUrl;
        result.dataset.localCallTool = tool.evidence;
        group.append(result);
      } else {
        var note = missingToolOutputLabel(tool.outputPresence,
          tool.evidence === 'ownership_unverified' ? '结果归属未确认' : '结果未记录');
        group.append(makeEl('span', 'sd-trace-sub', (tool.name || '工具') + ' · ' + note));
      }
    });
    if (call.moreLocalTools) group.append(makeEl('span', 'sd-trace-sub', '更多工具见 Response'));
    actions.append(group);
    tr.append(identity, owner, makeEl('td', '', amount), time, actions);
    return tr;
  }

  function exactCallPayloadButton(call, side, label) {
    var direction = call[side];
    var request = side === 'request';
    var button = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', label);
    button.type = 'button';
    button.dataset.action = 'open-payload';
    button.dataset.payloadId = payloadIdFor(call, request ? 'req' : 'resp');
    button.dataset.payloadKind = payloadKindFor(call, request ? 'req' : 'resp');
    button.dataset.payloadTitle = call.callKey + ' · ' + label;
    button.dataset.payloadUrl = direction.payloadUrl;
    button.dataset.attributionPath = direction.attributionUrl;
    button.callPayloadEvidence = {
      identity: call.identity,
      callId: call.callId,
      callKey: call.callKey,
      scope: call.scope,
      direction: side,
      content: direction.compatibilityContent,
      usage: call.usage
    };
    return button;
  }
