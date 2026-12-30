import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import './styles.css';
import './workspace.css';
import './collections.css';
import './motion.css';
import './components/choice-menu.css';
import { applyTheme, readTheme } from './theme';
import './buttonMotion.css';
import { installButtonMotion } from './buttonMotion';
import { installPointerParallax } from './parallax';

applyTheme(readTheme());
const disposeMotion = installButtonMotion();
const disposeParallax = installPointerParallax();
if (import.meta.hot) import.meta.hot.dispose(() => {
  disposeMotion();
  disposeParallax();
});

const root = document.getElementById('root');
if (!root) {
  throw new Error('找不到 #root 挂载点');
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
