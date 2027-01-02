import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AccountsScreen } from '../components/AccountsScreen';
import type { AuthSession } from '../types';

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

const ADMIN_SESSION: AuthSession = {
  accessToken: 'jwt-admin',
  tokenType: 'Bearer',
  expiresInSeconds: 3600,
  username: 'admin',
  clientId: 'admin',
  role: 'ADMIN',
};

const CLIENT_SESSION: AuthSession = {
  accessToken: 'jwt-client',
  tokenType: 'Bearer',
  expiresInSeconds: 3600,
  username: 'client',
  clientId: 'client-1',
  role: 'CLIENT',
};

describe('AccountsScreen client owner selection', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('shows client user dropdown for ADMIN instead of free-text input and submits selected clientId', async () => {
    let submittedBody: Record<string, unknown> | null = null;
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      if (url.startsWith('/api/accounts') && method === 'GET') {
        return jsonResponse({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false });
      }
      if (url === '/api/users/clients' && method === 'GET') {
        return jsonResponse([
          { id: 3, username: 'client', clientId: 'client-1', enabled: true },
          { id: 4, username: 'alice', clientId: 'client-alice', enabled: true },
        ]);
      }
      if (url === '/api/accounts' && method === 'POST') {
        submittedBody = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return jsonResponse(
          {
            id: 12,
            accountType: 'CUSTOMER_WALLET',
            currency: 'USD',
            ownerClientId: 'client-alice',
            status: 'ACTIVE',
            system: false,
            allowNegative: false,
            balanceMinor: 0,
            createdAt: '2026-12-30T10:00:00Z',
          },
          201
        );
      }
      throw new Error(`Unexpected request: ${method} ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<AccountsScreen session={ADMIN_SESSION} onAuthExpired={vi.fn()} />);

    const createSection = within(screen.getByRole('region', { name: 'Create account' }));
    const ownerSelect = await createSection.findByLabelText('Owner Client');
    expect(ownerSelect.tagName).toBe('SELECT');
    expect(createSection.queryByPlaceholderText(/defaults to caller/i)).not.toBeInTheDocument();

    await waitFor(() => {
      expect(screen.getByRole('option', { name: 'alice (client-alice)' })).toBeInTheDocument();
    });

    // Submitting without choosing an owner is blocked client-side before sending POST
    await user.click(screen.getByRole('button', { name: /create account/i }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/select an existing client user/i);
    expect(submittedBody).toBeNull();

    // Selecting an existing client creates the account with that ownerClientId
    await user.selectOptions(ownerSelect, 'client-alice');
    await user.click(screen.getByRole('button', { name: /create account/i }));

    await waitFor(() => {
      expect(submittedBody).toEqual({
        accountType: 'CUSTOMER_WALLET',
        currency: 'USD',
        ownerClientId: 'client-alice',
      });
    });
    expect(await screen.findByRole('status')).toHaveTextContent(/Account #12.*created/i);
  });

  it('does not fetch client directory or render owner selector for CLIENT role', async () => {
    const requestedUrls: string[] = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      requestedUrls.push(url);
      if (url.startsWith('/api/accounts') && (!init?.method || init.method === 'GET')) {
        return jsonResponse({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false });
      }
      if (url === '/api/accounts' && init?.method === 'POST') {
        return jsonResponse(
          {
            id: 15,
            accountType: 'CUSTOMER_WALLET',
            currency: 'USD',
            ownerClientId: 'client-1',
            status: 'ACTIVE',
            system: false,
            allowNegative: false,
            balanceMinor: 0,
            createdAt: '2026-12-30T10:00:00Z',
          },
          201
        );
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<AccountsScreen session={CLIENT_SESSION} onAuthExpired={vi.fn()} />);

    await waitFor(() => {
      expect(screen.getByText(/no accounts found/i)).toBeInTheDocument();
    });
    expect(requestedUrls).not.toContain('/api/users/clients');
    const createSection = within(screen.getByRole('region', { name: 'Create account' }));
    expect(createSection.queryByLabelText(/owner client/i)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /create account/i }));
    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent(/Account #15.*created/i);
    });
  });
});
