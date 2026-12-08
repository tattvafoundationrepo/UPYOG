package org.egov.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.zuul.context.RequestContext;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.apache.http.conn.util.InetAddressUtils;
import org.egov.Utils.Utils;
import org.egov.contract.User;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.*;

import static org.egov.constants.RequestContextConstants.*;

@Builder
@Data
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class EventLogRequest {
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final String USER_OTP_SEND_URI = "/user-otp/v1/_send";
    private static final String USER_TOKEN_URI = "/user/oauth/token";
    private static final String USER_AUTHENTICATE_URI = "/user/authenticate";
    private static final String BMC_AUTHENTICATE_URI = "/bmc-service-v1/user/authenticate";

    Object requestBody;

    Object responseBody;

    String method;
    String referer;
    String url;
    String responseContentType;
    String queryParams;
    String clientIp;
    String loginUser;
    String grantType;
    Integer uid;
    String username;

    int statusCode;

    String timestamp;
    String userType;
    Long requestDuration;

    String correlationId;
    String userTenantId;
    String userId;

    String tenantId;

    private static Boolean isJsonResponse(RequestContext ctx) {
        return ctx.getZuulResponseHeaders().stream().anyMatch(p -> {
            if (p.first().toLowerCase().startsWith("content-type")
                && p.second().toLowerCase().startsWith("application/json"))
                return true;
            return false;
        });
    }

    public static EventLogRequest fromRequestContext(RequestContext ctx, RequestCaptureCriteria criteria) {
        boolean sensitiveRequest = isOtpRequest(ctx) || isAuthenticationRequest(ctx);
        Object body = null;
        if (criteria.isCaptureInputBody() && !sensitiveRequest) {
            body = ctx.get(CURRENT_REQUEST_SANITIZED_BODY_STR);

            if (body == null) {
                try {
                    body = IOUtils.toString(ctx.getRequest().getInputStream());
                } catch (IOException e) {
                    log.error("Exception while converting input stream to string: " + e.getMessage());
                }
            }
        }

        String referer = ctx.getRequest().getHeader("referer");
        String method = ctx.getRequest().getMethod();
        Long startTime = (Long) ctx.get(CURRENT_REQUEST_START_TIME);
        Long endTime = System.currentTimeMillis();
        ctx.set(CURRENT_REQUEST_END_TIME, endTime);

        Object responseBody = null;
        boolean isErrorStatusCode = !(ctx.getResponseStatusCode() >= 200 && ctx.getResponseStatusCode() < 300);
        if (
            !sensitiveRequest && (criteria.isCaptureOutputBody() ||
                (criteria.isCaptureOutputBodyOnlyForError() && isErrorStatusCode))
        ) {
            try {
                responseBody = Utils.getResponseBody(ctx);
                if (isJsonResponse(ctx)) {
                    responseBody = objectMapper.readValue((String) responseBody,
                        new TypeReference<HashMap<String, Object>>() {
                        });
                }
            } catch (Exception e) {
                log.error("Exception while reading body", e);
            }
        }


        User user = (User) ctx.get(USER_INFO_KEY);

        String uuid = "";
        String userType = "";
        String userTenantId = "";
        String userName = "";
        Integer userId = 0;
        
        if (user != null) {
            uuid = user.getUuid();
            userType = user.getType();
            userTenantId = user.getTenantId();
            userName = user.getUserName();
            userId = user.getId();
        }

        String loginUser = getLoginUser(ctx, body);
        String grantType = "";
        String tenantId = (String) ctx.get(CURRENT_REQUEST_TENANTID);
        if (isAuthenticationRequest(ctx)) {
            grantType = auditParameter(ctx, "grant_type");
            userType = auditParameter(ctx, "userType");
            tenantId = auditParameter(ctx, "tenantId");
        }
        if (isLoginAuditRequest(ctx)) {
            body = null;
        }

        SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        Date date = new Date(startTime);
        formatter.setTimeZone(TimeZone.getTimeZone("UTC"));

        EventLogRequest req = EventLogRequest.builder()
            .requestBody(body)
            .method(method)
            .referer(sensitiveRequest ? null : referer)
            .username(userName)
            .uid(userId)
            .userType(userType)
            .responseBody(responseBody)
            .queryParams(sensitiveRequest ? null : ctx.getRequest().getQueryString())
            .clientIp(getClientIp(ctx.getRequest()))
            .loginUser(loginUser)
            .grantType(grantType)
            .correlationId((String) ctx.get(CORRELATION_ID_KEY))
            .statusCode(ctx.getResponseStatusCode())
            .timestamp(formatter.format(date))
            .requestDuration(endTime - startTime)
            .userId(uuid)
            .userTenantId(userTenantId)
            .tenantId(tenantId)
            .url(ctx.getRequest().getRequestURI()).build();

        return req;
    }

    private static String getLoginUser(RequestContext ctx, Object capturedBody) {
        if (BMC_AUTHENTICATE_URI.equals(ctx.getRequest().getRequestURI())) {
            return "";
        }
        if (isAuthenticationRequest(ctx)) {
            return auditParameter(ctx, "username");
        }
        if (!isLoginAuditRequest(ctx)) {
            return "";
        }

        try {
            String body = getRequestBody(ctx, capturedBody);
            if (body == null || body.isEmpty()) {
                return "";
            }
            JsonNode otp = objectMapper.readTree(body).path("otp");
            String mobileNumber = otp.path("mobileNumber").asText("");
            return mobileNumber.matches("\\+?[0-9]{10,15}") ? mobileNumber : "";
        } catch (Exception e) {
            log.debug("Unable to extract login user");
            return "";
        }
    }

    private static String getRequestBody(RequestContext ctx, Object capturedBody) throws IOException {
        Object sanitizedBody = ctx.get(CURRENT_REQUEST_SANITIZED_BODY_STR);
        if (sanitizedBody instanceof String) {
            return (String) sanitizedBody;
        }
        if (capturedBody instanceof String) {
            return (String) capturedBody;
        }
        return IOUtils.toString(ctx.getRequest().getInputStream());
    }

    public static boolean isLoginAuditRequest(RequestContext ctx) {
        if (isOtpRequest(ctx)) {
            return true;
        }
        if (!isAuthenticationRequest(ctx)) {
            return false;
        }
        String grantType = ctx.getRequest().getParameter("grant_type");
        return "password".equals(grantType) || "authorization_code".equals(grantType);
    }

    private static boolean isOtpRequest(RequestContext ctx) {
        return "POST".equalsIgnoreCase(ctx.getRequest().getMethod())
            && USER_OTP_SEND_URI.equals(ctx.getRequest().getRequestURI());
    }

    private static boolean isAuthenticationRequest(RequestContext ctx) {
        return "POST".equalsIgnoreCase(ctx.getRequest().getMethod())
            && (USER_TOKEN_URI.equals(ctx.getRequest().getRequestURI())
                || USER_AUTHENTICATE_URI.equals(ctx.getRequest().getRequestURI())
                || BMC_AUTHENTICATE_URI.equals(ctx.getRequest().getRequestURI()));
    }

    private static String auditParameter(RequestContext ctx, String name) {
        String value = ctx.getRequest().getParameter(name);
        return value != null && value.matches("[\\p{L}\\p{N}._@+\\-]{1,128}") ? value : "";
    }

    private static String getClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Real-IP");
        if (ip == null || ip.isEmpty()) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            ip = (forwardedFor != null && !forwardedFor.isEmpty())
                ? forwardedFor.split(",")[0].trim()
                : request.getRemoteAddr();
        }
        if (ip == null) {
            return "";
        }
        ip = ip.trim();
        if (!InetAddressUtils.isIPv4Address(ip) && !InetAddressUtils.isIPv6Address(ip)) {
            return "";
        }
        try {
            InetAddress address = InetAddress.getByName(ip);
            byte[] bytes = address.getAddress();
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()
                || (bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc)) {
                return "";
            }
            return ip;
        } catch (IOException exception) {
            return "";
        }
    }
}
