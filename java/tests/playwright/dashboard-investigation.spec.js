const { test, expect } = require('@playwright/test');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { copyDistribution, resolveJavaEnvironment, waitForPublishedScan } = require('./start-java-fixture-server');
const { runTmpRoot } = require('./runtime-paths');

const scopedLink = (page, date) => page.locator(`[data-dashboard-bucket][data-from="${date}"] a`);
const resultRow = (page, session) => page.locator(`.sessions-row[data-session-id="${session}"]`);
const UTC_SESSION = 'synthetic-dashboard-utc';
const NO_DATE = 'synthetic-dashboard-no-date';
const CODEX_SESSION = '11111111-2222-4333-8444-555555555555';
const TOOL = 'synthetic-utc-failed';

function writeRecords(file, records) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, records.map(record => JSON.stringify({ synthetic: true, ...record })).join('\n') + '\n');
}

function user(text, timestamp) {
  return { type: 'user', timestamp, message: { role: 'user', content: text } };
}

function call(model, tool, timestamp) {
  return {
    type: 'assistant', timestamp,
    message: { id: `synthetic-message-${tool}`, role: 'assistant', model, stop_reason: 'tool_use',
      usage: { input_tokens: 10, cache_read_input_tokens: 0, cache_creation_input_tokens: 0, output_tokens: 2 },
      content: [{ type: 'text', text: `Synthetic response ${tool}` },
        { type: 'tool_use', id: tool, name: 'Read', input: { path: `/synthetic/${tool}.txt` } }] },
  };
}

function result(tool, failed, timestamp) {
  return user([{ type: 'tool_result', tool_use_id: tool, content: `Synthetic result ${tool}`, is_error: failed }], timestamp);
}

function createSources(home) {
  const root = path.join(home, '.claude');
  const project = 'synthetic-dashboard-project';
  writeRecords(path.join(root, 'projects', project, `${UTC_SESSION}.jsonl`), [
    user('Synthetic request across UTC midnight', '2026-05-30T23:50:00Z'),
    call('synthetic-healthy', 'synthetic-utc-start', '2026-05-30T23:58:00Z'),
    result('synthetic-utc-start', false, '2026-05-30T23:58:01Z'),
    call('synthetic-healthy', 'synthetic-utc-healthy', '2026-05-31T19:59:58-04:00'),
    result('synthetic-utc-healthy', false, '2026-05-31T19:59:59-04:00'),
    call('synthetic-failure', TOOL, '2026-05-31T20:00:00-04:00'),
    result(TOOL, true, '2026-05-31T20:00:01-04:00'),
    call('synthetic-healthy', 'synthetic-utc-no-result', '2026-06-02T00:00:00Z'),
  ]);
  writeRecords(path.join(root, 'projects', project, `${NO_DATE}.jsonl`), [
    user('Synthetic request without a clock'),
    call('synthetic-no-date', 'synthetic-undated-failure'),
    result('synthetic-undated-failure', true),
  ]);
  writeRecords(path.join(root, 'history.jsonl'), [UTC_SESSION, NO_DATE].map(sessionId => ({
    sessionId, project, display: sessionId, timestamp: Date.parse('2026-05-30T23:50:00Z'),
  })));
  const { executionSourceRecords } = require('../fixtures/generate-session-fixtures');
  const relocate = timestamp => timestamp.replace('2026-04-24', '2026-06-01');
  const codex = executionSourceRecords().map(record => ({
    ...record, timestamp: relocate(record.timestamp),
    payload: record.type === 'session_meta'
      ? { ...record.payload, timestamp: relocate(record.payload.timestamp) } : record.payload,
  }));
  writeRecords(path.join(home, '.codex', 'sessions', 'synthetic', `rollout-${CODEX_SESSION}.jsonl`), codex);
  writeRecords(path.join(home, '.codex', 'session_index.jsonl'), [
    { id: CODEX_SESSION, thread_name: 'Synthetic Dashboard Codex', updated_at: '2026-06-01T12:00:00Z' },
  ]);
}

