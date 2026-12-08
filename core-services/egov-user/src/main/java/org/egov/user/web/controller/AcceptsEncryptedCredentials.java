package org.egov.user.web.controller;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a {@link org.egov.user.web.contract.CreateUserRequest} request body whose user name and OTP may arrive
 * RSA-encrypted with the key from {@code GET /user/auth/publickey}. {@link CredentialDecryptionAdvice} decrypts
 * them after the body is read and before it is validated; plaintext values pass through unchanged.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AcceptsEncryptedCredentials {
}
