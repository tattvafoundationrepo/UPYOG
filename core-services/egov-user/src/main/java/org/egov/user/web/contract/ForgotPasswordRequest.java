package org.egov.user.web.contract;

import org.egov.common.contract.request.RequestInfo;
import org.egov.user.domain.model.NonLoggedInUserUpdatePasswordRequest;
import org.egov.user.domain.model.enums.UserType;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Body of {@code POST /user/forget/_password}: sets a new password for a user who is not logged in, authorised by
 * the OTP sent to them. {@code otpReference}, {@code newPassword} and {@code confirmPassword} may be RSA-encrypted
 * with the key from {@code GET /user/auth/publickey}. {@code confirmPassword} is optional; when sent it must match.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ForgotPasswordRequest {

    @JsonProperty("RequestInfo")
    private RequestInfo requestInfo;

    private String otpReference;

    private String userName;

    private String newPassword;

    private String confirmPassword;

    private String tenantId;

    private UserType type;

    /** The same domain request {@code /password/nologin/_update} builds from this body. */
    public NonLoggedInUserUpdatePasswordRequest toDomain() {
        return NonLoggedInUserUpdatePasswordRequest.builder().otpReference(otpReference).userName(userName)
                .newPassword(newPassword).type(type).tenantId(tenantId).build();
    }
}
