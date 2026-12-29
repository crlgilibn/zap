package de.ibz.zap;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Passive Meshtastic BLE GATT reader (e.g. Heltec WiFi LoRa 32 V4).
 * Connects to an already bonded/connected Meshtastic device, sends minimal
 * ToRadio.want_config_id to pull NodeInfo + Waypoints, subscribes to FromNum,
 * and emits compact JSON to the WebView UI (Status sheet + LoRa POIs on map).
 */
public final class MeshtasticBleReader {
    private static final String TAG = "ZapLoRaBLE";

    private static final UUID SERVICE_UUID   = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd");
    private static final UUID TORADIO_UUID   = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7");
    private static final UUID FROMRADIO_UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002");
    private static final UUID FROMNUM_UUID   = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453");
    private static final UUID CCCD_UUID      = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onLoraJson(String json);
        void onLoraText(String fromId, String text, float snr);
    }

    private static final class LoraNode {
        long num;
        String longName = "";
        String shortName = "";
        double lat = Double.NaN;
        double lon = Double.NaN;
        int alt = 0;
        float snr = Float.NaN;
        float bestSnr = Float.NaN;
        int batt = -1;
        int hops = -1;
        long lastHeard = 0;
        long firstSeen = 0;
        long lastSeen = 0;
        int seenCount = 1;
    }

    private static final class LoraWaypoint {
        long id;
        String name = "";
        String desc = "";
        double lat = Double.NaN;
        double lon = Double.NaN;
    }

    private final Context ctx;
    private final Listener listener;
    private final java.io.File dbFile;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic chToRadio;
    private BluetoothGattCharacteristic chFromRadio;
    private BluetoothGattCharacteristic chFromNum;

    private String statusText = "Warte auf BT-Gerät";
    private String deviceName = "";
    private boolean connected = false;
    private boolean draining = false;
    private int configNonce = 42;

    private final Map<Long, LoraNode> nodes = new LinkedHashMap<>();
    private final Map<Long, LoraWaypoint> waypoints = new LinkedHashMap<>();

    public MeshtasticBleReader(Context ctx, java.io.File dbFile, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.dbFile = dbFile;
        this.listener = listener;
        loadDb();
    }

    public boolean hasBlePermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    @SuppressLint("MissingPermission")
    public void syncNow() {
        if (!hasBlePermission()) {
            statusText = "BT-Berechtigung fehlt";
            emit();
            return;
        }
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null) {
            statusText = "Kein Bluetooth-Manager";
            emit();
            return;
        }
        BluetoothAdapter adapter = bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            statusText = "Bluetooth aus";
            emit();
            return;
        }
        if (connected && gatt != null && chToRadio != null) {
            statusText = "Synchronisiere …";
            emit();
            sendWantConfig();
            return;
        }
        BluetoothDevice target = findMeshtasticDevice(bm, adapter);
        if (target == null) {
            statusText = "Kein gekoppeltes Meshtastic/LoRa-Gerät";
            deviceName = "";
            emit();
            return;
        }
        deviceName = target.getName() != null ? target.getName() : target.getAddress();
        statusText = "Verbinde mit " + deviceName + " …";
        emit();
        closeGattOnly();
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                gatt = target.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = target.connectGatt(ctx, false, gattCb);
            }
        } catch (Throwable t) {
            statusText = "BLE-Fehler: " + t.getMessage();
            emit();
        }
    }

    @SuppressLint("MissingPermission")
    private BluetoothDevice findMeshtasticDevice(BluetoothManager bm, BluetoothAdapter adapter) {
        try {
            List<BluetoothDevice> active = bm.getConnectedDevices(BluetoothProfile.GATT);
            if (active != null) {
                for (BluetoothDevice d : active) {
                    if (looksLikeMeshtastic(d.getName())) return d;
                }
            }
        } catch (Throwable ignored) {}
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                BluetoothDevice fallback = null;
                for (BluetoothDevice d : bonded) {
                    String n = d.getName();
                    if (n == null) continue;
                    String nl = n.toLowerCase(Locale.ROOT);
                    if (nl.contains("meshtastic") || nl.contains("heltec") || nl.contains("lora") || nl.contains("t-beam") || nl.contains("tbeam")) {
                        return d;
                    }
                    if (looksLikeMeshtastic(n) && fallback == null) fallback = d;
                }
                if (fallback != null) return fallback;
            }
        } catch (Throwable ignored) {}
        return null;
    }
    public boolean sendTextMessage(String text) {
        if (!connected || gatt == null || chToRadio == null || text == null || text.isEmpty()) return false;
        try {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 200) utf8 = java.util.Arrays.copyOf(utf8, 200);
            java.io.ByteArrayOutputStream dataOut = new java.io.ByteArrayOutputStream();
            dataOut.write(0x08); dataOut.write(0x01); // portnum = 1 (TEXT_MESSAGE_APP)
            dataOut.write(0x12); writeVarint(dataOut, utf8.length); dataOut.write(utf8);
            byte[] dataBytes = dataOut.toByteArray();
            java.io.ByteArrayOutputStream pktOut = new java.io.ByteArrayOutputStream();
            pktOut.write(0x15); pktOut.write(0xFF); pktOut.write(0xFF); pktOut.write(0xFF); pktOut.write(0xFF);
            pktOut.write(0x22); writeVarint(pktOut, dataBytes.length); pktOut.write(dataBytes);
            int pktId = (int) (System.currentTimeMillis() & 0x7FFFFFFF);
            pktOut.write(0x35);
            pktOut.write(pktId & 0xFF); pktOut.write((pktId >>> 8) & 0xFF);
            pktOut.write((pktId >>> 16) & 0xFF); pktOut.write((pktId >>> 24) & 0xFF);
            pktOut.write(0x48); pktOut.write(0x03); // hop_limit = 3
            byte[] pktBytes = pktOut.toByteArray();
            java.io.ByteArrayOutputStream toOut = new java.io.ByteArrayOutputStream();
            toOut.write(0x0A); writeVarint(toOut, pktBytes.length); toOut.write(pktBytes);
            chToRadio.setValue(toOut.toByteArray());
            chToRadio.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            return gatt.writeCharacteristic(chToRadio);
        } catch (Throwable e) {
            Log.w(TAG, "sendTextMessage failed: " + e.getMessage());
            return false;
        }
    }

    private static void writeVarint(java.io.ByteArrayOutputStream out, int v) {
        int x = v;
        while ((x & ~0x7F) != 0) {
            out.write((x & 0x7F) | 0x80);
            x >>>= 7;
        }
        out.write(x & 0x7F);
    }

    private static boolean looksLikeMeshtastic(String name) {
        if (name == null || name.isEmpty()) return false;
        String nl = name.toLowerCase(Locale.ROOT);
        if (nl.contains("meshtastic") || nl.contains("heltec") || nl.contains("lora")) return true;
        int us = name.lastIndexOf('_');
        if (us >= 0 && name.length() - us == 5) {
            for (int i = us + 1; i < name.length(); i++) {
                char c = name.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!hex) return false;
            }
            return true;
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private void closeGattOnly() {
        connected = false;
        draining = false;
        chToRadio = null;
        chFromRadio = null;
        chFromNum = null;
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Throwable ignored) {}
            try { gatt.close(); } catch (Throwable ignored) {}
            gatt = null;
        }
    }

    public void close() {
        closeGattOnly();
    }

    @SuppressLint("MissingPermission")
    private void sendWantConfig() {
        if (gatt == null || chToRadio == null) return;
        configNonce = (configNonce + 1) & 0x7FFF;
        if (configNonce < 10) configNonce = 42;
        // ToRadio { uint32 want_config_id = 3; } -> tag = (3 << 3) | 0 = 0x18
        byte[] pkt = encodeVarintField(3, configNonce);
        try {
            chToRadio.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            chToRadio.setValue(pkt);
            gatt.writeCharacteristic(chToRadio);
        } catch (Throwable t) {
            Log.w(TAG, "write ToRadio failed: " + t.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void drainFromRadio() {
        if (gatt == null || chFromRadio == null || draining) return;
        draining = true;
        try {
            if (!gatt.readCharacteristic(chFromRadio)) draining = false;
        } catch (Throwable t) {
            draining = false;
        }
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true;
                statusText = "Verbunden (" + deviceName + ") · suche Service …";
                emit();
                try { g.requestMtu(512); } catch (Throwable ignored) { g.discoverServices(); }
            } else {
                connected = false;
                draining = false;
                statusText = "Getrennt" + (deviceName.isEmpty() ? "" : " (" + deviceName + ")");
                emit();
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            g.discoverServices();
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(SERVICE_UUID);
            if (svc == null) {
                statusText = deviceName + ": kein Meshtastic-Service";
                emit();
                return;
            }
            chToRadio = svc.getCharacteristic(TORADIO_UUID);
            chFromRadio = svc.getCharacteristic(FROMRADIO_UUID);
            chFromNum = svc.getCharacteristic(FROMNUM_UUID);
            statusText = "Verbunden (" + deviceName + ")";
            emit();
            if (chFromNum != null) {
                try {
                    g.setCharacteristicNotification(chFromNum, true);
                    BluetoothGattDescriptor cccd = chFromNum.getDescriptor(CCCD_UUID);
                    if (cccd != null) {
                        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        g.writeDescriptor(cccd);
                    } else {
                        sendWantConfig();
                    }
                } catch (Throwable t) {
                    sendWantConfig();
                }
            } else {
                sendWantConfig();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            sendWantConfig();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (TORADIO_UUID.equals(c.getUuid())) {
                main.postDelayed(new Runnable() {
                    @Override public void run() { drainFromRadio(); }
                }, 120);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (!FROMRADIO_UUID.equals(c.getUuid())) return;
            byte[] val = c.getValue();
            if (status != BluetoothGatt.GATT_SUCCESS || val == null || val.length == 0) {
                draining = false;
                if (connected && !deviceName.isEmpty()) statusText = "Verbunden (" + deviceName + ")";
                saveDb();
                emit();
                return;
            }
            try {
                parseFromRadio(val, 0, val.length);
            } catch (Throwable ignored) {}
            emit();
            try {
                if (!g.readCharacteristic(chFromRadio)) draining = false;
            } catch (Throwable t) {
                draining = false;
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (FROMNUM_UUID.equals(c.getUuid())) {
                main.post(new Runnable() {
                    @Override public void run() { drainFromRadio(); }
                });
            }
        }
    };

    // ===== Minimal zero-dependency Meshtastic Protobuf wire parser =====
    private static byte[] encodeVarintField(int fieldNum, int value) {
        List<Byte> b = new ArrayList<>();
        b.add((byte) ((fieldNum << 3) | 0));
        int v = value;
        while ((v & ~0x7F) != 0) {
            b.add((byte) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        b.add((byte) (v & 0x7F));
        byte[] out = new byte[b.size()];
        for (int i = 0; i < b.size(); i++) out[i] = b.get(i);
        return out;
    }

    private static final class PbPos { int i; PbPos(int i) { this.i = i; } }

    private static long readVarint(byte[] b, int end, PbPos p) {
        long res = 0;
        int shift = 0;
        while (p.i < end && shift < 64) {
            int c = b[p.i++] & 0xFF;
            res |= (long) (c & 0x7F) << shift;
            if ((c & 0x80) == 0) break;
            shift += 7;
        }
        return res;
    }

    private static int readFixed32(byte[] b, int end, PbPos p) {
        if (p.i + 4 > end) { p.i = end; return 0; }
        int v = (b[p.i] & 0xFF) | ((b[p.i + 1] & 0xFF) << 8) | ((b[p.i + 2] & 0xFF) << 16) | ((b[p.i + 3] & 0xFF) << 24);
        p.i += 4;
        return v;
    }

    private static void skipField(byte[] b, int end, PbPos p, int wt) {
        if (wt == 0) readVarint(b, end, p);
        else if (wt == 1) p.i = Math.min(end, p.i + 8);
        else if (wt == 2) { int len = (int) readVarint(b, end, p); p.i = Math.min(end, p.i + Math.max(0, len)); }
        else if (wt == 5) p.i = Math.min(end, p.i + 4);
        else p.i = end;
    }

    private void parseFromRadio(byte[] b, int off, int end) {
        PbPos p = new PbPos(off);
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (wt == 2) {
                int len = (int) readVarint(b, end, p);
                int subEnd = Math.min(end, p.i + Math.max(0, len));
                if (fn == 4) parseNodeInfo(b, p.i, subEnd);
                else if (fn == 2) parseMeshPacket(b, p.i, subEnd);
                p.i = subEnd;
            } else {
                skipField(b, end, p, wt);
            }
        }
    }

    private void parseNodeInfo(byte[] b, int off, int end) {
        PbPos p = new PbPos(off);
        LoraNode n = new LoraNode();
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 0) n.num = readVarint(b, end, p) & 0xFFFFFFFFL;
            else if (fn == 2 && wt == 2) {
                int len = (int) readVarint(b, end, p);
                int subEnd = Math.min(end, p.i + Math.max(0, len));
                parseUser(b, p.i, subEnd, n);
                p.i = subEnd;
            } else if (fn == 3 && wt == 2) {
                int len = (int) readVarint(b, end, p);
                int subEnd = Math.min(end, p.i + Math.max(0, len));
                parsePosition(b, p.i, subEnd, n);
                p.i = subEnd;
            } else if (fn == 4 && wt == 5) n.snr = Float.intBitsToFloat(readFixed32(b, end, p));
            else if (fn == 5 && wt == 5) n.lastHeard = readFixed32(b, end, p) & 0xFFFFFFFFL;
            else if (fn == 6 && wt == 2) {
                int len = (int) readVarint(b, end, p);
                int subEnd = Math.min(end, p.i + Math.max(0, len));
                parseDeviceMetrics(b, p.i, subEnd, n);
                p.i = subEnd;
            } else if (fn == 9 && wt == 0) n.hops = (int) readVarint(b, end, p);
            else skipField(b, end, p, wt);
        }
        if (n.num != 0) {
            synchronized (nodes) {
                LoraNode old = nodes.get(n.num);
                if (old != null) {
                    if (n.longName.isEmpty()) n.longName = old.longName;
                    if (n.shortName.isEmpty()) n.shortName = old.shortName;
                    if (Double.isNaN(n.lat)) { n.lat = old.lat; n.lon = old.lon; n.alt = old.alt; }
                    if (n.batt < 0) n.batt = old.batt;
                }
                nodes.put(n.num, n);
            }
        }
    }

    private static void parseUser(byte[] b, int off, int end, LoraNode n) {
        PbPos p = new PbPos(off);
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (wt == 2) {
                int len = (int) readVarint(b, end, p);
                int subEnd = Math.min(end, p.i + Math.max(0, len));
                if (fn == 2) n.longName = new String(b, p.i, subEnd - p.i, StandardCharsets.UTF_8);
                else if (fn == 3) n.shortName = new String(b, p.i, subEnd - p.i, StandardCharsets.UTF_8);
                p.i = subEnd;
            } else skipField(b, end, p, wt);
        }
    }

    private static void parsePosition(byte[] b, int off, int end, LoraNode n) {
        PbPos p = new PbPos(off);
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 5) { int li = readFixed32(b, end, p); if (li != 0) n.lat = li * 1e-7; }
            else if (fn == 2 && wt == 5) { int lo = readFixed32(b, end, p); if (lo != 0) n.lon = lo * 1e-7; }
            else if (fn == 3 && wt == 0) n.alt = (int) readVarint(b, end, p);
            else skipField(b, end, p, wt);
        }
    }

    private static void parseDeviceMetrics(byte[] b, int off, int end, LoraNode n) {
        PbPos p = new PbPos(off);
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 0) n.batt = (int) readVarint(b, end, p);
            else skipField(b, end, p, wt);
        }
    }

    private void parseMeshPacket(byte[] b, int off, int end) {
        PbPos p = new PbPos(off);
        long fromNum = 0;
        float rxSnr = Float.NaN;
        int decOff = -1, decEnd = -1;
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 5) fromNum = readFixed32(b, end, p) & 0xFFFFFFFFL;
            else if (fn == 4 && wt == 2) {
                int len = (int) readVarint(b, end, p);
                decOff = p.i;
                decEnd = Math.min(end, p.i + Math.max(0, len));
                p.i = decEnd;
            } else if (fn == 8 && wt == 5) rxSnr = Float.intBitsToFloat(readFixed32(b, end, p));
            else skipField(b, end, p, wt);
        }
        if (decOff >= 0) parseDataPayload(b, decOff, decEnd, fromNum, rxSnr);
    }

    private void parseDataPayload(byte[] b, int off, int end, long fromNum, float rxSnr) {
        PbPos p = new PbPos(off);
        int portnum = 0;
        int payOff = -1, payEnd = -1;
        while (p.i < end) {
            long tag = readVarint(b, end, p);
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 0) portnum = (int) readVarint(b, end, p);
            else if (fn == 2 && wt == 2) {
                int len = (int) readVarint(b, end, p);
                payOff = p.i;
                payEnd = Math.min(end, p.i + Math.max(0, len));
                p.i = payEnd;
            } else skipField(b, end, p, wt);
        }
        if (payOff < 0) return;
        if (portnum == 3 && fromNum != 0) { // POSITION_APP
            synchronized (nodes) {
                LoraNode n = nodes.get(fromNum);
                if (n == null) { n = new LoraNode(); n.num = fromNum; nodes.put(fromNum, n); }
                parsePosition(b, payOff, payEnd, n);
                if (!Float.isNaN(rxSnr)) n.snr = rxSnr;
            }
        } else if (portnum == 8) { // WAYPOINT_APP
            LoraWaypoint wp = new LoraWaypoint();
            PbPos qp = new PbPos(payOff);
            while (qp.i < payEnd) {
                long tag = readVarint(b, payEnd, qp);
                int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
                if (fn == 1 && wt == 0) wp.id = readVarint(b, payEnd, qp);
                else if (fn == 2 && wt == 5) { int li = readFixed32(b, payEnd, qp); if (li != 0) wp.lat = li * 1e-7; }
                else if (fn == 3 && wt == 5) { int lo = readFixed32(b, payEnd, qp); if (lo != 0) wp.lon = lo * 1e-7; }
                else if (fn == 6 && wt == 2) {
                    int len = (int) readVarint(b, payEnd, qp);
                    int se = Math.min(payEnd, qp.i + Math.max(0, len));
                    wp.name = new String(b, qp.i, se - qp.i, StandardCharsets.UTF_8);
                    qp.i = se;
                } else if (fn == 7 && wt == 2) {
                    int len = (int) readVarint(b, payEnd, qp);
                    int se = Math.min(payEnd, qp.i + Math.max(0, len));
                    wp.desc = new String(b, qp.i, se - qp.i, StandardCharsets.UTF_8);
                    qp.i = se;
                } else skipField(b, payEnd, qp, wt);
            }
            if (!Double.isNaN(wp.lat) && !Double.isNaN(wp.lon)) {
                synchronized (waypoints) { waypoints.put(wp.id != 0 ? wp.id : System.currentTimeMillis(), wp); }
            }
        } else if (portnum == 1) { // TEXT_MESSAGE_APP
            final String txt = new String(b, payOff, payEnd - payOff, StandardCharsets.UTF_8).trim();
            if (!txt.isEmpty()) {
                String fromLbl = String.format(Locale.US, "!%08x", fromNum);
                synchronized (nodes) {
                    LoraNode n = nodes.get(fromNum);
                    if (n != null && !n.shortName.isEmpty()) fromLbl = n.shortName;
                }
                final String fLbl = fromLbl;
                final float fSnr = rxSnr;
                main.post(new Runnable() {
                    @Override public void run() { listener.onLoraText(fLbl, txt, fSnr); }
                });
            }
        }
    }

    private static String jEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c >= 0x20) sb.append(c);
        }
        return sb.toString();
    }

    private void loadDb() {
        if (dbFile == null || !dbFile.isFile()) return;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(dbFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\t", -1);
                if (p.length >= 11 && "N".equals(p[0])) {
                    LoraNode n = new LoraNode();
                    n.num = Long.parseLong(p[1], 16);
                    n.shortName = p[2];
                    n.longName = p[3];
                    n.lat = p[4].isEmpty() ? Double.NaN : Double.parseDouble(p[4]);
                    n.lon = p[5].isEmpty() ? Double.NaN : Double.parseDouble(p[5]);
                    n.alt = p[6].isEmpty() ? 0 : Integer.parseInt(p[6]);
                    n.snr = p[7].isEmpty() ? Float.NaN : Float.parseFloat(p[7]);
                    n.bestSnr = n.snr;
                    n.batt = p[8].isEmpty() ? -1 : Integer.parseInt(p[8]);
                    n.hops = p[9].isEmpty() ? -1 : Integer.parseInt(p[9]);
                    n.seenCount = p[10].isEmpty() ? 1 : Math.max(1, Integer.parseInt(p[10]));
                    if (p.length >= 13) {
                        n.firstSeen = p[11].isEmpty() ? 0L : Long.parseLong(p[11]);
                        n.lastSeen = p[12].isEmpty() ? 0L : Long.parseLong(p[12]);
                    }
                    synchronized (nodes) { nodes.put(n.num, n); }
                } else if (p.length >= 6 && "W".equals(p[0])) {
                    LoraWaypoint w = new LoraWaypoint();
                    w.id = Long.parseLong(p[1]);
                    w.name = p[2];
                    w.desc = p[3];
                    w.lat = Double.parseDouble(p[4]);
                    w.lon = Double.parseDouble(p[5]);
                    synchronized (waypoints) { waypoints.put(w.id, w); }
                }
            }
            if (!nodes.isEmpty()) statusText = "DB geladen (" + nodes.size() + " Nodes)";
        } catch (Throwable ignored) {}
    }

    private static String tsvClean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private void saveDb() {
        if (dbFile == null) return;
        try (java.io.BufferedWriter bw = new java.io.BufferedWriter(new java.io.FileWriter(dbFile, false))) {
            long nowSec = System.currentTimeMillis() / 1000L;
            synchronized (nodes) {
                for (LoraNode n : nodes.values()) {
                    if (n.firstSeen == 0) n.firstSeen = nowSec;
                    n.lastSeen = nowSec;
                    if (!Float.isNaN(n.snr) && (Float.isNaN(n.bestSnr) || n.snr > n.bestSnr)) n.bestSnr = n.snr;
                    bw.write("N\t" + Long.toHexString(n.num)
                        + "\t" + tsvClean(n.shortName)
                        + "\t" + tsvClean(n.longName)
                        + "\t" + (Double.isNaN(n.lat) ? "" : String.format(Locale.US, "%.6f", n.lat))
                        + "\t" + (Double.isNaN(n.lon) ? "" : String.format(Locale.US, "%.6f", n.lon))
                        + "\t" + n.alt
                        + "\t" + (Float.isNaN(n.snr) ? "" : String.format(Locale.US, "%.1f", n.snr))
                        + "\t" + n.batt
                        + "\t" + n.hops
                        + "\t" + n.seenCount
                        + "\t" + n.firstSeen
                        + "\t" + n.lastSeen + "\n");
                }
            }
            synchronized (waypoints) {
                for (LoraWaypoint w : waypoints.values()) {
                    bw.write("W\t" + w.id
                        + "\t" + tsvClean(w.name)
                        + "\t" + tsvClean(w.desc)
                        + "\t" + String.format(Locale.US, "%.6f", w.lat)
                        + "\t" + String.format(Locale.US, "%.6f", w.lon) + "\n");
                }
            }
        } catch (Throwable ignored) {}
    }

    public void emitCurrent() {
        emit();
    }

    private void emit() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"connected\":").append(connected ? "true" : "false")
          .append(",\"device\":\"").append(jEsc(deviceName))
          .append("\",\"status\":\"").append(jEsc(statusText))
          .append("\",\"nodes\":[");
        boolean first = true;
        synchronized (nodes) {
            for (LoraNode n : nodes.values()) {
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":\"").append(String.format(Locale.US, "!%08x", n.num))
                  .append("\",\"name\":\"").append(jEsc(n.longName))
                  .append("\",\"short\":\"").append(jEsc(n.shortName))
                  .append("\",\"lat\":").append(Double.isNaN(n.lat) ? "null" : String.format(Locale.US, "%.6f", n.lat))
                  .append(",\"lon\":").append(Double.isNaN(n.lon) ? "null" : String.format(Locale.US, "%.6f", n.lon))
                  .append(",\"alt\":").append(n.alt)
                  .append(",\"snr\":").append(Float.isNaN(n.snr) ? "null" : String.format(Locale.US, "%.1f", n.snr))
                  .append(",\"batt\":").append(n.batt)
                  .append(",\"hops\":").append(n.hops)
                  .append(",\"seen\":").append(n.seenCount)
                  .append(",\"heard\":").append(n.lastHeard).append('}');
            }
        }
        sb.append("],\"waypoints\":[");
        first = true;
        synchronized (waypoints) {
            for (LoraWaypoint w : waypoints.values()) {
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":").append(w.id)
                  .append(",\"name\":\"").append(jEsc(w.name))
                  .append("\",\"desc\":\"").append(jEsc(w.desc))
                  .append("\",\"lat\":").append(String.format(Locale.US, "%.6f", w.lat))
                  .append(",\"lon\":").append(String.format(Locale.US, "%.6f", w.lon)).append('}');
            }
        }
        sb.append("]}");
        final String js = sb.toString();
        main.post(new Runnable() {
            @Override public void run() { listener.onLoraJson(js); }
        });
    }
}
