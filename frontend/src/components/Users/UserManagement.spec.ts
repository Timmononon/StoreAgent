// @vitest-environment jsdom
import { createApp, nextTick } from 'vue';
import { afterEach, expect, it, vi } from 'vitest';
import UserManagement from './UserManagement.vue';

const { get, patch, post, put } = vi.hoisted(() => ({
  get: vi.fn(),
  patch: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
}));
vi.mock('@/utils/api', () => ({
  default: { get, patch, post, put },
  getPublicError: (cause: unknown) => cause,
}));
vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({ currentUser: { username: 'owner', role: 'admin' } }),
}));
afterEach(() => {
  document.body.replaceChildren();
  vi.resetAllMocks();
  vi.restoreAllMocks();
});

it('searches and edits the selected account by immutable ID', async () => {
  get.mockResolvedValue({
    data: { total: 1, users: [{ id: 19, username: 'reader', role: 'user', enabled: true }] },
  });
  patch.mockResolvedValue({ data: {} });
  const element = document.createElement('div');
  document.body.appendChild(element);
  const app = createApp(UserManagement);
  try {
    app.mount(element);
    await vi.waitFor(() => expect(element.querySelector('tbody th')?.textContent).toBe('reader'));
    const search = element.querySelector<HTMLInputElement>('input[type=search]')!;
    search.value = 'read';
    search.dispatchEvent(new Event('input'));
    element.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    await vi.waitFor(() =>
      expect(get).toHaveBeenLastCalledWith(
        '/v1/admin/users',
        expect.objectContaining({ params: { page: 0, size: 25, search: 'read' } })
      )
    );
    const dialog = element.querySelector('dialog')!;
    dialog.showModal = vi.fn();
    dialog.close = vi.fn();
    element.querySelector<HTMLButtonElement>('tbody button')!.click();
    await nextTick();
    const role = dialog.querySelector('select')!;
    role.value = 'admin';
    role.dispatchEvent(new Event('change'));
    dialog.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    await vi.waitFor(() =>
      expect(patch).toHaveBeenCalledWith('/v1/admin/users/19', { role: 'admin', enabled: true })
    );
  } finally {
    app.unmount();
    element.remove();
  }
});

async function manageAccounts() {
  get.mockResolvedValueOnce({
    data: {
      total: 2,
      users: [19, 21].map((id) => ({ id, username: 'reader-' + id, role: 'user', enabled: true })),
    },
  });
  const element = document.createElement('div');
  const app = createApp(UserManagement);
  document.body.appendChild(element);
  app.mount(element);
  await vi.waitFor(() => expect(element.querySelectorAll('tbody button')).toHaveLength(2));
  const dialog = element.querySelector('dialog')!;
  dialog.showModal = vi.fn();
  dialog.close = () => {
    dialog.dispatchEvent(new Event('close'));
  };
  const button = (text: string) =>
    Array.from(dialog.querySelectorAll('button')).find(
      (item) => item.textContent?.trim() === text
    )!;
  const open = async (row: number, panel: string) => {
    element.querySelectorAll<HTMLButtonElement>('tbody button')[row].click();
    await nextTick();
    button(panel).click();
    await nextTick();
  };
  return { app, dialog, button, open };
}

function setValue(input: HTMLInputElement | HTMLSelectElement, value: string) {
  input.value = value;
  input.dispatchEvent(new Event(input instanceof HTMLSelectElement ? 'change' : 'input'));
}

const auditPage = (actor: string, id: string, next: string | null) => ({
  data: {
    events: [
      {
        actor_id: 42,
        actor_username: actor,
        id,
        operation: 'account_changed',
        created_at: '2026-01-01T00:00:00Z',
      },
    ],
    next_cursor: next,
  },
});

