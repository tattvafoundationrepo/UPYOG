package org.egov.user.security;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.QuadCurve2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * Server-side CAPTCHA (fixes CWE-804 / weak client-side CAPTCHA).
 *
 * The challenge text is generated HERE and rendered to a PNG — it is NEVER sent to the browser as
 * readable text, so it cannot be scraped from the DOM. Verification also happens HERE, so calling the
 * authenticate API directly cannot bypass the CAPTCHA.
 *
 * The challenge is STATELESS: {@code generate()} returns an opaque {@code captchaId} of the form
 * {@code <expiryEpochMs>.<base64url(HMAC-SHA256(secret, answer|expiry))>}. The plaintext answer
 * is never stored server-side and is not present in the token. {@code verify()} recomputes the HMAC from
 * the user's submitted answer and constant-time compares. A short TTL plus an in-memory single-use set
 * prevents replay of a solved token.
 *
 * Multi-replica note: set {@code auth.captcha.hmac-secret} (a shared random secret) so any replica can
 * verify a token minted by another. The single-use set is per-instance; combined with the short TTL this
 * is acceptable (a solved token could at worst be replayed once per replica within the TTL window). For
 * strict single-use across replicas, back the consumed-set with Redis.
 */
@Service
@Slf4j
public class CaptchaService {

    public static final String CAPTCHA_ID = "captchaId";
    public static final String IMAGE = "image";

    // Lowercase letters only — no digits. The font draws genuine lowercase letterforms (see buildFont),
    // so what is rendered is exactly what the user types; verification is case-SENSITIVE (see verify),
    // which this satisfies because both the drawn glyph and the expected answer are lowercase.
    // i, l and o are omitted as visually ambiguous with one another and with 1/0.
    // Keep this in sync with generateCaptchaText() in the employee login page.
    private static final String CHARS = "abcdefghjkmnpqrstuvwxyz";
    private static final String HMAC_ALGO = "HmacSHA256";
    private static final int GENERATED_SECRET_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Color[] PALETTE = {
            new Color(0x2f, 0x2a, 0x1c), new Color(0x4a, 0x46, 0x36),
            new Color(0x7a, 0x6a, 0x2c), new Color(0xb8, 0x96, 0x2f), new Color(0x5c, 0x58, 0x48)
    };

    // Self-contained bitmap font for the captcha alphabet. Glyphs are drawn as geometry (see
    // renderPng/glyphOutline) so rendering NEVER touches the native AWT font stack / libfreetype — the
    // captcha renders on any base image with no fonts installed. This map is keyed by the lowercase letter.
    private static final int GLYPH_COLS = 5;
    private static final int GLYPH_ROWS = 9;
    private static final Map<Character, int[]> FONT = buildFont();

    static {
        // AWT image rendering must run headless inside the service container.
        System.setProperty("java.awt.headless", "true");
        // Encode the PNG entirely in memory. ImageIO otherwise spools through a temp file in
        // java.io.tmpdir, which fails on a read-only or full container filesystem and surfaces as a
        // captcha image that never renders.
        ImageIO.setUseCache(false);
    }

    private final byte[] secret;
    private final int length;
    private final long ttlSeconds;

    /** token -> expiryEpochMs of tokens already redeemed, to block replay until they expire anyway. */
    private final Map<String, Long> consumed = new ConcurrentHashMap<>();

    public CaptchaService(@Value("${auth.captcha.hmac-secret:}") String configuredSecret,
                          @Value("${auth.captcha.length:6}") int length,
                          @Value("${auth.captcha.ttl-seconds:120}") long ttlSeconds) {
        verifyAlphabet();
        this.length = length;
        this.ttlSeconds = ttlSeconds;
        if (StringUtils.hasText(configuredSecret)) {
            secret = configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
            log.info("CaptchaService: using configured auth.captcha.hmac-secret.");
        } else {
            secret = new byte[GENERATED_SECRET_BYTES];
            RANDOM.nextBytes(secret);
            log.warn("CaptchaService: no auth.captcha.hmac-secret configured — generated an EPHEMERAL secret. "
                    + "Set AUTH_CAPTCHA_HMAC_SECRET so all replicas can verify each other's captcha tokens.");
        }
    }

