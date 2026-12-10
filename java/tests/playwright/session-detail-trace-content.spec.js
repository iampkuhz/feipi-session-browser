const { test, expect } = require('@playwright/test');
const { captureDiagnosticScreenshot } = require('./start-java-fixture-server');
const path = require('path');
const { runPlaywrightRoot } = require('./runtime-paths');

const SESSION = '/sessions/claude_code/hifi-viz-session-001';
const API = '/api/sessions/claude_code/hifi-viz-session-001';
const COMMAND = 'printf "<script>window.traceInjected = true</script> & synthetic"; ' + 'echo fixture-only; '.repeat(100) + 'echo COMMAND_END';
const INPUTS = {
  'tool-a': JSON.stringify({ file_path: '/synthetic/alpha.txt' }),
  'tool-b': JSON.stringify({ command: COMMAND }),
};
const RESPONSE = '可见 assistant 文本\nRead tool-a\n' + INPUTS['tool-a'] + '\nBash tool-b\n' + INPUTS['tool-b'];
const REQUEST = '合成 user 输入\ntool_result previous-tool: synthetic previous result';

test('real Claude import opens a response for reported output even when its body was not recorded', async ({ page, request, baseURL }) => {
  const headers = { Origin: new URL(baseURL).origin };
  for (const output of [100, 0, undefined]) {
    const records = [
      { type: 'user', message: { role: 'user', content: '合成提问' } },
      { type: 'assistant', message: { role: 'assistant', model: 'synthetic-claude', content: [],
        usage: { input_tokens: 900, output_tokens: output } } },
    ];
    const upload = await request.post('/api/imports', { headers, multipart: {
      source: 'claude_code', file: { name: 'synthetic-claude-usage.jsonl', mimeType: 'application/x-ndjson',
        buffer: Buffer.from(records.map(JSON.stringify).join('\n') + '\n') },
    } });
    expect(upload.status()).toBe(201);
    const { import_id: importId, detail_url: detail } = await upload.json();
    try {
      await page.goto(detail);
      const row = page.locator('[data-trace-round-row]').first();
      await expect(row).toBeVisible();
      const response = row.getByRole('button', { name: 'Response', exact: true });
      if (output === undefined) {
        await expect(row).toContainText('输出未记录');
        await expect(response).toHaveCount(0);
      } else {
        await expect(response).toBeVisible();
        await response.press('Enter');
        const modal = page.getByRole('dialog');
        await expect(modal).toContainText(`来源报告 ${output} tokens`);
        await expect(modal).toContainText('Response 正文未记录');
        await page.keyboard.press('Escape');
        await expect(response).toBeFocused();
      }
    } finally {
      expect((await request.delete(`/api/imports/${importId}`, { headers })).status()).toBe(204);
    }
  }
});

test('first question and identity-bound originals are lazy in the sole execution view', async ({ page }) => {
  const bodyRequests = [];
  const indexRequests = [];
  page.on('request', req => {
    if (req.url().includes(API + '/payload/')) bodyRequests.push(req.url());
    if (req.url().startsWith(new URL(API + '/payloads', req.url()).href)) indexRequests.push(req.url());
  });
  await page.goto(SESSION);
  await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
  const trace = page.locator('section[data-trace-panel]');
  await expect(trace.getByRole('heading', { name: '执行过程', exact: true })).toBeVisible();
  await expect(page.getByRole('tab')).toHaveCount(0);
  expect(bodyRequests).toHaveLength(0);
  expect(indexRequests).toHaveLength(0);

  await page.getByRole('button', { name: '查看首问', exact: true }).click();
  const modal = page.locator('dialog[open]');
  await expect(modal).toContainText('create the implementation plan.');
  await closeContent(modal);

  await expect(trace.locator('[data-round-sources], [data-payload-index]')).toHaveCount(0);
  const round = trace.locator('[data-trace-round-row]').first();
  await round.locator('[data-action="toggle-round"]').click();
  await expect(trace.locator('#round-1-detail [data-payload-kind="llm_request"]')).toHaveCount(0);
  const request = round.getByRole('button', { name: 'Request', exact: true });
  await expect(request).toBeVisible();
  expect(indexRequests).toHaveLength(0);
  expect(bodyRequests).toHaveLength(1);
  await request.click();
  await expect(modal).toContainText('create the implementation plan.');
  await expect(modal.locator('[data-payload-attribution="request"]')).toHaveAttribute('data-attribution-call', 'C1');
  expect(indexRequests).toHaveLength(0);
});

test('long trace expands all 100 loaded rows without fetching individual payloads', async ({ page }) => {
  const scope = '/sessions/claude_code/long-session-001';
  const bodyRequests = [];
  page.on('request', req => { if (req.url().includes('/api' + scope + '/payload/')) bodyRequests.push(req.url()); });
  await page.goto(scope);
  await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
  const rounds = page.locator('[data-trace-round-row]');
  await expect(rounds).toHaveCount(100);
  const toggle = page.locator('[data-action="toggle-all"]');
  await expect(toggle).toHaveText('Expand all');
  await toggle.click();
  const details = page.locator('[data-trace-detail]:visible');
  await expect(details).toHaveCount(100, { timeout: 20000 });
  const tool = details.locator('[data-timeline-item="tool-call"]').first();
  expect(await tool.evaluate(el => el.getBoundingClientRect().height)).toBeLessThanOrEqual(32);
  expect(bodyRequests).toHaveLength(0);
  await expect(tool.locator('[data-tool-payload-pair] > summary')).toBeVisible();
  await expect(tool.getByRole('button', { name: 'Result', exact: true })).toBeVisible();
  expect(bodyRequests).toHaveLength(0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBe(true);
  await toggle.click();
  await expect(details).toHaveCount(0);
});

// Keep the real fixture snapshot identity when replacing only synthetic content.
async function fulfillIndexedJson(route, json, localResults = { items: [], offset: 0, nextCursor: null, coverage: 'complete', reason: '', targetReferenceId: null }) {
  const response = await route.fetch();
  const requestUrl = new URL(route.request().url());
  const body = requestUrl.pathname.includes('/payload/') && requestUrl.searchParams.get('view') === 'local_results'
    ? { payload: json, localResults, relations: null }
    : json;
  await route.fulfill({ response, status: 200, json: body });
}

async function installTraceFixture(page, roundInfo, toolOverrides = {}, callOverrides = {}) {
  const calls = [
    { callId: 'synthetic-call-7', callKey: 'C7', phaseLabel: '压缩前模型调用', scope: 'main', model: 'fixture-model', usage: { total: 200 }, responseToolCallIds: ['tool-a'] },
    { callId: 'synthetic-call-8', callKey: 'C8', scope: 'main', model: 'fixture-model', usage: {}, requestToolResultIds: ['tool-a'], responseToolCallIds: ['tool-b', 'tool-missing'] },
  ].map(call => ({ ...call, ...callOverrides[call.callId] }));
  const tools = [
    { toolCallId: 'tool-a', name: 'Read', declaredByCallId: calls[0].callId, inputPreview: '/synthetic/alpha.txt', durationMs: 25, observation: { durationNanos: 24123456 }, status: 'success', resultObserved: true, executionKind: 'read' },
    { toolCallId: 'tool-b', name: 'Bash', declaredByCallId: calls[1].callId, inputPreview: COMMAND, timestamp: '2026-01-01T01:02:03Z', durationMs: 0, exitCode: 7, resultObserved: true, executionKind: 'shell' },
    { toolCallId: 'tool-missing', name: 'Read', declaredByCallId: calls[1].callId, status: 'running', resultObserved: false, executionKind: 'read' },
  ].map(tool => ({ ...tool, ...toolOverrides[tool.toolCallId] }));
  await page.route(`**${API}/rounds`, (route) => fulfillIndexedJson(route, { rounds: [{ roundIndex: 1, callCount: 2, toolCallCount: 3, tokens: { total: 200 }, status: 'ok', parity: { summary: '读取 × 2 · Shell', summaryRole: 'tool' }, ...roundInfo }] }));
  await page.route(`**${API}/round/1`, (route) => fulfillIndexedJson(route, { round: { calls, tools, toolCallIds: tools.map((tool) => tool.toolCallId), callAssistantTexts: { 'synthetic-call-7': '可见 assistant 文本' } } }));
  await page.route(`**${API}/attribution/1/1/*`, (route) => {
    const url = new URL(route.request().url());
    const side = url.pathname.split('/').at(-1);
    const callId = url.searchParams.get('call_id');
    return fulfillIndexedJson(route, { kind: 'llm.' + side + '_attribution', source: 'claude_code', data: {
      callId, callKey: 'C8', model: 'fixture-model', scope: 'main', freshInputTokens: 4567, outputTokens: 890,
      cacheReadTokens: 12000, cacheWriteTokens: 0, requestToolResultCount: 1, responseToolCallCount: 1,
      provenance: { freshInput: 'provider_reported', cacheRead: 'provider_reported', cacheWrite: 'unavailable', output: 'provider_reported' },
      responseTools: side === 'response' ? [{ id: 'tool-b', name: 'Bash', preview: 'printf synthetic' }] : [],
    } });
  });
  await page.route(`**${API}/payload/*`, (route) => {
    const id = decodeURIComponent(new URL(route.request().url()).pathname.split('/payload/')[1]);
    let kind;
    let content;
    if (id.startsWith('tool:')) {
      const [, side, toolId] = id.split(':');
      kind = side === 'input' ? 'tool_input' : 'tool_result';
      content = side === 'input' ? INPUTS[toolId] : `synthetic result for ${toolId}`;
    } else {
      const side = id.split(':')[1];
      kind = side === 'req' ? 'llm_request' : 'llm_response';
      content = side === 'req' ? REQUEST : id === 'main:resp:synthetic-call-8' ? '' : RESPONSE;
      if (id === 'main:resp:synthetic-call-8') return fulfillIndexedJson(route, { kind, content, reading: [], status: 'missing' });
    }
    return fulfillIndexedJson(route, { kind, content: content || '', status: content ? 'available' : 'missing',
      truncated: false, ...(kind === 'tool_result' ? { reading: [] } : {}) });
  });
  await page.goto(SESSION);
  await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
  return page.locator('[data-trace-round-row][data-round="1"]');
}

test('a child command anomaly stays distinct from an outer tool failure in Trace and Result', async ({ page }) => {
  const innerCommand = { durationNanos: 7208, exitCode: 1, status: 'failed', source: 'synthetic-source' };
  const tool = { toolCallId: 'tool-b', name: 'Bash', resultObserved: true };
  const round = { roundIndex: 1, callCount: 2, toolCallCount: 3, failedToolCount: 0, tokens: { total: 200 },
    status: 'ok', parity: { summary: 'Shell · 检查合成状态', summaryRole: 'tool', hasIssues: true, innerCommandIssues: 1 } };
  await page.route(`**${API}/metrics`, async route => {
    const response = await route.fetch();
    const json = await response.json();
    await route.fulfill({ response, json: { ...json, failedTools: 0,
      parity: { ...json.parity, failedTools: 0, failedToolsAvailable: true, innerCommandIssues: 1 } } });
  });
  await page.route(`**${API}/execution?summary=1`, route => fulfillIndexedJson(route, {
    diagnostics: { failures: 0, innerCommandIssues: 1, firstFailure: tool.toolCallId, firstFailureTool: tool,
      firstFailureEvidence: { kind: 'inner_command_exit', exitCode: 1 } },
  }));
  const row = await installTraceFixture(page, round, {
    'tool-b': { durationMs: null, exitCode: null, observation: { ...innerCommand, kind: 'inner_command' } },
  });
  await page.route(url => url.pathname === API + '/rounds' && url.searchParams.get('trace_status') === 'failed',
    route => fulfillIndexedJson(route, { rounds: [round], roundCount: 1 }));
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/tool:result:tool-b',
    route => fulfillIndexedJson(route, { kind: 'tool_result', status: 'available', content: '合成输出',
      toolResult: { name: tool.name, innerCommand } }));

  const workload = page.locator('.sd-kpi[aria-label="Workload"]');
  await expect(workload).toContainText('外层失败 / 子命令异常 0 / 1');
  await expect(page.getByRole('button', { name: '定位首个子命令异常' })).toBeVisible();
  await expect(page.locator('[data-execution-failure-evidence]')).toContainText('不等同外层工具或整个任务失败');
  await page.getByRole('button', { name: 'Failed', exact: true }).click();
  await expect(page).toHaveURL(/trace_status=failed/);
  await expect(row.locator('.sd-round-signals')).toContainText('1 次子命令异常');
  await row.locator('[data-action="toggle-round"]').click();
  const observation = page.locator('[data-tool-call-id="tool-b"]');
  await expect(observation).toHaveAttribute('data-status', 'inner_issue');
  await expect(observation.locator('.sd-tool-result')).toHaveText('子命令退出码 1');
  await expect(observation.locator('.sd-time-duration')).toHaveAttribute('data-clock-label', '子命令耗时');
  await observation.getByRole('button', { name: 'Result', exact: true }).click();
  const modal = page.locator('dialog.payload-modal');
  await expect(modal.locator('[data-payload-subtitle]')).toContainText('工具执行耗时 未记录');
  await expect(modal.locator('[data-tool-inner-evidence]')).toContainText('子命令退出码 1 · 子命令耗时 7208 ns');
  await expect(modal.locator('[data-reading-category="result"]')).toContainText('合成输出');
  await closeContent(modal);
});

