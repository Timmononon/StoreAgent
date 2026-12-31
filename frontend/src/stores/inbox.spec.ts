import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { useInboxStore, type NotificationItem } from './inbox';

const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('@/utils/api', async () => {
  const actual = await vi.importActual<typeof import('@/utils/api')>('@/utils/api');
  return { ...actual, default: { get, post } };
});

function item(seed: string): NotificationItem {
  return {
    id: 'evt_' + seed.repeat(32),
    type: 'document.published',
    document_id: 'doc-' + seed,
    version_id: 'version-' + seed,
    occurred_at: '2026-10-01T12:00:00Z',
    read_at: null,
  };
}
const page = (id: string, unread: number, next: string | null = null) => ({
  data: { enabled: true, unread, items: [item(id)], next_cursor: next },
});

describe('personal inbox', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
  });

  it('uses a badge-only request, pages by cursor and updates only after the mark-read acknowledgement', async () => {
    const inbox = useInboxStore();
    get
      .mockResolvedValueOnce(page('1', 2))
      .mockResolvedValueOnce(page('1', 2, 'after-1'))
      .mockResolvedValueOnce(page('2', 2));
    await inbox.load('badge');
    expect(inbox.unread).toBe(2);
    expect(inbox.page).toBeNull();
    await inbox.load();
    await inbox.load('more');
    expect(inbox.page?.items.map((i) => i.id)).toEqual([item('1').id, item('2').id]);
    expect(get).toHaveBeenLastCalledWith(
      '/v1/me/notifications',
      expect.objectContaining({
        params: { size: 20, cursor: 'after-1' },
      })
    );
    const first = inbox.page!.items[0];
    const readAt = '2026-10-01T13:01:00Z';
    const acknowledgement = Promise.withResolvers<{ data: { id: string; read_at: string } }>();
    post.mockReturnValueOnce(acknowledgement.promise);
    const reading = inbox.markRead(first);
    await inbox.markRead(first);
    expect(first.read_at).toBeNull();
    expect(inbox.unread).toBe(2);
    acknowledgement.resolve({ data: { id: first.id, read_at: readAt } });
    await reading;
    expect(first.read_at).toBe(readAt);
    expect(inbox.unread).toBe(1);
    await inbox.markRead(first);
    expect(post).toHaveBeenCalledOnce();
    expect(post).toHaveBeenCalledWith(
      '/v1/me/notifications/' + first.id + '/read',
      {},
      expect.any(Object)
    );
  });

  it('keeps unread counts on a denied update and ignores a late result after sign-out', async () => {
    const inbox = useInboxStore();
    get.mockResolvedValueOnce(page('1', 1)).mockResolvedValueOnce(page('2', 3));
    await inbox.load();
    const old = inbox.page!.items[0];
    post.mockRejectedValueOnce({ response: { status: 404 } });
    await inbox.markRead(old);
    expect(inbox.reading.error?.code).toBe('NOT_FOUND');
    expect(old.read_at).toBeNull();
    expect(inbox.unread).toBe(1);
    const late = Promise.withResolvers<{ data: { id: string; read_at: string } }>();
    post.mockReturnValueOnce(late.promise);
    const pending = inbox.markRead(old);
    inbox.reset();
    expect(post.mock.lastCall?.[2].signal.aborted).toBe(true);
    await inbox.load();
    late.resolve({ data: { id: old.id, read_at: '2026-10-01T13:00:00Z' } });
    await pending;
    expect(inbox.unread).toBe(3);
    expect(inbox.page?.items).toEqual([item('2')]);
  });

  it('ignores delayed pages across account changes', async () => {
    const inbox = useInboxStore();
    const late = Promise.withResolvers<ReturnType<typeof page>>();
    get.mockReturnValueOnce(late.promise).mockResolvedValueOnce(page('2', 4));
    const pending = inbox.load();
    inbox.reset();
    expect(get.mock.lastCall?.[1].signal.aborted).toBe(true);
    await inbox.load();
    late.resolve(page('1', 1));
    await pending;
    expect(inbox.unread).toBe(4);
    expect(inbox.page?.items).toEqual([item('2')]);
  });
});
