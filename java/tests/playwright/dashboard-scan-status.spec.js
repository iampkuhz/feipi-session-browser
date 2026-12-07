const { test, expect } = require('@playwright/test');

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
