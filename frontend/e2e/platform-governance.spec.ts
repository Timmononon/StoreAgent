import { test, expect, type Page } from './fixtures';

async function account(page: Page, role: 'user' | 'admin' = 'user') {
  await page.route('**/auth/refresh', (route) =>
    route.fulfill({
      json: { access_token: 'mock-login', username: 'reader', role },
    })
  );
  await page.route('**/v1/capabilities', (route) =>
    route.fulfill({
      json: { schema_version: 1, catalog_hash: 'a'.repeat(64), skills: [], tools: [] },
    })
  );
  await page.route('**/v1/threads', (route) =>
    route.fulfill({
      json:
        route.request().method() === 'POST'
          ? {
              thread_id: 'thread_gate',
              title: '测试问答',
              message_count: 0,
              version: 0,
              thread_status: 'active',
              active_run_id: null,
              active_run_status: null,
              created_at: '2026-12-28T01:00:00Z',
              updated_at: '2026-12-28T01:00:00Z',
            }
          : { threads: [] },
    })
  );
  await page.route('**/documents', (route) => route.fulfill({ json: { documents: [] } }));
  await page.route('**/documents/*/jobs', (route) => route.fulfill({ json: [] }));
}

function rateHeaders(limit: number, remaining: number, seconds: number) {
  return {
    'RateLimit-Limit': String(limit),
    'RateLimit-Remaining': String(remaining),
    'RateLimit-Reset': String(Math.floor(Date.now() / 1000) + seconds),
  };
}

test('users can correct a rejected draft and see independent question and upload windows', async ({
  page,
}) => {
  await account(page);
  const submitted: string[] = [];
  await page.route('**/v1/threads/*/runs/stream', (route) => {
    submitted.push(route.request().postDataJSON().message);
    if (submitted.length === 1)
      return route.fulfill({
        status: 429,
        headers: { ...rateHeaders(3, 0, 56), 'Retry-After': '56' },
        json: { error: { code: 'RATE_LIMITED', retryable: true } },
      });
    if (submitted.length === 2)
      return route.fulfill({
        status: 503,
        headers: { 'Retry-After': '30' },
        json: { error: { code: 'CAPACITY_EXCEEDED', retryable: true } },
      });
    const body = [
      ['run.created', { status: 'queued', user_message_id: 101, assistant_message_id: 102 }],
      ['run.started', {}],
      ['message.completed', { content: '这是受理后的回答。', status: 'completed' }],
      ['run.completed', {}],
    ]
      .map(
        ([type, data], index) =>
          'data: ' +
          JSON.stringify({
            schema_version: 1,
            event_id: 'evt_' + index,
            sequence: index + 1,
            run_id: 'run_gate',
            thread_id: 'thread_gate',
            type,
            timestamp: '2026-12-28T01:04:00Z',
            data,
          }) +
          '\n\n'
      )
      .join('');
    return route.fulfill({
      status: 200,
      contentType: 'text/event-stream',
      body,
      headers: { ...rateHeaders(6, 2, 56), 'X-Run-ID': 'run_gate', 'X-Thread-Version': '2' },
    });
  });
  await page.route('**/documents/upload/async', (route) =>
    route.fulfill({
      status: 429,
      headers: { ...rateHeaders(10, 0, 1200), 'Retry-After': '1200' },
      json: { error: { code: 'RATE_LIMITED', retryable: true } },
    })
  );
  await page.goto('/');
  const input = page.getByPlaceholder(/向知识助手提问/);
  const send = page.getByRole('button', { name: '发送消息' });
  await input.fill('先尝试提问');
  await send.click();
  await expect(page.getByText(/提问过于频繁.*后可重试/)).toBeVisible();
  await expect(page.getByText(/提问剩余 0\/3 次/)).toBeVisible();
  await expect(input).toBeEditable();
  await expect(input).toHaveValue('先尝试提问');
  await input.fill('修改后提问');
  await send.click();
  await expect(page.getByText(/服务繁忙.*后可重试/)).toBeVisible();
  await expect(input).toHaveValue('修改后提问');
  await send.click();
  await expect(page.getByText('这是受理后的回答。')).toBeVisible();
  await expect(page.getByText(/提问剩余 2\/6 次.*重置/)).toBeVisible();
  expect(submitted).toEqual(['先尝试提问', '修改后提问', '修改后提问']);

  await page.getByRole('button', { name: '我的知识库' }).click();
  await page.locator('input[type=file]').setInputFiles({
    name: 'fixture.pdf',
    mimeType: 'application/pdf',
    buffer: Buffer.from('fixture'),
  });
  await page.getByRole('button', { name: '开始上传' }).click();
  await expect(page.getByText(/上传过于频繁.*后可重试/)).toBeVisible();
  await expect(page.getByText(/上传剩余 0\/10 次/)).toBeVisible();
  await expect(page.getByRole('button', { name: '开始上传' })).toBeEnabled();
  await page.getByRole('button', { name: '智能对话' }).click();
  await expect(page.getByText(/提问剩余 2\/6 次/)).toBeVisible();
});

