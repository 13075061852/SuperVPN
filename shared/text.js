export function decodeBase64(value, fatal = false) {
  const normalized = value.replace(/-/g, '+').replace(/_/g, '/');
  if (typeof globalThis.nativeDecode === 'function') {
    const text = globalThis.nativeDecode(normalized, fatal);
    if (text === null || text === undefined) throw new Error('编码无效');
    return text;
  }
  return new TextDecoder('utf-8', { fatal }).decode(Uint8Array.from(atob(normalized), c => c.charCodeAt(0)));
}
