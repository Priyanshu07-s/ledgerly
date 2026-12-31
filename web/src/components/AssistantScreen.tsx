import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ApiHttpError,
  getLatestReconciliation,
  getSessionMessages,
  listAssistantSessions,
  listSessionProposals,
  runReconciliation,
} from '../api/client';
import { streamAssistantChat } from '../api/sse';
import type {
  ActionProposalResult,
  AuthSession,
  ReconciliationReport,
  SessionMessageView,
  SessionSummary,
  SseDonePayload,
} from '../types';
import { formatMinorUnits } from '../utils/money';
import { ProposalConfirmationDialog } from './ProposalConfirmationDialog';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface AssistantScreenProps {
  session: AuthSession;
  onAuthExpired: () => void;
}

export function AssistantScreen({ session, onAuthExpired }: AssistantScreenProps) {
  const isAdmin = session.role === 'ADMIN';
  const canViewReconciliation = session.role === 'ADMIN' || session.role === 'ANALYST';

  // Chat sessions & messages state
  const [sessions, setSessions] = useState<SessionSummary[]>([]);
  const [loadingSessions, setLoadingSessions] = useState(true);
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null);
  const [messages, setMessages] = useState<SessionMessageView[]>([]);
  const [streamingText, setStreamingText] = useState('');
  const [promptInput, setPromptInput] = useState('');
  const [streaming, setStreaming] = useState(false);
  const streamInFlightRef = useRef(false);
  const [lastMetrics, setLastMetrics] = useState<SseDonePayload | null>(null);
  const [chatBanner, setChatBanner] = useState<BannerState | null>(null);

  // Admin action proposals state
  const [proposals, setProposals] = useState<ActionProposalResult[]>([]);
  const [dialogProposalId, setDialogProposalId] = useState<number | null>(null);

  // Reconciliation status panel state
  const [reconciliation, setReconciliation] = useState<ReconciliationReport | null>(null);
  const [loadingRecon, setLoadingRecon] = useState(canViewReconciliation);
  const [runningRecon, setRunningRecon] = useState(false);
  const [reconBanner, setReconBanner] = useState<BannerState | null>(null);

  const loadSessions = useCallback(async () => {
    setLoadingSessions(true);
    try {
      const list = await listAssistantSessions(session.accessToken, onAuthExpired);
      setSessions(list);
    } catch (err) {
      setChatBanner(bannerFromError(err));
    } finally {
      setLoadingSessions(false);
    }
  }, [session.accessToken, onAuthExpired]);

  const loadLatestReconciliation = useCallback(async () => {
    if (!canViewReconciliation) {
      setLoadingRecon(false);
      return;
    }
    setLoadingRecon(true);
    setReconBanner(null);
    try {
      const report = await getLatestReconciliation(session.accessToken, onAuthExpired);
      setReconciliation(report);
    } catch (err) {
      if (err instanceof ApiHttpError && err.status === 404) {
        setReconciliation(null);
      } else {
        setReconBanner(bannerFromError(err));
      }
    } finally {
      setLoadingRecon(false);
    }
  }, [canViewReconciliation, session.accessToken, onAuthExpired]);

  useEffect(() => {
    void loadSessions();
    void loadLatestReconciliation();
  }, [loadSessions, loadLatestReconciliation]);

  const refreshProposals = useCallback(
    async (sid: string) => {
      if (!isAdmin) {
        return;
      }
      try {
        const list = await listSessionProposals(session.accessToken, sid, onAuthExpired);
        setProposals(list);
      } catch {
        // Non-fatal UI refresh failure
      }
    },
    [isAdmin, session.accessToken, onAuthExpired]
  );

  async function handleSelectSession(sessionId: string) {
    setActiveSessionId(sessionId);
    setStreamingText('');
    setChatBanner(null);
    try {
      const msgs = await getSessionMessages(session.accessToken, sessionId, onAuthExpired);
      setMessages(msgs);
      if (isAdmin) {
        await refreshProposals(sessionId);
      }
    } catch (err) {
      setChatBanner(bannerFromError(err));
    }
  }

  function handleStartNewChat() {
    setActiveSessionId(null);
    setMessages([]);
    setProposals([]);
    setStreamingText('');
    setLastMetrics(null);
    setChatBanner(null);
  }

  async function handleSendPrompt(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (streamInFlightRef.current) {
      return;
    }
    const text = promptInput.trim();
    if (!text) {
      setChatBanner({ kind: 'error', message: 'Enter a message before sending.' });
      return;
    }

    streamInFlightRef.current = true;
    setStreaming(true);
    setChatBanner(null);
    setStreamingText('');
    setPromptInput('');
    setMessages((prev) => [...prev, { role: 'USER', content: text }]);

    let resolvedSid = activeSessionId;
    let accumulatedReply = '';

    try {
      await streamAssistantChat(
        session.accessToken,
        text,
        activeSessionId,
        {
          onSession: (sid) => {
            resolvedSid = sid;
            setActiveSessionId(sid);
          },
          onDelta: (chunk) => {
            accumulatedReply += chunk;
            setStreamingText(accumulatedReply);
          },
          onProposal: (proposalEvent) => {
            if (isAdmin) {
              setDialogProposalId(proposalEvent.proposalId);
            }
          },
          onDone: (done) => {
            setLastMetrics(done);
          },
          onError: (code, msg) => {
            setChatBanner({ kind: 'error', message: `${code}: ${msg}` });
          },
        },
        onAuthExpired
      );

      if (accumulatedReply) {
        setMessages((prev) => [...prev, { role: 'ASSISTANT', content: accumulatedReply }]);
        setStreamingText('');
      }
      await loadSessions();
      if (resolvedSid && isAdmin) {
        await refreshProposals(resolvedSid);
      }
    } catch (err) {
      setChatBanner(bannerFromError(err));
    } finally {
      streamInFlightRef.current = false;
      setStreaming(false);
    }
  }

  async function handleRunReconciliation() {
    if (!isAdmin || runningRecon) {
      return;
    }
    setRunningRecon(true);
    setReconBanner(null);
    try {
      const report = await runReconciliation(session.accessToken, onAuthExpired);
      setReconciliation(report);
      setReconBanner({
        kind: report.clean ? 'success' : 'error',
        message: report.clean
          ? 'Reconciliation completed: ledger is clean.'
          : 'Reconciliation detected discrepancies.',
      });
    } catch (err) {
      setReconBanner(bannerFromError(err));
    } finally {
      setRunningRecon(false);
    }
  }

  return (
    <div className="screen-stack">
      <h2>{canViewReconciliation ? 'Assistant & Reconciliation Status' : 'Assistant'}</h2>

      <div className={canViewReconciliation ? 'assistant-layout' : 'stack'}>
        <section className="card chat-card" aria-label="Ask the ledger assistant">
          <div className="section-row">
            <h3>Ask the Ledger</h3>
            <button type="button" className="btn btn-secondary" onClick={handleStartNewChat} disabled={streaming}>
              New Session
            </button>
          </div>

          <StatusBanner banner={chatBanner} />

          <div className="chat-shell">
            <aside className="session-sidebar" aria-label="Chat sessions">
              <h4>Sessions</h4>
              {loadingSessions ? (
                <p className="muted">Loading sessions...</p>
              ) : sessions.length === 0 ? (
                <p className="muted">No sessions yet.</p>
              ) : (
                <ul className="session-list">
                  {sessions.map((s) => (
                    <li key={s.sessionId}>
                      <button
                        type="button"
                        className={`session-btn ${activeSessionId === s.sessionId ? 'active' : ''}`}
                        onClick={() => void handleSelectSession(s.sessionId)}
                        disabled={streaming}
                      >
                        {s.sessionId.slice(0, 12)}
                      </button>
                    </li>
                  ))}
                </ul>
              )}
            </aside>

            <div className="chat-main">
              <div className="message-feed">
                {messages.length === 0 && !streamingText ? (
                  <p className="state-box">Ask a question about balances, transactions, or flagged items.</p>
                ) : (
                  messages.map((msg, idx) => (
                    <div key={idx} className={`chat-bubble chat-${msg.role.toLowerCase()}`}>
                      <span className="chat-role">{msg.role}</span>
                      <p className="plain-text">{msg.content}</p>
                    </div>
                  ))
                )}

                {streamingText ? (
                  <div className="chat-bubble chat-assistant">
                    <span className="chat-role">ASSISTANT (streaming)</span>
                    <p className="plain-text">{streamingText}</p>
                  </div>
                ) : null}
              </div>

              {lastMetrics ? (
                <p className="muted mono">
                  Session {lastMetrics.sessionId.slice(0, 8)} • toolCalls={lastMetrics.toolCalls} •
                  tokens={lastMetrics.totalTokens} • {lastMetrics.latencyMs}ms
                </p>
              ) : null}

              <form onSubmit={handleSendPrompt} className="inline-form">
                <input
                  type="text"
                  maxLength={4000}
                  value={promptInput}
                  onChange={(e) => setPromptInput(e.target.value)}
                  placeholder="Ask the ledger..."
                  aria-label="Assistant prompt"
                  className="grow-input"
                  disabled={streaming}
                />
                <button type="submit" className="btn btn-primary" disabled={streaming}>
                  {streaming ? 'Streaming...' : 'Send'}
                </button>
              </form>
            </div>
          </div>

          {isAdmin && proposals.length > 0 ? (
            <div className="proposal-list" aria-label="Session action proposals">
              <h4>Session Action Proposals</h4>
              <div className="stack">
                {proposals.map((p) => (
                  <div key={p.proposalId} className="proposal-row">
                    <div>
                      <strong>#{p.proposalId}</strong> {p.actionType} target #{p.targetId}{' '}
                      <span className={`pill pill-${p.status.toLowerCase()}`}>{p.status}</span>
                    </div>
                    <button
                      type="button"
                      className="btn btn-small"
                      onClick={() => setDialogProposalId(p.proposalId)}
                    >
                      {p.status === 'PENDING' ? 'Review & Confirm' : 'Inspect'}
                    </button>
                  </div>
                ))}
              </div>
            </div>
          ) : null}
        </section>

        {canViewReconciliation ? (
          <section className="card" aria-label="Reconciliation status panel">
            <div className="section-row">
              <h3>Reconciliation Status</h3>
              {isAdmin ? (
                <button
                  type="button"
                  className="btn btn-primary"
                  disabled={runningRecon}
                  onClick={() => void handleRunReconciliation()}
                >
                  {runningRecon ? 'Running...' : 'Run Reconciliation'}
                </button>
              ) : null}
            </div>

            <StatusBanner banner={reconBanner} />

            {loadingRecon ? (
              <p className="state-box">Loading latest reconciliation status...</p>
            ) : !reconciliation ? (
              <p className="state-box">No reconciliation runs recorded yet.</p>
            ) : (
              <dl className="detail-grid">
                <div>
                  <dt>Status</dt>
                  <dd>
                    <span className={`pill ${reconciliation.clean ? 'pill-active' : 'pill-frozen'}`}>
                      {reconciliation.clean ? 'CLEAN' : 'DISCREPANCIES_FOUND'}
                    </span>
                  </dd>
                </div>
                <div>
                  <dt>Last Run</dt>
                  <dd>{reconciliation.ranAt}</dd>
                </div>
                <div>
                  <dt>Accounts Checked</dt>
                  <dd>{reconciliation.accountsChecked}</dd>
                </div>
                <div>
                  <dt>Transactions Checked</dt>
                  <dd>{reconciliation.transactionsChecked}</dd>
                </div>
                <div>
                  <dt>System Funding Balance</dt>
                  <dd className="mono">
                    {formatMinorUnits(reconciliation.systemFundingBalanceMinor, 'USD')}
                  </dd>
                </div>
                <div>
                  <dt>Total Ledger Balance</dt>
                  <dd className="mono">
                    {formatMinorUnits(reconciliation.totalLedgerBalanceMinor, 'USD')}
                  </dd>
                </div>
                <div>
                  <dt>Balance Mismatches</dt>
                  <dd>{reconciliation.balanceMismatches.length}</dd>
                </div>
                <div>
                  <dt>Missing Balance Rows</dt>
                  <dd>{reconciliation.missingBalanceRows.length}</dd>
                </div>
                <div>
                  <dt>Unbalanced Transactions</dt>
                  <dd>{reconciliation.unbalancedTransactions.length}</dd>
                </div>
              </dl>
            )}
          </section>
        ) : null}
      </div>

      {isAdmin && dialogProposalId !== null ? (
        <ProposalConfirmationDialog
          token={session.accessToken}
          proposalId={dialogProposalId}
          onAuthExpired={onAuthExpired}
          onUpdated={(updated) => {
            setProposals((prev) => {
              const exists = prev.some((p) => p.proposalId === updated.proposalId);
              return exists
                ? prev.map((p) => (p.proposalId === updated.proposalId ? updated : p))
                : [updated, ...prev];
            });
          }}
          onClose={() => setDialogProposalId(null)}
        />
      ) : null}
    </div>
  );
}
