const { test, expect } = require('@playwright/test');

test('single agent tool distribution uses published tool names and failure evidence', async ({ page }) => {
  const ready = page.waitForResponse(response => new URL(response.url()).pathname
    === '/api/dashboard/agents/claude-code/inspection');
  await page.goto('/dashboard?agent=claude-code');
  const response = await ready;
  expect(response.ok()).toBe(true);
  const data = await response.json();
  expect(data.artifactSessions).toBeGreaterThan(0);
  expect(data.artifactSessions).toBeLessThanOrEqual(data.sessions);
  expect(data.recordedTools).toBeGreaterThan(0);
  expect(data.tools.some(tool => tool.name === 'Bash' && tool.calls > 0)).toBe(true);
  expect(data.affectedSessions).toBeGreaterThan(0);
  expect(data.affectedSessions).toBeLessThanOrEqual(data.toolSessions);
  const chart = page.locator('[data-chart-card=tool-dist]');
  await expect(chart.getByRole('row').filter({ hasText: 'Bash' })).toBeVisible();
  await expect(chart.getByRole('status')).toContainText(`${data.artifactSessions} / ${data.sessions}`);
  const signals = page.getByRole('region', { name: 'Failure Signals' });
  await expect(signals.getByRole('status')).toContainText(`${data.affectedSessions} / ${data.toolSessions}`);
  const link = signals.getByRole('link');
  await expect(link).toHaveAttribute('href', /^\/sessions\/claude_code\/[^?]+\?trace_status=failed$/);
  await link.click();
  await expect(page.locator('[data-action=status-failed]')).toHaveClass(/is-active/);
  await expect(page.locator('[data-trace-round-row][data-status=failed]').first()).toBeVisible();
});

test('published scan with quarantine remains visible on Dashboard', async ({ page }) => {
  await page.route('**/api/scan-status', route => route.fulfill({ json: {
    status: 'success',
    errorCount: 0,
    quarantinedCount: 2,
    processedCount: 7,
    publishedProcessedCount: 5,
    publishedDataAvailable: true,
  } }));
  await page.goto('/dashboard');
  const banner = page.locator('[data-scan-status-banner]').getByRole('status');
  await expect(banner).toContainText('扫描覆盖不完整');
  await expect(banner).toContainText('本批发布 5 个会话，排除 2 个非 UTF-8 Codex 会话');
});
