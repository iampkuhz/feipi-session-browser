const { test, expect } = require('@playwright/test');

const question = 'Synthetic call request';
const answer = 'Synthetic call response';
const command = 'printf synthetic-tool-input';
const output = 'Synthetic complete result';
const sourceId = '166e25b1-14a9-4db3-a3d7-e3f3c99a163b';
const lastResponse = 'resp_synthetic_29';
const timestamp = '2026-12-01T10:03:00Z';

function fixture() {
  const event = (type, payload) => ({ type, timestamp, payload });
  const message = (role, text) => event('response_item', { type: 'message', role, content: [
    { type: role === 'user' ? 'input_text' : 'output_text', text },
  ] });
  const observe = (response_id, usage) => event('token_usage_record', { response_id, usage });
  const tool = (call_id, name) => event('response_item', { type: 'function_call', call_id, name,
    arguments: JSON.stringify({ cmd: command }) });
  const result = (call_id, output) => event('response_item', { type: 'function_call_output', call_id, output });
  const measured = { input_tokens: 50, cached_input_tokens: 20, output_tokens: 14, total_tokens: 64 };
  return [
    event('session_meta', { id: sourceId, cwd: '/synthetic/evidenced-calls', source: 'cli', model_provider: 'openai' }),
    event('turn_context', { model: 'synthetic-model', turn_id: 'synthetic-turn' }),
    message('user', question),
    message('assistant', answer),
    tool('synthetic-complete', 'synthetic_tool'),
    tool('synthetic-empty', 'synthetic_empty'),
    tool('synthetic-missing', 'synthetic_missing'),
    observe('resp_synthetic_1', measured),
    observe('resp_synthetic_1', measured),
    result('synthetic-complete', output),
    result('synthetic-empty', ''),
    ...Array.from({ length: 28 }, (_, index) => observe('resp_synthetic_' + (index + 2))),
  ].map((record) => JSON.stringify(record)).join('\n') + '\n';
}

async function upload(request, baseURL) {
  const response = await request.post('/api/imports', {
    headers: { Origin: new URL(baseURL).origin },
    multipart: { source: 'codex', file: { name: 'synthetic-evidenced-calls.jsonl',
      mimeType: 'application/x-ndjson', buffer: Buffer.from(fixture()) } },
  });
  expect(response.status()).toBe(201);
  return (await response.json()).detail_url;
}

test('Codex output presence explains missing results without creating a result occurrence', async ({ page, request, baseURL }) => {
  const event = (type, payload) => ({ type, timestamp, payload });
  const declare = (id, type = 'function_call') => event('response_item', {
    type, call_id: id, name: 'synthetic_' + id,
    ...(type === 'function_call' ? { arguments: '{}' } : { input: 'synthetic command' }),
  });
  const result = (id, output, type = 'function_call_output') => event('response_item', { type, call_id: id, output });
  const responseId = 'resp_synthetic_output_presence';
  const records = [
    event('session_meta', { id: sourceId, cwd: '/synthetic/presence', source: 'cli', model_provider: 'openai' }),
    event('turn_context', { model: 'synthetic-model', turn_id: 'synthetic-presence' }),
    event('response_item', { type: 'message', role: 'user', content: [{ type: 'input_text', text: question }] }),
    result('later', null), declare('later'),
    declare('empty'), declare('explicit'), declare('omitted', 'custom_tool_call'),
    declare('ambiguous'), declare('ambiguous'), declare('conflict'), declare('unobserved'),
    event('token_usage_record', { response_id: responseId, turn_id: 'synthetic-presence',
      usage: { input_tokens: 50, output_tokens: 14 } }),
    result('empty', null), result('empty', ''), result('explicit', null), result('omitted', undefined, 'custom_tool_call_output'),
    result('ambiguous', null), result('conflict', null), result('conflict', undefined),
  ];
  const headers = { Origin: new URL(baseURL).origin };
  const uploaded = await request.post('/api/imports', { headers, multipart: {
    source: 'codex', file: { name: 'synthetic-output-presence.jsonl', mimeType: 'application/x-ndjson',
      buffer: Buffer.from(records.map(JSON.stringify).join('\n') + '\n') },
  } });
  expect(uploaded.status(), await uploaded.text()).toBe(201);
  const { detail_url: detail } = await uploaded.json();
  const api = '/api' + detail;
  try {
    for (const [id, expected] of [['empty', undefined], ['explicit', 'explicit_null'], ['omitted', 'omitted'],
      ['conflict', undefined], ['later', undefined], ['unobserved', undefined]]) {
      const result = await request.get(`${api}/payload/tool:result:${id}?view=local_results`);
      expect(result.status()).toBe(200);
      const { payload, localResults } = await result.json();
      expect(payload.outputPresence, id).toBe(expected);
      expect(payload.status).toBe(id === 'empty' ? 'available' : 'missing');
      expect(payload.content).toBe('');
      expect(localResults.items).toHaveLength(id === 'empty' ? 1 : 0);
    }
    await page.goto(detail);
    const row = page.getByRole('table', { name: '模型调用清单' }).getByRole('row').filter({ hasText: responseId });
    await row.getByRole('button', { name: 'Response', exact: true }).click();
    const modal = page.getByRole('dialog');
    const explicit = modal.getByText('源记录的 output 为 null', { exact: true });
    const omitted = modal.getByText('源记录未提供 output 字段', { exact: true });
    await expect(explicit).toHaveCount(1);
    await expect(omitted).toHaveCount(1);
    await expect(modal.locator('[data-payload-id^="tool:result:"]')).toHaveCount(1);
    await expect(modal.locator('[data-payload-id="tool:result:empty"]')).toBeVisible();
  } finally {
    expect((await request.delete(api, { headers })).status()).toBe(204);
  }
});

