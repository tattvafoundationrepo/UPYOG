package org.egov.model;

import com.netflix.zuul.context.RequestContext;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.egov.constants.RequestContextConstants.CURRENT_REQUEST_START_TIME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class EventLogRequestTest {

    private RequestCaptureCriteria criteria;

    @Before
    public void before() {
        RequestContext.getCurrentContext().clear();
        criteria = RequestCaptureCriteria.builder()
            .captureInputBody(false)
            .captureOutputBody(false)
            .captureOutputBodyOnlyForError(false)
            .build();
    }

    @Test
    public void test_should_capture_x_real_ip_as_client_ip() {
        MockHttpServletRequest request = request();
        request.addHeader("X-Real-IP", "27.60.40.75");
        request.addHeader("X-Forwarded-For", "10.0.0.1, 10.0.0.2");

        EventLogRequest eventLogRequest = EventLogRequest.fromRequestContext(context(request), criteria);

        assertEquals("27.60.40.75", eventLogRequest.getClientIp());
    }

    @Test
    public void test_should_capture_first_x_forwarded_for_ip_when_real_ip_missing() {
        MockHttpServletRequest request = request();
        request.addHeader("X-Forwarded-For", "27.60.40.75, 10.0.0.2");

        EventLogRequest eventLogRequest = EventLogRequest.fromRequestContext(context(request), criteria);

        assertEquals("27.60.40.75", eventLogRequest.getClientIp());
    }

    @Test
    public void test_should_not_expose_private_remote_addr_when_proxy_headers_missing() {
        MockHttpServletRequest request = request();
        request.setRemoteAddr("10.0.0.10");

        EventLogRequest eventLogRequest = EventLogRequest.fromRequestContext(context(request), criteria);

        assertEquals("", eventLogRequest.getClientIp());
    }

    @Test
    public void test_should_fallback_to_public_remote_addr_when_proxy_headers_missing() {
        MockHttpServletRequest request = request();
        request.setRemoteAddr("27.60.40.75");
        assertEquals("27.60.40.75", EventLogRequest.fromRequestContext(context(request), criteria).getClientIp());
    }

    @Test
    public void test_should_not_accept_hostnames_or_internal_proxy_addresses() {
        for (String address : new String[]{"backend.internal", "192.168.89.50", "127.0.0.1", "169.254.169.254", "::1", "fd00::1234", "fe80::1234", "not-an-ip"}) {
            MockHttpServletRequest request = request();
            request.addHeader("X-Real-IP", address);
            assertEquals(address, "", EventLogRequest.fromRequestContext(context(request), criteria).getClientIp());
        }
    }

    @Test
    public void test_should_accept_public_ipv6_addresses() {
        MockHttpServletRequest request = request();
        request.addHeader("X-Real-IP", "2606:4700:4700::1111");
        assertEquals("2606:4700:4700::1111", EventLogRequest.fromRequestContext(context(request), criteria).getClientIp());
    }


    @Test
    public void test_should_capture_only_mobile_as_login_user_and_drop_login_request_body() {
        MockHttpServletRequest request = request();
        request.setContentType("application/json");
        request.setContent(("{\"otp\":{"
            + "\"mobileNumber\":\"9082697462\","
            + "\"name\":\"ANUJA VENKATGIRI\","
            + "\"dob\":\"2007-08-15\","
            + "\"type\":\"register\"}}").getBytes());
        RequestCaptureCriteria captureInputCriteria = RequestCaptureCriteria.builder()
            .captureInputBody(true)
            .captureOutputBody(false)
            .captureOutputBodyOnlyForError(false)
            .build();

        EventLogRequest eventLogRequest = EventLogRequest.fromRequestContext(context(request), captureInputCriteria);

        assertEquals("9082697462", eventLogRequest.getLoginUser());
        assertNull(eventLogRequest.getRequestBody());
    }

    @Test
    public void test_should_capture_login_user_when_input_body_capture_is_disabled() {
        MockHttpServletRequest request = request();
        request.setContentType("application/json");
        request.setContent("{\"otp\":{\"mobileNumber\":\"9876543210\"}}".getBytes());

        EventLogRequest eventLogRequest = EventLogRequest.fromRequestContext(context(request), criteria);

        assertEquals("9876543210", eventLogRequest.getLoginUser());
        assertNull(eventLogRequest.getRequestBody());
    }

    @Test
    public void test_should_not_log_arbitrary_text_as_a_mobile_number() {
        MockHttpServletRequest request = request();
        request.setContent("{\"otp\":{\"mobileNumber\":\"private-auth-token\"}}".getBytes());
        assertEquals("", EventLogRequest.fromRequestContext(context(request), criteria).getLoginUser());
    }

    @Test
    public void test_should_not_parse_form_parameters_for_unrelated_requests() {
        MockHttpServletRequest request = new MockHttpServletRequest() {
            @Override
            public String getParameter(String name) {
                throw new AssertionError("Unrelated request parameters must remain untouched");
            }
        };
        request.setMethod("POST");
        request.setRequestURI("/egov-user/_search");
        assertEquals(false, EventLogRequest.isLoginAuditRequest(context(request)));
        request.setRequestURI("/user-otp/v1/_send");
        assertEquals(true, EventLogRequest.isLoginAuditRequest(context(request)));
    }

    @Test
    public void test_should_exclude_token_payloads_even_when_general_capture_is_enabled() {
        assertCredentialPayloadsExcluded("/user/oauth/token");
        assertCredentialPayloadsExcluded("/user/authenticate");
        assertCredentialPayloadsExcluded("/bmc-service-v1/user/authenticate");
    }

    private void assertCredentialPayloadsExcluded(String path) {
        MockHttpServletRequest request = request();
        request.setRequestURI(path);
        request.setContentType("application/x-www-form-urlencoded");
        request.setParameter("grant_type", "password");
        request.setParameter("username", "test-user");
        request.setContent("password=private-password".getBytes());
        request.setQueryString("password=private-password");
        request.addHeader("Referer", "https://example.test/?token=private-token");
        RequestContext requestContext = context(request);
        requestContext.setResponseBody("{\"access_token\":\"private-token\"}");
        RequestCaptureCriteria captureAll = RequestCaptureCriteria.builder().captureInputBody(true)
            .captureOutputBody(true).captureOutputBodyOnlyForError(true).build();

        EventLogRequest event = EventLogRequest.fromRequestContext(requestContext, captureAll);

        assertEquals(path.startsWith("/bmc-service-v1/") ? "" : "test-user", event.getLoginUser());
        assertNull(event.getRequestBody());
        assertNull(event.getResponseBody());
        assertNull(event.getQueryParams());
        assertNull(event.getReferer());
        assertEquals("{\"access_token\":\"private-token\"}", requestContext.getResponseBody());
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/user-otp/v1/_send");
        return request;
    }

    private RequestContext context(MockHttpServletRequest request) {
        RequestContext context = RequestContext.getCurrentContext();
        context.clear();
        context.setRequest(request);
        context.setResponse(new MockHttpServletResponse());
        context.setResponseStatusCode(201);
        context.set(CURRENT_REQUEST_START_TIME, System.currentTimeMillis());
        return context;
    }
}
