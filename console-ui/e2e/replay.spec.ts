import { expect, test } from '@playwright/test'

test('auction replay switches samples without calling the console API', async ({ page }) => {
  test.skip(!!process.env.E2E_BASE_URL, 'The backend serves the console, not the Pages entry.')
  const apiRequests: string[] = []
  await page.route('**/console-api/**', route => {
    apiRequests.push(route.request().url())
    return route.abort()
  })
  await page.goto('/replay/')
  const summary = page.locator('.summary')
  await expect(summary).toContainText('¥0.51')
  await expect(summary).toContainText('#900001')
  await page.getByRole('button', { name: /频控顺延/ }).click()
  await expect(page.getByText('频次超限', { exact: true })).toBeVisible()
  await expect(summary).toContainText('#900002')
  await expect(summary).toContainText('¥0.11')
  await page.getByRole('button', { name: /故障兜底/ }).click()
  await expect(summary).toContainText('兜底')
  await expect(summary).not.toContainText('¥')
  await page.getByRole('button', { name: /二价成交/ }).click()
  await expect(summary).toContainText('¥0.51')
  expect(apiRequests).toEqual([])
})
