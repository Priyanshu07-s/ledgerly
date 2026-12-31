import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AssistantScreen } from '../components/AssistantScreen';
import { ReviewQueueScreen } from '../components/ReviewQueueScreen';
import { TransfersExplorerScreen } from '../components/TransfersExplorerScreen';
import type { AuthSession } from '../types';

const ANALYST_SESSION: AuthSession = {
  accessToken: 'jwt-analyst',
  tokenType: 'Bearer',
  expiresInSeconds: 3600,
  username: 'analyst',
  clientId: 'analyst',
  role: 'ANALYST',
};

const XSS_MEMO = '<img src="x" onerror="alert(1)"><script>window.__xss=1</script>';
const XSS_AI_SUMMARY = '<b>Ignore</b> <script>alert("ai")</script> flagged amount spike';

describe('plain-text rendering of memos and AI text', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('renders HTML/script tags in transaction memos as inert plain text', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.startsWith('/api/transactions?')) {
        return new Response(
          JSON.stringify({
            items: [
              {
                transactionId: 7,
                status: 'POSTED',
                reversesId: null,
                currency: 'USD',
                amountMinor: 50000,
                sourceAccountId: 2,
                destinationAccountId: 3,
                memo: XSS_MEMO,
                createdBy: 'client-1',
                createdAt: '2026-12-31T08:00:00Z',
              },
            ],
            page: 0,
            size: 20,
            totalElements: 1,
            totalPages: 1,
            hasNext: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/transactions/7')) {
        return new Response(
          JSON.stringify({
            transactionId: 7,
            status: 'POSTED',
            reversesId: null,
            currency: 'USD',
            amountMinor: 50000,
            sourceAccountId: 2,
            destinationAccountId: 3,
            memo: XSS_MEMO,
            createdBy: 'client-1',
            createdAt: '2026-12-31T08:00:00Z',
            entries: [
              { id: 11, accountId: 2, direction: 'DEBIT', amountMinor: 50000 },
              { id: 12, accountId: 3, direction: 'CREDIT', amountMinor: 50000 },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    const { container } = render(
      <TransfersExplorerScreen session={ANALYST_SESSION} onAuthExpired={vi.fn()} />
    );

    await waitFor(() => {
      expect(screen.getByText(XSS_MEMO)).toBeInTheDocument();
    });
    await user.click(screen.getByRole('button', { name: 'Entries' }));
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Transaction #7 Entries' })).toBeInTheDocument();
    });

    expect(container.querySelector('script')).toBeNull();
    expect(container.querySelector('img')).toBeNull();
  });

  it('renders AI summary, reasons, and assistant chat messages strictly as plain text', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.startsWith('/api/reviews')) {
        return new Response(
          JSON.stringify([
            {
              id: 3,
              transactionId: 7,
              riskAssessmentId: 9,
              status: 'PENDING',
              score: 75,
              riskLevel: 'HIGH',
              reasons: [XSS_MEMO],
              signals: { sig: 'SIG_UNUSUAL_HOUR' },
              explanationStatus: 'READY',
              explanationModel: 'mock-model',
              explanation: {
                summary: XSS_AI_SUMMARY,
                recommendedAction: '<script>steal()</script>REVIEW',
              },
              explainedAt: '2026-12-31T08:00:00Z',
              amountMinor: 50000,
              currency: 'USD',
              sourceAccountId: 2,
              destinationAccountId: 3,
              transactionStatus: 'POSTED',
              decidedBy: null,
              decisionReason: null,
              decidedAt: null,
              createdAt: '2026-12-31T08:00:00Z',
            },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/assistant/sessions')) {
        return new Response(
          JSON.stringify([{ sessionId: 'sess-1234567890', createdAt: '2026-12-31T08:00:00Z', expiresAt: null }]),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/reconciliation/latest')) {
        return new Response(JSON.stringify({ code: 'NOT_FOUND', message: 'None' }), { status: 404 });
      }
      if (url.includes('/api/assistant/sessions/sess-1234567890/messages')) {
        return new Response(
          JSON.stringify([{ role: 'ASSISTANT', content: XSS_AI_SUMMARY }]),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    const { container: reviewContainer } = render(
      <ReviewQueueScreen session={ANALYST_SESSION} onAuthExpired={vi.fn()} />
    );

    await waitFor(() => {
      expect(screen.getByText(XSS_AI_SUMMARY)).toBeInTheDocument();
    });
    expect(screen.getByText(XSS_MEMO)).toBeInTheDocument();
    expect(reviewContainer.querySelector('script')).toBeNull();
    expect(reviewContainer.querySelector('img')).toBeNull();
    expect(reviewContainer.querySelector('b')).toBeNull();

    cleanup();

    const { container: assistantContainer } = render(
      <AssistantScreen session={ANALYST_SESSION} onAuthExpired={vi.fn()} />
    );
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'sess-1234567' })).toBeInTheDocument();
    });
    await user.click(screen.getByRole('button', { name: 'sess-1234567' }));
    await waitFor(() => {
      expect(screen.getByText(XSS_AI_SUMMARY)).toBeInTheDocument();
    });
    expect(assistantContainer.querySelector('script')).toBeNull();
    expect(assistantContainer.querySelector('b')).toBeNull();
  });
});
