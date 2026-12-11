const { test, expect } = require('@playwright/test');

const zero = Date.parse('2026-12-01T10:00:00Z');
const stamp = ms => new Date(zero + ms).toISOString();
const same = 'Synthetic equal analysis output';
const event = (type, payload) => ({ type, payload });
const usage = n => ({ ...event('token_usage_record', { usage: {
  input_tokens: 20, output_tokens: 5, total_tokens: 25
} }), response_id: 'resp_synthetic_analysis_' + n });
const declare = (id, part = id) => event('response_item', {
  type: 'function_call', call_id: id, id: part, name: 'Read', arguments: '{}'
});
const result = id => event('response_item', {
  type: 'function_call_output', call_id: 'equal-tool', id, output: same
});
const meter = (input, output) => event('event_msg', { type: 'token_count',
  info: { total_token_usage: { input_tokens: input, output_tokens: output, total_tokens: input + output } }
});
const task = (id, start, children) => event('event_msg', {
  type: children == null ? 'task_started' : 'task_complete', turn_id: id,
  started_at: stamp(start), ...(children == null ? {} : { completed_at: stamp(children) })
});
const catalog = (group, count, keep) => event('response_item', {
  type: 'additional_tools', role: 'developer', tools: Array.from({ length: count }, (_, index) => ({
    type: 'function', name: keep(index) ? 'mcp__synthetic_' + group + '__tool_' + index
      : 'ordinary_' + group + '_' + index,
    parameters: { type: 'object' }
  }))
});

async function withImport(request, baseURL, records, run) {
  const payload = [
    { ...event('session_meta', { id: '00000000-0000-4000-8000-000000000047', cwd: '/synthetic/analysis' }),
      timestamp: stamp(0) },
    event('turn_context', { model: 'synthetic-model' }),
    event('response_item', { type: 'message', role: 'user', content: 'Synthetic analysis request' }),
    ...records
  ].map(row => JSON.stringify(row)).join('\n') + '\n';
  const headers = { Origin: new URL(baseURL).origin };
  const response = await request.post('/api/imports', { headers, multipart: {
    source: 'codex', file: { name: 'synthetic-execution-analysis.jsonl',
      mimeType: 'application/x-ndjson', buffer: Buffer.from(payload) }
  } });
  expect(response.status()).toBe(201);
  const detail = (await response.json()).detail_url;
  try {
    await run(detail);
  } finally {
    expect((await request.delete('/api' + detail, { headers })).status()).toBe(204);
  }
}

async function ledger(page, from, to) {
  await page.getByLabel('起始调用').fill(String(from));
  await page.getByLabel('结束调用（不含）').fill(String(to));
  await page.getByRole('button', { name: '应用调用窗' }).click();
}

async function time(page, from, to) {
  const value = milliseconds => stamp(milliseconds).replace(/(?:\.000)?Z$/, '')
    .replace(/(\.\d*[1-9])0+$/, '$1').replace(/:00$/, '');
  await page.getByLabel('开始（UTC）').fill(value(from));
  await page.getByLabel('结束（UTC，不含）').fill(value(to));
  await page.getByRole('button', { name: '应用时间窗' }).click();
}

