package dev.mobile.relay;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;

class EnvelopeCheck {
    public static void main(String[] args) throws Exception {
        SecretKeySpec key = new SecretKeySpec(new byte[32], "AES");
        byte[] reply = Envelope.decrypt(key, "replies/test", Base64.getDecoder().decode(args[0]));
        if (!new String(reply, StandardCharsets.UTF_8).equals("{\"status\":\"ok\"}")) throw new AssertionError();
        byte[] encoded = Envelope.encrypt(key, "inbox", "{\"prompt\":\"你好\"}".getBytes(StandardCharsets.UTF_8));
        System.out.print(Base64.getEncoder().encodeToString(encoded));
    }
}
