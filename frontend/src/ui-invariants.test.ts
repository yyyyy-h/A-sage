import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

// 直接读源文件：Vite 对 `?raw` 的 CSS 会返回空串，不能用。
const css = readFileSync(join(process.cwd(), 'src', 'styles.css'), 'utf8');

/**
 * UI 不变量：把"犯过两次的同类错误"钉成断言。
 *
 * 这些不是样式偏好，而是**曾经真的坏过的地方**：
 * · 富文本固定高度会裁切长笔记或产生内层滚动条
 * · [hidden] 被全局 input 样式覆盖 → 文件选择器外露（第二次）
 * · 笔记页居中导致开编辑器时左右跳（第三次）
 *
 * 只要有人再改回去，这里先红。
 */
function rule(selector: string): string {
  const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = css.match(new RegExp(`${escaped}\\s*\\{([^}]*)\\}`));
  expect(match, `样式里找不到 ${selector}`).not.toBeNull();
  return (match as RegExpMatchArray)[1];
}

describe('CSS 不变量', () => {
  it('[hidden] 必须真的隐藏（作者样式会盖掉浏览器默认）', () => {
    const block = rule('[hidden]');
    expect(block).toContain('display: none');
    expect(block).toContain('!important');
  });

  it('阅读和编辑的正文随内容增长，长笔记由页面滚动', () => {
    const block = rule('.rich-content');
    expect(block).toMatch(/(?:^|\n)\s*height:\s*auto/);
    expect(block).toContain('max-height: none');
    expect(block).toContain('overflow: visible');
    expect(block).toContain('min-height: max(clamp(');
    expect(rule('.rich-editor.readonly .rich-content')).toContain('min-height: var(--note-canvas-bottom, 0px)');
  });

  it('右栏与编辑器外层直接使用页面背景', () => {
    for (const selector of ['.note-content-pane', '.rich-editor']) {
      expect(rule(selector)).not.toMatch(/background:|box-shadow:|border:|overflow:\s*hidden/);
    }
  });

  it('笔记页固定靠左并铺满宽度，不居中也不留大空白', () => {
    // 必须用能赢过 .app.wide 的复合选择器，否则改了也不生效（踩过一次）
    const block = rule('.app.wide.notes-page');
    expect(block).toContain('margin-left: 0');
    expect(block).toContain('max-width: none');
    expect(block).not.toContain('margin: 0 auto');
  });

  it('滚动时画笔层保持在固定工具栏下方', () => {
    expect(rule('.rich-toolbar')).toContain('position: sticky');
    expect(rule('.note-canvas-body')).toContain('isolation: isolate');
  });

  it('富文本工具栏不被拉伸（align-items 不能是 stretch）', () => {
    expect(rule('.rich-toolbar')).toContain('align-items: center');
  });

  it('笔记是三栏布局（笔记本 / 列表 / 正文）', () => {
    const block = rule('.notes-3col');
    expect(block).toContain('grid-template-columns');
    expect(block).toContain('232px');
    expect(block).toContain('360px');
  });
});

describe('导航不变量', () => {
  it('当前对话整行使用浅色强调底，标题和删除按钮透出同一背景', () => {
    expect(rule('.conv-list li.active')).toContain('background: var(--accent-weak)');
    expect(rule('.conv-item')).toContain('background: transparent');
    expect(rule('.conv-delete')).toContain('background: transparent');
  });

  it('展开与折叠布局共用导航定义，资料库不在对话列表重复', () => {
    const app = readFileSync(join(process.cwd(), 'src', 'App.tsx'), 'utf8');
    expect(app).toContain('<ConversationSidebar');
    expect(app).toContain('<WorkspaceLinks');
    // 侧栏里不应再出现知识库分区
    const sidebar = readFileSync(
      join(process.cwd(), 'src', 'views', 'ConversationSidebar.tsx'), 'utf8');
    expect(sidebar).not.toContain('知识库');
  });
});
