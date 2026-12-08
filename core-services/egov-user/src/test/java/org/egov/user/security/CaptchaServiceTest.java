package org.egov.user.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.Test;

/** Server-side CAPTCHA verification (CWE-804 bypass protection). */
public class CaptchaServiceTest {

    private static final String SECRET = "shared-secret";
    private static final String ANSWER = "AB34CD";

    @Test
    public void generate_returnsOpaqueIdAndPngImage_neverTheAnswer() {
        // Rendering uses a built-in bitmap font (no AWT text / libfreetype), so this runs on any host.
        Map<String, String> challenge = new CaptchaService("test-secret-123", 6, 120L).generate();

        assertNotNull(challenge.get(CaptchaService.CAPTCHA_ID));
        assertTrue("image must be a PNG data URI", challenge.get(CaptchaService.IMAGE)
                .startsWith("data:image/png;base64,"));
        assertTrue("captchaId must be <expiry>.<mac>", challenge.get(CaptchaService.CAPTCHA_ID).contains("."));
    }

    @Test
    public void verify_correctAnswer_passesOnceThenReplayIsRejected() throws Exception {
        CaptchaService captcha = new CaptchaService(SECRET, 6, 120L);
        String token = token(SECRET, ANSWER, future());

        assertTrue("correct answer must verify", captcha.verify(token, ANSWER));
        assertFalse("replay of a consumed token must be rejected", captcha.verify(token, ANSWER));
    }

    @Test
    public void verify_wrongExpiredMalformedOrBlankInput_isRejected() throws Exception {
        CaptchaService captcha = new CaptchaService(SECRET, 6, 120L);
        String good = token(SECRET, ANSWER, future());

        assertFalse("wrong answer rejected", captcha.verify(good, "wrongo"));
        assertFalse("expired token rejected", captcha.verify(token(SECRET, ANSWER, past()), ANSWER));
        assertFalse("null id rejected", captcha.verify(null, "x"));
        assertFalse("malformed id rejected", captcha.verify("no-dot", "x"));
        assertFalse("blank answer rejected", captcha.verify(good, ""));
    }

    @Test
    public void verify_isCaseSensitive() throws Exception {
        CaptchaService captcha = new CaptchaService(SECRET, 6, 120L);
        String token = token(SECRET, ANSWER, future());

        assertFalse("lower-case answer must NOT be accepted", captcha.verify(token, "ab34cd"));
        assertFalse("mixed-case answer must NOT be accepted", captcha.verify(token, "Ab34Cd"));
        assertTrue("exact-case answer must be accepted", captcha.verify(token, ANSWER));
    }

    @Test
    public void verify_forgivesSurroundingWhitespace() throws Exception {
        CaptchaService captcha = new CaptchaService(SECRET, 6, 120L);

        assertTrue(captcha.verify(token(SECRET, ANSWER, future()), "  AB34CD  "));
    }

    @Test
    public void verify_tokenSignedWithAnotherSecret_isRejected() throws Exception {
        CaptchaService captcha = new CaptchaService(SECRET, 6, 120L);

        assertFalse(captcha.verify(token("attacker-secret", ANSWER, future()), ANSWER));
    }

    @Test
    public void alphabet_isLowercaseLettersOnly_withoutAmbiguousCharacters() throws Exception {
        // The answer is never returned, so assert on the alphabet constant the generator draws from.
        Field field = CaptchaService.class.getDeclaredField("CHARS");
        field.setAccessible(true);
        String chars = (String) field.get(null);

        // Verification is case-sensitive and the font draws lowercase letterforms, so an uppercase entry would
        // render a glyph the user could not type correctly. The constructor enforces the same at startup.
        assertEquals("CHARS must be lowercase to match the rendered glyphs", chars.toLowerCase(), chars);
        for (char c : chars.toCharArray()) {
            assertTrue("CHARS must contain letters only, found: " + c, Character.isLetter(c));
        }
        for (char c : "ilo".toCharArray()) {
            assertEquals("visually ambiguous character must be excluded: " + c, -1, chars.indexOf(c));
        }
    }

    private static long future() {
        return System.currentTimeMillis() + 120_000L;
    }

    private static long past() {
        return System.currentTimeMillis() - 1_000L;
    }

    /** A captchaId as generate() mints it: {@code <expiry>.<base64url(HMAC(secret, answer|expiry))>}. */
    private static String token(String secret, String answer, long expiry) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signature = mac.doFinal((answer + "|" + expiry).getBytes(StandardCharsets.UTF_8));
        return expiry + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    }
}