test('search keeps equal results separate and browser back restores the filtered analysis and keyboard focus', async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1024, height: 860 });
  await withImport(request, baseURL, [
    declare('equal-tool', 'equal-declaration'), meter(11, 3), result('equal-first'),
    meter(28, 7), result('equal-second'), meter(51, 12),
    task('alpha', 0, 500), task('beta', 350, 900)
  ], async detail => {
    await page.goto(detail + '?round=1&subagent=synthetic-alias&subagent_round=2');
    await page.getByRole('link', { name: '执行分析', exact: true }).click();
    await expect(page.getByRole('heading', { name: '执行分析', exact: true })).toBeVisible();
    await expect(page.getByRole('link', { name: '返回 导入分析' })).toHaveAttribute('href', '/imports');
    await expect(page.getByRole('link', { name: 'Session Detail' })).toHaveAttribute('href',
      new URL(detail + '?round=1&subagent=synthetic-alias&subagent_round=2', baseURL).href);
    await time(page, 0, 1000);
    await expect(page.getByText('有效区间 2', { exact: true })).toBeVisible();
    await expect(page.locator('.ea-activity button').first()).toContainText('500 ms');
    await ledger(page, 1, 2);
    await page.getByRole('combobox', { name: '聚类', exact: true }).selectOption('tool');
    await page.getByRole('combobox', { name: '字段', exact: true }).selectOption('TOOL_RESULT');
    await page.getByLabel('正文词').fill(same);
    await page.getByLabel('正文词').press('Enter');
    const hits = page.getByRole('button', { name: /^工具结果 · #1/ });
    await expect(hits).toHaveCount(2);
    const evidence = page.getByRole('button', { name: '回读精确工具结果与引用' });
    const positions = [], links = [];
    for (const index of [0, 1]) {
      await hits.nth(index).focus();
      await page.keyboard.press('Enter');
      await expect(page.getByRole('heading', { name: '选中项 · 关系与证据' })).toBeFocused();
      await evidence.scrollIntoViewIfNeeded();
      const scrollY = await page.evaluate(() => scrollY);
      await evidence.focus();
      await page.keyboard.press('Enter');
      await expect(page.getByText(same, { exact: true })).toBeVisible();
      positions.push(await page.getByText(/已回读独立结果/).textContent());
      links.push(await page.getByRole('link', { name: '当前证据深链（仅此本机快照）' }).getAttribute('href'));
      if (index === 0) {
        await page.getByRole('button', { name: '回读引用此结果的 Request #2' }).click();
        await expect(page.getByRole('heading', { name: '引用该结果的 Request（本地记录）' })).toBeVisible();
        await expect(page.getByText(same, { exact: true })).toBeVisible();
        await page.getByRole('button', { name: '返回分析位置' }).click();
        await expect(page.getByRole('button', { name: '回读引用此结果的 Request #2' })).toBeFocused();
      }
      await page.evaluate(() => history.back());
      await expect(evidence).toBeFocused();
      await expect.poll(() => page.evaluate(() => scrollY)).toBe(scrollY);
      await expect(hits.nth(index)).toHaveAttribute('aria-pressed', 'true');
      await expect(page.getByLabel('正文词')).toHaveValue(same);
      await expect(page.getByRole('combobox', { name: '聚类', exact: true })).toHaveValue('tool');
      await expect(page.getByLabel('结束调用（不含）')).toHaveValue('2');
      expect(page.url()).not.toContain(encodeURIComponent(same));
    }
    expect(positions[0]).not.toEqual(positions[1]);
    expect(links[0]).not.toEqual(links[1]);
    const reopened = await page.context().newPage();
    await reopened.goto(links[1]);
    await expect(reopened.getByText(positions[1], { exact: true })).toBeVisible();
    await reopened.close();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(1024);
    await page.screenshot({ path: info.outputPath('execution-analysis-1024.png'), fullPage: true });
  });
});

function longWindowRecords() {
  const records = Array.from({ length: 103 }, (_, n) => task('task-' + n, n * 10, n * 10 + 8));
  const groups = [100, 100, 100, 100, 100, 12, 1, 101];
  for (const [group, count] of groups.entries()) {
    for (let part = 0; part < count; part++) records.push(declare('synthetic-bulk-' + group + '-' + part));
    records.push(usage(group));
  }
  records.push(catalog('only-dropped', 102, index => index === 101), usage(8));
  records.push(catalog('never-advertised', 102, () => false), usage(9));
  records.push(catalog('mcp-exact', 100, () => true), usage(10));
  records.push(catalog('mcp-truncated', 101, () => true), usage(11));
  for (let i = 12; i < 125; i++) records.push(usage(i));
  return records;
}

