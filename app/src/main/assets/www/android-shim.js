/* Bridges the web app to native Android: captions/translation over HTTP and speech recognition. */
(function () {
  if (!window.Android) return;
  const pending = {}; let n = 0;
  window.__native = (id, json) => { const p = pending[id]; if (p) { delete pending[id]; p(json); } };
  const realFetch = window.fetch.bind(window);
  const call = (kind, args) => new Promise(res => {
    const id = ++n;
    pending[id] = json => res(new Response(json, { status: 200, headers: { 'Content-Type': 'application/json' } }));
    window.Android[kind](id, ...args);
  });
  window.fetch = function (input, init) {
    const url = typeof input === 'string' ? input : input.url;
    if (url.indexOf('/api/transcript') === 0) return call('transcript', [new URL(url, location.href).searchParams.get('v')]);
    if (url.indexOf('/api/translate') === 0) { const u = new URL(url, location.href); return call('translate', [u.searchParams.get('tl'), u.searchParams.get('lines')]); }
    return realFetch(input, init);
  };

  // SpeechRecognition shim backed by android.speech.SpeechRecognizer
  let current = null;
  class NativeSR {
    constructor() { this.lang = 'en-US'; this.interimResults = true; this.continuous = false; this.maxAlternatives = 1; }
    start() { current = this; window.Android.startListening(); }
    stop() { window.Android.stopListening(); }
    abort() { current = null; window.Android.cancelListening(); }
  }
  window.SpeechRecognition = window.webkitSpeechRecognition = NativeSR;
  window.__sr = (type, text) => {
    const r = current; if (!r) return;
    if (type === 'partial' || type === 'final') {
      const item = { 0: { transcript: text }, length: 1, isFinal: type === 'final' };
      if (r.onresult) r.onresult({ results: [item], resultIndex: 0 });
    } else if (type === 'error') { if (r.onerror) r.onerror({ error: text }); }
    else if (type === 'end') { current = null; if (r.onend) r.onend(); }
  };
})();
