package dev.mobile.relay;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class Envelope {
    static byte[] encrypt(SecretKey key, String path, byte[] data) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(("relay-v1:" + path).getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal(data);
        byte[] iv = cipher.getIV();
        if (iv.length != 12) throw new GeneralSecurityException("Invalid nonce");
        return ByteBuffer.allocate(12 + encrypted.length).put(iv).put(encrypted).array();
    }

    static byte[] decrypt(SecretKey key, String path, byte[] data) throws GeneralSecurityException {
        if (data.length < 28) throw new GeneralSecurityException("Truncated envelope");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
        cipher.updateAAD(("relay-v1:" + path).getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(data, 12, data.length - 12);
    }
}
