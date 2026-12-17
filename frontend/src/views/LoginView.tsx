import { useState } from 'react';
import { login, notifySessionChange } from '../api/client';
import { WorkspaceMark } from '../components/AppRail';

/** 登录页。注册已关闭（D9），账号只能由管理入口创建。 */
export default function LoginView({ onLoggedIn }: { onLoggedIn: (username: string) => void }) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(event: React.FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const result = await login(username, password);
      notifySessionChange();
      onLoggedIn(result.user.username);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="app narrow login-page">
      <h1 className="login-brand"><WorkspaceMark />A-sage</h1>
      <p>The Loyal Minister of a Tyrant</p>
      <p className="hint">注册已关闭。账号需由管理入口创建。</p>
      <form className="card" onSubmit={submit}>
        <label>
          用户名
          <input
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            autoComplete="username"
            required
          />
        </label>
        <label>
          密码
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            autoComplete="current-password"
            required
          />
        </label>
        {error !== null && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
        <button className="primary" type="submit" disabled={busy}>
          {busy ? '登录中…' : '登录'}
        </button>
      </form>
    </main>
  );
}
