(() => {
  const TOKEN_KEY = 'projcast_token';
  let ws = null;
  let lastState = {};
  let authToken = localStorage.getItem(TOKEN_KEY) || '';

  function bootstrapTokenFromHash() {
    if (location.hash && location.hash.startsWith('#token=')) {
      const candidate = decodeURIComponent(location.hash.slice('#token='.length)).trim();
      if (candidate) {
        authToken = candidate;
        localStorage.setItem(TOKEN_KEY, candidate);
      }
      history.replaceState(null, '', '/');
    }
  }

  function showPairCard(visible, message = '') {
    document.getElementById('pairCard').classList.toggle('hidden', !visible);
    document.getElementById('pairMsg').textContent = message;
  }

  async function apiFetch(url, options = {}) {
    const headers = new Headers(options.headers || {});
    if (authToken) {
      headers.set('Authorization', 'Bearer ' + authToken);
    }
    const resp = await fetch(url, { ...options, headers });
    if (resp.status === 401) {
      showPairCard(true, 'Authentication required. Enter the 6-digit PIN from the projector.');
    }
    return resp;
  }

  function showTab(name) {
    document.getElementById('tabCast').classList.toggle('hidden', name !== 'cast');
    document.getElementById('tabSys').classList.toggle('hidden', name !== 'sys');
    document.getElementById('tabCastBtn').className = name === 'cast' ? '' : 'ghost';
    document.getElementById('tabSysBtn').className = name === 'sys' ? '' : 'ghost';
    if (name === 'sys') {
      loadDiag();
      loadConfig();
    }
  }

  function connectWs() {
    if (!authToken) {
      document.getElementById('wsBadge').textContent = 'Pairing needed';
      showPairCard(true);
      return;
    }
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    ws = new WebSocket(proto + '//' + location.host + '/ws/control');
    ws.onopen = () => {
      ws.send(JSON.stringify({ action: 'auth', token: authToken }));
      document.getElementById('wsBadge').textContent = 'Connected';
      showPairCard(false);
    };
    ws.onmessage = (ev) => {
      try {
        renderState(JSON.parse(ev.data));
      } catch (_) {}
    };
    ws.onclose = (ev) => {
      if (ev.code === 1008) {
        document.getElementById('wsBadge').textContent = 'Unauthorized';
        authToken = '';
        localStorage.removeItem(TOKEN_KEY);
        showPairCard(true, 'Session expired or PIN rotated. Please pair again.');
        return;
      }
      document.getElementById('wsBadge').textContent = 'Reconnecting...';
      setTimeout(connectWs, 2000);
    };
  }

  async function submitPair() {
    const pin = document.getElementById('pinInput').value.trim();
    if (!pin) return;
    try {
      const r = await fetch('/api/pair', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ pin })
      });
      if (!r.ok) {
        document.getElementById('pairMsg').textContent =
          r.status === 429 ? 'Too many attempts. Wait 60s.' : 'Invalid PIN.';
        return;
      }
      const data = await r.json();
      authToken = data.token;
      localStorage.setItem(TOKEN_KEY, authToken);
      document.getElementById('pinInput').value = '';
      showPairCard(false);
      connectWs();
      loadFavs();
    } catch (e) {
      document.getElementById('pairMsg').textContent = 'Pair failed: ' + e;
    }
  }

  function fmtTime(ms) {
    if (!ms || ms < 0) return '0:00';
    const s = Math.floor(ms / 1000);
    const m = Math.floor(s / 60);
    const r = s % 60;
    return m + ':' + (r < 10 ? '0' : '') + r;
  }

  function renderState(s) {
    lastState = s;
    const badge = document.getElementById('statusBadge');
    badge.textContent = s.isLive ? 'LIVE · ' + s.status : s.status;
    badge.className = s.isLive ? 'badge live' : 'badge';

    document.getElementById('npTitle').textContent = s.title || 'Nothing playing';
    document.getElementById('npSub').textContent = s.subtitle || (s.sourceType || 'Ready');
    document.getElementById('npErr').textContent = s.error || '';

    const seek = document.getElementById('seekBar');
    seek.disabled = !!s.isLive || !s.durationMs;
    seek.max = s.durationMs || 100;
    seek.value = s.isLive ? 100 : (s.positionMs || 0);
    document.getElementById('timePos').textContent = fmtTime(s.positionMs);
    document.getElementById('timeDur').textContent = s.isLive ? 'LIVE' : fmtTime(s.durationMs);

    document.getElementById('volBar').value = s.volumePercent ?? 100;
    document.getElementById('volVal').textContent = s.volumePercent ?? 100;

    document.getElementById('btnQ1080').className = s.maxHeight === 1080 ? '' : 'ghost';
    document.getElementById('btnQ720').className = s.maxHeight === 720 ? '' : 'ghost';
    document.getElementById('btnGoLive').classList.toggle('hidden', !s.isLive);
  }

  async function castUrl(url) {
    if (!url || !url.trim()) return;
    document.getElementById('castMsg').textContent = 'Sending to projector...';
    try {
      const r = await apiFetch('/api/play', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url: url.trim() })
      });
      if (!r.ok) {
        document.getElementById('castMsg').textContent = 'Failed (HTTP ' + r.status + ')';
        return;
      }
      const d = await r.json();
      renderState(d);
      document.getElementById('castMsg').textContent = 'Sent!';
    } catch (e) {
      document.getElementById('castMsg').textContent = 'Error: ' + e;
    }
  }

  function sendCtrl(action, value = null) {
    const payload = JSON.stringify({ action, value });
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(payload);
    } else {
      apiFetch('/api/control', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: payload
      }).then((r) => (r.ok ? r.json() : null)).then((d) => {
        if (d) renderState(d);
      });
    }
  }

  async function loadFavs() {
    if (!authToken) return;
    const r = await apiFetch('/api/favorites');
    if (!r.ok) return;
    const list = await r.json();
    const el = document.getElementById('favList');
    if (!list.length) {
      el.innerHTML = '';
      const empty = document.createElement('span');
      empty.className = 'muted';
      empty.textContent = 'No saved channels yet.';
      el.appendChild(empty);
      return;
    }
    el.innerHTML = '';
    for (const ch of list) {
      const chip = document.createElement('div');
      chip.className = 'fav-chip';
      const playBtn = document.createElement('button');
      playBtn.className = 'play';
      playBtn.textContent = ch;
      playBtn.addEventListener('click', () => castUrl('twitch:' + ch));
      const delBtn = document.createElement('button');
      delBtn.className = 'del';
      delBtn.textContent = '×';
      delBtn.addEventListener('click', () => removeFav(ch));
      chip.appendChild(playBtn);
      chip.appendChild(delBtn);
      el.appendChild(chip);
    }
  }

  async function addFav() {
    const input = document.getElementById('favInput');
    const ch = input.value.trim();
    if (!ch) return;
    const r = await apiFetch('/api/favorites', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ channel: ch })
    });
    if (r.ok) {
      input.value = '';
      loadFavs();
    }
  }

  async function removeFav(ch) {
    await apiFetch('/api/favorites/' + encodeURIComponent(ch), { method: 'DELETE' });
    loadFavs();
  }

  async function loadDiag() {
    const r = await apiFetch('/diag');
    if (!r.ok) return;
    const txt = await r.text();
    document.getElementById('diagJson').textContent = txt;
  }

  function copyDiag() {
    const txt = document.getElementById('diagJson').textContent;
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(txt);
    } else {
      const ta = document.createElement('textarea');
      ta.value = txt;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
    }
  }

  async function loadConfig() {
    const r = await apiFetch('/api/config');
    if (!r.ok) return;
    const c = await r.json();
    document.getElementById('cfgClientId').value = c.twitchClientId;
    document.getElementById('cfgHash').value = c.twitchSha256Hash;
  }

  async function saveConfig() {
    const r = await apiFetch('/api/config', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        maxHeight: lastState.maxHeight || 1080,
        twitchClientId: document.getElementById('cfgClientId').value,
        twitchSha256Hash: document.getElementById('cfgHash').value
      })
    });
    document.getElementById('cfgStatus').textContent = r.ok ? 'Saved!' : 'Save failed (' + r.status + ')';
  }

  async function pushUpdate() {
    const input = document.getElementById('apkFile');
    const status = document.getElementById('otaStatus');
    if (!input.files || !input.files.length) {
      status.textContent = 'Select a .apk file first.';
      return;
    }
    const file = input.files[0];
    status.textContent = 'Uploading ' + file.name + '...';
    const r = await apiFetch('/update', { method: 'POST', body: file });
    const d = await r.json().catch(() => ({}));
    status.textContent = r.ok
      ? 'Uploaded (' + d.bytes + ' bytes) — confirm Install on projector!'
      : ('Failed: ' + (d.error || r.status));
  }

  function bindEvents() {
    document.getElementById('btnPair').addEventListener('click', submitPair);
    document.getElementById('pinInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') submitPair();
    });
    document.getElementById('tabCastBtn').addEventListener('click', () => showTab('cast'));
    document.getElementById('tabSysBtn').addEventListener('click', () => showTab('sys'));

    document.getElementById('btnCastNow').addEventListener('click', () => {
      castUrl(document.getElementById('playInput').value);
    });
    document.getElementById('playInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') castUrl(e.target.value);
    });

    document.getElementById('btnAddFav').addEventListener('click', addFav);
    document.getElementById('favInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') addFav();
    });

    document.getElementById('seekBar').addEventListener('change', (e) => {
      sendCtrl('seek', parseInt(e.target.value, 10));
    });
    document.getElementById('btnSeekBack').addEventListener('click', () => sendCtrl('seek_by', -10000));
    document.getElementById('btnPlayPause').addEventListener('click', () => sendCtrl('toggle'));
    document.getElementById('btnSeekFwd').addEventListener('click', () => sendCtrl('seek_by', 10000));
    document.getElementById('btnGoLive').addEventListener('click', () => sendCtrl('live'));
    document.getElementById('btnRefreshStream').addEventListener('click', () => sendCtrl('refresh'));
    document.getElementById('btnStop').addEventListener('click', () => sendCtrl('stop'));

    document.getElementById('volBar').addEventListener('input', (e) => {
      document.getElementById('volVal').textContent = e.target.value;
    });
    document.getElementById('volBar').addEventListener('change', (e) => {
      sendCtrl('volume', parseInt(e.target.value, 10));
    });
    document.getElementById('btnQ1080').addEventListener('click', () => sendCtrl('quality', 1080));
    document.getElementById('btnQ720').addEventListener('click', () => sendCtrl('quality', 720));

    document.getElementById('btnPushUpdate').addEventListener('click', pushUpdate);
    document.getElementById('btnSaveConfig').addEventListener('click', saveConfig);
    document.getElementById('btnLoadDiag').addEventListener('click', loadDiag);
    document.getElementById('btnCopyDiag').addEventListener('click', copyDiag);
  }

  bootstrapTokenFromHash();
  bindEvents();
  connectWs();
  loadFavs();
})();
