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
        assertEquals(6, record.size());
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

    private List<String> auditRecords() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
            .filter(message -> message.startsWith("LOGIN_AUDIT ")).collect(Collectors.toList());
    }
}
