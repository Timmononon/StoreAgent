import { defineStore } from 'pinia';
import { onScopeDispose, reactive } from 'vue';
import { readRequestWindow, type PublicRequestError, type RequestWindow } from '@/utils/api';

export type RequestAction = 'question' | 'upload';

interface RequestState {
  window: RequestWindow | null;
  rejection: { code: Refusal; retryAt: number | null } | null;
}

type Refusal = 'RATE_LIMITED' | 'CAPACITY_EXCEEDED' | 'RATE_LIMIT_UNAVAILABLE';

export function refusedBeforeCreate(
  error: PublicRequestError
): error is PublicRequestError & { code: Refusal } {
  return (
    error.code === 'RATE_LIMITED' ||
    error.code === 'CAPACITY_EXCEEDED' ||
    error.code === 'RATE_LIMIT_UNAVAILABLE'
  );
}

export const useRequestLimits = defineStore('requestLimits', () => {
  const state = reactive<Record<RequestAction, RequestState>>({
    question: { window: null, rejection: null },
    upload: { window: null, rejection: null },
  });
  let generation = 0;
  let sequence = 0;
  const latest = { question: 0, upload: 0 };
  let timer: ReturnType<typeof setTimeout> | undefined;

  function expire() {
    clearTimeout(timer);
    let next = Infinity;
    const now = Date.now();
    for (const item of Object.values(state)) {
      if (item.window && item.window.resetAt <= now) item.window = null;
      if (item.rejection?.retryAt && item.rejection.retryAt <= now) item.rejection = null;
      next = Math.min(next, item.window?.resetAt ?? Infinity, item.rejection?.retryAt ?? Infinity);
    }
    if (Number.isFinite(next)) timer = setTimeout(expire, next - now);
  }

  function observe(action: RequestAction) {
    const owner = generation;
    const order = ++sequence;

    function update(window: RequestWindow | null, error?: PublicRequestError) {
      if (generation !== owner) return;
      const item = state[action];
      // Multiple threads can submit at once. A later response must not restore
      // requests already consumed in the same server-side window.
      if (window && item.window?.resetAt === window.resetAt && item.window.limit === window.limit) {
        item.window.remaining = Math.min(item.window.remaining, window.remaining);
      } else if (window && order >= latest[action]) {
        item.window = window;
      }
      if (order >= latest[action]) {
        latest[action] = order;
        if (error && refusedBeforeCreate(error)) {
          const seconds = error.retryAfterSeconds;
          const retryAt =
            seconds && seconds <= 86_400
              ? Date.now() + Math.ceil(seconds * 1000)
              : error.code === 'RATE_LIMITED' && window
                ? window.resetAt
                : null;
          item.rejection = { code: error.code, retryAt };
        } else {
          item.rejection = null;
        }
      }
      expire();
    }

    return {
      received: (headers: unknown) => update(readRequestWindow(headers)),
      rejected: (error: PublicRequestError) => update(error.requestWindow, error),
    };
  }

  function reset() {
    generation++;
    clearTimeout(timer);
    for (const item of Object.values(state)) {
      item.window = null;
      item.rejection = null;
    }
  }

  onScopeDispose(reset);
  return { state, observe, reset };
});
