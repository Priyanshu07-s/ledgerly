import { useCallback, useState } from 'react';
import { AccountsScreen } from './components/AccountsScreen';
import { AssistantScreen } from './components/AssistantScreen';
import { LoginScreen } from './components/LoginScreen';
import { ReviewQueueScreen } from './components/ReviewQueueScreen';
import { TransfersExplorerScreen } from './components/TransfersExplorerScreen';
import type { AuthSession, UserRole } from './types';

export type DashboardTab = 'accounts' | 'transfers' | 'reviews' | 'assistant';

export interface NavItem {
  id: DashboardTab;
  label: string;
}

export function getNavItemsForRole(role: UserRole): NavItem[] {
  const items: NavItem[] = [
    { id: 'accounts', label: 'Accounts' },
    { id: 'transfers', label: 'Transfers & Explorer' },
  ];
  if (role === 'ADMIN' || role === 'ANALYST') {
    items.push({ id: 'reviews', label: 'Review Queue' });
    items.push({ id: 'assistant', label: 'Assistant & Reconciliation' });
  } else {
    items.push({ id: 'assistant', label: 'Assistant' });
  }
  return items;
}

export function App() {
  // JWT stays in React memory only (never localStorage, sessionStorage, or cookies).
  const [session, setSession] = useState<AuthSession | null>(null);
  const [activeTab, setActiveTab] = useState<DashboardTab>('accounts');
  const [expiredMessage, setExpiredMessage] = useState<string | null>(null);

  const handleAuthExpired = useCallback(() => {
    setSession(null);
    setActiveTab('accounts');
    setExpiredMessage('Your session has expired. Please sign in again.');
  }, []);

  function handleLoginSuccess(nextSession: AuthSession) {
    setSession(nextSession);
    setActiveTab('accounts');
    setExpiredMessage(null);
  }

  function handleLogout() {
    setSession(null);
    setActiveTab('accounts');
    setExpiredMessage(null);
  }

  if (!session) {
    return <LoginScreen expiredMessage={expiredMessage} onLoginSuccess={handleLoginSuccess} />;
  }

  const navItems = getNavItemsForRole(session.role);
  const resolvedTab = navItems.some((item) => item.id === activeTab) ? activeTab : 'accounts';

  return (
    <div className="app-shell">
      <header className="top-bar">
        <div className="brand-group">
          <strong>Ledgerly</strong>
          <span className="pill">{session.role}</span>
          <span className="muted">
            {session.username} ({session.clientId})
          </span>
        </div>

        <nav aria-label="Primary navigation" className="nav-tabs">
          {navItems.map((item) => (
            <button
              key={item.id}
              type="button"
              className={`nav-tab ${resolvedTab === item.id ? 'active' : ''}`}
              onClick={() => setActiveTab(item.id)}
            >
              {item.label}
            </button>
          ))}
        </nav>

        <button type="button" className="btn btn-secondary" onClick={handleLogout}>
          Sign Out
        </button>
      </header>

      <main className="main-content">
        {resolvedTab === 'accounts' ? (
          <AccountsScreen session={session} onAuthExpired={handleAuthExpired} />
        ) : null}
        {resolvedTab === 'transfers' ? (
          <TransfersExplorerScreen session={session} onAuthExpired={handleAuthExpired} />
        ) : null}
        {resolvedTab === 'reviews' && (session.role === 'ADMIN' || session.role === 'ANALYST') ? (
          <ReviewQueueScreen session={session} onAuthExpired={handleAuthExpired} />
        ) : null}
        {resolvedTab === 'assistant' ? (
          <AssistantScreen session={session} onAuthExpired={handleAuthExpired} />
        ) : null}
      </main>
    </div>
  );
}

export default App;