test('payload opens the current result reference and reply before usage, with context folded', async ({ page }) => {
  const row = await installTraceFixture(page);
  await page.route(`**${API}/payload/*`, route => {
    const request = decodeURIComponent(new URL(route.request().url()).pathname).includes(':req:');
    const historical = { kind: 'base_instructions', label: 'synthetic historical rules', source: 'current',
      text: '合成长规则 '.repeat(1000) };
    if (request) return fulfillIndexedJson(route, {
      kind: 'llm_request', tokens: {input: 20000}, unconfirmedContext: true, reading: [historical], content: '合成原始请求',
    }, { items: [{ referenceId: 'synthetic-ref', toolId: 'tool-a', toolName: 'Read', identity: 'confirmed',
      content: { state: 'available', text: '本条已确认的合成工具结果' } }], coverage: 'complete' });
    return fulfillIndexedJson(route, {
      kind: 'llm_response', tokens: {output: 100, reasoning: 7}, content: '**合成最终回复**',
      reading: [{ kind: 'conversation', label: 'Assistant', source: 'current', text: '', html: '<p><strong>合成最终回复</strong></p>' }],
    });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const member = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]');
  await member.getByRole('button', { name: 'Request', exact: true }).click();
  const modal = page.locator('dialog.payload-modal');
  await expect(modal.locator('[data-local-reference="synthetic-ref"]')).toBeInViewport();
  await expect(modal.locator('[data-payload-attribution="request"]')).toContainText('输入用量明细');
  const context = modal.locator('[data-reading-context]');
  await expect(context).not.toHaveAttribute('open');
  await expect(context.locator('[data-reading-category="base"]')).toBeHidden();
  await context.locator(':scope > summary').click();
  await expect(context.locator('[data-reading-category="base"]')).toBeVisible();
  await closeContent(modal);

  await member.getByRole('button', { name: 'Response', exact: true }).click();
  await expect(modal.locator('[data-reading-category="current"] strong')).toHaveText('合成最终回复');
  await expect(modal.locator('[data-reading-category="current"] strong')).toBeInViewport();
  await expect(modal.locator('[data-payload-raw]')).not.toHaveAttribute('open');
  await expect(modal.locator('[data-payload-attribution="response"]')).toContainText('其中推理7');
});

async function openToolPair(tool) {
  const pair = tool.locator('..').locator('[data-tool-payload-pair]');
  await pair.locator(':scope > summary').click();
  await expect(pair).toHaveAttribute('open');
  return pair;
}

async function openContent(page, button, label, content) {
  await button.click();
  const modal = page.locator('dialog.payload-modal');
  await expect(modal).toBeVisible();
  const body = label === 'Result' ? modal.locator('[data-reading-category="result"]') : modal;
  await expect(body.locator('.sd-card-title')).toHaveText(label);
  await expect(body.locator('pre')).toHaveText(content);
  return modal;
}

async function closeContent(modal) {
  await modal.locator('[data-action="close-payload"]').click();
  await expect(modal).toBeHidden();
}

for (const scenario of [
  { name: 'Request raw-only', title: 'Request', raw: true, empty: '未单列输入正文；仍有本地记录，请展开“原始记录”查证。' },
  { name: 'Request no raw', title: 'Request', raw: false, empty: 'Request 正文未记录' },
  { name: 'Request unconfirmed context', title: 'Request', raw: true, unconfirmedContext: true, empty: '未确认可单列的正文，请查看原始记录。' },
  { name: 'Response raw-only', title: 'Response', raw: true, empty: 'Response 正文未记录' },
  { name: 'Response no raw', title: 'Response', raw: false, empty: 'Response 正文未记录' },
  { name: 'Request reading present', title: 'Request', raw: true, reading: [{ text: 'Synthetic request prose' }] },
]) {
  test(`conversation empty guidance guard: ${scenario.name}`, async ({ page }) => {
    const row = await installTraceFixture(page, { callCount: 1 });
    const raw = scenario.raw ? 'Tool result [synthetic-previous]\nSynthetic stored evidence' : '';
    await page.route(`**${API}/payload/*`, route => fulfillIndexedJson(route, {
      kind: scenario.title === 'Request' ? 'llm_request' : 'llm_response', content: raw,
      reading: scenario.reading || [], unconfirmedContext: !!scenario.unconfirmedContext,
    }));
    await page.route(`**${API}/attribution/1/1/*`, route => {
      const url = new URL(route.request().url());
      return fulfillIndexedJson(route, { kind: 'llm.' + url.pathname.split('/').at(-1) + '_attribution',
        data: { callId: url.searchParams.get('call_id'), scope: 'main', responseTools: [] } });
    });
    await row.getByRole('button', { name: scenario.title, exact: true }).click();
    const modal = page.locator('dialog.payload-modal');
    await expect(modal).toBeVisible();
    await expect(modal).toContainText(scenario.title === 'Request'
      ? '输入正文与上下文来自本地记录'
      : '响应正文来自本地记录。未公开推理的正文未知');
    if (scenario.empty) {
      await expect(modal.locator('.sd-payload-empty')).toHaveText(scenario.empty);
      await expect(modal.locator('.sd-reading-composition')).toContainText('没有可用于分类估算的本地文本');
      await expect(modal.locator('.sd-reading-token-meter')).toHaveCount(0);
    } else {
      await expect(modal.locator('.sd-payload-empty')).toHaveCount(0);
      await expect(modal).toContainText('Synthetic request prose');
      await expect(modal.locator('.sd-reading-composition [data-token-part="current"] strong')).toHaveText('约 5–7 tokens');
    }
    const original = modal.locator('[data-payload-raw]');
    await expect(original).toHaveCount(scenario.raw ? 1 : 0);
    if (scenario.raw) {
      await expect(original).not.toHaveAttribute('open');
      if (scenario.unconfirmedContext) await expect(original.locator('summary')).toHaveText('原始记录（含项目说明或上下文，归属无法确认）');
      await original.locator('summary').click();
      await expect(original.locator('pre')).toHaveText(raw);
    }
  });
}

test('Request and Response visible estimates exclude raw and do not invent shares', async ({ page }) => {
  const row = await installTraceFixture(page, { callCount: 1 });
  await page.route(`**${API}/payload/*`, route => {
    const id = decodeURIComponent(new URL(route.request().url()).pathname.split('/payload/')[1]);
    return fulfillIndexedJson(route, {
      kind: id.includes(':req:') ? 'llm_request' : 'llm_response',
      content: 'Repeated raw body that is not part of the denominator.',
      reading: [
        { label: 'Part A', html: '<p>中英正文</p>', text: '' },
        { label: 'Part B', text: 'abcdefghijklmnop' },
      ],
    });
  });
  for (const title of ['Request', 'Response']) {
    await row.getByRole('button', { name: title, exact: true }).click();
    const modal = page.locator('dialog.payload-modal');
    await expect(modal.locator('.sd-reading-composition')).toContainText('按本地文本估算');
    await expect(modal.locator('.sd-reading-composition')).not.toContainText('Repeated raw body');
    if (title === 'Request') {
      await expect(modal.locator('[data-request-trace="unavailable"]')).toContainText('未取得当次 API 请求证据');
    }
    const legend = modal.locator('.sd-reading-composition li strong');
    await expect(legend).toHaveText(['约 5–7 tokens']);
    await expect(modal.locator('.sd-reading-usage-band')).toHaveCount(0);
    await modal.locator('[data-payload-raw] summary').click();
    await expect(legend).toHaveText(['约 5–7 tokens']);
    await closeContent(modal);
  }
});

test('reading blocks show full character counts and scroll with the keyboard without an expand button', async ({ page }) => {
  const row = await installTraceFixture(page, { callCount: 1 });
  await page.route(`**${API}/payload/*`, route => fulfillIndexedJson(route, {
    kind: 'llm_request',
    reading: [
      { label: 'long', kind: 'instructions', html: '<p>synthetic line</p>'.repeat(25) + '<p>synthetic ending</p>' },
      { label: 'short', kind: 'conversation', text: '测试😀' },
    ],
  }));
  await row.getByRole('button', { name: 'Request', exact: true }).click();
  const modal = page.locator('dialog.payload-modal');
  const blocks = modal.locator('.sd-content-block');
  await expect(blocks).toHaveCount(2);
  const instruction = modal.locator('[data-reading-category="instructions"]');
  const current = modal.locator('[data-reading-category="current"]');
  await expect(current.locator('.sd-reading-block-measure')).toHaveText('3 字符 · 约 1–3 tokens');
  await expect(instruction).toBeHidden();
  await modal.locator('[data-reading-context] > summary').press('Enter');
  await expect(instruction.locator('.sd-reading-block-measure')).toHaveText('366 字符 · 约 80–104 tokens');
  const legend = modal.locator('li[data-token-part="instructions"]');
  await expect(legend.locator('small')).toHaveText('366 字符');
  await expect(legend.locator('strong')).toHaveText('约 80–104 tokens');
  await expect(modal.getByRole('button', { name: /展开全文|收起全文/ })).toHaveCount(0);
  const body = instruction.getByRole('region', { name: 'Request · long' });
  expect(await body.evaluate(el => el.scrollHeight - el.clientHeight)).toBeGreaterThan(100);
  expect(await body.evaluate(el => el.clientWidth - el.firstElementChild.clientWidth)).toBeLessThan(24);
  await body.focus();
  await body.press('End');
  await expect.poll(() => body.evaluate(el => el.scrollHeight - el.clientHeight - el.scrollTop)).toBeLessThanOrEqual(1);
  await expect(body).toBeFocused();
});

test('[UI-SD-043] Payload metadata 键值不重叠，桌面弹框保留完整正文', async ({ page }) => {
  await page.setViewportSize({ width: 1024, height: 900 });
  const row = await installTraceFixture(page, { callCount: 1 });
  const response = await openContent(page, row.getByRole('button', { name: 'Response', exact: true }), 'Response', RESPONSE);
  await expect(response.locator('pre')).toContainText('COMMAND_END');
  expect(await response.locator('[data-payload-body]').evaluate(body => body.scrollWidth - body.clientWidth)).toBeLessThanOrEqual(1);
  await closeContent(response);
  await row.locator('[data-action="toggle-round"]').click();
  const pair = await openToolPair(page.locator('#round-1-detail [data-tool-call-id="tool-b"]'));
  const toolInput = pair.getByRole('button', { name: 'Input', exact: true });
  const modal = await openContent(page, toolInput, 'Input', INPUTS['tool-b']);
  const boxes = await modal.locator('.sd-kv').evaluateAll((rows) => rows.map((row) => {
    const [key, value] = Array.from(row.children).map((child) => child.getBoundingClientRect());
    return { keyRight: key.right, valueLeft: value.left, valueRight: value.right };
  }));
  expect(boxes.length).toBeGreaterThan(0);
  for (const box of boxes) {
    expect(box.keyRight).toBeLessThanOrEqual(box.valueLeft);
    expect(box.valueRight).toBeLessThanOrEqual(1024);
  }
  await expect(modal.locator('pre')).toContainText('COMMAND_END');
  await closeContent(modal);
});

test('[UI-SD-044] side-specific attribution is linked to the expanded record; tool-only response exposes Input', async ({ page }) => {
  const attributionRequests = [];
  page.on('request', (request) => {
    if (request.url().includes('/attribution/')) attributionRequests.push(new URL(request.url()).searchParams.get('call_id'));
  });
  const row = await installTraceFixture(page);
  await expect(row.locator('.attribution-col button')).toHaveCount(0);
  await expect(row.locator('.attribution-col')).toHaveText('见调用明细');
  await row.locator('[data-action="toggle-round"]').click();
  const call = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]');
  const request = await openContent(page, call.getByRole('button', { name: 'Request', exact: true }), 'Request', REQUEST);
  const input = request.locator('[data-payload-attribution="request"]');
  await expect(input).toHaveAttribute('data-attribution-call', 'synthetic-call-8');
  await expect(input.locator(':scope > .sd-reading-usage-heading')).toContainText('已报告 16,567 tokens，另有未知分项');
  await expect(input.locator('.sd-reading-usage-band')).toHaveCount(0);
  await expect(request.locator('.sd-payload-metadata')).toContainText('记录来源claude_code');
  await expect(request.locator('.sd-payload-metadata')).toContainText('模型fixture-model');
  await expect(input).toContainText('4,567');
  await expect(input).toContainText('12,000');
  await expect(input.locator('.sd-attribution-summary-grid .sd-reading-usage-part').filter({ hasText: '缓存写入' })).toContainText('N/A');
  await expect(input).not.toContainText('890');
  await closeContent(request);

  await call.getByRole('button', { name: 'Response', exact: true }).click();
  const response = page.locator('dialog.payload-modal');
  const output = response.locator('[data-payload-attribution="response"]');
  await expect(output).toHaveAttribute('data-attribution-call', 'synthetic-call-8');
  await expect(output.locator(':scope > .sd-reading-usage-heading')).toContainText('来源报告 890 tokens');
  await expect(output.locator(':scope > .sd-reading-usage-heading')).toContainText('推理等非正文用量未单列');
  await expect(response).toContainText('本地记录包含工具调用，未记录可见的助手文字。');
  await expect(output.locator('.sd-reading-usage-band')).toHaveCount(0);
  await expect(response.locator('.sd-reading-usage-band')).toHaveCount(0);
  await expect(output).not.toContainText('4,567');
  await expect(response.locator('.sd-payload-empty')).toHaveCount(0);
  const tool = response.locator('.sd-payload-tool-link');
  await expect(tool.locator('strong')).toHaveText('Bash');
  await expect(tool.locator('code')).toHaveText('printf synthetic');
  await expect(tool.getByRole('button', { name: '查看 Bash 结果', exact: true })).toHaveAttribute('data-payload-id', 'tool:result:tool-b');
  await tool.getByRole('button', { name: '查看 Bash 结果', exact: true }).click();
  const result = response;
  await expect(result.locator('[data-reading-category="result"] pre')).toHaveText('synthetic result for tool-b');
  await result.getByRole('button', { name: '读取完整参数', exact: true }).click();
  await expect(result.locator('[data-result-command] pre')).toHaveText(INPUTS['tool-b']);
  await expect(result.locator('.sd-reading-composition')).toContainText('这是本地正文估算，不是模型用量');
  await expect(result.locator('.sd-reading-usage-band')).toHaveCount(0);
  await expect(result.locator('.sd-reading-composition')).toContainText('可读返回正文总量：约 6–8 tokens');
  await expect(result.locator('.sd-reading-composition')).not.toContainText('100%');
  await expect(result.locator('[data-payload-attribution]')).toHaveCount(0);
  await result.getByRole('button', { name: /^返回 .+ · C8 · Response$/ }).click();
  await expect(output).toHaveAttribute('data-attribution-call', 'synthetic-call-8');
  await openContent(page, response.getByRole('button', { name: '查看 Bash 参数', exact: true }), 'Input', INPUTS['tool-b']);
  expect(attributionRequests).toEqual(['synthetic-call-8', 'synthetic-call-8', 'synthetic-call-8']);
});

