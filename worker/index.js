/**
 * ============================================================
 * MangaVision 翻译中转服务 (Cloudflare Worker)
 * ============================================================
 *
 * 存在意义：
 * 2026 年当前，所有"免 Key 免费翻译接口"在国内直连基本全废：
 * - Google translate_a 返回 429（IP 级限流）
 * - MyMemory 每日额度极小
 * - Lingva 公共实例 503
 * - LibreTranslate 已改收费
 * - 百度/有道需 CID 签名
 *
 * 本服务部署在 Cloudflare 边缘节点，用**独立的出口 IP**访问这些上游，
 * 绕开本地 IP 的限流，并对多引擎做自动切换与熔断。
 *
 * 接口：
 *   POST /   { "text": "...", "from": "ja", "to": "zh-CN" }
 *   返回     { "text": "译文", "engine": "google", "cached": false }
 *
 * 也兼容 GET ?text=...&from=ja&to=zh-CN（方便浏览器直接测）
 */

const UPSTREAMS = [
  {
    // 【2026-12-04 实测可用】
    // client=at 是 Android 客户端标识，实测返回 200 并正确翻译；
    // 而 client=gtx 已被 Google 对该 IP 段限流返回 429。
    id: 'google_at',
    name: 'Google (at)',
    build: (text, from, to) =>
      `https://translate.googleapis.com/translate_a/single?client=at&sl=${from}&tl=${to}&dt=t&q=${encodeURIComponent(text)}`,
    parse: (raw) => {
      try {
        const arr = JSON.parse(raw);
        const segs = arr[0];
        if (!Array.isArray(segs)) return null;
        let out = '';
        for (const s of segs) {
          if (Array.isArray(s) && typeof s[0] === 'string') out += s[0];
        }
        return out.trim() || null;
      } catch { return null; }
    },
  },
  {
    // Android 专用客户端标识，作为第二备用
    id: 'google_dict',
    name: 'Google (dict)',
    build: (text, from, to) =>
      `https://translate.google.com/translate_a/single?client=gtx&sl=${from}&tl=${to}&dt=t&q=${encodeURIComponent(text)}`,
    parse: (raw) => {
      try {
        const arr = JSON.parse(raw);
        const segs = arr[0];
        if (!Array.isArray(segs)) return null;
        let out = '';
        for (const s of segs) {
          if (Array.isArray(s) && typeof s[0] === 'string') out += s[0];
        }
        return out.trim() || null;
      } catch { return null; }
    },
  },
  {
    id: 'google_clients5',
    name: 'Google clients5',
    build: (text, from, to) =>
      `https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=${from}&tl=${to}&q=${encodeURIComponent(text)}`,
    parse: (raw) => {
      try {
        const j = JSON.parse(raw);
        if (Array.isArray(j) && Array.isArray(j[0])) return j[0][0];
        if (Array.isArray(j) && typeof j[0] === 'string') return j[0];
        return null;
      } catch { return null; }
    },
  },
  {
    id: 'mymemory',
    name: 'MyMemory',
    build: (text, from, to) =>
      `https://api.mymemory.translated.net/get?q=${encodeURIComponent(text)}&langpair=${from}|${to}`,
    parse: (raw) => {
      try {
        const j = JSON.parse(raw);
        const t = j?.responseData?.translatedText;
        if (!t) return null;
        if (String(t).includes('MYMEMORY WARNING')) return null;
        if (String(t).includes('INVALID')) return null;
        return String(t).trim() || null;
      } catch { return null; }
    },
  },
  {
    id: 'lingva',
    name: 'Lingva',
    build: (text, from, to) =>
      `https://lingva.ml/api/v1/${from}/${to.split('-')[0]}/${encodeURIComponent(text)}`,
    parse: (raw) => {
      try {
        const j = JSON.parse(raw);
        return j?.translation ? String(j.translation).trim() : null;
      } catch { return null; }
    },
  },
];

