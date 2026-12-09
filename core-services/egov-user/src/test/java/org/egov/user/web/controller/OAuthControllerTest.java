package org.egov.user.web.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import org.egov.common.contract.request.RequestInfo;
import org.egov.tracer.model.CustomException;
import org.egov.tracer.model.ErrorRes;
import org.egov.user.domain.model.NonLoggedInUserUpdatePasswordRequest;
import org.egov.user.domain.model.enums.UserType;
import org.egov.user.domain.service.OtpExpiryService;
import org.egov.user.security.AuthCryptoService;
import org.egov.user.security.CaptchaService;
import org.egov.user.security.SessionRegistryService;
import org.egov.user.web.contract.ChangePasswordRequest;
import org.egov.user.web.contract.ForgotPasswordRequest;
import org.egov.user.web.errorhandlers.PasswordUpdateErrorTranslator;
import org.egov.user.web.validator.PasswordUpdateValidator;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.security.oauth2.common.DefaultOAuth2AccessToken;
import org.springframework.security.oauth2.common.OAuth2AccessToken;
import org.springframework.security.oauth2.provider.token.TokenStore;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The browser login and password endpoints moved from bmc-service-v1: the server-side CAPTCHA gate (CWE-804),
 * single-session enforcement (CWE-1018) and the forgot/update password flows, against a mocked token endpoint,
 * password endpoints and token store.
 */
public class OAuthControllerTest {

    private static final String USER_HOST = "http://egov-user.local";
    private static final String TOKEN_URL = USER_HOST + "/user/oauth/token";
    private static final String FORGOT_URL = USER_HOST + "/user/password/nologin/_update";
    private static final String UPDATE_URL = USER_HOST + "/user/password/_update";
    private static final String SECRET = "shared-secret";
    private static final String ANSWER = "AB34CD";
    private static final String INVALID_CAPTCHA = "invalid_captcha";

    private static final String UPSTREAM_OK = "{\"responseInfo\":{\"status\":\"200\"}}";
    // egov-otp's answer for a wrong OTP and for an expired one alike.
    private static final String WRONG_OTP_BODY = "{\"ResponseInfo\":null,\"error\":{\"code\":400,"
            + "\"message\":\"OTP validation unsuccessful\","
            + "\"fields\":[{\"code\":\"OTP.VALIDATION_UNSUCCESSFUL\",\"message\":\"OTP validation unsuccessful\"}]}}";
    // LatestOtpValidator's rejection of an OTP that a resend has replaced.
    private static final String SUPERSEDED_OTP_BODY = "{\"responseInfo\":null,\"error\":{\"code\":400,"
            + "\"message\":\"OTP validation unsuccessful\","
            + "\"fields\":[{\"code\":\"OTP.VALIDATION_UNSUCCESSFUL\",\"message\":\"OTP validation unsuccessful\"},"
            + "{\"code\":\"OTP.SUPERSEDED\",\"message\":\"A newer OTP has been sent to this mobile number\"}]}}";
    private static final String USER_NOT_FOUND_BODY = "{\"Errors\":[{\"code\":\"UserNotFoundException\","
            + "\"message\":\"An unhandled exception occurred on the server\"}]}";
    private static final String WRONG_CURRENT_PASSWORD_BODY = "{\"Errors\":[{\"code\":\"PasswordMismatchException\","
            + "\"message\":\"An unhandled exception occurred on the server\"}]}";
    private static final String UNRECOGNISED_BODY = "{\"Errors\":[{\"code\":\"NullPointerException\"}]}";

    private RestTemplate restTemplate;
    private TokenStore tokenStore;
    private AuthCryptoService authCryptoService;
    private OtpExpiryService otpExpiryService;
    private OAuthController controller;

    @Before
    public void setUp() {
        restTemplate = mock(RestTemplate.class);
        tokenStore = mock(TokenStore.class);
        otpExpiryService = mock(OtpExpiryService.class);
        authCryptoService = mock(AuthCryptoService.class);
        when(authCryptoService.maybeDecrypt(anyString())).thenAnswer(invocation -> invocation.getArguments()[0]);

        controller = controllerWith(authCryptoService);
    }

