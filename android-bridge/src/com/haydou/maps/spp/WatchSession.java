package com.haydou.maps.spp;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Direct Classic Bluetooth SPP V1 session to Redmi Watch 4.
 * Supports HKDF auth, RPK discovery (module 20/0), launching HaydouMaps (20/4),
 * and bidirectional interconnect messaging (20/8).
 */
public final class WatchSession implements Closeable {
    public interface Listener {
        void onLog(String msg);
        void onWatchAppMessage(String pkg, String text);
        void onDisconnected(String reason);
    }

    public static final class AppRef {
        public final String pkg;
        public final String name;
        public final byte[] sha;

        public AppRef(String pkg, String name, byte[] sha) {
            this.pkg = pkg;
            this.name = name;
            this.sha = sha.clone();
        }
    }

    private final OutputStream output;
    private final Closeable transport;
    private final Listener listener;
    private final ArrayBlockingQueue<Proto.Message> commandInbox = new ArrayBlockingQueue<>(128);
    private final ArrayBlockingQueue<SppFrame> controlInbox = new ArrayBlockingQueue<>(32);
    private volatile boolean closed;
    private volatile boolean authenticated;
    private volatile IOException failure;
    private byte[] txKey, rxKey, txPrefix, rxPrefix;
    private int serial = 0;
    private int txCounter = 0;

    public WatchSession(InputStream input, OutputStream output, Closeable transport, Listener listener) {
        this.output = output;
        this.transport = transport;
        this.listener = listener;
        Thread reader = new Thread(() -> runReader(input), "haydou-spp-rx");
        reader.setDaemon(true);
        reader.start();
    }

    private void runReader(InputStream input) {
        try {
            while (!closed) {
                SppFrame frame = SppFrame.read(input);
                if (frame.channel == 0) {
                    controlInbox.offer(frame);
                    continue;
                }
                if (frame.channel != 1 && frame.channel != 2) continue;

                byte[] payload = frame.payload;
                if (frame.dataType == 1) {
                    if (rxKey == null) continue;
                    byte[] opened = null;
                    // Format A: 2-byte little-endian counter prefix + AES-CCM sealed payload
                    if (payload.length >= 6) {
                        int rxCnt = (payload[0] & 0xff) | ((payload[1] & 0xff) << 8);
                        try {
                            opened = Crypto.open(rxKey, Crypto.nonce(rxPrefix, rxCnt),
                                    Arrays.copyOfRange(payload, 2, payload.length));
                        } catch (GeneralSecurityException ignored) {}
                    }
                    // Format B: raw AES-CCM sealed payload with counter 0
                    if (opened == null) {
                        try {
                            opened = Crypto.open(rxKey, Crypto.nonce(rxPrefix, 0), payload);
                        } catch (GeneralSecurityException ignored) {}
                    }
                    // Never drop the Bluetooth session on an unexpected encrypted watch packet
                    if (opened == null) continue;
                    payload = opened;
                }
                Proto.Message cmd;
                try {
                    cmd = Proto.parse(payload);
                } catch (IOException ignored) {
                    continue;
                }

                long mod = cmd.number(1, -1);
                long sub = cmd.number(2, -1);

                // Intercept incoming interconnect message from watch app (module 20, sub 8 or 9)
                if (mod == 20 && (sub == 8 || sub == 9)) {
                    try {
                        Proto.Message rpk = cmd.message(22);
                        Proto.Message msg = rpk.message(9);
                        Proto.Message app = msg.message(1);
                        String pkg = app.text(1, "");
                        byte[] data = msg.bytes(2);
                        if (data != null && listener != null) {
                            listener.onWatchAppMessage(pkg, new String(data, StandardCharsets.UTF_8));
                        }
                    } catch (Throwable ignored) {}
                    continue;
                }

                if (!commandInbox.offer(cmd)) {
                    commandInbox.poll();
                    commandInbox.offer(cmd);
                }
            }
        } catch (Throwable t) {
            if (!closed) {
                failure = (t instanceof IOException) ? (IOException) t : new IOException(t);
                if (listener != null) listener.onDisconnected(t.getMessage());
            }
        }
    }

    public boolean isAlive() {
        return authenticated && !closed && failure == null;
    }

