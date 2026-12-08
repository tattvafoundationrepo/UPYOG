package org.egov.user.domain.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;

import org.egov.common.contract.request.RequestInfo;
import org.egov.user.domain.model.NonLoggedInUserUpdatePasswordRequest;
import org.egov.user.domain.model.User;
import org.egov.user.domain.model.enums.UserType;
import org.egov.user.domain.service.utils.EncryptionDecryptionUtil;
import org.egov.user.persistence.repository.OtpTokenRepository;
import org.junit.Before;
import org.junit.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

public class OtpExpiryServiceTest {

    private static final String MOBILE_NUMBER = "9999999999";
    private static final String USER_TENANT = "mh.mumbai";
    private static final int LATEST_EXPIRED_OTPS = 3;

    private final RequestInfo requestInfo = RequestInfo.builder().build();
    private OtpTokenRepository otpTokenRepository;
    private OtpExpiryService service;

    @Before
    public void setUp() {
        UserService userService = mock(UserService.class);
        EncryptionDecryptionUtil encryptionDecryptionUtil = mock(EncryptionDecryptionUtil.class);
        otpTokenRepository = mock(OtpTokenRepository.class);

        // The user is looked up and decrypted exactly as /password/nologin/_update does before it validates the OTP:
        // the OTP's identity is the DECRYPTED mobile number and its tenant the user's own.
        User storedUser = User.builder().username("EMP001").mobileNumber("encrypted|mobile").tenantId(USER_TENANT)
                .build();
        User decryptedUser = storedUser.toBuilder().mobileNumber(MOBILE_NUMBER).build();
        when(userService.getUniqueUser("EMP001", "mh.mumbai", UserType.EMPLOYEE)).thenReturn(storedUser);
        when(encryptionDecryptionUtil.decryptObject(storedUser, "User", User.class, requestInfo))
                .thenReturn(decryptedUser);

        service = new OtpExpiryService(userService, encryptionDecryptionUtil, otpTokenRepository);
    }

    @Test
    public void isExpiredOtp_withOtpOfAnExpiredHashedToken_isTrue() {
        whenExpiredOtpsAre(bcrypt("654321"), bcrypt("123456"));

        assertTrue(service.isExpiredOtp(request("123456"), requestInfo));
    }

    @Test
    public void isExpiredOtp_withHashWrittenByEgovOtp_isMatched() {
        // "123456" hashed by egov-otp itself: its BCryptPasswordEncoder bean on Spring Security 5.2.8.
        whenExpiredOtpsAre("$2a$10$wuos4urZnoNQwCXcSAyh5.mcG0bIMECGXxS5f4QpWIVLWe3baF1bu");

        assertTrue(service.isExpiredOtp(request("123456"), requestInfo));
        assertFalse(service.isExpiredOtp(request("123457"), requestInfo));
    }

    @Test
    public void isExpiredOtp_withOtpOfAnExpiredPlainToken_isTrue() {
        // egov-otp with egov.otp.encrypt=false stores the OTP itself.
        whenExpiredOtpsAre("123456");

        assertTrue(service.isExpiredOtp(request("123456"), requestInfo));
    }

    @Test
    public void isExpiredOtp_withWrongOtp_isFalse() {
        whenExpiredOtpsAre(bcrypt("654321"), "222222", null);

        assertFalse(service.isExpiredOtp(request("123456"), requestInfo));
    }

    @Test
    public void isExpiredOtp_withoutExpiredOtps_isFalse() {
        when(otpTokenRepository.findLatestExpiredOtps(MOBILE_NUMBER, USER_TENANT, LATEST_EXPIRED_OTPS))
                .thenReturn(Collections.<String>emptyList());

        assertFalse(service.isExpiredOtp(request("123456"), requestInfo));
    }

    private void whenExpiredOtpsAre(String... storedOtps) {
        when(otpTokenRepository.findLatestExpiredOtps(MOBILE_NUMBER, USER_TENANT, LATEST_EXPIRED_OTPS))
                .thenReturn(Arrays.asList(storedOtps));
    }

    private static NonLoggedInUserUpdatePasswordRequest request(String otp) {
        return NonLoggedInUserUpdatePasswordRequest.builder().userName("EMP001").tenantId("mh.mumbai")
                .type(UserType.EMPLOYEE).otpReference(otp).newPassword("Bmc@2026").build();
    }

    /** As egov-otp stores an OTP with egov.otp.encrypt=true (its default). */
    private static String bcrypt(String otp) {
        return new BCryptPasswordEncoder().encode(otp);
    }
}
