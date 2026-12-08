package org.egov.filters.post;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.zuul.context.RequestContext;
import org.egov.Utils.EventLoggerUtil;
import org.egov.producer.Producer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.egov.constants.RequestContextConstants.CURRENT_REQUEST_START_TIME;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class PostEventLogFilterTest {
    private PostEventLogFilter filter;
    private Producer producer;
    private Logger logger;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void before() {
        RequestContext context = RequestContext.getCurrentContext();
        context.clear();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/user-otp/v1/_send");
        request.setContentType("application/json");
        request.setContent(("{\"otp\":{\"mobileNumber\":\"9876543210\",\"password\":\"private-password\"}}")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        request.addHeader("X-Real-IP", "27.60.40.75");
        request.addHeader("Referer", "https://example.test/?token=private-token");
        request.setQueryString("token=private-token");
        context.setRequest(request);
        context.setResponse(new MockHttpServletResponse());
        context.setResponseStatusCode(201);
        context.setResponseBody("{\"access_token\":\"private-response-token\"}");
        context.set(CURRENT_REQUEST_START_TIME, System.currentTimeMillis());

        producer = mock(Producer.class);
        EventLoggerUtil eventLogger = new EventLoggerUtil();
        ReflectionTestUtils.setField(eventLogger, "producer", producer);
        eventLogger.init();
        filter = new PostEventLogFilter();
        ReflectionTestUtils.setField(filter, "eventLoggerUtil", eventLogger);
        ReflectionTestUtils.setField(filter, "eventLogEnabled", false);
        ReflectionTestUtils.setField(filter, "eventLogSuccessTopic", "events");
        ReflectionTestUtils.setField(filter, "urlsWhiteList", Collections.singletonList("/other"));

        logger = (Logger) LoggerFactory.getLogger(EventLoggerUtil.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @After
    public void after() {
        logger.detachAppender(appender);
        appender.stop();
        RequestContext.getCurrentContext().clear();
    }

    @Test
    public void test_should_audit_login_without_enabling_kafka_or_capturing_payloads() throws Exception {
        assertTrue(filter.shouldFilter());
        filter.run();

        List<String> records = auditRecords();
        assertEquals(1, records.size());
        JsonNode record = new ObjectMapper().readTree(records.get(0).substring("LOGIN_AUDIT ".length()));
        assertEquals(7, record.size());
        assertEquals("OTP_REQUEST", record.path("eventType").asText());
        assertEquals("9876543210", record.path("loginUser").asText());
        assertEquals("27.60.40.75", record.path("clientIp").asText());
        assertEquals(201, record.path("statusCode").asInt());
        assertEquals("POST", record.path("method").asText());
        assertEquals("/user-otp/v1/_send", record.path("url").asText());
        assertFalse(record.path("timestamp").asText().isEmpty());
        assertFalse(records.get(0).contains("private-"));
        verifyZeroInteractions(producer);
    }

    @Test
    public void test_should_preserve_event_whitelist_when_auditing_login() throws Exception {
        ReflectionTestUtils.setField(filter, "eventLogEnabled", true);
        assertTrue(filter.shouldFilter());
        filter.run();

        assertEquals(1, auditRecords().size());
        verifyZeroInteractions(producer);
    }

    @Test
    public void test_should_preserve_kafka_events_without_labeling_non_login_requests_as_logins() throws Exception {
        ReflectionTestUtils.setField(filter, "eventLogEnabled", true);
        ReflectionTestUtils.setField(filter, "urlsWhiteList", Collections.singletonList("/other"));
        ((MockHttpServletRequest) RequestContext.getCurrentContext().getRequest()).setRequestURI("/other/_search");

        assertTrue(filter.shouldFilter());
        filter.run();

        verify(producer).push(eq("events"), any());
        assertTrue(auditRecords().isEmpty());
    }

    @Test
    public void test_should_skip_non_login_requests_when_event_logging_is_disabled() {
        ((MockHttpServletRequest) RequestContext.getCurrentContext().getRequest()).setRequestURI("/other/_search");
        assertFalse(filter.shouldFilter());
    }

    @Test
    public void test_should_not_audit_get_or_prefix_matches() {
        MockHttpServletRequest request = (MockHttpServletRequest) RequestContext.getCurrentContext().getRequest();
        request.setMethod("GET");
        assertFalse(filter.shouldFilter());
        request.setMethod("POST");
        request.setRequestURI("/user-otp/v1/_send/unrelated");
        assertFalse(filter.shouldFilter());
    }

    @Test
    public void test_should_keep_audit_record_when_kafka_fails() throws Exception {
        ReflectionTestUtils.setField(filter, "eventLogEnabled", true);
        ReflectionTestUtils.setField(filter, "urlsWhiteList", Collections.singletonList(""));
        doThrow(new IllegalStateException("Kafka unavailable")).when(producer).push(anyString(), any());

        filter.run();

        assertEquals(1, auditRecords().size());
    }

    @Test
    public void test_should_record_completed_password_login_without_reading_token_response() throws Exception {
        MockHttpServletRequest request = tokenRequest("password");
        request.setParameter("username", "test-user");
        request.setParameter("userType", "EMPLOYEE");
        request.setParameter("tenantId", "test.city");
        request.setParameter("password", "private-password");
        RequestContext context = RequestContext.getCurrentContext();
        context.setResponseStatusCode(200);
        java.io.InputStream responseStream = new java.io.ByteArrayInputStream("private-token-response".getBytes());
        context.setResponseDataStream(responseStream);
        context.setResponseGZipped(true);

        assertTrue(filter.shouldFilter());
        filter.run();

        JsonNode record = auditRecord();
        assertEquals("LOGIN_COMPLETED", record.path("eventType").asText());
        assertEquals("test-user", record.path("loginUser").asText());
        assertEquals("EMPLOYEE", record.path("userType").asText());
        assertEquals("test.city", record.path("tenantId").asText());
        assertEquals("password", record.path("grantType").asText());
        assertFalse(auditRecords().get(0).contains("private-"));
        assertSame(responseStream, context.getResponseDataStream());
        assertTrue(context.getResponseGZipped());
        assertEquals("{\"access_token\":\"private-response-token\"}", context.getResponseBody());
        verifyZeroInteractions(producer);
    }

    @Test
    public void test_should_record_browser_authentication_without_encrypted_credentials() throws Exception {
        MockHttpServletRequest request = tokenRequest("password");
        request.setRequestURI("/user/authenticate");
        request.setParameter("username", "enc:private-encrypted-username");
        RequestContext.getCurrentContext().setResponseStatusCode(200);
        assertTrue(filter.shouldFilter());
        filter.run();
        assertEquals("LOGIN_COMPLETED", auditRecord().path("eventType").asText());
        assertEquals("/user/authenticate", auditRecord().path("url").asText());
        assertEquals("", auditRecord().path("loginUser").asText());
        assertFalse(auditRecords().get(0).contains("private-"));
    }

    @Test
    public void test_should_audit_legacy_bmc_authentication_success_and_failure() throws Exception {
        for (int status : new int[]{200, 400}) {
            appender.list.clear();
            MockHttpServletRequest request = tokenRequest("password");
            request.setRequestURI("/bmc-service-v1/user/authenticate");
            request.setParameter("username", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
            request.setParameter("password", "private-password");
            RequestContext.getCurrentContext().setResponseStatusCode(status);
            assertTrue(filter.shouldFilter());
            filter.run();
            JsonNode record = auditRecord();
            assertEquals(status == 200 ? "LOGIN_COMPLETED" : "LOGIN_FAILED", record.path("eventType").asText());
            assertEquals("/bmc-service-v1/user/authenticate", record.path("url").asText());
            assertEquals("", record.path("loginUser").asText());
            assertFalse(auditRecords().get(0).contains("AAAAAAAA"));
            assertFalse(auditRecords().get(0).contains("private-"));
        }
    }

    @Test
    public void test_should_not_audit_legacy_bmc_get_or_prefix_matches() {
        MockHttpServletRequest request = tokenRequest("password");
        request.setRequestURI("/bmc-service-v1/user/authenticate/other");
        assertFalse(filter.shouldFilter());
        request.setRequestURI("/bmc-service-v1/user/authenticate");
        request.setMethod("GET");
        assertFalse(filter.shouldFilter());
    }

    @Test
    public void test_should_record_failed_login_separately() throws Exception {
        tokenRequest("password").setParameter("username", "test-user");
        RequestContext.getCurrentContext().setResponseStatusCode(400);

        assertTrue(filter.shouldFilter());
        filter.run();

        assertEquals("LOGIN_FAILED", auditRecord().path("eventType").asText());
        assertEquals(400, auditRecord().path("statusCode").asInt());
    }

    @Test
    public void test_should_not_count_refresh_or_client_grants_as_new_logins() {
        tokenRequest("refresh_token");
        assertFalse(filter.shouldFilter());
        tokenRequest("client_credentials");
        assertFalse(filter.shouldFilter());
    }

    @Test
    public void test_should_record_authorization_code_exchange_without_inventing_a_user() throws Exception {
        tokenRequest("authorization_code");
        RequestContext.getCurrentContext().setResponseStatusCode(200);
        filter.run();

        assertEquals("LOGIN_COMPLETED", auditRecord().path("eventType").asText());
        assertEquals("authorization_code", auditRecord().path("grantType").asText());
        assertEquals("", auditRecord().path("loginUser").asText());
    }

    private MockHttpServletRequest tokenRequest(String grantType) {
        MockHttpServletRequest request = (MockHttpServletRequest) RequestContext.getCurrentContext().getRequest();
        request.setRequestURI("/user/oauth/token");
        request.setContentType("application/x-www-form-urlencoded");
        request.setParameter("grant_type", grantType);
        return request;
    }

    private JsonNode auditRecord() throws Exception {
        assertEquals(1, auditRecords().size());
        return new ObjectMapper().readTree(auditRecords().get(0).substring("LOGIN_AUDIT ".length()));
    }

    private List<String> auditRecords() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
            .filter(message -> message.startsWith("LOGIN_AUDIT ")).collect(Collectors.toList());
    }
}
