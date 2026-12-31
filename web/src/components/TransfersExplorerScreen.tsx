import { useCallback, useEffect, useRef, useState } from 'react';
import {
  createTransfer,
  getTransactionDetail,
  listTransactions,
  reverseTransaction,
} from '../api/client';
import type {
  AuthSession,
  PageResponse,
  TransactionDetailResult,
  TransactionListItem,
  TransactionResult,
  TransactionStatus,
} from '../types';
import { formatMinorUnits, parseMajorToMinor } from '../utils/money';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface TransfersExplorerScreenProps {
  session: AuthSession;
  onAuthExpired: () => void;
  generateKey?: () => string;
}

function defaultIdempotencyKey(): string {
  if (typeof globalThis.crypto?.randomUUID === 'function') {
    return globalThis.crypto.randomUUID();
  }
  return `tx-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

export function TransfersExplorerScreen({
  session,
  onAuthExpired,
  generateKey = defaultIdempotencyKey,
}: TransfersExplorerScreenProps) {
  const canTransfer = session.role === 'ADMIN' || session.role === 'CLIENT';
  const isAdmin = session.role === 'ADMIN';

  // Transfer form state with retry-preserving Idempotency-Key and double-submit guard
  const [sourceAccountId, setSourceAccountId] = useState('');
  const [destinationAccountId, setDestinationAccountId] = useState('');
  const [amountMajor, setAmountMajor] = useState('');
  const [memo, setMemo] = useState('');
  const [idempotencyKey, setIdempotencyKey] = useState<string>(() => generateKey());
  const [hasFailedAttempt, setHasFailedAttempt] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const submitInFlightRef = useRef(false);
  const [lastCreatedTx, setLastCreatedTx] = useState<TransactionResult | null>(null);
  const [formBanner, setFormBanner] = useState<BannerState | null>(null);

  // Explorer filters & pagination state
  const [pageData, setPageData] = useState<PageResponse<TransactionListItem> | null>(null);
  const [page, setPage] = useState(0);
  const [accountFilter, setAccountFilter] = useState('');
  const [statusFilter, setStatusFilter] = useState<TransactionStatus | ''>('');
  const [fromFilter, setFromFilter] = useState('');
  const [toFilter, setToFilter] = useState('');
  const [memoFilter, setMemoFilter] = useState('');
  const [loadingList, setLoadingList] = useState(true);
  const [explorerBanner, setExplorerBanner] = useState<BannerState | null>(null);

  // Detail & reverse state
  const [selectedDetail, setSelectedDetail] = useState<TransactionDetailResult | null>(null);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [reversalMemo, setReversalMemo] = useState('');
  const [reversing, setReversing] = useState(false);

  const loadTransactions = useCallback(async () => {
    setLoadingList(true);
    setExplorerBanner(null);
    try {
      const result = await listTransactions(
        session.accessToken,
        {
          page,
          size: 20,
          accountId: accountFilter,
          status: statusFilter,
          from: fromFilter,
          to: toFilter,
          memoContains: memoFilter,
        },
        onAuthExpired
      );
      setPageData(result);
    } catch (err) {
      setExplorerBanner(bannerFromError(err));
    } finally {
      setLoadingList(false);
    }
  }, [session.accessToken, page, accountFilter, statusFilter, fromFilter, toFilter, memoFilter, onAuthExpired]);

  useEffect(() => {
    void loadTransactions();
  }, [loadTransactions]);

  function onDraftFieldChanged() {
    if (hasFailedAttempt) {
      setIdempotencyKey(generateKey());
      setHasFailedAttempt(false);
    }
  }

  function handleStartNewTransfer() {
    setSourceAccountId('');
    setDestinationAccountId('');
    setAmountMajor('');
    setMemo('');
    setLastCreatedTx(null);
    setFormBanner(null);
    setHasFailedAttempt(false);
    setIdempotencyKey(generateKey());
  }

  async function submitTransfer(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitInFlightRef.current) {
      return;
    }

    const srcId = Number.parseInt(sourceAccountId.trim(), 10);
    const dstId = Number.parseInt(destinationAccountId.trim(), 10);
    if (!Number.isSafeInteger(srcId) || srcId <= 0 || !Number.isSafeInteger(dstId) || dstId <= 0) {
      setFormBanner({ kind: 'error', message: 'Source and destination account IDs must be positive integers.' });
      return;
    }
    if (srcId === dstId) {
      setFormBanner({ kind: 'error', message: 'Source and destination accounts must differ.' });
      return;
    }

    let amountMinor: number;
    try {
      amountMinor = parseMajorToMinor(amountMajor);
    } catch (err) {
      setFormBanner(bannerFromError(err));
      return;
    }

    submitInFlightRef.current = true;
    setSubmitting(true);
    setFormBanner(null);
    try {
      const created = await createTransfer(
        session.accessToken,
        {
          sourceAccountId: srcId,
          destinationAccountId: dstId,
          amountMinor,
          memo: memo.trim() ? memo.trim() : undefined,
        },
        idempotencyKey,
        onAuthExpired
      );
      setLastCreatedTx(created);
      setFormBanner({
        kind: 'success',
        message: `Transfer #${created.id} posted with key ${idempotencyKey}.`,
      });
      setHasFailedAttempt(false);
      // Allocate a fresh Idempotency-Key for the next distinct transfer
      setIdempotencyKey(generateKey());
      await loadTransactions();
    } catch (err) {
      // Preserve the exact same Idempotency-Key so a retry sends the same key
      setHasFailedAttempt(true);
      setFormBanner(bannerFromError(err));
    } finally {
      submitInFlightRef.current = false;
      setSubmitting(false);
    }
  }

  async function handleInspectTransaction(transactionId: number) {
    setLoadingDetail(true);
    setExplorerBanner(null);
    try {
      const detail = await getTransactionDetail(session.accessToken, transactionId, onAuthExpired);
      setSelectedDetail(detail);
      setReversalMemo('');
    } catch (err) {
      setExplorerBanner(bannerFromError(err));
    } finally {
      setLoadingDetail(false);
    }
  }

  async function handleReverseSelected() {
    if (!selectedDetail || reversing) {
      return;
    }
    setReversing(true);
    setExplorerBanner(null);
    try {
      const rev = await reverseTransaction(
        session.accessToken,
        selectedDetail.transactionId,
        reversalMemo,
        onAuthExpired
      );
      setExplorerBanner({
        kind: 'success',
        message: `Reversal transaction #${rev.id} created for transaction #${selectedDetail.transactionId}.`,
      });
      await handleInspectTransaction(selectedDetail.transactionId);
      await loadTransactions();
    } catch (err) {
      setExplorerBanner(bannerFromError(err));
    } finally {
      setReversing(false);
    }
  }

  return (
    <div className="screen-stack">
      <h2>Transfers & Transaction Explorer</h2>

      {canTransfer ? (
        <section className="card" aria-label="Create transfer">
          <div className="section-row">
            <h3>Create Transfer</h3>
            <span className="mono muted" data-testid="idempotency-key-display">
              Idempotency-Key: {idempotencyKey}
            </span>
          </div>

          <StatusBanner banner={formBanner} />

          <form onSubmit={submitTransfer} className="grid-form">
            <label className="field">
              <span>Source Account ID</span>
              <input
                type="number"
                min={1}
                step={1}
                value={sourceAccountId}
                onChange={(e) => {
                  onDraftFieldChanged();
                  setSourceAccountId(e.target.value);
                }}
                disabled={submitting}
              />
            </label>
            <label className="field">
              <span>Destination Account ID</span>
              <input
                type="number"
                min={1}
                step={1}
                value={destinationAccountId}
                onChange={(e) => {
                  onDraftFieldChanged();
                  setDestinationAccountId(e.target.value);
                }}
                disabled={submitting}
              />
            </label>
            <label className="field">
              <span>Amount (major units, e.g. 12.50)</span>
              <input
                type="text"
                inputMode="decimal"
                value={amountMajor}
                onChange={(e) => {
                  onDraftFieldChanged();
                  setAmountMajor(e.target.value);
                }}
                disabled={submitting}
              />
            </label>
            <label className="field">
              <span>Memo (optional, plain text)</span>
              <input
                type="text"
                maxLength={500}
                value={memo}
                onChange={(e) => {
                  onDraftFieldChanged();
                  setMemo(e.target.value);
                }}
                disabled={submitting}
              />
            </label>
            <div className="form-actions">
              <button type="submit" className="btn btn-primary" disabled={submitting}>
                {submitting ? 'Submitting...' : hasFailedAttempt ? 'Retry Transfer' : 'Submit Transfer'}
              </button>
              <button
                type="button"
                className="btn btn-secondary"
                onClick={handleStartNewTransfer}
                disabled={submitting}
              >
                New Transfer
              </button>
            </div>
          </form>

          {lastCreatedTx ? (
            <p className="muted">
              Last posted: Transaction #{lastCreatedTx.id} ({lastCreatedTx.status})
            </p>
          ) : null}
        </section>
      ) : null}

      <section className="card" aria-label="Transaction explorer">
        <div className="section-row">
          <h3>Transaction Explorer</h3>
          <button
            type="button"
            className="btn btn-secondary"
            onClick={() => void loadTransactions()}
            disabled={loadingList}
          >
            Refresh
          </button>
        </div>

        <StatusBanner banner={explorerBanner} />

        <div className="filter-bar">
          <label className="field">
            <span>Account ID</span>
            <input
              type="text"
              value={accountFilter}
              onChange={(e) => {
                setPage(0);
                setAccountFilter(e.target.value);
              }}
              placeholder="e.g. 2"
            />
          </label>
          <label className="field">
            <span>Status</span>
            <select
              value={statusFilter}
              onChange={(e) => {
                setPage(0);
                setStatusFilter(e.target.value as TransactionStatus | '');
              }}
            >
              <option value="">All</option>
              <option value="POSTED">POSTED</option>
              <option value="REVERSED">REVERSED</option>
              <option value="REVERSAL">REVERSAL</option>
            </select>
          </label>
          <label className="field">
            <span>Memo contains</span>
            <input
              type="text"
              value={memoFilter}
              onChange={(e) => {
                setPage(0);
                setMemoFilter(e.target.value);
              }}
              placeholder="plain text search"
            />
          </label>
          <label className="field">
            <span>From (ISO UTC)</span>
            <input
              type="text"
              value={fromFilter}
              onChange={(e) => {
                setPage(0);
                setFromFilter(e.target.value);
              }}
              placeholder="2026-12-01T00:00:00Z"
            />
          </label>
          <label className="field">
            <span>To (ISO UTC)</span>
            <input
              type="text"
              value={toFilter}
              onChange={(e) => {
                setPage(0);
                setToFilter(e.target.value);
              }}
              placeholder="2026-12-31T23:59:59Z"
            />
          </label>
        </div>

        {loadingList ? (
          <p className="state-box">Loading transactions...</p>
        ) : !pageData || pageData.items.length === 0 ? (
          <p className="state-box">No transactions matched your filters.</p>
        ) : (
          <>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>ID</th>
                    <th>Status</th>
                    <th>Route</th>
                    <th>Amount</th>
                    <th>Memo</th>
                    <th>Created</th>
                    <th>Details</th>
                  </tr>
                </thead>
                <tbody>
                  {pageData.items.map((tx) => (
                    <tr key={tx.transactionId}>
                      <td>#{tx.transactionId}</td>
                      <td>
                        <span className={`pill pill-${tx.status.toLowerCase()}`}>{tx.status}</span>
                      </td>
                      <td>
                        #{tx.sourceAccountId} → #{tx.destinationAccountId}
                      </td>
                      <td className="mono">{formatMinorUnits(tx.amountMinor, tx.currency)}</td>
                      <td className="plain-text">{tx.memo ?? '—'}</td>
                      <td>{tx.createdAt}</td>
                      <td>
                        <button
                          type="button"
                          className="btn btn-small"
                          onClick={() => void handleInspectTransaction(tx.transactionId)}
                        >
                          Entries
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="pager">
              <span>
                Page {pageData.page + 1} of {Math.max(pageData.totalPages, 1)} ({pageData.totalElements} total)
              </span>
              <div className="pager-buttons">
                <button
                  type="button"
                  className="btn btn-secondary"
                  disabled={page === 0}
                  onClick={() => setPage((p) => Math.max(0, p - 1))}
                >
                  Previous
                </button>
                <button
                  type="button"
                  className="btn btn-secondary"
                  disabled={!pageData.hasNext}
                  onClick={() => setPage((p) => p + 1)}
                >
                  Next
                </button>
              </div>
            </div>
          </>
        )}
      </section>

      {loadingDetail ? (
        <section className="card">
          <p className="state-box">Loading transaction entries...</p>
        </section>
      ) : selectedDetail ? (
        <section className="card" aria-label="Transaction entry details">
          <div className="section-row">
            <h3>Transaction #{selectedDetail.transactionId} Entries</h3>
            <button type="button" className="btn btn-secondary" onClick={() => setSelectedDetail(null)}>
              Close
            </button>
          </div>
          <dl className="detail-grid">
            <div>
              <dt>Status</dt>
              <dd>{selectedDetail.status}</dd>
            </div>
            <div>
              <dt>Amount</dt>
              <dd className="mono">{formatMinorUnits(selectedDetail.amountMinor, selectedDetail.currency)}</dd>
            </div>
            <div>
              <dt>Reverses ID</dt>
              <dd>{selectedDetail.reversesId ?? '—'}</dd>
            </div>
            <div>
              <dt>Memo (plain text)</dt>
              <dd className="plain-text">{selectedDetail.memo ?? '—'}</dd>
            </div>
          </dl>

          <table>
            <thead>
              <tr>
                <th>Entry ID</th>
                <th>Account ID</th>
                <th>Direction</th>
                <th>Amount</th>
              </tr>
            </thead>
            <tbody>
              {selectedDetail.entries.map((entry) => (
                <tr key={entry.id}>
                  <td>#{entry.id}</td>
                  <td>#{entry.accountId}</td>
                  <td>{entry.direction}</td>
                  <td className="mono">{formatMinorUnits(entry.amountMinor, selectedDetail.currency)}</td>
                </tr>
              ))}
            </tbody>
          </table>

          {isAdmin && selectedDetail.status === 'POSTED' ? (
            <div className="inline-form">
              <label className="field">
                <span>Reversal Memo (optional)</span>
                <input
                  type="text"
                  maxLength={500}
                  value={reversalMemo}
                  onChange={(e) => setReversalMemo(e.target.value)}
                  disabled={reversing}
                />
              </label>
              <button
                type="button"
                className="btn btn-danger"
                disabled={reversing}
                onClick={() => void handleReverseSelected()}
              >
                {reversing ? 'Reversing...' : 'Reverse Transaction'}
              </button>
            </div>
          ) : null}
        </section>
      ) : null}
    </div>
  );
}
