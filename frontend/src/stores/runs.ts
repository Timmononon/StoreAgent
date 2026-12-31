import { defineStore } from 'pinia';
import { expireAuthSession, refreshAuthSession } from '@/auth/session';
import {
  applyRunEvent,
  initialRunEventState,
  type RunEventState,
  type RunLifecycleStatus,
  type RunTransportStatus,
  type RuntimeRunEvent,
} from '@/events/runEventReducer';
import {
  connectRunEventStream,
  createRunEventStream,
  type CreatedRunEventStream,
} from '@/events/runEventStream';
import { useAuthStore } from '@/stores/auth';
import { refusedBeforeCreate, useRequestLimits } from './requestLimits';
import {
  cancelRun,
  createIdempotencyKey,
  createRun,
  getRun,
  getRunEvents,
  resumeRun,
} from '@/runs/runClient';
import type {
  CreateRunCommand,
  ResumeRunCommand,
  RunCreateResponse,
  RunRecord,
  RunResumeResponse,
  RunStreamReservation,
} from '@/types/runs';
import { normalizePublicErrorInfo } from '@/types/publicError';
import { getPublicError } from '@/utils/api';

type UnknownRecord = Record<string, unknown>;

interface PendingCreateAttempt {
  message: string;
  idempotencyKey: string;
}

interface PendingResumeAttempt {
  hitlToken: string;
  answer: string;
  idempotencyKey: string;
}

interface StartedRun {
  reservation: RunStreamReservation;
  idempotencyKey: string;
  state: RunEventState;
}

const streamControllers = new WeakMap<object, Map<string | symbol, AbortController>>();

function controllersFor(store: object): Map<string | symbol, AbortController> {
  let controllers = streamControllers.get(store);
  if (!controllers) {
    controllers = new Map();
    streamControllers.set(store, controllers);
  }
  return controllers;
}

function asRecord(value: unknown): UnknownRecord | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as UnknownRecord)
    : null;
}

function lifecycleStatus(value: unknown): RunLifecycleStatus | null {
  const status = String(value || '');
  if (status === 'succeeded') return 'completed';
  if (
    [
      'idle',
      'creating',
      'queued',
      'pending',
      'running',
      'waiting_input',
      'cancelling',
      'cancelled',
      'failed',
      'completed',
    ].includes(status)
  ) {
    return status as RunLifecycleStatus;
  }
  return null;
}

function authToken(explicit?: string): string {
  if (explicit !== undefined) return explicit;
  return useAuthStore().token;
}

// Pinia replaces the account's Run map on $reset. A delayed response from the
// previous map must not hydrate the new account or initiate another request.
function requireWorkspace(owner: object, current: object) {
  if (owner !== current) throw getPublicError({ name: 'AbortError' });
}

function beginCreateAttempt(
  pendingCreates: Record<string, PendingCreateAttempt>,
  command: CreateRunCommand
) {
  const existing = pendingCreates[command.threadId];
  if (existing && existing.message !== command.message) {
    throw getPublicError({ code: 'CONFLICT', retryable: false, category: 'run' });
  }
  if (existing && command.idempotencyKey && command.idempotencyKey !== existing.idempotencyKey) {
    throw getPublicError({ code: 'CONFLICT', retryable: false, category: 'run' });
  }
  // 网络重试复用未决尝试的幂等键，避免为同一条输入创建第二个 Run。
  const idempotencyKey =
    existing?.idempotencyKey || command.idempotencyKey || createIdempotencyKey('run');
  pendingCreates[command.threadId] = {
    message: command.message,
    idempotencyKey,
  };
  const pending = pendingCreates[command.threadId];
  const quota = useRequestLimits().observe('question');
  return {
    idempotencyKey,
    onCreateHeaders: quota.received,
    rejected(cause: unknown) {
      const error = getPublicError(cause);
      quota.rejected(error);
      // A rejection says nothing about a previous request whose outcome is still unknown.
      if (!existing && refusedBeforeCreate(error) && pendingCreates[command.threadId] === pending) {
        delete pendingCreates[command.threadId];
      }
      return error;
    },
    request: {
      message: command.message,
      idempotency_key: idempotencyKey,
      expected_thread_version: command.expectedThreadVersion,
      multitask_strategy: command.multitaskStrategy || 'reject',
      on_disconnect: command.onDisconnect || 'continue',
      approved_tools: command.approvedTools || [],
    },
  };
}

