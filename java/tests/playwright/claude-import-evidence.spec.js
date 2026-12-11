const { test, expect } = require('@playwright/test');
const { createHash } = require('node:crypto');

// 合成输入沿用隔离 CLI 探针验证过的信封；哨兵只在附加流中出现。
const session = 'synthetic-claude-stream-session';
const sentinel = 'SECRET_SYNTHETIC_STREAM_BODY_AND_REASONING';
const evidenceFilename = 'private-evidence-name.jsonl';
const jsonl = rows => rows.map(row => JSON.stringify(row)).join('\n') + '\n';

function identity(index) {
  return { message: 'msg-synthetic-' + index, request: 'req-synthetic-' + index };
}

function transcript(totals) {
  return jsonl(totals.flatMap((output, index) => {
    const { message, request } = identity(index);
    return [
      { type: 'user', uuid: 'user-' + index, sessionId: session,
        message: { role: 'user', content: 'Synthetic question' } },
      { type: 'atis-latch', sessionId: session, atis: false },
      { type: 'assistant', uuid: 'assistant-' + index, sessionId: session, requestId: request,
        message: { id: message, model: 'claude-sonnet-4-6', role: 'assistant',
          stop_reason: 'end_turn', content: [{ type: 'text', text: 'Synthetic answer' }],
          usage: { input_tokens: 43, cache_read_input_tokens: 9,
            cache_creation_input_tokens: 6, output_tokens: output,
            output_tokens_details: { thinking_tokens: output === 11 ? 0 : 5 } } } },
      { type: 'cost-state', sessionId: session, modelUsage: { synthetic: { outputTokens: 999 } } },
    ];
  }));
}

function streamOperation(index, options) {
  const { message, request } = identity(index);
  const scope = { session_id: options.session || session, parent_tool_use_id: options.parent ?? null };
  const frame = event => ({ type: 'stream_event', ...scope, event });
  const terminal = {
    type: 'message_delta', delta: { stop_reason: options.reason || 'end_turn' },
    usage: { output_tokens: options.output, output_tokens_details: { thinking_tokens: options.thinking } },
  };
  return [
    frame({ type: 'message_start', message: { id: message,
      usage: { output_tokens: 0, output_tokens_details: { thinking_tokens: options.start } } } }),
    { type: 'assistant', ...scope, request_id: options.request || request,
      message: { id: message, content: [{ type: 'thinking', thinking: sentinel }] } },
    frame(terminal),
    ...(options.conflict ? [frame({ ...terminal,
      usage: { output_tokens: options.output, output_tokens_details: { thinking_tokens: 1 } } })] : []),
    ...(options.error ? [frame({ type: 'error' })] : []),
    ...(options.cancelled ? [] : [frame({ type: 'message_stop' })]),
  ];
}

function stream(operations) {
  return jsonl([
    { type: 'system', subtype: 'init', session_id: session, claude_code_version: '2.1.287' },
    ...operations.flatMap((operation, index) => {
      const frames = streamOperation(index, operation);
      return operation.replay ? [...frames, ...frames] : frames;
    }),
  ]);
}

const file = (name, text) => ({ name, mimeType: 'application/x-ndjson', buffer: Buffer.from(text) });

async function openForm(page, totals) {
  await page.goto('/imports');
  await page.getByLabel('会话来源').selectOption('claude_code');
  await page.getByLabel('JSONL 文件').setInputFiles(file('transcript.jsonl', transcript(totals)));
}

async function submit(page) {
  const response = page.waitForResponse(item =>
    new URL(item.url()).pathname === '/api/imports' && item.request().method() === 'POST');
  await page.getByRole('button', { name: '导入并分析' }).click();
  const result = await response;
  expect(result.status()).toBe(201);
  await page.waitForURL(/\/imports\/[0-9a-f-]+$/);
  return new URL(page.url()).pathname.split('/').at(-1);
}

async function ledger(request, id) {
  const response = await request.get('/api/imports/' + id + '/evidence/ledger?fromCall=1&toCall=30');
  expect(response.ok()).toBe(true);
  return response.json();
}

async function deleteImport(request, origin, id) {
  expect((await request.delete('/api/imports/' + id, { headers: { Origin: origin } })).status()).toBe(204);
}

