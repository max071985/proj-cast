(() => {
  const TOKEN_KEY = 'projcast_token';
  let ws = null;
  let lastState = {};
  let authToken = localStorage.getItem(TOKEN_KEY) || '';

  function bootstrapCodeFromHash() {
    if (location.hash && location.hash.length > 1) {
      const params = new URLSearchParams(location.hash.slice(1));
      const rawCode = params.get('code') || params.get('pin') || '';
      const cleanCode = rawCode.replace(/[^a-zA-Z0-9]/g, '').toUpperCase();
      const fp = (params.get('fp') || '').trim().toLowerCase();
      history.replaceState(null, '', '/');
      if (cleanCode.length === 8) {
        return { code: cleanCode, fp };
      }
    }
    return null;
  }

  function bytesToHex(buf) {
    return Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('');
  }

  function randomHex(byteLen = 16) {
    const arr = new Uint8Array(byteLen);
    crypto.getRandomValues(arr);
    return bytesToHex(arr);
  }

  async function computePairingProof(code, spkiHex, serverNonce, clientNonce) {
    const cleanCode = code.replace(/[^a-zA-Z0-9]/g, '').toUpperCase();
    const cleanSpki = spkiHex.trim().toLowerCase();
    const enc = new TextEncoder();
    const keyMaterial = await crypto.subtle.importKey(
      'raw',
      enc.encode(cleanCode),
      'PBKDF2',
      false,
      ['deriveBits']
    );
    const derivedBits = await crypto.subtle.deriveBits(
      {
        name: 'PBKDF2',
        salt: enc.encode('projcast-pair-salt-v1:' + cleanSpki),
        iterations: 100000,
        hash: 'SHA-256'
      },
      keyMaterial,
      256
    );
    const hmacKey = await crypto.subtle.importKey(
      'raw',
      derivedBits,
      { name: 'HMAC', hash: 'SHA-256' },
      false,
      ['sign']
    );
    const sig = await crypto.subtle.sign(
      'HMAC',
      hmacKey,
      enc.encode('projcast-pair-v1:' + cleanSpki + ':' + serverNonce + ':' + clientNonce)
    );
    return bytesToHex(sig);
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
      showPairCard(true, 'Authentication required. Enter the 8-char code from the projector.');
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

  async function submitPairPin(rawCode, expectedFp = '') {
    const cleanCode = (rawCode || '').replace(/[^a-zA-Z0-9]/g, '').toUpperCase();
    if (cleanCode.length !== 8) {
      showPairCard(true, 'Enter the 8-character pairing code from the projector.');
      return;
    }
    try {
      const chResp = await fetch('/api/pair/challenge');
      if (!chResp.ok) {
        const msg = chResp.status === 403
          ? 'Open the ProjCast standby screen on the projector to pair.'
          : (chResp.status === 429 ? 'Too many attempts. Wait 60s.' : 'Pairing challenge failed.');
        showPairCard(true, msg);
        return;
      }
      const ch = await chResp.json();
      const serverFp = (ch.certFingerprint || '').trim().toLowerCase();
      if (!serverFp) {
        showPairCard(true, 'Projector certificate fingerprint missing.');
        return;
      }
      if (expectedFp && serverFp !== expectedFp.trim().toLowerCase()) {
        showPairCard(true, 'Security warning: TLS certificate fingerprint mismatch!');
        return;
      }
      const clientNonce = randomHex(16);
      const proof = await computePairingProof(cleanCode, serverFp, ch.nonce, clientNonce);
      const r = await fetch('/api/pair', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ nonce: ch.nonce, clientNonce, proof })
      });
      if (!r.ok) {
        const msg = r.status === 429
          ? 'Too many attempts. Wait 60s.'
          : (r.status === 403 ? 'Open the ProjCast standby screen on the projector to pair.' : 'Invalid pairing code.');
        showPairCard(true, msg);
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
      showPairCard(true, 'Pair failed: ' + e);
    }
  }

  async function submitPair() {
    const pin = document.getElementById('pinInput').value.trim();
    await submitPairPin(pin);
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
    const codeInput = document.getElementById('otaCodeInput');
    const status = document.getElementById('otaStatus');
    const otaCode = (codeInput ? codeInput.value : '').trim();
    if (!otaCode) {
      status.textContent = 'Enter the one-time OTA code shown on the projector screen.';
      return;
    }
    if (!input.files || !input.files.length) {
      status.textContent = 'Select a .apk file first.';
      return;
    }
    const file = input.files[0];
    status.textContent = 'Uploading ' + file.name + '...';
    const r = await fetch('/update', {
      method: 'POST',
      headers: { 'X-ProjCast-OTA-Token': otaCode },
      body: file
    });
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

  const qrPair = bootstrapCodeFromHash();
  bindEvents();
  if (qrPair) {
    submitPairPin(qrPair.code, qrPair.fp);
  } else {
    connectWs();
    loadFavs();
  }
})();