export const useRunsStore = defineStore('runs', {
  state: () => ({
    byId: {} as Record<string, RunEventState>,
    pendingCreates: {} as Record<string, PendingCreateAttempt>,
    pendingResumes: {} as Record<string, PendingResumeAttempt>,
    resumeInFlight: {} as Record<string, boolean>,
  }),
  getters: {
    activeForThread: (state) => (threadId: string | null) => {
      if (!threadId) return null;
      return (
        Object.values(state.byId).find(
          (run) =>
            run.threadId === threadId &&
            !run.terminal &&
            !['idle', 'cancelled', 'failed', 'completed'].includes(run.status)
        ) || null
      );
    },
    isStreamingForThread: (state) => (threadId: string | null) => {
      if (!threadId) return false;
      return Object.values(state.byId).some(
        (run) =>
          run.threadId === threadId &&
          !run.terminal &&
          ['connecting', 'open', 'reconnecting'].includes(run.transportStatus)
      );
    },
    failureForRun: (state) => (runId: string) => state.byId[runId]?.error || null,
    canRetry: (state) => (runId: string) => {
      const run = state.byId[runId];
      return Boolean(run?.status === 'failed' && run.error?.retryable);
    },
    isResumeInFlight: (state) => (runId: string | null | undefined) =>
      Boolean(runId && state.resumeInFlight[runId]),
  },
  actions: {
    ensure(runId: string, threadId: string): RunEventState {
      if (!this.byId[runId]) {
        this.byId[runId] = initialRunEventState(runId, threadId);
      }
      return this.byId[runId];
    },

    apply(event: RuntimeRunEvent): RunEventState {
      const current = this.ensure(event.run_id, event.thread_id);
      const next = applyRunEvent(current, event);
      this.byId[event.run_id] = next;
      if (event.type === 'hitl.resumed' && next.lastSequence === event.sequence) {
        delete this.pendingResumes[event.run_id];
      }
      return next;
    },

    setTransport(runId: string, status: RunTransportStatus, attempt = 0, error: unknown = null) {
      const current = this.byId[runId];
      if (!current) return;
      current.transportStatus = status;
      current.reconnectAttempt = Math.max(attempt, 0);
      current.transportError = error
        ? normalizePublicErrorInfo(error, {
            code: 'NETWORK_UNAVAILABLE',
            retryable: true,
            category: 'stream',
          })
        : null;
    },

    hydrate(runId: string, payload: unknown): RunEventState | null {
      const data = asRecord(payload);
      if (!data) return this.byId[runId] || null;
      const threadId = typeof data.thread_id === 'string' ? data.thread_id : '';
      const current = this.byId[runId] || (threadId ? this.ensure(runId, threadId) : null);
      if (!current) return null;

      const status = lifecycleStatus(data.status) || current.status;
      const incomingTerminal = ['completed', 'failed', 'cancelled'].includes(status);
      if (current.terminalSequence !== null && (!incomingTerminal || status !== current.status)) {
        return current;
      }
      current.status = status;
      current.terminal = incomingTerminal;
      if (typeof data.idempotency_key === 'string') {
        current.idempotencyKey = data.idempotency_key;
      }
      if (typeof data.skill_name === 'string' && data.skill_name.trim()) {
        current.activeSkillName = data.skill_name.trim();
      }
      if (typeof data.skill_version === 'string' && data.skill_version.trim()) {
        current.activeSkillVersion = data.skill_version.trim();
      }

      if (status === 'completed') {
        current.error = null;
      } else if (data.error || data.error_code || status === 'failed' || status === 'cancelled') {
        current.error = normalizePublicErrorInfo(data, {
          code: status === 'cancelled' ? 'RUN_CANCELLED' : 'RUN_EXECUTION_FAILED',
          retryable: status === 'cancelled' ? false : undefined,
          category: 'run',
        });
      } else if (!current.terminal) {
        current.error = null;
      }
      return current;
    },

    async create(command: CreateRunCommand): Promise<{
      response: RunCreateResponse;
      idempotencyKey: string;
      state: RunEventState;
    }> {
      const pending = this.pendingCreates;
      const { idempotencyKey, request, onCreateHeaders, rejected } = beginCreateAttempt(
        pending,
        command
      );

      try {
        const response = await createRun(command.threadId, request, command.token, onCreateHeaders);
        requireWorkspace(pending, this.pendingCreates);
        delete this.pendingCreates[command.threadId];
        const state = this.ensure(response.run.id, response.run.thread_id);
        state.idempotencyKey = idempotencyKey;
        this.hydrate(response.run.id, response.run);
        return { response, idempotencyKey, state };
      } catch (error) {
        throw rejected(error);
      }
    },

    async start(
      command: CreateRunCommand,
      onReserved?: (started: StartedRun) => void
    ): Promise<StartedRun> {
      const { idempotencyKey, request, onCreateHeaders, rejected } = beginCreateAttempt(
        this.pendingCreates,
        command
      );
      const controller = new AbortController();
      const controllers = controllersFor(this);
      // Own the pending fetch before a Run ID exists, including during a 401 refresh.
      const opening = Symbol();
      controllers.set(opening, controller);
      let streamToken = command.token;
      let activeRunId: string | null = null;
      let openedStream: CreatedRunEventStream;

      try {
        const openStream = () =>
          createRunEventStream({
            threadId: command.threadId,
            request,
            token: streamToken,
            signal: controller.signal,
            onCreateHeaders,
            onEvent: (event) => this.apply(event),
            onOpen: () => {
              if (activeRunId) this.setTransport(activeRunId, 'open');
            },
            onReconnect: (attempt, _cursor, error) => {
              if (activeRunId) this.setTransport(activeRunId, 'reconnecting', attempt, error);
            },
            pauseWhen: (event) => event.type === 'hitl.required',
          });
        try {
          openedStream = await openStream();
        } catch (error) {
          controller.signal.throwIfAborted();
          const publicError = getPublicError(error);
          if (publicError.code !== 'AUTHENTICATION_REQUIRED') throw publicError;
          try {
            streamToken = (await refreshAuthSession()).access_token;
          } catch {
            controller.signal.throwIfAborted();
            expireAuthSession(streamToken);
            throw publicError;
          }
          controller.signal.throwIfAborted();
          try {
            openedStream = await openStream();
          } catch (retryError) {
            controller.signal.throwIfAborted();
            const retryPublicError = getPublicError(retryError);
            if (retryPublicError.code === 'AUTHENTICATION_REQUIRED') {
              expireAuthSession(streamToken);
            }
            throw retryPublicError;
          }
        }

        controller.signal.throwIfAborted();
        controllers.delete(opening);
        delete this.pendingCreates[command.threadId];
        const { reservation } = openedStream;
        activeRunId = reservation.runId;
        const state = this.ensure(reservation.runId, reservation.threadId);
        state.idempotencyKey = idempotencyKey;
        state.status = 'creating';
        const started = { reservation, idempotencyKey, state };
        controllers.get(reservation.runId)?.abort();
        controllers.set(reservation.runId, controller);
        this.setTransport(reservation.runId, 'connecting');

        try {
          onReserved?.(started);
          await openedStream.connect();
        } catch (error) {
          const publicError = getPublicError(error);
          if (publicError.code === 'AUTHENTICATION_REQUIRED') {
            try {
              await this.connect(reservation.runId, streamToken);
            } catch {
              // connect() owns refreshed-token expiry and transport error projection.
            }
            return started;
          }
          this.setTransport(reservation.runId, 'closed', 0, publicError);
          return started;
        } finally {
          // 仅清理本次连接，避免旧 reader 结束时移除同一 Run 的新连接。
          if (controllers.get(reservation.runId) === controller) {
            controllers.delete(reservation.runId);
            const current = this.byId[reservation.runId];
            if (current && current.transportStatus !== 'closed') {
              this.setTransport(reservation.runId, 'closed');
            }
          }
        }
        return started;
      } catch (error) {
        if (!activeRunId && !controller.signal.aborted) throw rejected(error);
        throw getPublicError(error);
      } finally {
        controllers.delete(opening);
      }
    },

    async get(runId: string, token?: string): Promise<RunRecord> {
      const owner = this.byId;
      const response = await getRun(runId, authToken(token));
      requireWorkspace(owner, this.byId);
      this.hydrate(runId, response);
      return response;
    },

    async replay(runId: string, threadId: string, token?: string): Promise<RunEventState> {
      const owner = this.byId;
      let current = this.ensure(runId, threadId);
      if (current.lastSequence === 0 && current.terminal) {
        const idempotencyKey = current.idempotencyKey;
        const transportStatus = current.transportStatus;
        this.byId[runId] = initialRunEventState(runId, current.threadId);
        this.byId[runId].idempotencyKey = idempotencyKey;
        this.byId[runId].transportStatus = transportStatus;
        current = this.byId[runId];
      }

      while (true) {
        const response = await getRunEvents(runId, authToken(token), {
          after: current.lastSequence,
          limit: 1000,
        });
        requireWorkspace(owner, this.byId);
        if (!response.events.length) return current;
        for (const event of response.events) {
          const before = current.lastSequence;
          current = this.apply(event);
          if (event.sequence > before && current.lastSequence === before) {
            throw getPublicError({
              code: 'STREAM_PROTOCOL_ERROR',
              retryable: true,
              category: 'stream',
            });
          }
        }
        if (response.events.length < 1000) return current;
      }
    },

    async connect(runId: string, token?: string): Promise<RunEventState> {
      const current = this.byId[runId];
      if (!current) {
        throw getPublicError({
          code: 'NOT_FOUND',
          retryable: false,
          category: 'run',
        });
      }
      if (current.terminalSequence !== null) return current;

      const controllers = controllersFor(this);
      controllers.get(runId)?.abort();
      const controller = new AbortController();
      controllers.set(runId, controller);
      this.setTransport(runId, 'connecting');
      let streamToken = authToken(token);
      let authRetry = false;

      try {
        while (true) {
          try {
            await connectRunEventStream({
              runId,
              threadId: current.threadId,
              token: streamToken,
              after: this.byId[runId]?.lastSequence ?? current.lastSequence,
              signal: controller.signal,
              onOpen: () => {
                authRetry = false;
                this.setTransport(runId, 'open');
              },
              onReconnect: (attempt, _cursor, error) =>
                this.setTransport(runId, 'reconnecting', attempt, error),
              onEvent: (event) => this.apply(event),
              pauseWhen: (event) => event.type === 'hitl.required',
            });
            return this.byId[runId] || current;
          } catch (error) {
            controller.signal.throwIfAborted();
            const publicError = getPublicError(error);
            if (publicError.code !== 'AUTHENTICATION_REQUIRED' || authRetry) {
              if (publicError.code === 'AUTHENTICATION_REQUIRED') {
                expireAuthSession(streamToken);
              }
              throw publicError;
            }

            authRetry = true;
            try {
              streamToken = (await refreshAuthSession()).access_token;
            } catch {
              controller.signal.throwIfAborted();
              expireAuthSession(streamToken);
              throw publicError;
            }
            controller.signal.throwIfAborted();
            this.setTransport(runId, 'connecting');
          }
        }
      } catch (error) {
        this.setTransport(runId, 'closed', 0, error);
        throw getPublicError(error);
      } finally {
        if (controllers.get(runId) === controller) {
          controllers.delete(runId);
          const state = this.byId[runId];
          if (state && state.transportStatus !== 'closed') {
            this.setTransport(runId, 'closed');
          }
        }
      }
    },

    async resume(runId: string, command: ResumeRunCommand): Promise<RunResumeResponse> {
      const owner = this.byId;
      const current = this.byId[runId];
      if (!current) {
        throw getPublicError({
          code: 'NOT_FOUND',
          retryable: false,
          category: 'run',
        });
      }
      const existing = this.pendingResumes[runId];
      if (
        existing &&
        (existing.hitlToken !== command.hitlToken || existing.answer !== command.answer)
      ) {
        throw getPublicError({
          code: 'CONFLICT',
          retryable: false,
          category: 'run',
        });
      }
      if (
        existing &&
        command.idempotencyKey &&
        command.idempotencyKey !== existing.idempotencyKey
      ) {
        throw getPublicError({
          code: 'CONFLICT',
          retryable: false,
          category: 'run',
        });
      }
      const idempotencyKey =
        existing?.idempotencyKey || command.idempotencyKey || createIdempotencyKey('resume');
      this.pendingResumes[runId] = {
        hitlToken: command.hitlToken,
        answer: command.answer,
        idempotencyKey,
      };
      this.resumeInFlight = { ...this.resumeInFlight, [runId]: true };

      try {
        const response = await resumeRun(
          runId,
          {
            hitl_token: command.hitlToken,
            answer: command.answer,
            idempotency_key: idempotencyKey,
          },
          command.token
        );
        requireWorkspace(owner, this.byId);
        this.hydrate(runId, response.run);
        await this.connect(runId, command.token);
        return response;
      } catch (error) {
        throw getPublicError(error);
      } finally {
        if (owner === this.byId) {
          const { [runId]: _finished, ...remaining } = this.resumeInFlight;
          this.resumeInFlight = remaining;
        }
      }
    },

    async cancel(runId: string, token?: string): Promise<RunRecord> {
      const owner = this.byId;
      const current = this.byId[runId];
      const previous = current
        ? {
            status: current.status,
            terminal: current.terminal,
            error: current.error,
          }
        : null;
      if (current && !current.terminal) current.status = 'cancelling';
      try {
        const response = await cancelRun(runId, authToken(token));
        requireWorkspace(owner, this.byId);
        this.hydrate(runId, response);
        return response;
      } catch (error) {
        if (current && previous && !current.terminal) {
          current.status = previous.status;
          current.terminal = previous.terminal;
          current.error = previous.error;
        }
        throw getPublicError(error);
      }
    },

    disconnect(runId: string) {
      controllersFor(this).get(runId)?.abort();
      controllersFor(this).delete(runId);
      this.setTransport(runId, 'closed');
    },

    disconnectAll() {
      const controllers = controllersFor(this);
      controllers.forEach((controller) => controller.abort());
      controllers.clear();
      Object.keys(this.byId).forEach((runId) => this.setTransport(runId, 'closed'));
    },

    remove(runId: string) {
      this.disconnect(runId);
      delete this.pendingResumes[runId];
      delete this.resumeInFlight[runId];
      delete this.byId[runId];
    },
  },
});
