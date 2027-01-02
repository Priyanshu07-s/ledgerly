import type {
  AccountResult,
  AccountStatus,
  AccountType,
  ActionProposalResult,
  ApiErrorBody,
  AuthSession,
  ClientUserSummary,
  PageResponse,
  ReconciliationReport,
  ReviewItemResult,
  ReviewStatus,
  SessionMessageView,
  SessionSummary,
  TransactionDetailResult,
  TransactionListItem,
  TransactionResult,
  TransactionStatus,
} from '../types';

export class ApiHttpError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryAfterSeconds: number | null;

  constructor(
    status: number,
    code: string,
    message: string,
    retryAfterSeconds: number | null = null
  ) {
    super(message);
    this.name = 'ApiHttpError';
    this.status = status;
    this.code = code;
    this.retryAfterSeconds = retryAfterSeconds;
  }

  get isExpiredAuth(): boolean {
    return this.status === 401;
  }

  get isRateLimited(): boolean {
    return this.status === 429;
  }
}

export type AuthExpiredHandler = () => void;

export function parseRetryAfterHeader(headerValue: string | null): number | null {
  if (!headerValue) {
    return null;
  }
  const parsed = Number.parseInt(headerValue.trim(), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
}

export async function parseErrorResponse(response: Response): Promise<ApiHttpError> {
  const retryAfter = parseRetryAfterHeader(response.headers.get('Retry-After'));
  let code = `HTTP_${response.status}`;
  let message = response.statusText || 'Request failed';

  try {
    const text = await response.text();
    if (text) {
      const body = JSON.parse(text) as ApiErrorBody;
      if (body.code) {
        code = body.code;
      }
      if (body.message) {
        message = body.message;
      }
    }
  } catch {
    // Keep HTTP status fallback when response body is non-JSON
  }

  if (response.status === 401) {
    code = 'UNAUTHORIZED';
    message = 'Session expired or invalid credentials. Please sign in again.';
  } else if (response.status === 429) {
    code = 'RATE_LIMITED';
    message = retryAfter
      ? `Rate limit exceeded. Please wait ${retryAfter}s and retry.`
      : 'Rate limit exceeded. Please wait before retrying.';
  }

  return new ApiHttpError(response.status, code, message, retryAfter);
}

async function apiRequest<T>(
  path: string,
  options: {
    method?: string;
    token?: string | null;
    headers?: Record<string, string>;
    body?: unknown;
    onAuthExpired?: AuthExpiredHandler;
  } = {}
): Promise<T> {
  const headers: Record<string, string> = {
    ...(options.headers ?? {}),
  };
  if (options.token) {
    headers['Authorization'] = `Bearer ${options.token}`;
  }
  let serializedBody: string | undefined;
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    serializedBody = JSON.stringify(options.body);
  }

  const response = await fetch(path, {
    method: options.method ?? 'GET',
    headers,
    body: serializedBody,
  });

  if (!response.ok) {
    const error = await parseErrorResponse(response);
    if (error.isExpiredAuth && options.onAuthExpired) {
      options.onAuthExpired();
    }
    throw error;
  }

  return (await response.json()) as T;
}

export async function login(username: string, password: string): Promise<AuthSession> {
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  });

  if (!response.ok) {
    if (response.status === 401) {
      throw new ApiHttpError(401, 'INVALID_CREDENTIALS', 'Invalid username or password.');
    }
    throw await parseErrorResponse(response);
  }

  return (await response.json()) as AuthSession;
}

export function listAccounts(
  token: string,
  params: {
    page?: number;
    size?: number;
    status?: AccountStatus | '';
    accountType?: AccountType | '';
    ownerClientId?: string;
  },
  onAuthExpired?: AuthExpiredHandler
): Promise<PageResponse<AccountResult>> {
  const search = new URLSearchParams();
  if (params.page !== undefined) search.set('page', String(params.page));
  if (params.size !== undefined) search.set('size', String(params.size));
  if (params.status) search.set('status', params.status);
  if (params.accountType) search.set('accountType', params.accountType);
  if (params.ownerClientId && params.ownerClientId.trim()) {
    search.set('ownerClientId', params.ownerClientId.trim());
  }
  const qs = search.toString();
  return apiRequest<PageResponse<AccountResult>>(`/api/accounts${qs ? `?${qs}` : ''}`, {
    token,
    onAuthExpired,
  });
}

