package org.egov.filters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.zuul.FilterProcessor;
import com.netflix.zuul.context.RequestContext;
import com.netflix.zuul.exception.ZuulException;
import com.netflix.zuul.monitoring.MonitoringHelper;
import org.egov.filters.error.ErrorFilterFilter;
import org.egov.filters.post.ResponseErrorFilter;
import org.egov.filters.pre.AuthFilter;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.cloud.netflix.zuul.filters.ProxyRequestHelper;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.egov.constants.RequestContextConstants.AUTH_BOOLEAN_FLAG_NAME;
import static org.egov.constants.RequestContextConstants.AUTH_TOKEN_KEY;
import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/**
 * A token revoked by a newer login (single-session enforcement in egov-user) must reach the UI as a response the
 * auto-logout interceptors recognise, through the same RestTemplate, filter-processor and error-filter path as in
 * production.
 */
public class InvalidAccessTokenErrorTest {
    private static final String AUTH_HOST = "http://egov-user:8080/";
    private static final String AUTH_URI = "user/_details?access_token=";
    private static final String STALE_TOKEN = "stale-token";
    private static final String INVALID_ACCESS_TOKEN = "InvalidAccessTokenException";
    // egov-user's tracer ExceptionAdvise renders an unhandled InvalidAccessTokenException as HTTP 400 with this body.
    private static final String EGOV_USER_INVALID_TOKEN_BODY = "{\"ResponseInfo\":null,\"Errors\":[{"
        + "\"code\":\"InvalidAccessTokenException\",\"message\":\"An unhandled exception occurred on the server\","
        + "\"description\":\"Invalid Access Token Exception\",\"params\":null}]}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockRestServiceServer authService;
    private AuthFilter authFilter;
    private RequestContext context;

    @Before
    public void before() {
        MonitoringHelper.initMocks();
        RestTemplate restTemplate = new RestTemplate();
        authService = MockRestServiceServer.bindTo(restTemplate).build();
        authFilter = new AuthFilter(mock(ProxyRequestHelper.class), restTemplate, AUTH_HOST, AUTH_URI);

        context = RequestContext.getCurrentContext();
        context.clear();
        context.setRequest(new MockHttpServletRequest("POST", "/egov-mdms-service/v1/_search"));
        context.setResponse(new MockHttpServletResponse());
        context.set(AUTH_BOOLEAN_FLAG_NAME, true);
        context.set(AUTH_TOKEN_KEY, STALE_TOKEN);
    }

    @After
    public void after() {
        RequestContext.getCurrentContext().clear();
    }

    @Test
    public void revokedToken_returnsUnauthorizedThatTriggersUiLogout() throws Exception {
        authServiceResponds(HttpStatus.BAD_REQUEST, EGOV_USER_INVALID_TOKEN_BODY);

        runAuthFilterAndErrorFilter();

        assertEquals(HttpStatus.UNAUTHORIZED.value(), context.getResponseStatusCode());
        JsonNode error = objectMapper.readTree(context.getResponseBody()).path("Errors").path(0);
        assertEquals(INVALID_ACCESS_TOKEN, error.path("code").asText());
        assertTrue(error.path("message").asText().contains(INVALID_ACCESS_TOKEN));
        assertFalse(new ResponseErrorFilter().shouldFilter());
    }

    @Test
    public void otherAuthServiceClientError_isNotReportedAsInvalidToken() throws Exception {
        authServiceResponds(HttpStatus.BAD_REQUEST,
            "{\"ResponseInfo\":null,\"Errors\":[{\"code\":\"MissingRequestParameter\",\"message\":\"missing\"}]}");

        runAuthFilterAndErrorFilter();

        assertNotEquals(HttpStatus.UNAUTHORIZED.value(), context.getResponseStatusCode());
        assertFalse(context.getResponseBody().contains(INVALID_ACCESS_TOKEN));
    }

    private void authServiceResponds(HttpStatus status, String body) {
        authService.expect(requestTo(AUTH_HOST + AUTH_URI + STALE_TOKEN))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    private void runAuthFilterAndErrorFilter() {
        try {
            FilterProcessor.getInstance().processZuulFilter(authFilter);
            fail("Expected the auth filter to reject the token");
        } catch (ZuulException exception) {
            context.setThrowable(exception);
        }
        new ErrorFilterFilter().run();
        authService.verify();
    }
}
