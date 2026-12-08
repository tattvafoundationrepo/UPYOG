package org.egov.user.web.controller;

import static org.egov.user.config.UserServiceConstants.USER_CLIENT_ID;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.egov.tracer.model.CustomException;
import org.egov.tracer.model.Error;
import org.egov.tracer.model.ErrorRes;
import org.egov.user.domain.model.enums.UserType;
import org.egov.user.domain.service.OtpExpiryService;
import org.egov.user.security.AuthCryptoService;
import org.egov.user.security.CaptchaService;
import org.egov.user.security.SessionRegistryService;
import org.egov.user.web.contract.ChangePasswordRequest;
import org.egov.user.web.contract.ForgotPasswordRequest;
import org.egov.user.web.errorhandlers.PasswordUpdateError;
import org.egov.user.web.errorhandlers.PasswordUpdateErrorTranslator;
import org.egov.user.web.validator.PasswordUpdateValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.common.OAuth2AccessToken;
import org.springframework.security.oauth2.provider.token.TokenStore;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * Browser login and password endpoints, hardened on top of this service's own OAuth and password endpoints
 * (moved here from bmc-service-v1). Paths are relative to the context path {@code /user}:
 * <ul>
 * <li>{@code GET /auth/publickey}, {@code GET /auth/captcha}: pre-login bootstrap — the RSA public key the browser
 * may encrypt credentials with, and a server-generated CAPTCHA.</li>
 * <li>{@code POST /authenticate}: verifies the CAPTCHA, decrypts the credentials, gets a token from
 * {@code /oauth/token} and ends the user's previous session.</li>
 * <li>{@code POST /forget/_password}, {@code POST /update/_password}: decrypt and pre-validate a password change,
 * pass it to {@code /password/nologin/_update} or {@code /password/_update}, and translate their errors.</li>
 * </ul>
 * Those platform endpoints are called over HTTP at {@code egov.user.host}, as {@code UserService} already does for
 * the token, so the same OAuth client authentication, request validation and error rendering apply as for any other
 * caller.
 *
 * SECURITY: TLS protects credentials in transit. As an app-layer defense-in-depth layer the browser MAY
 * additionally RSA-encrypt credential fields with the public key; they are decrypted here with
 * {@link AuthCryptoService#maybeDecrypt}, which is accept-both, so plaintext over TLS also works.
 *
 * DEPLOYMENT: the gateway must route these paths to this service. All of them except {@code /update/_password} are
 * called before login, so they must be in the gateway's open-endpoints whitelist.
 */
@RestController
@Slf4j
public class OAuthController {

    private static final String TOKEN_PATH = "/user/oauth/token";
    private static final String FORGOT_PASSWORD_PATH = "/user/password/nologin/_update";
    private static final String UPDATE_PASSWORD_PATH = "/user/password/_update";
    // Basic credentials of the OAuth client registered in AuthorizationServerConfiguration, which has no secret.
    private static final String CLIENT_AUTHORIZATION = "Basic "
            + Base64.getEncoder().encodeToString((USER_CLIENT_ID + ":").getBytes(StandardCharsets.UTF_8));
    private static final String ACCESS_TOKEN = "access_token";
    private static final String CITIZEN = UserType.CITIZEN.name();
    private static final String EMPLOYEE = UserType.EMPLOYEE.name();

    // Bounded timeouts: a login makes up to two token calls, so a hung token endpoint must fail fast instead of
    // stalling the login request indefinitely (the default has no timeout).
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    // Previous-session revocation attempts (see invalidatePreviousSession). The pause grows per attempt.
    private static final int LOGOUT_ATTEMPTS = 3;

    private final AuthCryptoService authCryptoService;
    private final CaptchaService captchaService;
    private final SessionRegistryService sessionRegistryService;
    private final PasswordUpdateValidator passwordUpdateValidator;
    private final PasswordUpdateErrorTranslator passwordUpdateErrorTranslator;
    private final TokenStore tokenStore;
    private final OtpExpiryService otpExpiryService;

    @Value("${egov.user.host}")
    private String userHost;

    // Whether a valid server-side CAPTCHA is mandatory for employee logins on /authenticate. Default true (strict).
    // AUTH_CAPTCHA_REQUIRED=false is a STOPGAP only, for clients that send no captchaId: the gate is then skipped
    // when no token is supplied, which reopens CWE-804 (a client-only captcha is bypassed by calling the API
    // directly). Keep it true in production.
    @Value("${auth.captcha.required:true}")
    private boolean captchaRequired;

    @Value("${session.logout.retry-backoff-ms:200}")
    private long logoutRetryBackoffMs;

    private RestTemplate restTemplate = buildRestTemplate();

    public OAuthController(AuthCryptoService authCryptoService, CaptchaService captchaService,
                           SessionRegistryService sessionRegistryService,
                           PasswordUpdateValidator passwordUpdateValidator,
                           PasswordUpdateErrorTranslator passwordUpdateErrorTranslator, TokenStore tokenStore,
                           OtpExpiryService otpExpiryService) {
        this.authCryptoService = authCryptoService;
        this.captchaService = captchaService;
        this.sessionRegistryService = sessionRegistryService;
        this.passwordUpdateValidator = passwordUpdateValidator;
        this.passwordUpdateErrorTranslator = passwordUpdateErrorTranslator;
        this.tokenStore = tokenStore;
        this.otpExpiryService = otpExpiryService;
    }

    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        return new RestTemplate(factory);
    }

    /** Public RSA key (base64 SPKI) the browser uses to encrypt credentials. Not a secret. */
    @GetMapping("/auth/publickey")
    public ResponseEntity<Map<String, String>> getAuthPublicKey() {
        return ResponseEntity.ok(Collections.singletonMap("publicKey", authCryptoService.getPublicKeyBase64()));
    }

    /**
     * Server-generated CAPTCHA challenge: returns {@code {captchaId, image}} (image is a data:image/png;base64 URI).
     * Sits under the same {@code /auth/*} bootstrap path as the public key so it is reachable before login.
     */
    @GetMapping("/auth/captcha")
    public ResponseEntity<Map<String, String>> getCaptcha() {
        return ResponseEntity.ok(captchaService.generate());
    }

    /**
     * Login. Employee logins must carry a valid server-issued CAPTCHA (unless {@code auth.captcha.required=false});
     * citizen OTP logins have no CAPTCHA. On success returns the token response of {@code /oauth/token}; a rejection
     * by it is returned with its status and body unchanged.
     */
    @PostMapping("/authenticate")
    public ResponseEntity<?> authenticateUser(
            @RequestParam("username") String username,
            @RequestParam("password") String password,
            @RequestParam("userType") String userType,
            @RequestParam("tenantId") String tenantId,
            @RequestParam("scope") String scope,
            @RequestParam("grant_type") String grantType,
            @RequestParam(value = "captchaId", required = false) String captchaId,
            @RequestParam(value = "captchaAnswer", required = false) String captchaAnswer) {

        // Server-side CAPTCHA gate: verified here so calling this API directly cannot bypass it.
        // Employee logins: strict mode (captchaRequired=true, the default) always requires a valid captcha.
        // Citizen logins (OTP, no captcha on the citizen pages) skip the gate, but are pinned to userType=CITIZEN
        // below, so a captcha-less request can never authenticate an employee account — however userType was
        // spelled. Any captchaId that IS supplied is always verified, so a present captcha can't be spoofed.
        boolean captchaProvided = StringUtils.hasText(captchaId);
        boolean employeeLogin = EMPLOYEE.equalsIgnoreCase(userType);
        if (((captchaRequired && employeeLogin) || captchaProvided)
                && !captchaService.verify(captchaId, captchaAnswer)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(errorBody("invalid_captcha", "Invalid or expired captcha"));
        }
        String loginUserType = !employeeLogin && !captchaProvided ? CITIZEN : userType;

        try {
            String plainUsername = authCryptoService.maybeDecrypt(username);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            headers.set(HttpHeaders.AUTHORIZATION, CLIENT_AUTHORIZATION);

            // Only these fields are forwarded: in particular never a client-supplied "isInternal", with which
            // /oauth/token skips the password check.
            MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
            body.add("username", plainUsername);
            body.add("password", authCryptoService.maybeDecrypt(password));
            body.add("grant_type", grantType);
            body.add("scope", scope);
            body.add("tenantId", tenantId);
            body.add("userType", loginUserType);

            String tokenUrl = userHost + TOKEN_PATH;
            HttpEntity<MultiValueMap<String, String>> request = new HttpEntity<>(body, headers);
            Map<String, Object> authBody = requestToken(tokenUrl, request);

            // The credentials are verified now. Make sure this login gets its OWN token (see issueFreshToken).
            // Not for citizens: their "password" is a one-time OTP, already consumed by the call above, so the
            // re-login inside issueFreshToken would always be rejected ("Invalid login credentials").
            if (!CITIZEN.equalsIgnoreCase(loginUserType)) {
                authBody = issueFreshToken(authBody, request, tokenUrl);
            }

            // Single-session enforcement: on a fresh login, terminate the user's previous session.
            enforceSingleSession(plainUsername, tenantId, loginUserType, authBody);

            return ResponseEntity.ok(authBody);

        } catch (HttpClientErrorException ex) {
            log.warn("Authentication rejected by the token endpoint: status={}", ex.getStatusCode());
            return ResponseEntity.status(ex.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ex.getResponseBodyAsString());
        } catch (RuntimeException e) {
            log.error("Authentication failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("Authentication failed", "Authentication failed"));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> requestToken(String tokenUrl, HttpEntity<MultiValueMap<String, String>> request) {
        return restTemplate.postForEntity(tokenUrl, request, Map.class).getBody();
    }

    /**
     * The OAuth token service RE-USES a still-valid access token when the same user logs in again with the same
     * client: device 2 receives exactly device 1's token, so both share one session and there is no "previous
     * token" to end (CWE-1018). To guarantee every login its own session, the token just returned is revoked and
     * a new one is requested with the same, already-verified credentials. Any other device holding the old token
     * is signed out on its next request.
     *
     * If the old token cannot be confirmed as revoked, the original response is returned (the login must not
     * break; enforceSingleSession still runs). If it WAS revoked but re-issuing fails, the login fails, since
     * returning a dead token would only bounce the user back to the login page.
     */
    private Map<String, Object> issueFreshToken(Map<String, Object> authBody,
                                                HttpEntity<MultiValueMap<String, String>> request, String tokenUrl) {
        Object token = authBody == null ? null : authBody.get(ACCESS_TOKEN);
        if (token == null) {
            return authBody;
        }

        if (!invalidatePreviousSession(token.toString())) {
            log.error("SECURITY: could not revoke the (possibly shared) login token; issuing it as-is — another "
                    + "device using the same account may stay signed in (CWE-1018).");
            return authBody;
        }

        Map<String, Object> fresh = requestToken(tokenUrl, request);
        Object freshToken = fresh == null ? null : fresh.get(ACCESS_TOKEN);
        if (freshToken == null || freshToken.equals(token)) {
            throw new IllegalStateException("the token endpoint did not issue a new access token after the old one "
                    + "was revoked");
        }
        return fresh;
    }

    /**
     * Records the newly-issued token as the user's active session and, if a different token was already active,
     * revokes that previous token so the earlier session ends across all services. Best-effort: any failure here
     * must never block a successful login.
     */
    private void enforceSingleSession(String username, String tenantId, String userType,
                                      Map<String, Object> authResponse) {
        try {
            Object token = authResponse == null ? null : authResponse.get(ACCESS_TOKEN);
            if (token == null) {
                return;
            }

            String userKey = SessionRegistryService.userKey(username, tenantId, userType);
            String previousToken = sessionRegistryService.swap(userKey, token.toString());
            if (previousToken == null || previousToken.equals(token.toString())) {
                return;
            }

            invalidatePreviousSession(previousToken);
        } catch (RuntimeException e) {
            // Never fail the login because the previous-session revocation could not be completed.
            log.error("SECURITY: could not enforce single session on login: {}", e.getMessage());
        }
    }

    /**
     * Removes {@code previousToken} from the token store — as {@code POST /_logout} does — which ends that session
     * for every service, and returns whether the session is now over. A token that is no longer in the store has
     * already ended (expired or logged out): also success. Store errors (e.g. Redis briefly unavailable) are retried
     * up to {@link #LOGOUT_ATTEMPTS} times. Failures never throw — the caller decides; misses are logged with a
     * {@code SECURITY:} prefix for alerting.
     */
    private boolean invalidatePreviousSession(String previousToken) {
        String lastError = null;
        for (int attempt = 1; attempt <= LOGOUT_ATTEMPTS; attempt++) {
            try {
                OAuth2AccessToken storedToken = tokenStore.readAccessToken(previousToken);
                if (storedToken == null) {
                    log.info("Session token had already ended.");
                    return true;
                }
                tokenStore.removeAccessToken(storedToken);
                log.info("Session token invalidated.");
                return true;
            } catch (RuntimeException e) {
                lastError = e.getClass().getSimpleName();
                if (attempt < LOGOUT_ATTEMPTS && !pauseBeforeRetry(attempt)) {
                    lastError = "interrupted";
                    break;
                }
            }
        }
        log.error("SECURITY: session token could NOT be invalidated after retrying — the user may have two "
                + "active sessions (CWE-1018): {}", lastError);
        return false;
    }

    /** Waits a little longer before each retry. Returns false when interrupted. */
    private boolean pauseBeforeRetry(int attempt) {
        try {
            Thread.sleep(logoutRetryBackoffMs * attempt);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Forgot password: sets a new password for a user who is not logged in, authorised by the OTP sent to them.
     * Errors are returned as {@code Errors[0].code/message} with a {@link PasswordUpdateError} code: 400 for
     * problems the user can fix (wrong OTP, weak password, ...), 500 when the update fails otherwise.
     */
    @PostMapping("/forget/_password")
    public ResponseEntity<?> forgetPassword(@RequestBody ForgotPasswordRequest request) {
        request.setNewPassword(decryptPasswordField(request.getNewPassword()));
        request.setConfirmPassword(decryptPasswordField(request.getConfirmPassword()));
        request.setOtpReference(decryptPasswordField(request.getOtpReference()));
        // Validated before the update, which uses up the OTP before it checks the password.
        passwordUpdateValidator.validate(request);
        return forwardPasswordUpdate(FORGOT_PASSWORD_PATH, request,
                body -> passwordUpdateErrorTranslator.translateForgotPassword(body)
                        .map(rejection -> tellExpiredOtpApart(rejection, request)),
                PasswordUpdateError.PASSWORD_RESET_FAILED);
    }

    /**
     * egov-otp rejects an expired OTP exactly like a wrong one, so an {@code INVALID_OTP} whose OTP turns out to be one
     * of the user's expired OTPs is answered as {@code OTP_EXPIRED}. Only a rejected OTP is looked at, so a successful
     * reset costs nothing extra. Best-effort: if the check fails, the rejection is returned as it was.
     */
    private CustomException tellExpiredOtpApart(CustomException rejection, ForgotPasswordRequest request) {
        if (!PasswordUpdateError.INVALID_OTP.name().equals(rejection.getCode())) {
            return rejection;
        }
        try {
            return otpExpiryService.isExpiredOtp(request.toDomain(), request.getRequestInfo())
                    ? PasswordUpdateError.OTP_EXPIRED.toException()
                    : rejection;
        } catch (RuntimeException e) {
            log.warn("Could not check whether the rejected OTP had expired, answering INVALID_OTP (the check reads "
                    + "egov-otp's eg_token table from egov-user's database): {}", e.getClass().getSimpleName());
            return rejection;
        }
    }

    /**
     * Update password: changes the password of the logged-in user (identified by the auth token).
     * Errors are returned as {@code Errors[0].code/message} with a {@link PasswordUpdateError} code: 400 for
     * problems the user can fix (wrong current password, weak password, ...), 500 when the update fails otherwise.
     */
    @PostMapping("/update/_password")
    public ResponseEntity<?> updatePassword(@RequestBody ChangePasswordRequest request) {
        request.setExistingPassword(decryptPasswordField(request.getExistingPassword()));
        request.setNewPassword(decryptPasswordField(request.getNewPassword()));
        request.setConfirmPassword(decryptPasswordField(request.getConfirmPassword()));
        passwordUpdateValidator.validate(request);
        return forwardPasswordUpdate(UPDATE_PASSWORD_PATH, request,
                passwordUpdateErrorTranslator::translateUpdatePassword, PasswordUpdateError.PASSWORD_UPDATE_FAILED);
    }

    /**
     * Decrypts a field of a password request, plaintext passing through as before. Ciphertext that this instance
     * cannot decrypt was encrypted with a public key it does not hold (the page fetched it before this service
     * restarted with a new key, or from another replica). Passed on as if it were plaintext it would only produce a
     * misleading error: the same password encrypts to a different value every time, so it would be reported as
     * "passwords do not match", or the OTP as wrong. The user is asked to reload the page instead, before anything
     * is validated, so the OTP stays usable.
     */
    private String decryptPasswordField(String value) {
        String decrypted = authCryptoService.maybeDecrypt(value);
        if (authCryptoService.looksLikeCiphertext(decrypted)) {
            log.warn("Password request encrypted with an unknown public key: the page is older than this instance's "
                    + "key (set AUTH_RSA_PRIVATE_KEY so that every instance and restart shares one key)");
            throw PasswordUpdateError.ENCRYPTION_KEY_MISMATCH.toException();
        }
        return decrypted;
    }

    /**
     * Posts a password update to {@code path} and returns its response body unchanged. A rejection the user can
     * fix is thrown as a {@link CustomException} (400, rendered by the tracer); any other failure gets
     * {@code failure} as a 500.
     */
    private ResponseEntity<?> forwardPasswordUpdate(String path, Object request,
                                                    Function<String, Optional<CustomException>> translateRejection,
                                                    PasswordUpdateError failure) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> response = restTemplate.exchange(
                    userHost + path, HttpMethod.POST, new HttpEntity<>(request, headers), String.class);
            return ResponseEntity.ok(response.getBody());
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() != HttpStatus.BAD_REQUEST) {
                log.error("Error updating password: {} answered {}", path, e.getStatusCode());
                return serverError(failure);
            }
            Optional<CustomException> userError = translateRejection.apply(e.getResponseBodyAsString());
            if (!userError.isPresent()) {
                log.error("Error updating password: {} rejected the request with an unrecognised error", path);
                return serverError(failure);
            }
            log.info("Password update rejected: code={}", userError.get().getCode());
            throw userError.get();
        } catch (RuntimeException e) {
            log.error("Error updating password", e);
            return serverError(failure);
        }
    }

    // Same ErrorRes shape as the tracer renders for a CustomException, but 500: not a failure the user can fix.
    private static ResponseEntity<ErrorRes> serverError(PasswordUpdateError failure) {
        Error error = new Error();
        error.setCode(failure.name());
        error.setMessage(failure.message());
        error.setDescription(failure.message());
        ErrorRes errorRes = new ErrorRes();
        errorRes.setErrors(Collections.singletonList(error));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorRes);
    }

    private static Map<String, String> errorBody(String error, String message) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("message", message);
        return body;
    }
}