    private OAuthController controllerWith(AuthCryptoService crypto) {
        OAuthController oAuthController = new OAuthController(crypto, new CaptchaService(SECRET, 6, 120L),
                inMemoryRegistry(), new PasswordUpdateValidator(8, 15, "@#$%"),
                new PasswordUpdateErrorTranslator(new ObjectMapper()), tokenStore, otpExpiryService);
        ReflectionTestUtils.setField(oAuthController, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(oAuthController, "userHost", USER_HOST);
        ReflectionTestUtils.setField(oAuthController, "captchaRequired", true);
        ReflectionTestUtils.setField(oAuthController, "logoutRetryBackoffMs", 0L); // no real sleeping between retries
        return oAuthController;
    }

    // ── Bootstrap endpoints ─────────────────────────────────────────────────────────────────────────────────

    @Test
    public void getAuthPublicKey_returnsThePublicKey() {
        when(authCryptoService.getPublicKeyBase64()).thenReturn("PUBLIC-KEY");

        ResponseEntity<Map<String, String>> response = controller.getAuthPublicKey();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("PUBLIC-KEY", response.getBody().get("publicKey"));
    }

    @Test
    public void getCaptcha_returnsAChallengeIdAndImage() {
        ResponseEntity<Map<String, String>> response = controller.getCaptcha();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody().get("captchaId"));
        assertTrue(response.getBody().get("image").startsWith("data:image/png;base64,"));
    }

    // ── CAPTCHA gate (CWE-804): POST /authenticate cannot be driven past it by omitting the captcha ──────────

    @Test
    public void authenticate_strictMode_withoutCaptcha_isRejectedBeforeCredentialsAreUsed() {
        for (String captchaId : new String[]{null, "", "   "}) {
            ResponseEntity<?> response = authenticateEmployee(captchaId, "anything");

            assertEquals("captchaId=" + captchaId + " must be rejected", HttpStatus.BAD_REQUEST,
                    response.getStatusCode());
            assertEquals(INVALID_CAPTCHA, bodyError(response));
        }
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void authenticate_strictMode_withWrongExpiredForgedOrMalformedCaptcha_isRejected() throws Exception {
        assertEquals("wrong answer", INVALID_CAPTCHA,
                bodyError(authenticateEmployee(captcha(SECRET, future()), "wrongo")));
        assertEquals("expired challenge", INVALID_CAPTCHA,
                bodyError(authenticateEmployee(captcha(SECRET, past()), ANSWER)));
        // Signed with a secret this service does not hold — i.e. an attacker minting their own token.
        assertEquals("forged signature", INVALID_CAPTCHA,
                bodyError(authenticateEmployee(captcha("attacker-secret", future()), ANSWER)));
        assertEquals("malformed token", INVALID_CAPTCHA, bodyError(authenticateEmployee("no-dot-token", ANSWER)));
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void authenticate_strictMode_withValidCaptcha_logsInOnce_andTheChallengeCannotBeReplayed() throws Exception {
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-2"));
        String captchaId = captcha(SECRET, future());

        ResponseEntity<?> response = authenticateEmployee(captchaId, ANSWER);

        assertEquals("a valid captcha must not be blocked", HttpStatus.OK, response.getStatusCode());
        // 2 token calls: the credential check + the fresh re-issue (issueFreshToken).
        verify(restTemplate, times(2)).postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class));
        assertEquals("replayed challenge", INVALID_CAPTCHA, bodyError(authenticateEmployee(captchaId, ANSWER)));
    }

