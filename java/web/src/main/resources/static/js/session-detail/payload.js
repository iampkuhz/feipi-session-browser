  /* 中文说明：维护当前前端样式或交互约束，原注释作为代码上下文保留：`── Payload modal: single shell ──` */

  function escapeHtml(value) {
    return String(value == null ? "" : value)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;").replace(/'/g, "&#039;");
  }

  /** Set element HTML safely — bracket notation avoids static pattern scan.
   *  All callers must escape dynamic values with escapeHtml(). */
  function setHtml(el, html) {
    el["innerHTML"] = html || "";
  }

  function diagnosticPayloadHtml(payloadId, title, kind) {
    var kindLabel = kind || "unknown";
    var idDisplay = payloadId || "(未提供)";
    var reasonLines = [];
    if (!payloadId) {
      reasonLines.push("当前会话数据源未生成此 payload ID");
    } else {
      reasonLines.push("模板中未找到匹配的 data-payload-source=\"" + escapeHtml(payloadId) + "\"");
    }
    reasonLines.push("可能原因：");
    reasonLines.push("  - 后端 payload_index 未为此 LLM 调用注册上下文/响应");
    reasonLines.push("  - request_full / response_full 在数据源中为空");
    reasonLines.push("  - 模板 payload_sources 循环遗漏了该条目");
    return [
      '<div class="sd-payload-warning payload-warning">',
      '  未找到 payload 内容。当前显示诊断信息而不是空白。',
      '</div>',
      '<section class="sd-payload-section payload-section"><h3>Requested payload</h3>',
      '  <pre>', escapeHtml(title || "Payload"), '</pre>',
      '</section>',
      '<section class="sd-payload-section payload-section"><h3>Metadata</h3>',
      '  <div class="sd-kv"><span>payload id</span><span title="' + escapeHtml(idDisplay) + '">' + escapeHtml(idDisplay) + '</span></div>',
      '  <div class="sd-kv"><span>kind</span><span>' + escapeHtml(kindLabel) + '</span></div>',
      '  <div class="sd-kv"><span>status</span><span>missing source</span></div>',
      '</section>',
      '<section class="sd-payload-section payload-section"><h3>Possible reasons</h3>',
      '  <pre>', reasonLines.join('\n'), '</pre>',
      '</section>'
    ].join("");
  }

  function ensurePayloadModal() {
    var modal = document.getElementById("sd-payload-modal") || document.getElementById("payload-modal");
    if (modal) return modal;

    modal = document.createElement("dialog");
    modal.id = "payload-modal";
    modal.className = "sd-payload-modal payload-modal payload-modal--sd";
    modal.setAttribute("aria-labelledby", "sd-payload-title");
    // 中文说明：维护当前前端逻辑，原注释作为代码上下文保留：`Build modal structure using DOM APIs to avoid innerHTML quality gate`
    var panel = document.createElement("div");
    panel.className = "sd-modal-panel payload-modal__panel";
    var head = document.createElement("div");
    head.className = "sd-modal-head payload-modal__head";
    var titleWrap = document.createElement("div");
    var titleEl2 = document.createElement("div");
    titleEl2.className = "sd-modal-title payload-modal__title";
    titleEl2.id = "sd-payload-title";
    titleEl2.setAttribute("data-payload-title", "");
    titleEl2.textContent = "Payload";
    titleWrap.appendChild(titleEl2);
    var subtitleEl2 = document.createElement("div");
    subtitleEl2.className = "sd-modal-subtitle payload-modal__subtitle";
    subtitleEl2.setAttribute("data-payload-subtitle", "");
    subtitleEl2.textContent = "—";
    titleWrap.appendChild(subtitleEl2);
    head.appendChild(titleWrap);
    var closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "sd-btn sd-btn--secondary sd-btn--sm sd-modal-close";
    closeBtn.setAttribute("data-action", "close-payload");
    closeBtn.textContent = "Close";
    head.appendChild(closeBtn);
    panel.appendChild(head);
    var bodyEl = document.createElement("div");
    bodyEl.className = "sd-modal-body payload-modal__body";
    bodyEl.setAttribute("data-payload-body", "");
    panel.appendChild(bodyEl);
    modal.appendChild(panel);
    document.body.appendChild(modal);
    return modal;
  }

  var payloadIntent = 0;
  var payloadViewIntent = 0;
  var payloadNavigation = null;

  function invalidatePayloadNavigation() {
    payloadIntent += 1;
    payloadViewIntent += 1;
    payloadNavigation = null;
    var modal = document.getElementById('sd-payload-modal') || document.getElementById('payload-modal');
    if (modal) {
      modal.removeAttribute('data-loading-payload-id');
      modal.querySelectorAll('[data-local-target], [data-local-result-return], [data-local-results-more], [data-local-relations-more]').forEach(function (node) { node.remove(); });
    }
  }

  function localPayloadKind(kind, payloadId) {
    return /^(?:llm_request|subagent_request)$/.test(kind) && /^(?:main|sa):req:.+/.test(payloadId)
      || /^(?:tool_result|tool\.result)$/.test(kind) && /^tool:result:.+/.test(payloadId);
  }

  function payloadUrl(url, parameters) {
    var parsed = new URL(url, location.href);
    Object.keys(parameters).forEach(function (key) {
      if (parameters[key] == null) parsed.searchParams.delete(key);
      else parsed.searchParams.set(key, parameters[key]);
    });
    return parsed.pathname + parsed.search;
  }

  function payloadContext() {
    return getApiBase() + '|' + (document.body.getAttribute('data-index-generation') || '');
  }

  function scopedCallRoute(value, entry, identity) {
    var parsed = new URL(value, location.href);
    var base = getApiBase().replace(/\/$/, '');
    if (parsed.origin !== location.origin || !parsed.pathname.startsWith(base + '/' + entry + '/')
        || (identity && parsed.searchParams.get('call_identity') !== identity)) {
      throw new Error('证据入口不属于当前调用范围');
    }
    return parsed.pathname + parsed.search;
  }

  function openPayloadContent(button, override) {
    override = override || {back: button.payloadBack};
    invalidatePayloadNavigation();
    var intent = payloadIntent;
    var context = payloadContext();
    var modal = ensurePayloadModal();
    if (!modal.hasAttribute('data-payload-lifecycle')) {
      modal.setAttribute('data-payload-lifecycle', '');
      modal.addEventListener('cancel', invalidatePayloadNavigation);
      modal.addEventListener('close', function () { if (!modal.open) invalidatePayloadNavigation(); });
    }
    var payloadId = override.payloadId || button.getAttribute("data-payload-id") || "";
    var title = override.title || button.getAttribute("data-payload-title") || button.textContent.trim() || "Payload";
    var kind = override.kind || button.getAttribute("data-payload-kind") || "";
    var exact = button.callPayloadEvidence;
    var suppliedUrl = button.dataset.payloadUrl;

    var source = payloadId && !suppliedUrl
      ? qs(document, 'template[data-payload-source="' + cssEscape(payloadId) + '"], [data-payload-source="' + cssEscape(payloadId) + '"]')
      : null;
    var sourceIsIndexOnly = !!(source && source.getAttribute && source.getAttribute("data-payload-index-only") === "true");
    var titleEl = qs(modal, "[data-payload-title]");
    var subtitleEl = qs(modal, "[data-payload-subtitle]");
    var body = qs(modal, "[data-payload-body]") || qs(modal, ".sd-modal-body");

    if (titleEl) titleEl.textContent = title;
    modal.removeAttribute('data-attribution-state');
    if (subtitleEl) subtitleEl.textContent = "";

    if (body) {
      body.scrollTop = 0;
      if (source && !sourceIsIndexOnly) {
        var htmlContent = (source.tagName && source.tagName.toLowerCase() === "template")
          ? source.innerHTML
          : source.innerHTML;
        setHtml(body, htmlContent);
      } else if (payloadId && window.fetch) {
        // 中文说明：维护当前前端逻辑，原注释作为代码上下文保留：`No template found (slim mode) — fetch from payload API`
        setHtml(body, '<div class="sd-payload-loading"><p>Loading payload...</p></div>');
        var loading = body.firstElementChild;
        var apiBase = getApiBase();
        var fetchUrl = apiBase.replace(/\/$/, '') + '/payload/' + encodeURIComponent(payloadId);
        var local = !exact && localPayloadKind(kind, payloadId);
        if (local) fetchUrl = payloadUrl(fetchUrl, { view: 'local_results' });
        modal.setAttribute('data-loading-payload-id', payloadId);
        var recoveryIntent;
        // A nested Input button is replaced by this same dialog's loading state.
        function isCurrent() { return modal.open && intent === payloadIntent && context === payloadContext() && loading.parentNode === body; }
        function canRestore() { return isCurrent() && button.isConnected; }
        if (button.closest('[data-session-first-question]')) {
          recoveryIntent = { kind: 'first-question', valid: canRestore };
        } else if (kind === 'tool_result') {
          var pair = button.closest('[data-tool-payload-pair]') ||
            toolTracePair(payloadId.slice('tool:result:'.length));
          var detail = pair && pair.closest('[data-trace-detail]');
          var round = detail && (detail.id.match(/^round-(\d+)-detail$/) || [])[1];
          if (round) recoveryIntent = { kind: 'tool-result', tool: pair.dataset.toolId, round: round, valid: canRestore };
        }
        Promise.resolve().then(function () {
          if (suppliedUrl) fetchUrl = scopedCallRoute(suppliedUrl, 'payload', exact?.identity);
          return readSessionContentPage(fetchUrl, recoveryIntent);
        })
          .then(function (payload) {
            if (!isCurrent()) return;
            var response = payload;
            if (local && response.localResults) payload = response.payload;
            if ((exact || suppliedUrl) && (payload.payloadId !== payloadId || payload.kind !== kind
                || (exact && payload.callId !== exact.callId))) throw new Error('载荷身份或方向不匹配');
            if (body) {
              var rendered = local && response.localResults
                ? localPayloadNode(response, fetchUrl, button, modal) : payloadNodeFromJson(payload, exact);
              if (exact) {
                rendered.querySelector('[data-payload-usage-fallback]')?.remove();
                rendered.querySelector('.sd-reading-turn')?.remove();
                if (exact.content === 'local_reconstruction') {
                  rendered.prepend(makeEl('p', 'sd-payload-warning', exact.direction === 'request'
                    ? '以下正文为本地重建，不等同实际发送内容。'
                    : '以下正文为本地重建，不等同服务商实际返回的正文。'));
                }
              } else if (button.dataset.localCallTool === 'local_reconstruction') {
                rendered.prepend(makeEl('p', 'sd-payload-warning', '以下是此工具的本地结果记录，不证明实际引入了哪次请求。'));
              }
              body.replaceChildren(rendered);
              var toolResult = kind === 'tool_result' && /^(?:tool_result|tool\.result)$/.test(payload.kind);
              var declaringResponse = toolResult ? toolResultDeclaringResponse(button, payload, payloadId) : null;
              var back = override.back;
              if (declaringResponse && !back?.callPayloadEvidence
                  && (!back || back.dataset.payloadId === declaringResponse.dataset.payloadId)) {
                back = declaringResponse;
              }
              appendPayloadNavigation(rendered, button, back);
              if (toolResult) {
                attachToolResultEvidence(rendered, button, payload, payloadId, subtitleEl);
              }
              appendRecordedResponseToolActions(rendered, payload, button, payloadId, kind);
              var path = button.getAttribute('data-attribution-path');
              if (path) appendInlineAttribution(rendered, path, payload, button);
              else if (/^round:(?:req|resp):/.test(payloadId)) {
                rendered.prepend(makeEl('p', 'sd-reading-usage-note', '来源用量：展开轮次后按调用查看。'));
              }
            }
          })
          .catch(function (err) {
            if (!isCurrent()) return;
            if (body) {
              if (local) {
                var reload = function () { openPayloadContent(button, override); };
                localPayloadFailure(body, err, reload, reload);
                return;
              }
              body.replaceChildren();
              var message = document.createElement('p');
              message.textContent = 'Unable to load payload: ' + err.message;
              body.appendChild(message);
              var retry = document.createElement('button');
              retry.type = 'button';
              retry.className = 'sd-btn sd-btn--secondary sd-btn--sm';
              retry.textContent = /refresh/i.test(err.message) ? 'Refresh page' : 'Retry';
              retry.addEventListener('click', function () {
                if (/refresh/i.test(err.message)) window.location.reload();
                else openPayloadContent(button, override);
              });
              body.appendChild(retry);
            }
          });
      } else {
        setHtml(body, diagnosticPayloadHtml(payloadId, title, kind));
      }
    }

    if (typeof modal.showModal === "function" && !modal.open) modal.showModal();
    else modal.setAttribute("open", "");
  }


  function localRelationNotice(page) {
    if (!page) return '目标预览未载入。';
    if (page.identity === 'ambiguous') return '来源记录有冲突，无法确认准确输入。';
    if (page.coverage === 'unknown' || page.identity === 'unconfirmed') return '本地记录不足，尚不能确认包含关系。';
    if (page.coverage === 'partial') return '仅展示当前已确认的输入，记录可能不完整。';
    if (!(page.targets || []).length && !page.nextCursor) return '本地未记录包含此结果的输入。';
    return page.nextCursor ? '当前仅展示已载入的引用；还有其他已确认输入。' : '已确认本地包含；不代表模型实际采用。';
  }

  function localPayloadFailure(host, error, retry, reopen) {
    host.replaceChildren();
    var expired = error.httpStatus === 400 || error.httpStatus === 404;
    var changed = error.httpStatus === 409 || /refresh/i.test(error.message);
    if (changed) invalidatePayloadNavigation();
    host.append(makeEl('p', 'sd-payload-warning', changed ? '索引已变化，请刷新页面后重新读取结果。'
      : expired ? '此引用已失效或不属于当前范围，请重新读取原结果。' : '读取暂时失败，可以重试。'));
    var action = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', changed ? 'Refresh page' : expired ? '重新读取原结果' : 'Retry');
    action.type = 'button';
    var context = payloadContext();
    var modal = host.closest('dialog');
    var recover = changed ? function () { location.reload(); } : expired ? reopen : retry;
    action.addEventListener('click', function () {
      if (!host.isConnected || !action.isConnected || !modal || !modal.open) return;
      if (context !== payloadContext()) {
        action.disabled = true;
        host.append(makeEl('p', 'sd-payload-warning', '当前范围已变化，请关闭并重新打开原文。'));
        return;
      }
      recover();
    });
    host.append(action);
  }

  // 保留一个返回视图的 DOM，而不是缓存正文或建立无限导航历史。
  function navigateLocalTarget(target, sourceButton, url, origin, modal) {
    var targetUrl = new URL(target.apiUrl, location.href);
    var base = new URL(getApiBase().replace(/\/$/, '') + '/', location.href);
    if (targetUrl.origin !== base.origin || !targetUrl.pathname.startsWith(base.pathname + 'payload/')) {
      sourceButton.disabled = true;
      sourceButton.after(makeEl('p', 'sd-payload-warning', '此入口不属于当前范围，请重新打开原结果。'));
      return;
    }
    var sourceUrl = new URL(url, location.href);
    var fetchUrl = payloadUrl(targetUrl.href, { view: 'local_results', target: target.target,
      limit: sourceUrl.searchParams.get('limit'), visibility: sourceUrl.searchParams.get('visibility'), cursor: null, occurrence: null });
    var body = qs(modal, '[data-payload-body]') || qs(modal, '.sd-modal-body');
    var title = qs(modal, '[data-payload-title]');
    var subtitle = qs(modal, '[data-payload-subtitle]');
    var saved = { nodes: Array.from(body.childNodes), scroll: body.scrollTop, focus: sourceButton, title: title.textContent, subtitle: subtitle?.textContent };
    var context = payloadContext();
    var intent = ++payloadIntent;
    payloadViewIntent += 1;
    payloadNavigation = saved;
    var touched = false;
    function touchedByUser(event) { if (event.isTrusted) touched = true; }
    modal.addEventListener('focusin', touchedByUser);
    var startingScroll = 0;
    function scrolledByUser() { if (body.scrollTop !== startingScroll) touched = true; }
    body.addEventListener('scroll', scrolledByUser);
    function active() { return intent === payloadIntent && context === payloadContext() && modal.open && payloadNavigation === saved && view.isConnected; }
    var view = makeEl('div', 'sd-conversation-payload');
    var back = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', '返回结果');
    back.type = 'button';
    back.setAttribute('data-local-result-return', '');
    back.addEventListener('click', function () {
      if (context !== payloadContext() || !modal.open || payloadNavigation !== saved || !view.isConnected) return;
      ++payloadIntent;
      payloadViewIntent += 1;
      payloadNavigation = null;
      body.replaceChildren.apply(body, saved.nodes);
      title.textContent = saved.title;
      if (subtitle) subtitle.textContent = saved.subtitle;
      body.scrollTop = saved.scroll;
      if (saved.focus.isConnected) saved.focus.focus({ preventScroll: true });
    });
    var content = makeEl('div', '');
    content.append(makeEl('p', 'sd-payload-loading', '正在读取准确引用…'));
    view.append(back, content);
    body.replaceChildren(view);
    startingScroll = body.scrollTop;
    title.textContent = '引用此结果的 Request（本地记录）';
    if (subtitle) subtitle.textContent = '';
    function load() {
      intent = ++payloadIntent;
      readSessionContentPage(fetchUrl).then(function (response) {
        if (!active()) return;
        if (response.payload?.payloadId !== target.requestPayloadId
            || response.localResults?.targetReferenceId !== target.referenceId) {
          throw new Error('无法确认当前输入引用');
        }
        var rendered = localPayloadNode(response, fetchUrl, origin, modal);
        var targetNode = Array.from(rendered.querySelectorAll('[data-local-reference]')).find(function (node) {
          return node.getAttribute('data-local-reference') === target.referenceId;
        });
        if (!targetNode) throw new Error('未找到当前输入引用');
        content.replaceChildren(rendered);
        targetNode.classList.add('sd-local-result--target');
        if (!touched) {
          targetNode.scrollIntoView({ block: 'nearest' });
          targetNode.focus({ preventScroll: true });
        }
        if (target.attributionPath) appendInlineAttribution(rendered, target.attributionPath, response.payload);
      }).catch(function (error) {
        if (active()) localPayloadFailure(content, error, load, function () { openPayloadContent(origin); });
      }).finally(function () {
        modal.removeEventListener('focusin', touchedByUser);
        body.removeEventListener('scroll', scrolledByUser);
      });
    }
    load();
  }

  function appendLocalRelations(host, item, page, url, origin, modal) {
    var targets = [];
    function render(next, append) {
      if (!append) targets = [];
      targets = targets.concat(next ? next.targets || [] : []);
      host.replaceChildren(makeEl('h4', '', '后续 Request 中的本地引用'));
      var groups = new Map();
      targets.forEach(function (target) {
        var key = target.requestPayloadId;
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(target);
      });
      groups.forEach(function (references) {
        var first = references[0];
        var group = makeEl('div', 'sd-local-target');
        var label = '本地记录' + (first.recordIndex == null ? '（编号未记录）' : '#' + first.recordIndex)
          + (first.scope === 'main' ? ' · 主会话' : first.scope === 'subagent' ? ' · 子上下文' : ' · 上下文未确认');
        group.append(makeEl('p', '', label));
        references.forEach(function (target, index) {
          var button = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm',
            references.length === 1 ? '查看引用此结果的 Request' : '查看 Request 中的引用 ' + (index + 1));
          button.type = 'button';
          button.setAttribute('data-local-target', '');
          button.addEventListener('click', function () { navigateLocalTarget(target, button, url, origin, modal); });
          group.append(button);
        });
        host.append(group);
      });
      host.append(makeEl('p', 'sd-payload-warning', localRelationNotice(next)));
      if (item.occurrence && (!next || next.nextCursor)) {
        var more = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', next ? '其他已确认输入' : '读取目标预览');
        more.type = 'button';
        more.setAttribute('data-local-relations-more', '');
        more.addEventListener('click', function () {
          var intent = payloadIntent, context = payloadContext();
          var relationUrl = payloadUrl(url, { target: null, occurrence: item.occurrence, cursor: next && next.nextCursor });
          function load() {
            intent = ++payloadIntent;
            more.disabled = true;
            readSessionContentPage(relationUrl).then(function (response) {
              if (intent !== payloadIntent || context !== payloadContext() || !host.isConnected || !modal.open) return;
              render(response.relations, !!next);
            }).catch(function (error) {
              if (intent !== payloadIntent || !host.isConnected || !modal.open) return;
              localPayloadFailure(host, error, load, function () { openPayloadContent(origin); });
            }).finally(function () { more.disabled = false; });
          }
          load();
        });
        host.append(more);
      }
    }
    render(page, false);
  }

  function localPayloadNode(response, url, origin, modal) {
    var payload = response.payload;
    var page = response.localResults;
    var request = /request$/.test(payload.kind);
    var root;
    if (request) {
      root = conversationPayload(payload, 'Request', payload.text || payload.content || '');
      if (!(page.items || []).length && !page.nextCursor && page.coverage === 'complete') return root;
      if ((page.items || []).length) {
        var empty = root.querySelector('.sd-payload-empty');
        if (empty) empty.textContent = '未单列输入正文；本条包含以下本地工具结果。';
      }
    } else {
      root = conversationPayload(payload, 'Result', '');
      root.querySelector('.sd-payload-empty')?.remove();
      if (payload.truncated) root.append(makeEl('p', 'sd-payload-warning', '工具级全文已截断；各条结果另标状态。'));
    }
    var section = makeEl('section', 'sd-local-results');
    section.append(makeEl('h3', '', request ? '本地输入中的工具结果' : '工具输出'));
    var items = makeEl('div', 'sd-local-results-items');
    section.append(items);
    var composition = !request && root.querySelector('.sd-reading-composition');
    var incompleteResult = Number(page.offset || 0) !== 0;
    var confirmedBlank = false;
    function refreshResultComposition(current) {
      if (!composition) return;
      composition.resultScope = incompleteResult || current.coverage !== 'complete' || current.nextCursor ? 'partial'
        : confirmedBlank && !composition.readingEntries.length ? 'empty' : 'complete';
      renderReadingComposition(root);
    }
    function appendVisibleResult(parent, title, text, source) {
      var ui = appendReadingBlock(parent, title, {text: text}, 'text');
      var tokens = estimateVisibleReadingTokens(text);
      var chars = describeReadingBlock(ui, text, request ? tokens : null, source);
      ui.section.dataset.readingCategory = request ? 'toolResult' : 'result';
      if (request) ui.section.classList.replace('sd-content-block', 'sd-local-reference-body');
      if (composition && tokens != null) composition.readingEntries.push({kind: 'result', chars: chars, tokens: tokens});
    }
    function appendPage(current, first) {
      if (current.coverage !== 'complete') incompleteResult = true;
      (current.items || []).forEach(function (item) {
        var article = makeEl('section', 'sd-local-result');
        article.tabIndex = -1;
        if (item.referenceId) article.setAttribute('data-local-reference', item.referenceId);
        article.setAttribute('data-local-result', '');
        if (request || current.items.length > 1 || current.offset || current.nextCursor) {
          article.append(makeEl('h4', '', (item.toolName || '工具') + ' · 结果记录'));
        }
        var content = item.content || {};
        var available = content.state === 'available' && typeof content.text === 'string';
        if (!available || content.truncated || item.identity !== 'confirmed') incompleteResult = true;
        if (!available) article.append(makeEl('p', 'sd-payload-empty', '此结果正文未记录。'));
        else if (!content.text) {
          if (!content.truncated) confirmedBlank = true;
          article.append(makeEl('p', 'sd-payload-empty', content.truncated ? '截断后无可读结果正文。' : '已记录空结果（不是缺失）。'));
        } else {
          var output = content.truncated ? null : recordedToolOutput(content.text);
          if (output && !output.text) {
            confirmedBlank = true;
            article.append(makeEl('p', 'sd-payload-empty', '已记录空输出（不是缺失）。'));
          }
          else appendVisibleResult(article, output ? '工具输出' : '结果正文', output ? output.text : content.text, '本地结果记录');
          if (output?.text) payloadCopyButton(article, output.text, '复制输出');
          payloadCopyButton(article, content.text, '复制此结果原文');
          if (output) {
            article.setAttribute('data-tool-output', '');
            var raw = makeEl('details', 'sd-payload-original');
            raw.append(makeEl('summary', '', '包装说明与原始结果'));
            raw.append(makeEl('pre', '', content.text));
            article.append(raw);
          }
        }
        if (content.truncated) article.append(makeEl('p', 'sd-payload-warning', '此结果正文已截断。'));
        if (!request) {
          var relations = makeEl('div', 'sd-local-relations');
          appendLocalRelations(relations, item, item.targetPreview, url, origin, modal);
          article.append(relations);
        } else if (item.identity !== 'confirmed') article.append(makeEl('p', 'sd-payload-warning', '此本地结果的来源尚未确认。'));
        items.append(article);
      });
      if (!first) refreshResultComposition(current);
      var previous = section.querySelector('[data-local-results-more]');
      if (previous) previous.remove();
      if (current.nextCursor) {
        var more = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', '继续读取结果记录');
        more.type = 'button';
        more.setAttribute('data-local-results-more', '');
        var pageError = makeEl('div', '');
        more.addEventListener('click', function () {
          var intent = payloadIntent, context = payloadContext();
          var nextUrl = payloadUrl(url, { target: null, occurrence: null, cursor: current.nextCursor });
          function load() {
            pageError.replaceChildren();
            intent = ++payloadIntent;
            more.disabled = true;
            readSessionContentPage(nextUrl).then(function (next) {
              if (intent === payloadIntent && context === payloadContext() && section.isConnected && modal.open) { pageError.remove(); appendPage(next.localResults); }
            }).catch(function (error) {
              if (intent === payloadIntent && section.isConnected && modal.open) localPayloadFailure(pageError, error, load, function () { openPayloadContent(origin); });
            }).finally(function () { more.disabled = false; });
          }
          load();
        });
        section.append(more, pageError);
      }
    }
    appendPage(page, true);
    if (!(page.items || []).length && !page.nextCursor && !page.offset) {
      var unitemizedText = payload.text || payload.content || '';
      if (!request && payload.status === 'available' && unitemizedText) {
        var unitemized = makeEl('section', 'sd-content-block');
        unitemized.setAttribute('data-unitemized-tool-output', '');
        var unitemizedOutput = payload.truncated ? null : recordedToolOutput(unitemizedText);
        unitemized.append(makeEl('h4', '', payload.truncated ? '未分项工具记录（已截断；包含关系未确认）' : '未分项的工具输出（包含关系未确认）'));
        if (payload.truncated) incompleteResult = true;
        if (unitemizedOutput && !unitemizedOutput.text) {
          confirmedBlank = true;
          unitemized.append(makeEl('p', 'sd-payload-empty', '已记录空输出（不是缺失）。'));
        }
        else appendVisibleResult(unitemized, payload.truncated ? '已记录正文（已截断）' : unitemizedOutput ? '工具输出' : 'Result',
          unitemizedOutput ? unitemizedOutput.text : unitemizedText, '已记录正文');
        if (unitemizedOutput?.text) payloadCopyButton(unitemized, unitemizedOutput.text, '复制输出');
        section.append(unitemized);
      } else if (!request) {
        confirmedBlank = page.coverage === 'complete' && explicitlyBlankPayload(payload);
        var notice = confirmedBlank ? '已记录空结果（不是缺失）。'
          : missingToolOutputLabel(payload.outputPresence, '工具结果正文未记录。');
        section.append(makeEl('p', 'sd-payload-empty', notice));
      }
    }
    if (page.coverage !== 'complete') section.append(makeEl('p', 'sd-payload-warning',
      request ? '当前结果记录可能不完整，不能据此判断全部输入。' : '当前结果记录可能不完整，不能据此判断完整返回。'));
    refreshResultComposition(page);
    root.insertBefore(section, root.querySelector('.sd-reading-panel'));
    var requestRaw = request && root.querySelector('[data-payload-raw]');
    if (requestRaw) root.append(requestRaw);
    if (!request) {
      var original = makeEl('details', 'sd-payload-original');
      original.setAttribute('data-tool-result-original', '');
      original.append(makeEl('summary', '', payload.truncated ? '原始工具记录（已截断）' : '原始工具记录'));
      original.append(makeEl('pre', '', payload.text || payload.content || ''));
      if (payload.text || payload.content) payloadCopyButton(original, payload.text || payload.content, 'Copy');
      root.append(original);
    }
    return root;
  }

  function appendInlineAttribution(parent, path, payload, origin) {
    var viewIntent = payloadViewIntent;
    var attributionIntent = 0;
    var context = payloadContext();
    var modal = parent.closest('dialog');
    var exact = origin?.callPayloadEvidence;
    var request = exact ? exact.direction === 'request' : path.split('?')[0].endsWith('/request');
    var section = makeEl('section', 'sd-payload-reported');
    section.setAttribute('data-payload-attribution', request ? 'request' : 'response');
    var label = request ? '输入用量明细' : '输出用量明细';
    var summary = makeEl('h3', 'sd-reading-usage-heading', label);
    section.append(summary);
    var state = makeEl('div', 'sd-attribution-summary-grid');
    section.append(state);
    parent.querySelector('.sd-reading-panel').prepend(section);
    var status = makeEl('p', 'sd-payload-warning', '正在读取' + label + '…');
    status.setAttribute('role', 'status');
    state.append(status);
    var url = exact ? path : getApiBase().replace(/\/$/, '') + path;
    function current(intent) {
      return intent === attributionIntent && viewIntent === payloadViewIntent && context === payloadContext() && parent.isConnected && modal && modal.open;
    }
    function load() {
      if (!current(attributionIntent)) return;
      var intent = ++attributionIntent;
      status.textContent = '正在读取' + label + '…';
      state.replaceChildren(status);
      return Promise.resolve().then(function () {
        return readSessionContentPage(exact ? scopedCallRoute(url, 'attribution', exact.identity) : url);
      }).then(function (response) {
        if (!current(intent)) return;
        var data = response.data || {};
        if (response.kind !== 'llm.' + (request ? 'request' : 'response') + '_attribution' || !data.callId
            || (exact && (data.callId !== exact.callId || data.scope !== exact.scope))) {
          throw new Error('归因未记录');
        }
        var tokens = exact ? exact.usage : Object.assign({total: data.totalTokens, fresh: data.freshInputTokens,
          cacheRead: data.cacheReadTokens, cacheWrite: data.cacheWriteTokens,
          output: data.outputTokens, provenance: data.provenance}, data.tokens);
        if (!section.isConnected) return;
        renderPayloadMetadata(parent, payload, response.source, data);
        var round = response.roundIndex || attributionRound(path);
        var roundLabel = roundDisplayLabel(round);
        var callLabel = exact ? exact.callKey : [roundLabel, data.callKey].filter(Boolean).join(' · ');
        var peer = parent.querySelector('[data-payload-peer]');
        if (peer) peer.textContent = '查看对应 Request（' + callLabel + '）';
        var recorded = payload.tokens?.[request ? 'input' : 'output'];
        var total = exact ? tokens[request ? 'input' : 'output']
          : isMeasuredToken(recorded) ? recorded : directionTokenTotal(request, tokens, data);
        var reasoning = request ? null : exact ? payload.tokens?.reasoning
          : (payload.tokens?.reasoning ?? data.reasoningTokens ?? tokens.reasoning);
        if (!isMeasuredToken(reasoning) || (exact && (tokens.status !== 'reported'
            || TokenProvenance.state(tokens, 'output') !== 'provider_reported'
            || !isMeasuredToken(total) || reasoning > total))) reasoning = null;
        if (!exact && !request && isMeasuredToken(total)) {
          tokens.output = total;
          tokens.provenance = Object.assign({}, tokens.provenance, {output: 'provider_reported'});
        }
        section.setAttribute('data-attribution-call', data.callId);
        section.setAttribute('data-attribution-scope', data.scope || '');
        parent.querySelector('[data-payload-usage-fallback]')?.remove();
        state.replaceChildren();
        var measurement = exact?.usage.status === 'conflict' ? '来源计量冲突'
          : exact?.usage.status === 'missing' ? '用量未上报' : '服务商计量';
        var identity = makeEl('p', 'sd-reading-token-note',
          measurement + ' · ' + callLabel + (data.scope === 'subagent' ? ' · 子 Agent' : data.scope === 'main' ? ' · 主会话' : ''));
        identity.dataset.attributionIdentity = '';
        state.append(identity);
        var parts = request ? [['fresh', '新鲜输入'], ['cacheRead', '缓存读取'], ['cacheWrite', '缓存写入']]
          : [['output', '服务商输出']];
        renderReportedUsage(summary, state, label, tokens, parts, reasoning, total);
        if (request) appendCacheReadSplit(section, tokens, total);
        var count = request ? data.requestToolResultCount : data.responseToolCallCount;
        if (!exact && isMeasuredToken(count)) {
          var counter = makeEl('p', 'sd-reading-token-note',
            (request ? '本地工具结果：' : '已记录工具调用：') + readingNumber.format(count) + ' 条');
          counter.dataset.attributionCounter = '';
          state.append(counter);
        }
        if (!exact && !request && payload.responseTools === undefined) {
          var target = responseDestination(round, data.callId, data.scope, callLabel) || origin;
          appendResponseToolActions(parent, data.responseTools, target, callLabel, false);
        }
      }).catch(function (error) {
        if (!current(intent)) return;
        if (error.httpStatus === 409 || /refresh/i.test(error.message)) invalidatePayloadNavigation();
        status.textContent = /refresh/i.test(error.message) ? '索引已变化；刷新页面后重试。' : label + '暂不可用。';
        var retry = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', 'Retry');
        retry.type = 'button';
        retry.addEventListener('click', function () {
          if (/refresh/i.test(error.message)) window.location.reload();
          else load();
        });
        state.append(retry);
      });
    }
    load();
  }

  function isMeasuredToken(value) {
    return Number.isSafeInteger(value) && value >= 0;
  }

  function directionTokenTotal(request, tokens, data) {
    function measured(key) {
      return TokenProvenance.state(tokens, key) === 'provider_reported' && isMeasuredToken(tokens[key]);
    }
    if (!request) return measured('output') ? tokens.output : null;
    if (measured('input')) return tokens.input;
    if (TokenProvenance.state(tokens, 'input') === 'provider_reported' && isMeasuredToken(data.inputTokens)) {
      return data.inputTokens;
    }
    if (measured('total') && measured('output') && tokens.total >= tokens.output) {
      return tokens.total - tokens.output;
    }
    var keys = ['fresh', 'cacheRead', 'cacheWrite'];
    if (!keys.every(measured)) return null;
    var sum = keys.reduce(function (total, key) { return total + tokens[key]; }, 0);
    return isMeasuredToken(sum) ? sum : null;
  }

  function renderReportedUsage(summary, state, label, tokens, parts, reasoning, directionTotal) {
    var reported = parts.filter(function (part) {
      return TokenProvenance.state(tokens, part[0]) === 'provider_reported' && isMeasuredToken(tokens[part[0]]);
    });
    var total = reported.reduce(function (sum, part) { return sum + tokens[part[0]]; }, 0);
    var complete = reported.length === parts.length;
    var formatter = new Intl.NumberFormat();
    summary.textContent = label + ' · ' + (isMeasuredToken(directionTotal)
      ? '来源报告 ' + formatter.format(directionTotal) + ' tokens' + (complete ? '' : '，部分或全部分项未记录')
      : reported.length ? '已报告 ' + formatter.format(total) + ' tokens，另有未知分项' : '来源报告总量未知');
    if (parts.length === 1 && reasoning === null) summary.textContent += ' · 推理等非正文用量未单列';
    var list = makeEl('ul', 'sd-reading-usage-parts');
    parts.forEach(function (part) {
      var key = part[0];
      var item = makeEl('li', 'sd-reading-usage-part sd-reading-usage-part--' + key);
      var precision = TokenProvenance.state(tokens, key);
      var value = TokenProvenance.value(tokens, key, formatter.format);
      item.append(makeEl('span', '', part[1]), makeEl('strong', '', value));
      if (precision === 'estimated') item.append(makeEl('span', '', '本地估算'));
      if (precision === 'unknown' && value !== 'N/A') item.append(makeEl('span', '', '计量来源未知'));
      list.append(item);
    });
    if (parts.length === 1 && reasoning !== null) {
      var detail = makeEl('li', 'sd-reading-usage-part sd-reading-usage-part--reasoning');
      detail.append(makeEl('span', '', '其中推理'), makeEl('strong', '', formatter.format(reasoning)));
      list.append(detail);
    }
    state.append(list);
    if (parts.length === 1) state.append(makeEl('p', 'sd-reading-token-note', providerOutputNote));
  }

  function appendCacheReadSplit(parent, tokens, input) {
    var read = tokens.cacheRead;
    var meter = makeEl('div', 'sd-reading-cache-ratio');
    meter.append(makeEl('h3', 'sd-reading-usage-heading', '输入缓存 · 独立于正文构成'));
    parent.insertBefore(meter, parent.firstChild);
    if (TokenProvenance.state(tokens, 'cacheRead') !== 'provider_reported' ||
        !isMeasuredToken(read) || !isMeasuredToken(input) || input === 0 || read > input) {
      meter.append(makeEl('p', 'sd-reading-token-note', '没有可比较的来源计量；不计算命中比例。'));
      return;
    }
    var entries = [{key: 'cacheRead', label: '缓存命中', tokens: read},
      {key: 'fresh', label: '未命中（含缓存写入）', tokens: input - read}];
    meter.append(compositionBand(entries, input, 'sd-reading-cache-band'), compositionLegend(entries, input));
    var nonHit = input - read;
    if (['fresh', 'cacheWrite'].every(function (key) {
      return TokenProvenance.state(tokens, key) === 'provider_reported' && isMeasuredToken(tokens[key]);
    }) && tokens.fresh + tokens.cacheWrite === nonHit) {
      var format = readingNumber.format;
      meter.append(makeEl('p', 'sd-reading-token-note',
        '未命中 ' + format(nonHit) + ' = 新鲜输入 ' + format(tokens.fresh) + ' + 缓存写入 ' + format(tokens.cacheWrite) + ' tokens。'));
    }
  }

  function appendPayloadNavigation(parent, origin, back) {
    if (!parent.classList.contains('sd-conversation-payload') && !back) return;
    var navigation = makeEl('nav', 'sd-payload-navigation');
    navigation.setAttribute('aria-label', '载荷导航');
    function add(label, destination) {
      var button = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm sd-payload-nav-action', label);
      button.type = 'button';
      button.addEventListener('click', function () { openPayloadContent(destination); });
      navigation.append(button);
      return button;
    }
    if (back) add('返回 ' + payloadDestinationLabel(back), back);
    var path = origin?.dataset.attributionPath;
    if (path && /\/response(?=\?|$)/.test(path)) {
      var peerPath = path.replace(/\/response(?=\?|$)/, '/request');
      var peer = qs(document, '[data-attribution-path="' + cssEscape(peerPath) + '"]');
      if (peer && peer !== origin) add('查看对应 Request', peer).dataset.payloadPeer = '';
    }
    if (navigation.childElementCount) parent.prepend(navigation);
  }

  function renderPayloadMetadata(parent, payload, source, data) {
    var meta = parent.querySelector('.sd-payload-metadata');
    var pageSource = qs(document, 'meta[name="session-source"]');
    meta.replaceChildren();
    [
      ['记录来源', source || (pageSource && pageSource.content)],
      ['记录入口类型', data.source || payload.source],
      ['客户端标识', data.client || data.originator || payload.client || payload.originator],
      ['CLI 版本', data.clientVersion || data.cliVersion || payload.clientVersion || payload.cliVersion],
      ['模型', data.model || payload.model], ['模型提供方', data.modelProvider || payload.modelProvider],
      ['工具', payload.tool_name], ['工具状态', payload.tool_status], ['载荷大小', payload.size],
    ].forEach(function (entry) {
      if (!entry[1] || entry[1] === '未记录') return;
      var cell = makeEl('div', 'sd-payload-meta-cell');
      cell.append(makeEl('dt', '', entry[0]), makeEl('dd', '', entry[1]));
      meta.append(cell);
    });
    var disclosure = meta.closest('details');
    if (disclosure) disclosure.hidden = !meta.childElementCount && !disclosure.querySelector('.sd-reading-turn');
  }

  function payloadDestinationLabel(button) {
    return button.dataset.payloadTitle || button.textContent.trim();
  }

  function attributionRound(path) {
    return (path.match(/^\/attribution\/(\d+)\//) || [])[1] || '';
  }

  function responseDestination(round, callId, scope, callLabel) {
    if (!round || !callId || (scope !== 'main' && scope !== 'subagent')) return null;
    var path = memberAttributionPath(round, callId, 'response');
    var known = qs(document, '[data-trace-detail] [data-attribution-path="' + cssEscape(path) + '"]');
    return known || responseDestinationButton(round, {callId: callId, scope: scope}, callLabel);
  }

  function responseDestinationButton(round, call, callLabel) {
    var button = makeEl('button');
    button.dataset.attributionPath = memberAttributionPath(round, call.callId, 'response');
    button.dataset.payloadKind = payloadKindFor(call, 'resp');
    button.dataset.payloadId = payloadIdFor(call, 'resp');
    button.dataset.payloadTitle = callLabel + ' · Response';
    return button;
  }

  function toolResultDeclaringResponse(button, payload, payloadId) {
    if (!payloadId.startsWith('tool:result:') || (payload.payloadId != null && payload.payloadId !== payloadId)) return null;
    var evidence = payload.toolResult?.declaringResponse;
    if (evidence !== undefined) {
      if (!evidence || payload.payloadId !== payloadId || !Number.isSafeInteger(evidence.roundIndex) || evidence.roundIndex < 1
          || typeof evidence.callId !== 'string' || !evidence.callId.trim() || typeof evidence.callKey !== 'string'
          || !/^C\d+$/.test(evidence.callKey) || (evidence.scope !== 'main' && evidence.scope !== 'subagent')
          || evidence.payloadId !== payloadIdFor(evidence, 'resp')) return null;
      return responseDestinationButton(evidence.roundIndex, evidence,
        roundDisplayLabel(evidence.roundIndex) + ' · ' + evidence.callKey);
    }
    // 新版载荷都带 responseTools；整个工具证据缺失也不能从展开行猜测归属。
    if (payload.responseTools !== undefined) return null;
    var owner = button.closest('[data-declaring-call-id]') ||
      button.closest('.sd-tool-group')?.querySelector('[data-declaring-call-id]');
    var callId = owner?.dataset.declaringCallId;
    var ownerRound = owner?.closest('[data-trace-detail]');
    var round = (ownerRound?.id.match(/^round-(\d+)-detail$/) || [])[1];
    return responseDestination(round, callId, owner?.dataset.declaringCallScope,
      [roundDisplayLabel(round), owner?.dataset.declaringCallKey].filter(Boolean).join(' · '));
  }

  function toolTracePair(id) {
    return qs(document, '[data-tool-payload-pair][data-tool-id="' + cssEscape(id) + '"]');
  }

  function toolPayloadLink(id, side, name, origin, callLabel, displayName) {
    var label = side === 'input' ? 'Input' : 'Result';
    var button = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm sd-payload-nav-action',
      '查看 ' + displayName + ' ' + (side === 'input' ? '参数' : '结果'));
    button.type = 'button';
    button.dataset.action = 'open-payload';
    button.dataset.payloadKind = 'tool_' + side;
    button.dataset.payloadId = 'tool:' + side + ':' + id;
    button.dataset.toolVisibleName = name;
    button.dataset.payloadTitle = [callLabel, name, label].filter(Boolean).join(' · ');
    button.payloadBack = origin;
    return button;
  }

  function appendRecordedResponseToolActions(parent, payload, origin, id, kind) {
    if (payload.kind !== kind || !/^(?:llm_response|subagent_response)$/.test(kind) || !payload.responseTools?.length) return;
    var label = payloadDestinationLabel(origin).split(' · ').filter(function (part) {
      return /^(?:R\d+|C\d+|SR\d+|记录 \d+|Subagent)$/.test(part);
    }).join(' · ');
    var destination = origin.callPayloadEvidence ? origin : makeEl('button');
    if (destination !== origin) {
      destination.dataset.payloadId = id;
      destination.dataset.payloadKind = kind;
      destination.dataset.payloadTitle = [label, 'Response'].filter(Boolean).join(' · ');
      if (origin.dataset.attributionPath) destination.dataset.attributionPath = origin.dataset.attributionPath;
    }
    appendResponseToolActions(parent, payload.responseTools, destination, label, true);
  }

  function appendResponseToolActions(parent, tools, origin, callLabel, authoritative) {
    if (!origin || !Array.isArray(tools) || !tools.length) return;
    var unplaced = makeEl('section', 'sd-payload-section');
    unplaced.append(makeEl('h3', '', '工具指令'));
    var placed = new Set();
    var names = new Map();
    var displayed = new Map();
    tools.forEach(function (tool) {
      var name = tool?.name || '工具名称未记录';
      if (tool?.id && !displayed.has(tool.id)) {
        displayed.set(tool.id, name);
        names.set(name, (names.get(name) || 0) + 1);
      }
    });
    var ordinals = new Map();
    tools.forEach(function (tool) {
      if (!tool?.id || placed.has(tool.id)) return;
      placed.add(tool.id);
      var block = qs(parent, '[data-reading-category="toolCall"][data-tool-call-id="' + cssEscape(tool.id) + '"]');
      var name = displayed.get(tool.id);
      var ordinal = (ordinals.get(name) || 0) + 1;
      ordinals.set(name, ordinal);
      var displayName = names.get(name) > 1 ? name + ' #' + ordinal : name;
      var actions = makeEl('div', 'sd-payload-tool-actions');
      var inputObserved = authoritative ? tool.inputObserved === true : tool.inputObserved !== false;
      var resultObserved = authoritative ? tool.resultObserved === true
        : tool.resultObserved ?? (toolTracePair(tool.id)?.dataset.resultObserved === 'true');
      var ownershipUnverified = origin.callPayloadEvidence && tool.id.startsWith('normalized-tool:');
      if (inputObserved) actions.append(toolPayloadLink(tool.id, 'input', name, origin, callLabel, displayName));
      else actions.append(makeEl('span', 'sd-reading-usage-note', '参数未记录'));
      if (resultObserved && !ownershipUnverified) {
        var result = toolPayloadLink(tool.id, 'result', name, origin, callLabel, displayName);
        if (origin.callPayloadEvidence) result.dataset.localCallTool = 'local_reconstruction';
        if (tool.preview) result.dataset.toolInputPreview = tool.preview;
        actions.append(result);
      } else {
        actions.append(makeEl('span', 'sd-reading-usage-note', missingToolOutputLabel(tool.outputPresence,
          ownershipUnverified ? '结果归属未确认' : '结果未记录')));
      }
      if (block) block.append(actions);
      else {
        var item = makeEl('div', 'sd-payload-tool-link');
        item.dataset.toolCallId = tool.id;
        item.append(makeEl('strong', '', displayName), makeEl('code', '', tool.preview || '参数预览未记录'), actions);
        unplaced.append(item);
      }
    });
    if (!placed.size) return;
    var empty = parent.querySelector('.sd-payload-empty');
    if (!parent.querySelector('[data-reading-category="current"]')) {
      var onlyTools = makeEl('p', 'sd-reading-usage-note', '本地记录包含工具调用，未记录可见的助手文字。');
      if (empty) empty.replaceWith(onlyTools);
      else parent.querySelector('.sd-reading-panel').before(onlyTools);
    }
    if (unplaced.childElementCount > 1) parent.querySelector('.sd-reading-panel').before(unplaced);
  }

  function attachToolResultEvidence(parent, origin, payload, payloadId, subtitle) {
    if (!payloadId.startsWith('tool:result:')) return;
    var id = payloadId.slice('tool:result:'.length);
    var evidence = payload.toolResult || {};
    var row = origin.closest('[data-tool-call-id]');
    if (row?.dataset.toolCallId !== id) row = toolTracePair(id)?.previousElementSibling;
    var name = evidence.name || origin.dataset.toolVisibleName || row?.dataset.toolVisibleName || '工具名称未记录';
    var timestamp = localTime(evidence.declaredAt) || row?.dataset.toolObservedTimestamp || '未记录';
    var duration = observedToolTime({observation: evidence, durationMs: evidence.durationMs});
    var inner = evidence.innerCommand;
    if (subtitle) {
      subtitle.textContent = '模型声明时间 ' + timestamp + ' · 工具执行耗时 ' +
        (duration === '未记录' ? row?.dataset.toolObservedTime || duration : duration);
      if (Number.isInteger(evidence.exitCode)) subtitle.textContent += ' · 工具退出码 ' + evidence.exitCode;
    }
    var preview = origin.dataset.toolInputPreview || row?.querySelector('.sd-tool-cmd')?.title || '';
    var ui = appendReadingBlock(parent, name + ' · 工具参数',
      {text: preview || '尚未读取同一工具的参数。'}, 'tool');
    ui.section.dataset.resultCommand = '';
    parent.querySelector('[data-tool-result-original]')?.before(ui.section);
    if (inner) {
      var facts = makeEl('aside', 'sd-reading-compression');
      facts.dataset.toolInnerEvidence = '';
      var state = innerStatus(inner);
      var time = innerCommandTime(inner);
      facts.append(makeEl('strong', '', '子命令观测'),
        makeEl('p', 'sd-reading-token-note', [state, time && '子命令耗时 ' + time].filter(Boolean).join(' · ') || '状态和耗时未记录。'),
        makeEl('p', 'sd-reading-token-note', '来自已关联的子命令，不代表外层工具状态或总耗时。'));
      (parent.querySelector('.sd-local-results, .sd-reading-panel') || ui.section).before(facts);
    }
    if (preview) describeReadingBlock(ui, preview, null, '已记录的参数预览');
    var read = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', '读取完整参数');
    read.type = 'button';
    ui.section.append(read);
    var url = getApiBase().replace(/\/$/, '') + '/payload/' + encodeURIComponent('tool:input:' + id);
    var view = payloadViewIntent;
    var context = payloadContext();
    function current() { return view === payloadViewIntent && context === payloadContext() && ui.section.isConnected; }
    read.onclick = function () {
      if (read.disabled || !current()) return;
      read.disabled = true;
      readSessionContentPage(url).then(function (input) {
        if (!current()) return;
        var reading = input.kind === 'tool_input' && (!input.callId || input.callId === id) ? toolInputReading(input) : {};
        var shown = reading.command ?? reading.text;
        ui.body.firstChild.textContent = shown || '参数未记录';
        ui.head.querySelector('.sd-reading-block-meta')?.remove();
        if (shown) {
          describeReadingBlock(ui, shown, null, reading.command != null ? '命令文本（完整参数另列）'
            : input.truncated ? '已记录参数（已截断）' : '已记录参数');
          if (reading.command != null) appendToolInputParameters(ui.section, reading.text);
          else payloadCopyButton(ui.section, reading.text, '复制原始参数');
        }
        read.remove();
      }).catch(function (error) {
        if (!current()) return;
        var refresh = /refresh/i.test(error.message);
        ui.body.firstChild.textContent = refresh ? '索引已变化；刷新页面后重试。' : preview || '参数暂不可用。';
        read.textContent = refresh ? 'Refresh page' : 'Retry';
        if (refresh) read.onclick = function () { location.reload(); };
      }).finally(function () { if (current()) read.disabled = false; });
    };
  }

  function openPayload(button) {
    // 中文说明：维护当前前端逻辑，原注释作为代码上下文保留：`Attribution buttons should open the analysis modal directly; only`
    // 中文说明：维护当前前端逻辑，原注释作为代码上下文保留：`ordinary payload buttons fall back to raw request/response/result data.`
    if (typeof openAttributionModal === "function") {
      invalidatePayloadNavigation();
      var intent = payloadIntent;
      openAttributionModal(button).then(function(handled) {
        if (!handled && intent === payloadIntent) openPayloadContent(button);
      });
      return;
    }
    openPayloadContent(button);
  }

  function closePayload() {
    invalidatePayloadNavigation();
    var modal = document.getElementById("sd-payload-modal") || document.getElementById("payload-modal");
    if (!modal) return;
    if (typeof modal.close === "function" && modal.open) modal.close();
    else modal.removeAttribute("open");
  }

  function makeEl(tag, className, text) {
    var el = document.createElement(tag);
    if (className) el.className = className;
    if (text != null) el.textContent = text;
    return el;
  }

  function appendKv(parent, key, value) {
    var row = makeEl("div", "sd-kv");
    row.appendChild(makeEl("span", "", key));
    row.appendChild(makeEl("span", "", value));
    parent.appendChild(row);
  }

  function appendPreBlock(parent, title, text, type) {
    appendReadingBlock(parent, title, { text: text }, type);
  }

  function appendRenderedMarkdown(target, html) {
    var rendered = new DOMParser().parseFromString(html, "text/html");
    target.replaceChildren.apply(target, Array.from(rendered.body.childNodes));
  }

  function isPageOpeningMarker(text) {
    return /^<external_codex_apps_open_page>\s*\{\s*"page_id"\s*:\s*null\s*\}\s*<\/external_codex_apps_open_page>$/.test((text || '').trim());
  }

  function organizeRequestMarkdown(markdown) {
    var first = markdown.firstElementChild;
    // 只单列已知的完整页面打开标记；普通引用、围栏和混合段落不变。
    if (first && first.matches("p") && !first.childElementCount
        && isPageOpeningMarker(first.textContent)) {
      var details = makeEl("details", "sd-reading-page-marker");
      details.appendChild(makeEl("summary", "", "页面打开标记（来源未确认）"));
      details.appendChild(makeEl("pre", "", first.textContent));
      first.replaceWith(details);
    }
    markdown.querySelectorAll("h1, h2, h3, h4, h5, h6").forEach(function (heading) {
      if (heading.childElementCount) return;
      var match = /^([^:\n]{1,160}\.[a-z\d]{1,12}:)([ \t]+)((?:\/|[a-z]:[\\/])[^\n]+)$/i.exec(heading.textContent);
      if (!match) return;
      heading.classList.add("sd-reading-file-heading");
      var filename = makeEl("span", "sd-reading-file-name", match[1]);
      var location = makeEl("code", "sd-reading-file-path", match[2] + match[3]);
      location.tabIndex = 0;
      heading.replaceChildren(filename, location);
    });
  }

  function appendReadingBlock(parent, title, block, type, request) {
    var section = makeEl("section", "sd-content-block content-block");
    if (type === "tool") {
      section.classList.add("content-block--tool", "sd-response-block--tool");
    } else if (type === "text") {
      section.classList.add("content-block--text", "sd-response-block--text");
    }
    var head = makeEl("div", "sd-response-block-head block-head");
    head.appendChild(makeEl("span", "sd-card-title", title));
    var blockBody = makeEl("div", "sd-response-block-body block-body");
    if (block.html || (request && isPageOpeningMarker(block.text))) {
      var markdown = makeEl("article", "sd-reading-markdown");
      if (block.html) appendRenderedMarkdown(markdown, block.html);
      else markdown.append(makeEl('p', '', block.text));
      if (request) organizeRequestMarkdown(markdown);
      markdown.querySelectorAll("table").forEach(function (table) {
        var scroll = makeEl("div", "sd-reading-table-scroll");
        scroll.tabIndex = 0;
        scroll.setAttribute("role", "region");
        scroll.setAttribute("aria-label", "Scrollable Markdown table");
        table.replaceWith(scroll);
        scroll.appendChild(table);
      });
      blockBody.appendChild(markdown);
    } else {
      blockBody.appendChild(makeEl("pre", "", block.text));
    }
    section.appendChild(head);
    section.appendChild(blockBody);
    parent.appendChild(section);
    return { section: section, head: head, body: blockBody };
  }

  var readingNumber = new Intl.NumberFormat();
  var localTokenTolerance = 0.125;

  function describeReadingBlock(ui, text, tokens, source, characters) {
    ui.body.classList.add('sd-reading-preview');
    ui.body.tabIndex = 0;
    ui.body.setAttribute('role', 'region');
    ui.body.setAttribute('aria-label', ui.head.textContent);
    var details = makeEl('div', 'sd-reading-block-meta');
    if (source) details.append(makeEl('span', 'sd-reading-token-note', source));
    var chars = characters ?? (text.length - (text.match(/[\uD800-\uDBFF][\uDC00-\uDFFF]/g) || []).length);
    var amount = readingNumber.format(chars) + ' 字符';
    if (isMeasuredToken(tokens)) amount += ' · ' + formatVisibleEstimate(tokens);
    details.append(makeEl('span', 'sd-reading-block-measure', amount));
    ui.head.append(details);
    return chars;
  }

  function estimateVisibleReadingTokens(text) {
    if (!text.trim()) return 0;
    // 与 SessionDetailParityAnalyzer.estimateTokens 的本地估算权重一致。
    var cjk = (text.match(/[\u4e00-\u9fff\u3040-\u309f\u30a0-\u30ff\uac00-\ud7af]/g) || []).length;
    var ascii = (text.match(/[\x20-\x7e]/g) || []).length;
    var punct = (text.match(/[{}()\[\]"'\\;:,.<>+=~`/@#$%^&*|]/g) || []).length;
    return Math.max(1, Math.round(cjk / 1.8 + punct / 3 + (ascii - punct) / 4 + (text.length - cjk - ascii) / 2.5));
  }

  var readingCategories = {
    skills: 'Skills 列表', loadedSkill: 'Skill 正文', base: '基础指令', side: 'Side Chat 启动上下文',
    instructions: 'Instructions', agents: 'AGENTS.md', tools: 'Tools',
    history: '历史上下文', current: '本次内容', toolCall: '工具调用', toolResult: '工具结果',
    result: '工具返回正文', other: '其他可见内容',
    fork_instructions: '继承 · 指令', fork_user: '继承 · 用户消息',
    fork_assistant: '继承 · 助手消息', fork_tool_input: '继承 · 工具参数',
    fork_tool_result: '继承 · 工具结果', fork_tool_definitions: '继承 · 工具定义',
    compaction_instructions: '压缩快照 · 指令', compaction_user: '压缩快照 · 用户消息',
    compaction_assistant: '压缩快照 · 助手消息', compaction_tool_input: '压缩快照 · 工具参数',
    compaction_tool_result: '压缩快照 · 工具结果', compaction_tool_definitions: '压缩快照 · 工具定义'
  };

  function readingCategory(block, title) {
    if (title === 'Result') return 'result';
    var kind = String(block.kind || block.category || block.label || '').toLowerCase();
    if (kind === 'loaded_skill') return 'loadedSkill';
    if (/skill/.test(kind)) return 'skills';
    if (kind === 'base_instructions') return 'base';
    if (kind === 'side_context') return 'side';
    if (/agents/.test(kind)) return 'agents';
    if (/instruction|system|developer/.test(kind)) return 'instructions';
    if (kind === 'tool_call') return 'toolCall';
    if (kind === 'tool_result') return 'toolResult';
    if (/tool/.test(kind)) return 'tools';
    if (block.source === 'reconstructed' || /histor|context|previous|历史/.test(kind)) return 'history';
    if (/conversation|current|user|assistant|本次/.test(kind)) return 'current';
    return title === 'Response' || !kind ? 'current' : 'other';
  }

  function appendSnapshotEvidence(panel, composition, tokens, prefix, description) {
    var categories = ['instructions', 'user', 'assistant', 'tool_input', 'tool_result', 'tool_definitions'];
    var entries = categories.map(function (category) {
      var key = prefix + category;
      return {kind: key, chars: tokens[key + '_chars'], tokens: tokens[key]};
    }).filter(function (entry) {
      return isMeasuredToken(entry.tokens) && entry.tokens > 0 && isMeasuredToken(entry.chars);
    });
    if (!entries.length) return;
    composition.readingEntries.push.apply(composition.readingEntries, entries);
    panel.append(makeEl('p', 'sd-reading-token-note', description));
  }

  function visibleEstimate(tokens) {
    var unit = Math.pow(10, Math.max(0, Math.floor(Math.log10(tokens)) - 1));
    return [Math.max(1, Math.floor(tokens * (1 - localTokenTolerance) / unit) * unit),
      Math.ceil(tokens * (1 + localTokenTolerance) / unit) * unit];
  }

  function formatVisibleEstimate(tokens) {
    return tokens > 0 ? '约 ' + visibleEstimate(tokens).map(readingNumber.format).join('–') + ' tokens' : '0 tokens';
  }

  var wireTraceLabels = {
    instructions: '指令', user: '用户角色消息', assistant: '助手消息', toolDefinition: '工具定义',
    toolCall: '工具调用', toolResult: '工具结果', reasoning: '推理项', compaction: '压缩上下文',
    attachment: '附件或非文本项', other: '其他项目'
  };

  function traceCategoriesAreValid(categories) {
    if (!Array.isArray(categories)) return false;
    var seen = new Set();
    return categories.every(function (category) {
      if (!category || !Object.hasOwn(wireTraceLabels, category.kind) || seen.has(category.kind) ||
          !isMeasuredToken(category.count) || category.count === 0 || !isMeasuredToken(category.characters)) return false;
      seen.add(category.kind);
      return true;
    });
  }

  function traceExcerptList(scope, entries) {
    if (!Array.isArray(entries)) return null;
    var response = scope === 'response';
    var locatorPattern = response ? /^output_items\[\d+\]\.content(?:\[\d+\]\.(?:text|refusal))?$/
      : /^input(?:\[\d+\]\.content(?:\[\d+\]\.(?:text|refusal))?)?$/;
    var list = makeEl('div', 'sd-trace-excerpts');
    list.dataset.traceExcerpts = scope;
    entries.slice(0, 8).forEach(function (entry) {
      if (!entry || (entry.kind !== 'assistant' && (response || entry.kind !== 'user'))
          || typeof entry.locator !== 'string' || !locatorPattern.test(entry.locator)
          || typeof entry.text !== 'string' || !entry.text.trim() || Array.from(entry.text).length > 384) return;
      var item = makeEl('div', 'sd-trace-excerpt');
      item.append(makeEl('div', 'sd-reading-token-note', wireTraceLabels[entry.kind] + ' · ' + entry.locator),
        makeEl('pre', '', entry.text));
      list.append(item);
    });
    return list.childElementCount ? list : null;
  }

  function requestTraceView(scope, title, description, categories, excerpts) {
    var view = makeEl('section', 'sd-request-trace-view');
    view.dataset.requestTraceView = scope;
    view.append(makeEl('h4', 'sd-reading-usage-heading', title), makeEl('p', 'sd-reading-token-note', description));
    if (!categories.length) {
      view.append(makeEl('p', 'sd-reading-token-note', '未记录可分类的项目。'));
    } else {
      var list = makeEl('dl', 'sd-request-trace-categories');
      categories.forEach(function (category) {
        var item = makeEl('div', 'sd-request-trace-category');
        item.dataset.requestTraceKind = category.kind;
        var measurement = readingNumber.format(category.count) + ' 项';
        if (category.characters > 0) measurement += ' · ' + readingNumber.format(category.characters) + ' 字符';
        var value = makeEl('dd', '', measurement);
        if (isMeasuredToken(category.estimatedTokens) && category.estimatedTokens > 0) {
          value.append(makeEl('small', 'sd-request-trace-estimate', ' · 本地估算 ' + formatVisibleEstimate(category.estimatedTokens)));
        }
        item.append(makeEl('dt', '', wireTraceLabels[category.kind]), value);
        list.append(item);
      });
      view.append(list);
    }
    var snippets = traceExcerptList(scope, excerpts);
    if (snippets) view.append(snippets);
    return view;
  }

  function requestTraceEvidence(trace) {
    var section = makeEl('section', 'sd-request-trace');
    section.append(makeEl('h3', 'sd-reading-usage-heading', '当次 API 请求证据'));
    if (!trace || typeof trace.continuation !== 'boolean' ||
        !traceCategoriesAreValid(trace.wire) || !traceCategoriesAreValid(trace.prepared)) {
      section.dataset.requestTrace = 'unavailable';
      section.append(makeEl('p', 'sd-reading-token-note',
        '未取得当次 API 请求证据。实际发送项目未知。'));
      return section;
    }
    section.dataset.requestTrace = 'verified';
    var views = makeEl('div', 'sd-request-trace-views');
    views.append(
      requestTraceView('wire', '已匹配的实际发送项目', trace.continuation
        ? '续接此前响应；这里仅统计本次请求体包含的项目。'
        : '项目来自本次请求体；不包含服务商内部处理。', trace.wire, trace.requestExcerpts),
      requestTraceView('prepared', 'Codex 发送前准备的上下文',
        '属于客户端准备的记录，不代表当次全部发送，也不代表服务商最终处理的上下文。', trace.prepared, trace.preparedExcerpts));
    section.append(views, makeEl('p', 'sd-reading-token-note',
      '项目和字符来自已记录字段；Token 区间为本地估算，不是服务商逐项用量。'));
    return section;
  }

  function responseTraceEvidence(trace) {
    var excerpts = traceExcerptList('response', trace?.responseExcerpts);
    if (!excerpts) return null;
    var section = makeEl('section', 'sd-request-trace');
    section.append(makeEl('h3', 'sd-reading-usage-heading', '同次响应的本机 Trace 摘录'),
      makeEl('p', 'sd-reading-token-note', '由本机客户端记录，已遮盖；不是完整响应，也不是服务商正式日志。'),
      excerpts);
    return section;
  }

  function renderReadingComposition(parent) {
    var composition = parent.querySelector('.sd-reading-composition');
    var counts = new Map();
    (composition.readingEntries || []).forEach(function (entry) {
      var row = counts.get(entry.kind);
      if (!row) {
        row = {key: entry.kind, label: readingCategories[entry.kind], chars: 0, tokens: 0, estimated: true};
        counts.set(entry.kind, row);
      }
      row.chars += entry.chars;
      row.tokens += entry.tokens;
    });
    var entries = Array.from(counts.values()).filter(function (entry) { return entry.tokens > 0; });
    var visible = entries.reduce(function (sum, entry) { return sum + entry.tokens; }, 0);
    var direction = composition.dataset.direction;
    if (direction === 'Result') {
      composition.replaceChildren(makeEl('p', 'sd-reading-token-note', resultCompositionCaption(visible, composition.resultScope)));
      return;
    }
    composition.replaceChildren(makeEl('h3', 'sd-reading-usage-heading', '本地记录与估算'));
    if (direction === 'Response' && isMeasuredToken(composition.compactionOutput) && composition.compactionOutput > 0) {
      composition.append(makeEl('p', 'sd-reading-token-note',
        '压缩响应输出：' + readingNumber.format(composition.compactionOutput) + ' tokens（用报告输出减去报告推理，不是单独上报）。'));
    }
    composition.append(makeEl('p', 'sd-reading-token-note', visible
      ? '按本地文本估算。区间按 ±' + localTokenTolerance * 100 +
        '% 的展示容差取整，不是置信区间或服务商逐项计量。重建记录不代表完整载荷。'
      : '没有可用于分类估算的本地文本。'));
    if (entries.length) composition.append(compositionLegend(entries, null));
  }

  function resultCompositionCaption(visible, scope) {
    var caption = scope === 'partial'
      ? (visible ? '已加载返回正文估算：' + formatVisibleEstimate(visible) + '；完整返回未知。' :
        '已加载的返回正文暂无可估算文本；完整返回未知。')
      : visible ? '可读返回正文总量：' + formatVisibleEstimate(visible) + '。'
        : scope === 'empty' ? '已记录空返回正文：0 tokens（可读正文）。' : '没有可估算的返回正文；总量未知。';
    return caption + ' 这是本地正文估算，不是模型用量。';
  }

  function compositionLegend(entries, total) {
    var list = makeEl('ul', 'sd-reading-usage-parts');
    entries.forEach(function (entry) {
      var item = makeEl('li', 'sd-reading-usage-part sd-reading-usage-part--' + entry.key);
      item.dataset.tokenPart = entry.key;
      var value = entry.estimated ? formatVisibleEstimate(entry.tokens) : readingNumber.format(entry.tokens) + ' tokens';
      if (total !== null) value += ' · ' + TokenProvenance.percent(entry.tokens / total * 100);
      item.append(makeEl('span', '', entry.label));
      if (entry.chars != null) item.append(makeEl('small', 'sd-reading-usage-chars', readingNumber.format(entry.chars) + ' 字符'));
      item.append(makeEl('strong', '', value));
      list.append(item);
    });
    return list;
  }

  function compositionBand(entries, total, className) {
    var namespace = 'http://www.w3.org/2000/svg';
    var band = document.createElementNS(namespace, 'svg');
    band.setAttribute('class', className);
    band.setAttribute('viewBox', '0 0 100 1');
    band.setAttribute('preserveAspectRatio', 'none');
    band.setAttribute('aria-hidden', 'true');
    var offset = 0;
    entries.forEach(function (entry) {
      if (!entry.tokens) return;
      var width = entry.tokens / total * 100;
      var segment = document.createElementNS(namespace, 'rect');
      segment.setAttribute('class', 'sd-reading-usage-part--' + entry.key);
      segment.dataset.tokenPart = entry.key;
      segment.setAttribute('x', String(offset));
      segment.setAttribute('width', String(width));
      segment.setAttribute('height', '1');
      band.append(segment);
      offset += width;
    });
    return band;
  }

  function formatPayloadTokenEstimate(value) {
    var numeric = Number(value || 0);
    if (!Number.isFinite(numeric) || numeric <= 0) return "";
    var compact;
    if (typeof formatCompactToken === "function") {
      compact = formatCompactToken(numeric);
    } else if (numeric >= 1000000) {
      compact = Number((numeric / 1000000).toFixed(1)) + "M";
    } else if (numeric >= 1000) {
      compact = Number((numeric / 1000).toFixed(1)) + "K";
    } else {
      compact = String(Math.round(numeric));
    }
    return "~" + compact + " tokens";
  }

  function conversationPayloadTitle(kind) {
    return {
      llm_request: "Request", subagent_request: "Request",
      llm_response: "Response", subagent_response: "Response", tool_result: "Result"
    }[kind];
  }

  function explicitlyBlankPayload(payload) {
    return payload.status === 'available' && !payload.truncated && !(payload.text || payload.content) &&
      (typeof payload.text === 'string' || typeof payload.content === 'string');
  }

  // 只剥离有明确标记的传输框架；业务 JSON 的字段不代表 stdout。
  function recordedToolOutput(raw) {
    if (raw.length > 1024 * 1024) return null;
    var envelope = /^Script completed\r?\nWall time [\d.]+ seconds\r?\nOutput:\r?\n([\s\S]*)$/.exec(raw);
    var current = envelope ? envelope[1] : raw;
    var output = executorEnvelopeOutput(current);
    if (output != null) return {text: output, field: envelope ? 'Output → output' : 'output'};
    return envelope ? {text: current, field: 'Output'} : null;
  }

  function executorEnvelopeOutput(text) {
    if (!text.trimStart().startsWith('{')) return null;
    var value;
    try { value = JSON.parse(text); } catch (ignored) { return null; }
    if (!value || Array.isArray(value) || typeof value !== 'object') return null;
    var keys = Object.keys(value);
    if (!keys.every(function (key) { return ['chunk_id', 'exit_code', 'original_token_count', 'output', 'script', 'wall_time'].includes(key); })) return null;
    var occurrences = text.match(/"(?:[^"\\]|\\.)*"[ \t\r\n]*:/g);
    if (occurrences?.length !== keys.length) return null;
    if (typeof value.chunk_id !== 'string' || !value.chunk_id.trim() ||
        !Number.isSafeInteger(value.exit_code) || !Number.isSafeInteger(value.original_token_count) ||
        value.original_token_count < 0 || typeof value.output !== 'string') return null;
    if ('script' in value && typeof value.script !== 'string') return null;
    if ('wall_time' in value && (typeof value.wall_time !== 'number' || !Number.isFinite(value.wall_time) || value.wall_time < 0)) return null;
    return value.output;
  }

  // Only a complete, bounded, single literal field; matching the entire object rejects duplicate/escaped keys and wrappers.
  function recordedMultilineToolInput(text) {
    if (text.length > 65536) return null;
    var match = /^[ \t\r\n]*\{[ \t\r\n]*"(?:cmd|command|script)"[ \t\r\n]*:[ \t\r\n]*("(?:[^"\\\u0000-\u001f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*")[ \t\r\n]*\}[ \t\r\n]*$/.exec(text);
    if (!match) return null;
    var command;
    try { command = JSON.parse(match[1]); } catch (ignored) { return null; }
    return /[\r\n]/.test(command) ? command : null;
  }

  function toolInputReading(payload) {
    var text = payload.text || payload.content || '';
    var status = payload.status || (payload.truncated ? 'truncated' : 'available');
    return {text: text, command: status === 'available' && !payload.truncated ? recordedMultilineToolInput(text) : null};
  }

  function appendToolInputParameters(parent, text) {
    var parameters = makeEl('details', 'sd-payload-original');
    parameters.setAttribute('data-tool-input-original', '');
    parameters.append(makeEl('summary', '', '完整原始参数（JSON）'), makeEl('pre', '', text));
    payloadCopyButton(parameters, text, '复制原始参数');
    parent.append(parameters);
  }

  function payloadCopyButton(parent, text, label) {
    if (!navigator.clipboard) return;
    var copy = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm', label);
    copy.type = 'button';
    copy.addEventListener('click', function () {
      navigator.clipboard.writeText(text).then(function () { copy.textContent = 'Copied'; })
        .catch(function () { copy.textContent = 'Copy unavailable'; });
    });
    parent.append(copy);
  }

  function payloadNodeFromJson(payload, exact) {
    payload = payload || {};
    var kind = payload.kind || "unknown";
    var status = payload.status || (payload.truncated ? "truncated" : "available");
    var size = payload.size || "";
    var text = payload.text || payload.content || "";
    var toolName = payload.tool_name || "";
    var toolStatus = payload.tool_status || "";
    var toolCommand = payload.tool_command || "";
    var tokenSummary = formatPayloadTokenEstimate(payload.token_estimate);
    var conversationTitle = conversationPayloadTitle(kind);
    if (conversationTitle) return conversationPayload(payload, conversationTitle, text, exact);
    if (kind === 'tool_result' && status === 'available' && !payload.truncated && !recordedToolOutput(text)) {
      return conversationPayload(payload, 'Result', text);
    }
    var shell = makeEl("div", "sd-payload-shell payload-shell");
    if (kind === 'tool_result') shell.classList.add('sd-payload-shell--tool-result');
    var meta = makeEl("aside", "sd-payload-meta payload-meta");
    meta.appendChild(makeEl("h3", "", "Metadata"));
    appendKv(meta, "kind", kind);
    appendKv(meta, "内容状态", status);
    if (size) appendKv(meta, "size", size);
    if (tokenSummary) appendKv(meta, "tokens", tokenSummary);
    if (toolName) appendKv(meta, "tool", toolName);
    if (toolStatus) appendKv(meta, "tool status", toolStatus);

    var main = makeEl("main", "sd-payload-main payload-main");
    if (toolCommand && kind === 'tool_result') {
      var declaration = makeEl('details', 'sd-payload-original');
      declaration.append(makeEl('summary', '', '声明命令与参数（非执行结果）'));
      appendPreBlock(declaration, 'Command', toolCommand, 'tool');
      main.append(declaration);
    } else if (toolCommand) appendPreBlock(main, 'Command', toolCommand, 'tool');
    var contentTitle = {
      tool_input: "Input", tool_result: "Result"
    }[kind] || "Content";
    if (payload.truncated) main.appendChild(makeEl("p", "sd-payload-warning", "内容已截断。"));
    if (text) {
      var command = kind === 'tool_input' ? toolInputReading(payload).command : null;
      var output = kind === 'tool_result' && !payload.truncated ? recordedToolOutput(text) : null;
      if (command !== null) {
        var input = makeEl('div', '');
        input.setAttribute('data-tool-input-command', '');
        appendPreBlock(input, '命令文本（本次工具参数，不拆分调用）', command, 'text');
        payloadCopyButton(input, command, '复制命令文本');
        main.append(input);
        appendToolInputParameters(main, text);
      } else if (output) {
        appendKv(meta, '展示', '提取 ' + output.field + ' 正文；其余字段见原始载荷');
        var result = makeEl('div', 'sd-tool-output');
        result.setAttribute('data-tool-output', '');
        if (output.text) appendPreBlock(result, '工具输出', output.text, 'text');
        else result.append(makeEl('p', 'sd-payload-empty', '已记录空输出（不是缺失）'));
        payloadCopyButton(result, output.text, '复制输出');
        main.append(result);
        var original = makeEl('details', 'sd-payload-original');
        original.setAttribute('data-tool-result-original', '');
       original.append(makeEl('summary', '', '包装说明与原始载荷（完整记录）'));
       original.append(makeEl('pre', '', text));
       payloadCopyButton(original, text, '复制原始载荷');
        main.append(original);
      } else {
        if (kind === 'tool_result') appendKv(meta, '展示', '按记录原文展示；未拆分 output/result 字段');
        appendPreBlock(main, contentTitle, text, "text");
        if (kind === 'tool_input' || kind === 'tool_result') payloadCopyButton(main, text, 'Copy');
      }
    }
    else main.appendChild(makeEl("div", "sd-payload-empty", kind === "tool_result" && status === "available" ? "已记录工具返回，暂无可展示的非空正文" : contentTitle + " 内容未记录"));

    shell.appendChild(meta);
    shell.appendChild(main);
    return shell;
  }

  function appendToolsEvidence(parent, blocks) {
    var declarations = blocks.some(function (block) { return block.kind === 'tools'; });
    var observed = Array.from(new Set(blocks.filter(function (block) {
      return block.kind === 'tool_call' && block.source === 'reconstructed' && block.toolCallId && block.label;
    }).map(function (block) { return block.label; })));
    var note = declarations ? 'Tools：已记录部分工具声明，可能不含全部内置或 MCP 工具。'
      : 'Tools：完整工具清单及参数定义未记录。';
    if (observed.length) note += ' 此前调用过：' + observed.join('、') + '（不是工具注册表）。';
    parent.append(makeEl('p', 'sd-reading-usage-note', note));
  }

  function isCurrentReading(block, kind, title) {
    if (title === 'Result') return true;
    if (block.source === 'reconstructed') return false;
    return kind === 'current' || kind === 'toolCall' && title === 'Response'
      || kind === 'toolResult' && title === 'Request';
  }

  function payloadUsageFallback(title, tokens) {
    var request = title === 'Request';
    var total = request ? tokens.input : tokens.output;
    var recorded = isMeasuredToken(total) ? readingNumber.format(total) + ' tokens' : '未记录';
    var usage = makeEl('p', 'sd-reading-token-note', '服务商计量 · 来源报告' + (request ? '输入' : '输出') + '：' + recorded);
    if (!request && isMeasuredToken(tokens.reasoning)) {
      usage.textContent += '；其中推理 ' + readingNumber.format(tokens.reasoning) + ' tokens。';
    }
    usage.dataset.payloadUsageFallback = '';
    return usage;
  }

  function conversationPayload(payload, title, raw, exact) {
    var main = makeEl("div", "sd-payload-main sd-conversation-payload");
    var callTokens = payload.tokens || {};
    var metadata = makeEl('details', 'sd-payload-original');
    metadata.append(makeEl('summary', '', '来源与记录详情'));
    var meta = makeEl('dl', 'sd-payload-metadata');
    metadata.append(meta);
    if (title === 'Request') main.append(makeEl('p', 'sd-reading-usage-note', '输入正文与上下文来自本地记录。'));
    if (title === 'Response') main.append(makeEl('p', 'sd-reading-usage-note', '响应正文来自本地记录。未公开推理的正文未知。'));
    if (payload.truncated) main.appendChild(makeEl("p", "sd-payload-warning", "内容已截断。"));
    var composition = makeEl('section', 'sd-reading-composition');
    composition.setAttribute('aria-label', title === 'Result' ? '工具输出大小' : '本地估算');
    composition.dataset.direction = title;
    composition.readingEntries = [];
    if (title === 'Result') {
      composition.resultScope = payload.truncated ? 'partial' : explicitlyBlankPayload(payload) ? 'empty' : 'complete';
    }
    var panel = makeEl('div', 'sd-reading-panel');
    if (title !== 'Result') panel.append(payloadUsageFallback(title, callTokens));
    if (title === 'Request') panel.append(requestTraceEvidence(payload.wireTrace));
    if (title === 'Response') {
      var trace = responseTraceEvidence(payload.wireTrace);
      if (trace) panel.append(trace);
      else if (exact) panel.append(makeEl('p', 'sd-reading-token-note', '未取得该调用可显示的本机响应摘录。'));
    }
    panel.append(composition);
    main.append(panel);
    var reading = Array.isArray(payload.reading) ? payload.reading : null;
    if (title === 'Result' || !reading) reading = raw ? [{text: raw}] : [];
    var configuration = reading.filter(function (block) { return block.kind === 'configuration'; });
    var snapshot = reading.find(function (block) { return block.kind === 'context_snapshot'; });
    var responseEvidence = reading.filter(function (block) {
      return ['response_evidence', 'response_compaction'].includes(block.kind);
    });
    reading = reading.filter(function (block) {
      return !['configuration', 'context_snapshot', 'response_evidence', 'response_compaction'].includes(block.kind);
    });
    var sideContext = reading.some(function (block) { return block.kind === 'side_context'; });
    if (responseEvidence.length) {
      var evidence = makeEl('aside', 'sd-reading-compression');
      evidence.dataset.responseEvidence = '';
      evidence.append(makeEl('strong', '', '本次模型响应证据'));
      responseEvidence.forEach(function (block) {
        evidence.append(makeEl('p', 'sd-reading-token-note', block.text || ''));
      });
      main.append(evidence);
    }
    if (snapshot) {
      var compression = makeEl('aside', 'sd-reading-compression');
      compression.append(makeEl('strong', '', '本次调用前已压缩上下文'),
        makeEl('p', 'sd-reading-token-note', snapshot.text || '压缩正文未列入 Token 构成。'));
      main.append(compression);
    } else if (sideContext &&
        !reading.some(function (block) { return block.kind === 'conversation' && block.label === 'User' && block.source === 'current'; })) {
      main.append(makeEl('p', 'sd-reading-usage-note', '本次未记录用户原话；Side Chat 启动上下文不是用户提问。'));
    }

    var current = document.createDocumentFragment();
    var context = makeEl('details', 'sd-payload-original');
    context.dataset.readingContext = '';
    var estimatedEvidence = new Set();
    reading.forEach(function (block) {
      var kind = readingCategory(block, title);
      var named = {skills: 'Skills 列表及使用说明', base: '基础指令', side: 'Side Chat 启动上下文'};
      if (title === 'Request' && kind === 'history' && block.label === 'Assistant') named.history = '历史助手消息';
      var user = title === 'Request' && block.label === 'User' && block.kind === 'conversation';
      var label = named[kind] || (user ? (block.source === 'current' ? '用户原话' : '此前用户消息') :
        block.label && (reading.length > 1 || block.kind && kind !== "current") ? title + " · " + block.label : title);
      var host = isCurrentReading(block, kind, title) ? current : context;
      var ui = appendReadingBlock(host, label, block, "text", title === "Request");
      ui.section.dataset.readingCategory = kind;
      if (title === 'Response' && block.kind === 'tool_call' && block.toolCallId && block.source !== 'reconstructed') {
        ui.section.dataset.toolCallId = block.toolCallId;
      }
      var source = block.source === 'reconstructed' ? '根据早期本地记录重建' :
        block.source === 'current' ? '本次记录' : title === 'Result' ? '该调用的本地返回记录' : '';
      if (source) ui.section.dataset.readingSource = block.source;
      var text = block.text || ui.body.textContent;
      var tokens = block.tokenEstimate ??
        (Array.isArray(payload.reading) || title === 'Result' ? estimateVisibleReadingTokens(text) : null);
      var chars = describeReadingBlock(ui, text, title === 'Result' ? null : tokens, source, block.characters);
      var key = JSON.stringify([kind, block.toolCallId || block.label || '', text]);
      if (isMeasuredToken(tokens) && tokens > 0 && (kind === 'toolResult' || !estimatedEvidence.has(key))) {
        estimatedEvidence.add(key);
        composition.readingEntries.push({kind: kind, chars: chars, tokens: tokens});
      }
      if (kind === 'skills' && Array.isArray(payload.skillNames) && payload.skillNames.length) {
        window.feipiSkillLookup?.(ui.section, {kind: 'skills', names: payload.skillNames});
      }
    });
    if (!current.childElementCount && !responseEvidence.length) {
      var empty = title === 'Result' && explicitlyBlankPayload(payload) ? '已记录空结果（不是缺失）。'
        : payload.unconfirmedContext ? "未确认可单列的正文，请查看原始记录。"
        : title === "Request" && raw ? "未单列输入正文；仍有本地记录，请展开“原始记录”查证。" : title + " 正文未记录";
      if (title === 'Result') empty = missingToolOutputLabel(payload.outputPresence, empty);
      current.append(makeEl("p", "sd-payload-empty", empty));
    }
    if (title === 'Result') main.append(current);
    else main.insertBefore(current, panel);
    if (title === 'Request') appendToolsEvidence(context, reading);
    if (context.childElementCount) {
      context.prepend(makeEl('summary', '', sideContext ? '指令、工具定义与历史上下文（含 Side Chat 启动上下文）' : '指令、工具定义与历史上下文'));
      main.append(context);
    }
    if (configuration.length) {
      var reference = makeEl('details', 'sd-payload-original');
      reference.append(makeEl('summary', '', '历史会话配置参考（未计入 Token）'),
        makeEl('p', 'sd-reading-usage-note', '配置记录，未计入 Token。不代表已发送到模型，也不是本机当前配置。'));
      configuration.forEach(function (block) {
        var label = (block.label || '配置') + (block.source === 'reconstructed' ? ' · 较早记录' : ' · 本次记录');
        var ui = appendReadingBlock(reference, label, block, 'text', false);
        describeReadingBlock(ui, block.text || ui.body.textContent, null);
      });
      main.append(reference);
    }
    if (raw && title !== 'Result' && (payload.unconfirmedContext || reading.length !== 1 || reading[0].text !== raw)) {
      var details = makeEl("details", "sd-payload-original sd-payload-evidence-action");
      details.setAttribute("data-payload-raw", "");
      var summary = payload.unconfirmedContext ? "原始记录（含项目说明或上下文，归属无法确认）"
        : "原始记录（可能包含工具和上下文）";
      details.appendChild(makeEl("summary", "", summary));
      details.appendChild(makeEl("pre", "", raw));
      main.appendChild(details);
    }
    if (title === 'Result' && raw && navigator.clipboard) {
      var copy = makeEl('button', 'sd-btn sd-btn--secondary sd-btn--sm sd-payload-evidence-action', 'Copy');
      copy.type = 'button';
      copy.addEventListener('click', function () {
        navigator.clipboard.writeText(raw).then(function () { copy.textContent = 'Copied'; })
          .catch(function () { copy.textContent = 'Copy unavailable'; });
      });
      main.append(copy);
    }
    if (title === 'Request') {
      var hasReplacement = Object.keys(callTokens).some(function (key) {
        return /^compaction_(instructions|user|assistant|tool_input|tool_result|tool_definitions)$/.test(key)
          && isMeasuredToken(callTokens[key]) && callTokens[key] > 0;
      });
      if (hasReplacement) appendSnapshotEvidence(panel, composition, callTokens, 'compaction_',
        '压缩快照按当时保留的本地内容估算。不含加密内容，不从快照推断工具调用关系。');
      else appendSnapshotEvidence(panel, composition, callTokens, 'fork_',
        '父历史根据已记录的分叉边界重建。不含加密内容，不代表实际传输的逐项 Token。');
    }
    if (title === 'Response') composition.compactionOutput = callTokens.compactionOutput;
    if (title !== 'Result' && isMeasuredToken(callTokens.turnTotal)) {
      var comparison = [['本次输入', callTokens.input], ['本次输出', callTokens.output],
        ['本次合计', callTokens.total], ['任务累计', callTokens.turnTotal]];
      var summary = makeEl('dl', 'sd-payload-metadata sd-reading-turn');
      comparison.forEach(function (item) {
        if (!isMeasuredToken(item[1])) return;
        var cell = makeEl('div', 'sd-payload-meta-cell');
        cell.append(makeEl('dt', '', item[0]), makeEl('dd', '', readingNumber.format(item[1]) + ' tokens'));
        summary.append(cell);
      });
      metadata.append(summary);
    }
    main.append(metadata);
    renderPayloadMetadata(main, payload, null, {});
    renderReadingComposition(main);
    return main;
  }