test('notifications use authenticated catalog data and display only covered usage days', async ({
  page,
}) => {
  await account(page);
  const event = 'evt_' + 'a'.repeat(32);
  const archived = 'evt_' + 'b'.repeat(32);
  const writes: string[] = [];
  await page.route('**/v1/me/notifications?*', (route) => {
    const older = new URL(route.request().url()).searchParams.get('cursor') === 'older';
    const id = older ? archived : event;
    return route.fulfill({
      json: {
        enabled: true,
        unread: writes.length ? 0 : 1,
        next_cursor: older ? null : 'older',
        items: [
          {
            id,
            type: older ? 'document.failed' : 'document.published',
            document_id: older ? 'removed-document' : 'doc-current',
            version_id: 'v1',
            occurred_at: '2026-12-30T18:24:14Z',
            read_at: older || writes.length ? '2026-12-30T18:40:00Z' : null,
          },
        ],
      },
    });
  });
  await page.route('**/v1/me/notifications/*/read', (route) => {
    expect(route.request().method()).toBe('POST');
    expect(route.request().headers().authorization).toBe('Bearer mock-login');
    writes.push(new URL(route.request().url()).pathname);
    return route.fulfill({ json: { id: event, read_at: '2026-12-30T18:40:00Z' } });
  });
  const periods: string[] = [];
  await page.route('**/v1/me/usage?*', (route) => {
    const days = new URL(route.request().url()).searchParams.get('days');
    periods.push(days ?? '');
    return route.fulfill({
      json: {
        enabled: true,
        started_on: '2026-12-30',
        updated_at: '2026-12-30T19:24:14Z',
        days: [
          { date: '2026-12-31', completed: 2, failed: 1, cancelled: 0 },
          { date: '2026-12-30', completed: 1, failed: 0, cancelled: 1 },
          { date: '2026-12-29', completed: 0, failed: 0, cancelled: 0 },
        ],
      },
    });
  });
  let checks = 0;
  await page.route('**/documents', (route) => {
    expect(route.request().headers().authorization).toBe('Bearer mock-login');
    checks++;
    return route.fulfill({
      json: {
        documents: [
          {
            document_id: 'doc-current',
            filename: '我的资料.pdf',
            file_type: 'PDF',
            chunk_count: 3,
            current_version_id: 'v2',
            status: 'ready',
          },
          {
            document_id: 'other',
            filename: '另一份同名资料.pdf',
            file_type: 'PDF',
            chunk_count: 4,
            current_version_id: 'v1',
            status: 'ready',
          },
        ],
      },
    });
  });
  await page.goto('/');
  const inbox = page.getByRole('button', { name: '消息与用量' });
  await expect(inbox).toContainText('1');
  await expect(page.getByRole('button', { name: '运行状态' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '用户管理' })).toHaveCount(0);
  await inbox.click();
  await expect(page.getByText('我的资料.pdf')).toBeVisible();
  await expect(page.getByText('5 次', { exact: true })).toBeVisible();
  await expect(page.getByText('2026-12-29')).toHaveCount(0);
  await expect(page.getByText(/首次记录之前的日期没有统计数据/)).toBeVisible();
  await page.getByLabel('统计周期').selectOption('30');
  await expect.poll(() => periods).toEqual(['7', '30']);
  await page.getByRole('button', { name: '标为已读' }).click();
  await expect(page.getByText('0 条未读')).toBeVisible();
  await page.getByRole('button', { name: '查看文档' }).click();
  await expect(page.getByText(/版本已变更/)).toBeVisible();
  await expect(page.getByText('我的资料.pdf')).toBeVisible();
  await expect(page.getByText('另一份同名资料.pdf')).toHaveCount(0);
  expect(checks).toBe(2);
  await inbox.click();
  await page.getByRole('button', { name: '加载更多通知' }).click();
  const failed = page.getByRole('listitem').filter({ hasText: '文档索引失败' });
  await failed.getByRole('button', { name: '查看文档' }).click();
  await expect(page.getByText('文档已删除或当前账号无权访问。')).toBeVisible();
  await expect(page.getByText('我的资料.pdf')).toHaveCount(0);
  expect(writes).toEqual(['/v1/me/notifications/' + event + '/read']);
});

