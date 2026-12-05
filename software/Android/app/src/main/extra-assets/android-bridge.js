/* Web Bluetooth shim for the Android app: Android WebView has no
 * navigator.bluetooth, so this implements the small subset the console uses
 * (requestDevice / gatt.connect / getPrimaryService / getCharacteristic /
 * startNotifications / writeValue*) on top of the native PhreakBle bridge. */
(function(){
  if(!window.PhreakBle) return;
  const N = window.PhreakBle;
  const b64 = u8 => { let s=""; for(let i=0;i<u8.length;i+=0x8000) s+=String.fromCharCode.apply(null,u8.subarray(i,i+0x8000)); return btoa(s); };
  const unb64 = s => { const r=atob(s), u=new Uint8Array(r.length); for(let i=0;i<r.length;i++) u[i]=r.charCodeAt(i); return u; };
  let seq = 0; const waiting = {}; const devices = {};
  function call(fn, ...args){
    return new Promise((res, rej) => { const id = ++seq; waiting[id] = {res, rej}; try{ N[fn](id, ...args); }catch(e){ delete waiting[id]; rej(e); } });
  }
  // Called by native code.
  window.__phreakBle = {
    done(id, ok, val){ const w=waiting[id]; if(!w) return; delete waiting[id];
      if(ok) w.res(val); else { const e=new Error(val||"Bluetooth error"); e.name = val==="cancelled" ? "NotFoundError" : "NetworkError"; w.rej(e); } },
    notify(addr, uuid, data){ const d=devices[addr]; if(!d) return; const c=d._chars[uuid]; if(!c) return;
      const u=unb64(data); c.value=new DataView(u.buffer); c.dispatchEvent(new Event("characteristicvaluechanged")); },
    disconnected(addr){ const d=devices[addr]; if(!d) return; d.gatt.connected=false; d.dispatchEvent(new Event("gattserverdisconnected")); }
  };
  class Char extends EventTarget {
    constructor(dev, uuid){ super(); this._dev=dev; this._uuid=uuid; this.value=null; this.uuid=uuid; dev._chars[uuid]=this; }
    startNotifications(){ return call("notify", this._dev.id, this._uuid, true).then(()=>this); }
    stopNotifications(){ return call("notify", this._dev.id, this._uuid, false).then(()=>this); }
    writeValueWithResponse(v){ return call("write", this._dev.id, this._uuid, b64(toU8(v)), true).then(()=>{}); }
    writeValueWithoutResponse(v){ return call("write", this._dev.id, this._uuid, b64(toU8(v)), false).then(()=>{}); }
    writeValue(v){ return this.writeValueWithResponse(v); }
  }
  const toU8 = v => v instanceof Uint8Array ? v : ArrayBuffer.isView(v) ? new Uint8Array(v.buffer,v.byteOffset,v.byteLength) : new Uint8Array(v);
  class Dev extends EventTarget {
    constructor(addr, name){ super(); this.id=addr; this.name=name; this._chars={}; devices[addr]=this;
      const dev=this;
      this.gatt={ connected:false, device:dev,
        connect(){ return call("connect", addr).then(()=>{ dev.gatt.connected=true; return dev.gatt; }); },
        disconnect(){ dev.gatt.connected=false; N.disconnect(addr); },
        getPrimaryService(uuid){ return Promise.resolve({ getCharacteristic: cu => Promise.resolve(dev._chars[cu] || new Char(dev, cu)) }); } };
    }
  }
  navigator.bluetooth = {
    getAvailability: () => Promise.resolve(true),
    requestDevice(opts){
      return call("requestDevice", JSON.stringify(opts||{})).then(j => { const o=JSON.parse(j); return devices[o.id] || new Dev(o.id, o.name); });
    }
  };

  // Keep-screen-on stand-in for the Wake Lock API.
  navigator.wakeLock = { request(){ N.keepAwake(true); return Promise.resolve({ release(){ N.keepAwake(false); return Promise.resolve(); } }); } };
  navigator.vibrate = p => { N.vibrate(Array.isArray(p) ? JSON.stringify(p) : JSON.stringify([p])); return true; };

  // Downloads: blob: anchors with a download attribute don't work in WebView.
  function saveAnchor(a){
    return fetch(a.href).then(r=>r.blob()).then(b => new Promise(res => { const fr=new FileReader(); fr.onload=()=>res(fr.result.split(",")[1]||""); fr.readAsDataURL(b); }))
      .then(d => N.saveFile(a.download || "download.bin", d));
  }
  const isBlobDl = a => a.hasAttribute("download") && a.href.startsWith("blob:");
  document.addEventListener("click", ev => {
    const a = ev.target.closest && ev.target.closest("a[download]");
    if(a && isBlobDl(a)){ ev.preventDefault(); saveAnchor(a); }
  }, true);
  // Programmatic a.click() on a detached anchor never reaches the listener above.
  const origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function(){
    if(isBlobDl(this)){ saveAnchor(this); return; }
    return origClick.call(this);
  };
  // Clipboard fallback (navigator.clipboard is unavailable on non-secure contexts, but be safe).
  if(!navigator.clipboard) navigator.clipboard = { writeText: t => { N.copy(String(t)); return Promise.resolve(); } };
})();
