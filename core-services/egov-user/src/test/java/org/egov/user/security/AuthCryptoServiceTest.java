package org.egov.user.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import org.junit.Test;

public class AuthCryptoServiceTest {

    @Test
    public void maybeDecrypt_withValueEncryptedWithPublicKey_returnsPlaintext() throws Exception {
        AuthCryptoService service = new AuthCryptoService("");

        String ciphertext = encryptLikeBrowser(service.getPublicKeyBase64(), "Emp@2026");

        assertEquals("Emp@2026", service.maybeDecrypt(ciphertext));
    }

    @Test
    public void maybeDecrypt_withPlaintext_returnsItUnchanged() throws Exception {
        AuthCryptoService service = new AuthCryptoService("");

        assertEquals("9999999999", service.maybeDecrypt("9999999999"));
        assertEquals("not base64 at all!", service.maybeDecrypt("not base64 at all!"));
        assertEquals("", service.maybeDecrypt(""));
        assertNull(service.maybeDecrypt(null));
    }

    @Test
    public void maybeDecrypt_withCiphertextForAnotherKey_returnsItUnchanged() throws Exception {
        AuthCryptoService service = new AuthCryptoService("");
        String otherReplicasCiphertext = encryptLikeBrowser(new AuthCryptoService("").getPublicKeyBase64(), "x");

        assertEquals(otherReplicasCiphertext, service.maybeDecrypt(otherReplicasCiphertext));
    }

    @Test
    public void looksLikeCiphertext_withCiphertextForThisOrAnotherKeyOfTheSameSize_isTrue() throws Exception {
        AuthCryptoService service = new AuthCryptoService("");
        String otherReplicasCiphertext = encryptLikeBrowser(new AuthCryptoService("").getPublicKeyBase64(), "x");

        assertTrue(service.looksLikeCiphertext(encryptLikeBrowser(service.getPublicKeyBase64(), "x")));
        assertTrue(service.looksLikeCiphertext(otherReplicasCiphertext));
        // What maybeDecrypt hands back for ciphertext it cannot decrypt.
        assertTrue(service.looksLikeCiphertext(service.maybeDecrypt(otherReplicasCiphertext)));
    }

    @Test
    public void looksLikeCiphertext_withPlaintextOrDecryptedValue_isFalse() throws Exception {
        AuthCryptoService service = new AuthCryptoService("");

        assertFalse(service.looksLikeCiphertext(
                service.maybeDecrypt(encryptLikeBrowser(service.getPublicKeyBase64(), "Emp@2026"))));
        assertFalse(service.looksLikeCiphertext("Emp@2026"));
        assertFalse(service.looksLikeCiphertext("123456"));
        assertFalse(service.looksLikeCiphertext("not base64 at all!"));
        assertFalse(service.looksLikeCiphertext(Base64.getEncoder().encodeToString(new byte[255])));
        assertFalse(service.looksLikeCiphertext(""));
        assertFalse(service.looksLikeCiphertext(null));
    }

    @Test
    public void constructor_withConfiguredPrivateKey_servesItsPublicKeyAndDecrypts() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        String privateKey = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());

        AuthCryptoService replicaA = new AuthCryptoService(privateKey);
        AuthCryptoService replicaB = new AuthCryptoService(privateKey);

        assertEquals(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()),
                replicaA.getPublicKeyBase64());
        assertEquals("shared", replicaB.maybeDecrypt(encryptLikeBrowser(replicaA.getPublicKeyBase64(), "shared")));
    }

    /** RSA-OAEP with SHA-256 for both the hash and MGF1, as WebCrypto does. */
    private static String encryptLikeBrowser(String publicKeyBase64, String plaintext)
            throws GeneralSecurityException {
        PublicKey publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        return Base64.getEncoder().encodeToString(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
    }
}