export function listClientUsers(
  token: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ClientUserSummary[]> {
  return apiRequest<ClientUserSummary[]>('/api/users/clients', {
    token,
    onAuthExpired,
  });
}

export function createAccount(
  token: string,
  payload: { accountType: AccountType; currency: string; ownerClientId?: string },
  onAuthExpired?: AuthExpiredHandler
): Promise<AccountResult> {
  return apiRequest<AccountResult>('/api/accounts', {
    method: 'POST',
    token,
    body: payload,
    onAuthExpired,
  });
}

export function freezeAccount(
  token: string,
  accountId: number,
  onAuthExpired?: AuthExpiredHandler
): Promise<AccountResult> {
  return apiRequest<AccountResult>(`/api/accounts/${accountId}/freeze`, {
    method: 'POST',
    token,
    onAuthExpired,
  });
}

export function unfreezeAccount(
  token: string,
  accountId: number,
  onAuthExpired?: AuthExpiredHandler
): Promise<AccountResult> {
  return apiRequest<AccountResult>(`/api/accounts/${accountId}/unfreeze`, {
    method: 'POST',
    token,
    onAuthExpired,
  });
}

export function createTransfer(
  token: string,
  payload: {
    sourceAccountId: number;
    destinationAccountId: number;
    amountMinor: number;
    memo?: string;
  },
  idempotencyKey: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<TransactionResult> {
  return apiRequest<TransactionResult>('/api/transfers', {
    method: 'POST',
    token,
    headers: {
      'Idempotency-Key': idempotencyKey,
    },
    body: payload,
    onAuthExpired,
  });
}

export function listTransactions(
  token: string,
  params: {
    page?: number;
    size?: number;
    accountId?: string;
    status?: TransactionStatus | '';
    from?: string;
    to?: string;
    memoContains?: string;
  },
  onAuthExpired?: AuthExpiredHandler
): Promise<PageResponse<TransactionListItem>> {
  const search = new URLSearchParams();
  if (params.page !== undefined) search.set('page', String(params.page));
  if (params.size !== undefined) search.set('size', String(params.size));
  if (params.accountId && params.accountId.trim()) search.set('accountId', params.accountId.trim());
  if (params.status) search.set('status', params.status);
  if (params.from && params.from.trim()) search.set('from', params.from.trim());
  if (params.to && params.to.trim()) search.set('to', params.to.trim());
  if (params.memoContains && params.memoContains.trim()) {
    search.set('memoContains', params.memoContains.trim());
  }
  const qs = search.toString();
  return apiRequest<PageResponse<TransactionListItem>>(`/api/transactions${qs ? `?${qs}` : ''}`, {
    token,
    onAuthExpired,
  });
}

export function getTransactionDetail(
  token: string,
  transactionId: number,
  onAuthExpired?: AuthExpiredHandler
): Promise<TransactionDetailResult> {
  return apiRequest<TransactionDetailResult>(`/api/transactions/${transactionId}`, {
    token,
    onAuthExpired,
  });
}

export function reverseTransaction(
  token: string,
  transactionId: number,
  memo?: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<TransactionResult> {
  return apiRequest<TransactionResult>(`/api/transactions/${transactionId}/reverse`, {
    method: 'POST',
    token,
    body: memo && memo.trim() ? { memo: memo.trim() } : undefined,
    onAuthExpired,
  });
}

export function listReviews(
  token: string,
  status?: ReviewStatus | '',
  onAuthExpired?: AuthExpiredHandler
): Promise<ReviewItemResult[]> {
  const qs = status ? `?status=${encodeURIComponent(status)}` : '';
  return apiRequest<ReviewItemResult[]>(`/api/reviews${qs}`, {
    token,
    onAuthExpired,
  });
}

export function approveReview(
  token: string,
  reviewId: number,
  reason: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ReviewItemResult> {
  return apiRequest<ReviewItemResult>(`/api/reviews/${reviewId}/approve`, {
    method: 'POST',
    token,
    body: { reason },
    onAuthExpired,
  });
}

export function rejectReview(
  token: string,
  reviewId: number,
  reason: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ReviewItemResult> {
  return apiRequest<ReviewItemResult>(`/api/reviews/${reviewId}/reject`, {
    method: 'POST',
    token,
    body: { reason },
    onAuthExpired,
  });
}

export function getLatestReconciliation(
  token: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ReconciliationReport> {
  return apiRequest<ReconciliationReport>('/api/reconciliation/latest', {
    token,
    onAuthExpired,
  });
}

export function runReconciliation(
  token: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ReconciliationReport> {
  return apiRequest<ReconciliationReport>('/api/reconciliation', {
    method: 'POST',
    token,
    onAuthExpired,
  });
}

export function listAssistantSessions(
  token: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<SessionSummary[]> {
  return apiRequest<SessionSummary[]>('/api/assistant/sessions', {
    token,
    onAuthExpired,
  });
}

export function getSessionMessages(
  token: string,
  sessionId: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<SessionMessageView[]> {
  return apiRequest<SessionMessageView[]>(
    `/api/assistant/sessions/${encodeURIComponent(sessionId)}/messages`,
    { token, onAuthExpired }
  );
}

export function listSessionProposals(
  token: string,
  sessionId: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ActionProposalResult[]> {
  return apiRequest<ActionProposalResult[]>(
    `/api/assistant/sessions/${encodeURIComponent(sessionId)}/proposals`,
    { token, onAuthExpired }
  );
}

export function getProposal(
  token: string,
  proposalId: number,
  onAuthExpired?: AuthExpiredHandler
): Promise<ActionProposalResult> {
  return apiRequest<ActionProposalResult>(`/api/assistant/proposals/${proposalId}`, {
    token,
    onAuthExpired,
  });
}

export function confirmProposal(
  token: string,
  proposalId: number,
  onAuthExpired?: AuthExpiredHandler
): Promise<ActionProposalResult> {
  return apiRequest<ActionProposalResult>(`/api/assistant/proposals/${proposalId}/confirm`, {
    method: 'POST',
    token,
    onAuthExpired,
  });
}

export function rejectProposal(
  token: string,
  proposalId: number,
  reason?: string,
  onAuthExpired?: AuthExpiredHandler
): Promise<ActionProposalResult> {
  return apiRequest<ActionProposalResult>(`/api/assistant/proposals/${proposalId}/reject`, {
    method: 'POST',
    token,
    body: reason && reason.trim() ? { reason: reason.trim() } : {},
    onAuthExpired,
  });
}
