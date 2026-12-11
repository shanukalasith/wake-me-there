// Sign-in, consent, live location for the admin map, trip sharing links and trip stats.
// Only active when firebase-config.js has a config.
(function () {
  const cfg = window.FIREBASE_CONFIG;
  if (!cfg || !window.firebase) return;
  firebase.initializeApp(cfg);
  const auth = firebase.auth(), db = firebase.firestore();
  const TS = () => firebase.firestore.FieldValue.serverTimestamp();
  const tr = (k, v) => (window.t ? window.t(k, v) : k);
  const CONSENT_VERSION = 1;
  let user = null, consented = false, lastWrite = 0, lastPos = null, lastTrip = null;
  let trip = null, shareId = null, lastShareWrite = 0;

  const css = document.createElement('style');
  css.textContent = `
  .gate{position:fixed;inset:0;z-index:3000;background:#0b3d2e;color:#fff;display:none;align-items:center;justify-content:center;padding:24px;overflow:auto}
  .gate .box{max-width:420px;width:100%}
  .gate h1{font-size:34px;line-height:1.05;margin:0 0 12px;color:#ffc629}
  .gate p{color:#d8e8e1;font-size:15px}
  .gate label{display:flex;gap:10px;align-items:flex-start;background:#ffffff14;padding:12px;border-radius:12px;margin:16px 0;font-weight:400;cursor:pointer}
  .gate input{width:22px;height:22px;flex:none;accent-color:#ffc629;margin-top:2px}
  .gate a{color:#ffc629}
  .gate .go{width:100%;min-height:52px;border:0;border-radius:12px;background:#fff;color:#0b3d2e;font-weight:800;font-size:17px;cursor:pointer}
  .gate .go:disabled{opacity:.5}
  .gate .langs{display:flex;gap:6px;margin-bottom:16px}
  .gate .langs button{flex:1;min-height:40px;border:1px solid #ffffff55;background:none;color:#fff;border-radius:10px;cursor:pointer}
  .gate .err{color:#ffb3b3;min-height:1.4em}
  .pill{position:fixed;right:12px;top:calc(max(12px,env(safe-area-inset-top)) + 58px);z-index:550;background:#0b3d2ee6;color:#fff;border:0;border-radius:999px;padding:6px 12px;font-weight:600;font-size:13px;cursor:pointer}
  .pill::before{content:'';display:inline-block;width:8px;height:8px;border-radius:50%;background:#3ddc84;margin-right:6px}`;
  document.head.appendChild(css);

  const gate = document.createElement('div');
  gate.className = 'gate';
  const pill = document.createElement('button');
  pill.className = 'pill'; pill.style.display = 'none';
  let confirmStop = false;

  function renderGate() {
    gate.innerHTML = `<div class="box">
      <div class="langs"><button data-l="en">English</button><button data-l="si">සිංහල</button><button data-l="ta">தமிழ்</button></div>
      <h1>Wake Me There</h1>
      <p></p>
      <p><b></b> <span></span></p>
      <label><input type="checkbox" id="gConsent"> <span><span></span> (<a href="privacy.html" target="_blank"></a>)</span></label>
      <button class="go" id="gSign" disabled></button>
      <p class="err" id="gErr"></p></div>`;
    const ps = gate.querySelectorAll('p');
    ps[0].textContent = tr('tagline');
    ps[1].querySelector('b').textContent = tr('before');
    ps[1].querySelector('span').textContent = tr('consentText');
    gate.querySelector('label > span > span').textContent = tr('agree');
    gate.querySelector('label a').textContent = tr('privacy');
    gate.querySelector('#gSign').textContent = tr('continueGoogle');
    gate.querySelector('.langs').onclick = e => { const b = e.target.closest('[data-l]'); if (b && window.setLang) window.setLang(b.dataset.l); };
    const cb = gate.querySelector('#gConsent'), btn = gate.querySelector('#gSign'), err = gate.querySelector('#gErr');
    cb.onchange = () => btn.disabled = !cb.checked;
    btn.onclick = async () => {
      err.textContent = '';
      try {
        if (!auth.currentUser && window.Android) {
          const token = await new Promise((ok, no) => { window.onNativeSignIn = (tk, e) => tk ? ok(tk) : no(new Error(e || 'cancelled')); Android.signIn(); });
          await auth.signInWithCredential(firebase.auth.GoogleAuthProvider.credential(token));
        }
        if (!auth.currentUser) {
          const prov = new firebase.auth.GoogleAuthProvider();
          try { await auth.signInWithPopup(prov); }
          catch (e) { if (/popup-blocked|operation-not-supported/.test(e.code || '')) return auth.signInWithRedirect(prov); throw e; }
        }
        await db.collection('users').doc(auth.currentUser.uid).set({
          name: auth.currentUser.displayName || '', consentVersion: CONSENT_VERSION, consentAt: TS()
        }, { merge: true });
        consented = true; gate.style.display = 'none'; pill.style.display = 'block';
        if (lastPos) write(true);
      } catch (e) { err.textContent = (e && e.message) || String(e); }
    };
    pill.textContent = tr('sharing');
  }
  document.addEventListener('langchange', () => { const shown = gate.style.display; renderGate(); gate.style.display = shown; });

  function mount() {
    renderGate();
    document.body.appendChild(gate); document.body.appendChild(pill);
    pill.onclick = async () => {
      if (!confirmStop) {
        confirmStop = true; pill.textContent = tr('tapStop');
        setTimeout(() => { confirmStop = false; pill.textContent = tr('sharing'); }, 4000);
        return;
      }
      try { await db.collection('live').doc(user.uid).delete(); } catch {}
      await auth.signOut(); location.reload();
    };
  }
  if (document.body) mount(); else document.addEventListener('DOMContentLoaded', mount);

  auth.onAuthStateChanged(async u => {
    user = u;
    if (!u) { consented = false; gate.style.display = 'flex'; pill.style.display = 'none'; return; }
    try {
      const d = await db.collection('users').doc(u.uid).get();
      consented = d.exists && (d.data().consentVersion || 0) >= CONSENT_VERSION;
    } catch { consented = false; }
    gate.style.display = consented ? 'none' : 'flex';
    pill.style.display = consented ? 'block' : 'none';
    if (consented && lastPos) write(true);
  });

  const ok = () => user && consented;
  const firstName = () => ((user && user.displayName) || 'Rider').split(' ')[0];

  function write(force) {
    if (!ok() || !lastPos) return;
    const now = Date.now();
    if (!force && now - lastWrite < 15000) return;
    lastWrite = now;
    db.collection('live').doc(user.uid).set({
      name: user.displayName || 'Rider', lat: lastPos.lat, lon: lastPos.lon, acc: lastPos.acc,
      trip: lastTrip ? { name: lastTrip.name, lat: lastTrip.lat, lon: lastTrip.lon } : null, updatedAt: TS()
    }).catch(() => {});
    if (shareId && (force || now - lastShareWrite >= 15000)) {
      lastShareWrite = now;
      db.collection('trips').doc(shareId).update({ lat: lastPos.lat, lon: lastPos.lon, updatedAt: TS() }).catch(() => {});
    }
  }

  const rid = () => Array.from(crypto.getRandomValues(new Uint8Array(12)), b => b.toString(16).padStart(2, '0')).join('');

  window.LiveShare = {
    fix(pos, t) {
      lastPos = { lat: pos.coords.latitude, lon: pos.coords.longitude, acc: Math.round(pos.coords.accuracy || 0) };
      const changed = (t && t.name) !== (lastTrip && lastTrip.name);
      lastTrip = t; write(changed);
    },
    tripStart(dest) {
      trip = dest; shareId = null;
      if (!ok()) return;
      db.collection('tripsLog').add({ uid: user.uid, dest: String(dest.name).split(',')[0], lat: dest.lat, lon: dest.lon, at: TS() }).catch(() => {});
    },
    async shareLink() {
      if (!ok() || !trip) return null;
      if (shareId) return shareId;
      const id = rid();
      const doc = { uid: user.uid, name: firstName(), dest: { name: String(trip.name).split(',')[0], lat: trip.lat, lon: trip.lon }, status: 'travelling', startedAt: TS(), updatedAt: TS() };
      if (lastPos) { doc.lat = lastPos.lat; doc.lon = lastPos.lon; }
      try { await db.collection('trips').doc(id).set(doc); shareId = id; return id; } catch { return null; }
    },
    tripEnd(status) {
      if (shareId && ok()) db.collection('trips').doc(shareId).update({ status, updatedAt: TS() }).catch(() => {});
      trip = null; shareId = null;
    }
  };
})();