for (const timing of ['before editing', 'between editing and applying', 'after applying']) {
  test(`call window preserves the draft when metadata arrives ${timing}`, async ({ page, request, baseURL }) => {
    await withImport(request, baseURL, longWindowRecords(), async detail => {
      const meta = '**/meta';
      const ledgerResponse = '**/evidence/ledger?**';
      const { promise: held, resolve: release } = Promise.withResolvers();
      await page.route(meta, async route => {
        await held;
        await route.continue();
      });
      const requests = [];
      page.on('request', request => {
        const url = new URL(request.url());
        if (url.pathname.endsWith('/evidence/ledger')) {
          requests.push([Number(url.searchParams.get('fromCall')), Number(url.searchParams.get('toCall'))]);
        }
      });
      const first = page.getByLabel('起始调用');
      const last = page.getByLabel('结束调用（不含）');
      const summary = page.locator('[data-ledger-summary]');

      async function finishMetadata(defaultWindow) {
        // 参与者请求在初始化决定是否加载默认调用窗之后发出。
        const participants = page.waitForRequest('**/collaboration?view=participants&**');
        release();
        await participants;
        if (defaultWindow) {
          await expect(summary).toContainText('当前窗来源导航已截断');
          await expect(summary).toContainText('可回读来源 512');
        }
      }

      try {
        await Promise.all([page.waitForRequest(meta), page.goto(detail + '/analysis')]);
        if (timing === 'before editing') {
          await finishMetadata(true);
          await expect(first).toHaveValue('1');
          await expect(last).toHaveValue('101');
        }
        await last.fill('2');
        if (timing === 'between editing and applying') await finishMetadata(true);
        const endBeforeClick = await last.inputValue();
        const response = page.waitForResponse(ledgerResponse);
        await page.getByRole('button', { name: '应用调用窗' }).click();
        const body = await (await response).json();
        if (timing === 'after applying') await finishMetadata(false);

        expect({ endBeforeClick, requests, links: body.sourceLinks.length, limited: body.sourceLinksLimited })
          .toEqual({
            endBeforeClick: '2',
            requests: timing === 'after applying' ? [[1, 2]] : [[1, 101], [1, 2]],
            links: 100,
            limited: false,
          });
        await expect(last).toHaveValue('2');
        await expect(summary).toContainText('当前窗未报告来源导航裁剪');
        await expect(summary).toContainText('可回读来源 100');
      } finally {
        release();
      }
    });
  });
}