it('filters by local time, actor and operation and keeps cursor paging tied to the submitted query', async () => {
  const { app, dialog, button, open } = await manageAccounts();
  try {
    get
      .mockResolvedValueOnce(auditPage('owner', '90', null))
      .mockResolvedValueOnce(auditPage('admin-A', '89', 'after-89'))
      .mockResolvedValueOnce(auditPage('admin-B', '88', null));
    await open(0, '操作记录');
    await vi.waitFor(() => expect(dialog.textContent).toContain('账号变更'));
    const actor = dialog.querySelector<HTMLInputElement>('input[type=number]')!;
    const [from, until] = dialog.querySelectorAll<HTMLInputElement>('input[type=datetime-local]');
    setValue(actor, '42');
    setValue(dialog.querySelector('select')!, 'account_changed');
    setValue(from, '2026-01-02T13:00');
    setValue(until, '2026-01-02T12:00');
    button('查询记录').click();
    await nextTick();
    expect(dialog.textContent).toContain('截止时间需晚于起始时间');
    expect(get).toHaveBeenCalledTimes(2);
    setValue(from, '2026-01-02T08:00');
    button('查询记录').click();
    await vi.waitFor(() => expect(dialog.textContent).toContain('admin-A'));
    setValue(actor, '55');
    button('加载更多记录').click();
    await vi.waitFor(() => expect(dialog.textContent).toContain('admin-B'));
    expect(dialog.textContent).toContain('admin-A');
    expect(dialog.textContent).not.toContain('owner');
    expect(get).toHaveBeenLastCalledWith(
      '/v1/admin/users/audit-events',
      expect.objectContaining({
        params: {
          target_id: 19,
          actor_id: 42,
          operation: 'account_changed',
          cursor: 'after-89',
          size: 25,
          from: new Date(from.value).toISOString(),
          until: new Date(until.value).toISOString(),
        },
      })
    );
  } finally {
    app.unmount();
  }
});

it('aborts the previous target and ignores its late audit events', async () => {
  const { app, dialog, open } = await manageAccounts();
  try {
    const late = Promise.withResolvers<ReturnType<typeof auditPage>>();
    get.mockReturnValueOnce(late.promise).mockResolvedValueOnce(auditPage('second', '21', null));
    await open(0, '操作记录');
    const firstRequest = get.mock.lastCall?.[1];
    dialog.close();
    await nextTick();
    await open(1, '操作记录');
    expect(firstRequest.signal.aborted).toBe(true);
    await vi.waitFor(() => expect(dialog.textContent).toContain('second'));
    late.resolve(auditPage('wrong-actor', '19', null));
    await late.promise;
    await nextTick();
    expect(dialog.textContent).not.toContain('wrong-actor');
    expect(get).toHaveBeenLastCalledWith(
      '/v1/admin/users/audit-events',
      expect.objectContaining({
        params: { target_id: 21, size: 25 },
      })
    );
  } finally {
    app.unmount();
  }
});

it('writes account limits with the current version and reloads after conflicts before resetting', async () => {
  const { app, dialog, open, button } = await manageAccounts();
  const values = { run_requests_per_minute: 12, uploads_per_hour: null, version: 1 };
  try {
    get
      .mockResolvedValueOnce({ data: values })
      .mockResolvedValueOnce({ data: { ...values, version: 2 } });
    put.mockRejectedValueOnce({ code: 'CONFLICT', message: 'conflict' }).mockResolvedValueOnce({
      data: { run_requests_per_minute: null, uploads_per_hour: null, version: 3 },
    });
    await open(0, '请求频率');
    await vi.waitFor(() => expect(dialog.querySelector('input')?.value).toBe('12'));
    const [runs, uploads] = dialog.querySelectorAll('input');
    setValue(runs, '3');
    setValue(uploads, '1001');
    await nextTick();
    button('保存频率').click();
    expect(put).not.toHaveBeenCalled();
    setValue(uploads, '8');
    button('保存频率').click();
    await vi.waitFor(() => expect(dialog.textContent).toContain('请重新加载'));
    expect(put).toHaveBeenLastCalledWith(
      '/v1/admin/users/19/limits',
      {
        run_requests_per_minute: 3,
        uploads_per_hour: 8,
        version: 1,
      },
      expect.any(Object)
    );
    expect(button('保存频率').disabled).toBe(true);
    button('重新加载').click();
    await vi.waitFor(() => expect(dialog.querySelector('input')?.value).toBe('12'));
    button('恢复默认值').click();
    await nextTick();
    button('保存频率').click();
    await vi.waitFor(() => expect(dialog.textContent).toContain('请求频率已保存'));
    expect(put).toHaveBeenLastCalledWith(
      '/v1/admin/users/19/limits',
      {
        run_requests_per_minute: null,
        uploads_per_hour: null,
        version: 2,
      },
      expect.any(Object)
    );
  } finally {
    app.unmount();
  }
});
