import { useEffect, type Dispatch, type SetStateAction } from 'react';
import { ApiRequestError, getLibraryFile, type LibraryFile } from '../api/client';

export function filesFromClipboard(clipboard: DataTransfer): File[] {
  const direct = Array.from(clipboard.files ?? []);
  return direct.length ? direct : Array.from(clipboard.items ?? [])
    .filter((item) => item.kind === 'file')
    .map((item) => item.getAsFile())
    .filter((item): item is File => item !== null);
}

export const filing = (file: LibraryFile) => file.status === 'pending' || file.status === 'processing';

export function useAttachmentStatus(files: LibraryFile[], setFiles: Dispatch<SetStateAction<LibraryFile[]>>) {
  const pending = files.filter(filing).map(({ id }) => id).join(',');
  useEffect(() => {
    if (!pending) return;
    let active = true;
    const ids = pending.split(',');
    async function refresh() {
      const results = await Promise.allSettled(ids.map(getLibraryFile));
      if (!active) return;
      setFiles((current) => current.map((file) => {
        const result = results[ids.indexOf(file.id)];
        if (result?.status === 'fulfilled') return result.value;
        if (result?.status === 'rejected' && result.reason instanceof ApiRequestError && result.reason.status === 404) {
          return { ...file, status: 'failed' };
        }
        return file;
      }));
    }
    const timer = window.setInterval(() => void refresh(), 1200);
    return () => { active = false; window.clearInterval(timer); };
  }, [pending, setFiles]);
}