test('long bounded timeline and ledger preserve versioned original positions; truncation differs from a complete empty window', async ({ page, request, baseURL }, info) => {
  await withImport(request, baseURL, longWindowRecords(), async detail => {
    await page.goto(detail + '/analysis');
    await time(page, 0, 1200);
    await expect(page.getByText('有效区间 103', { exact: true })).toBeVisible();
    await expect(page.locator('[data-time-view] svg rect')).toHaveCount(100);
    await page.getByRole('button', { name: '下一页活动 · 主会话' }).click();
    await expect(page.locator('[data-time-view] svg rect')).toHaveCount(103);
    await expect(page.getByText('有效区间 103', { exact: true })).toBeVisible();
    await page.getByRole('button', { name: /execution-time:105 ·/ }).click();
    await page.getByRole('button', { name: '后一窗', exact: true }).click();
    await expect(page.getByText('当前窗没有可展示的已观察活动。')).toBeVisible();
    await page.getByRole('button', { name: '回读原生时间证据 1' }).click();
    await expect(page.locator('[data-reader-body]')).toContainText('2026-12-01T10:00:01.020Z');
    await page.getByRole('button', { name: '返回分析位置' }).click();
    await expect(page.getByRole('button', { name: '回读原生时间证据 1' })).toBeFocused();

    const summary = page.locator('[data-ledger-summary]');
    const noLimit = '当前窗未报告来源导航裁剪';
    const limit = '当前窗来源导航已截断';
    for (const [from, to, count, limited] of [
      [1, 2, 100, false], [1, 7, 512, false], [1, 8, 512, true], [8, 9, 100, true],
      [9, 10, 0, true], [10, 11, 0, false], [11, 12, 100, false], [12, 13, 100, true]
    ]) {
      await ledger(page, from, to);
      await expect(summary).toContainText(limited ? limit : noLimit);
      await expect(summary).toContainText('可回读来源 ' + count);
    }
    await ledger(page, 8, 9);
    await expect(summary).toContainText('可回读来源 100');
    await page.getByRole('combobox', { name: '聚类', exact: true }).selectOption('tool');
    for (let i = 0; i < 3; i++) await page.getByRole('button', { name: '显示更多聚类项' }).click();
    const last = page.locator('[data-cluster-view]').getByRole('button', { name: /^#8 · 工具/ }).last();
    const selectedPosition = (await last.textContent()).split('片段 ')[1];
    await last.click();
    await ledger(page, 100, 101);
    await page.getByRole('button', { name: '后一批', exact: true }).click();
    await expect(page.getByLabel('起始调用')).toHaveValue('101');
    await expect(summary).toContainText('可回读来源 0');
    await page.getByRole('button', { name: '回读资源来源' }).click();
    await expect(page.locator('[data-reader-body]')).toContainText('片段 ' + selectedPosition);
    await page.getByRole('button', { name: '返回分析位置' }).click();
    await expect(page.getByRole('button', { name: '回读资源来源' })).toBeFocused();
    await page.screenshot({ path: info.outputPath('execution-analysis-long-window.png'), fullPage: true });
  });
});

const sessionsFilter = '/sessions?agent=claude_code&q=hifi-viz-session-001';
const analysisPath = '/sessions/claude_code/hifi-viz-session-001/analysis';

test('Sessions opens the independent view without discarding the legacy link or list filters', async ({ page }) => {
  await page.goto(sessionsFilter);
  const row = page.getByRole('row').filter({ hasText: 'hifi-viz-ses' });
  await expect(row.locator('[data-session-link]')).toHaveAttribute('href', /\/sessions\/claude_code\/hifi-viz-session-001\?/);
  await row.getByRole('link', { name: /^执行分析：/ }).click();
  await expect(page).toHaveURL(/hifi-viz-session-001\/analysis\?/);
  await expect(page.getByRole('heading', { name: '执行分析', exact: true })).toBeVisible();
  await page.getByRole('link', { name: '返回 Sessions' }).click();
  expect(new URL(page.url()).searchParams.get('q')).toBe('hifi-viz-session-001');
  expect(new URL(page.url()).searchParams.get('agent')).toBe('claude_code');
});

test('analysis returns to the filtered Sessions list before its script runs', async ({ page }) => {
  const script = '**/static/js/execution-analysis/main.js';
  let release;
  const held = new Promise(resolve => { release = resolve; });
  await page.route(script, async route => {
    await held;
    await route.abort().catch(() => {}); // 点击离开后，浏览器可能已取消该请求。
  });
  try {
    await Promise.all([
      page.waitForRequest(script),
      page.goto(analysisPath + '?back=' + encodeURIComponent(sessionsFilter), { waitUntil: 'commit' }),
    ]);
    const back = page.getByRole('link', { name: '返回 Sessions' });
    await expect(back).toBeVisible();
    expect(await back.getAttribute('href')).toBe(sessionsFilter);
    await back.click();
    await expect(page).toHaveURL(url => url.pathname + url.search === sessionsFilter);
  } finally {
    release();
  }
});

test('analysis falls back to Sessions when the return target is missing or invalid', async ({ page }) => {
  const back = page.getByRole('link', { name: '返回 Sessions' });
  for (const target of [null, 'https://example.invalid/sessions', '//example.invalid/sessions',
    '/sessions/other?q=synthetic', '/sessions?q=synthetic#fragment', '/sessions?q=%ZZ']) {
    await page.goto(analysisPath + (target === null ? '' : '?back=' + encodeURIComponent(target)));
    await expect(back, 'return target: ' + target).toHaveAttribute('href', '/sessions');
  }
  await back.click();
  await expect(page).toHaveURL(url => url.pathname === '/sessions' && !url.search && !url.hash);
});

test('two Agent lanes use equal scales and compare only API-verified intervals', async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const child = 'subagent:synthetic-clock-child';
  const activity = (scope, id, from, to, status = 'INTERVAL', reason = null) => ({
    activity: { activityId: id, ownerScope: scope, kind: 'task', origin: 'codex', level: scope === 'main' ? 0 : 1 },
    startMs: from == null ? null : zero + from, endMs: to == null ? null : zero + to,
    durationMs: to == null ? null : to - from, status, reason, sourcePaths: []
  });
  const left = activity('main', 'synthetic-left', 200, 600);
  const right = activity(child, 'synthetic-right', 350, 800);
  const unverified = activity(child, 'synthetic-unknown-clock', null, null, 'EXCLUDED', 'CLOCK_UNVERIFIED');
  const comparisons = [];
  await withImport(request, baseURL, [usage(1)], async detail => {
    await page.route('**/collaboration?**', async route => {
      if (new URL(route.request().url()).searchParams.get('view') === 'participants') {
        await route.fulfill({ json: { items: [{ key: child, included: true }], nextCursor: null } });
      } else {
        const known = { actor: 'main', actorIdentityReason: 'main_context', target: child,
          callId: 'synthetic-parent-call', toolId: 'synthetic-source', childIncluded: true, parentIssue: '' };
        await route.fulfill({ json: { items: [
          { ...known, kind: 'delegate', phase: 'declaration', reason: 'child_candidate_available', sourceLocator: 'synthetic:delegate' },
          { ...known, kind: 'delegate', phase: 'declaration', reason: 'child_candidate_available', sourceLocator: 'synthetic:uncollected', childIncluded: false },
          { ...known, kind: 'wait', phase: 'result_report', reason: 'explicit_report', sourceLocator: 'synthetic:completed', joinObservation: 'reported_target_completed' },
          { ...known, kind: 'wait', phase: 'result_report', reason: 'explicit_report', sourceLocator: 'synthetic:running' }
        ], nextCursor: null } });
      }
    });
    await page.route('**/evidence/timeline?**', async route => {
      const query = new URL(route.request().url()).searchParams;
      const scope = query.get('scope');
      const activities = scope === child ? [right, unverified] : [left];
      const counts = { valid: 1, omitted: scope === child ? { CLOCK_UNVERIFIED: 1 } : {} };
      const duration = activities[0].durationMs;
      const totals = { spanMs: duration, coverageMs: duration, activitySumMs: duration, uncoveredSpanMs: 0 };
      const data = { summary: { counts, totals, cohort: { window: { clock: 'recorded_utc' } } },
        distribution: { counts, shortestMs: scope === child ? 450 : 400, longestMs: scope === child ? 450 : 400 },
        activities, total: activities.length, nextCursor: null };
      if (query.has('second')) {
        comparisons.push(Object.fromEntries(query));
        const second = query.get('second') === right.activity.activityId ? right : unverified;
        data.comparisonEvidence = { first: left, second, commonWindow: true };
        data.comparison = second === right ? { overlapMs: 250, coverageMs: 600, activitySumMs: 850 } : null;
      }
      await route.fulfill({ json: data });
    });
    await page.goto(detail + '/analysis');
    await expect(page.getByRole('combobox', { name: '并列 Agent 道', exact: true }).locator('option').last()).toHaveAttribute('value', child);
    await page.getByRole('combobox', { name: '并列 Agent 道', exact: true }).selectOption(child);
    await time(page, 200, 800);
    await expect(page.locator('.ea-lane')).toHaveCount(2);
    await expect(page.locator('.ea-track svg rect')).toHaveCount(2);
    const tracks = await page.locator('.ea-track').evaluateAll(items => items.map(item => ({
      horizontal: item.getBoundingClientRect().x, width: item.getBoundingClientRect().width,
      barX: item.querySelector('rect')?.getAttribute('x')
    })));
    expect(tracks[0].horizontal).toBe(tracks[1].horizontal);
    expect(tracks[0].width).toBe(tracks[1].width);
    expect(tracks.map(track => track.barX)).toEqual(['0', '250', undefined]);
    const first = page.getByRole('button', { name: /synthetic-left/ });
    const add = page.getByRole('button', { name: '加入两段比较' });
    for (const second of [right, unverified]) {
      await first.click();
      await add.click();
      await page.getByRole('button', { name: new RegExp(second.activity.activityId) }).click();
      await add.click();
      const comparison = page.locator('[data-comparison]');
      if (second === right) {
        await expect(comparison).toContainText('重叠 250 ms · 并集 600 ms · 耗时和 850 ms');
        await page.getByRole('button', { name: '读取选中项的协作来源' }).click();
        const facts = page.locator('[data-selection]');
        await expect(facts).toContainText('明确委派记录');
        await expect(facts).toContainText('synthetic:delegate');
        await expect(facts).toContainText('等待工具报告本次目标完成');
        await expect(facts).toContainText('synthetic:completed');
        await expect(facts).not.toContainText('synthetic:running');
        await expect(facts).not.toContainText('synthetic:uncollected');
        await page.screenshot({ path: info.outputPath('execution-analysis-1360.png'), fullPage: true });
      } else {
        await expect(comparison).toContainText('不可比较');
        await expect(comparison).toContainText('第一端 · 原生任务 · 主会话 · 400 ms');
        await expect(comparison).toContainText('时钟不可核实');
        await expect(comparison).not.toContainText('重叠 250');
      }
    }
    expect(comparisons).toEqual([right, unverified].map(item => ({
      fromMs: String(zero + 200), toMs: String(zero + 800), scope: 'main',
      first: 'synthetic-left', secondScope: child, second: item.activity.activityId
    })));
  });
});

test('resource groups keep full-window percentiles across paging and reopen exact members without guessing time', async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1024, height: 860 });
  const items = [];
  for (let i = 1; i <= 23; i++) {
    const tool = 'synthetic-resource-' + i;
    const source = items.length + 3;
    const start = i <= 2 ? 10 : i * 20;
    items.push(event('response_item', { type: 'function_call', id: tool, call_id: tool, arguments: '{}',
      name: i === 22 ? 'mcp__other__lookup' : 'mcp__synthetic__lookup' }), usage(i),
    event('feipi_resource_interval_v1', { kind: 'mcp', operation: 'execute', resource_event: source,
      resource_fragment: 0, clock: i === 23 ? 'unverified' : 'recorded_utc',
      started_at: stamp(start), ...(i === 21 ? {} : { completed_at: stamp(start + i) }) }));
  }
  items.push(event('response_item', { type: 'message', role: 'developer',
    content: '<skill>\n<name>observed</name>\n<path>/synthetic/observed/SKILL.md</path>\nInstructions\n</skill>' }),
  usage(24));
  await withImport(request, baseURL, items, async detail => {
    await page.goto(detail + '/analysis');
    await time(page, 0, 1000);
    const select = page.getByRole('combobox', { name: '聚类', exact: true });
    await select.selectOption('mcp');
    const group = page.locator('[data-resource-group]');
    await expect(group).toContainText('有效区间 21');
    await page.locator('[data-cluster-view]').getByRole('button', { name: /^#1 · MCP/ }).first().click();
    await page.getByRole('button', { name: '查看此资源的时间分布' }).click();
    await expect(group).toContainText('所选具体资源');
    await expect(group).toContainText('P50 10 ms · P95 19 ms');
    await expect(group).toContainText('缺结束 1');
    await expect(group).toContainText('时钟不可核实 1');
    const summary = await group.getByText(/P50 10 ms/).innerText();
    const members = group.getByRole('button', { name: '回读组内成员与计时来源' });
    await expect(members).toHaveCount(20);
    await group.getByRole('button', { name: '下一页资源成员' }).click();
    await expect(members).toHaveCount(22);
    await expect(group.getByText(/P50 10 ms/)).toHaveText(summary);
    const picks = group.getByRole('button', { name: /^选择资源比较活动/ });
    await picks.nth(0).click();
    await picks.nth(1).click();
    await expect(group).toContainText('两项重叠 1 ms');
    await picks.nth(0).click();
    await picks.last().click();
    await expect(group).toContainText('两项不可比较');
    await members.first().click();
    await expect(page.locator('[data-reader-body]')).toContainText('资源事件 #3 · 采集事件 #5');
    await page.getByRole('button', { name: '返回分析位置' }).click();
    await expect(members.first()).toBeFocused();
    await page.screenshot({ path: info.outputPath('execution-analysis-resource-1024.png'), fullPage: true });
    await select.selectOption('skill');
    await expect(group).toContainText('当前组没有可信时长；未知不是 0');
  });
});

