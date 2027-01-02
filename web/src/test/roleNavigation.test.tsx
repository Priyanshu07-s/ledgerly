import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

describe('role-aware navigation, in-memory JWT, expired login, and rate-limit states', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    localStorage.clear();
    sessionStorage.clear();
  });

  it('keeps JWT in memory only and tailors navigation for CLIENT role', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/api/auth/login')) {
        return jsonResponse({
          accessToken: 'jwt-client-memory-only',
          tokenType: 'Bearer',
          expiresInSeconds: 3600,
          username: 'client',
          clientId: 'client-1',
          role: 'CLIENT',
        });
      }
      if (url.startsWith('/api/accounts')) {
        return jsonResponse({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false });
      }
      if (url.startsWith('/api/assistant/sessions')) {
        return jsonResponse([]);
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<App />);

    await user.type(screen.getByLabelText(/username/i), 'client');
    await user.type(screen.getByLabelText(/password/i), 'client-pass');
    await user.click(screen.getByRole('button', { name: /sign in/i }));

    await waitFor(() => {
      expect(screen.getByRole('navigation', { name: /primary navigation/i })).toBeInTheDocument();
    });

    // Token must NOT touch browser persistent storage or cookies
    expect(localStorage.length).toBe(0);
    expect(sessionStorage.length).toBe(0);
    expect(document.cookie).toBe('');

    // CLIENT sees Accounts, Transfers & Explorer, Assistant — NEVER Review Queue or Reconciliation
    expect(screen.getByRole('button', { name: 'Accounts' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Transfers & Explorer' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Assistant' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Review Queue' })).not.toBeInTheDocument();

    // Switching to Assistant for CLIENT shows no reconciliation panel
    await user.click(screen.getByRole('button', { name: 'Assistant' }));
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Assistant' })).toBeInTheDocument();
    });
    expect(screen.queryByLabelText(/reconciliation status panel/i)).not.toBeInTheDocument();
  });

  it('shows Review Queue and Reconciliation for ANALYST while hiding mutating controls', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/api/auth/login')) {
        return jsonResponse({
          accessToken: 'jwt-analyst',
          tokenType: 'Bearer',
          expiresInSeconds: 3600,
          username: 'analyst',
          clientId: 'analyst',
          role: 'ANALYST',
        });
      }
      if (url.startsWith('/api/accounts')) {
        return jsonResponse({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false });
      }
      if (url.startsWith('/api/assistant/sessions')) {
        return jsonResponse([]);
      }
      if (url.endsWith('/api/reconciliation/latest')) {
        return jsonResponse({ code: 'NOT_FOUND', message: 'None yet' }, 404);
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<App />);

    await user.type(screen.getByLabelText(/username/i), 'analyst');
    await user.type(screen.getByLabelText(/password/i), 'analyst-pass');
    await user.click(screen.getByRole('button', { name: /sign in/i }));

    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Review Queue' })).toBeInTheDocument();
    });
    expect(screen.getByRole('button', { name: 'Assistant & Reconciliation' })).toBeInTheDocument();
    // ANALYST cannot create accounts
    expect(screen.queryByLabelText('Create account')).not.toBeInTheDocument();

    // Open Assistant & Reconciliation -> shows empty reconciliation state, no Run Reconciliation button
    await user.click(screen.getByRole('button', { name: 'Assistant & Reconciliation' }));
    await waitFor(() => {
      expect(screen.getByText(/no reconciliation runs recorded yet/i)).toBeInTheDocument();
    });
    expect(screen.queryByRole('button', { name: /run reconciliation/i })).not.toBeInTheDocument();
  });

  it('shows rate-limit banner on 429 and expired-login state on 401', async () => {
    let accountsCalls = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/api/auth/login')) {
        return jsonResponse(
          { code: 'RATE_LIMITED', message: 'Too many attempts' },
          429,
          { 'Retry-After': '60' }
        );
      }
      if (url.startsWith('/api/accounts')) {
        accountsCalls += 1;
        if (accountsCalls === 1) {
          return jsonResponse({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0, hasNext: false });
        }
        return jsonResponse({ code: 'UNAUTHORIZED', message: 'Expired' }, 401);
      }
      if (url.endsWith('/api/users/clients')) {
        return jsonResponse([{ id: 3, username: 'client', clientId: 'client-1', enabled: true }]);
      }
      throw new Error(`Unexpected URL: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    render(<App />);

    // 429 rate-limit message on login
    await user.type(screen.getByLabelText(/username/i), 'admin');
    await user.type(screen.getByLabelText(/password/i), 'bad');
    await user.click(screen.getByRole('button', { name: /sign in/i }));
    await waitFor(() => {
      expect(screen.getByRole('alert')).toHaveTextContent(/rate limit exceeded.*60s/i);
    });

    // Now allow login to succeed, then return 401 on Refresh to verify expired-login screen state
    fetchMock.mockImplementationOnce(async () =>
      jsonResponse({
        accessToken: 'jwt-admin',
        tokenType: 'Bearer',
        expiresInSeconds: 3600,
        username: 'admin',
        clientId: 'admin',
        role: 'ADMIN',
      })
    );
    await user.click(screen.getByRole('button', { name: /sign in/i }));
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Accounts' })).toBeInTheDocument();
    });

    await user.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => {
      expect(screen.getByRole('alert')).toHaveTextContent(/session has expired/i);
    });
    expect(screen.getByRole('button', { name: /sign in/i })).toBeInTheDocument();
  });
});
