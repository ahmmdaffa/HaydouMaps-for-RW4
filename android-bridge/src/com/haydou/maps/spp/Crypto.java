package com.haydou.maps.spp;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Xiaomi Redmi Watch 4 SPP V1 cryptography:
 * HKDF-SHA256 key derivation ("miwear-auth") + AES-128-CCM (nonce=12, tag=4, no AAD).
 */
public final class Crypto {
    private Crypto() {}

    public static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) size += part.length;
        byte[] result = new byte[size];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, at, part.length);
            at += part.length;
        }
        return result;
    }

    public static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    public static byte[] derive(byte[] key, byte[] phoneNonce, byte[] watchNonce) throws GeneralSecurityException {
        if (key.length != 16 || phoneNonce.length != 16 || watchNonce.length != 16) {
            throw new GeneralSecurityException("Panjang parameter auth tidak valid");
        }
        byte[] prk = hmac(concat(phoneNonce, watchNonce), key);
        byte[] label = "miwear-auth".getBytes(StandardCharsets.US_ASCII);
        byte[] first = hmac(prk, concat(label, new byte[]{1}));
        byte[] second = hmac(prk, concat(first, label, new byte[]{2}));
        Arrays.fill(prk, (byte) 0);
        return concat(first, second);
    }

    public static byte[] nonce(byte[] prefix, int counter) {
        byte[] n = new byte[12];
        System.arraycopy(prefix, 0, n, 0, 4);
        for (int i = 0; i < 4; i++) {
            n[8 + i] = (byte) (counter >>> (8 * i));
        }
        return n;
    }

    public static byte[] seal(byte[] key, byte[] nonce, byte[] plain) throws GeneralSecurityException {
        Cipher aes = aes(key, nonce, plain.length);
        byte[] tag = cbcTag(aes, nonce, plain);
        byte[] result = new byte[plain.length + 4];
        applyCtr(aes, nonce, plain, result);
        byte[] mask = aes.doFinal(counterBlock(nonce, 0));
        for (int i = 0; i < 4; i++) {
            result[plain.length + i] = (byte) (tag[i] ^ mask[i]);
        }
        return result;
    }

    public static byte[] open(byte[] key, byte[] nonce, byte[] sealed) throws GeneralSecurityException {
        if (sealed.length < 4) throw new GeneralSecurityException("Pesan terenkripsi terpotong");
        int size = sealed.length - 4;
        Cipher aes = aes(key, nonce, size);
        byte[] plain = new byte[size];
        applyCtr(aes, nonce, Arrays.copyOf(sealed, size), plain);
        byte[] tag = cbcTag(aes, nonce, plain);
        byte[] mask = aes.doFinal(counterBlock(nonce, 0));
        byte[] expected = new byte[4];
        for (int i = 0; i < 4; i++) {
            expected[i] = (byte) (tag[i] ^ mask[i]);
        }
        if (!MessageDigest.isEqual(expected, Arrays.copyOfRange(sealed, size, sealed.length))) {
            Arrays.fill(plain, (byte) 0);
            throw new GeneralSecurityException("Autentikasi pesan dari jam gagal");
        }
        return plain;
    }

    private static Cipher aes(byte[] key, byte[] nonce, int size) throws GeneralSecurityException {
        if (key.length != 16 || nonce.length != 12 || size >= 0x1000000) {
            throw new GeneralSecurityException("Parameter AES-CCM tidak valid");
        }
        Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        return aes;
    }

    private static byte[] cbcTag(Cipher aes, byte[] nonce, byte[] plain) throws GeneralSecurityException {
        byte[] block = new byte[16];
        block[0] = 10; // M=4, L=3, no AAD
        System.arraycopy(nonce, 0, block, 1, 12);
        for (int i = 0; i < 3; i++) {
            block[15 - i] = (byte) (plain.length >>> (8 * i));
        }
        byte[] state = aes.doFinal(block);
        for (int at = 0; at < plain.length; at += 16) {
            Arrays.fill(block, (byte) 0);
            System.arraycopy(plain, at, block, 0, Math.min(16, plain.length - at));
            for (int i = 0; i < 16; i++) block[i] ^= state[i];
            state = aes.doFinal(block);
        }
        return state;
    }

    private static byte[] counterBlock(byte[] nonce, int counter) {
        byte[] block = new byte[16];
        block[0] = 2; // L=3 -> L'=2
        System.arraycopy(nonce, 0, block, 1, 12);
        for (int i = 0; i < 3; i++) {
            block[15 - i] = (byte) (counter >>> (8 * i));
        }
        return block;
    }

    private static void applyCtr(Cipher aes, byte[] nonce, byte[] source, byte[] target) throws GeneralSecurityException {
        int blk = 1;
        for (int at = 0; at < source.length; at += 16) {
            byte[] mask = aes.doFinal(counterBlock(nonce, blk++));
            int n = Math.min(16, source.length - at);
            for (int i = 0; i < n; i++) {
                target[at + i] = (byte) (source[at + i] ^ mask[i]);
            }
        }
    }

    public static byte[] unhex(String text) {
        if (text == null) throw new IllegalArgumentException("Auth Key kosong");
        String s = text.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        s = s.replaceAll("\\s+", "");
        if (s.length() != 32 || !s.matches("[0-9a-fA-F]+")) {
            throw new IllegalArgumentException("Auth Key harus 32 karakter hex");
        }
        byte[] bytes = new byte[16];
        for (int i = 0; i < 16; i++) {
            bytes[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }
}
