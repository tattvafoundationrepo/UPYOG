package org.egov.user.domain.service;

import java.util.Optional;

import org.egov.tracer.model.ServiceCallException;
import org.egov.user.persistence.repository.OtpTokenRepository;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Accepts only the latest OTP sent to a mobile number. egov-otp accepts every OTP of the number that is unexpired and
 * unused, so without this check an OTP keeps working after "Resend OTP" has sent a newer one. egov-otp does not record
 * what an OTP was sent for, so the newest OTP for the number replaces all earlier ones, whatever their purpose.
 *
 * Fails open: when the latest OTP cannot be read (egov-otp's {@code eg_token} table not reachable from egov-user's
 * database), or the table read is not egov-otp's live data, the OTP egov-otp validated is accepted, as before this
 * check existed, and the failure is logged.
 */
@Component
@Slf4j
public class LatestOtpValidator {

    // egov-otp's rejection of a wrong OTP (TokenValidationFailureAdapter) with the reason added after it. Callers and
    // clients that read the first field see exactly a wrong OTP; the browser password reset reads the reason.
    private static final String SUPERSEDED_OTP_ERROR = "{\"responseInfo\":null,\"error\":{\"code\":400,"
            + "\"message\":\"OTP validation unsuccessful\",\"description\":null,\"fields\":["
            + "{\"code\":\"OTP.VALIDATION_UNSUCCESSFUL\",\"message\":\"OTP validation unsuccessful\","
            + "\"field\":\"otp.otp\"},"
            + "{\"code\":\"OTP.SUPERSEDED\",\"message\":\"A newer OTP has been sent to this mobile number\","
            + "\"field\":\"otp.otp\"}]}}";

    private final OtpTokenRepository otpTokenRepository;

    public LatestOtpValidator(OtpTokenRepository otpTokenRepository) {
        this.otpTokenRepository = otpTokenRepository;
    }

    /**
     * @param identity       the mobile number the OTP was validated for
     * @param tenantId       the tenant the OTP was validated for
     * @param validatedOtpId the {@code UUID} of the token egov-otp validated
     * @throws ServiceCallException when a newer OTP has been sent since: the same exception, with the same first error
     *                              field, as egov-otp's rejection of a wrong OTP, so every caller handles it alike
     */
    public void validate(String identity, String tenantId, String validatedOtpId) {
        if (validatedOtpId == null) {
            log.warn("egov-otp did not report which OTP it validated; accepting it without checking that it is the "
                    + "latest");
            return;
        }
        String otpId = validatedOtpId.trim();
        try {
            Optional<String> latestOtpId = otpTokenRepository.findLatestOtpId(identity, tenantId);
            if (!latestOtpId.isPresent() || latestOtpId.get().equals(otpId)) {
                return;
            }
            // Its "latest" counts only if the table read is egov-otp's live data, which holds the OTP just validated.
            if (!otpTokenRepository.otpExists(otpId)) {
                log.error("The eg_token table egov-user reads does not hold the OTP egov-otp has just validated, so it "
                        + "is not egov-otp's live data; accepting the OTP without checking that it is the latest");
                return;
            }
        } catch (DataAccessException e) {
            log.error("Could not read the latest OTP sent (egov-otp's eg_token table, read from egov-user's database);"
                    + " accepting the validated OTP without checking that it is the latest: {}",
                    e.getClass().getSimpleName());
            return;
        }
        log.info("Rejected an OTP replaced by a newer one sent to the same mobile number");
        throw new ServiceCallException(SUPERSEDED_OTP_ERROR);
    }
}