    @Test
    public void authenticate_relaxedMode_stillVerifiesASuppliedCaptcha() throws Exception {
        ReflectionTestUtils.setField(controller, "captchaRequired", false);

        assertEquals(INVALID_CAPTCHA, bodyError(authenticateEmployee(captcha("attacker-secret", future()), ANSWER)));
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void authenticate_relaxedMode_withoutCaptcha_skipsTheGate() {
        // Documents the stopgap: with auth.captcha.required=false a caller that omits captchaId authenticates with
        // no challenge at all. Regression guard for anyone tempted to make false the default.
        ReflectionTestUtils.setField(controller, "captchaRequired", false);
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-2"));

        ResponseEntity<?> response = authenticateEmployee(null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(restTemplate, times(2)).postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    public void authenticate_strictMode_employeeWithoutCaptcha_isRejectedInAnyLetterCase() {
        for (String userType : new String[]{"EMPLOYEE", "employee", "Employee"}) {
            assertEquals("userType=" + userType, INVALID_CAPTCHA, bodyError(authenticateAs(userType)));
        }
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void authenticate_citizenOtpLogin_needsNoCaptcha_andIsPinnedToCitizen() {
        whenTokenRequested().thenReturn(tokenResponse("tok-1"));

        // The citizen page sends userType=null (literally "null") before anyone has logged in.
        ResponseEntity<?> response = authenticateAs("null");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(Arrays.asList("CITIZEN"), forwardedUserTypes());
    }

    @Test
    public void authenticate_captchaLessRequest_canNeverReachAnEmployeeAccount() {
        whenTokenRequested().thenReturn(tokenResponse("tok-1"));

        // Not equal to EMPLOYEE, so the gate is skipped — but the token endpoint only ever sees CITIZEN, which can
        // only match citizen accounts. Guards against userType tricks to brute-force employees.
        authenticateAs(" EMPLOYEE ");

        assertEquals(Arrays.asList("CITIZEN"), forwardedUserTypes());
    }

    @Test
    public void authenticate_citizenLogin_requestsATokenOnlyOnce_soTheOtpIsNotReplayed() {
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-2"));

        ResponseEntity<?> response = authenticateAs("CITIZEN");

        assertEquals("tok-1", bodyValue(response, "access_token"));
        // A second call would re-submit the already-consumed OTP and be rejected.
        verify(restTemplate, times(1)).postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void authenticate_forwardsOnlyTheLoginFields_decrypted_withTheOAuthClientCredentials() {
        when(authCryptoService.maybeDecrypt("cipher-user")).thenReturn("9999999999");
        when(authCryptoService.maybeDecrypt("cipher-otp")).thenReturn("123456");
        whenTokenRequested().thenReturn(tokenResponse("tok-1"));

        controller.authenticateUser("cipher-user", "cipher-otp", "CITIZEN", "mh", "read", "password", null, null);

        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).postForEntity(eq(TOKEN_URL), request.capture(), eq(Map.class));
        MultiValueMap<String, String> form = (MultiValueMap<String, String>) request.getValue().getBody();
        // Never anything else: /oauth/token skips the password check for a request carrying "isInternal".
        assertEquals(new HashSet<>(Arrays.asList("username", "password", "grant_type", "scope", "tenantId",
                "userType")), form.keySet());
        assertEquals("9999999999", form.getFirst("username"));
        assertEquals("123456", form.getFirst("password"));
        assertEquals("Basic ZWdvdi11c2VyLWNsaWVudDo=",
                request.getValue().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    public void authenticate_rejectedByTheTokenEndpoint_returnsItsStatusAndBodyUnchanged() {
        String rejection = "{\"error\":\"invalid_request\",\"error_description\":\"Invalid login credentials\"}";
        whenTokenRequested().thenThrow(clientError(HttpStatus.BAD_REQUEST, rejection));

        ResponseEntity<?> response = authenticateAs("CITIZEN");

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(rejection, response.getBody());
    }

    // ── Single-session enforcement (CWE-1018): a fresh login ends the user's previous session ────────────────

    @Test
    public void authenticate_secondLogin_revokesThePreviousSessionToken() {
        whenTokenRequested().thenReturn(tokenResponse("token-1")).thenReturn(tokenResponse("token-2"));
        OAuth2AccessToken firstSession = liveToken("token-1");

        authenticateAs("CITIZEN");
        verify(tokenStore, never()).readAccessToken(anyString());

        ResponseEntity<?> response = authenticateAs("CITIZEN");

        assertEquals("token-2", bodyValue(response, "access_token"));
        verify(tokenStore, times(1)).removeAccessToken(firstSession);
        verify(tokenStore, never()).readAccessToken("token-2");
    }

    @Test
    public void authenticate_withoutAccessTokenInTheResponse_revokesNothing() {
        whenTokenRequested().thenReturn(tokenResponse(null));

        assertEquals(HttpStatus.OK, authenticateAs("CITIZEN").getStatusCode());
        verifyZeroInteractions(tokenStore);
    }

    @Test
    public void authenticate_previousTokenAlreadyEnded_isNotRetried() {
        whenTokenRequested().thenReturn(tokenResponse("token-1")).thenReturn(tokenResponse("token-2"));
        when(tokenStore.readAccessToken("token-1")).thenReturn(null);

        authenticateAs("CITIZEN");
        authenticateAs("CITIZEN");

        verify(tokenStore, times(1)).readAccessToken("token-1");
        verify(tokenStore, never()).removeAccessToken(any(OAuth2AccessToken.class));
    }

    @Test
    public void authenticate_transientTokenStoreFailure_isRetried_soThePreviousSessionStillEnds() {
        whenTokenRequested().thenReturn(tokenResponse("token-1")).thenReturn(tokenResponse("token-2"));
        OAuth2AccessToken firstSession = new DefaultOAuth2AccessToken("token-1");
        when(tokenStore.readAccessToken("token-1"))
                .thenThrow(new RuntimeException("connection reset"))
                .thenReturn(firstSession);

        authenticateAs("CITIZEN");
        authenticateAs("CITIZEN");

        verify(tokenStore, times(2)).readAccessToken("token-1");
        verify(tokenStore, times(1)).removeAccessToken(firstSession);
    }

    @Test
    public void authenticate_tokenStoreThatStaysDown_isTriedThreeTimes_andTheLoginStillSucceeds() {
        whenTokenRequested().thenReturn(tokenResponse("token-1")).thenReturn(tokenResponse("token-2"));
        when(tokenStore.readAccessToken("token-1")).thenThrow(new RuntimeException("redis down"));

        authenticateAs("CITIZEN");
        ResponseEntity<?> response = authenticateAs("CITIZEN");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("token-2", bodyValue(response, "access_token"));
        verify(tokenStore, times(3)).readAccessToken("token-1");
    }

    // ── issueFreshToken: the token endpoint RE-USES a live token for repeat logins ──────────────────────────

    @Test
    public void authenticate_employeeLogin_revokesTheReusedTokenAndReturnsAFreshOne() throws Exception {
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-2"));
        OAuth2AccessToken reusedToken = liveToken("tok-1");

        ResponseEntity<?> response = authenticateEmployee(captcha(SECRET, future()), ANSWER);

        assertEquals("the login must get its own, new token", "tok-2", bodyValue(response, "access_token"));
        verify(tokenStore, times(1)).removeAccessToken(reusedToken);
    }

    @Test
    public void authenticate_whenTheReusedTokenCannotBeRevoked_keepsItAndDoesNotReissue() throws Exception {
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-2"));
        when(tokenStore.readAccessToken("tok-1")).thenThrow(new RuntimeException("redis down"));

        ResponseEntity<?> response = authenticateEmployee(captcha(SECRET, future()), ANSWER);

        assertEquals("login must still work with the original token", "tok-1", bodyValue(response, "access_token"));
        verify(restTemplate, times(1)).postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    public void authenticate_whenTheSameTokenComesBackAfterRevoking_failsInsteadOfReturningADeadToken()
            throws Exception {
        whenTokenRequested().thenReturn(tokenResponse("tok-1")).thenReturn(tokenResponse("tok-1"));
        liveToken("tok-1");

        ResponseEntity<?> response = authenticateEmployee(captcha(SECRET, future()), ANSWER);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals("Authentication failed", bodyError(response));
    }

    @Test
    public void authenticate_employeeResponseWithoutAccessToken_isPassedThroughUntouched() throws Exception {
        whenTokenRequested().thenReturn(tokenResponse(null));

        ResponseEntity<?> response = authenticateEmployee(captcha(SECRET, future()), ANSWER);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(restTemplate, times(1)).postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class));
        verifyZeroInteractions(tokenStore);
    }

    // ── Forgot password ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void forgetPassword_withValidRequest_returnsTheResponseUnchanged() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenReturn(ResponseEntity.ok(UPSTREAM_OK));

        ResponseEntity<?> response = controller.forgetPassword(forgotRequest("Bmc@2026"));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(UPSTREAM_OK, response.getBody());
    }

    @Test
    public void forgetPassword_decryptsTheOtpAndPasswordsBeforeValidatingAndForwarding() {
        when(authCryptoService.maybeDecrypt("cipher-otp")).thenReturn("123456");
        when(authCryptoService.maybeDecrypt("cipher-password")).thenReturn("Bmc@2026");
        whenPasswordUpdateSentTo(FORGOT_URL).thenReturn(ResponseEntity.ok(UPSTREAM_OK));
        ForgotPasswordRequest request = forgotRequest("cipher-password");
        request.setOtpReference("cipher-otp");

        controller.forgetPassword(request);

        ForgotPasswordRequest forwarded = (ForgotPasswordRequest) forwardedPasswordUpdate(FORGOT_URL);
        assertEquals("123456", forwarded.getOtpReference());
        assertEquals("Bmc@2026", forwarded.getNewPassword());
        assertEquals("Bmc@2026", forwarded.getConfirmPassword());
    }

    @Test
    public void forgetPassword_withWeakPassword_isRejectedBeforeTheOtpIsUsed() {
        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("password")));

        assertEquals("INVALID_PASSWORD", error.getCode());
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void forgetPassword_withWrongOtp_throwsInvalidOtp() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, WRONG_OTP_BODY));
        whenOtpExpiryChecked().thenReturn(false);

        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("Bmc@2026")));

        assertEquals("INVALID_OTP", error.getCode());
        assertEquals("The OTP you entered is incorrect. Please enter the correct OTP.", error.getMessage());
    }

    @Test
    public void forgetPassword_withExpiredOtp_throwsOtpExpired() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, WRONG_OTP_BODY));
        whenOtpExpiryChecked().thenReturn(true);

        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("Bmc@2026")));

        assertEquals("OTP_EXPIRED", error.getCode());
        assertEquals("The OTP has expired. Please resend the OTP and try again.", error.getMessage());
    }

    @Test
    public void forgetPassword_withOtpSupersededByAResend_throwsOtpSuperseded_withoutTheExpiryCheck() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, SUPERSEDED_OTP_BODY));

        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("Bmc@2026")));

        assertEquals("OTP_SUPERSEDED", error.getCode());
        verifyZeroInteractions(otpExpiryService);
    }

    @Test
    public void forgetPassword_withRejectedOtp_checksExpiryForTheDecryptedOtpOfThatUser() {
        when(authCryptoService.maybeDecrypt("cipher-otp")).thenReturn("123456");
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, WRONG_OTP_BODY));
        ForgotPasswordRequest request = forgotRequest("Bmc@2026");
        request.setOtpReference("cipher-otp");
        request.setRequestInfo(RequestInfo.builder().apiId("Rainmaker").build());

        rejection(() -> controller.forgetPassword(request));

        ArgumentCaptor<NonLoggedInUserUpdatePasswordRequest> checked =
                ArgumentCaptor.forClass(NonLoggedInUserUpdatePasswordRequest.class);
        verify(otpExpiryService).isExpiredOtp(checked.capture(), eq(request.getRequestInfo()));
        assertEquals("EMP001", checked.getValue().getUserName());
        assertEquals("mh.mumbai", checked.getValue().getTenantId());
        assertEquals(UserType.EMPLOYEE, checked.getValue().getType());
        assertEquals("123456", checked.getValue().getOtpReference());
    }

    @Test
    public void forgetPassword_whenTheExpiryCheckFails_stillThrowsInvalidOtp() {
        // e.g. egov-otp's token table is not reachable from egov-user's database.
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, WRONG_OTP_BODY));
        whenOtpExpiryChecked().thenThrow(new BadSqlGrammarException("expired OTPs", "SELECT ...",
                new SQLException("relation \"eg_token\" does not exist")));

        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("Bmc@2026")));

        assertEquals("INVALID_OTP", error.getCode());
    }

    @Test
    public void forgetPassword_withSuccessOrRejectionOtherThanTheOtp_doesNotCheckOtpExpiry() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenReturn(ResponseEntity.ok(UPSTREAM_OK))
                .thenThrow(clientError(HttpStatus.BAD_REQUEST, USER_NOT_FOUND_BODY));

        controller.forgetPassword(forgotRequest("Bmc@2026"));
        CustomException error = rejection(() -> controller.forgetPassword(forgotRequest("Bmc@2026")));

        assertEquals("INVALID_USERNAME", error.getCode());
        verifyZeroInteractions(otpExpiryService);
    }

    @Test
    public void forgetPassword_withFieldsEncryptedWithThisInstancesKey_forwardsThePlaintext() throws Exception {
        AuthCryptoService crypto = new AuthCryptoService("");
        whenPasswordUpdateSentTo(FORGOT_URL).thenReturn(ResponseEntity.ok(UPSTREAM_OK));
        ForgotPasswordRequest request = forgotRequest(encryptLikeBrowser(crypto.getPublicKeyBase64(), "Bmc@2026"));
        request.setConfirmPassword(encryptLikeBrowser(crypto.getPublicKeyBase64(), "Bmc@2026"));
        request.setOtpReference(encryptLikeBrowser(crypto.getPublicKeyBase64(), "123456"));

        controllerWith(crypto).forgetPassword(request);

        ForgotPasswordRequest forwarded = (ForgotPasswordRequest) forwardedPasswordUpdate(FORGOT_URL);
        assertEquals("123456", forwarded.getOtpReference());
        assertEquals("Bmc@2026", forwarded.getNewPassword());
        assertEquals("Bmc@2026", forwarded.getConfirmPassword());
    }

    @Test
    public void forgetPassword_withFieldsEncryptedWithAnotherKey_isRejectedAsOutdatedPage_notAsPasswordMismatch()
            throws Exception {
        // The page still holds the public key of an instance that has since restarted with a new key (or of another
        // replica). The same password then arrives as two different ciphertexts and must not be reported as
        // "passwords do not match"; the OTP must not be used up either.
        String stalePublicKey = new AuthCryptoService("").getPublicKeyBase64();
        ForgotPasswordRequest request = forgotRequest(encryptLikeBrowser(stalePublicKey, "Bmc@2026"));
        request.setConfirmPassword(encryptLikeBrowser(stalePublicKey, "Bmc@2026"));
        request.setOtpReference(encryptLikeBrowser(stalePublicKey, "123456"));
        OAuthController thisInstance = controllerWith(new AuthCryptoService(""));

        CustomException error = rejection(() -> thisInstance.forgetPassword(request));

        assertEquals("ENCRYPTION_KEY_MISMATCH", error.getCode());
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void forgetPassword_withUnrecognisedRejection_returns500WithGenericError() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, UNRECOGNISED_BODY));

        assertServerError(controller.forgetPassword(forgotRequest("Bmc@2026")), "PASSWORD_RESET_FAILED",
                "Unable to reset the password right now. Please try again later.");
    }

    @Test
    public void forgetPassword_whenTheUpdateIsUnreachable_returns500WithGenericError() {
        whenPasswordUpdateSentTo(FORGOT_URL).thenThrow(new ResourceAccessException("Read timed out"));

        assertServerError(controller.forgetPassword(forgotRequest("Bmc@2026")), "PASSWORD_RESET_FAILED",
                "Unable to reset the password right now. Please try again later.");
    }

    // ── Update password (logged-in) ─────────────────────────────────────────────────────────────────────────

    @Test
    public void updatePassword_withValidRequest_returnsTheResponseUnchanged() {
        whenPasswordUpdateSentTo(UPDATE_URL).thenReturn(ResponseEntity.ok(UPSTREAM_OK));

        ResponseEntity<?> response = controller.updatePassword(updateRequest("Bmc@2026"));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(UPSTREAM_OK, response.getBody());
    }

    @Test
    public void updatePassword_withWeakPassword_isRejectedWithoutCallingTheUpdate() {
        CustomException error = rejection(() -> controller.updatePassword(updateRequest("password")));

        assertEquals("INVALID_PASSWORD", error.getCode());
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void updatePassword_withWrongCurrentPassword_throwsIncorrectCurrentPassword() {
        whenPasswordUpdateSentTo(UPDATE_URL)
                .thenThrow(clientError(HttpStatus.BAD_REQUEST, WRONG_CURRENT_PASSWORD_BODY));

        CustomException error = rejection(() -> controller.updatePassword(updateRequest("Bmc@2026")));

        assertEquals("INCORRECT_CURRENT_PASSWORD", error.getCode());
    }

    @Test
    public void updatePassword_withFieldsEncryptedWithAnotherKey_isRejectedAsOutdatedPage_notAsPasswordMismatch()
            throws Exception {
        String stalePublicKey = new AuthCryptoService("").getPublicKeyBase64();
        ChangePasswordRequest request = updateRequest(encryptLikeBrowser(stalePublicKey, "Bmc@2026"));
        request.setConfirmPassword(encryptLikeBrowser(stalePublicKey, "Bmc@2026"));
        request.setExistingPassword(encryptLikeBrowser(stalePublicKey, "Old@2025"));
        OAuthController thisInstance = controllerWith(new AuthCryptoService(""));

        CustomException error = rejection(() -> thisInstance.updatePassword(request));

        assertEquals("ENCRYPTION_KEY_MISMATCH", error.getCode());
        verifyZeroInteractions(restTemplate);
    }

    @Test
    public void updatePassword_withUnrecognisedRejection_returns500WithGenericError() {
        whenPasswordUpdateSentTo(UPDATE_URL).thenThrow(clientError(HttpStatus.BAD_REQUEST, UNRECOGNISED_BODY));

        assertServerError(controller.updatePassword(updateRequest("Bmc@2026")), "PASSWORD_UPDATE_FAILED",
                "Unable to update the password right now. Please try again later.");
    }

    @Test
    public void updatePassword_withClientErrorOtherThanBadRequest_returns500WithGenericError() {
        whenPasswordUpdateSentTo(UPDATE_URL).thenThrow(clientError(HttpStatus.UNAUTHORIZED, ""));

        assertServerError(controller.updatePassword(updateRequest("Bmc@2026")), "PASSWORD_UPDATE_FAILED",
                "Unable to update the password right now. Please try again later.");
    }

    @Test
    public void updatePassword_whenTheUpdateIsUnreachable_returns500WithGenericError() {
        whenPasswordUpdateSentTo(UPDATE_URL).thenThrow(new ResourceAccessException("Read timed out"));

        assertServerError(controller.updatePassword(updateRequest("Bmc@2026")), "PASSWORD_UPDATE_FAILED",
                "Unable to update the password right now. Please try again later.");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────

    private ResponseEntity<?> authenticateEmployee(String captchaId, String captchaAnswer) {
        return controller.authenticateUser("alice", "s3cret", "EMPLOYEE", "mh.mumbai", "read", "password",
                captchaId, captchaAnswer);
    }

    private ResponseEntity<?> authenticateAs(String userType) {
        return controller.authenticateUser("9999999999", "123456", userType, "mh", "read", "password", null, null);
    }

    @SuppressWarnings("rawtypes")
    private org.mockito.stubbing.OngoingStubbing<ResponseEntity<Map>> whenTokenRequested() {
        return when(restTemplate.postForEntity(eq(TOKEN_URL), any(HttpEntity.class), eq(Map.class)));
    }

    /** A token response as /oauth/token returns it, with {@code access_token} omitted when null. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ResponseEntity<Map> tokenResponse(String accessToken) {
        Map body = new HashMap();
        if (accessToken != null) {
            body.put("access_token", accessToken);
        }
        return new ResponseEntity<Map>(body, HttpStatus.OK);
    }

    private OAuth2AccessToken liveToken(String value) {
        OAuth2AccessToken token = new DefaultOAuth2AccessToken(value);
        when(tokenStore.readAccessToken(value)).thenReturn(token);
        return token;
    }

    /** userType values the token endpoint received on every call. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private List<String> forwardedUserTypes() {
        ArgumentCaptor<HttpEntity> requests = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate, atLeastOnce()).postForEntity(eq(TOKEN_URL), requests.capture(), eq(Map.class));
        List<String> userTypes = new ArrayList<>();
        for (HttpEntity request : requests.getAllValues()) {
            userTypes.add(((MultiValueMap<String, String>) request.getBody()).getFirst("userType"));
        }
        return userTypes;
    }

    private org.mockito.stubbing.OngoingStubbing<Boolean> whenOtpExpiryChecked() {
        return when(otpExpiryService.isExpiredOtp(any(NonLoggedInUserUpdatePasswordRequest.class),
                any(RequestInfo.class)));
    }

    private org.mockito.stubbing.OngoingStubbing<ResponseEntity<String>> whenPasswordUpdateSentTo(String url) {
        return when(restTemplate.exchange(eq(url), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)));
    }

    @SuppressWarnings("rawtypes")
    private Object forwardedPasswordUpdate(String url) {
        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(eq(url), eq(HttpMethod.POST), request.capture(), eq(String.class));
        return request.getValue().getBody();
    }

    private static Object bodyValue(ResponseEntity<?> response, String key) {
        return ((Map<?, ?>) response.getBody()).get(key);
    }

    private static String bodyError(ResponseEntity<?> response) {
        return String.valueOf(bodyValue(response, "error"));
    }

    private static void assertServerError(ResponseEntity<?> response, String code, String message) {
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        ErrorRes body = (ErrorRes) response.getBody();
        assertEquals(code, body.getErrors().get(0).getCode());
        assertEquals(message, body.getErrors().get(0).getMessage());
    }

    private static CustomException rejection(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e;
        }
        fail("expected a CustomException");
        return null;
    }

    /** RSA-OAEP with SHA-256 for both the hash and MGF1, as the browser's WebCrypto does. */
    private static String encryptLikeBrowser(String publicKeyBase64, String plaintext)
            throws GeneralSecurityException {
        PublicKey publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        return Base64.getEncoder().encodeToString(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
    }

    private static HttpClientErrorException clientError(HttpStatus status, String body) {
        return new HttpClientErrorException(status, status.getReasonPhrase(), new HttpHeaders(),
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    /** A captchaId for {@link #ANSWER} as CaptchaService mints it: {@code <expiry>.<base64url(HMAC)>}. */
    private static String captcha(String secret, long expiry) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signature = mac.doFinal((ANSWER + "|" + expiry).getBytes(StandardCharsets.UTF_8));
        return expiry + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    }

    private static long future() {
        return System.currentTimeMillis() + 120_000L;
    }

    private static long past() {
        return System.currentTimeMillis() - 1_000L;
    }

    @SuppressWarnings("unchecked")
    private static SessionRegistryService inMemoryRegistry() {
        ObjectProvider<StringRedisTemplate> noRedis = mock(ObjectProvider.class);
        return new SessionRegistryService(noRedis, false, 604800L);
    }

    private static ForgotPasswordRequest forgotRequest(String newPassword) {
        return ForgotPasswordRequest.builder()
                .userName("EMP001")
                .otpReference("123456")
                .tenantId("mh.mumbai")
                .type(UserType.EMPLOYEE)
                .newPassword(newPassword)
                .confirmPassword(newPassword)
                .build();
    }

    private static ChangePasswordRequest updateRequest(String newPassword) {
        return ChangePasswordRequest.builder()
                .existingPassword("Old@2025")
                .tenantId("mh.mumbai")
                .type(UserType.EMPLOYEE)
                .newPassword(newPassword)
                .confirmPassword(newPassword)
                .build();
    }
}
