import api, { getPublicError } from '@/utils/api';
import { requireThreadId } from '@/threads/threadId';
import type {
  RunCreateRequest,
  RunCreateResponse,
  RunEventsResponse,
  RunRecord,
  RunResumeRequest,
  RunResumeResponse,
} from '@/types/runs';

let fallbackKeySequence = 0;

export function createIdempotencyKey(scope: 'run' | 'resume' = 'run'): string {
  const randomUUID = globalThis.crypto?.randomUUID;
  if (typeof randomUUID === 'function') {
    return `${scope}_${randomUUID.call(globalThis.crypto)}`;
  }
  // 在不支持 randomUUID 的环境中，用递增序号区分同一毫秒内的请求。
  fallbackKeySequence += 1;
  const random = Math.random().toString(36).slice(2, 12);
  return `${scope}_${Date.now().toString(36)}_${fallbackKeySequence.toString(36)}_${random}`;
}

function authorization(token: string) {
  // 使用调用方传入的 token 构造请求头，保留本次 Run 操作的凭据来源。
  return {
    headers: {
      Authorization: `Bearer ${token}`,
    },
  };
}

async function publicRequest<T>(
  request: Promise<{ data: T; headers?: unknown }>,
  onResponse?: (headers: unknown) => void
): Promise<T> {
  try {
    const response = await request;
    onResponse?.(response.headers);
    return response.data;
  } catch (error) {
    throw getPublicError(error);
  }
}

export async function createRun(
  threadId: string,
  request: RunCreateRequest,
  token: string,
  onCreateHeaders?: (headers: unknown) => void
): Promise<RunCreateResponse> {
  const response = await publicRequest(
    api.post<RunCreateResponse>(
      `/v1/threads/${encodeURIComponent(requireThreadId(threadId))}/runs`,
      request,
      authorization(token)
    ),
    onCreateHeaders
  );
  // 响应身份也经过格式校验，防止畸形 Thread ID 流入后续状态与请求。
  requireThreadId(response.run.thread_id);
  return response;
}

export function getRun(runId: string, token: string): Promise<RunRecord> {
  return publicRequest(
    api.get<RunRecord>(`/v1/runs/${encodeURIComponent(runId)}`, authorization(token))
  );
}

export function getRunEvents(
  runId: string,
  token: string,
  options: { after?: number; limit?: number } = {}
): Promise<RunEventsResponse> {
  return publicRequest(
    api.get<RunEventsResponse>(`/v1/runs/${encodeURIComponent(runId)}/events`, {
      ...authorization(token),
      params: {
        after: Math.max(options.after || 0, 0),
        limit: Math.min(Math.max(options.limit || 500, 1), 1000),
      },
    })
  );
}

export function cancelRun(runId: string, token: string): Promise<RunRecord> {
  // 返回取消请求后的持久状态，调用成功本身不代表已经收到 Run 终态。
  return publicRequest(
    api.post<RunRecord>(
      `/v1/runs/${encodeURIComponent(runId)}/cancel`,
      undefined,
      authorization(token)
    )
  );
}

export function resumeRun(
  runId: string,
  request: RunResumeRequest,
  token: string
): Promise<RunResumeResponse> {
  return publicRequest(
    api.post<RunResumeResponse>(
      `/v1/runs/${encodeURIComponent(runId)}/resume`,
      request,
      authorization(token)
    )
  );
}
