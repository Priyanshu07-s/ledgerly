import { useCallback, useEffect, useRef, useState } from 'react';
import { createAccount, freezeAccount, listAccounts, listClientUsers, unfreezeAccount } from '../api/client';
import type {
  AccountResult,
  AccountStatus,
  AccountType,
  AuthSession,
  ClientUserSummary,
  PageResponse,
} from '../types';
import { formatMinorUnits } from '../utils/money';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface AccountsScreenProps {
  session: AuthSession;
  onAuthExpired: () => void;
}

export function AccountsScreen({ session, onAuthExpired }: AccountsScreenProps) {
  const isAdmin = session.role === 'ADMIN';
  const canReadAll = session.role === 'ADMIN' || session.role === 'ANALYST';
  const canCreate = session.role === 'ADMIN' || session.role === 'CLIENT';

  const [pageData, setPageData] = useState<PageResponse<AccountResult> | null>(null);
  const [page, setPage] = useState(0);
  const [statusFilter, setStatusFilter] = useState<AccountStatus | ''>('');
  const [typeFilter, setTypeFilter] = useState<AccountType | ''>('');
  const [ownerFilter, setOwnerFilter] = useState('');
  const [loading, setLoading] = useState(true);
  const [banner, setBanner] = useState<BannerState | null>(null);

  const [createType, setCreateType] = useState<AccountType>('CUSTOMER_WALLET');
  const [createCurrency, setCreateCurrency] = useState('USD');
  const [createOwner, setCreateOwner] = useState('');
  const [clientUsers, setClientUsers] = useState<ClientUserSummary[]>([]);
  const [loadingClients, setLoadingClients] = useState(false);
  const [creating, setCreating] = useState(false);
  const createInFlightRef = useRef(false);
  const [busyAccountId, setBusyAccountId] = useState<number | null>(null);

  const loadClientUsers = useCallback(async () => {
    if (!isAdmin) {
      return;
    }
    setLoadingClients(true);
    try {
      const users = await listClientUsers(session.accessToken, onAuthExpired);
      setClientUsers(users);
    } catch (err) {
      setBanner((prev) => prev ?? bannerFromError(err));
    } finally {
      setLoadingClients(false);
    }
  }, [isAdmin, session.accessToken, onAuthExpired]);

  const loadAccounts = useCallback(async () => {
    setLoading(true);
    try {
      const result = await listAccounts(
        session.accessToken,
        {
          page,
          size: 20,
          status: statusFilter,
          accountType: typeFilter,
          ownerClientId: canReadAll ? ownerFilter : undefined,
        },
        onAuthExpired
      );
      setPageData(result);
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      setLoading(false);
    }
  }, [session.accessToken, page, statusFilter, typeFilter, ownerFilter, canReadAll, onAuthExpired]);

  useEffect(() => {
    void loadAccounts();
  }, [loadAccounts]);

  useEffect(() => {
    if (isAdmin) {
      void loadClientUsers();
    } else {
      setClientUsers([]);
    }
  }, [isAdmin, loadClientUsers]);

  async function handleCreateAccount(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (createInFlightRef.current) {
      return;
    }
    const currency = createCurrency.trim().toUpperCase();
    if (!/^[A-Z]{3}$/.test(currency)) {
      setBanner({ kind: 'error', message: 'Currency must be a 3-letter uppercase ISO code (e.g. USD).' });
      return;
    }
    if (isAdmin && !createOwner) {
      setBanner({ kind: 'error', message: 'Please select an existing client user as account owner.' });
      return;
    }

    createInFlightRef.current = true;
    setCreating(true);
    setBanner(null);
    try {
      const created = await createAccount(
        session.accessToken,
        {
          accountType: createType,
          currency,
          ownerClientId: isAdmin ? createOwner : undefined,
        },
        onAuthExpired
      );
      setBanner({
        kind: 'success',
        message: `Account #${created.id} (${created.currency} ${created.accountType}) created.`,
      });
      setCreateOwner('');
      await loadAccounts();
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      createInFlightRef.current = false;
      setCreating(false);
    }
  }

  async function handleToggleFreeze(account: AccountResult) {
    if (busyAccountId !== null) {
      return;
    }
    setBusyAccountId(account.id);
    setBanner(null);
    try {
      const updated =
        account.status === 'ACTIVE'
          ? await freezeAccount(session.accessToken, account.id, onAuthExpired)
          : await unfreezeAccount(session.accessToken, account.id, onAuthExpired);
      setBanner({
        kind: 'success',
        message: `Account #${updated.id} status changed to ${updated.status}.`,
      });
      await loadAccounts();
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      setBusyAccountId(null);
    }
  }

  return (
    <div className="screen-stack">
      <div className="screen-header">
        <h2>Accounts</h2>
        <button
          type="button"
          className="btn btn-secondary"
          onClick={() => {
            void loadAccounts();
            if (isAdmin) {
              void loadClientUsers();
            }
          }}
          disabled={loading}
        >
          Refresh
        </button>
      </div>

      <StatusBanner banner={banner} />

      {canCreate ? (
        <section className="card" aria-label="Create account">
          <h3>Create Account</h3>
          <form onSubmit={handleCreateAccount} className="inline-form">
            <label className="field">
              <span>Type</span>
              <select
                value={createType}
                onChange={(e) => setCreateType(e.target.value as AccountType)}
                disabled={creating}
              >
                <option value="CUSTOMER_WALLET">CUSTOMER_WALLET</option>
                <option value="ASSET">ASSET</option>
                <option value="LIABILITY">LIABILITY</option>
              </select>
            </label>
            <label className="field">
              <span>Currency</span>
              <input
                type="text"
                maxLength={3}
                value={createCurrency}
                onChange={(e) => setCreateCurrency(e.target.value)}
                disabled={creating}
              />
            </label>
            {isAdmin ? (
              <label className="field">
                <span>Owner Client</span>
                <select
                  value={createOwner}
                  onChange={(e) => setCreateOwner(e.target.value)}
                  disabled={creating || loadingClients}
                >
                  <option value="">
                    {loadingClients
                      ? 'Loading client users...'
                      : clientUsers.length === 0
                      ? 'No client users available'
                      : 'Select client user...'}
                  </option>
                  {clientUsers.map((client) => (
                    <option key={client.id} value={client.clientId}>
                      {client.username} ({client.clientId})
                    </option>
                  ))}
                </select>
              </label>
            ) : null}
            <button type="submit" className="btn btn-primary" disabled={creating}>
              {creating ? 'Creating...' : 'Create Account'}
            </button>
          </form>
        </section>
      ) : null}

      <section className="card" aria-label="Accounts list">
        <div className="filter-bar">
          <label className="field">
            <span>Status</span>
            <select
              value={statusFilter}
              onChange={(e) => {
                setPage(0);
                setStatusFilter(e.target.value as AccountStatus | '');
              }}
            >
              <option value="">All</option>
              <option value="ACTIVE">ACTIVE</option>
              <option value="FROZEN">FROZEN</option>
            </select>
          </label>
          <label className="field">
            <span>Account Type</span>
            <select
              value={typeFilter}
              onChange={(e) => {
                setPage(0);
                setTypeFilter(e.target.value as AccountType | '');
              }}
            >
              <option value="">All</option>
              <option value="CUSTOMER_WALLET">CUSTOMER_WALLET</option>
              <option value="ASSET">ASSET</option>
              <option value="LIABILITY">LIABILITY</option>
            </select>
          </label>
          {canReadAll ? (
            <label className="field">
              <span>Owner Client ID</span>
              <input
                type="text"
                value={ownerFilter}
                onChange={(e) => {
                  setPage(0);
                  setOwnerFilter(e.target.value);
                }}
                placeholder="Filter owner..."
              />
            </label>
          ) : null}
        </div>

        {loading ? (
          <p className="state-box">Loading accounts...</p>
        ) : !pageData || pageData.items.length === 0 ? (
          <p className="state-box">No accounts found for the selected filters.</p>
        ) : (
          <>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>ID</th>
                    <th>Owner</th>
                    <th>Type</th>
                    <th>Status</th>
                    <th>Balance</th>
                    <th>Flags</th>
                    {isAdmin ? <th>Action</th> : null}
                  </tr>
                </thead>
                <tbody>
                  {pageData.items.map((acc) => (
                    <tr key={acc.id}>
                      <td>#{acc.id}</td>
                      <td>{acc.ownerClientId}</td>
                      <td>{acc.accountType}</td>
                      <td>
                        <span className={`pill pill-${acc.status.toLowerCase()}`}>{acc.status}</span>
                      </td>
                      <td className="mono">{formatMinorUnits(acc.balanceMinor, acc.currency)}</td>
                      <td>{acc.system ? 'SYSTEM' : 'STANDARD'}</td>
                      {isAdmin ? (
                        <td>
                          {acc.system ? (
                            <span className="muted">Protected</span>
                          ) : (
                            <button
                              type="button"
                              className="btn btn-small"
                              disabled={busyAccountId === acc.id}
                              onClick={() => void handleToggleFreeze(acc)}
                            >
                              {busyAccountId === acc.id
                                ? 'Updating...'
                                : acc.status === 'ACTIVE'
                                ? 'Freeze'
                                : 'Unfreeze'}
                            </button>
                          )}
                        </td>
                      ) : null}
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
    </div>
  );
}