    public void authenticate(byte[] pairingKey, int apiLevel, String phoneName) throws Exception {
        if (pairingKey.length != 16) throw new IOException("Auth Key harus 16 byte (32 hex)");

        // Step 1: SPP version probe
        sendFrame(0, 0, 0, new byte[0], true);
        SppFrame ver = controlInbox.poll(2500, TimeUnit.MILLISECONDS);
        if (ver != null && ver.payload.length > 0 && (ver.payload[0] & 255) >= 2) {
            throw new IOException("Jam memakai SPP V2; protokol ini khusus Redmi Watch 4 (SPP V1)");
        }
        log("SPP V1 siap, autentikasi Auth Key...");

        // Step 2: Nonce exchange (module 1, sub 26)
        byte[] phoneNonce = new byte[16];
        new SecureRandom().nextBytes(phoneNonce);
        byte[] appVerify = new Proto.Writer().bytes(1, phoneNonce).build();
        sendPlain(buildCmd(1, 26, 3, new Proto.Writer().bytes(30, appVerify).build()));

        Proto.Message resp = awaitCmd(1, 26, 8000);
        if (resp == null) throw new IOException("Timeout auth langkah 1 (pastikan Mi Fitness / Gadgetbridge ditutup)");
        checkStatus(resp);

        Proto.Message verify = resp.message(3).message(31);
        byte[] watchNonce = verify.bytes(1);
        byte[] watchSig = verify.bytes(2);
        if (watchNonce == null || watchNonce.length != 16 || watchSig == null || watchSig.length != 32) {
            throw new IOException("Format balasan auth jam tidak cocok");
        }

        byte[] derived = Crypto.derive(pairingKey, phoneNonce, watchNonce);
        rxKey = Arrays.copyOfRange(derived, 0, 16);
        txKey = Arrays.copyOfRange(derived, 16, 32);
        rxPrefix = Arrays.copyOfRange(derived, 32, 36);
        txPrefix = Arrays.copyOfRange(derived, 36, 40);
        Arrays.fill(derived, (byte) 0);

        byte[] expectedSig = Crypto.hmac(rxKey, Crypto.concat(watchNonce, phoneNonce));
        if (!MessageDigest.isEqual(watchSig, expectedSig)) {
            throw new GeneralSecurityException("Auth Key tidak cocok dengan Redmi Watch 4 ini");
        }

        // Step 3: Confirm auth (module 1, sub 27)
        byte[] info = new Proto.Writer()
                .number(1, 0)
                .float32(2, apiLevel)
                .text(3, phoneName != null ? phoneName : "Android")
                .number(4, 224)
                .text(5, "ID")
                .build();
        byte[] confirm = new Proto.Writer()
                .bytes(1, Crypto.hmac(txKey, Crypto.concat(phoneNonce, watchNonce)))
                .bytes(2, Crypto.seal(txKey, Crypto.nonce(txPrefix, 0), info))
                .build();
        sendPlain(buildCmd(1, 27, 3, new Proto.Writer().bytes(32, confirm).build()));

        Proto.Message accepted = awaitCmd(1, 27, 8000);
        if (accepted == null) throw new IOException("Timeout auth langkah 2");
        checkStatus(accepted);
        Proto.Message authRes = accepted.message(3);
        if (!authRes.has(33) || authRes.message(33).number(1, 0) != 1) {
            throw new IOException("Jam menolak konfirmasi autentikasi");
        }
        authenticated = true;
        log("Terhubung & terautentikasi ke Redmi Watch 4!");
    }

    public AppRef findInstalledApp(String targetPkg) throws Exception {
        ensureAlive();
        sendEncryptedCmd(buildCmd(20, 0, 0, null));
        Proto.Message resp = awaitCmd(20, 0, 8000);
        if (resp == null) throw new IOException("Timeout membaca daftar RPK di jam");
        checkStatus(resp);

        Proto.Message rpkList = resp.message(22).message(1);
        for (Proto.Field f : rpkList.fields()) {
            if (f.id != 1 || f.wire != 2) continue;
            Proto.Message info = Proto.parse(f.data);
            String pkg = info.text(1, "");
            if (targetPkg.equals(pkg)) {
                byte[] sha = info.bytes(2);
                String name = info.text(5, pkg);
                if (sha == null) sha = new byte[0];
                return new AppRef(pkg, name, sha);
            }
        }
        return null;
    }

