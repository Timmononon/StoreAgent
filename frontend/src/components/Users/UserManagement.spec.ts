// @vitest-environment jsdom
import { createApp, nextTick } from 'vue';
import { afterEach, expect, it, vi } from 'vitest';
import UserManagement from './UserManagement.vue';

const { get, patch, post } = vi.hoisted(() => ({ get: vi.fn(), patch: vi.fn(), post: vi.fn() }));
vi.mock('@/utils/api', () => ({
  default: { get, patch, post },
  getPublicError: () => ({ message: '失败' }),
}));
vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({ currentUser: { username: 'owner', role: 'admin' } }),
}));
afterEach(() => vi.restoreAllMocks());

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
