import ChoiceMenu from '../components/ChoiceMenu';
import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, FileText, Folder, Search, Upload, Download } from 'lucide-react';
import {
  createLibraryFolder, deleteLibraryFile, deleteLibraryFolder, getLibraryFile, getLibraryPage, libraryFileUrl,
  listLibraryFiles, listLibraryFolders, moveLibraryFile, renameLibraryFolder, retryLibraryFile,
  uploadLibraryFile, type LibraryFile, type LibraryFolder, type LibraryPage,
} from '../api/client';

export const LIBRARY_FILE_ACCEPT = '.pdf,.doc,.docx,.ppt,.pptx,.xls,.xlsx,.txt,.png,.jpg,.jpeg,.gif,.webp';
const statuses = { pending: '等待解析', processing: '正在解析', ready: '可用', failed: '解析失败' };
const errorText = (cause: unknown) => cause instanceof Error ? cause.message : '操作失败，请重试';

function useFolders(revision = 0) {
  const [items, setItems] = useState<LibraryFolder[]>([]);
  const [error, setError] = useState('');
  useEffect(() => {
    let current = true;
    void listLibraryFolders().then((folders) => {
      if (current) { setItems(folders); setError(''); }
    }).catch((cause) => { if (current) setError(errorText(cause)); });
    return () => { current = false; };
  }, [revision]);
  return { items, error };
}

function folderTree(items: LibraryFolder[]) {
  const byParent = new Map<string | null, LibraryFolder[]>();
  for (const item of items) {
    const siblings = byParent.get(item.parentId) ?? [];
    siblings.push(item);
    byParent.set(item.parentId, siblings);
  }
  const result: (LibraryFolder & { depth: number; path: string })[] = [];
  function add(parent: string | null, depth: number, prefix: string) {
    for (const folder of byParent.get(parent) ?? []) {
      const path = prefix ? `${prefix} / ${folder.name}` : folder.name;
      result.push({ ...folder, depth, path });
      add(folder.id, depth + 1, path);
    }
  }
  add(null, 0, '');
  return result;
}

function FolderNav({ folders, active, onChange }: {
  folders: ReturnType<typeof folderTree>;
  active: string;
  onChange: (id: string) => void;
}) {
  return (
    <nav className="document-library-folders" aria-label="知识库文件夹">
      <div className="document-library-folder-filters">
        <button type="button" aria-current={active === 'all' ? 'page' : undefined} onClick={() => onChange('all')}>全部文件</button>
        <button type="button" aria-current={active === 'unfiled' ? 'page' : undefined} onClick={() => onChange('unfiled')}>未归类</button>
      </div>
      {folders.length > 0 && <ul>
        {folders.map(({ id, name, depth, path }) => (
          <li key={id}>
            <button type="button" aria-current={active === id ? 'page' : undefined} title={path}
              style={{ paddingInlineStart: `${8 + Math.min(depth, 8) * 12}px` }} onClick={() => onChange(id)}>
              <Folder size={16} strokeWidth={1.6} aria-hidden="true" />
              <span>{name}</span>
            </button>
          </li>
        ))}
      </ul>}
    </nav>
  );
}

function FileList({ onSelect, selected, selectReady, revision = 0, folder = 'all', title }: {
  onSelect: (file: LibraryFile) => void;
  selected?: string | null;
  selectReady?: boolean;
  revision?: number;
  folder?: string;
  title?: string;
}) {
  const [query, setQuery] = useState('');
  const [offset, setOffset] = useState(0);
  const [result, setResult] = useState<{ items: LibraryFile[]; hasMore: boolean }>();
  const [error, setError] = useState('');

  useEffect(() => {
    let active = true;
    let timer: number;
    async function refresh() {
      try {
        const next = await listLibraryFiles(query.trim(), offset, folder);
        if (!active) return;
        setError('');
        setResult(next);
        if (next.items.some((file) => file.status === 'processing' || file.status === 'pending')) {
          timer = window.setTimeout(refresh, 1500);
        }
      } catch (cause) {
        if (active) setError(errorText(cause));
      }
    }
    timer = window.setTimeout(refresh, query ? 250 : 0);
    return () => { active = false; window.clearTimeout(timer); };
  }, [query, offset, revision, folder]);

  return (
    <section className={`document-library-browser${title ? ' collection-list' : ''}`} aria-label="文件列表">
      {title && <h2 className="collection-list-title" title={title}>{title}</h2>}
      <label className="collection-search"><Search size={15} aria-hidden="true" />
      <input type="search" className="document-library-search" value={query} maxLength={200}
             aria-label="搜索知识库" placeholder="搜索文件名或正文"
             onChange={(event) => { setQuery(event.target.value); setOffset(0); }} /></label>
      {error && <p role="alert" className="tone-warn">{error}</p>}
      {!result && !error && <p role="status" className="muted">正在读取文件…</p>}
      {result?.items.length === 0 && <p className="muted">{query ? '没有匹配的文件' : '这里还没有文件'}</p>}
      <ul className="document-library-list">
        {result?.items.map((file) => (
          <li key={file.id}>
            <button type="button" className="document-library-row" aria-current={selected === file.id ? 'true' : undefined}
                    disabled={selectReady && file.status !== 'ready'} onClick={() => onSelect(file)}>
              <span className="document-library-extension">{file.name.split('.').at(-1)?.toUpperCase()}</span>
              <span className="document-library-file-name">{file.name}</span>
              {file.status !== 'ready' && <small>{statuses[file.status]}</small>}
            </button>
          </li>
        ))}
      </ul>
      {(offset > 0 || result?.hasMore) && <div className="document-library-actions">
        <button type="button" className="ghost" disabled={offset === 0} onClick={() => setOffset(offset - 50)}>上一批</button>
        <button type="button" className="ghost" disabled={!result?.hasMore} onClick={() => setOffset(offset + 50)}>下一批</button>
      </div>}
    </section>
  );
}

