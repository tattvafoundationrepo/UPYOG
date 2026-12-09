package org.egov.user.web.errorhandlers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.egov.tracer.model.CustomException;
import org.egov.user.domain.exception.InvalidUpdatePasswordRequestException;
import org.egov.user.domain.exception.PasswordMismatchException;
import org.egov.user.domain.exception.UserNotFoundException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Translates a rejected password update into a {@link PasswordUpdateError} the user can act on.
 *
 * {@code /password/_update} and {@code /password/nologin/_update} answer every failure with HTTP 400 in one of two
 * shapes: the tracer's {@code {"Errors":[{"code","message"}]}} for this service's own errors, or egov-otp's
 * {@code {"error":{"fields":[{"code","message"}]}}}, passed through unchanged when an OTP is rejected. Exceptions
 * that have no handler of their own are reported by the tracer under their class name.
 */
@Component
public class PasswordUpdateErrorTranslator {

    private static final String OTP_VALIDATION_UNSUCCESSFUL = "OTP.VALIDATION_UNSUCCESSFUL";
    // Sent by LatestOtpValidator AFTER OTP.VALIDATION_UNSUCCESSFUL when "Resend OTP" has replaced the OTP entered.
    private static final String OTP_SUPERSEDED = "OTP.SUPERSEDED";
    private static final String USER_NOT_FOUND = UserNotFoundException.class.getSimpleName();
    private static final String CURRENT_PASSWORD_MISMATCH = PasswordMismatchException.class.getSimpleName();
    // Thrown when the user type logs in with an OTP and so has no password to change.
    private static final String UPDATE_NOT_ALLOWED = InvalidUpdatePasswordRequestException.class.getSimpleName();
    // The password policy check in UserService.validatePassword.
    private static final Set<String> PASSWORD_POLICY_CODES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("INVALID_PWD_PATTERN", "INVALID_PWD_LENGTH")));

    // Both maps are in priority order: when a response carries several mapped codes, the first entry here wins.
    private static final Map<String, PasswordUpdateError> FORGOT_PASSWORD_ERRORS;
    // No USER_NOT_FOUND here: the username comes from the auth token, so it is not something the user can fix.
    private static final Map<String, PasswordUpdateError> UPDATE_PASSWORD_ERRORS;

    static {
        Map<String, PasswordUpdateError> forgot = new LinkedHashMap<>();
        // Before OTP_VALIDATION_UNSUCCESSFUL, which comes with it.
        forgot.put(OTP_SUPERSEDED, PasswordUpdateError.OTP_SUPERSEDED);
        forgot.put(OTP_VALIDATION_UNSUCCESSFUL, PasswordUpdateError.INVALID_OTP);
        forgot.put(USER_NOT_FOUND, PasswordUpdateError.INVALID_USERNAME);
        forgot.put(UPDATE_NOT_ALLOWED, PasswordUpdateError.PASSWORD_UPDATE_NOT_ALLOWED);
        FORGOT_PASSWORD_ERRORS = Collections.unmodifiableMap(forgot);

        Map<String, PasswordUpdateError> update = new LinkedHashMap<>();
        update.put(CURRENT_PASSWORD_MISMATCH, PasswordUpdateError.INCORRECT_CURRENT_PASSWORD);
        update.put(UPDATE_NOT_ALLOWED, PasswordUpdateError.PASSWORD_UPDATE_NOT_ALLOWED);
        UPDATE_PASSWORD_ERRORS = Collections.unmodifiableMap(update);
    }

    // The OTP is validated before the password policy, so a policy rejection has already used up the OTP.
    private static final String REQUEST_NEW_OTP =
            "This OTP has now been used, so please request a new OTP and try again.";

    private final ObjectMapper objectMapper;

    public PasswordUpdateErrorTranslator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * @param responseBody body of the HTTP 400 response of {@code /user/password/nologin/_update}
     * @return the user-facing error, or empty when the response is not a recognised user error
     */
    public Optional<CustomException> translateForgotPassword(String responseBody) {
        return translate(responseBody, FORGOT_PASSWORD_ERRORS, Collections.singletonList(REQUEST_NEW_OTP));
    }

    /**
     * @param responseBody body of the HTTP 400 response of {@code /user/password/_update}
     * @return the user-facing error, or empty when the response is not a recognised user error
     */
    public Optional<CustomException> translateUpdatePassword(String responseBody) {
        return translate(responseBody, UPDATE_PASSWORD_ERRORS, Collections.<String>emptyList());
    }

    private Optional<CustomException> translate(String responseBody, Map<String, PasswordUpdateError> errorsByCode,
                                                List<String> afterPolicyMessages) {
        List<UpstreamError> errors = parseErrors(responseBody);

        List<String> policyMessages = new ArrayList<>();
        errors.stream()
                .filter(error -> PASSWORD_POLICY_CODES.contains(error.getCode()))
                .map(UpstreamError::getMessage)
                .filter(StringUtils::hasText)
                .map(PasswordUpdateErrorTranslator::asSentence)
                .forEach(policyMessages::add);
        if (!policyMessages.isEmpty()) {
            policyMessages.addAll(afterPolicyMessages);
            return Optional.of(PasswordUpdateError.INVALID_PASSWORD.toException(String.join(" ", policyMessages)));
        }

        Set<String> codes = errors.stream().map(UpstreamError::getCode).collect(Collectors.toSet());
        return errorsByCode.entrySet().stream()
                .filter(mapped -> codes.contains(mapped.getKey()))
                .findFirst()
                .map(mapped -> mapped.getValue().toException());
    }

    private List<UpstreamError> parseErrors(String responseBody) {
        if (!StringUtils.hasText(responseBody)) {
            return Collections.emptyList();
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            List<UpstreamError> errors = new ArrayList<>();
            collectErrors(root.path("Errors"), errors);
            collectErrors(root.path("error").path("fields"), errors);
            return errors;
        } catch (IOException e) {
            // Not a JSON error body (e.g. a gateway HTML page): nothing the user can act on.
            return Collections.emptyList();
        }
    }

    private static void collectErrors(JsonNode errorArray, List<UpstreamError> errors) {
        for (JsonNode error : errorArray) {
            errors.add(new UpstreamError(error.path("code").asText(""), error.path("message").asText("")));
        }
    }

    private static String asSentence(String message) {
        String trimmed = message.trim();
        return trimmed.endsWith(".") ? trimmed : trimmed + ".";
    }

    private static final class UpstreamError {

        private final String code;
        private final String message;

        private UpstreamError(String code, String message) {
            this.code = code;
            this.message = message;
        }

        private String getCode() {
            return code;
        }

        private String getMessage() {
            return message;
        }
    }
}