    /**
     * True lowercase letterforms on a 5x9 grid. The rows are a real typographic baseline grid:
     * rows 0-1 are the ascender zone (b, d, f, h, k, l, t), rows 2-6 the x-height body that every
     * letter fills, and rows 7-8 the descender zone (g, j, p, q, y). Letters with neither an ascender
     * nor a descender (a, c, e, m, n, o, ...) occupy only rows 2-6, which is exactly what makes the
     * rendered challenge read as lowercase rather than as small capitals.
     */
    private static Map<Character, int[]> buildFont() {
        Map<Character, int[]> f = new HashMap<>();
        //                        asc    asc    ─────── x-height body ───────    desc   desc
        f.put('a', new int[]{0b00000, 0b00000, 0b01110, 0b00001, 0b01111, 0b10001, 0b01111, 0b00000, 0b00000});
        f.put('b', new int[]{0b10000, 0b10000, 0b11110, 0b10001, 0b10001, 0b10001, 0b11110, 0b00000, 0b00000});
        f.put('c', new int[]{0b00000, 0b00000, 0b01110, 0b10001, 0b10000, 0b10001, 0b01110, 0b00000, 0b00000});
        f.put('d', new int[]{0b00001, 0b00001, 0b01111, 0b10001, 0b10001, 0b10001, 0b01111, 0b00000, 0b00000});
        f.put('e', new int[]{0b00000, 0b00000, 0b01110, 0b10001, 0b11111, 0b10000, 0b01110, 0b00000, 0b00000});
        f.put('f', new int[]{0b00110, 0b01001, 0b01000, 0b11110, 0b01000, 0b01000, 0b01000, 0b00000, 0b00000});
        f.put('g', new int[]{0b00000, 0b00000, 0b01111, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001, 0b01110});
        f.put('h', new int[]{0b10000, 0b10000, 0b11110, 0b10001, 0b10001, 0b10001, 0b10001, 0b00000, 0b00000});
        f.put('j', new int[]{0b00010, 0b00000, 0b00110, 0b00010, 0b00010, 0b00010, 0b00010, 0b10010, 0b01100});
        f.put('k', new int[]{0b10000, 0b10000, 0b10010, 0b10100, 0b11000, 0b10100, 0b10010, 0b00000, 0b00000});
        f.put('m', new int[]{0b00000, 0b00000, 0b11010, 0b10101, 0b10101, 0b10101, 0b10101, 0b00000, 0b00000});
        f.put('n', new int[]{0b00000, 0b00000, 0b10110, 0b11001, 0b10001, 0b10001, 0b10001, 0b00000, 0b00000});
        f.put('p', new int[]{0b00000, 0b00000, 0b11110, 0b10001, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000});
        f.put('q', new int[]{0b00000, 0b00000, 0b01111, 0b10001, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001});
        f.put('r', new int[]{0b00000, 0b00000, 0b10110, 0b11001, 0b10000, 0b10000, 0b10000, 0b00000, 0b00000});
        f.put('s', new int[]{0b00000, 0b00000, 0b01111, 0b10000, 0b01110, 0b00001, 0b11110, 0b00000, 0b00000});
        f.put('t', new int[]{0b01000, 0b01000, 0b11110, 0b01000, 0b01000, 0b01001, 0b00110, 0b00000, 0b00000});
        f.put('u', new int[]{0b00000, 0b00000, 0b10001, 0b10001, 0b10001, 0b10011, 0b01101, 0b00000, 0b00000});
        f.put('v', new int[]{0b00000, 0b00000, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100, 0b00000, 0b00000});
        f.put('w', new int[]{0b00000, 0b00000, 0b10001, 0b10001, 0b10101, 0b10101, 0b01010, 0b00000, 0b00000});
        f.put('x', new int[]{0b00000, 0b00000, 0b10001, 0b01010, 0b00100, 0b01010, 0b10001, 0b00000, 0b00000});
        f.put('y', new int[]{0b00000, 0b00000, 0b10001, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001, 0b01110});
        f.put('z', new int[]{0b00000, 0b00000, 0b11111, 0b00010, 0b00100, 0b01000, 0b11111, 0b00000, 0b00000});
        return f;
    }

