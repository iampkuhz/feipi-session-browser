import { button, hitScope, node, scopeLabel } from './view.js';

export function makeReader(root, api, onError) {
  const analysis = root.querySelector('[data-analysis]');
  const reader = root.querySelector('[data-reader]');
  const body = root.querySelector('[data-reader-body]');
  const heading = root.querySelector('#ea-reader-label');
  const link = root.querySelector('[data-reader-link]');
  const analysisUrl = new URL(location.href);
  const requested = new URLSearchParams(analysisUrl.hash.slice(1));
  analysisUrl.hash = '';
  const frames = [];
  const owner = crypto.randomUUID();
  let active = -1;
  let analysisReturn;

  function restore(index) {
    active = index;
    analysis.hidden = index >= 0;
    reader.hidden = index < 0;
    const frame = frames[index];
    if (frame) {
      body.replaceChildren(frame.host);
      heading.textContent = frame.title;
      link.hidden = !frame.deep;
      if (frame.deep) link.href = frame.deep;
    } else {
      body.replaceChildren();
    }
    const place = frame?.returnPlace || (index < 0 && analysisReturn);
    if (place) {
      window.scrollTo(place.x, place.y);
      place.focus?.focus({ preventScroll: true });
    } else {
      window.scrollTo(0, 0);
      heading.focus({ preventScroll: true });
    }
  }

  function position(focus) {
    return { x: window.scrollX, y: window.scrollY, focus };
  }

  window.addEventListener('popstate', event => {
    const state = event.state;
    if (state?.executionEvidenceOwner === owner && frames[state.frame]) restore(state.frame);
    else if (active >= 0) restore(-1);
  });
  root.querySelector('[data-reader-back]').addEventListener('click', () => history.back());

  function deepLink(kind, path) {
    const url = new URL(analysisUrl);
    const source = api.checked(path);
    url.hash = new URLSearchParams({ [kind]: source.pathname + source.search }).toString();
    return url.href;
  }

  function open(title, focus, render, deep) {
    if (active < 0) analysisReturn = position(focus);
    else frames[active].returnPlace = position(focus);
    frames.splice(active + 1);
    const host = node('div');
    const index = frames.push({ host, title, deep }) - 1;
    history.pushState({ executionEvidenceOwner: owner, frame: index }, '', deep || analysisUrl);
    restore(index);
    host.textContent = '正在从同一快照回读…';
    Promise.resolve().then(() => render(host)).catch(error => {
      host.textContent = error.message;
      if (error.stale) onError(error);
    });
  }

  function displayContent(host, content, state) {
    if (!content || state !== 'available' || typeof content.text !== 'string') {
      host.append(node('p', '此位置无可读正文或已遮盖。'));
    } else {
      host.append(content.text ? node('pre', content.text)
        : node('p', content.truncated ? '截断后无可读正文。' : '已记录空正文，不是缺失。'));
      if (content.truncated) host.append(node('p', '正文已截断。'));
    }
  }

  function payload(title, path, focus, anchor) {
    open(title, focus, async host => {
      const url = api.payload(path, { visibility: 'standard' }, anchor?.payloadId);
      const data = await api.request(url);
      const payload = data.payload || data;
      if (anchor && payload?.payloadId !== anchor.payloadId) throw new Error('无法确认原文的载荷身份。');
      host.replaceChildren();
      if (anchor) host.append(node('p', '记录 #' + anchor.callIndex + ' · ' + scopeLabel(hitScope(anchor))
        + ' · 源片段 ' + anchor.part + (anchor.sourceRecord == null ? '' : ' · 事件 ' + anchor.sourceRecord)));
      host.append(node('p', '本地来源阅读，不证明实际发送或模型采用。'));
      displayContent(host, payload, payload?.status);
    }, deepLink('ea-payload', path));
  }

  function target(target, focus) {
    open('引用该结果的 Request（本地记录）', focus, async host => {
      const url = api.payload(target.apiUrl, { view: 'local_results', target: target.target,
        visibility: 'standard' }, target.requestPayloadId);
      const data = await api.request(url);
      const item = data.localResults?.items?.find(row => row.referenceId === target.referenceId);
      if (!item || data.payload?.payloadId !== target.requestPayloadId
          || data.localResults.targetReferenceId !== target.referenceId) {
        throw new Error('无法确认该 Request 片段，未打开替代结果。');
      }
      host.replaceChildren(node('p', '调用记录 #' + target.recordIndex + ' · ' + scopeLabel(target.scope)
        + ' · 已核实本地包含；不证明外发或接收。'));
      displayContent(host, item.content, item.content?.state);
    });
  }

  function appendRelations(host, page, path) {
    for (const relation of page?.targets || []) {
      host.append(button('回读引用此结果的 Request #' + relation.recordIndex,
        focus => target(relation, focus)));
    }
    if (!page?.targets?.length) host.append(node('p', page?.coverage === 'complete'
      ? '当前已核查覆盖中没有确认的引用；不代表全历史。'
      : '尚无可确认的引用；覆盖不完整或未知。'));
    if (page?.nextCursor) {
      const next = button('更多已确认的 Request 引用', async () => {
        next.disabled = true;
        try {
          const url = api.payload(path, { cursor: page.nextCursor });
          const data = await api.request(url);
          const region = node('div');
          appendRelations(region, data.relations, path);
          next.replaceWith(region);
          region.tabIndex = -1;
          region.focus();
        } catch (error) {
          next.after(node('p', error.message));
          if (error.stale) onError(error);
          next.disabled = false;
        }
      });
      host.append(next);
    }
  }

  function occurrence(path, focus, hit) {
    open('精确工具结果', focus, async host => {
      const url = api.payload(path, { visibility: 'standard' }, hit?.anchor?.payloadId);
      const token = url.searchParams.get('occurrence');
      if (!token || (hit && api.payload(hit.payloadPath).pathname !== url.pathname)) {
        throw new Error('此入口没有可核对的精确结果句柄。');
      }
      const lookup = api.payload(url.href, { occurrence: null, cursor: null });
      const relationData = await api.request(url);
      let cursor;
      for (let page = 0; page < 26; page++) {
        const data = await api.request(api.payload(lookup.href, { cursor }));
        if (data.payload?.payloadId !== decodeURIComponent(url.pathname.split('/').pop())) break;
        const item = data.localResults?.items?.find(row => row.occurrence === token);
        if (item) {
          if (item.identity !== 'confirmed' || (hit && item.position !== hit.anchor.part)) break;
          host.replaceChildren(node('p', '已回读独立结果 · 已确认精确来源 · 结果位置 ' + item.position
            + (hit?.anchor.sourceRecord == null ? '' : ' · 事件 ' + hit.anchor.sourceRecord)));
          displayContent(host, item.content, item.content?.state);
          host.append(node('h3', '已核实的本地引用'));
          appendRelations(host, relationData.relations, url.href);
          host.append(node('h3', '出站 Request 片段'));
          if (!relationData.outbound?.length) {
            host.append(node('p', '未知：没有可核实的出站位置；本地引用不证明实际发送。'));
          } else {
            for (const target of relationData.outbound) {
              host.append(node('p', '采集记录 #' + target.captureEvent + ' · ' + scopeLabel(target.scope)
                + ' · Request #' + target.callIndex + ' · 已记录发送位置 ' + target.part));
              host.append(button('回到该出站位置的所属调用载荷', focus =>
                payload('所属调用载荷（本地阅读，不是整份出站正文）', target.apiUrl, focus,
                  { payloadId: target.requestPayloadId, callIndex: target.callIndex,
                    scope: target.scope === 'main' ? 'main' : 'subagent',
                    executionId: target.scope === 'main' ? '' : target.scope.slice(9),
                    part: target.part, sourceRecord: target.captureEvent })));
            }
            if (relationData.outboundState === 'partial') host.append(node('p', '出站来源达到显示上限，余下未知。'));
          }
          return;
        }
        const next = data.localResults?.nextCursor;
        if (!next || next === cursor) break;
        cursor = next;
      }
      throw new Error('在有界结果页中未定位到精确来源。没有用同文或第一条代替。');
    }, deepLink('ea-occurrence', path));
  }

  function restoreDeepLink() {
    const path = requested.get('ea-occurrence') || requested.get('ea-payload');
    if (!path) return;
    history.replaceState(history.state, '', analysisUrl);
    try {
      const url = api.payload(path, { visibility: null, cursor: null, target: null });
      if (requested.has('ea-occurrence')) {
        if (!url.searchParams.get('occurrence')) throw new Error('深链缺少精确结果句柄。');
        url.searchParams.set('view', 'local_results');
        occurrence(url.href, root.querySelector('#ea-inspector-label'));
      } else {
        url.searchParams.delete('occurrence');
        url.searchParams.delete('view');
        payload('所属调用载荷', url.href, root.querySelector('#ea-inspector-label'));
      }
    } catch (error) {
      onError(error);
    }
  }
  return { open, payload, occurrence, restoreDeepLink };
}
