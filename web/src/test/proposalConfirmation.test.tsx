import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AssistantScreen } from '../components/AssistantScreen';
import { ProposalConfirmationDialog } from '../components/ProposalConfirmationDialog';
import type { ActionProposalResult, AuthSession } from '../types';

const ADMIN_SESSION: AuthSession = {
  accessToken: 'jwt-admin',
  tokenType: 'Bearer',
  expiresInSeconds: 3600,
  username: 'admin',
  clientId: 'admin',
  role: 'ADMIN',
};

function makeProposal(overrides: Partial<ActionProposalResult> = {}): ActionProposalResult {
  return {
    proposalId: 42,
    sessionId: 'sess-abc',
    adminClientId: 'admin',
    actionType: 'FREEZE_ACCOUNT',
    targetId: 7,
    proposedReason: 'Repeated high-risk spikes observed',
    status: 'PENDING',
    expiresAt: '2026-12-31T09:05:00Z',
    createdAt: '2026-12-31T09:00:00Z',
    decidedAt: null,
    decidedBy: null,
    decisionReason: null,
    resultEntityType: null,
    resultEntityId: null,
    errorCode: null,
    errorMessage: null,
    ...overrides,
  };
}

describe('server-stored proposal confirmation and SSE fetch streaming', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('fetches server action/target, labels AI-written reason, leaves nothing pre-confirmed, and confirms explicitly', async () => {
    let confirmCalls = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/assistant/proposals/42')) {
        return new Response(JSON.stringify(makeProposal()), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (url.endsWith('/api/assistant/proposals/42/confirm')) {
        confirmCalls += 1;
        // Confirm endpoint must be POST with no argument-mutating body
        expect(init?.method).toBe('POST');
        expect(init?.body).toBeUndefined();
        return new Response(
          JSON.stringify(
            makeProposal({
              status: 'EXECUTED',
              decidedAt: '2026-12-31T09:01:00Z',
              decidedBy: 'admin',
              resultEntityType: 'ACCOUNT',
              resultEntityId: '7',
            })
          ),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const onUpdated = vi.fn();
    const user = userEvent.setup();
    render(
      <ProposalConfirmationDialog
        token={ADMIN_SESSION.accessToken}
        proposalId={42}
        onAuthExpired={vi.fn()}
        onUpdated={onUpdated}
        onClose={vi.fn()}
      />
    );

    await waitFor(() => {
      expect(screen.getByTestId('proposal-action')).toHaveTextContent('FREEZE_ACCOUNT');
    });
    expect(screen.getByTestId('proposal-target')).toHaveTextContent('Account #7');
    expect(screen.getByText('Reason (AI-written)')).toBeInTheDocument();
    expect(screen.getByTestId('proposal-ai-reason')).toHaveTextContent('Repeated high-risk spikes observed');
    expect(screen.getByTestId('proposal-status')).toHaveTextContent('PENDING');
    expect(confirmCalls).toBe(0);

    await user.click(screen.getByRole('button', { name: /confirm & execute/i }));

    await waitFor(() => {
      expect(screen.getByTestId('proposal-status')).toHaveTextContent('EXECUTED');
    });
    expect(confirmCalls).toBe(1);
    expect(onUpdated).toHaveBeenCalledWith(expect.objectContaining({ status: 'EXECUTED' }));
    expect(screen.queryByRole('button', { name: /confirm & execute/i })).not.toBeInTheDocument();
  });

  it('rejects a pending proposal with an optional rejection note', async () => {
    let sentBody: Record<string, unknown> | null = null;
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/assistant/proposals/43')) {
        return new Response(
          JSON.stringify(makeProposal({ proposalId: 43, actionType: 'REVERSE_TRANSACTION', targetId: 19 })),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/assistant/proposals/43/reject')) {
        sentBody = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return new Response(
          JSON.stringify(
            makeProposal({
              proposalId: 43,
              actionType: 'REVERSE_TRANSACTION',
              targetId: 19,
              status: 'REJECTED',
              decidedBy: 'admin',
              decisionReason: 'False alarm',
            })
          ),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(
      <ProposalConfirmationDialog
        token={ADMIN_SESSION.accessToken}
        proposalId={43}
        onAuthExpired={vi.fn()}
        onUpdated={vi.fn()}
        onClose={vi.fn()}
      />
    );

    await waitFor(() => {
      expect(screen.getByTestId('proposal-target')).toHaveTextContent('Transaction #19');
    });
    await user.type(screen.getByLabelText(/rejection note/i), 'False alarm');
    await user.click(screen.getByRole('button', { name: /reject proposal/i }));

    await waitFor(() => {
      expect(screen.getByTestId('proposal-status')).toHaveTextContent('REJECTED');
    });
    expect(sentBody).toEqual({ reason: 'False alarm' });
  });

  it('streams SSE assistant responses via fetch POST and opens server confirmation dialog on proposal event', async () => {
    const encoder = new TextEncoder();
    const ssePayload = [
      'event:session\ndata:{"sessionId":"sess-stream-1"}\n\n',
      'event:delta\ndata:{"content":"Proposal created. "}\n\n',
      'event:delta\ndata:{"content":"Please confirm."}\n\n',
      'event:proposal\ndata:{"proposalId":99,"sessionId":"sess-stream-1","actionType":"FREEZE_ACCOUNT","targetId":8,"proposedReason":"<script>x</script>","status":"PENDING","expiresAt":"2026-12-31T09:10:00Z"}\n\n',
      'event:done\ndata:{"sessionId":"sess-stream-1","toolCalls":1,"promptTokens":10,"completionTokens":5,"totalTokens":15,"latencyMs":42}\n\n',
    ].join('');

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/assistant/sessions')) {
        return new Response(JSON.stringify([]), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      if (url.endsWith('/api/reconciliation/latest')) {
        return new Response(JSON.stringify({ code: 'NOT_FOUND', message: 'None' }), { status: 404 });
      }
      if (url.endsWith('/api/assistant/chat')) {
        expect(init?.method).toBe('POST');
        const headers = new Headers(init?.headers);
        expect(headers.get('Authorization')).toBe('Bearer jwt-admin');
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(encoder.encode(ssePayload));
            controller.close();
          },
        });
        return new Response(stream, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
      }
      if (url.endsWith('/api/assistant/sessions/sess-stream-1/proposals')) {
        return new Response(
          JSON.stringify([makeProposal({ proposalId: 99, sessionId: 'sess-stream-1', targetId: 8 })]),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/assistant/proposals/99')) {
        return new Response(
          JSON.stringify(
            makeProposal({
              proposalId: 99,
              sessionId: 'sess-stream-1',
              targetId: 8,
              proposedReason: 'High velocity freeze',
            })
          ),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<AssistantScreen session={ADMIN_SESSION} onAuthExpired={vi.fn()} />);

    await user.type(screen.getByLabelText(/assistant prompt/i), 'Freeze account 8');
    await user.click(screen.getByRole('button', { name: 'Send' }));

    await waitFor(() => {
      expect(screen.getByText('Proposal created. Please confirm.')).toBeInTheDocument();
    });
    await waitFor(() => {
      expect(screen.getByRole('dialog')).toBeInTheDocument();
    });
    expect(screen.getByTestId('proposal-target')).toHaveTextContent('Account #8');
    expect(screen.getByTestId('proposal-ai-reason')).toHaveTextContent('High velocity freeze');
  });
});