    /**
     * Fails fast if the alphabet and the glyph table ever drift apart, or the alphabet stops being lowercase.
     * renderPng silently skips a character it has no glyph for, which would ship a blank or short captcha to
     * every user; and verification is case-sensitive, so an uppercase entry would render a glyph whose expected
     * answer differs in case from what the user sees. Better to refuse to start.
     */
    private static void verifyAlphabet() {
        StringBuilder missing = new StringBuilder();
        StringBuilder cased = new StringBuilder();
        for (char c : CHARS.toCharArray()) {
            if (!FONT.containsKey(Character.toLowerCase(c))) {
                missing.append(c);
            }
            if (c != Character.toLowerCase(c)) {
                cased.append(c);
            }
        }
        if (missing.length() > 0) {
            throw new IllegalStateException(
                    "CaptchaService: no glyph for character(s) '" + missing + "' in CHARS — the captcha "
                    + "image would render blank. Add the glyph to buildFont() or remove it from CHARS.");
        }
        if (cased.length() > 0) {
            throw new IllegalStateException(
                    "CaptchaService: CHARS contains non-lowercase character(s) '" + cased + "'. The font "
                    + "draws lowercase letterforms and verification is case-sensitive, so the user could "
                    + "not type what is drawn. Use lowercase in CHARS.");
        }
    }

