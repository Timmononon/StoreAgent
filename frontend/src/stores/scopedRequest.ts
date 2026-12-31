import { onScopeDispose, reactive, ref, shallowRef } from 'vue';
import { getPublicError, type PublicRequestError } from '@/utils/api';

// A request belongs to a single panel and account. Superseded responses can arrive
// even after abort, so guard the update as well as cancelling the transport.
export function useScopedRequest() {
  const pending = ref(false);
  const error = shallowRef<PublicRequestError | null>(null);
  let active: AbortController | null = null;

  function cancel() {
    active?.abort();
    active = null;
    pending.value = false;
    error.value = null;
  }

  async function run<T>(
    request: (signal: AbortSignal) => Promise<T>,
    update: (response: T) => void
  ) {
    cancel();
    const current = new AbortController();
    active = current;
    pending.value = true;
    try {
      const response = await request(current.signal);
      if (active === current) update(response);
    } catch (cause) {
      if (active === current) error.value = getPublicError(cause);
    } finally {
      if (active === current) {
        pending.value = false;
        active = null;
      }
    }
  }

  onScopeDispose(cancel);
  return reactive({ pending, error, run, cancel });
}
