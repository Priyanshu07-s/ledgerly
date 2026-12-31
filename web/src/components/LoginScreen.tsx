import { useRef, useState } from 'react';
import { login } from '../api/client';
import type { AuthSession } from '../types';
import { StatusBanner, bannerFromError, type BannerState } from './StatusBanner';

interface LoginScreenProps {
  expiredMessage: string | null;
  onLoginSuccess: (session: AuthSession) => void;
}

export function LoginScreen({ expiredMessage, onLoginSuccess }: LoginScreenProps) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [banner, setBanner] = useState<BannerState | null>(null);
  const inFlightRef = useRef(false);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }
    if (!username.trim() || !password) {
      setBanner({ kind: 'error', message: 'Username and password are required.' });
      return;
    }

    inFlightRef.current = true;
    setSubmitting(true);
    setBanner(null);
    try {
      const session = await login(username.trim(), password);
      onLoginSuccess(session);
    } catch (err) {
      setBanner(bannerFromError(err));
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  return (
    <section className="login-container" aria-label="Sign in">
      <div className="card login-card">
        <h1>Ledgerly</h1>
        <p className="muted">Sign in to access your role-scoped ledger workspace. Tokens stay in memory only.</p>

        {expiredMessage ? (
          <StatusBanner banner={{ kind: 'expired', message: expiredMessage }} />
        ) : null}
        <StatusBanner banner={banner} />

        <form onSubmit={handleSubmit} className="stack">
          <label className="field">
            <span>Username</span>
            <input
              type="text"
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              autoComplete="username"
              placeholder="admin / analyst / client"
              disabled={submitting}
            />
          </label>
          <label className="field">
            <span>Password</span>
            <input
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete="current-password"
              disabled={submitting}
            />
          </label>
          <button type="submit" className="btn btn-primary" disabled={submitting}>
            {submitting ? 'Signing in...' : 'Sign In'}
          </button>
        </form>
      </div>
    </section>
  );
}
