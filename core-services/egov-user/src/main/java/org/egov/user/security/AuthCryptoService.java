package org.egov.user.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * App-layer credential protection (defense-in-depth ON TOP of TLS) using ASYMMETRIC RSA.
 *
 * The browser encrypts credentials with the PUBLIC key served by {@code GET /user/auth/publickey}; this service
 * decrypts them with the PRIVATE key, which never leaves the server. A public key in the browser is not a secret,
 * so this does not reintroduce CWE-798 the way a static symmetric key in JavaScript would.
 *
 * Crypto: RSA/ECB/OAEP with SHA-256 for both the OAEP hash AND MGF1 (matches the browser's WebCrypto RSA-OAEP,
 * which uses MGF1 with the same hash). {@link #maybeDecrypt} is accept-both: a valid RSA ciphertext is decrypted,
 * anything else is returned unchanged (plaintext over TLS still works), so clients that do not encrypt keep working.
 *
 * Key source: {@code auth.rsa.private-key} (base64 PKCS#8, env {@code AUTH_RSA_PRIVATE_KEY}) for stable,
 * multi-replica deployments. If unset, an EPHEMERAL pair is generated at startup (single-instance/dev only).
 */
@Service
@Slf4j
public class AuthCryptoService {

    private static final String KEY_ALGORITHM = "RSA";
    private static final int GENERATED_KEY_SIZE_BITS = 2048;
    private static final String TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";

    private final PrivateKey privateKey;
    private final String publicKeyBase64; // X.509/SPKI, base64
    private final int ciphertextLengthBytes; // RSA ciphertext is always exactly as long as the key's modulus

    public AuthCryptoService(@Value("${auth.rsa.private-key:}") String configuredPrivateKeyB64)
            throws GeneralSecurityException {
        KeyFactory keyFactory = KeyFactory.getInstance(KEY_ALGORITHM);
        if (StringUtils.hasText(configuredPrivateKeyB64)) {
            byte[] pkcs8 = Base64.getDecoder().decode(configuredPrivateKeyB64.trim());
            privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            RSAPrivateCrtKey crtKey = (RSAPrivateCrtKey) privateKey; // a CRT key carries the public exponent
            PublicKey publicKey = keyFactory.generatePublic(
                    new RSAPublicKeySpec(crtKey.getModulus(), crtKey.getPublicExponent()));
            publicKeyBase64 = Base64.getEncoder().encodeToString(publicKey.getEncoded());
            log.info("AuthCryptoService: loaded RSA key pair from auth.rsa.private-key.");
        } else {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KEY_ALGORITHM);
            generator.initialize(GENERATED_KEY_SIZE_BITS);
            KeyPair keyPair = generator.generateKeyPair();
            privateKey = keyPair.getPrivate();
            publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
            log.warn("AuthCryptoService: no auth.rsa.private-key configured — generated an EPHEMERAL RSA key pair. "
                    + "Set AUTH_RSA_PRIVATE_KEY (base64 PKCS#8) so all replicas share one key; otherwise "
                    + "logins routed to a different instance than the one that served the public key will fail.");
        }
        ciphertextLengthBytes = (((RSAKey) privateKey).getModulus().bitLength() + Byte.SIZE - 1) / Byte.SIZE;
    }

    /** Base64 (X.509/SPKI) public key for the browser to import and encrypt with. */
    public String getPublicKeyBase64() {
        return publicKeyBase64;
    }

    /**
     * Decrypts a base64 RSA-OAEP(SHA-256) ciphertext. If the value is not a valid RSA ciphertext for this key
     * (e.g. it is already plaintext), it is returned unchanged — TLS still protects it on the wire.
     */
    public String maybeDecrypt(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        try {
            byte[] ciphertext = Base64.getDecoder().decode(value);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            OAEPParameterSpec oaep = new OAEPParameterSpec(
                    "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
            cipher.init(Cipher.DECRYPT_MODE, privateKey, oaep);
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            // Not RSA ciphertext for this key: treat as plaintext (accept-both). Never log the value.
            return value;
        }
    }

    /**
     * Whether {@code value} has the shape of RSA ciphertext for this service's key size: base64 of exactly the key's
     * ciphertext length. Applied to what {@link #maybeDecrypt} returned, it recognises ciphertext that this key could
     * not decrypt: encrypted with a public key this instance does not hold (served by an instance that has since
     * restarted with a new ephemeral key, or by another replica). Credentials such as passwords and OTPs are far
     * shorter in plaintext, so a decrypted value never has this shape.
     */
    public boolean looksLikeCiphertext(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        try {
            return Base64.getDecoder().decode(value).length == ciphertextLengthBytes;
        } catch (IllegalArgumentException e) {
            return false; // not base64
        }
    }
}