test('resource comparison retains the first endpoint across kinds, but not across time windows', async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1024, height: 860 });
  const mark = (kind, operation, resource_event, start, end) => event('feipi_resource_interval_v1', {
    kind, operation, resource_event, resource_fragment: 0, clock: 'recorded_utc',
    started_at: stamp(start), completed_at: stamp(end)
  });
  const mcp = event('response_item', { type: 'function_call', call_id: 'synthetic-t2',
    id: 'synthetic-t2', name: 'mcp__synthetic__lookup', arguments: '{}' });
  await withImport(request, baseURL, [
    event('response_item', { type: 'message', role: 'developer',
      content: '<skill>\n<name>timed</name>\n<path>/synthetic/timed/SKILL.md</path>\nInstructions\n</skill>' }),
    usage(1), mark('skill', 'activate', 3, 500, 1250),
    mcp, usage(2), mark('mcp', 'execute', 6, 700, 1700)
  ], async detail => {
    await page.goto(detail + '/analysis');
    await time(page, 0, 2750);
    const select = page.getByRole('combobox', { name: '聚类', exact: true });
    const group = page.locator('[data-resource-group]');
    const pick = group.getByRole('button', { name: /^选择资源比较活动/ });
    await select.selectOption('skill');
    await expect(group).toContainText('采集事件 #5 · 750 ms');
    await pick.focus();
    await page.keyboard.press('Enter');
    await expect(group).toContainText('已选第一项：Skill');
    await select.selectOption('mcp');
    await expect(group).toContainText('已选第一项：Skill');
    await pick.focus();
    await page.keyboard.press('Enter');
    await expect(group).toContainText('第一端 · Skill');
    await expect(group).toContainText('第二端 · MCP');
    await expect(group).toContainText('两项重叠 550 ms · 并集 1,200 ms · 耗时和 1,750 ms。重叠不等于等待。');
    await group.screenshot({ path: info.outputPath('execution-analysis-cross-resource-1024.png') });

    await pick.click();
    await expect(group).toContainText('已选第一项：MCP');
    await time(page, 900, 1600);
    await expect(group).not.toContainText('已选第一项');
    await expect(group).toContainText('采集事件 #8 · 700 ms');
    await pick.click();
    await group.getByRole('button', { name: '清除资源比较选择' }).click();
    await expect(group.getByRole('heading')).toBeFocused();
  });
});

