import { defineStore } from 'pinia';
import { ref } from 'vue';
import api from '@/utils/api';
import { useScopedRequest } from './scopedRequest';

export interface NotificationItem {
  id: string;
  type: 'document.published' | 'document.failed';
  document_id: string;
  version_id: string;
  occurred_at: string;
  read_at: string | null;
}

interface InboxPage {
  enabled: boolean;
  unread: number;
  items: NotificationItem[];
  next_cursor: string | null;
}

const endpoint = '/v1/me/notifications';

export const useInboxStore = defineStore('inbox', () => {
  const loading = useScopedRequest();
  const reading = useScopedRequest();
  const unread = ref<number | null>(null);
  const page = ref<Omit<InboxPage, 'unread'> | null>(null);

  function reset() {
    loading.cancel();
    reading.cancel();
    unread.value = null;
    page.value = null;
  }

  // Load only the unread count on sign-in. Opening the page always requests a fresh first page.
  function load(mode: 'badge' | 'first' | 'more' = 'first') {
    if (reading.pending) return;
    const cursor = mode === 'more' ? page.value?.next_cursor : null;
    if (mode === 'more' && !cursor) return;
    reading.cancel();
    return loading.run(
      (signal) =>
        api.get<InboxPage>(endpoint, {
          signal,
          params: { size: mode === 'badge' ? 1 : 20, ...(cursor ? { cursor } : {}) },
        }),
      ({ data }) => {
        if (
          !Number.isSafeInteger(data.unread) ||
          data.unread < 0 ||
          !Array.isArray(data.items) ||
          data.items.some(
            (item) =>
              !/^evt_[0-9a-f]{32}$/.test(item.id) ||
              !['document.failed', 'document.published'].includes(item.type) ||
              !item.document_id ||
              !item.version_id
          )
        ) {
          throw { code: 'INVALID_REQUEST', retryable: false };
        }
        unread.value = data.unread;
        if (mode === 'badge') return;
        page.value = {
          enabled: data.enabled,
          items: cursor && page.value ? [...page.value.items, ...data.items] : data.items,
          next_cursor: data.next_cursor,
        };
      }
    );
  }

  function markRead(item: NotificationItem) {
    if (
      item.read_at ||
      loading.pending ||
      reading.pending ||
      !page.value?.items.some((i) => i.id === item.id)
    )
      return;
    return reading.run(
      (signal) =>
        api.post<{ id: string; read_at: string }>(
          endpoint + '/' + encodeURIComponent(item.id) + '/read',
          {},
          { signal }
        ),
      ({ data }) => {
        const current = page.value?.items.find((entry) => entry.id === item.id);
        if (!current || current.read_at || data.id !== current.id || !data.read_at) return;
        current.read_at = data.read_at;
        unread.value = Math.max(0, (unread.value ?? 0) - 1);
      }
    );
  }

  return { unread, page, loading, reading, load, markRead, reset };
});
