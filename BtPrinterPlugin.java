package com.biltysticker.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Base64;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Bluetooth printer bridge: Classic (SPP / RFCOMM) pehle, na chale to BLE (GATT) apne aap.
 * JS name: BtPrinter -> list(), connect({address}), write({data: base64}), disconnect(), isConnected(),
 * scan(), pair({address}), openSettings(), shareText({text})
 */
@CapacitorPlugin(name = "BtPrinter")
public class BtPrinterPlugin extends Plugin {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private BluetoothSocket socket;
    private OutputStream out;

    // ---- BLE state ----
    private static final String[] PREF = {"0000ffe0", "0000ff00", "000018f0", "0000ffe5", "0000fff0",
            "0000fee7", "0000ae30", "49535343", "e7810a71", "38eb4a80", "0000ff12"};
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic wch;
    private int blePayload = 20;
    private volatile boolean bleConnected = false, svcOk = false, writeOk = false;
    private volatile CountDownLatch connLatch, svcLatch, mtuLatch, writeLatch;

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                bleConnected = true;
                CountDownLatch l = connLatch;
                if (l != null) l.countDown();
            } else {
                bleConnected = false;
                CountDownLatch a = connLatch, b = svcLatch, c = mtuLatch, d = writeLatch;
                if (a != null) a.countDown();
                if (b != null) b.countDown();
                if (c != null) c.countDown();
                if (d != null) d.countDown();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            svcOk = status == BluetoothGatt.GATT_SUCCESS;
            CountDownLatch l = svcLatch;
            if (l != null) l.countDown();
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) blePayload = Math.max(20, Math.min(mtu - 3, 180));
            CountDownLatch l = mtuLatch;
            if (l != null) l.countDown();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            writeOk = status == BluetoothGatt.GATT_SUCCESS;
            CountDownLatch l = writeLatch;
            if (l != null) l.countDown();
        }
    };

    private boolean hasPerm() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return ContextCompat.checkSelfPermission(getContext(), Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private synchronized void closeQuiet() {
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        out = null;
        socket = null;
        closeBle();
    }

    @SuppressLint("MissingPermission")
    private synchronized void closeBle() {
        try { if (gatt != null) { gatt.disconnect(); gatt.close(); } } catch (Exception ignored) { }
        gatt = null;
        wch = null;
        bleConnected = false;
    }

    @SuppressLint("MissingPermission")
    @PluginMethod
    public void list(PluginCall call) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { call.reject("Is phone me Bluetooth nahi hai"); return; }
        if (!hasPerm()) { call.reject("Bluetooth permission do (Allow dabao), phir Refresh karo"); return; }
        if (!adapter.isEnabled()) { call.reject("Bluetooth band hai, chalu karo"); return; }
        try {
            JSArray arr = new JSArray();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            for (BluetoothDevice d : bonded) {
                JSObject o = new JSObject();
                String name = d.getName();
                o.put("name", name != null ? name : d.getAddress());
                o.put("address", d.getAddress());
                o.put("type", d.getType());
                arr.put(o);
            }
            JSObject res = new JSObject();
            res.put("devices", arr);
            call.resolve(res);
        } catch (SecurityException e) {
            call.reject("Bluetooth permission nahi mili");
        }
    }


    private boolean hasScanPerm() {
        if (Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(getContext(), Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(getContext(), Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Nearby Bluetooth devices dhoondhta hai (12-15 second). */
    @SuppressLint("MissingPermission")
    @PluginMethod
    public void scan(PluginCall call) {
        final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { call.reject("Is phone me Bluetooth nahi hai"); return; }
        if (!adapter.isEnabled()) { call.reject("Bluetooth band hai, chalu karo"); return; }
        if (!hasPerm() || !hasScanPerm()) {
            call.reject("Permission do (Allow dabao). Android 11 ya purane me Location permission bhi chahiye.");
            return;
        }
        final Map<String, JSObject> found = new LinkedHashMap<>();
        final CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                String act = i.getAction();
                if (BluetoothDevice.ACTION_FOUND.equals(act)) {
                    BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d == null) return;
                    String n = i.getStringExtra(BluetoothDevice.EXTRA_NAME);
                    if (n == null) n = d.getName();
                    JSObject o = new JSObject();
                    o.put("name", n != null ? n : d.getAddress());
                    o.put("address", d.getAddress());
                    o.put("bonded", d.getBondState() == BluetoothDevice.BOND_BONDED);
                    o.put("type", d.getType());
                    synchronized (found) { found.put(d.getAddress(), o); }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(act)) {
                    done.countDown();
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        getContext().registerReceiver(receiver, f);
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            adapter.startDiscovery();
            done.await(15, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            try { adapter.cancelDiscovery(); } catch (Exception ignored) { }
            try { getContext().unregisterReceiver(receiver); } catch (Exception ignored) { }
        }
        JSArray arr = new JSArray();
        synchronized (found) { for (JSObject o : found.values()) arr.put(o); }
        JSObject res = new JSObject();
        res.put("devices", arr);
        call.resolve(res);
    }

    /** Device ko pair karta hai. PIN ka box Android khud dikhata hai. */
    @SuppressLint("MissingPermission")
    @PluginMethod
    public void pair(PluginCall call) {
        final String address = call.getString("address");
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || address == null) { call.reject("Printer chuna nahi gaya"); return; }
        if (!hasPerm()) { call.reject("Bluetooth permission do (Allow dabao)"); return; }
        final BluetoothDevice dev = adapter.getRemoteDevice(address);
        if (dev.getBondState() == BluetoothDevice.BOND_BONDED) { call.resolve(); return; }
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null || !address.equals(d.getAddress())) return;
                int state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                int prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
                if (state == BluetoothDevice.BOND_BONDED) { ok[0] = true; done.countDown(); }
                else if (state == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING) { done.countDown(); }
            }
        };
        getContext().registerReceiver(receiver, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED));
        try {
            try { adapter.cancelDiscovery(); } catch (Exception ignored) { }
            if (!dev.createBond()) { call.reject("Pair shuru nahi ho paya"); return; }
            done.await(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            call.reject("Pair error: " + e.getMessage());
            return;
        } finally {
            try { getContext().unregisterReceiver(receiver); } catch (Exception ignored) { }
        }
        if (ok[0]) call.resolve(); else call.reject("Pair nahi hua (PIN galat ya cancel). Dobara try karo.");
    }

    @SuppressLint("MissingPermission")
    private void openClassic(BluetoothDevice dev) throws Exception {
        BluetoothSocket s = null;
        try {
            try {
                s = dev.createRfcommSocketToServiceRecord(SPP);
                s.connect();
            } catch (Exception e1) {
                try { if (s != null) s.close(); } catch (Exception ignored) { }
                try {
                    s = dev.createInsecureRfcommSocketToServiceRecord(SPP);
                    s.connect();
                } catch (Exception e2) {
                    try { if (s != null) s.close(); } catch (Exception ignored) { }
                    Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                    s = (BluetoothSocket) m.invoke(dev, 1);
                    s.connect();
                }
            }
        } catch (Exception e) {
            try { if (s != null) s.close(); } catch (Exception ignored) { }
            throw e;
        }
        socket = s;
        out = s.getOutputStream();
        try { Thread.sleep(300); } catch (InterruptedException ignored) { }
    }

    @SuppressLint("MissingPermission")
    private void openBle(BluetoothDevice dev) throws Exception {
        closeBle();
        connLatch = new CountDownLatch(1);
        bleConnected = false;
        BluetoothGatt g;
        if (Build.VERSION.SDK_INT >= 23) {
            g = dev.connectGatt(getContext(), false, gattCb, BluetoothDevice.TRANSPORT_LE);
        } else {
            g = dev.connectGatt(getContext(), false, gattCb);
        }
        if (g == null) throw new Exception("BLE shuru nahi hua");
        gatt = g;
        if (!connLatch.await(12, TimeUnit.SECONDS) || !bleConnected) {
            closeBle();
            throw new Exception("BLE se nahi juda");
        }
        try { Thread.sleep(400); } catch (InterruptedException ignored) { }
        svcOk = false;
        svcLatch = new CountDownLatch(1);
        if (!g.discoverServices()) { closeBle(); throw new Exception("BLE services nahi mili"); }
        if (!svcLatch.await(10, TimeUnit.SECONDS) || !svcOk) { closeBle(); throw new Exception("BLE services nahi mili"); }

        BluetoothGattCharacteristic pick = null, any = null;
        for (BluetoothGattService s : g.getServices()) {
            String su = s.getUuid().toString().toLowerCase();
            boolean pref = false;
            for (String p : PREF) { if (su.startsWith(p)) { pref = true; break; } }
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                int pr = c.getProperties();
                if ((pr & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0
                        && (pr & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) continue;
                if (any == null) any = c;
                if (pref && pick == null) pick = c;
            }
        }
        if (pick == null) pick = any;
        if (pick == null) { closeBle(); throw new Exception("BLE me writable channel nahi mila"); }
        wch = pick;

        blePayload = 20;
        if (Build.VERSION.SDK_INT >= 21) {
            mtuLatch = new CountDownLatch(1);
            if (g.requestMtu(185)) mtuLatch.await(2, TimeUnit.SECONDS);
        }
    }

    @SuppressLint("MissingPermission")
    @PluginMethod
    public synchronized void connect(PluginCall call) {
        String address = call.getString("address");
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || address == null) { call.reject("Printer chuna nahi gaya"); return; }
        if (!hasPerm()) { call.reject("Bluetooth permission do (Allow dabao)"); return; }
        closeQuiet();
        String classicErr = "";
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(address);
            try { adapter.cancelDiscovery(); } catch (Exception ignored) { }
            boolean bleOnly = dev.getType() == BluetoothDevice.DEVICE_TYPE_LE;
            if (!bleOnly) {
                try {
                    openClassic(dev);
                    call.resolve();
                    return;
                } catch (Exception e) {
                    classicErr = String.valueOf(e.getMessage());
                    socket = null;
                    out = null;
                }
            }
            try {
                openBle(dev);
                call.resolve();
            } catch (Exception e) {
                closeBle();
                call.reject("Connect nahi hua. " + (bleOnly ? "" : "Classic: " + classicErr + " | ") + "BLE: " + e.getMessage());
            }
        } catch (Exception e) {
            call.reject("Connect nahi hua: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void writeBle(byte[] b, int delay) throws Exception {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic c = wch;
        if (g == null || c == null || !bleConnected) throw new Exception("BLE printer juda nahi hai");
        int pr = c.getProperties();
        boolean noResp = (pr & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        c.setWriteType(noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        int n = Math.max(20, blePayload);
        for (int i = 0; i < b.length; i += n) {
            byte[] part = Arrays.copyOfRange(b, i, Math.min(b.length, i + n));
            boolean ok = false;
            for (int tries = 0; tries < 60 && !ok; tries++) {
                if (!bleConnected) throw new Exception("BLE printer beech me chhut gaya");
                writeOk = false;
                writeLatch = new CountDownLatch(1);
                c.setValue(part);
                if (g.writeCharacteristic(c)) {
                    if (!writeLatch.await(2, TimeUnit.SECONDS)) throw new Exception("BLE write timeout");
                    ok = writeOk;
                } else {
                    Thread.sleep(15);
                }
            }
            if (!ok) throw new Exception("BLE write nahi hua");
            if (delay > 0) Thread.sleep(delay);
        }
    }

    @PluginMethod
    public synchronized void write(PluginCall call) {
        String b64 = call.getString("data");
        int chunk = call.getInt("chunk", 256);
        int delay = call.getInt("delay", 10);
        boolean ble = gatt != null;
        if (!ble && out == null) { call.reject("Printer juda nahi hai"); return; }
        if (b64 == null) { call.reject("Data nahi mila"); return; }
        try {
            byte[] b = Base64.decode(b64, Base64.DEFAULT);
            if (ble) {
                writeBle(b, delay);
            } else {
                int n = Math.max(64, Math.min(chunk, 2048));
                for (int i = 0; i < b.length; i += n) {
                    out.write(b, i, Math.min(n, b.length - i));
                    out.flush();
                    if (delay > 0) Thread.sleep(delay);
                }
            }
            call.resolve();
        } catch (Exception e) {
            closeQuiet();
            call.reject("Write error: " + e.getMessage());
        }
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        closeQuiet();
        call.resolve();
    }

    @PluginMethod
    public void isConnected(PluginCall call) {
        JSObject res = new JSObject();
        res.put("connected", (socket != null && socket.isConnected()) || (gatt != null && bleConnected));
        call.resolve(res);
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        Intent i = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
        call.resolve();
    }

    @PluginMethod
    public void shareText(PluginCall call) {
        String text = call.getString("text", "");
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        Intent chooser = Intent.createChooser(send, "Backup bhejo");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(chooser);
        call.resolve();
    }
}
