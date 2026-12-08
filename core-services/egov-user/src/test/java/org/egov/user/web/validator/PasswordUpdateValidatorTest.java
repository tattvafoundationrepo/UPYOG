package org.egov.user.web.validator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.egov.tracer.model.CustomException;
import org.egov.user.domain.model.enums.UserType;
import org.egov.user.web.contract.ChangePasswordRequest;
import org.egov.user.web.contract.ForgotPasswordRequest;
import org.junit.Test;

public class PasswordUpdateValidatorTest {

    private static final String COMPLIANT_PASSWORD = "Bmc@2026";
    private static final String POLICY_PREFIX = "The new password does not meet the password requirements. ";

    // This service's default policy.
    private final PasswordUpdateValidator validator = new PasswordUpdateValidator(8, 15, "@#$%");

    // ── Forgot password ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void validateForgotPassword_withCompliantPassword_passes() {
        validator.validate(forgotRequest(COMPLIANT_PASSWORD, COMPLIANT_PASSWORD));
    }

    @Test
    public void validateForgotPassword_withoutConfirmPassword_skipsConfirmationCheck() {
        validator.validate(forgotRequest(COMPLIANT_PASSWORD, null));
    }

    @Test
    public void validateForgotPassword_withMissingFields_listsEveryMissingField() {
        ForgotPasswordRequest request = forgotRequest(COMPLIANT_PASSWORD, COMPLIANT_PASSWORD);
        request.setUserName(null);
        request.setOtpReference(" ");

        CustomException error = rejection(() -> validator.validate(request));

        assertEquals("MANDATORY_FIELDS_MISSING", error.getCode());
        assertEquals("Required details are missing: username, OTP.", error.getMessage());
    }

    @Test
    public void validateForgotPassword_withDifferentConfirmPassword_throwsPasswordMismatch() {
        CustomException error = rejection(() -> validator.validate(forgotRequest(COMPLIANT_PASSWORD, "Bmc@2027")));

        assertEquals("PASSWORD_MISMATCH", error.getCode());
        assertEquals("New password and confirm password do not match.", error.getMessage());
    }

    @Test
    public void validateForgotPassword_withWeakPassword_namesTheBrokenRules() {
        assertForgotPolicyMessage("bmc12345",
                "Password must contain at least one uppercase letter (A-Z) and one special character (@ # $ %).");
    }

    // ── Password policy (shared by both flows) ──────────────────────────────────────────────────────────────

    @Test
    public void validate_withoutUppercaseLetter_namesTheUppercaseRule() {
        assertForgotPolicyMessage("bmc@2026", "Password must contain at least one uppercase letter (A-Z).");
    }

    @Test
    public void validate_withoutLowercaseLetter_namesTheLowercaseRule() {
        assertForgotPolicyMessage("BMC@2026", "Password must contain at least one lowercase letter (a-z).");
    }

    @Test
    public void validate_withoutNumber_namesTheNumberRule() {
        assertForgotPolicyMessage("Bmc@abcd", "Password must contain at least one number (0-9).");
    }

    @Test
    public void validate_withoutSpecialCharacter_namesTheAllowedSpecialCharacters() {
        assertForgotPolicyMessage("Bmc12026", "Password must contain at least one special character (@ # $ %).");
    }

    @Test
    public void validate_withSpecialCharacterOutsideAllowedSet_isRejected() {
        assertForgotPolicyMessage("Bmc!2026", "Password must contain at least one special character (@ # $ %).");
    }

    @Test
    public void validate_withTooShortPassword_namesTheLengthRule() {
        assertForgotPolicyMessage("Bm@2", "Password must be 8 to 15 characters long.");
    }

    @Test
    public void validate_withTooLongPassword_namesTheLengthRule() {
        assertForgotPolicyMessage("Bmc@2026Bmc@2026", "Password must be 8 to 15 characters long.");
    }

    @Test
    public void validate_withSeveralViolations_reportsAllOfThem() {
        assertForgotPolicyMessage("bmc", "Password must be 8 to 15 characters long. Password must contain at least "
                + "one uppercase letter (A-Z), one number (0-9) and one special character (@ # $ %).");
    }

    @Test
    public void validate_withSpaceInsideOtherwiseCompliantPassword_namesTheSpaceRule() {
        assertForgotPolicyMessage("Bmc@2026 x", "Password must not contain spaces.");
    }

    @Test
    public void validate_withWhitespaceOnlyPassword_reportsPolicyNotMissingField() {
        assertForgotPolicyMessage("        ", "Password must contain at least one uppercase letter (A-Z), one "
                + "lowercase letter (a-z), one number (0-9) and one special character (@ # $ %). "
                + "Password must not contain spaces.");
    }

    @Test
    public void validate_withSpaceBeforeCompliantSuffix_isAcceptedLikeUserServiceValidatePassword() {
        // UserService.validatePassword applies its pattern with find(), which accepts this password; so must this.
        validator.validate(forgotRequest("x Bmc@2026", null));
    }

    @Test
    public void validate_withConfiguredSpecialCharacters_usesThemLiterally() {
        PasswordUpdateValidator custom = new PasswordUpdateValidator(8, 15, "^-]");

        custom.validate(forgotRequest("Bmc]2026", null));
        CustomException error = rejection(() -> custom.validate(forgotRequest(COMPLIANT_PASSWORD, null)));
        assertEquals(POLICY_PREFIX + "Password must contain at least one special character (^ - ]).",
                error.getMessage());
    }

    @Test(expected = IllegalStateException.class)
    public void constructor_withMaxLengthBelowMinLength_failsFast() {
        new PasswordUpdateValidator(16, 15, "@#$%");
    }

    @Test(expected = IllegalStateException.class)
    public void constructor_withoutSpecialCharacters_failsFast() {
        new PasswordUpdateValidator(8, 15, " ");
    }

    // ── Update password (logged-in) ─────────────────────────────────────────────────────────────────────────

    @Test
    public void validateUpdatePassword_withCompliantPassword_passes() {
        validator.validate(updateRequest(COMPLIANT_PASSWORD, COMPLIANT_PASSWORD));
    }

    @Test
    public void validateUpdatePassword_withMissingFields_listsEveryMissingField() {
        ChangePasswordRequest request = updateRequest(COMPLIANT_PASSWORD, null);
        request.setExistingPassword("");
        request.setTenantId(null);
        request.setType(null);

        CustomException error = rejection(() -> validator.validate(request));

        assertEquals("MANDATORY_FIELDS_MISSING", error.getCode());
        assertEquals("Required details are missing: current password, tenantId, user type.", error.getMessage());
    }

    @Test
    public void validateUpdatePassword_withDifferentConfirmPassword_throwsPasswordMismatch() {
        CustomException error = rejection(() -> validator.validate(updateRequest(COMPLIANT_PASSWORD, "Bmc@2027")));

        assertEquals("PASSWORD_MISMATCH", error.getCode());
    }

    @Test
    public void validateUpdatePassword_withWeakPassword_namesTheBrokenRules() {
        CustomException error = rejection(() -> validator.validate(updateRequest("Bmc2026", "Bmc2026")));

        assertEquals("INVALID_PASSWORD", error.getCode());
        assertEquals(POLICY_PREFIX + "Password must be 8 to 15 characters long. Password must contain at least "
                + "one special character (@ # $ %).", error.getMessage());
    }

    private void assertForgotPolicyMessage(String password, String expectedDetails) {
        CustomException error = rejection(() -> validator.validate(forgotRequest(password, password)));

        assertEquals("INVALID_PASSWORD", error.getCode());
        assertEquals(POLICY_PREFIX + expectedDetails, error.getMessage());
    }

    private static CustomException rejection(Runnable validation) {
        try {
            validation.run();
        } catch (CustomException e) {
            return e;
        }
        fail("expected the request to be rejected");
        return null;
    }

    private static ForgotPasswordRequest forgotRequest(String newPassword, String confirmPassword) {
        return ForgotPasswordRequest.builder()
                .userName("EMP001")
                .otpReference("123456")
                .tenantId("mh.mumbai")
                .type(UserType.EMPLOYEE)
                .newPassword(newPassword)
                .confirmPassword(confirmPassword)
                .build();
    }

    private static ChangePasswordRequest updateRequest(String newPassword, String confirmPassword) {
        return ChangePasswordRequest.builder()
                .existingPassword("Old@2025")
                .tenantId("mh.mumbai")
                .type(UserType.EMPLOYEE)
                .newPassword(newPassword)
                .confirmPassword(confirmPassword)
                .build();
    }
}
