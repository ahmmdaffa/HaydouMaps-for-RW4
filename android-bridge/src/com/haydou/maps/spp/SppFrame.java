package com.haydou.maps.spp;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Xiaomi Redmi Watch 4 SPP V1 frame (0xBA 0xDC 0xFE ... 0xEF). */
public final class SppFrame {
    public final int channel, flags, opcode, serial, dataType;
    public final byte[] payload;

    public SppFrame(int channel, int flags, int opcode, int serial, int dataType, byte[] payload) {
        this.channel = channel;
        this.flags = flags;
        this.opcode = opcode;
        this.serial = serial;
        this.dataType = dataType;
        this.payload = payload.clone();
    }

    public byte[] encode() {
        byte[] out = new byte[payload.length + 11];
        out[0] = (byte) 0xba;
        out[1] = (byte) 0xdc;
        out[2] = (byte) 0xfe;
        out[3] = (byte) channel;
        out[4] = (byte) flags;
        int length = payload.length + 3;
        out[5] = (byte) length;
        out[6] = (byte) (length >>> 8);
        out[7] = (byte) opcode;
        out[8] = (byte) serial;
        out[9] = (byte) dataType;
        System.arraycopy(payload, 0, out, 10, payload.length);
        out[out.length - 1] = (byte) 0xef;
        return out;
    }

    public static SppFrame read(InputStream input) throws IOException {
        int matched = 0;
        int[] magic = {0xba, 0xdc, 0xfe};
        for (int scanned = 0; matched < 3; scanned++) {
            if (scanned > 8192) throw new IOException("Header frame SPP V1 tidak ditemukan");
            int b = input.read();
            if (b < 0) throw new EOFException("Koneksi Bluetooth ditutup");
            matched = (b == magic[matched]) ? (matched + 1) : ((b == magic[0]) ? 1 : 0);
        }
        byte[] header = exact(input, 7);
        int length = (header[2] & 255) | ((header[3] & 255) << 8);
        if (length < 3 || (header[0] & 0xf0) != 0 || (header[6] & 255) > 2) {
            throw new IOException("Header SPP tidak valid");
        }
        byte[] body = exact(input, length - 3);
        if (input.read() != 0xef) throw new IOException("Footer frame SPP tidak valid");
        return new SppFrame(
                header[0] & 15,
                header[1] & 255,
                header[4] & 255,
                header[5] & 255,
                header[6] & 255,
                body);
    }

    private static byte[] exact(InputStream input, int length) throws IOException {
        byte[] bytes = new byte[length];
        int read = 0;
        while (read < length) {
            int n = input.read(bytes, read, length - read);
            if (n < 0) throw new EOFException("Frame SPP terpotong");
            if (n == 0) continue;
            read += n;
        }
        return bytes;
    }
}
