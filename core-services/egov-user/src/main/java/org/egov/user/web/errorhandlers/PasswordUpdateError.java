package org.egov.user.web.errorhandlers;

import org.egov.tracer.model.CustomException;

/**
 * Errors returned by the browser password endpoints: forgot password ({@code POST /user/forget/_password}) and
 * update password for a logged-in user ({@code POST /user/update/_password}).
 *
 * The enum name is the error code ({@code Errors[0].code}); the message is safe to show to the user as is.
 * Templates with {@code %s} are completed with details by {@link #toException(Object...)}.
 */
public enum PasswordUpdateError {

    // The page encrypted the request with a public key this instance does not hold (see AuthCryptoService).
    ENCRYPTION_KEY_MISMATCH("This page is out of date. Please refresh the page and try again."),
    MANDATORY_FIELDS_MISSING("Required details are missing: %s."),
    PASSWORD_MISMATCH("New password and confirm password do not match."),
    INVALID_PASSWORD("The new password does not meet the password requirements. %s"),
    INVALID_OTP("The OTP you entered is incorrect. Please enter the correct OTP."),
    OTP_EXPIRED("The OTP has expired. Please resend the OTP and try again."),
    OTP_SUPERSEDED("This OTP is no longer valid because a new OTP was sent. Please enter the latest OTP."),
    INVALID_USERNAME("No account was found for the username you entered. Please check the username and try again."),
    INCORRECT_CURRENT_PASSWORD("The current password you entered is incorrect."),
    PASSWORD_UPDATE_NOT_ALLOWED("Password change is not available for this account type."),
    PASSWORD_RESET_FAILED("Unable to reset the password right now. Please try again later."),
    PASSWORD_UPDATE_FAILED("Unable to update the password right now. Please try again later.");

    private final String messageTemplate;

    PasswordUpdateError(String messageTemplate) {
        this.messageTemplate = messageTemplate;
    }

    /** The user-facing message, with any {@code %s} placeholder filled from {@code details}. */
    public String message(Object... details) {
        return String.format(messageTemplate, details);
    }

    /** A {@link CustomException} carrying this error's code and message, rendered by the tracer's handler. */
    public CustomException toException(Object... details) {
        return new CustomException(name(), message(details));
    }
}
