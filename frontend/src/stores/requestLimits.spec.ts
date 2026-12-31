import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { getPublicError, readRequestWindow } from '@/utils/api';
import { useRequestLimits } from './requestLimits';

const now = Date.parse('2026-12-31T10:10:12Z');
const headers = (remaining: number, limit = 3, reset = 48) => ({
  'ratelimit-limit': String(limit),
  'ratelimit-remaining': String(remaining),
  'ratelimit-reset': String(now / 1000 + reset),
});

describe('request windows', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.useFakeTimers();
    vi.setSystemTime(now);
  });
  afterEach(() => vi.useRealTimers());

  it('uses Unix reset seconds and ignores incomplete, malformed and expired headers', () => {
    expect(readRequestWindow(new Headers(headers(1)))).toEqual({
      remaining: 1,
      limit: 3,
      resetAt: now + 48000,
    });
    expect(readRequestWindow({})).toBeNull();
    expect(readRequestWindow(headers(-1))).toBeNull();
    expect(readRequestWindow(headers(4))).toBeNull();
    expect(readRequestWindow(headers(0, 0))).toBeNull();
    expect(readRequestWindow(headers(1.5))).toBeNull();
    expect(readRequestWindow(headers(0, 3, -1))).toBeNull();
    expect(readRequestWindow({ ...headers(1), 'ratelimit-reset': '30' })).toBeNull();
    expect(readRequestWindow({ ...headers(1), 'ratelimit-remaining': '' })).toBeNull();
  });

  it('keeps separate upload and question windows and expires only the active window', () => {
    const store = useRequestLimits();
    store.observe('question').received(headers(2));
    store.observe('upload').received(headers(9, 10, 1000));
    vi.advanceTimersByTime(48000);
    expect(store.state.question.window).toBeNull();
    expect(store.state.upload.window).toEqual({ remaining: 9, limit: 10, resetAt: now + 1000000 });
    vi.advanceTimersByTime(952000);
    expect(store.state.upload.window).toBeNull();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('does not restore slots when a slow response arrives and accepts a new policy', () => {
    const store = useRequestLimits();
    const first = store.observe('question');
    store.observe('question').received(headers(1));
    first.received(headers(2));
    expect(store.state.question.window?.remaining).toBe(1);
    const old = store.observe('question');
    store.observe('question').received(headers(4, 6));
    old.received(headers(0));
    expect(store.state.question.window).toMatchObject({ remaining: 4, limit: 6 });
  });

  it('keeps Retry-After separate from the reset time and clears state on a subject change', () => {
    const store = useRequestLimits();
    const rejected = getPublicError({
      response: {
        status: 429,
        headers: { ...headers(0), 'retry-after': '50' },
        data: { error: { code: 'RATE_LIMITED' } },
      },
    });
    store.observe('question').rejected(rejected);
    vi.advanceTimersByTime(48000);
    expect(store.state.question.window).toBeNull();
    expect(store.state.question.rejection).toEqual({ code: 'RATE_LIMITED', retryAt: now + 50000 });
    const late = store.observe('upload');
    const old = store.observe('question');
    store.reset();
    expect(vi.getTimerCount()).toBe(0);
    late.received(headers(9, 10, 1000));
    old.rejected(rejected);
    expect(store.state.question).toEqual({ window: null, rejection: null });
    expect(store.state.upload).toEqual({ window: null, rejection: null });
  });

  it('reports an exhausted capacity independently of remaining requests without resubmission', () => {
    const store = useRequestLimits();
    store.observe('upload').received(headers(9, 10, 1000));
    const failure = getPublicError({
      response: {
        status: 503,
        headers: { 'Retry-After': '2' },
        data: { error: { code: 'CAPACITY_EXCEEDED', message: 'should never appear' } },
      },
    });
    expect(failure.message).toBe('当前服务繁忙，请稍后重试');
    store.observe('upload').rejected(failure);
    expect(store.state.upload.window?.remaining).toBe(9);
    expect(store.state.upload.rejection).toEqual({
      code: 'CAPACITY_EXCEEDED',
      retryAt: now + 2000,
    });
    vi.advanceTimersByTime(2000);
    expect(store.state.upload.rejection).toBeNull();
    expect(store.state.upload.window?.remaining).toBe(9);
  });
});
