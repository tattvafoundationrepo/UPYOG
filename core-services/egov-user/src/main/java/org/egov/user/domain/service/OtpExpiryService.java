package org.egov.user.domain.service;

import java.util.regex.Pattern;

import org.egov.common.contract.request.RequestInfo;
import org.egov.user.domain.model.NonLoggedInUserUpdatePasswordRequest;
import org.egov.user.domain.model.User;
import org.egov.user.domain.service.utils.EncryptionDecryptionUtil;
import org.egov.user.persistence.repository.OtpTokenRepository;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Tells an expired OTP from a wrong one, for a forgot-password request whose OTP egov-otp has rejected. egov-otp
 * answers both alike ({@code OTP.VALIDATION_UNSUCCESSFUL}) because it only looks at tokens that are still valid, but
 * the user must act differently: request a new OTP, or retype it.
 */
@Service
public class OtpExpiryService {

    // An OTP and its resends: a rejected OTP is compared with this many of the user's latest expired OTPs. This also
    // bounds the cost, one BCrypt check per OTP.
    private static final int LATEST_EXPIRED_OTPS = 3;
    // The decryption key /password/nologin/_update uses for the user whose OTP it validates.
    private static final String USER_DECRYPTION_KEY = "User";
    // egov-otp stores an OTP as a BCrypt hash when egov.otp.encrypt is true (its default), otherwise as it is.
    private static final Pattern BCRYPT_HASH = Pattern.compile("\\A\\$2a?\\$\\d\\d\\$[./0-9A-Za-z]{53}");

    private final UserService userService;
    private final EncryptionDecryptionUtil encryptionDecryptionUtil;
    private final OtpTokenRepository otpTokenRepository;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public OtpExpiryService(UserService userService, EncryptionDecryptionUtil encryptionDecryptionUtil,
                            OtpTokenRepository otpTokenRepository) {
        this.userService = userService;
        this.encryptionDecryptionUtil = encryptionDecryptionUtil;
        this.otpTokenRepository = otpTokenRepository;
    }

    /**
     * Whether the request's OTP is one of the user's latest OTPs that expired without being used. The user and the
     * OTP's identity (the decrypted mobile number) and tenant are resolved exactly as {@code /password/nologin/_update}
     * resolves them to validate the OTP.
     */
    public boolean isExpiredOtp(NonLoggedInUserUpdatePasswordRequest request, RequestInfo requestInfo) {
        User storedUser = userService.getUniqueUser(request.getUserName(), request.getTenantId(), request.getType());
        User user = encryptionDecryptionUtil.decryptObject(storedUser, USER_DECRYPTION_KEY, User.class, requestInfo);
        String otp = request.getOtpReference();
        return otpTokenRepository.findLatestExpiredOtps(user.getMobileNumber(), user.getTenantId(), LATEST_EXPIRED_OTPS)
                .stream()
                .anyMatch(storedOtp -> matches(otp, storedOtp));
    }

    // As egov-otp's TokenService compares them: BCrypt for a hashed OTP, ignoring case for a plain one.
    private boolean matches(String otp, String storedOtp) {
        if (storedOtp == null) {
            return false;
        }
        return BCRYPT_HASH.matcher(storedOtp).matches() ? bcrypt.matches(otp, storedOtp)
                : otp.equalsIgnoreCase(storedOtp);
    }
}
