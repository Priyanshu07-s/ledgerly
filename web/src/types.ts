export type UserRole = 'ADMIN' | 'ANALYST' | 'CLIENT';

export interface AuthSession {
  accessToken: string;
  tokenType: string;
  expiresInSeconds: number;
  username: string;
  clientId: string;
  role: UserRole;
}

export interface ClientUserSummary {
  id: number;
  username: string;
  clientId: string;
  enabled: boolean;
}

export type AccountType = 'ASSET' | 'LIABILITY' | 'CUSTOMER_WALLET';
export type AccountStatus = 'ACTIVE' | 'FROZEN';

export interface AccountResult {
  id: number;
  accountType: AccountType;
  currency: string;
  ownerClientId: string;
  status: AccountStatus;
  system: boolean;
  allowNegative: boolean;
  balanceMinor: number;
  createdAt: string;
}

export interface PageResponse<T> {
  items: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  hasNext: boolean;
}

export type TransactionStatus = 'POSTED' | 'REVERSED' | 'REVERSAL';
export type EntryDirection = 'DEBIT' | 'CREDIT';

export interface JournalEntryResult {
  id: number;
  accountId: number;
  direction: EntryDirection;
  amountMinor: number;
}

export interface TransactionResult {
  id: number;
  status: TransactionStatus;
  reversesTransactionId: number | null;
  memo: string | null;
  createdBy: string;
  createdAt: string;
  entries: JournalEntryResult[];
}

export interface TransactionListItem {
  transactionId: number;
  status: TransactionStatus;
  reversesId: number | null;
  currency: string;
  amountMinor: number;
  sourceAccountId: number;
  destinationAccountId: number;
  memo: string | null;
  createdBy: string;
  createdAt: string;
}

export interface TransactionDetailResult extends TransactionListItem {
  entries: JournalEntryResult[];
}

export type ReviewStatus = 'PENDING' | 'APPROVED' | 'REJECTED';
export type RiskLevel = 'LOW' | 'MEDIUM' | 'HIGH';
export type ExplanationStatus = 'NOT_REQUIRED' | 'PENDING' | 'READY' | 'UNAVAILABLE';

export interface AiReasonEntry {
  signalId?: string;
  explanation?: string;
}

export interface ReviewExplanationPayload {
  summary?: string;
  reasons?: AiReasonEntry[];
  recommendedAction?: string;
  status?: string;
  message?: string;
}

export interface ReviewItemResult {
  id: number;
  transactionId: number;
  riskAssessmentId: number;
  status: ReviewStatus;
  score: number;
  riskLevel: RiskLevel;
  reasons: string[];
  signals: Record<string, unknown>;
  explanationStatus: ExplanationStatus;
  explanationModel: string | null;
  explanation: ReviewExplanationPayload | null;
  explainedAt: string | null;
  amountMinor: number;
  currency: string;
  sourceAccountId: number;
  destinationAccountId: number;
  transactionStatus: string;
  decidedBy: string | null;
  decisionReason: string | null;
  decidedAt: string | null;
  createdAt: string;
}

export interface BalanceMismatch {
  accountId: number;
  currency: string;
  cachedBalanceMinor: number;
  recomputedBalanceMinor: number;
}

export interface MissingBalanceRow {
  accountId: number;
  currency: string;
  recomputedBalanceMinor: number;
}

export interface UnbalancedTransaction {
  transactionId: number;
  entryCount: number;
  debitTotalMinor: number;
  creditTotalMinor: number;
}

export interface ReconciliationReport {
  clean: boolean;
  accountsChecked: number;
  transactionsChecked: number;
  systemFundingBalanceMinor: number;
  totalLedgerBalanceMinor: number;
  balanceMismatches: BalanceMismatch[];
  missingBalanceRows: MissingBalanceRow[];
  unbalancedTransactions: UnbalancedTransaction[];
  ranAt: string;
}

export interface SessionSummary {
  sessionId: string;
  createdAt: string;
  expiresAt: string | null;
}

export interface SessionMessageView {
  role: string;
  content: string;
}

export type ActionProposalType = 'FREEZE_ACCOUNT' | 'REVERSE_TRANSACTION';
export type ActionProposalStatus = 'PENDING' | 'EXECUTED' | 'REJECTED' | 'FAILED' | 'EXPIRED';

export interface ActionProposalResult {
  proposalId: number;
  sessionId: string;
  adminClientId: string;
  actionType: ActionProposalType;
  targetId: number;
  proposedReason: string | null;
  status: ActionProposalStatus;
  expiresAt: string;
  createdAt: string;
  decidedAt: string | null;
  decidedBy: string | null;
  decisionReason: string | null;
  resultEntityType: string | null;
  resultEntityId: string | null;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface SseProposalNotification {
  proposalId: number;
  sessionId: string;
  actionType: ActionProposalType;
  targetId: number;
  proposedReason: string | null;
  status: ActionProposalStatus;
  expiresAt: string;
}

export interface SseDonePayload {
  sessionId: string;
  toolCalls: number;
  promptTokens: number;
  completionTokens: number;
  totalTokens: number;
  latencyMs: number;
}

export interface ApiErrorBody {
  code?: string;
  message?: string;
  timestamp?: string;
}
