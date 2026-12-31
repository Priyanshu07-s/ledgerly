import { useCallback, useEffect, useState } from 'react';
import { approveReview, listReviews, rejectReview } from '../api/client';
import type { AuthSession, ReviewItemResult, ReviewStatus } from '../types';
import { formatMinorUnits } from '../utils/money';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface ReviewQueueScreenProps {
  session: AuthSession;
  onAuthExpired: () => void;
}

export function ReviewQueueScreen({ session, onAuthExpired }: ReviewQueueScreenProps) {
  const [statusFilter, setStatusFilter] = useState<ReviewStatus | ''>('PENDING');
  const [items, setItems] = useState<ReviewItemResult[]>([]);
  const [loading, setLoading] = useState(true);
  const [banner, setBanner] = useState<BannerState | null>(null);
  const [reasonsById, setReasonsById] = useState<Record<number, string>>({});
  const [busyId, setBusyId] = useState<number | null>(null);

  const loadReviews = useCallback(async () => {
    setLoading(true);
    try {
      const result = await listReviews(session.accessToken, statusFilter, onAuthExpired);
      setItems(result);
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      setLoading(false);
    }
  }, [session.accessToken, statusFilter, onAuthExpired]);

  useEffect(() => {
    void loadReviews();
  }, [loadReviews]);

  async function handleDecision(item: ReviewItemResult, decision: 'APPROVED' | 'REJECTED') {
    if (busyId !== null) {
      return;
    }
    const reason = (reasonsById[item.id] ?? '').trim();
    if (!reason) {
      setBanner({ kind: 'error', message: 'A decision reason is required before approving or rejecting.' });
      return;
    }

    setBusyId(item.id);
    setBanner(null);
    try {
      const updated =
        decision === 'APPROVED'
          ? await approveReview(session.accessToken, item.id, reason, onAuthExpired)
          : await rejectReview(session.accessToken, item.id, reason, onAuthExpired);
      setBanner({
        kind: 'success',
        message: `Review #${updated.id} marked ${updated.status}.`,
      });
      await loadReviews();
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      setBusyId(null);
    }
  }

  return (
    <div className="screen-stack">
      <div className="screen-header">
        <h2>Review Queue</h2>
        <button type="button" className="btn btn-secondary" onClick={() => void loadReviews()} disabled={loading}>
          Refresh
        </button>
      </div>

      <StatusBanner banner={banner} />

      <div className="filter-bar">
        <label className="field">
          <span>Review Status</span>
          <select
            value={statusFilter}
            onChange={(e) => setStatusFilter(e.target.value as ReviewStatus | '')}
          >
            <option value="PENDING">PENDING</option>
            <option value="APPROVED">APPROVED</option>
            <option value="REJECTED">REJECTED</option>
            <option value="">All</option>
          </select>
        </label>
      </div>

      {loading ? (
        <p className="state-box">Loading flagged transactions...</p>
      ) : items.length === 0 ? (
        <p className="state-box">No flagged items in the review queue for this status.</p>
      ) : (
        <div className="stack">
          {items.map((item) => (
            <article key={item.id} className="card review-card">
              <div className="section-row">
                <div>
                  <h3>
                    Review #{item.id} — Tx #{item.transactionId}
                  </h3>
                  <p className="muted">
                    Account #{item.sourceAccountId} → #{item.destinationAccountId} •{' '}
                    <span className="mono">{formatMinorUnits(item.amountMinor, item.currency)}</span> •{' '}
                    Risk Score: {item.score} ({item.riskLevel})
                  </p>
                </div>
                <span className={`pill pill-${item.status.toLowerCase()}`}>{item.status}</span>
              </div>

              <div className="review-columns">
                <div>
                  <h4>Deterministic Signals & Facts</h4>
                  <ul className="plain-list">
                    {item.reasons.map((fact, idx) => (
                      <li key={idx} className="plain-text">
                        {fact}
                      </li>
                    ))}
                  </ul>
                  <pre className="signal-pre plain-text">
                    {JSON.stringify(item.signals, null, 2)}
                  </pre>
                </div>

                <div>
                  <h4>
                    AI Explanation ({item.explanationStatus}
                    {item.explanationModel ? ` • ${item.explanationModel}` : ''})
                  </h4>
                  {item.explanation?.summary ? (
                    <div className="ai-box">
                      <p className="plain-text">{item.explanation.summary}</p>
                      {item.explanation.recommendedAction ? (
                        <p className="plain-text">
                          <strong>Recommended Action:</strong> {item.explanation.recommendedAction}
                        </p>
                      ) : null}
                    </div>
                  ) : (
                    <p className="muted plain-text">
                      {item.explanation?.message ?? 'Explanation unavailable; use deterministic reasons.'}
                    </p>
                  )}
                </div>
              </div>

              {item.status === 'PENDING' ? (
                <div className="inline-form">
                  <label className="field field-grow">
                    <span>Decision Reason</span>
                    <input
                      type="text"
                      maxLength={500}
                      value={reasonsById[item.id] ?? ''}
                      onChange={(e) =>
                        setReasonsById((prev) => ({ ...prev, [item.id]: e.target.value }))
                      }
                      placeholder="Enter reason for audit log..."
                      disabled={busyId === item.id}
                    />
                  </label>
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={busyId === item.id}
                    onClick={() => void handleDecision(item, 'APPROVED')}
                  >
                    {busyId === item.id ? 'Saving...' : 'Approve'}
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger"
                    disabled={busyId === item.id}
                    onClick={() => void handleDecision(item, 'REJECTED')}
                  >
                    Reject
                  </button>
                </div>
              ) : (
                <p className="muted plain-text">
                  Decided by {item.decidedBy ?? '—'} at {item.decidedAt ?? '—'}: {item.decisionReason ?? '—'}
                </p>
              )}
            </article>
          ))}
        </div>
      )}
    </div>
  );
}
