import type { RailView } from './components/AppRail';

export type AppRoute = { view: RailView; id: string | null; page?: number; folder?: string };

export function readRoute(): AppRoute {
  const path = window.location.pathname.replace(/\/$/, '');
  const detail = /^\/(chat|notes)(?:\/([a-zA-Z0-9_-]+))?$/.exec(path);
  if (detail) return { view: detail[1] === 'chat' ? 'chat' : 'notes', id: detail[2] ?? null };
  const library = /^\/library(?:\/([a-zA-Z0-9_-]+))?$/.exec(path);
  if (library) {
    const search = new URLSearchParams(window.location.search);
    const page = Number(search.get('page'));
    const folder = search.get('folder') ?? '';
    return { view: 'library', id: library[1] ?? null, page: Number.isSafeInteger(page) && page > 0 ? page : 1,
      folder: /^[a-zA-Z0-9_-]+$/.test(folder) ? folder : undefined };
  }
  if (path === '/graph') return { view: 'graph', id: null };
  if (path === '/review') return { view: 'review', id: null };
  if (path === '/terms') return { view: 'terms', id: null };
  if (path === '/chief-of-staff') return { view: 'chief-of-staff', id: null };
  if (path === '/profile') return { view: 'profile', id: null };
  if (path === '/tasks' || path === '/calendar') return { view: path.slice(1) as 'tasks' | 'calendar', id: null };
  return { view: 'chat', id: null };
}

export function routePath({ view, id, page, folder }: AppRoute): string {
  const detail = id === null ? `/${view}` : `/${view}/${encodeURIComponent(id)}`;
  if (view !== 'library') return detail;
  const query = new URLSearchParams();
  if (id && page && page > 1) query.set('page', String(page));
  if (folder && folder !== 'all') query.set('folder', folder);
  return query.size ? `${detail}?${query}` : detail;
}
