package com.phreakbyte.console;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.*;

/** Native side of the Web Bluetooth shim (assets/android-bridge.js). */
@SuppressLint("MissingPermission")
public class PhreakBle {
    private final MainActivity act;
    private final WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, BluetoothGatt> gatts = new HashMap<>();
    private final Map<String, Integer> connectIds = new HashMap<>();
    private final Map<String, Boolean> ready = new HashMap<>();
    // GATT only allows one outstanding operation per link: serialize them.
    private final Map<String, ArrayDeque<Op>> queues = new HashMap<>();
    private final Map<String, Op> current = new HashMap<>();
    private ScanCallback scanCb;
    private AlertDialog dialog;

    private interface Start { boolean run(BluetoothGatt g); }
    private static class Op { int id; Start start; Op(int id, Start s) { this.id = id; this.start = s; } }

    PhreakBle(MainActivity a, WebView w) { act = a; web = w; }

    // ---- JS plumbing ----
    private void js(String code) { ui.post(() -> web.evaluateJavascript(code, null)); }
    private void done(int id, boolean ok, String val) {
        js("window.__phreakBle.done(" + id + "," + ok + "," + JSONObject.quote(val == null ? "" : val) + ")");
    }

    // ---- device chooser ----
    @JavascriptInterface
    public void requestDevice(int id, String optsJson) {
        ui.post(() -> {
            if (!act.hasBlePermissions()) { act.requestBlePermissions(); done(id, false, "Bluetooth permission not granted"); return; }
            BluetoothAdapter ad = ((BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
            if (ad == null || !ad.isEnabled()) { done(id, false, "Bluetooth is turned off"); return; }
            final List<String[]> filtersName = new ArrayList<>(); // {kind, value}
            try {
                JSONObject o = new JSONObject(optsJson);
                JSONArray fs = o.optJSONArray("filters");
                if (fs != null) for (int i = 0; i < fs.length(); i++) {
                    JSONObject f = fs.getJSONObject(i);
                    if (f.has("namePrefix")) filtersName.add(new String[]{"prefix", f.getString("namePrefix")});
                    if (f.has("name")) filtersName.add(new String[]{"name", f.getString("name")});
                    JSONArray sv = f.optJSONArray("services");
                    if (sv != null) for (int j = 0; j < sv.length(); j++) filtersName.add(new String[]{"svc", sv.getString(j).toLowerCase()});
                }
            } catch (Exception ignored) {}

            final List<BluetoothDevice> found = new ArrayList<>();
            final ArrayAdapter<String> adapter = new ArrayAdapter<>(act, android.R.layout.simple_list_item_1, new ArrayList<>());
            final boolean[] finished = {false};
            scanCb = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult r) {
                    BluetoothDevice d = r.getDevice();
                    for (BluetoothDevice e : found) if (e.getAddress().equals(d.getAddress())) return;
                    String name = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
                    if (name == null) name = d.getName();
                    boolean ok = filtersName.isEmpty();
                    for (String[] f : filtersName) {
                        if (f[0].equals("prefix") && name != null && name.startsWith(f[1])) ok = true;
                        if (f[0].equals("name") && f[1].equals(name)) ok = true;
                        if (f[0].equals("svc") && r.getScanRecord() != null && r.getScanRecord().getServiceUuids() != null)
                            for (android.os.ParcelUuid u : r.getScanRecord().getServiceUuids()) if (u.toString().equalsIgnoreCase(f[1])) ok = true;
                    }
                    if (!ok) return;
                    found.add(d);
                    adapter.add((name == null ? "(unnamed)" : name) + "\n" + d.getAddress());
                }
            };
            BluetoothLeScanner sc = ad.getBluetoothLeScanner();
            sc.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb);
            dialog = new AlertDialog.Builder(act)
                    .setTitle("Select your Chameleon")
                    .setAdapter(adapter, (dlg, which) -> {
                        finished[0] = true;
                        stopScan();
                        BluetoothDevice d = found.get(which);
                        String n = d.getName();
                        try {
                            JSONObject out = new JSONObject().put("id", d.getAddress()).put("name", n == null ? "Chameleon" : n);
                            done(id, true, out.toString());
                        } catch (Exception e) { done(id, false, e.getMessage()); }
                    })
                    .setNegativeButton("Cancel", (dlg, w) -> { })
                    .setOnDismissListener(dlg -> { stopScan(); if (!finished[0]) done(id, false, "cancelled"); })
                    .show();
        });
    }

    private void stopScan() {
        try {
            BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
            if (scanCb != null && ad != null && ad.getBluetoothLeScanner() != null) ad.getBluetoothLeScanner().stopScan(scanCb);
        } catch (Exception ignored) {}
        scanCb = null;
    }

    // ---- GATT ----
    private void next(String addr) {
        ArrayDeque<Op> q = queues.get(addr);
        BluetoothGatt g = gatts.get(addr);
        if (q == null || g == null || current.get(addr) != null) return;
        Op op = q.poll();
        if (op == null) return;
        current.put(addr, op);
        boolean started;
        try { started = op.start.run(g); } catch (Exception e) { started = false; }
        if (!started) { current.remove(addr); done(op.id, false, "GATT operation failed to start"); next(addr); }
    }
    private void finishOp(String addr, boolean ok, String err) {
        Op op = current.remove(addr);
        if (op != null) done(op.id, ok, ok ? "" : err);
        next(addr);
    }
    private void enqueue(String addr, int id, Start s) {
        ui.post(() -> {
            if (gatts.get(addr) == null) { done(id, false, "Not connected"); return; }
            queues.computeIfAbsent(addr, k -> new ArrayDeque<>()).add(new Op(id, s));
            next(addr);
        });
    }
    private BluetoothGattCharacteristic findChar(BluetoothGatt g, String uuid) {
        for (BluetoothGattService s : g.getServices()) {
            BluetoothGattCharacteristic c = s.getCharacteristic(UUID.fromString(uuid));
            if (c != null) return c;
        }
        return null;
    }
    private void failAll(String addr, String why) {
        ArrayDeque<Op> q = queues.remove(addr);
        Op cur = current.remove(addr);
        if (cur != null) done(cur.id, false, why);
        if (q != null) for (Op o : q) done(o.id, false, why);
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            String addr = g.getDevice().getAddress();
            ui.post(() -> {
                if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.requestMtu(247)) g.discoverServices();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    boolean wasReady = Boolean.TRUE.equals(ready.remove(addr));
                    gatts.remove(addr);
                    g.close();
                    failAll(addr, "connection lost");
                    Integer cid = connectIds.remove(addr);
                    if (cid != null) done(cid, false, "Could not connect (status " + status + ")");
                    if (wasReady) js("window.__phreakBle.disconnected(" + JSONObject.quote(addr) + ")");
                }
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { ui.post(g::discoverServices); }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            String addr = g.getDevice().getAddress();
            ui.post(() -> {
                Integer cid = connectIds.remove(addr);
                if (status == BluetoothGatt.GATT_SUCCESS) { ready.put(addr, true); if (cid != null) done(cid, true, ""); }
                else { if (cid != null) done(cid, false, "Service discovery failed"); g.disconnect(); }
            });
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            ui.post(() -> finishOp(g.getDevice().getAddress(), status == BluetoothGatt.GATT_SUCCESS, "Enabling notifications failed (" + status + ")"));
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            ui.post(() -> finishOp(g.getDevice().getAddress(), status == BluetoothGatt.GATT_SUCCESS, "GATT write failed (" + status + ")"));
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) { emit(g, c, value); }
        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) emit(g, c, c.getValue());
        }
        private void emit(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            if (v == null) return;
            js("window.__phreakBle.notify(" + JSONObject.quote(g.getDevice().getAddress()) + "," + JSONObject.quote(c.getUuid().toString())
                    + "," + JSONObject.quote(Base64.encodeToString(v, Base64.NO_WRAP)) + ")");
        }
    };

    @JavascriptInterface
    public void connect(int id, String addr) {
        ui.post(() -> {
            BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
            if (ad == null || !ad.isEnabled()) { done(id, false, "Bluetooth is turned off"); return; }
            BluetoothGatt old = gatts.remove(addr);
            if (old != null) { old.close(); }
            connectIds.put(addr, id);
            ready.remove(addr);
            BluetoothGatt g = ad.getRemoteDevice(addr).connectGatt(act, false, cb, BluetoothDevice.TRANSPORT_LE);
            if (g == null) { connectIds.remove(addr); done(id, false, "connectGatt failed"); return; }
            gatts.put(addr, g);
        });
    }

    @JavascriptInterface
    public void disconnect(String addr) {
        ui.post(() -> { BluetoothGatt g = gatts.get(addr); if (g != null) g.disconnect(); });
    }

    @JavascriptInterface
    public void notify(int id, String addr, String uuid, boolean on) {
        enqueue(addr, id, g -> {
            BluetoothGattCharacteristic c = findChar(g, uuid);
            if (c == null) return false;
            if (!g.setCharacteristicNotification(c, on)) return false;
            BluetoothGattDescriptor d = c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
            if (d == null) return false;
            byte[] v = on ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            if (Build.VERSION.SDK_INT >= 33) return g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
            d.setValue(v);
            return g.writeDescriptor(d);
        });
    }

    @JavascriptInterface
    public void write(int id, String addr, String uuid, String b64, boolean withResponse) {
        final byte[] data = Base64.decode(b64, Base64.DEFAULT);
        enqueue(addr, id, g -> {
            BluetoothGattCharacteristic c = findChar(g, uuid);
            if (c == null) return false;
            int type = withResponse ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            if (Build.VERSION.SDK_INT >= 33) return g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS;
            c.setWriteType(type);
            c.setValue(data);
            return g.writeCharacteristic(c);
        });
    }

    // ---- misc native helpers ----
    @JavascriptInterface public void keepAwake(boolean on) { act.keepScreenOn(on); }

    @JavascriptInterface
    public void vibrate(String patternJson) {
        try {
            JSONArray a = new JSONArray(patternJson);
            long[] p = new long[a.length() + 1];
            for (int i = 0; i < a.length(); i++) p[i + 1] = a.getLong(i);
            Vibrator v = (Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(p, -1);
        } catch (Exception ignored) {}
    }

    @JavascriptInterface
    public void copy(String text) {
        ui.post(() -> ((ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("text", text)));
    }

    @JavascriptInterface
    public void saveFile(String name, String b64) {
        try {
            byte[] data = Base64.decode(b64, Base64.DEFAULT);
            String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
            String where;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri u = act.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                try (OutputStream os = act.getContentResolver().openOutputStream(u)) { os.write(data); }
                where = "Downloads/" + safe;
            } else {
                java.io.File f = new java.io.File(act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), safe);
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) { os.write(data); }
                where = f.getAbsolutePath();
            }
            final String msg = "Saved " + where;
            ui.post(() -> Toast.makeText(act, msg, Toast.LENGTH_LONG).show());
        } catch (Exception e) {
            ui.post(() -> Toast.makeText(act, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
        }
    }

    void shutdown() {
        stopScan();
        for (BluetoothGatt g : gatts.values()) { try { g.close(); } catch (Exception ignored) {} }
        gatts.clear();
    }
}
