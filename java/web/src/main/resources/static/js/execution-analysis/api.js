export function bindApi(base, generation) {
  const prefix = base + '/';
  function checked(path) {
    const url = new URL(path, location.origin);
    if (url.origin !== location.origin || !url.pathname.startsWith(prefix) || url.hash
        || url.username || url.password) throw new Error('证据链接不属于当前会话。');
    return url;
  }
  async function request(path, body) {
    const url = checked(path);
    const headers = { Accept: 'application/json' };
    if (generation) headers['X-Session-Index-Generation'] = generation;
    if (body) headers['Content-Type'] = 'application/json';
    const response = await fetch(url, {
      headers, cache: 'no-store', method: body ? 'POST' : 'GET',
      body: body ? JSON.stringify(body) : undefined
    });
    const actual = response.headers.get('X-Session-Index-Generation');
    if (response.status === 409 || (response.ok && generation && actual !== generation)) {
      if (response.status === 409) {
        const failure = await response.json().catch(() => ({}));
        if (failure.error === 'evidence_not_indexed') throw new Error('会话没有可使用的冻结证据。');
      }
      const error = new Error('证据或快照已失效，请重新定位当前会话。');
      error.stale = true;
      throw error;
    }
    if (!response.ok) throw new Error('无法确认此窗口或锚点（HTTP ' + response.status + '）。未替换为其他记录。');
    return response.json();
  }
  function path(resource, values) {
    const params = new URLSearchParams(Object.entries(values || {}).filter(([, value]) => value != null));
    return prefix + resource + (params.size ? '?' + params : '');
  }
  function payload(path, params, id) {
    const url = checked(path);
    if (!url.pathname.startsWith(prefix + 'payload/') || (id && decodeURIComponent(url.pathname.slice(
      (prefix + 'payload/').length)) !== id)) throw new Error('无法确认原文的载荷身份。');
    for (const [key, value] of Object.entries(params || {})) {
      if (value == null) url.searchParams.delete(key);
      else url.searchParams.set(key, value);
    }
    return url;
  }
  return { request, path, checked, payload };
}

export function selectOptions(select, entries) {
  const old = select.value;
  select.replaceChildren(...entries.map(([key, label]) => {
    const option = document.createElement('option');
    option.value = key;
    option.textContent = label;
    return option;
  }));
  if (entries.some(([key]) => key === old)) select.value = old;
}

export function clusterRows(ledger) {
  const links = new Map((ledger.sourceLinks || []).map(link => [
    JSON.stringify([link.callId, link.part, link.fragment]), link.sourcePath
  ]));
  const rows = [];
  for (const call of ledger.records || []) {
    rows.push({ key: JSON.stringify(['call', call.callId]), kind: call.type,
      scope: call.usage.ownerScope, call });
    for (const source of call.activitySources || []) {
      const id = JSON.stringify([call.callId, source.part, source.fragment]);
      const path = links.get(id);
      if (path) rows.push({ key: id, kind: source.kind, scope: source.scope, call, source, path });
    }
  }
  return rows;
}

export function callWindow(fromCall, toCall) {
  return Number.isSafeInteger(fromCall) && Number.isSafeInteger(toCall)
    && fromCall >= 1 && toCall > fromCall && toCall - fromCall <= 100 && toCall <= 2147483647;
}
