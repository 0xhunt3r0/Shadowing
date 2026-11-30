/* Shadowing core: pure logic (caption parsing, sentence building, scoring). Works in browser and Node. */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Core = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  const PASS = 80; // same pass threshold as the original app (SHADOW_PASS = 80)
  const MAX_MINUTES = 20; // original: "Please use videos up to 20 minutes."

  function extractVideoId(input) {
    if (!input) return null;
    const s = String(input).trim();
    if (/^[\w-]{11}$/.test(s)) return s;
    try {
      const u = new URL(/^https?:\/\//i.test(s) ? s : 'https://' + s);
      const h = u.hostname.replace(/^www\.|^m\./, '');
      if (h === 'youtu.be') { const id = u.pathname.slice(1).split('/')[0]; return /^[\w-]{11}$/.test(id) ? id : null; }
      if (h.endsWith('youtube.com') || h.endsWith('youtube-nocookie.com')) {
        const v = u.searchParams.get('v');
        if (v && /^[\w-]{11}$/.test(v)) return v;
        const m = u.pathname.match(/\/(embed|shorts|live|v)\/([\w-]{11})/);
        if (m) return m[2];
      }
    } catch (e) {}
    return null;
  }

  function cleanText(t) {
    return String(t || '')
      .replace(/\[[^\]]*\]|\([^)]*\)|♪[^♪]*♪|♪/g, ' ') // [Music], (laughs)
      .replace(/&gt;&gt;|>>/g, ' ')
      .replace(/&amp;/g, '&').replace(/&#39;|&apos;/g, "'").replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
      .replace(/\s+/g, ' ').trim();
  }

  // ---- caption parsers -> segments [{start,end,text,words?:[{w,t0,t1}]}] (seconds)
  function parseJson3(json) {
    const out = [];
    (json.events || []).forEach(ev => {
      if (!ev.segs) return;
      const base = (ev.tStartMs || 0) / 1000;
      const dur = (ev.dDurationMs || 0) / 1000;
      const hasOffsets = ev.segs.some(s => s.tOffsetMs != null);
      const words = [];
      ev.segs.forEach((sg, i) => {
        const txt = cleanText(sg.utf8);
        if (!txt) return;
        const t0 = base + (sg.tOffsetMs || 0) / 1000;
        txt.split(' ').forEach(w => words.push({ w, t0, t1: null, exact: hasOffsets }));
      });
      if (!words.length) return;
      out.push({ start: base, end: base + (dur || 2), text: words.map(w => w.w).join(' '), words: hasOffsets ? words : null });
    });
    return out;
  }

  function tsToSec(s) {
    const m = String(s).trim().replace(',', '.').match(/^(?:(\d+):)?(\d+):(\d+(?:\.\d+)?)$/);
    if (!m) return null;
    return (+(m[1] || 0)) * 3600 + (+m[2]) * 60 + parseFloat(m[3]);
  }

  // SRT / VTT / "0:12 text" lines
  function parseTextCaptions(raw) {
    const text = String(raw || '').replace(/\r/g, '');
    const out = [];
    const cueRe = /(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3})\s*-->\s*(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3})[^\n]*\n([\s\S]*?)(?=\n\s*\n|$)/g;
    let m;
    while ((m = cueRe.exec(text))) {
      const t = cleanText(m[3].replace(/<[^>]+>/g, ' '));
      if (t) out.push({ start: tsToSec(m[1]), end: tsToSec(m[2]), text: t });
    }
    if (out.length) return out;
    // "m:ss text" per line
    const lines = text.split('\n').map(l => l.trim()).filter(Boolean);
    const stamped = [];
    lines.forEach(l => {
      const mm = l.match(/^\[?(\d{1,2}:\d{2}(?::\d{2})?)\]?\s+(.*)$/);
      if (mm) stamped.push({ start: tsToSec(mm[1]), text: cleanText(mm[2]) });
    });
    if (stamped.length >= 2) {
      stamped.forEach((s, i) => { s.end = i + 1 < stamped.length ? stamped[i + 1].start : s.start + 4; });
      return stamped.filter(s => s.text);
    }
    return [];
  }

  // ---- build sentences with per-word timing
  function buildSentences(segments) {
    const words = [];
    segments.forEach((seg, si) => {
      const ws = seg.words ? seg.words.slice() : seg.text.split(' ').filter(Boolean).map(w => ({ w }));
      if (!ws.length) return;
      if (seg.words) {
        ws.forEach((x, i) => { x.t1 = i + 1 < ws.length ? ws[i + 1].t0 : seg.end; });
      } else {
        const total = ws.reduce((a, x) => a + x.w.length + 1, 0);
        let t = seg.start; const span = Math.max(0.3, seg.end - seg.start);
        ws.forEach(x => { const d = span * (x.w.length + 1) / total; x.t0 = t; x.t1 = t + d; t += d; });
      }
      ws.forEach(x => words.push({ w: x.w, t0: x.t0, t1: Math.max(x.t1, x.t0 + 0.05) }));
    });
    const sentences = [];
    let cur = [];
    const flush = () => {
      if (!cur.length) return;
      sentences.push({
        text: cur.map(x => x.w).join(' '),
        start: Math.max(0, cur[0].t0 - 0.1),
        end: cur[cur.length - 1].t1 + 0.25,
        words: cur.map(x => ({ w: x.w, t0: x.t0, t1: x.t1 }))
      });
      cur = [];
    };
    words.forEach((w, i) => {
      cur.push(w);
      const next = words[i + 1];
      const endsSentence = /[.?!…]["')\]]*$/.test(w.w) && !/^(mr|mrs|ms|dr|st|vs|etc)\.$/i.test(w.w);
      const gap = next ? next.t0 - w.t1 : 99;
      if (endsSentence && cur.length >= 3) flush();
      else if (cur.length >= 30 || (cur.length >= 18 && /[,;:]$/.test(w.w))) flush();
      else if (cur.length >= 5 && gap > 1.1) flush();
    });
    flush();
    // merge tiny trailing fragments into previous sentence
    const merged = [];
    sentences.forEach(s => {
      const prev = merged[merged.length - 1];
      if (prev && s.words.length < 3 && prev.words.length + s.words.length <= 34) {
        prev.text += ' ' + s.text; prev.end = s.end; prev.words = prev.words.concat(s.words);
      } else merged.push(s);
    });
    // ensure no overlap with next start
    merged.forEach((s, i) => { const n = merged[i + 1]; if (n && s.end > n.start) s.end = Math.max(s.start + 0.5, n.start); });
    return merged;
  }

  function guessLevel(sentences, durationSec) {
    const n = sentences.reduce((a, s) => a + s.words.length, 0);
    const span = sentences.length ? sentences[sentences.length - 1].end - sentences[0].start : durationSec || 1;
    const wps = n / Math.max(span, 1);
    const avg = n / Math.max(sentences.length, 1);
    const score = wps + avg / 20;
    return score < 2.4 ? 'beginner' : score < 3.2 ? 'intermediate' : 'advanced';
  }

  // ---- scoring
  function normWords(s) {
    return String(s || '').toLowerCase().replace(/[’‘`]/g, "'").replace(/&/g, ' and ')
      .replace(/[^a-z0-9'\s-]/g, ' ').replace(/-/g, ' ').split(/\s+/).filter(Boolean).map(w => w.replace(/^'+|'+$/g, '')).filter(Boolean);
  }
  const NUM = { zero: '0', one: '1', two: '2', three: '3', four: '4', five: '5', six: '6', seven: '7', eight: '8', nine: '9', ten: '10' };
  function canon(w) { return NUM[w] || w; }

  // returns {score, results:[{word, ok}]} aligned to the displayed (target) words
  function score(target, spoken) {
    const displayed = String(target).split(/\s+/).filter(Boolean);
    const tn = displayed.map(d => canon(normWords(d).join('')));
    const sn = normWords(spoken).map(canon);
    const n = tn.length, m = sn.length;
    const dp = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
    for (let i = 1; i <= n; i++) for (let j = 1; j <= m; j++)
      dp[i][j] = tn[i - 1] && tn[i - 1] === sn[j - 1] ? dp[i - 1][j - 1] + 1 : Math.max(dp[i - 1][j], dp[i][j - 1]);
    const ok = new Array(n).fill(false);
    let i = n, j = m;
    while (i > 0 && j > 0) {
      if (tn[i - 1] && tn[i - 1] === sn[j - 1]) { ok[i - 1] = true; i--; j--; }
      else if (dp[i - 1][j] >= dp[i][j - 1]) i--; else j--;
    }
    const scorable = tn.filter(Boolean).length || 1;
    const hit = ok.filter(Boolean).length;
    return { score: Math.round(100 * hit / scorable), results: displayed.map((w, k) => ({ word: w, ok: ok[k] || !tn[k] })) };
  }

  return { PASS, MAX_MINUTES, extractVideoId, cleanText, parseJson3, parseTextCaptions, buildSentences, guessLevel, normWords, score };
});