async function withFixture(action) {
  fs.mkdirSync(runTmpRoot, { recursive: true });
  const directory = fs.mkdtempSync(path.join(runTmpRoot, 'dashboard-investigation-'));
  const home = path.join(directory, 'home');
  const indexDir = path.join(directory, 'index');
  try {
    createSources(home);
    const launch = copyDistribution(directory);
    const child = spawn(launch, ['serve', '--host', '127.0.0.1', '--port', '0'], {
      env: { ...process.env, ...resolveJavaEnvironment(), HOME: home, INDEX_DIR: indexDir,
        JAVA_OPTS: `"-Duser.home=${home}"`, APP_CLI_OPTS: '', JAVA_TOOL_OPTIONS: '',
        JDK_JAVA_OPTIONS: '', _JAVA_OPTIONS: '', SESSION_BROWSER_LOG_LEVEL: 'WARN' },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    const closed = new Promise(resolve => child.once('close', resolve));
    try {
      let logs = '';
      const url = await new Promise((resolve, reject) => {
        child.once('error', reject);
        child.once('exit', code => reject(new Error(`合成服务提前退出 ${code}\n${logs}`)));
        for (const stream of [child.stdout, child.stderr]) stream.on('data', chunk => {
          logs += chunk;
          const ready = logs.match(/serve 已就绪: (http:\/\/127\.0\.0\.1:\d+)/);
          if (ready) resolve(ready[1]);
        });
      });
      await waitForPublishedScan(url);
      await action({ base: url, indexDir });
    } finally {
      child.kill('SIGTERM');
      await closed;
    }
  } finally {
    fs.rmSync(directory, { recursive: true, force: true });
  }
}

async function openBucket(page, request, date, end, ids, agent = '') {
  const link = scopedLink(page, date);
  await expect(link).toHaveAccessibleName(new RegExp(`${ids.length} 个会话`));
  await link.press('Enter');
  await expect(page).toHaveURL(url => url.pathname === '/sessions'
    && url.searchParams.get('from') === date && url.searchParams.get('to') === end
    && (url.searchParams.get('agent') ?? '') === agent);
  const landing = new URL(page.url());
  const summary = await request.get(new URL(`/api/sessions/summary${landing.search}`, landing.origin).href);
  expect((await summary.json()).totalCount).toBe(ids.length);
  await expect(page.locator('.active-filters__count')).toHaveText(`${ids.length} matching sessions`);
  await expect(page.locator('.sessions-row')).toHaveCount(ids.length);
  for (const id of ids) await expect(resultRow(page, id)).toBeVisible();
}

test.use({ timezoneId: 'America/Los_Angeles' });

test('[UI-DASHBOARD-001][DATA-PRESENTER-002] 实际调用的 UTC 桶、故障入口和原文使用同一范围', async ({ page, request }, testInfo) => {
  test.setTimeout(60_000);
  await withFixture(async ({ base }) => {
    const requests = [];
    page.on('request', request => requests.push(new URL(request.url()).pathname));
    await page.goto(`${base}/?to=2026-06-01`);
    await expect(page.getByRole('heading', { name: 'Session Trend' })).toBeVisible();
    await expect(page.locator('[data-chart-card]')).toHaveCount(1);
    await expect(page.getByRole('heading', { name: /Prompt Activity|Efficiency|Model Mix|Tool Distribution/ })).toHaveCount(0);
    await expect(page.locator('.kpi-grid, .metric-card__secondary-row')).toHaveCount(0);
    await expect.poll(() => requests.includes('/api/scan-status')).toBe(true);
    expect(requests.filter(url => url.startsWith('/api/dashboard/') || url === '/static/js/dashboard.js')).toEqual([]);
    await expect(page.locator('[data-dashboard-investigate] strong')).toHaveText('2');
    await page.locator('[data-dashboard-failures]').click();
    await expect(page).toHaveURL(url => url.searchParams.get('status') === 'tool-failure'
      && !url.searchParams.has('agent'));
    await expect(page.locator('.sessions-row')).toHaveCount(2);
    await expect(resultRow(page, UTC_SESSION)).toBeVisible();
    await expect(resultRow(page, CODEX_SESSION)).toBeVisible();
    await page.goBack();
    for (const route of ['summary', 'trends/prompts', 'agents/efficiency', 'agents/claude-code/inspection']) {
      expect((await request.get(`${base}/api/dashboard/${route}`)).status()).toBe(404);
    }
    await expect(page.locator('[data-dashboard-bucket]')).toHaveCount(30);
    await expect(page.locator('[data-dashboard-bucket][data-from="2026-05-29"] a')).toHaveCount(0);
    await expect(page.locator('[data-dashboard-bucket][data-from="2026-05-29"]')).toHaveAttribute('data-count', '0');
    await openBucket(page, request, '2026-06-01', '2026-06-01', [UTC_SESSION, CODEX_SESSION]);
    const trendList = page.url();
    await resultRow(page, UTC_SESSION).locator('[data-session-link]').click();
    await expect(page).toHaveURL(url => url.searchParams.has('call') && url.searchParams.has('round'));
    await page.getByRole('link', { name: '返回 Sessions', exact: true }).click();
    await expect(page).toHaveURL(trendList);
    await page.goto(`${base}/?to=2026-06-01`);
    await openBucket(page, request, '2026-05-31', '2026-05-31', [UTC_SESSION]);
    await page.goBack();
    await page.getByLabel('Range', { exact: true }).selectOption('week');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    await expect(page.locator('[data-dashboard-bucket]')).toHaveCount(20);
    await openBucket(page, request, '2026-05-25', '2026-05-31', [UTC_SESSION]);
    await page.goBack();
    await page.getByLabel('Range', { exact: true }).selectOption('month');
    await page.getByLabel('Agent', { exact: true }).selectOption('claude-code');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    await expect(page.locator('[data-dashboard-bucket]')).toHaveCount(12);
    await openBucket(page, request, '2026-06-01', '2026-06-01', [UTC_SESSION], 'claude_code');
    await page.goBack();
    await expect(page.locator('[data-dashboard-investigate] strong')).toHaveText('1');
    await page.locator('[data-dashboard-failures]').click();
    const filtered = page.url();
    expect(new URL(filtered).searchParams.get('status')).toBe('tool-failure');
    await expect(page.locator('.sessions-row')).toHaveCount(1);
    const row = resultRow(page, UTC_SESSION);
    const detailUrl = new URL(await row.locator('[data-session-link]').getAttribute('href'), filtered);
    expect(detailUrl.searchParams.get('execution')).toBe(TOOL);
    expect(detailUrl.searchParams.get('call')).toBeTruthy();
    await row.locator('[data-session-link]').click();
    await expect(page.locator(`[data-tool-payload-pair][open][data-tool-id="${TOOL}"]`)).toContainText(`Synthetic result ${TOOL}`);
    const round = new URL(page.url()).searchParams.get('round');
    const roundRow = page.locator(`[data-trace-round-row][data-round="${round}"]`);
    await roundRow.getByRole('button', { name: 'Request', exact: true }).click();
    await expect(page.locator('dialog[open] [data-request-trace="unavailable"]')).toBeVisible();
    await page.keyboard.press('Escape');
    await roundRow.getByRole('button', { name: 'Response', exact: true }).click();
    await expect(page.locator('dialog[open]')).toContainText(`Synthetic response ${TOOL}`);
    await page.keyboard.press('Escape');
    await page.getByRole('link', { name: '返回 Sessions', exact: true }).click();
    await expect(page).toHaveURL(filtered);

    const undated = await request.get(`${base}/api/sessions/rows?agent=claude_code&status=tool-failure`);
    expect((await undated.json()).rows.map(item => item.sessionId).sort()).toEqual([NO_DATE, UTC_SESSION].sort());
    await page.goto(`${base}/dashboard?agent=claude-code&to=2026-05-31`);
    await expect(page.locator('[data-dashboard-investigate]')).toContainText('执行结果可能缺失');
    await expect(page.locator('[data-dashboard-failures]')).toHaveCount(0);
    await page.setViewportSize({ width: 375, height: 812 });
    await page.getByLabel('Through (UTC)').fill('2026-06-02');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    await expect(scopedLink(page, '2026-06-02')).toBeInViewport();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
    await testInfo.attach('dashboard-mobile', { body: await page.screenshot(), contentType: 'image/png' });
    await page.getByLabel('Agent', { exact: true }).selectOption('qoder');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    await expect(page.getByText('此范围内没有带日期的调用记录。')).toBeVisible();
    await expect(page.locator('[data-dashboard-bucket], [data-dashboard-failures]')).toHaveCount(0);
  });
});

test('[UI-DASHBOARD-001] 首页计数查询失败返回错误页，恢复后可在同范围下钻', async ({ page, request }) => {
  test.setTimeout(60_000);
  await withFixture(async ({ base, indexDir }) => {
    const day = '2026-06-01';
    const homeUrl = `${base}/?agent=claude-code&grain=day&to=${day}`;
    const db = new DatabaseSync(path.join(indexDir, 'index.sqlite'));
    try {
      db.exec('ALTER TABLE session_calls RENAME TO synthetic_unavailable_session_calls');
      try {
        const failed = await page.goto(homeUrl);
        expect(failed.status()).toBe(500);
        await expect(page.getByRole('alert')).toContainText('查询 Dashboard 数据失败');
        await expect(page.getByRole('heading', { name: 'Session Trend' })).toHaveCount(0);
        await expect(page.locator('[data-dashboard-bucket], [data-dashboard-investigate]')).toHaveCount(0);
      } finally {
        db.exec('ALTER TABLE synthetic_unavailable_session_calls RENAME TO session_calls');
      }
    } finally {
      db.close();
    }

    const recovered = await page.reload();
    expect(recovered.status()).toBe(200);
    await expect(page).toHaveURL(homeUrl);
    await expect(page.getByRole('heading', { name: 'Session Trend' })).toBeVisible();
    await expect(page.locator('[data-dashboard-investigate] strong')).toHaveText('1');
    await openBucket(page, request, day, day, [UTC_SESSION], 'claude_code');
    await page.goBack();

    await page.getByRole('link', { name: '排查工具失败', exact: true }).click();
    await expect(page).toHaveURL(url => url.pathname === '/sessions'
      && url.searchParams.get('agent') === 'claude_code' && url.searchParams.get('status') === 'tool-failure'
      && url.searchParams.get('from') === '2026-05-03' && url.searchParams.get('to') === day);
    await expect(page.locator('.sessions-row')).toHaveCount(1);
    await resultRow(page, UTC_SESSION).locator('[data-session-link]').click();
    await expect(page.locator(`[data-tool-payload-pair][open][data-tool-id="${TOOL}"]`))
      .toContainText(`Synthetic result ${TOOL}`);
  });
});
