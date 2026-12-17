import { useEffect, useState } from 'react';
import { fetchNoteImageBlob } from '../api/client';

/** 通过带会话标记的 fetch 加载受保护的笔记图片。 */
export default function RichImage({ src, alt }: { src: string; alt?: string }) {
  const [blobUrl, setBlobUrl] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let objectUrl: string | null = null;
    let cancelled = false;
    if (!src.startsWith('/api/')) {
      setBlobUrl(src);
      return () => undefined;
    }
    void (async () => {
      try {
        const url = await fetchNoteImageBlob(src);
        if (cancelled) {
          URL.revokeObjectURL(url);
          return;
        }
        objectUrl = url;
        setBlobUrl(url);
      } catch {
        if (!cancelled) {
          setFailed(true);
        }
      }
    })();
    return () => {
      cancelled = true;
      if (objectUrl !== null) {
        URL.revokeObjectURL(objectUrl);
      }
    };
  }, [src]);

  if (failed) {
    return <span className="muted">[图片加载失败]</span>;
  }
  if (blobUrl === null) {
    return <span className="muted">[图片加载中…]</span>;
  }
  return <img className="md-image" src={blobUrl} alt={alt ?? ''} draggable={false} />;
}
