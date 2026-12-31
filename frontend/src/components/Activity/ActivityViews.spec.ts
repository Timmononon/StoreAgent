// @vitest-environment jsdom
import { createPinia } from 'pinia';
import { createApp, nextTick, type Component } from 'vue';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import PersonalActivity from './PersonalActivity.vue';
import OperationsOverview from './OperationsOverview.vue';
import { beijingTime } from './time';

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('@/utils/api', async () => {
  const actual = await vi.importActual<typeof import('@/utils/api')>('@/utils/api');
  return { ...actual, default: { get } };
});

function mount(component: Component) {
  const el = document.createElement('div');
  document.body.appendChild(el);
  const app = createApp(component);
  app.use(createPinia());
  app.mount(el);
  return { el, app };
}

beforeEach(() => vi.resetAllMocks());
afterEach(() => document.body.replaceChildren());

it('shows missing service observations as unknown and separates configuration from health', async () => {
  get
    .mockResolvedValueOnce({
      data: {
        checked_at: '2026-12-31T16:00:09Z',
        rerank_enabled: true,
        services: [
          { name: 'engine', status: 'up', latency_ms: 0, reason: null },
          { name: 'reranker', status: 'down', latency_ms: 300, reason: '连接失败' },
        ],
        capacities: [{ kind: 'run_reconnect', active: 2, limit: 3, rejected: 1 }],
      },
    })
    .mockRejectedValueOnce({ response: { status: 503, data: { detail: 'private details' } } });
  const { el, app } = mount(OperationsOverview);
  try {
    await vi.waitFor(() => expect(el.textContent).toContain('引擎已开启重排'));
    expect(el.textContent).toContain('连接失败');
    expect(el.textContent).toContain('0 ms');
    expect(el.textContent).toContain('对话重连');
    expect(el.textContent).toContain('2 / 3');
    expect(el.textContent).toContain('1/1 00:00:09');
    expect(el.querySelectorAll('.unknown')).toHaveLength(4);
    el.querySelector('button')!.click();
    await vi.waitFor(() => expect(el.textContent).toContain('未能获取运行状态'));
    expect(el.textContent).not.toContain('private details');
    expect(el.querySelectorAll('.up')).toHaveLength(0);
  } finally {
    app.unmount();
  }
});

it('shows disabled projections and an empty coverage range without inventing historical zeroes', async () => {
  get.mockImplementation((path: string) =>
    Promise.resolve({
      data: path.endsWith('/usage')
        ? {
            enabled: false,
            started_on: null,
            updated_at: null,
            days: [{ date: '2026-12-30', completed: 0, failed: 0, cancelled: 0 }],
          }
        : { enabled: false, unread: 0, items: [], next_cursor: null },
    })
  );
  const { el, app } = mount(PersonalActivity);
  try {
    await vi.waitFor(() => expect(el.textContent).toContain('新通知已暂停'));
    expect(el.textContent).toContain('用量统计已暂停');
    expect(el.textContent).toContain('尚未收到已结束的问答记录');
    expect(el.querySelector('table')).toBeNull();
  } finally {
    app.unmount();
  }
});

it('keeps the newest usage range when older queries are slow and stops its fetch on unmount', async () => {
  const first = Promise.withResolvers<{ data: unknown }>();
  const last = Promise.withResolvers<{ data: unknown }>();
  const makeDay = (day: string) => ({
    data: {
      enabled: true,
      started_on: '2026-12-01',
      updated_at: '2026-12-28T12:03:04Z',
      days: [{ date: day, completed: 2, failed: 1, cancelled: 0 }],
    },
  });
  get.mockImplementation((path: string, options: { params: { days?: number } }) => {
    if (path.endsWith('/notifications'))
      return Promise.resolve({ data: { enabled: true, unread: 0, items: [], next_cursor: null } });
    if (options.params.days === 7) return first.promise;
    if (options.params.days === 90) return last.promise;
    return Promise.resolve(makeDay('2026-12-28'));
  });
  const { el, app } = mount(PersonalActivity);
  const select = el.querySelector('select')!;
  select.value = '30';
  select.dispatchEvent(new Event('change'));
  await vi.waitFor(() => expect(el.textContent).toContain('2026-12-28'));
  first.resolve(makeDay('2026-12-27'));
  await first.promise;
  await nextTick();
  expect(el.textContent).not.toContain('2026-12-27');
  select.value = '90';
  select.dispatchEvent(new Event('change'));
  await nextTick();
  const signal = get.mock.lastCall?.[1].signal;
  expect(signal.aborted).toBe(false);
  app.unmount();
  expect(signal.aborted).toBe(true);
  last.resolve(makeDay('2026-12-31'));
  await last.promise;
});

it('formats timestamps in Beijing time even when the host timezone differs', () => {
  expect(beijingTime('2026-12-28T23:59:59Z')).toContain('12/29 07:59:59');
  expect(beijingTime('invalid')).toBe('时间未知');
});
