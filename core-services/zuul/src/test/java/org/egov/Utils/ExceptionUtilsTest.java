package org.egov.Utils;

import com.netflix.zuul.context.RequestContext;
import com.netflix.zuul.exception.ZuulException;
import com.netflix.zuul.monitoring.MonitoringHelper;
import org.egov.exceptions.CustomException;
import org.egov.filters.post.ResponseErrorFilter;
import org.junit.Before;
import org.junit.Test;
import org.springframework.cloud.netflix.zuul.util.ZuulRuntimeException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.Assert.*;

public class ExceptionUtilsTest {
    private RequestContext context;

    @Before
    public void before() {
        MonitoringHelper.initMocks();
        context = RequestContext.getCurrentContext();
        context.clear();
        context.setRequest(new MockHttpServletRequest("POST", "/user/_search"));
        context.setResponse(new MockHttpServletResponse());
    }

    @Test
    public void test_should_hide_backend_address_in_unexpected_exceptions() {
        context.setThrowable(new IllegalStateException("Failed to reach http://192.168.89.50:8080 with secret-token"));
        ExceptionUtils.raiseErrorFilterException(context);

        assertEquals(500, context.getResponseStatusCode());
        assertNoBackendDetails();
    }

    @Test
    public void test_should_hide_backend_address_in_null_pointer_exceptions() {
        context.setThrowable(new NullPointerException("192.168.89.50 secret-token"));
        ExceptionUtils.raiseErrorFilterException(context);

        assertEquals(500, context.getResponseStatusCode());
        assertNoBackendDetails();
    }

    @Test
    public void test_should_hide_internal_details_in_custom_server_errors() {
        context.setThrowable(new CustomException("192.168.89.50 secret-token", 503, "CustomException"));
        ExceptionUtils.raiseErrorFilterException(context);

        assertEquals(503, context.getResponseStatusCode());
        assertNoBackendDetails();
    }

    @Test
    public void test_should_hide_internal_details_when_setting_server_errors_directly() {
        ExceptionUtils.setCustomException(HttpStatus.INTERNAL_SERVER_ERROR, "192.168.89.50 secret-token");
        assertNoBackendDetails();
    }

    @Test
    public void test_should_preserve_actionable_validation_messages() {
        ExceptionUtils.setCustomException(HttpStatus.BAD_REQUEST, "A mobile number is required");
        assertEquals(400, context.getResponseStatusCode());
        assertTrue(context.getResponseBody().contains("A mobile number is required"));
    }

    @Test
    public void test_should_replace_upstream_server_errors_and_compression_headers() {
        context.setResponseStatusCode(503);
        context.setResponseBody("ZuulRuntimeException: backend 192.168.89.50 secret-token");
        context.setResponseGZipped(true);
        context.addZuulResponseHeader("Content-Encoding", "gzip");
        context.addZuulResponseHeader("Content-Length", "1000");
        ResponseErrorFilter filter = new ResponseErrorFilter();

        assertTrue(filter.shouldFilter());
        filter.run();

        assertEquals(503, context.getResponseStatusCode());
        assertNoBackendDetails();
        assertFalse(context.getResponseBody().contains("ZuulRuntimeException"));
        assertTrue(context.getResponseBody().contains("temporarily unavailable"));
        assertFalse(context.getResponseGZipped());
        assertTrue(context.getZuulResponseHeaders().isEmpty());
    }

    @Test
    public void test_should_preserve_timeout_status_without_exposing_zuul_exception() {
        context.setThrowable(new ZuulException(new java.net.SocketTimeoutException("192.168.89.50 secret-token"),
            504, "ZuulRuntimeException"));
        ExceptionUtils.raiseErrorFilterException(context);

        assertEquals(504, context.getResponseStatusCode());
        assertNoBackendDetails();
        assertTrue(context.getResponseBody().contains("timed out"));
        assertFalse(context.getResponseBody().contains("ZuulRuntimeException"));
    }

    @Test
    public void test_should_unwrap_zuul_runtime_errors_and_preserve_service_status() {
        context.setThrowable(new ZuulRuntimeException(
            new ZuulException(new IllegalStateException("192.168.89.50 secret-token"), 503, "Routing failed")));
        ExceptionUtils.raiseErrorFilterException(context);

        assertEquals(503, context.getResponseStatusCode());
        assertNoBackendDetails();
        assertTrue(context.getResponseBody().contains("temporarily unavailable"));
        assertFalse(context.getResponseBody().contains("ZuulRuntimeException"));
    }

    private void assertNoBackendDetails() {
        assertNotNull(context.getResponseBody());
        assertFalse(context.getResponseBody().contains("192.168.89.50"));
        assertFalse(context.getResponseBody().contains("secret-token"));
    }
}
