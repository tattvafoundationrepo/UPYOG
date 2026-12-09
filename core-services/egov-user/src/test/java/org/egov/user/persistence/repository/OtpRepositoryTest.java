package org.egov.user.persistence.repository;

import org.egov.user.Resources;
import org.egov.user.domain.model.OtpValidationRequest;
import org.egov.user.web.contract.Otp;
import org.egov.user.web.contract.OtpValidateRequest;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.runners.MockitoJUnitRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@RunWith(MockitoJUnitRunner.class)
public class OtpRepositoryTest {

    private OtpRepository otpRepository;
    private MockRestServiceServer server;

    @Before
    public void setUp() throws Exception {
        RestTemplate restTemplate = new RestTemplate();
        server = MockRestServiceServer.bindTo(restTemplate).build();
        final String otpSearchContext = "otp/_search";
        final String otpValidateContext = "otp/_validate";
        final String otpHost = "http://otp-host.com/";
        this.otpRepository = new OtpRepository(otpHost, otpSearchContext, otpValidateContext, restTemplate);
    }

    @Test
    public void testShouldReturnTrueWhenOtpHasBeenValidated() throws Exception {
        server.expect(once(), requestTo("http://otp-host.com/otp/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(new Resources().getFileContents("otpSearchSuccessRequest.json")))
                .andRespond(withSuccess(new Resources().getFileContents("otpSearchValidatedResponse.json"),
                        MediaType.APPLICATION_JSON_UTF8));
        final OtpValidationRequest request = buildRequest();

        boolean isOtpValidated = otpRepository.isOtpValidationComplete(request);

        server.verify();
        assertEquals(Boolean.TRUE, isOtpValidated);
    }

    @Test
    @Ignore
    public void testShouldReturnTrueWhenOtpInValidated() throws Exception {
        server.expect(once(), requestTo("http://otp-host.com/otp/_validate")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(new Resources().getFileContents("otpValidationRequest.json")))
                .andRespond(withSuccess(new Resources().getFileContents("otpNonValidateResponse.json"),
                        MediaType.APPLICATION_JSON_UTF8));
        final OtpValidateRequest request = buildValidateRequest();

        boolean isOtpValidated = otpRepository.validateOtp(request).isPresent();

        server.verify();
        assertEquals(Boolean.FALSE, isOtpValidated);
    }

    @Test
    @Ignore
    public void testShouldReturnTrueWhenOtpValidated() throws Exception {
        server.expect(once(), requestTo("http://otp-host.com/otp/_validate")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(new Resources().getFileContents("otpValidationRequest.json")))
                .andRespond(withSuccess(new Resources().getFileContents("otpValidateResponse.json"),
                        MediaType.APPLICATION_JSON_UTF8));
        final OtpValidateRequest request = buildValidateRequest();

        boolean isOtpValidated = otpRepository.validateOtp(request).isPresent();

        server.verify();
        assertEquals(Boolean.TRUE, isOtpValidated);
    }


    @Test
    public void testShouldReturnFalseWhenOtpHasNotBeenValidated() throws Exception {
        server.expect(once(), requestTo("http://otp-host.com/otp/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(new Resources().getFileContents("otpSearchSuccessRequest.json")))
                .andRespond(withSuccess(new Resources().getFileContents("otpSearchNonValidatedResponse.json"),
                        MediaType.APPLICATION_JSON_UTF8));
        final OtpValidationRequest request = buildRequest();

        boolean isOtpValidated = otpRepository.isOtpValidationComplete(request);
        server.verify();
        assertFalse(isOtpValidated);
    }

    @Test
    public void testShouldReturnFalseWhenOtpIdentityDoesNotMatch() throws Exception {
        server.expect(once(), requestTo("http://otp-host.com/otp/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(new Resources().getFileContents("otpSearchSuccessRequest.json")))
                .andRespond(withSuccess(new Resources().getFileContents("otpSearchIdentityDifferentResponse.json"),
                        MediaType.APPLICATION_JSON_UTF8));
        final OtpValidationRequest request = buildRequest();

        boolean isOtpValidated = otpRepository.isOtpValidationComplete(request);

        server.verify();
        assertFalse(isOtpValidated);
    }

    @Test
    public void validateOtp_returnsTheTokenEgovOtpValidated_withItsUuid() {
        // egov-otp's answer to a successful /otp/v1/_validate (OtpController: new OtpResponse(token)).
        String egovOtpResponse = "{\"responseInfo\":null,\"otp\":{\"otp\":\"123456\","
                + "\"UUID\":\"6f1c2a4e-2222-4b7a-9d55-0a1b2c3d4e5f\",\"identity\":\"9988776655\","
                + "\"tenantId\":\"default\",\"isValidationSuccessful\":true}}";
        RestTemplate restTemplate = new RestTemplate(Collections.<HttpMessageConverter<?>>singletonList(
                jsonConverterLikeTheService()));
        MockRestServiceServer otpService = MockRestServiceServer.bindTo(restTemplate).build();
        otpService.expect(once(), requestTo("http://otp-host.com/otp/_validate")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(egovOtpResponse, MediaType.APPLICATION_JSON_UTF8));
        OtpRepository repository = new OtpRepository("http://otp-host.com/", "otp/_search", "otp/_validate",
                restTemplate);

        Optional<org.egov.user.persistence.dto.Otp> validated = repository.validateOtp(buildValidateRequest());

        otpService.verify();
        assertTrue(validated.isPresent());
        assertEquals("6f1c2a4e-2222-4b7a-9d55-0a1b2c3d4e5f", validated.get().getUuid());
    }

    /** As EgovUserApplication configures JSON binding: lenient and case-insensitive. */
    private static MappingJackson2HttpMessageConverter jsonConverterLikeTheService() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.configure(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES, true);
        return new MappingJackson2HttpMessageConverter(mapper);
    }

    private OtpValidationRequest buildRequest() {
        return OtpValidationRequest.builder().otpReference("2b936aae-c3b6-4c89-b3b3-a098cdcbb706")
                .mobileNumber("9988776655").tenantId("tenantId").build();
    }

    private OtpValidateRequest buildValidateRequest() {
        Otp otp = Otp.builder().otp("1234").tenantId("default").identity("9988776655").build();

        return OtpValidateRequest.builder().otp(otp).build();
    }

}