for (const scope of ['main', 'subagent']) test(`recorded ${scope} Response tool links do not depend on attribution`, async ({ page }) => {
  const subagent = scope === 'subagent';
  const prefix = subagent ? 'sa' : 'main';
  const row = await installTraceFixture(page, {}, {}, subagent ? {
    'synthetic-call-8': { scope, subagentId: 'synthetic-child' },
  } : {});
  const responseReads = [];
  const responsePath = API + '/payload/' + prefix + ':resp:synthetic-call-8';
  await page.route(url => decodeURIComponent(url.pathname) === responsePath, route => {
    responseReads.push(decodeURIComponent(new URL(route.request().url()).pathname));
    return fulfillIndexedJson(route, {
      kind: subagent ? 'subagent_response' : 'llm_response', callId: 'synthetic-call-8', status: 'available',
      reading: [
        { kind: 'tool_call', label: 'Synthetic shared name', source: 'current', toolCallId: 'tool-b', text: 'synthetic declaration B' },
        { kind: 'tool_call', label: 'Synthetic shared name', source: 'current', toolCallId: 'tool-missing', text: 'synthetic declaration without result' },
      ],
      responseTools: [
        { id: 'tool-b', name: 'Synthetic shared name', preview: 'synthetic B', inputObserved: true, resultObserved: true },
        { id: 'tool-missing', name: 'Synthetic shared name', inputObserved: false, resultObserved: false },
      ],
    });
  });
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/tool:result:tool-b',
    route => fulfillIndexedJson(route, { payloadId: 'tool:result:tool-b', kind: 'tool_result',
      content: 'synthetic result for tool-b', status: 'available', toolResult: { name: 'Synthetic shared name',
        declaringResponse: { payloadId: 'main:resp:synthetic-call-7', callId: 'synthetic-call-7', scope: 'main', roundIndex: 1, callKey: 'C7' },
      },
    }));
  let release, started;
  const blocked = new Promise(resolve => { release = resolve; });
  const waiting = new Promise(resolve => { started = resolve; });
  let usages = 0;
  await page.route(`**${API}/attribution/1/1/response?*`, async route => {
    if (++usages === 1) {
      started();
      await blocked;
      return route.fulfill({ status: 500, json: { message: 'synthetic attribution failure' } });
    }
    return fulfillIndexedJson(route, { kind: 'llm.response_attribution', data: {
      callId: 'synthetic-call-8', callKey: 'C8', scope,
      responseTools: [{ id: 'tool-a', name: 'Stray legacy declaration', inputObserved: true, resultObserved: true }],
    } });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const origin = page.locator(`#round-1-detail [data-payload-id="${prefix}:resp:synthetic-call-8"]`);
  const modal = page.locator('dialog.payload-modal');
  const a = modal.locator('[data-reading-category="toolCall"][data-tool-call-id="tool-b"]');
  const b = modal.locator('[data-reading-category="toolCall"][data-tool-call-id="tool-missing"]');
  const input = a.getByRole('button', { name: /查看 .+ #1 参数/ });
  const result = a.getByRole('button', { name: /查看 .+ #1 结果/ });
  try {
    await origin.click();
    await waiting;
    await expect(a.locator('pre')).toHaveText('synthetic declaration B');
    await expect(input).toHaveAttribute('data-payload-id', 'tool:input:tool-b');
    await expect(result).toHaveAttribute('data-payload-id', 'tool:result:tool-b');
    await expect(b.getByRole('button')).toHaveCount(0);
    await expect(b).toContainText('参数未记录');
    await expect(b).toContainText('结果未记录');
    await expect(a.getByRole('button', { name: /tool-b/ })).toHaveCount(0);
  } finally {
    release();
  }
  const usage = modal.locator('[data-payload-attribution="response"]');
  await expect(usage).toContainText('输出用量明细暂不可用。');
  await expect(input).toBeVisible();
  await expect(result).toBeVisible();
  await usage.getByRole('button', { name: 'Retry', exact: true }).click();
  await expect(usage).toHaveAttribute('data-attribution-scope', scope);
  await expect(modal.locator('[data-payload-id="tool:input:tool-a"]')).toHaveCount(0);
  await expect(a.locator('.sd-payload-tool-actions')).toHaveCount(1);
  await openContent(page, input, 'Input', INPUTS['tool-b']);
  await modal.getByRole('button', { name: /^返回 .+ · Response$/ }).click();
  await expect(a.locator('pre')).toHaveText('synthetic declaration B');
  await openContent(page, result, 'Result', 'synthetic result for tool-b');
  await modal.getByRole('button', { name: /^返回 .+ · Response$/ }).click();
  await expect(a.locator('pre')).toHaveText('synthetic declaration B');
  expect(responseReads).toEqual([responsePath, responsePath, responsePath]);
});

test('an explicitly empty Response tool index is not backfilled by attribution', async ({ page }) => {
  const row = await installTraceFixture(page);
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/main:resp:synthetic-call-8',
    route => fulfillIndexedJson(route, {
      kind: 'llm_response', status: 'available',
      reading: [{ kind: 'tool_call', source: 'current', toolCallId: 'tool-b', text: 'synthetic declaration with no verified link' }],
      responseTools: [],
    }));
  await row.locator('[data-action="toggle-round"]').click();
  await page.locator('#round-1-detail [data-payload-id="main:resp:synthetic-call-8"]').click();
  const modal = page.locator('dialog.payload-modal');
  await expect(modal.locator('[data-payload-attribution="response"]')).toHaveAttribute('data-attribution-call', 'synthetic-call-8');
  await expect(modal.locator('[data-reading-category="toolCall"]')).toContainText('synthetic declaration with no verified link');
  await expect(modal.locator('[data-payload-kind="tool_input"], [data-payload-kind="tool_result"]')).toHaveCount(0);
});

test('a direct execution summary Result opens its recorded Response without expanding rounds', async ({ page }) => {
  const toolId = 'tool-b';
  const resultId = 'tool:result:' + toolId;
  const callId = 'synthetic:off-page:response';
  const responseId = 'sa:resp:' + callId;
  const reads = [];
  await page.route(`**${API}/execution?summary=1`, route => fulfillIndexedJson(route, { diagnostics: {
    failures: 1, firstFailure: toolId,
    firstFailureTool: { toolCallId: toolId, name: 'Synthetic shell', resultObserved: true },
  } }));
  await installTraceFixture(page);
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/' + resultId,
    route => fulfillIndexedJson(route, { payloadId: resultId, kind: 'tool_result', status: 'available', content: 'Synthetic failure output',
      toolResult: { name: 'Synthetic shell', declaringResponse: {
        payloadId: responseId, callId, scope: 'subagent', roundIndex: 7, callKey: 'C23',
      } },
    }));
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/' + responseId, route => {
    reads.push('payload');
    return fulfillIndexedJson(route, { payloadId: responseId, kind: 'subagent_response', status: 'available', content: 'Synthetic exact declaring response',
      reading: [{ kind: 'conversation', label: 'Assistant', source: 'current', text: 'Synthetic exact declaring response' }], responseTools: [],
    });
  });
  await page.route(`**${API}/attribution/7/1/response?*`, route => {
    reads.push(new URL(route.request().url()).searchParams.get('call_id'));
    return fulfillIndexedJson(route, { kind: 'llm.response_attribution', data: { callId, scope: 'subagent', callKey: 'C23' } });
  });
  const expanded = page.locator('[data-trace-detail]:visible');
  await expect(expanded).toHaveCount(0);
  await page.getByRole('button', { name: '查看失败结果', exact: true }).click();
  const modal = page.locator('dialog.payload-modal');
  await expect(modal).toContainText('Synthetic failure output');
  const back = modal.getByRole('button', { name: '返回 记录 7 · C23 · Response', exact: true });
  await expect(back).toBeVisible();
  await expect(back).not.toHaveText(/synthetic:off-page:response/);
  await back.click();
  await expect(modal).toContainText('Synthetic exact declaring response');
  await expect(modal.locator('[data-payload-attribution="response"]')).toHaveAttribute('data-attribution-scope', 'subagent');
  await expect(expanded).toHaveCount(0);
  expect(reads).toEqual(['payload', callId]);
});

test('unconfirmed Result ownership does not guess a Response from an expanded row', async ({ page }) => {
  const row = await installTraceFixture(page);
  const resultId = 'tool:result:tool-b';
  let metadata = { toolResult: { name: 'Synthetic shell' } };
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/' + resultId,
    route => fulfillIndexedJson(route, { payloadId: resultId, kind: 'tool_result', status: 'available', content: 'Synthetic failure output',
      ...metadata,
    }));
  await row.locator('[data-action="toggle-round"]').click();
  const trigger = page.locator('#round-1-detail [data-payload-id="tool:result:tool-b"]').first();
  const modal = page.locator('dialog.payload-modal');
  const back = modal.getByRole('button', { name: /^返回 .+ · Response$/ });
  await trigger.click();
  await expect(back).toBeVisible();
  await closeContent(modal);

  for (const invalid of [
    { toolResult: { name: 'Synthetic shell', declaringResponse: null } },
    { toolResult: { name: 'Synthetic shell', declaringResponse: { payloadId: 'main:resp:synthetic-call-8',
      callId: 'synthetic-call-8', scope: 'subagent', roundIndex: 1, callKey: 'C8' } } },
    { toolResult: null, responseTools: [] },
  ]) {
    metadata = invalid;
    await trigger.click();
    await expect(modal).toContainText('Synthetic failure output');
    await expect(back).toHaveCount(0);
    await closeContent(modal);
  }
});

