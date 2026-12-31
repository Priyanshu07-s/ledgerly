import { useEffect, useRef, useState } from 'react';
import { confirmProposal, getProposal, rejectProposal } from '../api/client';
import type { ActionProposalResult } from '../types';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface ProposalConfirmationDialogProps {
  token: string;
  proposalId: number;
  initialProposal?: ActionProposalResult | null;
  onAuthExpired: () => void;
  onUpdated: (updated: ActionProposalResult) => void;
  onClose: () => void;
}

/**
 * Explicit human confirmation modal for ADMIN action proposals (PRD A4).
 * Always loads and displays the action and target stored by the server,
 * labels the proposed reason as AI-written, and leaves nothing pre-confirmed.
 */
export function ProposalConfirmationDialog({
  token,
  proposalId,
  initialProposal = null,
  onAuthExpired,
  onUpdated,
  onClose,
}: ProposalConfirmationDialogProps) {
  const [proposal, setProposal] = useState<ActionProposalResult | null>(initialProposal);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [rejectReason, setRejectReason] = useState('');
  const [banner, setBanner] = useState<BannerState | null>(null);
  const inFlightRef = useRef(false);

  useEffect(() => {
    let active = true;
    setLoading(true);
    setBanner(null);

    void getProposal(token, proposalId, onAuthExpired)
      .then((serverProposal) => {
        if (active) {
          setProposal(serverProposal);
        }
      })
      .catch((err) => {
        if (active) {
          setBanner(bannerFromError(err));
        }
      })
      .finally(() => {
        if (active) {
          setLoading(false);
        }
      });

    return () => {
      active = false;
    };
  }, [token, proposalId, onAuthExpired]);

  async function handleConfirm() {
    if (!proposal || inFlightRef.current || proposal.status !== 'PENDING') {
      return;
    }
    inFlightRef.current = true;
    setSubmitting(true);
    setBanner(null);
    try {
      const updated = await confirmProposal(token, proposal.proposalId, onAuthExpired);
      setProposal(updated);
      onUpdated(updated);
      setBanner({
        kind: 'success',
        message: `Proposal #${updated.proposalId} executed (${updated.resultEntityType ?? ''} #${updated.resultEntityId ?? ''}).`,
      });
    } catch (err) {
      setBanner(bannerFromError(err));
      try {
        const refreshed = await getProposal(token, proposal.proposalId, onAuthExpired);
        setProposal(refreshed);
        onUpdated(refreshed);
      } catch {
        // Keep primary confirmation error banner
      }
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  async function handleReject() {
    if (!proposal || inFlightRef.current || proposal.status !== 'PENDING') {
      return;
    }
    inFlightRef.current = true;
    setSubmitting(true);
    setBanner(null);
    try {
      const updated = await rejectProposal(token, proposal.proposalId, rejectReason, onAuthExpired);
      setProposal(updated);
      onUpdated(updated);
      setBanner({
        kind: 'info',
        message: `Proposal #${updated.proposalId} rejected.`,
      });
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  return (
    <div
      className="modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="proposal-dialog-title"
    >
      <div className="card modal-card">
        <div className="section-row">
          <h3 id="proposal-dialog-title">Confirm Action Proposal #{proposalId}</h3>
          <button type="button" className="btn btn-secondary" onClick={onClose} disabled={submitting}>
            Close
          </button>
        </div>

        <StatusBanner banner={banner} />

        {loading ? (
          <p className="state-box">Loading server proposal details...</p>
        ) : !proposal ? (
          <p className="state-box">Proposal details are unavailable.</p>
        ) : (
          <div className="stack">
            <p className="muted">
              Verify the action and target stored by the server before deciding. Nothing is pre-confirmed.
            </p>

            <dl className="detail-grid">
              <div>
                <dt>Action (server-stored)</dt>
                <dd data-testid="proposal-action">{proposal.actionType}</dd>
              </div>
              <div>
                <dt>Target (server-stored)</dt>
                <dd data-testid="proposal-target">
                  {proposal.actionType === 'FREEZE_ACCOUNT'
                    ? `Account #${proposal.targetId}`
                    : `Transaction #${proposal.targetId}`}
                </dd>
              </div>
              <div>
                <dt>Status</dt>
                <dd data-testid="proposal-status">{proposal.status}</dd>
              </div>
              <div>
                <dt>Expires At</dt>
                <dd>{proposal.expiresAt}</dd>
              </div>
              <div>
                <dt>Reason (AI-written)</dt>
                <dd className="plain-text" data-testid="proposal-ai-reason">
                  {proposal.proposedReason ?? 'None provided'}
                </dd>
              </div>
              {proposal.errorMessage ? (
                <div>
                  <dt>Failure Details</dt>
                  <dd className="plain-text">{proposal.errorMessage}</dd>
                </div>
              ) : null}
            </dl>

            {proposal.status === 'PENDING' ? (
              <div className="stack">
                <label className="field">
                  <span>Rejection Note (optional)</span>
                  <input
                    type="text"
                    maxLength={500}
                    value={rejectReason}
                    onChange={(e) => setRejectReason(e.target.value)}
                    placeholder="Reason if rejecting..."
                    disabled={submitting}
                  />
                </label>

                <div className="form-actions">
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={submitting}
                    onClick={() => void handleConfirm()}
                  >
                    {submitting ? 'Executing...' : 'Confirm & Execute'}
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger"
                    disabled={submitting}
                    onClick={() => void handleReject()}
                  >
                    Reject Proposal
                  </button>
                </div>
              </div>
            ) : null}
          </div>
        )}
      </div>
    </div>
  );
}
