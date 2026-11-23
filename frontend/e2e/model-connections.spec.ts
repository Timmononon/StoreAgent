import { expect, test } from '@playwright/test';

test('ordinary user can save, revisit and clear only their own model connection', async ({
  page,
}) => {
  let saved = { configured: false, base_url: '', model_name: '' };
  const evaluationRequests: string[] = [];
  await page.route('**/v1/capabilities', (route) =>
    route.fulfill({
      json: { schema_version: 1, catalog_hash: 'a'.repeat(64), skills: [], tools: [] },
    })
  );
  await page.route('**/auth/refresh', (route) =>
    route.fulfill({ json: { username: 'qa-user', role: 'user', access_token: 'fixture-token' } })
  );
  await page.route('**/v1/threads*', (route) => route.fulfill({ json: { threads: [] } }));
  await page.route('**/v1/models/evaluation/connection', (route) => {
    evaluationRequests.push(route.request().method());
    return route.fulfill({ status: 403 });
  });
  await page.route('**/v1/models/me/connection', (route) => {
    if (route.request().method() === 'PUT') {
      const data = route.request().postDataJSON();
      expect(data.api_key).toBe('ui-fixture');
      saved = { configured: true, model_name: data.model_name, base_url: data.base_url };
    } else if (route.request().method() === 'DELETE') {
      saved = { configured: false, base_url: '', model_name: '' };
    }
    return route.fulfill({ json: saved });
  });
  await page.goto('/');
  await page.getByRole('button', { name: '我的模型' }).click();
  await expect(page.getByText('当前使用平台默认配置')).toBeVisible();
  await expect(page.getByRole('button', { name: '模型中心' })).toHaveCount(0);
  await expect(page.getByText('评测裁判模型')).toHaveCount(0);
  await page.getByLabel('模型地址').fill('https://api.vendor.net/v1');
  await page.getByLabel('模型名称').fill('private-chat');
  await page.getByLabel('API Key').fill('ui-fixture');
  await page.getByRole('button', { name: '保存连接' }).click();
  await expect(page.getByText('已保存专用连接')).toBeVisible();
  await expect(page.getByLabel('API Key')).toHaveValue('');
  await page.reload();
  await page.getByRole('button', { name: '我的模型' }).click();
  await expect(page.getByLabel('模型名称')).toHaveValue('private-chat');
  await expect(page.getByLabel('API Key')).toHaveValue('');
  await page.getByRole('button', { name: '移除 Key 并恢复默认' }).click();
  await expect(page.getByText('当前使用平台默认配置')).toBeVisible();
  expect(evaluationRequests).toEqual([]);
});