test('observed responses drive the detail list and open directional evidence and local tool results', async ({ page, request, baseURL }) => {
  const detail = await upload(request, baseURL);
  expect(detail).toMatch(/^\/imports\//);
  const api = '/api' + detail;
  try {
    await page.goto(detail);
    const table = page.getByRole('table', { name: '模型调用清单' });
    await expect(table).toBeVisible();
    await expect(page.getByRole('heading', { name: '模型调用（已确认）：29' })).toBeVisible();
    await expect(page.getByText('仅列可确认身份；请求尝试次数未知')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Expand all' })).toHaveCount(0);
    const first = table.getByRole('row').filter({ hasText: 'resp_synthetic_1' }).first();
    await expect(first).toContainText('64 · 实报');
    await first.getByText('resp_synthetic_1', { exact: true }).click();
    await expect(table.locator('tbody tr')).toHaveCount(25);

    const modal = page.getByRole('dialog');
    const requestPath = await first.getByRole('button', { name: 'Request', exact: true }).getAttribute('data-payload-url');
    const responsePath = await first.getByRole('button', { name: 'Response', exact: true }).getAttribute('data-payload-url');
    expect(new URL(requestPath, baseURL).searchParams.get('call_identity')).toBeTruthy();
    const open = (button, path) => Promise.all([
      page.waitForResponse((response) => new URL(response.url()).pathname + new URL(response.url()).search === path),
      button.click(),
    ]);
    await open(first.getByRole('button', { name: 'Request', exact: true }), requestPath);
    await expect(modal).toContainText(question);
    await expect(modal).toContainText('本地重建，不等同实际发送内容');
    await expect(modal.getByRole('heading', { name: /输入用量明细 · 来源报告 50 tokens/ })).toBeVisible();
    await expect(modal.getByText('缓存读取', { exact: true }).locator('..')).toContainText('20');
    await expect(modal.getByRole('heading', { name: /输出用量明细/ })).toHaveCount(0);
    await modal.getByRole('button', { name: 'Close' }).click();

    const attributionPath = await first.getByRole('button', { name: 'Response', exact: true }).getAttribute('data-attribution-path');
    expect(new URL(attributionPath, baseURL).searchParams.get('call_identity'))
      .toBe(new URL(responsePath, baseURL).searchParams.get('call_identity'));
    const replaceAttribution = (url) => url.pathname === new URL(attributionPath, baseURL).pathname;
    await page.route(replaceAttribution, async (route) => {
      const response = await route.fetch();
      const attribution = await response.json();
      // 模拟回包串到另一调用：正文仍属原行，错误归因不能补入正文。
      attribution.data.callId = 'other-call-alias';
      await route.fulfill({ response, json: attribution });
    }, { times: 1 });
    await open(first.getByRole('button', { name: 'Response', exact: true }), responsePath);
    await expect(modal).toContainText(answer);
    await expect(modal).toContainText('不等同服务商实际返回的正文');
    await expect(modal).toContainText('输出用量明细暂不可用');
    await expect(modal.getByRole('heading', { name: /来源报告 14 tokens/ })).toHaveCount(0);
    await modal.getByRole('button', { name: 'Retry' }).click();
    await expect(modal.getByRole('heading', { name: /输出用量明细 · 来源报告 14 tokens/ })).toBeVisible();
    await expect(modal.getByRole('heading', { name: /输入用量明细/ })).toHaveCount(0);
    await modal.getByRole('button', { name: '查看对应 Request' }).click();
    await expect(modal.getByRole('heading', { name: /输入用量明细 · 来源报告 50 tokens/ })).toBeVisible();
    await modal.getByRole('button', { name: 'Close' }).click();

    const tool = first.getByRole('button', { name: 'Tool Result · synthetic_tool', exact: true });
    await open(tool, await tool.getAttribute('data-payload-url'));
    await expect(modal).toContainText(output);
    await expect(modal).toContainText('不证明实际引入了哪次请求');
    await modal.getByRole('button', { name: '读取完整参数' }).click();
    await expect(modal).toContainText(command);
    await modal.getByRole('button', { name: 'Close' }).click();
    await expect(first.getByText('synthetic_missing · 结果未记录')).toBeVisible();
    await first.getByRole('button', { name: 'Tool Result · synthetic_empty' }).click();
    await expect(modal).toContainText('已记录空结果（不是缺失）');
    await modal.getByRole('button', { name: 'Close' }).click();

    const nextPage = (url) => url.pathname === api + '/calls' && url.searchParams.has('cursor');
    await page.route(nextPage, (route) => route.fulfill({ status: 409, json: {} }), { times: 1 });
    await page.getByRole('button', { name: 'Load more' }).click();
    await expect(page.getByRole('button', { name: 'Refresh page' })).toBeVisible();
    await expect(table.locator('tbody tr')).toHaveCount(25);
    await page.getByRole('button', { name: 'Refresh page' }).click();
    await expect(table).toBeVisible();

    const stamp = await page.locator('body').getAttribute('data-index-generation');
    const continuation = page.waitForRequest((req) => req.url().startsWith(baseURL + api + '/calls')
      && new URL(req.url()).searchParams.has('cursor'));
    await page.getByRole('button', { name: 'Load more' }).click();
    const next = await continuation;
    if (stamp !== 'legacy') expect((await next.allHeaders())['x-session-index-generation']).toBe(stamp);
    await expect(table.locator('tbody tr')).toHaveCount(29);

    const tail = table.getByRole('row').filter({ hasText: lastResponse });
    const alias = (await tail.getByRole('button', { name: 'Response' }).getAttribute('data-payload-id')).split(':').slice(2).join(':');
    const exactRequest = page.waitForRequest((req) => new URL(req.url()).searchParams.get('target') === alias);
    await page.goto(detail + '?call=' + encodeURIComponent(alias));
    expect(new URL((await exactRequest).url()).pathname).toBe(api + '/calls');
    await expect(tail).toBeFocused();
    await expect(table.locator('tbody tr')).toHaveCount(1);
    await tail.getByRole('button', { name: 'Response' }).click();
    await expect(modal).toContainText('来源报告总量未知');
    await expect(modal).toContainText('未取得该调用可显示的本机响应摘录');
    await expect(modal.locator('[data-trace-excerpts]')).toHaveCount(0);
    await expect(modal).not.toContainText('来源报告 0 tokens');
    await modal.getByRole('button', { name: 'Close' }).click();

    await page.getByRole('link', { name: '查看旧来源记录' }).click();
    await expect(page.getByRole('button', { name: 'Expand all' })).toBeVisible();
    await expect(table).toBeHidden();
    await page.getByRole('link', { name: '返回模型调用' }).click();
    await expect(table).toBeVisible();
  } finally {
    const deleted = await request.delete(api, { headers: { Origin: new URL(baseURL).origin } });
    expect(deleted.status()).toBe(204);
  }
});

test('matched client trace excerpts stay in their direction and do not turn local text into usage', async ({ page, request, baseURL }) => {
  const detail = await upload(request, baseURL);
  const api = '/api' + detail;
  try {
    await page.goto(detail);
    const row = page.getByRole('row').filter({ has: page.getByText('resp_synthetic_1', { exact: true }) });
    const requestButton = row.getByRole('button', { name: 'Request', exact: true });
    const responseButton = row.getByRole('button', { name: 'Response', exact: true });
    const sent = 'Synthetic sent [REDACTED] <img src=x onerror="window.syntheticExcerptExecuted=true">';
    const prepared = 'Synthetic prepared only';
    const returned = 'Synthetic response excerpt';
    const invalid = 'Synthetic wrong-direction locator';
    const parts = {
      wire: [{ kind: 'user', count: 1, characters: sent.length, estimatedTokens: 20 }],
      prepared: [{ kind: 'user', count: 1, characters: prepared.length, estimatedTokens: 5 }],
      continuation: false,
      requestExcerpts: [{ kind: 'user', locator: 'input[0].content[0].text', text: sent },
        { kind: 'assistant', locator: 'output_items[1].content', text: invalid }],
      preparedExcerpts: [{ kind: 'user', locator: 'input[1].content[0].text', text: prepared }],
      responseExcerpts: [{ kind: 'assistant', locator: 'output_items[0].content[0].text', text: returned },
        { kind: 'assistant', locator: 'input[0].content', text: invalid }],
    };
    let reasoning = 6;
    for (const button of [requestButton, responseButton]) {
      const exactUrl = new URL(await button.getAttribute('data-payload-url'), baseURL);
      // 仅替换同源精确载荷回包中的合成 Trace；服务端证据资格不是这个用例的证明对象。
      await page.route((url) => url.href === exactUrl.href, async (route) => {
        const response = await route.fetch();
        const payload = await response.json();
        payload.wireTrace = parts;
        payload.tokens = { ...payload.tokens, reasoning };
        await route.fulfill({ response, json: payload });
      });
    }
    const modal = page.getByRole('dialog');
    await requestButton.click();
    await expect(modal.locator('[data-trace-excerpts="wire"] pre')).toHaveText(sent);
    await expect(modal.locator('[data-trace-excerpts="prepared"] pre')).toHaveText(prepared);
    await expect(modal).not.toContainText(returned);
    await expect(modal).not.toContainText(invalid);
    await expect(modal.locator('[data-trace-excerpts] img')).toHaveCount(0);
    expect(await page.evaluate(() => window.syntheticExcerptExecuted)).toBeUndefined();
    await expect(modal.getByRole('heading', { name: /输入用量明细 · 来源报告 50 tokens/ })).toBeVisible();
    await expect(modal.getByText('其中推理', { exact: true })).toHaveCount(0);
    await modal.getByRole('button', { name: 'Close' }).click();

    await responseButton.click();
    await expect(modal.locator('[data-trace-excerpts="response"] pre')).toHaveText(returned);
    await expect(modal).toContainText('不是服务商正式日志');
    await expect(modal).not.toContainText(sent);
    await expect(modal).not.toContainText(prepared);
    await expect(modal).not.toContainText(invalid);
    await expect(modal.getByText('其中推理', { exact: true }).locator('..')).toContainText('6');
    await expect(modal.getByRole('heading', { name: /输出用量明细 · 来源报告 14 tokens/ })).toBeVisible();
    await modal.getByRole('button', { name: 'Close' }).click();

    reasoning = 15;
    await responseButton.click();
    await expect(modal.getByRole('heading', { name: /输出用量明细 · 来源报告 14 tokens/ })).toBeVisible();
    await expect(modal.getByText('其中推理', { exact: true })).toHaveCount(0);
  } finally {
    expect((await request.delete(api, { headers: { Origin: new URL(baseURL).origin } })).status()).toBe(204);
  }
});
