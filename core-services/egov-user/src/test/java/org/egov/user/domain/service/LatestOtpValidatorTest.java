package org.egov.user.domain.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Optional;

import org.egov.tracer.model.ServiceCallException;
import org.egov.user.persistence.repository.OtpTokenRepository;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.BadSqlGrammarException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class LatestOtpValidatorTest {

    private static final String MOBILE_NUMBER = "9999999999";
    private static final String TENANT = "mh.mumbai";
    private static final String FIRST_OTP_ID = "6f1c2a4e-1111-4b7a-9d55-0a1b2c3d4e5f";
    private static final String RESENT_OTP_ID = "6f1c2a4e-2222-4b7a-9d55-0a1b2c3d4e5f";

    private OtpTokenRepository otpTokenRepository;
    private LatestOtpValidator validator;

    @Before
    public void setUp() {
        otpTokenRepository = mock(OtpTokenRepository.class);
        validator = new LatestOtpValidator(otpTokenRepository);
    }

    @Test
    public void validate_withTheLatestOtp_accepts() {
        when(otpTokenRepository.findLatestOtpId(MOBILE_NUMBER, TENANT)).thenReturn(Optional.of(RESENT_OTP_ID));

        validator.validate(MOBILE_NUMBER, TENANT, RESENT_OTP_ID);
    }

    @Test
    public void validate_withAnOtpSupersededByAResend_isRejectedLikeAWrongOtp() throws Exception {
        when(otpTokenRepository.findLatestOtpId(MOBILE_NUMBER, TENANT)).thenReturn(Optional.of(RESENT_OTP_ID));
        when(otpTokenRepository.otpExists(FIRST_OTP_ID)).thenReturn(true);

        JsonNode error = rejection(FIRST_OTP_ID).path("error");

        // egov-otp's own rejection of a wrong OTP, unchanged in front, so every caller and client treats it alike.
        assertEquals(400, error.path("code").asInt());
        assertEquals("OTP validation unsuccessful", error.path("message").asText());
        assertEquals(2, error.path("fields").size());
        assertEquals("OTP.VALIDATION_UNSUCCESSFUL", error.path("fields").get(0).path("code").asText());
        assertEquals("OTP validation unsuccessful", error.path("fields").get(0).path("message").asText());
        assertEquals("otp.otp", error.path("fields").get(0).path("field").asText());
        // Then the reason.
        assertEquals("OTP.SUPERSEDED", error.path("fields").get(1).path("code").asText());
        assertEquals("otp.otp", error.path("fields").get(1).path("field").asText());
    }

    @Test
    public void validate_whenTheTableReadIsNotEgovOtpsLiveData_failsOpen() {
        // e.g. a stale copy of eg_token: it lacks the OTP egov-otp has just validated, so its "latest" means nothing.
        when(otpTokenRepository.findLatestOtpId(MOBILE_NUMBER, TENANT)).thenReturn(Optional.of(RESENT_OTP_ID));
        when(otpTokenRepository.otpExists(FIRST_OTP_ID)).thenReturn(false);

        validator.validate(MOBILE_NUMBER, TENANT, FIRST_OTP_ID);
    }

    @Test
    public void validate_whenTheLatestOtpCannotBeRead_failsOpen() {
        // e.g. egov-otp's eg_token table is not in egov-user's database: accept, as before this check existed.
        when(otpTokenRepository.findLatestOtpId(MOBILE_NUMBER, TENANT)).thenThrow(new BadSqlGrammarException(
                "latest OTP", "SELECT ...", new SQLException("relation \"eg_token\" does not exist")));

        validator.validate(MOBILE_NUMBER, TENANT, FIRST_OTP_ID);
    }

    @Test
    public void validate_withoutAnyRecordedOtpOrValidatedId_failsOpen() {
        when(otpTokenRepository.findLatestOtpId(MOBILE_NUMBER, TENANT)).thenReturn(Optional.<String>empty());

        validator.validate(MOBILE_NUMBER, TENANT, FIRST_OTP_ID);
        validator.validate(MOBILE_NUMBER, TENANT, null);
    }

    private JsonNode rejection(String validatedOtpId) throws Exception {
        try {
            validator.validate(MOBILE_NUMBER, TENANT, validatedOtpId);
        } catch (ServiceCallException e) {
            return new ObjectMapper().readTree(e.getError());
        }
        fail("expected the superseded OTP to be rejected");
        return null;
    }
}
