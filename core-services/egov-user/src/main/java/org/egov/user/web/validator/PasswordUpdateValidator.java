package org.egov.user.web.validator;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.egov.user.domain.model.enums.UserType;
import org.egov.user.web.contract.ChangePasswordRequest;
import org.egov.user.web.contract.ForgotPasswordRequest;
import org.egov.user.web.errorhandlers.PasswordUpdateError;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Validates browser password updates (forgot password and logged-in change) before they are passed on to
 * {@code /password/nologin/_update} and {@code /password/_update}.
 *
 * For forgot password this matters beyond the message: the OTP is validated (and so used up) BEFORE the password
 * policy is checked, so a password the policy rejects costs the user a correct OTP and the retry then fails as a
 * wrong OTP. Checking the policy here first keeps the OTP usable and names the exact rule that failed.
 *
 * The length limits are this service's own {@code egov.user.pwd.pattern.min.length}/{@code max.length}. The
 * special-character set ({@code egov.user.pwd.special.characters}) must match the character class in
 * {@code egov.user.pwd.pattern}. Password fields are only required to be non-empty, as in
 * {@code /password/_update}: whitespace in a password is significant.
 */
@Component
public class PasswordUpdateValidator {

    // The default egov.user.pwd.pattern with the special-character set taken from configuration. Applied with
    // find(), as UserService.validatePassword does, so this validator accepts exactly the passwords it accepts.
    private static final String POLICY_PATTERN_TEMPLATE =
            "((?=.*\\d)(?=.*[a-z])(?=.*[A-Z])(?=.*[%s])(?=\\S+$).*$)";
    private static final Pattern UPPERCASE = Pattern.compile("[A-Z]");
    private static final Pattern LOWERCASE = Pattern.compile("[a-z]");
    private static final Pattern DIGIT = Pattern.compile("\\d");
    private static final Pattern WHITESPACE = Pattern.compile("\\s");

    private final int minLength;
    private final int maxLength;
    private final Pattern specialCharacter;
    private final Pattern policy;
    private final String specialCharactersLabel;

    public PasswordUpdateValidator(
            @Value("${egov.user.pwd.pattern.min.length:8}") int minLength,
            @Value("${egov.user.pwd.pattern.max.length:15}") int maxLength,
            @Value("${egov.user.pwd.special.characters:@#$%}") String specialCharacters) {
        String characters = StringUtils.trimAllWhitespace(specialCharacters);
        if (minLength < 1 || maxLength < minLength || !StringUtils.hasText(characters)) {
            throw new IllegalStateException("Invalid password policy: check egov.user.pwd.pattern.min.length, "
                    + "egov.user.pwd.pattern.max.length and egov.user.pwd.special.characters");
        }
        this.minLength = minLength;
        this.maxLength = maxLength;
        String characterClass = toCharacterClass(characters);
        this.specialCharacter = Pattern.compile("[" + characterClass + "]");
        this.policy = Pattern.compile(String.format(POLICY_PATTERN_TEMPLATE, characterClass));
        this.specialCharactersLabel = characters.chars()
                .mapToObj(c -> String.valueOf((char) c))
                .collect(Collectors.joining(" "));
    }

    /**
     * Forgot password: checks mandatory fields, the password confirmation and the password policy, in that order.
     *
     * @throws org.egov.tracer.model.CustomException with a {@link PasswordUpdateError} code on the first failing check
     */
    public void validate(ForgotPasswordRequest request) {
        List<String> missing = new ArrayList<>();
        if (!StringUtils.hasText(request.getUserName())) {
            missing.add("username");
        }
        if (!StringUtils.hasText(request.getOtpReference())) {
            missing.add("OTP");
        }
        addCommonMissingFields(missing, request.getNewPassword(), request.getTenantId(), request.getType());
        rejectIfMissing(missing);
        validateNewPassword(request.getNewPassword(), request.getConfirmPassword());
    }

    /**
     * Logged-in update: checks mandatory fields, the password confirmation and the password policy, in that order.
     * The username is not checked: {@code /password/_update} takes it from the auth token, not from the body.
     *
     * @throws org.egov.tracer.model.CustomException with a {@link PasswordUpdateError} code on the first failing check
     */
    public void validate(ChangePasswordRequest request) {
        List<String> missing = new ArrayList<>();
        if (!StringUtils.hasLength(request.getExistingPassword())) {
            missing.add("current password");
        }
        addCommonMissingFields(missing, request.getNewPassword(), request.getTenantId(), request.getType());
        rejectIfMissing(missing);
        validateNewPassword(request.getNewPassword(), request.getConfirmPassword());
    }

    private static void addCommonMissingFields(List<String> missing, String newPassword, String tenantId,
                                               UserType userType) {
        if (!StringUtils.hasLength(newPassword)) {
            missing.add("new password");
        }
        if (!StringUtils.hasText(tenantId)) {
            missing.add("tenantId");
        }
        if (userType == null) {
            missing.add("user type");
        }
    }

    private static void rejectIfMissing(List<String> missing) {
        if (!missing.isEmpty()) {
            throw PasswordUpdateError.MANDATORY_FIELDS_MISSING.toException(String.join(", ", missing));
        }
    }

    // confirmPassword is optional in the API contract, so it is compared only when sent.
    private void validateNewPassword(String newPassword, String confirmPassword) {
        if (confirmPassword != null && !confirmPassword.equals(newPassword)) {
            throw PasswordUpdateError.PASSWORD_MISMATCH.toException();
        }
        boolean lengthMet = newPassword.length() >= minLength && newPassword.length() <= maxLength;
        boolean patternMet = policy.matcher(newPassword).find();
        if (lengthMet && patternMet) {
            return;
        }
        throw PasswordUpdateError.INVALID_PASSWORD.toException(describeViolations(newPassword, lengthMet, patternMet));
    }

    private String describeViolations(String password, boolean lengthMet, boolean patternMet) {
        List<String> sentences = new ArrayList<>();
        if (!lengthMet) {
            sentences.add(String.format("Password must be %d to %d characters long.", minLength, maxLength));
        }
        if (patternMet) {
            return String.join(" ", sentences);
        }
        List<String> missing = new ArrayList<>();
        if (!UPPERCASE.matcher(password).find()) {
            missing.add("one uppercase letter (A-Z)");
        }
        if (!LOWERCASE.matcher(password).find()) {
            missing.add("one lowercase letter (a-z)");
        }
        if (!DIGIT.matcher(password).find()) {
            missing.add("one number (0-9)");
        }
        if (!specialCharacter.matcher(password).find()) {
            missing.add("one special character (" + specialCharactersLabel + ")");
        }
        if (!missing.isEmpty()) {
            sentences.add("Password must contain at least " + joinWithAnd(missing) + ".");
        }
        if (WHITESPACE.matcher(password).find()) {
            sentences.add("Password must not contain spaces.");
        }
        return String.join(" ", sentences);
    }

    private static String joinWithAnd(List<String> items) {
        if (items.size() == 1) {
            return items.get(0);
        }
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    // Backslash-escapes non-alphanumerics so characters such as '^', '-', ']' or '\' stay literal inside [...].
    private static String toCharacterClass(String characters) {
        StringBuilder characterClass = new StringBuilder();
        characters.chars().forEach(c -> {
            if (!Character.isLetterOrDigit(c)) {
                characterClass.append('\\');
            }
            characterClass.append((char) c);
        });
        return characterClass.toString();
    }
}
