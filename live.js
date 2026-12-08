// Sign-in, consent and live location sharing with the admin map.
// Only active when firebase-config.js has a config.
(function () {
  const cfg = window.FIREBASE_CONFIG;
  if (!cfg || !window.firebase) return;
  firebase.initializeApp(cfg);
  const auth = firebase.auth(), db = firebase.firestore();
  const CONSENT_VERSION = 1;
  let user = null, consented = false, lastWrite = 0, lastPos = null, lastTrip = null;

  const css = document.createElement('style');
  css.textContent = `
  .gate{position:fixed;inset:0;z-index:3000;background:#0b3d2e;color:#fff;display:flex;align-items:center;justify-content:center;padding:24px;overflow:auto}
  .gate .box{max-width:420px;width:100%}
  .gate h1{font-size:34px;line-height:1.05;margin:0 0 12px;color:#ffc629}
  .gate p,.gate li{color:#d8e8e1;font-size:15px}
  .gate label{display:flex;gap:10px;align-items:flex-start;background:#ffffff14;padding:12px;border-radius:12px;margin:16px 0;font-weight:400;cursor:pointer}
  .gate input{width:22px;height:22px;flex:none;accent-color:#ffc629;margin-top:2px}
  .gate a{color:#ffc629}
  .gate button{width:100%;min-height:52px;border:0;border-radius:12px;background:#fff;color:#0b3d2e;font:800 17px Overpass,system-ui,sans-serif;cursor:pointer}
  .gate button:disabled{opacity:.5}
  .gate .err{color:#ffb3b3;min-height:1.4em}
  .pill{position:fixed;right:12px;top:calc(max(12px,env(safe-area-inset-top)) + 58px);z-index:550;background:#0b3d2ee6;color:#fff;border:0;border-radius:999px;padding:6px 12px;font:600 13px Overpass,system-ui,sans-serif;cursor:pointer}
  .pill::before{content:'';display:inline-block;width:8px;height:8px;border-radius:50%;background:#3ddc84;margin-right:6px}`;
  document.head.appendChild(css);

  const gate = document.createElement('div');
  gate.className = 'gate';
  gate.innerHTML = `<div class="box">
    <h1>Wake Me There</h1>
    <p>An alarm that wakes you before your bus or train stop.</p>
    <p><b>Before you start:</b> this app shares your live location with the Wake Me There admin <b>whenever the app is open</b>, together with your Google name and the stop you're travelling to. It stops when you close the app or sign out.</p>
    <label><input type="checkbox" id="gConsent"> <span>I agree to share my location as described in the <a href="privacy.html" target="_blank">privacy policy</a>.</span></label>
    <button id="gSign" disabled>Continue with Google</button>
    <p class="err" id="gErr"></p></div>`;
  const pill = document.createElement('button');
  pill.className = 'pill'; pill.textContent = 'Sharing location'; pill.style.display = 'none';

  function mount() {
    document.body.appendChild(gate); document.body.appendChild(pill);
    const cb = gate.querySelector('#gConsent'), btn = gate.querySelector('#gSign'), err = gate.querySelector('#gErr');
    cb.onchange = () => btn.disabled = !cb.checked;
    btn.onclick = async () => {
      err.textContent = '';
      try {
        if (!auth.currentUser) await auth.signInWithPopup(new firebase.auth.GoogleAuthProvider());
        await db.collection('users').doc(auth.currentUser.uid).set({
          name: auth.currentUser.displayName || '', consentVersion: CONSENT_VERSION,
          consentAt: firebase.firestore.FieldValue.serverTimestamp()
        }, { merge: true });
        consented = true; gate.style.display = 'none'; pill.style.display = 'block';
        if (lastPos) write(true);
      } catch (e) { err.textContent = 'Sign-in failed: ' + (e.message || e); }
    };
    pill.onclick = async () => {
      if (!window.confirmStop) {
        window.confirmStop = true; pill.textContent = 'Tap again to stop & sign out';
        setTimeout(() => { window.confirmStop = false; pill.textContent = 'Sharing location'; }, 4000);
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

  function write(force) {
    if (!user || !consented || !lastPos) return;
    const now = Date.now();
    if (!force && now - lastWrite < 15000) return;
    lastWrite = now;
    db.collection('live').doc(user.uid).set({
      name: user.displayName || 'Rider', lat: lastPos.lat, lon: lastPos.lon, acc: lastPos.acc,
      trip: lastTrip ? { name: lastTrip.name, lat: lastTrip.lat, lon: lastTrip.lon } : null,
      updatedAt: firebase.firestore.FieldValue.serverTimestamp()
    }).catch(() => {});
  }

  window.LiveShare = {
    fix(pos, trip) {
      lastPos = { lat: pos.coords.latitude, lon: pos.coords.longitude, acc: Math.round(pos.coords.accuracy || 0) };
      const changed = (trip && trip.name) !== (lastTrip && lastTrip.name);
      lastTrip = trip; write(changed);
    }
  };
})();
