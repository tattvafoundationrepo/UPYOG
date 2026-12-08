package org.egov.user.web.contract;

import org.egov.common.contract.request.RequestInfo;
import org.egov.user.domain.model.enums.UserType;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Body of {@code POST /user/update/_password}: changes the password of the logged-in user, who is identified by the
 * auth token (not by any field of this body). {@code existingPassword}, {@code newPassword} and
 * {@code confirmPassword} may be RSA-encrypted with the key from {@code GET /user/auth/publickey}.
 * {@code confirmPassword} is optional; when sent it must match.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChangePasswordRequest {

    @JsonProperty("RequestInfo")
    private RequestInfo requestInfo;

    private String existingPassword;

    private String newPassword;

    private String confirmPassword;

    private String tenantId;

    private UserType type;
}
