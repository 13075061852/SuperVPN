(() => {
  const observer = new MutationObserver(() => {
    if (!document.querySelector('.rail nav')) return;
    observer.disconnect();
    requestAnimationFrame(() => requestAnimationFrame(() => {
      const ts = Date.now();
      if (window.__TAURI__) window.__TAURI__.core.invoke('client', { method: 'qaReady', payload: ts });
      else window.__benchmarkReady(ts);
    }));
  });
  observer.observe(document, { childList: true, subtree: true });
})();