export function LibraryPicker({ onPick, onClose }: { onPick: (file: LibraryFile) => void; onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [folder, setFolder] = useState('all');
  const folders = useFolders();
  useEffect(() => {
    const element = dialog.current;
    element?.showModal?.();
    return () => element?.close?.();
  }, []);
  return (
    <dialog className="document-library-picker" ref={dialog} aria-label="从知识库选择"
            onCancel={(event) => { event.preventDefault(); onClose(); }}>
      <header><h2>从知识库选择</h2><button type="button" className="ghost" onClick={onClose}>关闭</button></header>
      <FolderNav folders={folderTree(folders.items)} active={folder} onChange={setFolder} />
      {folders.error && <p role="alert" className="tone-warn">无法读取文件夹，仍可浏览全部文件。</p>}
      <FileList key={folder} folder={folder} onSelect={onPick} selectReady />
    </dialog>
  );
}

export default function LibraryView({ id, page, folder, onSelect, onLogout }: {
  id: string | null;
  page: number;
  folder: string;
  onSelect: (id: string | null, page?: number, folder?: string) => void;
  onLogout?: () => void;
}) {
  const upload = useRef<HTMLInputElement>(null);
  const layout = useRef<HTMLDivElement>(null);
  const previewPane = useRef<HTMLElement>(null);
  const [current, setCurrent] = useState<LibraryFile>();
  const [read, setRead] = useState<LibraryPage>();
  const [image, setImage] = useState<string>();
  const [revision, setRevision] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [detailError, setDetailError] = useState('');
  const [removing, setRemoving] = useState(false);
  const [folderRevision, setFolderRevision] = useState(0);
  const [folderEdit, setFolderEdit] = useState<'create' | 'rename'>();
  const [folderName, setFolderName] = useState('');
  const [folderError, setFolderError] = useState('');
  const [folderBusy, setFolderBusy] = useState(false);
  const [moving, setMoving] = useState(false);
  const folders = useFolders(folderRevision);
  const tree = folderTree(folders.items);
  const activeFolder = tree.find((item) => item.id === folder);

  useEffect(() => {
    if (layout.current) layout.current.scrollTop = 0;
    if (previewPane.current) previewPane.current.scrollTop = 0;
  }, [id, page]);

  function select(fileId: string | null, pageNumber = 1, target = folder) {
    onSelect(fileId, pageNumber, target);
  }

  function changeFolder(target: string) {
    setFolderEdit(undefined);
    setFolderError('');
    select(null, 1, target);
  }

  async function saveFolder() {
    const name = folderName.trim();
    if (!name || !folderEdit) return;
    setFolderBusy(true);
    setFolderError('');
    try {
      if (folderEdit === 'rename' && activeFolder) {
        await renameLibraryFolder(activeFolder.id, name);
        setFolderEdit(undefined);
      } else {
        const created = await createLibraryFolder(name, activeFolder?.id ?? null);
        changeFolder(created.id);
      }
      setFolderRevision((value) => value + 1);
    } catch (cause) {
      setFolderError(errorText(cause));
    } finally {
      setFolderBusy(false);
    }
  }

  async function removeFolder(target: LibraryFolder) {
    setFolderBusy(true);
    setFolderError('');
    try {
      await deleteLibraryFolder(target.id);
      setFolderRevision((value) => value + 1);
      changeFolder(target.parentId ?? 'all');
    } catch (cause) {
      setFolderError(errorText(cause));
    } finally {
      setFolderBusy(false);
    }
  }

  async function moveFile(file: LibraryFile, target: string) {
    setMoving(true);
    setDetailError('');
    try {
      const moved = await moveLibraryFile(file.id, target || null);
      setCurrent(moved);
      setRevision((value) => value + 1);
      select(file.id, page, folder === 'all' ? 'all' : target || 'unfiled');
    } catch (cause) {
      setDetailError(errorText(cause));
    } finally {
      setMoving(false);
    }
  }

  useEffect(() => {
    setCurrent(undefined);
    setDetailError('');
    setRemoving(false);
    if (id === null) return;
    let alive = true;
    let timer: number;
    async function refresh(fileId: string) {
      try {
        const file = await getLibraryFile(fileId);
        if (!alive) return;
        setCurrent(file);
        if (file.status === 'pending' || file.status === 'processing') {
          timer = window.setTimeout(() => void refresh(fileId), 1500);
        }
      } catch (cause) {
        if (alive) setDetailError(errorText(cause));
      }
    }
    void refresh(id);
    return () => { alive = false; window.clearTimeout(timer); };
  }, [id, revision]);

  const readyId = current?.status === 'ready' && current.id === id ? current.id : null;
  const imageId = current?.mime.startsWith('image/') && current.id === id ? current.id : null;
  useEffect(() => {
    setRead(undefined);
    let alive = true;
    if (readyId) void getLibraryPage(readyId, page).then(([value]) => {
      if (alive) setRead(value);
    }).catch((cause) => { if (alive) setDetailError(errorText(cause)); });
    return () => { alive = false; };
  }, [readyId, page]);

  useEffect(() => {
    setImage(undefined);
    if (!imageId) return;
    let alive = true;
    let objectUrl: string | undefined;
    void libraryFileUrl(imageId).then((url) => {
      if (!alive) return URL.revokeObjectURL(url);
      objectUrl = url;
      setImage(url);
    }).catch((cause) => { if (alive) setDetailError(errorText(cause)); });
    return () => { alive = false; if (objectUrl) URL.revokeObjectURL(objectUrl); };
  }, [imageId]);

  async function addFiles(files: File[]) {
    setBusy(true);
    setError('');
    let uploaded: LibraryFile | undefined;
    const errors = [];
    for (const file of files) {
      try { uploaded = await uploadLibraryFile(file, activeFolder?.id); }
      catch (cause) { errors.push(`${file.name} · ${errorText(cause)}`); }
    }
    setError(errors.join('\n'));
    setBusy(false);
    setRevision((value) => value + 1);
    if (uploaded) select(uploaded.id);
  }

  async function download(file: LibraryFile) {
    try {
      const url = await libraryFileUrl(file.id);
      const link = document.createElement('a');
      link.href = url;
      link.download = file.name;
      link.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (cause) {
      setDetailError(errorText(cause));
    }
  }

  async function changeFile(file: LibraryFile, action: 'retry' | 'delete') {
    setRemoving(false);
    setDetailError('');
    try {
      if (action === 'retry') await retryLibraryFile(file.id);
      else { await deleteLibraryFile(file.id); select(null); }
      setRevision((value) => value + 1);
    } catch (cause) {
      setDetailError(errorText(cause));
    }
  }

  return (
    <main className="document-library collection-workbench">
      <header className="collection-header">
        <h1>个人知识库</h1>
        <div className="collection-inline">
          <button type="button" className="primary collection-action" disabled={busy} onClick={() => upload.current?.click()}
            title="PDF、Word、PPT、Excel、TXT 和图片，单个文件最大 25 MB">
            <Upload size={15} aria-hidden="true" />{busy ? '正在上传…' : '上传文件'}
          </button>
          {onLogout && <button type="button" className="ghost" onClick={onLogout}>退出登录</button>}
        </div>
        <input type="file" hidden multiple ref={upload} accept={LIBRARY_FILE_ACCEPT} onChange={(event) => {
          const files = Array.from(event.currentTarget.files ?? []);
          event.currentTarget.value = '';
          if (files.length) void addFiles(files);
        }} />
      </header>
      {error && <p role="alert" className="tone-warn document-library-extracted">{error}</p>}
      <div ref={layout} className={`collection-grid${id ? ' collection-show-detail' : ''}`}>
        <aside className="document-library-folders-panel collection-nav">
            <div className="document-library-folder-header">
              <h2>文件夹</h2>
              <button type="button" className="ghost" disabled={folderBusy}
                      onClick={() => { setFolderEdit('create'); setFolderName(''); setFolderError(''); }}>
                {activeFolder ? '+ 子文件夹' : '+ 新建文件夹'}
              </button>
            </div>
            <FolderNav folders={tree} active={folder} onChange={changeFolder} />
            {activeFolder && !folderEdit && <div className="document-library-folder-controls">
              <button type="button" className="ghost" disabled={folderBusy}
                onClick={() => { setFolderEdit('rename'); setFolderName(activeFolder.name); setFolderError(''); }}>重命名</button>
              <button type="button" className="ghost" disabled={folderBusy}
                onClick={() => void removeFolder(activeFolder)}>删除空文件夹</button>
            </div>}
            {folderEdit && <form className="document-library-folder-editor" onSubmit={(event) => { event.preventDefault(); void saveFolder(); }}>
              <input aria-label="文件夹名称" placeholder="文件夹名称" maxLength={80} autoFocus
                value={folderName} onChange={(event) => setFolderName(event.target.value)} />
              <div className="document-library-folder-controls">
                <button type="submit" className="primary" disabled={folderBusy || !folderName.trim()}>保存</button>
                <button type="button" className="ghost" disabled={folderBusy} onClick={() => setFolderEdit(undefined)}>取消</button>
              </div>
            </form>}
            {(folderError || folders.error) && <p role="alert" className="tone-warn">{folderError || folders.error}</p>}
        </aside>
        <FileList key={folder} folder={folder} revision={revision} selected={id} onSelect={(file) => select(file.id)}
          title={activeFolder?.name ?? (folder === 'unfiled' ? '未归类' : '全部文件')} />
        <article ref={previewPane} className="document-library-detail collection-content">
          {id && <button type="button" className="ghost collection-back" onClick={() => select(null)}>
            <ArrowLeft size={15} aria-hidden="true" />返回文件列表
          </button>}
          {detailError && <p role="alert" className="tone-warn">{detailError}</p>}
          {id === null && <div className="collection-empty"><FileText size={24} strokeWidth={1.4} aria-hidden="true" /><p>选择一个文件</p></div>}
          {current && current.id === id && <>
            <header className="collection-document-heading">
              <div><h2>{current.name}</h2>
                <p className="muted">{current.status !== 'ready' && `${statuses[current.status]} · `}{Math.max(1, Math.round(current.size / 1024))} KB
                  {current.pageCount > 1 && ` · ${current.pageCount} 页`}</p>
              </div>
              <button type="button" className="ghost collection-action" onClick={() => void download(current)}>
                <Download size={15} aria-hidden="true" />下载原文件
              </button>
            </header>
            <div className="collection-file-controls">
              <div className="document-library-location">
                所在文件夹
                <ChoiceMenu label="所在文件夹" value={current.folderId ?? ''} disabled={moving}
                  options={[{ value: '', label: '未归类' }, ...tree.map((item) => ({ value: item.id, label: item.path }))]}
                  onChange={(folderId) => void moveFile(current, folderId)} />
              </div>
              {current.status === 'failed' && <button type="button" className="ghost" onClick={() => void changeFile(current, 'retry')}>重试解析</button>}
              <button type="button" className="ghost" onClick={() => setRemoving(true)}>删除</button>
            </div>
            {removing && <div className="document-library-actions" role="group" aria-label="确认删除">
              <span>从知识库删除该文件？</span>
              <button type="button" className="ghost" onClick={() => setRemoving(false)}>取消</button>
              <button type="button" className="ghost" onClick={() => void changeFile(current, 'delete')}>确认删除</button>
            </div>}
            {current.warning && <p role="status" className="muted">{current.warning}</p>}
            {image && <img className="document-library-image" src={image} alt={current.name} />}
            {current.status === 'ready' && <>
              {current.pageCount > 1 && <nav className="document-library-actions" aria-label="文件页码">
                <button type="button" className="ghost" disabled={page <= 1} onClick={() => select(current.id, page - 1)}>上一页</button>
                <label>第 <input aria-label="页码" type="number" min={1} max={current.pageCount} value={page} onChange={(event) => {
                  const next = event.currentTarget.valueAsNumber;
                  if (Number.isInteger(next) && next >= 1 && next <= current.pageCount) select(current.id, next);
                }} /> / {current.pageCount} 页</label>
                <button type="button" className="ghost" disabled={page >= current.pageCount} onClick={() => select(current.id, page + 1)}>下一页</button>
              </nav>}
              {read?.text && <p className="document-library-extracted">{read.text}</p>}
              {read && !read.text && !image && <p className="muted">该页没有提取到文字，可以在对话中查看原页。</p>}
            </>}
          </>}
        </article>
      </div>
    </main>
  );
}