    /**
     * Generates a fresh challenge.
     *
     * @return map with {@code captchaId} (opaque signed token) and {@code image} (a data:image/png;base64 URI).
     */
    public Map<String, String> generate() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
        }
        String answer = sb.toString();

        long expiry = nowMillis() + ttlSeconds * 1000L;
        String token = expiry + "." + base64Url(hmac(answer + "|" + expiry));

        Map<String, String> challenge = new HashMap<>();
        challenge.put(CAPTCHA_ID, token);
        challenge.put(IMAGE, renderPng(answer));
        return Collections.unmodifiableMap(challenge);
    }

    /**
     * Verifies a submitted answer against its token. Rejects on: missing input, malformed token,
     * expiry, replay (already consumed), or answer mismatch. On success the token is marked consumed.
     */
    public boolean verify(String captchaId, String answer) {
        if (!StringUtils.hasText(captchaId) || !StringUtils.hasText(answer)) {
            return false;
        }

        int dot = captchaId.indexOf('.');
        if (dot <= 0) {
            return false;
        }

        long expiry;
        try {
            expiry = Long.parseLong(captchaId.substring(0, dot));
        } catch (NumberFormatException e) {
            return false;
        }
        String providedMac = captchaId.substring(dot + 1);

        purgeExpired();
        if (nowMillis() > expiry) {
            return false;
        }

        // Case-SENSITIVE: the answer must be typed exactly as rendered. Only surrounding whitespace is forgiven.
        String expectedMac = base64Url(hmac(answer.trim() + "|" + expiry));
        boolean ok = MessageDigest.isEqual(
                expectedMac.getBytes(StandardCharsets.UTF_8), providedMac.getBytes(StandardCharsets.UTF_8));
        // Single-use: putIfAbsent consumes the token atomically, so a replay — even a concurrent one — is rejected.
        return ok && consumed.putIfAbsent(captchaId, expiry) == null;
    }

    // ── internals ──────────────────────────────────────────────────────────

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(secret, HMAC_ALGO));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC computation failed", e);
        }
    }

    private static String base64Url(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private void purgeExpired() {
        long now = nowMillis();
        consumed.entrySet().removeIf(e -> e.getValue() < now);
    }

    private long nowMillis() {
        return System.currentTimeMillis();
    }

    /**
     * Renders the challenge to a PNG using the built-in bitmap font — only geometry fills, never AWT
     * text rendering, so it does not depend on native fonts (libfreetype) and works on a bare slim image.
     *
     * The glyph bits are converted to a single rounded outline per character ({@link #glyphOutline}) and
     * filled with antialiasing, rather than stamped as hard pixel blocks.
     */
    private String renderPng(String text) {
        int w = 200, h = 60;
        int n = text.length();
        // The 9-row grid spans ascender to descender, so the box is taller than the x-height it reads as.
        double glyphW = 22, glyphH = 44;
        double gap = 5;
        double totalW = n * glyphW + (n - 1) * gap;
        double startX = Math.max(4, (w - totalW) / 2);
        double baseY = (h - glyphH) / 2;

        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

            // Soft diagonal background, matching the front-end's empCaptchaBg gradient.
            g.setPaint(new GradientPaint(0, 0, new Color(0xf7, 0xf5, 0xec), w, h, Color.WHITE));
            g.fillRect(0, 0, w, h);

            // Faint speckle noise.
            for (int i = 0; i < 45; i++) {
                Color c = PALETTE[RANDOM.nextInt(PALETTE.length)];
                g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 70 + RANDOM.nextInt(60)));
                double r = 1 + RANDOM.nextDouble() * 1.6;
                g.fill(new Ellipse2D.Double(RANDOM.nextDouble() * w, RANDOM.nextDouble() * h, r, r));
            }

            // Glyphs: each is a rounded outline, jittered and slightly rotated so it reads as handwritten
            // rather than as a pixel grid, which also keeps it awkward for naive OCR.
            double x = startX;
            for (int i = 0; i < n; i++) {
                int[] glyph = FONT.get(Character.toLowerCase(text.charAt(i)));
                if (glyph == null) {
                    x += glyphW + gap;
                    continue;
                }

                // Every glyph is drawn on the same full-height grid: the ascender/x-height/descender
                // zones are baked into the bitmap itself (see buildFont), so the letters already sit on
                // a shared baseline with the right relative heights.
                double yJitter = RANDOM.nextDouble() * 5 - 2.5;
                double rotation = Math.toRadians(RANDOM.nextDouble() * 20 - 10);

                AffineTransform saved = g.getTransform();
                g.translate(x + glyphW / 2, baseY + yJitter + glyphH / 2);
                g.rotate(rotation);
                g.translate(-glyphW / 2, -glyphH / 2);
                g.setColor(PALETTE[RANDOM.nextInt(3)]);
                g.fill(glyphOutline(glyph, glyphW, glyphH));
                g.setTransform(saved);

                x += glyphW + gap;
            }

            // A few soft curved strokes across the image, like the SVG challenge's wave noise.
            g.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            for (int i = 0; i < 3; i++) {
                Color c = PALETTE[2 + RANDOM.nextInt(3)];
                g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 90));
                double y0 = 8 + RANDOM.nextDouble() * (h - 16);
                double y1 = 8 + RANDOM.nextDouble() * (h - 16);
                double cy = RANDOM.nextDouble() * h;
                g.draw(new QuadCurve2D.Double(0, y0, w / 2.0, cy, w, y1));
            }

            ByteArrayOutputStream png = new ByteArrayOutputStream();
            ImageIO.write(img, "png", png);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("Captcha image rendering failed", e);
        } finally {
            g.dispose();
        }
    }

    /**
     * Builds one smooth filled outline for a glyph, scaled to {@code targetW x targetH}.
     *
     * The bitmap is treated as a skeleton rather than as pixels: every set cell becomes a point at its
     * centre, and each point is joined to its set right/down/diagonal neighbours by a line. Stroking that
     * skeleton with a round cap and join — at a width wider than one cell — and taking the stroked outline
     * yields continuous letterforms with rounded ends, instead of a visible grid of squares. Pure
     * geometry, so the AWT font stack (libfreetype) is still never touched.
     */
    private static Shape glyphOutline(int[] glyph, double targetW, double targetH) {
        double cw = targetW / GLYPH_COLS;
        double ch = targetH / GLYPH_ROWS;

        Path2D.Double skeleton = new Path2D.Double();
        // Neighbour offsets: right, down, and both diagonals. Only "forward" directions are needed, since
        // every pair is visited once from its upper-left member.
        int[][] neighbours = {{1, 0}, {0, 1}, {1, 1}, {-1, 1}};

        for (int row = 0; row < GLYPH_ROWS; row++) {
            for (int col = 0; col < GLYPH_COLS; col++) {
                if (!isSet(glyph, row, col)) {
                    continue;
                }
                double x = (col + 0.5) * cw;
                double y = (row + 0.5) * ch;

                boolean joined = false;
                for (int[] d : neighbours) {
                    int nc = col + d[0], nr = row + d[1];
                    if (!isSet(glyph, nr, nc)) {
                        continue;
                    }
                    skeleton.moveTo(x, y);
                    skeleton.lineTo((nc + 0.5) * cw, (nr + 0.5) * ch);
                    joined = true;
                }
                // An isolated cell still needs a dot, or it would vanish from the skeleton.
                if (!joined) {
                    skeleton.moveTo(x, y);
                    skeleton.lineTo(x + 0.01, y);
                }
            }
        }

        // Slightly under one cell: wide enough that adjacent cells merge into one stroke, narrow enough
        // that the counters of dense glyphs stay open.
        double stroke = Math.min(cw, ch) * 0.92;
        Area outline = new Area(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                .createStrokedShape(skeleton));
        return new Path2D.Double(outline);
    }

    /** True when the bitmap has the cell at {@code (row, col)} set; false for out-of-range cells. */
    private static boolean isSet(int[] glyph, int row, int col) {
        if (row < 0 || row >= GLYPH_ROWS || col < 0 || col >= GLYPH_COLS) {
            return false;
        }
        return (glyph[row] & (1 << (GLYPH_COLS - 1 - col))) != 0;
    }
}