    public boolean launchApp(AppRef app) throws Exception {
        ensureAlive();
        byte[] ref = buildAppRef(app);
        byte[] launch = new Proto.Writer()
                .bytes(1, ref)
                .text(2, app.pkg)
                .build();
        byte[] rpkBody = new Proto.Writer().bytes(6, launch).build();
        sendEncryptedCmd(buildCmd(20, 4, 22, rpkBody));
        // Wait briefly for CMD_RPK_LAUNCHED (20/6); some firmware launches immediately without ack
        Proto.Message launched = awaitCmd(20, 6, 2500);
        return launched != null;
    }

    public void sendAppMessage(AppRef app, String jsonUtf8) throws Exception {
        ensureAlive();
        byte[] ref = buildAppRef(app);
        byte[] payload = jsonUtf8.getBytes(StandardCharsets.UTF_8);
        byte[] rpkMsg = new Proto.Writer()
                .bytes(1, ref)
                .bytes(2, payload)
                .build();
        byte[] rpkBody = new Proto.Writer().bytes(9, rpkMsg).build();
        sendEncryptedCmd(buildCmd(20, 8, 22, rpkBody));
    }

    public void sendSessionEnd(AppRef app) {
        try {
            if (!isAlive() || app == null) return;
            byte[] ref = buildAppRef(app);
            byte[] end = new Proto.Writer().bytes(1, ref).number(2, 1).build();
            byte[] rpkBody = new Proto.Writer().bytes(8, end).build();
            sendEncryptedCmd(buildCmd(20, 7, 22, rpkBody));
        } catch (Throwable ignored) {}
    }

    private static byte[] buildAppRef(AppRef app) {
        return new Proto.Writer()
                .text(1, app.pkg)
                .bytes(2, app.sha)
                .build();
    }

    private static byte[] buildCmd(int module, int sub, int bodyField, byte[] body) {
        Proto.Writer w = new Proto.Writer().number(1, module).number(2, sub);
        if (body != null) w.bytes(bodyField, body);
        return w.build();
    }

    private void ensureAlive() throws IOException {
        if (!isAlive()) {
            throw new IOException(failure != null ? failure.getMessage() : "Belum terhubung ke jam");
        }
    }

    private void sendPlain(byte[] payload) throws IOException {
        sendFrame(2, 2, 2, payload, false);
    }

    private synchronized void sendEncryptedCmd(byte[] payload) throws Exception {
        ensureAlive();
        txCounter++;
        if (txCounter > 65000) {
            throw new IOException("Batas counter sesi tercapai, menyambung ulang...");
        }
        byte[] sealed = Crypto.seal(txKey, Crypto.nonce(txPrefix, txCounter), payload);
        byte[] wrapped = Crypto.concat(
                new byte[]{(byte) (txCounter & 0xff), (byte) ((txCounter >>> 8) & 0xff)},
                sealed);
        sendFrame(2, 2, 1, wrapped, false);
    }

    private synchronized void sendFrame(int channel, int op, int dataType, byte[] bytes, boolean needsResp) throws IOException {
        if (closed) throw new IOException("Sesi Bluetooth ditutup");
        int seq = serial++ & 255;
        byte[] encoded = new SppFrame(channel, needsResp ? 0xc0 : 0x80, op, seq, dataType, bytes).encode();
        output.write(encoded);
        output.flush();
    }

    private Proto.Message awaitCmd(int module, int sub, long timeoutMs) throws InterruptedException, IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remMs <= 0) return null;
            if (failure != null) throw new IOException("Koneksi terputus", failure);
            if (closed) throw new IOException("Sesi dibatalkan");
            Proto.Message msg = commandInbox.poll(Math.min(150, remMs), TimeUnit.MILLISECONDS);
            if (msg != null && msg.number(1, -1) == module && msg.number(2, -1) == sub) {
                return msg;
            }
        }
    }

    private static void checkStatus(Proto.Message cmd) throws IOException {
        long st = cmd.number(100, 0);
        if (st != 0) throw new IOException("Jam mengembalikan kode error " + st);
    }

    private void log(String s) {
        if (listener != null) listener.onLog(s);
    }

    @Override
    public void close() {
        closed = true;
        authenticated = false;
        try { transport.close(); } catch (Throwable ignored) {}
        for (byte[] b : new byte[][]{txKey, rxKey, txPrefix, rxPrefix}) {
            if (b != null) Arrays.fill(b, (byte) 0);
        }
        commandInbox.clear();
        controlInbox.clear();
    }
}