test('resource and timeline share one comparison selection in both orders', async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1024, height: 860 });
  const tool = event('response_item', { type: 'function_call', call_id: 'synthetic-t2',
    id: 'synthetic-t2', name: 'mcp__synthetic__lookup', arguments: '{}' });
  const mark = event('feipi_resource_interval_v1', { kind: 'mcp', operation: 'execute',
    resource_event: 3, resource_fragment: 0, clock: 'recorded_utc',
    started_at: stamp(700), completed_at: stamp(1700) });
  const pairs = [];
  page.on('request', req => {
    const url = new URL(req.url());
    if (url.pathname.endsWith('/evidence/timeline') && url.searchParams.has('first')) {
      pairs.push(Object.fromEntries(url.searchParams));
    }
  });
  await withImport(request, baseURL, [tool, usage(1), mark, task('synthetic-a2', 1500, 2000)], async detail => {
    await page.goto(detail);
    await page.getByRole('link', { name: '执行分析', exact: true }).click();
    await expect(page.locator('[data-time-view] .ea-lane .ea-chips').first()).toBeVisible();
    await time(page, 0, 2750);
    const group = page.locator('[data-resource-group]');
    const timeline = page.locator('[data-comparison]');
    const resource = group.getByRole('button', { name: '选择资源比较活动 #5', exact: true });
    const taskRow = page.locator('[data-time-view]').getByRole('button', { name: /原生任务.*500 ms/ });
    const chooseTask = async () => {
      await taskRow.click();
      await page.getByRole('button', { name: '加入两段比较' }).click();
    };
    await page.getByRole('combobox', { name: '聚类', exact: true }).selectOption('mcp');
    await resource.focus();
    await page.keyboard.press('Enter');
    await expect(timeline).toContainText('已选第一项：MCP');
    await resource.click();
    await expect(timeline).toContainText('请选择不同的活动');
    expect(pairs).toHaveLength(0);

    const totals = '两项重叠 200 ms · 并集 1,300 ms · 耗时和 1,500 ms。重叠不等于等待。';
    await chooseTask();
    await expect(timeline).toContainText(totals);
    await expect(timeline).toContainText('第一端 · MCP · 主会话 · 1,000 ms');
    await expect(group.getByRole('status')).toHaveAttribute('aria-live', 'off');

    await chooseTask();
    await expect(group.getByRole('status')).toContainText('已选第一项：原生任务 · 主会话');
    await resource.click();
    await expect(group.getByRole('status')).toContainText(totals);
    await expect(group.getByRole('status')).toContainText('第二端 · MCP · 主会话 · 1,000 ms');
    await expect(timeline.getByRole('status')).toHaveAttribute('aria-live', 'off');
    await group.screenshot({ path: info.outputPath('execution-analysis-mixed-1024.png') });

    expect(pairs).toHaveLength(2);
    const ids = [pairs[0].first, pairs[0].second];
    expect(ids[0]).toMatch(/^execution-capture:/);
    expect(ids[1]).toMatch(/^execution-time:/);
    expect(pairs).toEqual([ids, ids.slice().reverse()].map(([first, second]) => ({
      fromMs: String(zero), toMs: String(zero + 2750), scope: 'main',
      first, secondScope: 'main', second
    })));

    await resource.click();
    await timeline.getByRole('button', { name: '清除比较选择' }).click();
    await expect(group.getByRole('status')).toBeEmpty();
    await resource.click();
    await time(page, 1600, 2100);
    await expect(group.getByRole('status')).toBeEmpty();
    await expect(timeline.getByRole('status')).toBeEmpty();
  });
});
