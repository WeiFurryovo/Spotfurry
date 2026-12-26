(() => {
  "use strict";
  if (window !== window.top || !/^\/spotfurry\/[a-f0-9-]{36}$/.test(location.pathname)) return;
  const port = browser.runtime.connectNative("spotfurry");
  const send = payload => document.dispatchEvent(new CustomEvent("spotfurry:page", { detail: JSON.stringify(payload) }));
  port.onMessage.addListener(send);
  port.onDisconnect.addListener(() => send({ type: "close" }));
  document.addEventListener("spotfurry:watch", event => {
    if (event.target !== document || typeof event.detail !== "string" || event.detail.length > 4096) return;
    let payload;
    try { payload = JSON.parse(event.detail); } catch { return; }
    if (payload?.type) port.postMessage(payload);
  });
})();