// 熔断状态（每个 Worker 实例独立，靠 isolate 复用）
const health = new Map();

function isOpen(id) {
  const h = health.get(id);
  return h && h.fails >= 2 && Date.now() - h.at < 60_000;
}

function markOk(id) { health.set(id, { fails: 0, at: Date.now() }); }
function markFail(id) {
  const h = health.get(id) || { fails: 0, at: Date.now() };
  h.fails += 1;
  h.at = Date.now();
  health.set(id, h);
}

/** 带超时的 fetch，避免卡死 */
async function fetchWithTimeout(url, ms = 6000) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), ms);
  try {
    return await fetch(url, {
      signal: ctrl.signal,
      headers: {
        'User-Agent':
          'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
        Accept: '*/*',
        'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
      },
    });
  } finally {
    clearTimeout(timer);
  }
}

async function translate(text, from, to) {
  // 语言代码归一化
  const f = (from || 'auto').toLowerCase();
  const t = normalizeTarget(to || 'zh-CN');

  const errors = [];

  for (const up of UPSTREAMS) {
    if (isOpen(up.id)) {
      errors.push(`${up.name}: 熔断中`);
      continue;
    }
    try {
      const resp = await fetchWithTimeout(up.build(text, f, t));
      if (!resp.ok) {
        markFail(up.id);
        errors.push(`${up.name}: HTTP ${resp.status}`);
        continue;
      }
      const raw = await resp.text();
      const parsed = up.parse(raw);
      if (parsed) {
        markOk(up.id);
        return { text: parsed, engine: up.name, errors };
      }
      markFail(up.id);
      errors.push(`${up.name}: 解析失败`);
    } catch (e) {
      markFail(up.id);
      errors.push(`${up.name}: ${e.message ? e.message.slice(0, 40) : 'error'}`);
    }
  }

  return { text: null, engine: null, errors };
}

function normalizeTarget(to) {
  const map = {
    'zh-cn': 'zh-CN',
    'zh-hans': 'zh-CN',
    'zh-tw': 'zh-TW',
    zh: 'zh-CN',
    chs: 'zh-CN',
    cht: 'zh-TW',
    jp: 'ja',
    jpn: 'ja',
    ko: 'ko',
    kor: 'ko',
    en: 'en',
    eng: 'en',
  };
  return map[to.toLowerCase()] || to;
}

function corsHeaders() {
  return {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type',
    'Content-Type': 'application/json; charset=utf-8',
  };
}

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: corsHeaders(),
  });
}

export default {
  async fetch(request) {
    const url = new URL(request.url);

    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    // 健康检查
    if (url.pathname === '/health') {
      return json({ ok: true, upstreams: UPSTREAMS.map((u) => u.name) });
    }

    let text = '';
    let from = 'auto';
    let to = 'zh-CN';

    if (request.method === 'POST') {
      try {
        const body = await request.json();
        text = body.text || body.q || '';
        from = body.from || body.source_lang || 'auto';
        to = body.to || body.target_lang || 'zh-CN';
      } catch {
        return json({ error: 'invalid json' }, 400);
      }
    } else {
      text = url.searchParams.get('text') || url.searchParams.get('q') || '';
      from = url.searchParams.get('from') || 'auto';
      to = url.searchParams.get('to') || 'zh-CN';
    }

    if (!text || !text.trim()) {
      return json({ error: 'text is required' }, 400);
    }

    // 单次长度上限，防止滥用
    if (text.length > 2000) {
      text = text.slice(0, 2000);
    }

    const t0 = Date.now();
    const result = await translate(text, from, to);
    const cost = Date.now() - t0;

    if (!result.text) {
      return json(
        {
          error: 'all upstreams failed',
          detail: result.errors,
          ms: cost,
        },
        503
      );
    }

    return json({
      text: result.text,
      engine: result.engine,
      ms: cost,
      // 调试信息：告诉你哪些引擎这次失败了
      failed: result.errors.length ? result.errors : undefined,
    });
  },
};
