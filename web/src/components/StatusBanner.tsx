import { ApiHttpError } from '../api/client';

export interface BannerState {
  kind: 'error' | 'rate-limit' | 'expired' | 'success' | 'info';
  message: string;
}

export function bannerFromError(err: unknown): BannerState {
  if (err instanceof ApiHttpError) {
    if (err.isExpiredAuth) {
      return { kind: 'expired', message: err.message };
    }
    if (err.isRateLimited) {
      return { kind: 'rate-limit', message: err.message };
    }
    return { kind: 'error', message: `${err.code}: ${err.message}` };
  }
  if (err instanceof Error) {
    return { kind: 'error', message: err.message };
  }
  return { kind: 'error', message: 'An unexpected error occurred.' };
}

export function StatusBanner({ banner }: { banner: BannerState | null }) {
  if (!banner) {
    return null;
  }
  return (
    <div
      role={banner.kind === 'error' || banner.kind === 'rate-limit' || banner.kind === 'expired' ? 'alert' : 'status'}
      className={`banner banner-${banner.kind}`}
    >
      {banner.message}
    </div>
  );
}
