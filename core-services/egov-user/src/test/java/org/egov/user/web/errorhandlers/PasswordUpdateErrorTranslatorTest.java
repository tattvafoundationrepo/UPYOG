package org.egov.user.web.errorhandlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Optional;

import org.egov.tracer.model.CustomException;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

public class PasswordUpdateErrorTranslatorTest {

    // egov-otp's TokenValidationFailureAdapter body, passed through unchanged by /password/nologin/_update.
    private static final String WRONG_OTP_BODY = "{\"ResponseInfo\":null,\"error\":{\"code\":400,"
            + "\"message\":\"OTP validation unsuccessful\",\"description\":null,"
            + "\"fields\":[{\"code\":\"OTP.VALIDATION_UNSUCCESSFUL\",\"message\":\"OTP validation unsuccessful\","
            + "\"field\":\"otp.otp\"}]}}";
    // LatestOtpValidator: egov-otp's rejection unchanged in front, then the reason.
    private static final String SUPERSEDED_OTP_BODY = "{\"responseInfo\":null,\"error\":{\"code\":400,"
            + "\"message\":\"OTP validation unsuccessful\",\"description\":null,"
            + "\"fields\":[{\"code\":\"OTP.VALIDATION_UNSUCCESSFUL\",\"message\":\"OTP validation unsuccessful\","
            + "\"field\":\"otp.otp\"},{\"code\":\"OTP.SUPERSEDED\","
            + "\"message\":\"A newer OTP has been sent to this mobile number\",\"field\":\"otp.otp\"}]}}";
    // UserService.validatePassword, rendered by the tracer.
    private static final String POLICY_BODY = "{\"ResponseInfo\":null,\"Errors\":[{\"code\":\"INVALID_PWD_PATTERN\","
            + "\"message\":\"Password MUST HAVE: Atleast one digit, one upper case, one lower case, one special "
            + "character (@#$%) and MUST NOT contain any spaces\",\"description\":null,\"params\":null}]}";
    private static final String POLICY_MESSAGE = "The new password does not meet the password requirements. "
            + "Password MUST HAVE: Atleast one digit, one upper case, one lower case, one special character (@#$%) "
            + "and MUST NOT contain any spaces.";
    private static final String USER_NOT_FOUND_BODY = "{\"ResponseInfo\":null,\"Errors\":[{"
            + "\"code\":\"UserNotFoundException\",\"message\":\"An unhandled exception occurred on the server\","
            + "\"description\":\"User not found\"}]}";
    private static final String NOT_ALLOWED_BODY = "{\"Errors\":[{\"code\":\"InvalidUpdatePasswordRequestException\","
            + "\"message\":\"An unhandled exception occurred on the server\"}]}";
    private static final String WRONG_CURRENT_PASSWORD_BODY = "{\"Errors\":[{\"code\":\"PasswordMismatchException\","
            + "\"message\":\"An unhandled exception occurred on the server\","
            + "\"description\":\"Invalid username or password\"}]}";
    private static final String UNRECOGNISED_BODY = "{\"Errors\":[{\"code\":\"NullPointerException\","
            + "\"message\":\"An unhandled exception occurred on the server\"}]}";

    private final PasswordUpdateErrorTranslator translator = new PasswordUpdateErrorTranslator(new ObjectMapper());

    // ── Forgot password ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void translateForgotPassword_wrongOrExpiredOtp_returnsInvalidOtp() {
        CustomException error = present(translator.translateForgotPassword(WRONG_OTP_BODY));

        // egov-otp answers both alike; OAuthController then turns an expired one into OTP_EXPIRED.
        assertEquals("INVALID_OTP", error.getCode());
        assertEquals("The OTP you entered is incorrect. Please enter the correct OTP.", error.getMessage());
    }

    @Test
    public void translateForgotPassword_otpSupersededByAResend_returnsOtpSuperseded_notInvalidOtp() {
        CustomException error = present(translator.translateForgotPassword(SUPERSEDED_OTP_BODY));

        assertEquals("OTP_SUPERSEDED", error.getCode());
        assertEquals("This OTP is no longer valid because a new OTP was sent. Please enter the latest OTP.",
                error.getMessage());
    }

    @Test
    public void translateForgotPassword_passwordPolicyRejection_asksForNewOtp() {
        CustomException error = present(translator.translateForgotPassword(POLICY_BODY));

        assertEquals("INVALID_PASSWORD", error.getCode());
        assertEquals(POLICY_MESSAGE + " This OTP has now been used, so please request a new OTP and try again.",
                error.getMessage());
    }

    @Test
    public void translateForgotPassword_unknownUsername_returnsInvalidUsername() {
        assertEquals("INVALID_USERNAME", present(translator.translateForgotPassword(USER_NOT_FOUND_BODY)).getCode());
    }

    @Test
    public void translateForgotPassword_updateNotAllowedForUserType_returnsNotAllowed() {
        assertEquals("PASSWORD_UPDATE_NOT_ALLOWED",
                present(translator.translateForgotPassword(NOT_ALLOWED_BODY)).getCode());
    }

    @Test
    public void translateForgotPassword_unrecognisedOrUnparseableBody_returnsEmpty() {
        assertFalse(translator.translateForgotPassword(UNRECOGNISED_BODY).isPresent());
        assertFalse(translator.translateForgotPassword("<html>Bad Request</html>").isPresent());
        assertFalse(translator.translateForgotPassword("").isPresent());
        assertFalse(translator.translateForgotPassword(null).isPresent());
    }

    // ── Update password (logged-in) ─────────────────────────────────────────────────────────────────────────

    @Test
    public void translateUpdatePassword_wrongCurrentPassword_returnsIncorrectCurrentPassword() {
        CustomException error = present(translator.translateUpdatePassword(WRONG_CURRENT_PASSWORD_BODY));

        assertEquals("INCORRECT_CURRENT_PASSWORD", error.getCode());
        assertEquals("The current password you entered is incorrect.", error.getMessage());
    }

    @Test
    public void translateUpdatePassword_passwordPolicyRejection_doesNotMentionOtp() {
        CustomException error = present(translator.translateUpdatePassword(POLICY_BODY));

        assertEquals("INVALID_PASSWORD", error.getCode());
        assertEquals(POLICY_MESSAGE, error.getMessage());
    }

    @Test
    public void translateUpdatePassword_updateNotAllowedForUserType_returnsNotAllowed() {
        assertEquals("PASSWORD_UPDATE_NOT_ALLOWED",
                present(translator.translateUpdatePassword(NOT_ALLOWED_BODY)).getCode());
    }

    @Test
    public void translateUpdatePassword_userNotFound_isNotAUserError() {
        // The username comes from the auth token here, so "check the username" would mislead the user.
        assertFalse(translator.translateUpdatePassword(USER_NOT_FOUND_BODY).isPresent());
    }

    @Test
    public void translateUpdatePassword_unrecognisedError_returnsEmpty() {
        assertFalse(translator.translateUpdatePassword(UNRECOGNISED_BODY).isPresent());
    }

    private static CustomException present(Optional<CustomException> error) {
        assertTrue("expected a user-facing error", error.isPresent());
        return error.get();
    }
}
