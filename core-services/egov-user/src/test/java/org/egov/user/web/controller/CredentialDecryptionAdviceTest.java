package org.egov.user.web.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Matchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import org.egov.common.contract.request.RequestInfo;
import org.egov.user.domain.model.User;
import org.egov.user.domain.service.TokenService;
import org.egov.user.domain.service.UserService;
import org.egov.user.security.AuthCryptoService;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder;
import org.springframework.web.bind.MethodArgumentNotValidException;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code POST /citizen/_create} with the user name and OTP RSA-encrypted as the citizen registration page sends
 * them. The ciphertext is longer than the user name's {@code @Size} limit, so it must be decrypted before
 * {@code @Valid} runs — which is what {@link CredentialDecryptionAdvice} is for.
 */
public class CredentialDecryptionAdviceTest {

    private static final String MOBILE_NUMBER = "9999999999";
    private static final String OTP = "123456";

    private AuthCryptoService authCryptoService;
    private UserService userService;
    private UserController userController;

    @Before
    public void setUp() throws Exception {
        authCryptoService = new AuthCryptoService("");
        userService = mock(UserService.class);
        userController = new UserController(userService, mock(TokenService.class));
        ReflectionTestUtils.setField(userController, "isRegWithLoginEnabled", true);
        ReflectionTestUtils.setField(userController, "IsValidationMandatory", true);
    }

    @Test
    public void createCitizen_withEncryptedUserNameAndOtp_registersTheDecryptedValues() throws Exception {
        MockMvc mockMvc = mockMvc(true);

        mockMvc.perform(registration(encrypt(MOBILE_NUMBER), encrypt(OTP))).andExpect(status().isOk());

        User registered = registeredUser();
        assertEquals(MOBILE_NUMBER, registered.getUsername());
        assertEquals(OTP, registered.getOtpReference());
    }

    @Test
    public void createCitizen_withPlaintextUserNameAndOtp_registersThemUnchanged() throws Exception {
        MockMvc mockMvc = mockMvc(true);

        mockMvc.perform(registration(MOBILE_NUMBER, OTP)).andExpect(status().isOk());

        User registered = registeredUser();
        assertEquals(MOBILE_NUMBER, registered.getUsername());
        assertEquals(OTP, registered.getOtpReference());
    }

    @Test
    public void createCitizen_withEncryptedUserName_isRejectedByValidationWithoutTheAdvice() throws Exception {
        // Why the advice runs before @Valid: decrypting in the handler would be too late.
        MockMvc mockMvc = mockMvc(false);

        mockMvc.perform(registration(encrypt(MOBILE_NUMBER), encrypt(OTP)))
                .andExpect(status().isBadRequest())
                .andExpect(result -> assertTrue("must be rejected by @Valid",
                        result.getResolvedException() instanceof MethodArgumentNotValidException));

        verifyZeroInteractions(userService);
    }

    @Test
    public void createCitizen_withNullBody_isRejectedAsMissingBody() throws Exception {
        MockMvc mockMvc = mockMvc(true);

        mockMvc.perform(post("/citizen/_create").contentType(MediaType.APPLICATION_JSON).content("null"))
                .andExpect(status().isBadRequest())
                .andExpect(result -> assertTrue("must be rejected as a missing body",
                        result.getResolvedException() instanceof HttpMessageNotReadableException));

        verifyZeroInteractions(userService);
    }

    private MockMvc mockMvc(boolean withAdvice) {
        StandaloneMockMvcBuilder builder = MockMvcBuilders.standaloneSetup(userController)
                .setMessageConverters(jsonConverterLikeTheService());
        if (withAdvice) {
            builder.setControllerAdvice(new CredentialDecryptionAdvice(authCryptoService));
        }
        return builder.build();
    }

    /** Same binding as EgovUserApplication#jacksonConverter: lenient and case-insensitive ("User", "username"). */
    private static MappingJackson2HttpMessageConverter jsonConverterLikeTheService() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.configure(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES, true);
        return new MappingJackson2HttpMessageConverter(mapper);
    }

    /** The body the citizen registration page sends (Digit.UserService.registerUser). */
    private static org.springframework.test.web.servlet.RequestBuilder registration(String username, String otp) {
        String body = "{\"User\":{\"name\":\"Asha\",\"username\":\"" + username + "\",\"otpReference\":\"" + otp
                + "\",\"tenantId\":\"mh\"},\"RequestInfo\":{\"apiId\":\"Rainmaker\"}}";
        return post("/citizen/_create").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private User registeredUser() {
        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        verify(userService).registerWithLogin(user.capture(), any(RequestInfo.class));
        return user.getValue();
    }

    /** RSA-OAEP with SHA-256 for both the hash and MGF1, as the browser's WebCrypto does. */
    private String encrypt(String plaintext) throws Exception {
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(authCryptoService.getPublicKeyBase64())));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        return Base64.getEncoder().encodeToString(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
    }
}