test('本机选择仅上传计量摘要，独立账本保留明确的 5 和 0', async ({ page, request, baseURL }) => {
  let resolveParts;
  const partsSent = new Promise(resolve => { resolveParts = resolve; });
  await page.exposeFunction('captureImportParts', parts => resolveParts(parts));
  await page.addInitScript(() => {
    const send = window.fetch.bind(window);
    window.fetch = async (url, options) => {
      if (new URL(url, location.href).pathname === '/api/imports' && options?.body instanceof FormData) {
        const parts = await Promise.all([...options.body].map(async ([key, value]) =>
          [key, typeof value === 'string' ? value : { name: value.name, text: await value.text() }]));
        await window.captureImportParts(parts);
      }
      return send(url, options);
    };
  });
  await openForm(page, [11, 17, 11, 17]);
  const evidence = stream([
    { output: 11 },
    { output: 17, thinking: 5, replay: true },
    { output: 11, thinking: 0 },
    { output: 17, start: 5 },
  ]);
  await page.getByLabel('Claude 流式证据（可选）').setInputFiles(file(evidenceFilename, evidence));
  const id = await submit(page);
  const origin = new URL(baseURL).origin;
  try {
    const parts = await partsSent;
    expect(parts.map(([name]) => name).sort()).toEqual(['claudeEvidence', 'file', 'source']);
    expect(JSON.stringify(parts)).not.toContain(sentinel);
    expect(JSON.stringify(parts)).not.toContain(evidenceFilename);
    const evidencePart = parts.find(([key]) => key === 'claudeEvidence')[1];
    expect(evidencePart).not.toContain(session);
    expect(evidencePart).not.toContain('req-synthetic');
    const pageLedger = await ledger(request, id);
    expect(pageLedger.records.map(row => [row.usage.response.total, row.usage.response.reasoning]))
      .toEqual([[11, null], [17, 5], [11, 0], [17, null]]);
    expect(pageLedger.request).toMatchObject({ total: 232, located: 0, residual: 232 });
    expect(pageLedger.response).toMatchObject({ total: 56, located: 0, residual: 56 });
    expect(pageLedger.records[1].usage.reasoningEvidence).toMatchObject({
      cliVersion: '2.1.287', precision: 'provider_reported', terminalLine: 8, unclassifiedOutput: 12,
    });
    expect(JSON.stringify(pageLedger)).not.toContain(sentinel);
    expect(JSON.stringify(pageLedger)).not.toContain(evidenceFilename);
    await page.goto('/imports/' + id + '/analysis?call=' + encodeURIComponent(pageLedger.records[1].callId));
    await expect(page.getByText(/流式证据第 8 行 · 未分类输出 12/)).toBeVisible();
    await openForm(page, [11, 17, 11, 17]);
    const other = await submit(page);
    try {
      const without = await ledger(request, other);
      expect(without.records.every(row => row.usage.response.reasoning === null)).toBe(true);
    } finally {
      await deleteImport(request, origin, other);
    }
  } finally {
    await deleteImport(request, origin, id);
  }
  expect((await request.get('/api/imports/' + id + '/evidence/ledger')).status()).toBe(404);
});

test('错身份、子 Agent、冲突终态、错误、取消和非法计数保留未知', async ({ page, request, baseURL }) => {
  const bad = [
    { thinking: 5, parent: 'subagent' }, { thinking: 5, request: 'different-request' },
    { thinking: 5, conflict: true }, { thinking: 5, cancelled: true },
    { thinking: 5, output: 18 }, { thinking: 5, reason: 'tool_use' },
    { thinking: -1 }, { thinking: 1.5 }, { thinking: '5' }, { thinking: null },
    { thinking: 9_007_199_254_740_992 }, { thinking: 18 }, { thinking: 5, error: true },
    { thinking: 5, request: identity(14).request }, { thinking: 5 },
  ].map(testCase => ({ output: 17, ...testCase }));
  await openForm(page, bad.map(() => 17));
  await page.getByLabel('Claude 流式证据（可选）').setInputFiles(file(evidenceFilename, stream(bad)));
  const id = await submit(page);
  try {
    const result = await ledger(request, id);
    expect(result.records).toHaveLength(bad.length);
    expect(result.records.every(row => row.usage.response.reasoning === null)).toBe(true);
  } finally {
    await deleteImport(request, new URL(baseURL).origin, id);
  }
});

test('不同流会话可移除，非法白名单摘要与跨源请求安全拒收', async ({ page, request, baseURL }) => {
  await openForm(page, [17]);
  await page.getByLabel('Claude 流式证据（可选）').setInputFiles(file(evidenceFilename,
    stream([{ output: 17, thinking: 5, session: 'wrong-session' }])));
  await page.getByRole('button', { name: '导入并分析' }).click();
  await expect(page.getByRole('alert')).toContainText('可移除附加证据');
  await page.getByRole('button', { name: '移除附加证据' }).click();
  const id = await submit(page);
  const origin = new URL(baseURL).origin;
  try {
    expect((await ledger(request, id)).records[0].usage.response.reasoning).toBeNull();
  } finally {
    await deleteImport(request, origin, id);
  }
  const nonce = 'a'.repeat(32);
  const ids = identity(0);
  const binding = createHash('sha256')
    .update(JSON.stringify([nonce, session, 'main', ids.request, ids.message])).digest('hex');
  const summary = JSON.stringify({ schemaVersion: 1, cliVersion: '2.1.287', nonce,
    calls: [{ binding, stopReason: 'end_turn', output: 17, reasoning: 5,
      startLine: 2, assistantLine: 3, terminalLine: 4, stopLine: 5 }] });
  const post = (claudeEvidence, requestOrigin) => request.post('/api/imports', {
    headers: { Origin: requestOrigin },
    multipart: { source: 'claude_code', file: file('transcript.jsonl', transcript([17])), claudeEvidence },
  });
  const invalid = [
    summary.replace('"reasoning":5', '"reasoning":5,"reasoning":7'),
    summary.replace('"schemaVersion":1', '"schemaVersion":1,"raw":"' + sentinel + '"'),
    summary.replace('"reasoning":5', '"reasoning":5.0'),
    ' '.repeat(33 * 1024),
  ];
  for (const value of invalid) {
    const response = await post(value, origin);
    expect(response.status()).toBe(400);
    expect(await response.text()).not.toContain(sentinel);
  }
  expect((await post(summary, 'https://elsewhere.example')).status()).toBe(403);
});
