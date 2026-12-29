package dev.tokenfuse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

@Component
public class Vault {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    public Vault(@Value("${MASTER_KEY}") String encoded) {
        byte[] raw = Base64.getDecoder().decode(encoded);
        if (raw.length != 32) throw new IllegalArgumentException("MASTER_KEY must contain 32 bytes");
        key = new SecretKeySpec(raw, "AES");
    }

    public String issue() {
        return "sk_sn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random(32));
    }

    private byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    public String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public String seal(String id, String value) {
        byte[] iv = random(12);
        byte[] data = crypt(Cipher.ENCRYPT_MODE, iv, id, value.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + data.length).put(iv).put(data).array());
    }

    public String open(String id, String value) {
        byte[] data = Base64.getDecoder().decode(value);
        return new String(crypt(Cipher.DECRYPT_MODE, Arrays.copyOf(data, 12), id,
                Arrays.copyOfRange(data, 12, data.length)), StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode, byte[] iv, String id, byte[] data) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(id.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot access provider secret", ex);
        }
    }
}