test('Request keeps provider totals and cache separate from historical local estimates', async ({ page }, testInfo) => {
  const row = await installTraceFixture(page);
  let hasResponseText = true;
  await page.route(`**${API}/payload/*`, route => {
    const request = decodeURIComponent(route.request().url()).includes(':req:');
    return fulfillIndexedJson(route, {
      kind: request ? 'llm_request' : 'llm_response',
      tokens: request ? { input: 900 } : { output: 100, ...(hasResponseText ? { reasoning: 30 } : {}) },
      reading: request ? [
        { kind: 'conversation', label: 'User', source: 'current', text: 'Synthetic user input' },
        { kind: 'conversation', label: 'Assistant', source: 'reconstructed', text: 'x'.repeat(2140) },
        { kind: 'tool_result', label: 'Read', source: 'reconstructed', text: 'x'.repeat(360) },
      ] : hasResponseText ? [{ kind: 'conversation', source: 'current', text: 'x'.repeat(160) }] : [],
    });
  });
  await page.route(`**${API}/attribution/1/1/*`, route => {
    const url = new URL(route.request().url());
    return fulfillIndexedJson(route, {
      kind: 'llm.' + url.pathname.split('/').at(-1) + '_attribution',
      data: { callId: url.searchParams.get('call_id'), callKey: 'C8', scope: 'main',
        freshInputTokens: 700, cacheReadTokens: 200, cacheWriteTokens: 0, outputTokens: 100,
        provenance: { freshInput: 'provider_reported', cacheRead: 'provider_reported',
          cacheWrite: 'provider_reported', output: 'provider_reported' } },
    });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const call = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]');
  const modal = page.locator('dialog.payload-modal');
  const composition = modal.locator('.sd-reading-composition');
  await call.getByRole('button', { name: 'Request', exact: true }).click();
  await expect(modal.locator('[data-payload-attribution="request"]')).toContainText('900 tokens');
  await expect(modal.getByRole('button', { name: /Response$/ })).toHaveCount(0);
  await expect(composition.locator('li strong')).toHaveText(['约 4–6 tokens', '约 460–610 tokens', '约 78–102 tokens']);
  await expect(modal.locator('[data-request-trace="unavailable"]')).toContainText('未取得当次 API 请求证据');
  await expect(composition).not.toContainText(/未识别|核对目标|占已报告输入/);
  const cache = modal.locator('.sd-reading-cache-ratio');
  await expect(cache.locator('li strong')).toHaveText([
    '200 tokens · 22.2%', '700 tokens · 77.8%',
  ]);
  await expect(cache).toContainText('未命中 700 = 新鲜输入 700 + 缓存写入 0 tokens');
  await captureDiagnosticScreenshot(modal.locator('.sd-modal-panel'), { path: testInfo.outputPath('payload-request-default.png') });
  await closeContent(modal);
  await call.getByRole('button', { name: 'Response', exact: true }).click();
  const output = modal.locator('[data-payload-attribution="response"]');
  await expect(output).toContainText('来源报告 100 tokens');
  await expect(output).toContainText('其中推理30');
  await expect(composition.locator('li strong')).toHaveText(['约 35–45 tokens']);
  await expect(modal.locator('.sd-reading-cache-ratio')).toHaveCount(0);
  await captureDiagnosticScreenshot(modal.locator('.sd-modal-panel'), { path: testInfo.outputPath('payload-response-default.png') });
  await closeContent(modal);
  hasResponseText = false;
  await call.getByRole('button', { name: 'Response', exact: true }).click();
  await expect(modal.locator('.sd-payload-empty')).toHaveText('Response 正文未记录');
  await expect(output).toContainText('来源报告 100 tokens');
  await expect(output).toContainText('推理等非正文用量未单列');
  await expect(composition.locator('li')).toHaveCount(0);
  await expect(composition).not.toContainText('100%');
});

test('classified ranges exclude configuration without using the provider input total as a denominator', async ({ page }) => {
  const row = await installTraceFixture(page);
  let input = 320000;
  const kinds = ['skills', 'instructions', 'agents', 'tools', 'conversation', 'conversation'];
  const counts = [100, 200, 300, 400, 800, 4000];
  await page.route(`**${API}/payload/*`, route => {
    const response = decodeURIComponent(route.request().url()).includes(':resp:');
    return fulfillIndexedJson(route, {
      kind: response ? 'llm_response' : 'llm_request',
      content: 'duplicate raw evidence',
      tokens: response ? { output: 8000, total: input + 8000, reasoning: 50 } : { input, total: input + 8000, reasoning: 50 },
      reading: response ? [{ kind: 'conversation', label: 'assistant', text: 'x'.repeat(400) }]
        : [...kinds.map((kind, index) => ({
          kind, label: kind, source: [0, 4].includes(index) ? 'reconstructed' : 'current',
          text: 'x'.repeat(counts[index] * 4),
        })), { kind: 'configuration', label: '协作模式 Instructions（配置）',
          source: 'reconstructed', text: 'synthetic configuration' }],
    });
  });
  await page.route(`**${API}/attribution/1/1/request?*`, route => fulfillIndexedJson(route, {
    kind: 'llm.request_attribution', source: 'claude_code', data: {
      callId: 'synthetic-call-8', callKey: 'C8', source: 'fixture-entry', originator: 'fixture-cli', cliVersion: '1.2.3',
      freshInputTokens: input - 100, cacheReadTokens: 100, cacheWriteTokens: 0,
      outputTokens: 8000, totalTokens: input + 8000,
      provenance: { freshInput: 'provider_reported', cacheRead: 'provider_reported',
        cacheWrite: 'provider_reported', output: 'provider_reported' },
    },
  }));
  await row.locator('[data-action="toggle-round"]').click();
  const action = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]')
    .getByRole('button', { name: 'Request', exact: true });
  await action.click();
  const modal = page.locator('dialog.payload-modal');
  const composition = modal.locator('.sd-reading-composition');
  const legend = composition.locator('li');
  const categoryNames = ['Skills 列表', 'Instructions', 'AGENTS.md', 'Tools', '历史上下文', '本次内容'];
  await expect(legend.locator('span')).toHaveText(categoryNames);
  await expect(modal.locator('[data-reading-category="skills"] .sd-card-title')).toHaveText('Skills 列表及使用说明');
  await expect(modal.locator('[data-reading-category="skills"] .sd-reading-block-measure')).toHaveText('400 字符 · 约 80–120 tokens');
  await expect(legend.locator('small')).toHaveText(['400 字符', '800 字符', '1,200 字符', '1,600 字符', '3,200 字符', '16,000 字符']);
  await expect(legend.last()).toContainText('约 3,500–4,500 tokens');
  await expect(composition).not.toContainText(/核对目标|占已报告输入/);
  const reference = modal.locator('details').filter({ hasText: '历史会话配置参考（未计入 Token）' });
  await expect(reference).not.toHaveAttribute('open');
  await reference.locator('summary').click();
  await expect(reference).toContainText('synthetic configuration');
  await expect(reference.locator('.sd-reading-block-measure')).toHaveText('23 字符');
  await expect(reference).toContainText('不是本机当前配置');
  await expect(legend.last()).toContainText('约 3,500–4,500 tokens');
  const metadata = modal.locator('details').filter({ has: page.getByText('来源与记录详情', {exact: true}) });
  await expect(metadata).not.toHaveAttribute('open');
  await metadata.locator('summary').click();
  await expect(modal.locator('.sd-payload-metadata dt')).toHaveText(['记录来源', '记录入口类型', '客户端标识', 'CLI 版本']);
  await expect(modal.locator('.sd-payload-metadata dd')).toHaveText(['claude_code', 'fixture-entry', 'fixture-cli', '1.2.3']);
  const legendColors = await legend.evaluateAll(nodes => nodes.map(el => getComputedStyle(el).borderInlineStartColor));
  expect(new Set(legendColors).size).toBe(6);
  await expect(modal.locator('meter')).toHaveCount(0);
  const raw = modal.locator('[data-payload-raw]');
  const call = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]');
  await closeContent(modal);
  await call.getByRole('button', { name: 'Response', exact: true }).click();
  const navigation = modal.getByRole('navigation', { name: '载荷导航' })
    .getByRole('button', { name: /查看对应 Request/ });
  await expect(navigation).toBeVisible();
  for (const property of ['backgroundColor', 'borderTopColor']) {
    const style = await navigation.evaluate((el, property) => getComputedStyle(el)[property], property);
    expect(await raw.evaluate((el, property) => getComputedStyle(el)[property], property)).not.toBe(style);
  }
  const measured = modal.locator('[data-payload-attribution="response"]');
  await expect(measured).toContainText('来源报告 8,000 tokens');
  await expect(measured).toContainText('包含已计入的推理，不等于可见正文');
  await expect(measured).toContainText('其中推理50');
  await expect(legend.last()).toContainText('约 80–120 tokens');
  await navigation.click();
  await expect(modal.locator('[data-payload-attribution="request"]')).toBeVisible();
  await closeContent(modal);

  for (const [reported, label] of [[500, '500 tokens'], [7000, '7,000 tokens']]) {
    input = reported;
    await action.click();
    await expect(modal.locator('[data-payload-attribution="request"]')).toContainText(label);
    await expect(legend.locator('span')).toHaveText(categoryNames);
    await expect(legend.last()).toContainText('约 3,500–4,500 tokens');
    await expect(composition).not.toContainText(/覆盖|核对目标|占已报告输入/);
    await closeContent(modal);
  }
});

