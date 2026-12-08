package org.egov.user.web.controller;

import java.lang.reflect.Type;

import org.egov.user.security.AuthCryptoService;
import org.egov.user.web.contract.CreateUserRequest;
import org.egov.user.web.contract.UserRequest;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Decrypts the user name and OTP of a {@link CreateUserRequest} body marked {@link AcceptsEncryptedCredentials}
 * (citizen registration), which the browser may encrypt with the key from {@code GET /user/auth/publickey}.
 *
 * This runs after the body is read and BEFORE {@code @Valid}: the ciphertext is longer than the user name's size
 * limit, so decrypting inside the handler would be too late. Values that are not ciphertext for this service's key
 * pass through unchanged ({@link AuthCryptoService#maybeDecrypt}), so clients that send plaintext are unaffected.
 */
@ControllerAdvice
public class CredentialDecryptionAdvice extends RequestBodyAdviceAdapter {

    private final AuthCryptoService authCryptoService;

    public CredentialDecryptionAdvice(AuthCryptoService authCryptoService) {
        this.authCryptoService = authCryptoService;
    }

    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return methodParameter.hasParameterAnnotation(AcceptsEncryptedCredentials.class)
                && CreateUserRequest.class.equals(methodParameter.getParameterType());
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
                                Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        // A JSON null body: left for Spring to reject as a missing request body.
        if (body == null) {
            return null;
        }
        UserRequest user = ((CreateUserRequest) body).getUser();
        if (user != null) {
            user.setUserName(authCryptoService.maybeDecrypt(user.getUserName()));
            user.setOtpReference(authCryptoService.maybeDecrypt(user.getOtpReference()));
        }
        return body;
    }
}
