import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { TransfersExplorerScreen } from '../components/TransfersExplorerScreen';
import type { AuthSession } from '../types';

const ADMIN_SESSION: AuthSession = {
  accessToken: 'jwt-admin',
  tokenType: 'Bearer',
  expiresInSeconds: 3600,
  username: 'admin',
  clientId: 'admin',
  role: 'ADMIN',
};

describe('transfers idempotency retry and double-submit prevention', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('reuses the same Idempotency-Key on retry and assigns a fresh key for a new transfer', async () => {
    let keySeq = 0;
    const nextKey = () => `idemp-key-${++keySeq}`;

    let transferCall = 0;
    const seenKeys: string[] = [];

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.startsWith('/api/transactions')) {
        return new Response(
          JSON.stringify({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/transfers')) {
        transferCall += 1;
        const headers = new Headers(init?.headers);
        seenKeys.push(headers.get('Idempotency-Key') ?? '');

        if (transferCall === 1) {
          return new Response(
            JSON.stringify({ code: 'INTERNAL_ERROR', message: 'Temporary failure' }),
            { status: 500, headers: { 'Content-Type': 'application/json' } }
          );
        }
        return new Response(
          JSON.stringify({
            id: 100 + transferCall,
            status: 'POSTED',
            reversesTransactionId: null,
            memo: 'test',
            createdBy: 'admin',
            createdAt: '2026-12-31T08:00:00Z',
            entries: [],
          }),
          { status: 201, headers: { 'Content-Type': 'application/json' } }
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(
      <TransfersExplorerScreen
        session={ADMIN_SESSION}
        onAuthExpired={vi.fn()}
        generateKey={nextKey}
      />
    );

    expect(screen.getByTestId('idempotency-key-display')).toHaveTextContent('idemp-key-1');

    await user.type(screen.getByLabelText(/source account id/i), '1');
    await user.type(screen.getByLabelText(/destination account id/i), '2');
    await user.type(screen.getByLabelText(/amount \(major units/i), '25.50');
    await user.type(screen.getByLabelText(/memo \(optional/i), 'Payroll batch');

    // Attempt 1 fails -> error shown, Retry Transfer keeps exact same key idemp-key-1
    await user.click(screen.getByRole('button', { name: /submit transfer/i }));
    await waitFor(() => {
      expect(screen.getByRole('alert')).toHaveTextContent(/temporary failure/i);
    });
    expect(screen.getByTestId('idempotency-key-display')).toHaveTextContent('idemp-key-1');

    // Retry keeps idemp-key-1 and succeeds, then rotates key to idemp-key-2 for the next transfer
    await user.click(screen.getByRole('button', { name: /retry transfer/i }));
    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent(/transfer #102 posted/i);
    });
    expect(seenKeys[0]).toBe('idemp-key-1');
    expect(seenKeys[1]).toBe('idemp-key-1');
    expect(screen.getByTestId('idempotency-key-display')).toHaveTextContent('idemp-key-2');

    // Submitting a brand-new transfer uses idemp-key-2 (and rotates to idemp-key-3 after)
    await user.click(screen.getByRole('button', { name: /submit transfer/i }));
    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent(/transfer #103 posted/i);
    });
    expect(seenKeys[2]).toBe('idemp-key-2');
    expect(screen.getByTestId('idempotency-key-display')).toHaveTextContent('idemp-key-3');
  });

  it('prevents double submits while a transfer request is still in flight', async () => {
    let resolveTransfer: (resp: Response) => void = () => {};
    let transferPosts = 0;

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.startsWith('/api/transactions')) {
        return new Response(
          JSON.stringify({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.endsWith('/api/transfers')) {
        transferPosts += 1;
        return await new Promise<Response>((resolve) => {
          resolveTransfer = resolve;
        });
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(
      <TransfersExplorerScreen
        session={ADMIN_SESSION}
        onAuthExpired={vi.fn()}
        generateKey={() => 'fixed-in-flight-key'}
      />
    );

    await user.type(screen.getByLabelText(/source account id/i), '1');
    await user.type(screen.getByLabelText(/destination account id/i), '2');
    await user.type(screen.getByLabelText(/amount \(major units/i), '10.00');

    const submitBtn = screen.getByRole('button', { name: /submit transfer/i });
    await user.dblClick(submitBtn);

    expect(submitBtn).toBeDisabled();
    expect(transferPosts).toBe(1);

    resolveTransfer(
      new Response(
        JSON.stringify({
          id: 55,
          status: 'POSTED',
          reversesTransactionId: null,
          memo: null,
          createdBy: 'admin',
          createdAt: '2026-12-31T08:00:00Z',
          entries: [],
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    );
    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent(/transfer #55 posted/i);
    });
  });
});