test('Request distinguishes wire fields from prepared context without showing them in Response', async ({ page }) => {
  const row = await installTraceFixture(page);
  let wireTrace = {
    wire: [{ kind: 'toolResult', count: 1, characters: 22, estimatedTokens: 6 }],
    prepared: [
      { kind: 'instructions', count: 2, characters: 321 },
      { kind: 'attachment', count: 1, characters: 0 },
    ],
    continuation: true,
  };
  await page.route(`**${API}/payload/*`, route => {
    const request = decodeURIComponent(route.request().url()).includes(':req:');
    return fulfillIndexedJson(route, {
      kind: request ? 'llm_request' : 'llm_response',
      tokens: request ? { input: 900 } : { output: 100 },
      reading: [{ kind: 'conversation', source: 'current', text: 'Synthetic local prose' }],
      wireTrace,
    });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const call = page.locator('#round-1-detail [data-call-tools="synthetic-call-8"]');
  const modal = page.locator('dialog.payload-modal');
  const request = call.getByRole('button', { name: 'Request', exact: true });
  await request.click();
  const evidence = modal.locator('[data-request-trace="verified"]');
  const wire = evidence.locator('[data-request-trace-view="wire"]');
  const prepared = evidence.locator('[data-request-trace-view="prepared"]');
  await expect(evidence.getByRole('heading', { name: '当次 API 请求证据' })).toBeVisible();
  await expect(wire.getByRole('heading', { name: '已匹配的实际发送项目' })).toBeVisible();
  await expect(wire).toContainText('续接此前响应；这里仅统计本次请求体包含的项目');
  await expect(wire.locator('[data-request-trace-kind]')).toHaveCount(1);
  await expect(wire.locator('[data-request-trace-kind="toolResult"] dd')).toContainText('1 项 · 22 字符');
  await expect(wire.locator('[data-request-trace-kind="toolResult"] small')).toContainText('本地估算 约 5–7 tokens');
  await expect(prepared.locator('[data-request-trace-kind="instructions"] dd')).toHaveText('2 项 · 321 字符');
  await expect(prepared.locator('[data-request-trace-kind="attachment"] dd')).toHaveText('1 项');
  await expect(prepared).toContainText('不代表服务商最终处理的上下文');
  await expect(evidence).not.toContainText(/900 tokens|%/);
  await expect(modal.locator('[data-payload-attribution="request"]')).toContainText('900 tokens');
  await expect(modal.locator('[data-payload-attribution="request"]')).toContainText('服务商计量');
  await expect(modal.locator('.sd-reading-composition')).toContainText('按本地文本估算');
  await expect(modal.locator('[data-payload-usage-fallback]')).toHaveCount(0);
  await expect(modal.getByRole('button', { name: /Response$/ })).toHaveCount(0);
  await closeContent(modal);

  await call.getByRole('button', { name: 'Response', exact: true }).click();
  await expect(modal.locator('[data-payload-attribution="response"]')).toContainText('100 tokens');
  await expect(modal.locator('[data-request-trace]')).toHaveCount(0);
  await closeContent(modal);

  wireTrace = { wire: [], prepared: [], continuation: false };
  await request.click();
  await expect(wire).toContainText('项目来自本次请求体');
  await expect(prepared).toContainText('未记录可分类的项目');
  await closeContent(modal);

  wireTrace = { ...wireTrace, wire: [{ kind: 'attachment', count: -1, characters: 0 }] };
  await request.click();
  await expect(modal.locator('[data-request-trace="unavailable"]')).toContainText('未取得当次 API 请求证据');
  await expect(modal.locator('[data-request-trace="unavailable"]')).toContainText('实际发送项目未知');
  await expect(evidence).toHaveCount(0);
});

test('a round header uses scoped payload only when its sole member identity and scope are explicit', async ({ page }) => {
  const row = await installTraceFixture(page, { callCount: 1, calls: ['synthetic-call-8'],
    parity: { agentUsage: [{ owner: 'main' }] } });
  const request = row.getByRole('button', { name: 'Request', exact: true });
  await expect(request).toHaveAttribute('data-payload-id', 'main:req:synthetic-call-8');
  await expect(request).toHaveAttribute('data-attribution-path', '/attribution/1/1/request?call_id=synthetic-call-8');
  const modal = await openContent(page, request, 'Request', REQUEST);
  await expect(modal.locator('[data-payload-attribution="request"]')).toHaveAttribute('data-attribution-call', 'synthetic-call-8');
});

test('expanded calls offer only their recorded Request or Response', async ({ page }) => {
  const row = await installTraceFixture(page, {}, {}, {
    'synthetic-call-7': { requestAvailable: false, responseAvailable: true },
    'synthetic-call-8': { requestAvailable: true, responseAvailable: false },
  });
  await row.locator('[data-action="toggle-round"]').click();
  const detail = page.locator('#round-1-detail');
  const first = detail.locator('[data-execution-call="synthetic-call-7"]');
  const second = detail.locator('[data-call-tools="synthetic-call-8"]');
  await expect(first.getByText('输入未记录', { exact: true })).toBeVisible();
  await expect(second.getByText('输出未记录', { exact: true })).toBeVisible();
  await expect(first.getByRole('button', { name: 'Request', exact: true })).toHaveCount(0);
  await expect(second.getByRole('button', { name: 'Response', exact: true })).toHaveCount(0);
  const response = first.getByRole('button', { name: 'Response', exact: true });
  const request = second.getByRole('button', { name: 'Request', exact: true });
  await expect(response).toHaveAttribute('data-payload-id', 'main:resp:synthetic-call-7');
  await expect(request).toHaveAttribute('data-payload-id', 'main:req:synthetic-call-8');
  await closeContent(await openContent(page, response, 'Response', RESPONSE));
  await closeContent(await openContent(page, request, 'Request', REQUEST));
});

test('filtering every tool out of a call keeps its identity and source actions visible', async ({ page }) => {
  const row = await installTraceFixture(page, {}, { 'tool-missing': { executionKind: 'shell' } });
  await row.locator('[data-action="toggle-round"]').click();
  const detail = page.locator('#round-1-detail');
  const group = detail.locator('[data-call-tools="synthetic-call-8"]');
  const identity = group.locator('.sd-call-sources');
  await expect(identity).toContainText('C8');
  const filter = detail.locator('[data-tool-kind-filter]');
  await filter.selectOption('read');
  await expect(group.locator('[data-call-actions]')).toBeHidden();
  await expect(identity).toBeVisible();
  const request = identity.getByRole('button', { name: 'Request', exact: true });
  await expect(request).toHaveAttribute('data-payload-id', 'main:req:synthetic-call-8');
  await expect(identity.getByRole('button', { name: 'Response', exact: true }))
    .toHaveAttribute('data-payload-id', 'main:resp:synthetic-call-8');
  await expect(row.locator('.attribution-col button')).toHaveCount(0);
  await closeContent(await openContent(page, request, 'Request', REQUEST));
});

test('Result and Input display the same command proof and preserve every parameter', async ({ page }) => {
  const row = await installTraceFixture(page);
  let raw;
  await page.route(url => decodeURIComponent(url.pathname) === API + '/payload/tool:input:tool-b',
    route => fulfillIndexedJson(route, { kind: 'tool_input', callId: 'tool-b', status: 'available', text: raw }));
  await row.locator('[data-action="toggle-round"]').click();
  const tool = page.locator('#round-1-detail [data-tool-call-id="tool-b"]');
  const modal = page.locator('dialog.payload-modal');
  const resultAction = tool.getByRole('button', { name: 'Result', exact: true });
  const script = 'printf synthetic-first\nprintf synthetic-last';
  for (const [input, projected] of [
    [JSON.stringify({ command: 'synthetic first candidate', cmd: 'synthetic conflicting candidate', cwd: '/synthetic' })],
    [JSON.stringify({ cmd: script, cwd: '/synthetic', env: { SYNTHETIC: 'on' } })],
    ['{"cmd":' + JSON.stringify(script) + ',"cmd":"synthetic duplicate"}'],
    [JSON.stringify({ script }), script],
  ]) {
    raw = input;
    const pair = tool.locator('..').locator('[data-tool-payload-pair]');
    // The pair's lazy read is independent of the dialog click; refresh when changing synthetic evidence.
    if (await pair.getAttribute('open') !== null) await pair.evaluate(e => { e.open = false; });
    await resultAction.click();
    await modal.getByRole('button', { name: '读取完整参数', exact: true }).click();
    const command = modal.locator('[data-result-command]');
    await expect(command.locator('.sd-response-block-body > pre')).toHaveText(projected ?? input);
    if (projected) {
      await command.getByText('完整原始参数（JSON）', { exact: true }).click();
      expect(await command.locator('[data-tool-input-original] pre').textContent()).toBe(input);
    } else await expect(command.locator('[data-tool-input-original]')).toHaveCount(0);
    await closeContent(modal);

    const openPair = await openToolPair(tool);
    await openPair.getByRole('button', { name: 'Input', exact: true }).click();
    const expected = projected ? '[data-tool-input-command] pre' : '.sd-payload-main pre';
    await expect(modal.locator(expected)).toHaveText(projected ?? input);
    if (projected) {
      await modal.getByText('完整原始参数（JSON）', { exact: true }).click();
      expect(await modal.locator('[data-tool-input-original] pre').textContent()).toBe(input);
    }
    await closeContent(modal);
  }
});

test('[UI-SD-045] Trace 本地记录编号、工具预览与 Input/Result 对应，缺失值明确', async ({ page }) => {
  const row = await installTraceFixture(page, { parity: { time: '12:34:56', taskDurationMs: 0, summary: '读取 × 2 · Shell', summaryRole: 'tool' } });
  await expect(row.locator('.round-id')).toHaveText('›R1');
  await expect(row.locator('.time-col .sd-time-point')).toHaveText('12:34:56');
  await expect(row.locator('.duration-col .sd-time-duration')).toHaveText('0 秒');
  await row.locator('[data-action="toggle-round"]').click();
  const detail = page.locator('#round-1-detail');
  await expect(detail.locator('[data-tool-call-id="tool-a"]')).toHaveCount(1);
  await expect(detail.locator('.sd-exit[title*="记录 C7"]')).toHaveAttribute('title', /callId: synthetic-call-7.*不代表独立 provider 请求/);
  await expect(detail.locator('[data-tool-call-id="tool-b"]')).toHaveAttribute('title', /声明调用: synthetic-call-8/);
  const calls = detail.locator('[data-timeline-item="assistant_text"]');
  await expect(calls.nth(0)).toContainText('压缩前模型调用');
  await expect(calls.nth(0).locator('.sd-tool-kind')).toHaveText('TEXT');
  await expect(calls).toHaveCount(1);
  const multiToolCall = detail.locator('[data-call-tools="synthetic-call-8"]');
  await expect(multiToolCall.locator('.sd-call-tools__label')).toHaveText('同一调用');
  await expect(multiToolCall.locator('[data-timeline-item="tool-call"]')).toHaveCount(2);
  await expect(row.locator('.summary-line')).toHaveText('工具读取 × 2 · Shell');
  const toolOnlyCall = multiToolCall.locator('.sd-call-sources');
  await expect(toolOnlyCall.getByRole('button', { name: 'Request', exact: true })).toHaveAttribute('data-payload-id', 'main:req:synthetic-call-8');
  await expect(toolOnlyCall.getByRole('button', { name: 'Response', exact: true })).toHaveAttribute('data-payload-id', 'main:resp:synthetic-call-8');
  for (const id of ['tool-a', 'tool-b']) {
    const tool = detail.locator(`[data-tool-call-id="${id}"]`);
    await expect(tool.locator('.sd-tool-tokens')).toBeEmpty();
    const result = tool.getByRole('button', { name: 'Result', exact: true });
    await expect(result).toHaveAttribute('data-payload-id', 'tool:result:' + id);
    await expect(tool.locator('..').locator('[data-tool-payload-pair]')).not.toHaveAttribute('open');
    await closeContent(await openContent(page, result, 'Result', `synthetic result for ${id}`));
    const pair = await openToolPair(tool);
    await closeContent(await openContent(page, pair.getByRole('button', { name: 'Input', exact: true }), 'Input', INPUTS[id]));
    await expect(pair.locator('section').filter({ has: page.getByRole('heading', { name: 'Tool Result', exact: true }) }).locator('pre'))
      .toHaveText(`synthetic result for ${id}`);
  }
  const timed = detail.locator('[data-tool-call-id="tool-a"]');
  const measuredZero = detail.locator('[data-tool-call-id="tool-b"]');
  await expect(timed.locator('.sd-time-point')).toHaveText('—');
  await expect(timed.locator('.sd-time-duration')).toHaveText('<0.1 秒');
  await expect(timed).toHaveAttribute('data-tool-observed-time', '<0.1 秒');
  await expect(timed).toHaveAttribute('data-tool-visible-name', 'Read');
  await expect(timed).not.toHaveAttribute('data-tool-observed-timestamp');
  await expect(measuredZero.locator('.sd-time-duration')).toHaveText('0 秒');
  await expect(measuredZero.locator('.sd-time-point')).toHaveText(/\d{2}:\d{2}:\d{2}/);
  await expect(measuredZero.locator('.sd-time-point')).toHaveAttribute('title', /非执行器启动时间/);
  await expect(measuredZero).toHaveAttribute('data-tool-observed-timestamp', /\d{2}:\d{2}:\d{2}/);
  await expect(measuredZero).toHaveAttribute('data-tool-observed-time', '0 秒');
  const colors = await Promise.all([timed, measuredZero].map(tool =>
    tool.locator('.sd-action-category').evaluate(el => getComputedStyle(el).backgroundColor)));
  expect(colors[0]).not.toBe(colors[1]);
  const missing = detail.locator('[data-tool-call-id="tool-missing"]');
  await expect(missing.locator('.sd-action-category')).toHaveText('读取');
  await expect(missing).toHaveAttribute('data-status', 'unknown');
  await expect(missing.getByRole('button', { name: 'Result', exact: true })).toHaveCount(0);
  await expect(detail.locator('[data-tool-call-id="tool-b"] .sd-tool-result')).toHaveText('退出码 7');
  await detail.locator('[data-tool-kind-filter]').selectOption('shell');
  await expect(detail.locator('[data-tool-call-id="tool-a"]')).toBeHidden();
  await expect(detail.locator('[data-tool-call-id="tool-b"]')).toBeVisible();
  await detail.locator('[data-tool-kind-filter]').selectOption('read');
  await expect(detail.locator('[data-tool-call-id="tool-b"]')).toBeHidden();
  await expect(toolOnlyCall.getByRole('button', { name: 'Response', exact: true })).toBeVisible();
  await detail.locator('[data-tool-kind-filter]').selectOption('');
  await expect(missing.locator('.sd-time-duration')).toHaveText('—');
  await expect(missing).not.toHaveAttribute('data-tool-observed-time');
  await expect(missing.locator('.sd-exit:empty')).toHaveCount(0);
  const missingPair = await openToolPair(missing);
  await expect(missingPair.locator('pre').first()).toHaveText('内容未记录');
  await expect(missingPair.locator('pre').last()).toHaveText('结果未记录');
  await expect(missingPair.getByRole('button', { name: 'Input', exact: true })).toHaveCount(0);
});

test('tool-only member uses one timeline operation and lazily loads paired bodies side by side', async ({ page }) => {
  let bodyReads = 0;
  page.on('request', (request) => { if (request.url().includes('/payload/')) bodyReads++; });
  const row = await installTraceFixture(page);
  await row.locator('[data-action="toggle-round"]').click();
  const detail = page.locator('#round-1-detail');
  await expect(detail.locator('[data-timeline-item="assistant_text"]')).toHaveCount(1);
  await expect(detail.locator('[data-timeline-item="tool-call"]')).toHaveCount(3);
  await expect(detail.locator('[data-content-pagination="round-members"]')).toHaveCount(0);
  await expect(detail.locator('[data-tool-kind-filter]')).toHaveClass('ui-select__control');
  expect(bodyReads).toBe(0);
  const pair = detail.locator('[data-tool-id="tool-b"]');
  await pair.locator('summary').click();
  await expect(pair.locator('pre').first()).toHaveText(INPUTS['tool-b']);
  await expect(pair.locator('pre').last()).toHaveText('synthetic result for tool-b');
  await captureDiagnosticScreenshot(detail, { path: path.join(runPlaywrightRoot, 'task56-trace-pair-desktop.png') });
  const boxes = await pair.locator('.sd-tool-payload-grid > section').evaluateAll(nodes => nodes.map(node => {
    const b = node.getBoundingClientRect(); return { top: b.top, left: b.left, right: b.right, bottom: b.bottom };
  }));
  expect(boxes[0].top).toEqual(boxes[1].top);
  expect(boxes[0].right).toBeLessThan(boxes[1].left);
  expect(await detail.locator('[data-tool-call-id="tool-b"] .sd-tool-cmd').evaluate(node => node.getBoundingClientRect().height)).toBeLessThanOrEqual(70);
  expect(bodyReads).toBe(2);
});

test('round HTTP failure without generation is retryable, real generation change requires refresh', async ({ page }) => {
  let failed = true;
  const row = await installTraceFixture(page);
  await page.route(`**${API}/round/1`, async route => {
    if (failed) return route.fulfill({ status: 500, contentType: 'application/json', json: { message: 'synthetic temporary failure' } });
    return fulfillIndexedJson(route, { round: { calls: [], tools: [] }, total: 0, membersPaged: true });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const error = page.locator('[data-loading-for="1"]');
  await expect(error).toContainText('HTTP 500: synthetic temporary failure');
  await expect(error).not.toContainText('Index changed');
  failed = false;
  await error.getByRole('button', { name: 'Retry', exact: true }).click();
  await expect(page.locator('#round-1-detail')).toBeVisible();
  await expect(page.locator('[data-content-pagination="round-members"]')).toHaveCount(0);

  await page.reload();
  await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
  await page.route(`**${API}/round/1`, route => route.fulfill({ status: 409, contentType: 'application/json', json: { error: 'index_generation_changed' } }));
  await page.locator('[data-trace-round-row]').first().locator('[data-action="toggle-round"]').click();
  await expect(page.locator('[data-loading-for="1"]')).toContainText('Index changed');
  await expect(page.locator('[data-loading-for="1"]').getByRole('button', { name: 'Refresh page' })).toBeVisible();
  await expect(page.locator('#round-1-detail')).toHaveCount(0);
});

test('unavailable diagnostics and file provenance are not measured empty values', async ({ page }) => {
  await page.route(`**${API}/meta`, async route => {
    const response = await route.fetch();
    const data = await response.json();
    data.parity = { ...data.parity, sessionFilePath: '' };
    await route.fulfill({ response, json: data });
  });
  await page.route(`**${API}/diagnostics`, route => fulfillIndexedJson(route, { parity: {
    contentMeasured: true, agents: [], contextSegmentsAvailable: false,
  } }));
  await installTraceFixture(page);
  await page.locator('[data-session-info] > summary').click();
  await expect(page.locator('[data-session-file-text]')).toHaveText('来源未提供可展示的会话文件路径');
  await expect(page.locator('[data-session-file-path] [data-action="copy"]')).toBeHidden();
  const cards = page.locator('[data-session-diagnostics]');
  await expect(cards).toContainText('未记录 Agent 运行');
  await expect(page.locator('[data-token-composition] [data-evidence-state="unavailable"]'))
    .toContainText('未提供可验证的 Token 构成');
  await expect(cards).not.toContainText('0 calls');
});

test('paired tool bodies distinguish a failed read from missing content and reject changed generation', async ({ page }) => {
  const row = await installTraceFixture(page);
  let mode = 'error';
  await page.route(`**${API}/payload/${encodeURIComponent('tool:input:tool-b')}`, route => {
    if (mode === 'ok') return fulfillIndexedJson(route, { kind: 'tool_input', content: INPUTS['tool-b'] });
    return route.fulfill({ status: mode === 'changed' ? 409 : 500, contentType: 'application/json',
      json: { error: mode === 'changed' ? 'index_generation_changed' : 'synthetic_read_failure' } });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const pair = page.locator('#round-1-detail [data-tool-payload-pair][data-tool-id="tool-b"]');
  await pair.locator('summary').click();
  const input = pair.locator('.sd-tool-payload-grid > section').first();
  await expect(input).toContainText('HTTP 500');
  await expect(input).not.toContainText('未记录');
  await expect(pair.locator('.sd-tool-payload-grid > section').last()).toContainText('synthetic result for tool-b');
  mode = 'ok';
  await input.getByRole('button', { name: 'Retry', exact: true }).click();
  await expect(input.locator('pre')).toHaveText(INPUTS['tool-b']);
  mode = 'changed';
  await page.reload();
  await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
  await page.locator('[data-trace-round-row] [data-action="toggle-round"]').click();
  await pair.locator('summary').click();
  await expect(input).toContainText('Index changed');
  await expect(input.getByRole('button', { name: 'Refresh page', exact: true })).toBeVisible();
  await expect(input).not.toContainText('COMMAND_END');
});

test('[UI-SD-046] Trace 长命令安全转义且可打开完整正文', async ({ page }) => {
  await page.setViewportSize({ width: 1024, height: 1000 });
  const row = await installTraceFixture(page);
  await row.locator('[data-action="toggle-round"]').click();
  const tool = page.locator('#round-1-detail [data-tool-call-id="tool-b"]');
  await expect(tool.locator('.sd-action-category')).toHaveText('Shell');
  await expect(tool.locator('.sd-tool-cmd')).toContainText('printf');
  await expect(tool.locator('script')).toHaveCount(0);
  expect(await tool.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
  const pair = await openToolPair(tool);
  const modal = await openContent(page, pair.getByRole('button', { name: 'Input', exact: true }), 'Input', INPUTS['tool-b']);
  await expect(modal).toContainText('COMMAND_END');
  expect(await page.evaluate(() => window.traceInjected)).toBeUndefined();
});

const utcTest = test.extend({ timezoneId: 'UTC', locale: 'en-GB' });

utcTest('task start takes priority over the round call timestamp', async ({ page }) => {
  const row = await installTraceFixture(page, { parity: {
    taskStartedAt: '2026-01-01T01:02:01Z', roundTimestamp: '2026-01-01T01:02:08Z', time: '09:02:01',
  } });
  await expect(row.locator('.time-col .sd-time-point')).toHaveText('01:02:01');
});

utcTest('real Codex import keeps R1/R2 summaries, times and same-name tool payloads bound to source identities', async ({ page, request, baseURL }) => {
  const event = (payload, timestamp) => ({ type: 'response_item', timestamp, payload });
  const user = text => ({ type: 'message', role: 'user', content: [{ type: 'input_text', text }] });
  const tool = id => ({ type: 'function_call', call_id: id, name: 'exec', arguments: JSON.stringify({ command: `printf synthetic-${id}` }) });
  const result = id => ({ type: 'function_call_output', call_id: id, output: `synthetic result ${id}` });
  const assistant = text => ({ type: 'message', role: 'assistant', content: [{ type: 'output_text', text }] });
  const records = [
    { type: 'session_meta', payload: { id: '11111111-1111-4111-8111-111111111156', cwd: '/synthetic' } },
    { type: 'turn_context', payload: { model: 'synthetic-model' } },
    event(user('检查合成 alpha'), '2026-01-01T01:02:03Z'),
    event(tool('alpha'), '2026-01-01T01:02:04Z'),
    event(tool('parallel'), '2026-01-01T01:02:05Z'),
    event(result('parallel'), '2026-01-01T01:02:06Z'),
    event(result('alpha'), '2026-01-01T01:02:07Z'),
    event(assistant('合成 alpha 完成'), '2026-01-01T01:02:08.123456789Z'),
    event(user('检查合成 beta'), '2026-01-01T01:03:04Z'),
    event(tool('beta'), '2026-01-01T01:03:05Z'),
    event(result('beta'), '2026-01-01T01:03:06Z'),
    event(tool('missing'), '2026-01-01T01:03:07Z'),
    event(assistant('合成 beta 等待结果'), '2026-01-01T01:03:08Z'),
  ];
  const headers = { Origin: new URL(baseURL).origin };
  const upload = await request.post('/api/imports', { headers, multipart: {
    source: 'codex', file: { name: 'synthetic-trace-evidence.jsonl', mimeType: 'application/x-ndjson', buffer: Buffer.from(records.map(JSON.stringify).join('\n') + '\n') },
  } });
  expect(upload.status(), await upload.text()).toBe(201);
  const { import_id: importId } = await upload.json();
  const api = `/api/imports/${importId}`;
  try {
    let bodyReads = 0;
    page.on('request', req => { if (req.url().includes(`${api}/payload/`)) bodyReads++; });
    const roundsResponse = page.waitForResponse(r => new URL(r.url()).pathname === `${api}/rounds`);
    await page.goto(`/imports/${importId}`);
    await expect(page.locator('body')).toHaveAttribute('data-session-api-hydrated', 'true');
    await expect(page.getByRole('button', { name: '查看首问', exact: true })).toHaveAttribute('data-payload-id', /^main:req:/);
    const rows = page.locator('[data-trace-round-row]');
    await expect(rows).toHaveCount(2);
    for (const [index, marker, ids] of [[0, 'alpha', ['alpha', 'parallel']], [1, 'beta', ['beta', 'missing']]]) {
      const row = rows.nth(index);
      await expect(row.locator('.summary-col')).toContainText(`检查合成 ${marker}`);
      await expect(row.locator('.summary-col')).not.toContainText(index ? 'alpha' : 'beta');
      await expect(row.locator('.time-col .sd-time-point')).toHaveText(index ? '01:03:08' : '01:02:08');
      await expect(row.locator('.duration-col .sd-time-duration')).toHaveText('—');
      await row.locator('[data-action="toggle-round"]').click();
      const detail = page.locator(`#round-${index + 1}-detail`);
      await expect(detail).toBeVisible();
      await expect(detail.locator('[data-timeline-item="tool-call"]')).toHaveCount(2);
      await expect(detail.locator('[data-timeline-item="assistant_text"]')).toHaveCount(1);
      await expect(detail.locator('[data-content-pagination="round-members"]')).toHaveCount(0);
      if (!index) expect(bodyReads).toBe(0);
      for (const title of ['Request', 'Response']) {
        const pending = page.waitForResponse(r => r.url().includes(`${api}/payload/`));
        await row.getByRole('button', { name: title, exact: true }).click();
        const response = await pending;
        expect(response.status()).toBe(200);
        const data = await response.json();
        const explicit = new URL(response.url()).searchParams.get('view') === 'local_results';
        if (explicit) {
          expect(data.localResults).not.toBeNull();
          expect(data.relations).toBeNull();
        }
        const payload = explicit ? data.payload : data;
        expect(payload.content).toContain(title === 'Request' ? `检查合成 ${marker}` : `synthetic-${ids[0]}`);
        if (title === 'Response') {
          for (const id of ids) expect(payload.content).toContain(`synthetic-${id}`);
          expect(payload.content).not.toContain(index ? 'synthetic-alpha' : 'synthetic-beta');
          expect(payload.content).not.toContain('synthetic result');
          expect(payload.responseTools.map(({ id, inputObserved, resultObserved }) => ({ id, inputObserved, resultObserved })))
            .toEqual(ids.map(id => ({id, inputObserved: true, resultObserved: id !== 'missing'})));
        }
        const modal = page.locator('dialog.payload-modal');
        if (title === 'Request') {
          await expect(modal.locator('.sd-reading-usage-note').filter({ hasText: 'Tools：' }))
            .toContainText('完整工具清单及参数定义未记录');
        }
        await expect(modal.locator('[data-reading-category="current"]:not([data-reading-source="reconstructed"]) .sd-reading-preview').filter({
          hasText: title === 'Request' ? `检查合成 ${marker}` : `合成 ${marker}`,
        })).toContainText(
          title === 'Request' ? `检查合成 ${marker}` : `合成 ${marker}`,
        );
        if (title === 'Response') {
          await expect(modal.locator('[data-reading-category="toolCall"]')).toHaveCount(2);
          await expect(modal.locator('.sd-payload-tool-link')).toHaveCount(0);
          for (const id of ids) {
            const tool = modal.locator(`[data-reading-category="toolCall"][data-tool-call-id="${id}"]`);
            await expect(tool.locator('.sd-reading-preview')).toContainText(`printf synthetic-${id}`);
            await expect(tool.getByRole('button', { name: / 参数$/ })).toHaveAttribute('data-payload-id', 'tool:input:' + id);
            const resultAction = tool.getByRole('button', { name: / 结果$/ });
            if (id === 'missing') {
              await expect(resultAction).toHaveCount(0);
              await expect(tool).toContainText('结果未记录');
            } else {
              await expect(resultAction).toHaveAttribute('data-payload-id', 'tool:result:' + id);
              const resultPending = page.waitForResponse(r => decodeURIComponent(new URL(r.url()).pathname)
                === `${api}/payload/tool:result:${id}`);
              await resultAction.click();
              const resultJson = await (await resultPending).json();
              expect(resultJson.payload.toolResult.declaringResponse).toEqual({ payloadId: payload.payloadId,
                callId: payload.callId, callKey: `C${index + 1}`, scope: 'main', roundIndex: index + 1 });
              await modal.getByRole('button', { name: '读取完整参数', exact: true }).click();
              await expect(modal.locator('[data-result-command] pre')).toHaveText(JSON.stringify({ command: `printf synthetic-${id}` }));
              await expect(modal.locator('[data-reading-category="result"] pre')).toHaveText(`synthetic result ${id}`);
              await expect(modal.getByRole('button', { name: /^返回 .+ · Response$/ })).toBeVisible();
              await modal.getByRole('button', { name: /^返回 .+ · Response$/ }).click();
              await expect(modal.locator('[data-reading-category="toolCall"]')).toHaveCount(2);
            }
          }
        }
        await closeContent(modal);
      }
      for (const id of ids) {
        const pair = detail.locator(`[data-tool-payload-pair][data-tool-id="${id}"]`);
        await pair.locator('summary').click();
        await expect(pair.locator('.sd-tool-payload-grid > section').first().locator('pre')).toContainText(`synthetic-${id}`);
        if (id === 'missing') {
          await expect(pair.locator('.sd-tool-payload-grid > section').last()).toContainText('结果未记录');
        } else {
          await expect(pair.locator('.sd-tool-payload-grid > section').last().locator('pre')).toHaveText(`synthetic result ${id}`);
        }
      }
    }
    const { rounds } = await (await roundsResponse).json();
    expect(rounds.map(round => round.parity.roundTimestamp)).toEqual([
      '2026-01-01T01:02:08.123456789Z', '2026-01-01T01:03:08Z',
    ]);
    await captureDiagnosticScreenshot(page.locator('#round-1-detail'), { path: path.join(runPlaywrightRoot, 'task56-real-trace-desktop.png') });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBe(true);
  } finally {
    expect((await request.delete(api, { headers })).status()).toBe(204);
  }
});

test('Side Chat bootstrap and post-compaction user text are kept on separate calls', async ({ page }) => {
  const row = await installTraceFixture(page);
  await page.route(`**${API}/payload/*`, route => {
    const first = decodeURIComponent(new URL(route.request().url()).pathname).endsWith('synthetic-call-7');
    const base = { kind: 'base_instructions', label: 'Base instructions', source: first ? 'current' : 'reconstructed', text: 'synthetic instructions' };
    const context = first ? [
      { kind: 'side_context', label: 'Side Chat 启动上下文', source: 'current', text: 'synthetic bootstrap' },
    ] : [
      { kind: 'context_snapshot', label: '上下文压缩', source: 'current', text: '源记录含 replacement_history 字段；替换快照未展开。' },
      { kind: 'conversation', label: 'User', source: 'current', text: 'synthetic first question' },
    ];
    return fulfillIndexedJson(route, { kind: 'llm_request', tokens: { input: first ? 300000 : 20000 }, reading: [base, ...context] });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const members = page.locator('#round-1-detail [data-attribution-path*="/request"]');
  await expect(members).toHaveCount(2);
  const modal = page.locator('dialog.payload-modal');
  await members.first().click();
  await expect(modal.locator('.sd-reading-composition li[data-token-part] > span')).toHaveText(['基础指令', 'Side Chat 启动上下文']);
  await expect(modal.locator('[data-reading-category="side"]')).toBeHidden();
  await expect(modal.locator('[data-reading-category="side"] .sd-reading-block-measure')).toHaveText('19 字符 · 约 4–6 tokens');
  await expect(modal).toContainText('不是用户提问');
  await expect(modal.locator('.sd-reading-compression')).toHaveCount(0);
  await expect(modal).not.toContainText('synthetic first question');
  await closeContent(modal);
  await members.last().click();
  await expect(modal.locator('.sd-reading-compression')).toContainText('替换快照未展开');
  await expect(modal.locator('[data-reading-category="current"] .sd-card-title')).toHaveText('用户原话');
  await expect(modal.locator('.sd-reading-composition li[data-token-part] > span')).toHaveText(['基础指令', '本次内容']);
  await expect(modal).not.toContainText('synthetic bootstrap');
});

test('a Side Chat Request gives the current user text priority over its bootstrap policy', async ({ page }) => {
  const row = await installTraceFixture(page);
  const bootstrap = 'synthetic startup policy '.repeat(96);
  await page.route(`**${API}/payload/*`, route => fulfillIndexedJson(route, {
    kind: 'llm_request', tokens: { input: 20000 },
    reading: [
      { kind: 'side_context', source: 'current', text: bootstrap },
      { kind: 'conversation', label: 'User', source: 'current', text: 'synthetic current question' },
    ],
  }));
  await row.locator('[data-action="toggle-round"]').click();
  await page.locator('#round-1-detail').getByRole('button', { name: 'Request', exact: true }).first().click();
  const modal = page.locator('dialog.payload-modal');
  const question = modal.locator('[data-reading-category="current"]');
  await expect(question).toBeVisible();
  await expect(question).toContainText('synthetic current question');
  const disclosure = modal.locator('[data-reading-context]');
  const context = disclosure.locator('[data-reading-category="side"]');
  await expect(context).toBeHidden();
  const summary = disclosure.locator(':scope > summary');
  await expect(summary).toHaveText('指令、工具定义与历史上下文（含 Side Chat 启动上下文）');
  await summary.press('Enter');
  await expect(context.locator('pre')).toHaveText(bootstrap);
  await expect(context).toBeVisible();
  await expect(modal.locator('li[data-token-part="side"]')).toContainText('Side Chat 启动上下文');
});

test('observed Side Chat response without assistant text still shows output evidence and exact task usage', async ({ page }) => {
  const row = await installTraceFixture(page);
  await page.route(`**${API}/payload/*`, route => {
    const path = decodeURIComponent(route.request().url());
    const request = path.includes(':req:');
    return fulfillIndexedJson(route, {
      kind: request ? 'llm_request' : 'llm_response',
      tokens: { input: 4000, output: 100, total: 4100, turnTotal: 6100, ...(request
        ? { fork_tool_result: 2500, fork_tool_result_chars: 10000, fork_tool_result_items: 29 }
        : { compactionOutput: 100, reasoning: 0 }) },
      reading: request ? [{kind: 'instructions', text: 'synthetic instructions'}] : [
        {kind: 'response_evidence', text: '来源记录了本次响应的用量；没有可见助手正文。'},
        {kind: 'response_compaction', text: '紧接着记录了上下文压缩，不是助手正文。'},
      ],
    });
  });
  await page.route(`**${API}/attribution/1/1/*`, route => {
    const url = new URL(route.request().url());
    return fulfillIndexedJson(route, {
      kind: 'llm.' + url.pathname.split('/').at(-1) + '_attribution',
      data: { callId: url.searchParams.get('call_id'), scope: 'main',
        cacheReadTokens: 1000, provenance: {cacheRead: 'provider_reported'}, responseTools: [] },
    });
  });
  await row.locator('[data-action="toggle-round"]').click();
  const round = page.locator('#round-1-detail');
  const modal = page.locator('dialog.payload-modal');
  await round.getByRole('button', {name:'Response',exact:true}).first().click();
  await expect(modal.locator('[data-response-evidence]')).toContainText('没有可见助手正文');
  await expect(modal.locator('[data-response-evidence]')).toContainText('上下文压缩');
  await expect(modal.locator('.sd-reading-turn dd')).toHaveText(['4,000 tokens', '100 tokens', '4,100 tokens', '6,100 tokens']);
  await expect(modal.locator('[data-reading-category]')).toHaveCount(0);
  await expect(modal.locator('[data-payload-raw]')).toHaveCount(0);
  await expect(modal.locator('[data-payload-attribution="response"]')).toContainText('其中推理0');
  await expect(modal.locator('.sd-reading-composition')).toContainText('压缩响应输出：100 tokens');
  await expect(modal.locator('.sd-reading-composition')).not.toContainText('100%');
  await closeContent(modal);
  await round.getByRole('button', {name:'Request',exact:true}).first().click();
  const cache = modal.locator('.sd-reading-cache-ratio');
  await expect(cache).toBeVisible();
  await expect(cache.locator('li strong')).toHaveText(['1,000 tokens · 25%', '3,000 tokens · 75%']);
  await expect(modal.locator('.sd-reading-usage-band')).toHaveCount(0);
  await expect(modal.locator('li[data-token-part="fork_tool_result"]')).toContainText('约 2,100–2,900 tokens');
  await expect(modal.locator('.sd-reading-panel')).toContainText('不代表实际传输的逐项 Token');
  await expect(modal.locator('[data-reading-category^="fork_"]')).toHaveCount(0);
});

test('a standalone compression response preserves unknown output shares and measured input without text', async ({ page }) => {
  const row = await installTraceFixture(page, {
    callCount: 1, toolCallCount: 0,
    parity: { summary: '上下文压缩', requestAvailable: true, responseAvailable: true, modelCallEvidence: 'token_usage_record' },
  });
  await page.route(`**${API}/payload/*`, route => {
    const request = decodeURIComponent(route.request().url()).includes(':req:');
    return fulfillIndexedJson(route, {
      kind: request ? 'llm_request' : 'llm_response',
      tokens: { input: 4000, output: 100 },
      reading: request ? [] : [{kind: 'response_compaction', text: '确认上下文压缩，压缩和推理各自的份额未知。'}],
    });
  });
  await expect(row.locator('.summary-title')).toHaveText('上下文压缩');
  await expect(row).toHaveAttribute('data-is-user-input', 'false');
  const modal = page.locator('dialog.payload-modal');
  await row.getByRole('button', {name:'Response',exact:true}).click();
  await expect(modal.locator('[data-response-evidence]')).toContainText('份额未知');
  await expect(modal.locator('[data-payload-usage-fallback]')).toContainText('来源报告输出：100 tokens');
  await expect(modal.locator('.sd-reading-composition')).not.toContainText('来源报告输出');
  await expect(modal.locator('.sd-reading-composition li[data-token-part]')).toHaveCount(0);
  await expect(modal.locator('.sd-reading-composition')).not.toContainText('显式上报为 0');
  await closeContent(modal);
  await row.getByRole('button', {name:'Request',exact:true}).click();
  await expect(modal).toContainText('Request 正文未记录');
  await expect(modal.locator('[data-request-trace="unavailable"]')).toContainText('未取得当次 API 请求证据');
  await expect(modal.locator('[data-payload-usage-fallback]')).toContainText('来源报告输入：4,000 tokens');
  await expect(modal.locator('.sd-reading-composition')).not.toContainText('来源报告输入');
  await expect(modal.locator('.sd-reading-composition li[data-token-part]')).toHaveCount(0);
});

test('Request counts a replacement snapshot once, without old fork evidence or a diagnostic note', async ({ page }) => {
  const row = await installTraceFixture(page);
  await page.route(`**${API}/payload/*`, route => fulfillIndexedJson(route, {
    kind: 'llm_request',
    tokens: {input: 1000, fork_assistant: 800, fork_assistant_chars: 3200,
      compaction_tool_result: 810, compaction_tool_result_chars: 3240},
    reading: [
      {kind: 'conversation', label: 'User', source: 'current', text: 'Inspect synthetic history'},
      {kind: 'context_snapshot', text: 'Synthetic compression boundary for the request', tokenEstimate: 1234},
    ],
  }));
  await row.locator('[data-action="toggle-round"]').click();
  await page.locator('#round-1-detail').getByRole('button', {name:'Request',exact:true}).first().click();
  const modal = page.locator('dialog.payload-modal');
  const estimated = modal.locator('.sd-reading-composition');
  await expect(modal.locator('.sd-reading-compression')).toContainText('Synthetic compression boundary');
  await expect(estimated.locator('li > span')).toHaveText(['本次内容', '压缩快照 · 工具结果']);
  await expect(estimated.locator('li').last()).toContainText('约 700–920 tokens');
  await expect(estimated).not.toContainText(/核对目标|占已报告输入/);
  await expect(estimated).not.toContainText('Synthetic compression boundary');
});

test('local result inclusion opts in only exact supported identities and keeps round request attribution', async ({ page }) => {
  const seen = []; page.on('request', request => { if (request.url().includes(API + '/payload/')) seen.push(new URL(request.url())); });
  await installTraceFixture(page);
  expect(seen).toHaveLength(0);
  const cases = [
    ['main:req:synthetic-call-7', 'llm_request', true],
    ['sa:req:synthetic-call-7', 'subagent_request', true],
    ['tool:result:tool-a', 'tool_result', true],
    ['round:req:1', 'llm_request', false],
  ];
  for (const [id, kind, explicit] of cases) {
    await page.evaluate(({ id, kind }) => {
      const button = document.createElement('button'); button.textContent = 'Synthetic scope probe';
      button.id = 'synthetic-scope-probe'; button.setAttribute('data-action', 'open-payload');
      button.setAttribute('data-payload-id', id); button.setAttribute('data-payload-kind', kind);
      if (id.startsWith('round:')) button.setAttribute('data-attribution-path', '/attribution/1/1/request?call_id=synthetic-call-7');
      document.body.append(button);
    }, { id, kind });
    await page.locator('#synthetic-scope-probe').click();
    const modal = page.locator('dialog.payload-modal[open]');
    await expect(modal.locator('.sd-payload-loading')).toHaveCount(0);
    const requests = seen.filter(url => decodeURIComponent(url.pathname.split('/payload/')[1]) === id);
    expect(requests).toHaveLength(1);
    expect(requests[0].searchParams.get('view')).toBe(explicit ? 'local_results' : null);
    if (id.startsWith('round:')) {
      await expect(modal.locator('[data-reading-category="current"] .sd-card-title')).toHaveText('Request');
      await expect(modal.locator('[data-reading-category="current"] pre')).toHaveText(REQUEST);
      await expect(modal.locator('[data-payload-attribution="request"]')).toHaveAttribute('data-attribution-call', 'synthetic-call-7');
      await expect(modal.locator('.sd-local-results')).toHaveCount(0);
    } else if (kind === 'tool_result') {
      await expect(modal.locator('.sd-local-results')).toHaveCount(1);
    } else {
      // A complete empty result page must not add an empty-reading section to a typed Request.
      await expect(modal.locator('[data-reading-category="current"] pre')).toHaveText(REQUEST);
      await expect(modal.locator('.sd-local-results, .sd-payload-empty')).toHaveCount(0);
    }
    await closeContent(modal); await page.locator('#synthetic-scope-probe').evaluate(button => button.remove());
  }
  expect(seen.map(url => decodeURIComponent(url.pathname.split('/payload/')[1])).sort()).toEqual([
    'main:req:synthetic-call-7', 'round:req:1', 'sa:req:synthetic-call-7', 'tool:result:tool-a',
  ]);
});
