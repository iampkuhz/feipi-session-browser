import { test, expect } from '@playwright/test';

const project = 'test-hifi-project';
const day = '2026-04-24';
const modelA = 'synthetic-investigation-a';
const modelB = 'synthetic-investigation-b';

function criteria(model = modelA) {
  return new URLSearchParams({
    project, from: day, to: day, call_model: model, status: 'tool-failure', page_size: '1',
  });
}

test('调查按同一调用筛选，匹配会话只计一次并保留精确返回链接', async ({ page, request }) => {
  const filter = criteria();
  const summaryResponse = await request.get(`/api/sessions/summary?${filter}`);
  expect(summaryResponse.ok()).toBe(true);
  const summary = await summaryResponse.json();
  expect(summary.totalCount).toBe(2);
  expect(summary.projectCount).toBe(1);
  expect(summary.tokens.total).toBe(70);

  const byCall = new URLSearchParams({ project, call_model: modelB });
  const byLabel = new URLSearchParams({ project, model: modelB });
  const callCount = await request.get(`/api/sessions/summary?${byCall}`);
  const labelCount = await request.get(`/api/sessions/summary?${byLabel}`);
  expect((await callCount.json()).totalCount).toBe(2);
  expect((await labelCount.json()).totalCount).toBe(0);

  for (const params of [
    criteria(modelB),
    new URLSearchParams({ ...Object.fromEntries(criteria(modelB)), status: 'failed' }),
    new URLSearchParams({ ...Object.fromEntries(filter), from: '2026-04-25', to: '2026-04-25' }),
    new URLSearchParams({ ...Object.fromEntries(filter), project: 'synthetic-no-match' }),
  ]) {
    const response = await request.get(`/api/sessions/rows?${params}`);
    expect(response.ok()).toBe(true);
    const body = await response.json();
    expect(body.rows).toHaveLength(0);
    expect(body.pagination.totalItems).toBe(0);
    const aggregate = await request.get(`/api/sessions/summary?${params}`);
    expect((await aggregate.json()).totalCount).toBe(0);
  }

  const base = new URLSearchParams({ project, from: day, to: day, page_size: '1' });
  await page.goto(`/sessions?${base}`);
  await page.locator('#filter-call-model').selectOption(modelA);
  await expect(page).toHaveURL(url => url.searchParams.get('call_model') === modelA);
  await page.locator('#filter-status').selectOption('tool-failure');
  await expect(page).toHaveURL(url => url.searchParams.get('status') === 'tool-failure');
  await expect(page.locator('.active-filters__count')).toHaveText('2 matching sessions');
  const row = page.locator('.sessions-row');
  await expect(row).toHaveCount(1);
  await expect(row).toHaveAttribute('data-session-id', 'mock-session-039');
  await page.getByRole('button', { name: 'Next page' }).click();
  await expect(row).toHaveAttribute('data-session-id', 'mock-session-038');
  await expect(page.locator('.pagination')).toContainText('2 sessions');

  const detail = new URL(await row.locator('[data-session-link]').getAttribute('href'), page.url());
  const call = detail.searchParams.get('call');
  const tool = detail.searchParams.get('execution');
  expect(call).toBeTruthy();
  expect(tool).toBe('synthetic-investigation-38-a');
  await row.locator('[data-session-link]').click();
  const evidence = page.locator(`[data-tool-payload-pair][open][data-tool-id="${tool}"]`);
  await expect(evidence).toContainText('Synthetic investigation result 38-a');
  await expect(evidence).toContainText('/synthetic/38-a.txt');
  const round = new URL(page.url()).searchParams.get('round');
  const roundRow = page.locator(`[data-trace-round-row][data-round="${round}"]`);
  await roundRow.getByRole('button', { name: 'Request', exact: true }).click();
  const modal = page.locator('dialog[open]');
  await expect(modal).toContainText('Synthetic mock request 38');
  await expect(modal.locator('[data-request-trace="unavailable"]')).toBeVisible();
  await page.keyboard.press('Escape');
  await roundRow.getByRole('button', { name: 'Response', exact: true }).click();
  await expect(modal).toContainText('Synthetic investigation response 38-a');
  await page.keyboard.press('Escape');
  await page.getByRole('link', { name: '返回 Sessions', exact: true }).click();
  await expect(page).toHaveURL(url => [...filter].every(([key, value]) => url.searchParams.get(key) === value)
    && url.searchParams.get('page') === '2');
  await expect(row).toHaveAttribute('data-session-id', 'mock-session-038');
});