test('administrator edits frequency, filters events and isolates probe failures', async ({
  page,
}) => {
  await account(page, 'admin');
  await page.route('**/v1/admin/users?*', (route) =>
    route.fulfill({
      json: { total: 1, users: [{ id: 37, username: '林同学', role: 'user', enabled: true }] },
    })
  );
  let policy: {
    run_requests_per_minute: number | null;
    uploads_per_hour: number | null;
    version: number;
  } = {
    run_requests_per_minute: null,
    uploads_per_hour: null,
    version: 0,
  };
  await page.route('**/v1/admin/users/37/limits', (route) => {
    if (route.request().method() === 'PUT') {
      const next = route.request().postDataJSON();
      expect(next.version).toBe(policy.version);
      policy = { ...next, version: policy.version + 1 };
    }
    return route.fulfill({ json: policy });
  });
  const queries: URLSearchParams[] = [];
  await page.route('**/v1/admin/users/audit-events?*', (route) => {
    const query = new URL(route.request().url()).searchParams;
    queries.push(query);
    return route.fulfill({
      json: {
        events: [
          {
            id: '9007199254740994',
            actor_id: 17,
            actor_username: 'test-operator',
            target_id: 37,
            target_username: '林同学',
            operation: 'limits_reset',
            created_at: '2026-12-28T01:02:03Z',
          },
        ],
        next_cursor: null,
      },
    });
  });
  let probes = 0;
  await page.route('**/v1/admin/operations/overview', (route) => {
    probes++;
    if (probes > 1)
      return route.fulfill({
        status: 503,
        json: { error: { code: 'STORAGE_UNAVAILABLE', message: '检查失败' } },
      });
    return route.fulfill({
      json: {
        checked_at: '2026-12-31T11:20:00Z',
        rerank_enabled: true,
        services: [
          { name: 'engine', status: 'up', latency_ms: 14, reason: null },
          { name: 'gateway', status: 'up', latency_ms: 0, reason: null },
          { name: 'reranker', status: 'down', latency_ms: 500, reason: '连接超时' },
          { name: 'indexing_worker', status: 'unknown', latency_ms: null, reason: '尚无心跳' },
          { name: 'mysql', status: 'up', latency_ms: 3, reason: null },
          { name: 'redis', status: 'up', latency_ms: 2, reason: null },
        ],
        capacities: [
          { kind: 'run_create', active: 2, limit: 20, rejected: 0 },
          { kind: 'run_reconnect', active: 0, limit: 10, rejected: 0 },
          { kind: 'upload', active: 3, limit: 3, rejected: 14 },
        ],
      },
    });
  });
  await page.goto('/');
  await page.getByRole('button', { name: '用户管理' }).click();
  await page.getByRole('button', { name: '管理', exact: true }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('button', { name: '请求频率' }).click();
  await dialog.getByLabel('每分钟提问次数').fill('3');
  await dialog.getByLabel('每小时上传次数').fill('7');
  await dialog.getByRole('button', { name: '保存频率' }).click();
  await expect(dialog.getByText('请求频率已保存。')).toBeVisible();
  expect(policy).toEqual({ run_requests_per_minute: 3, uploads_per_hour: 7, version: 1 });
  await dialog.getByRole('button', { name: '恢复默认值' }).click();
  await dialog.getByRole('button', { name: '保存频率' }).click();
  await expect(dialog.getByText('请求频率已保存。')).toBeVisible();
  expect(policy).toEqual({ run_requests_per_minute: null, uploads_per_hour: null, version: 2 });
  await dialog.getByRole('button', { name: '操作记录' }).click();
  await expect(dialog.getByText(/test-operator/)).toBeVisible();
  await dialog.getByLabel('操作者 ID').fill('17');
  await dialog.getByLabel('操作类型').selectOption('limits_reset');
  await dialog.getByRole('button', { name: '查询记录' }).click();
  await expect.poll(() => queries.length).toBe(2);
  expect(Object.fromEntries(queries[1])).toMatchObject({
    target_id: '37',
    actor_id: '17',
    operation: 'limits_reset',
  });
  await dialog.getByRole('button', { name: '关闭' }).click();

  await page.getByRole('button', { name: '运行状态' }).click();
  await expect(page.getByText('引擎已开启重排')).toBeVisible();
  await expect(page.getByRole('listitem').filter({ hasText: 'GPU 重排' })).toContainText('不可用');
  await expect(page.getByText('已拒绝 14 次')).toBeVisible();
  await expect(page.getByText('尚无心跳')).toBeVisible();
  await page.getByRole('button', { name: '刷新状态' }).click();
  await expect(page.getByRole('alert')).toContainText('未能获取运行状态');
  await expect(page.getByText('引擎已开启重排')).toHaveCount(0);
});
