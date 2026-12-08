package org.egov.filters;

import com.netflix.zuul.context.RequestContext;
import com.netflix.zuul.monitoring.MonitoringHelper;
import org.egov.UrlProvider;
import org.egov.filters.post.PostHookFilter;
import org.egov.filters.pre.PreHookFilter;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class HookErrorTest {
    private RestTemplate restTemplate;
    private Map<String, String> previousPreHooks;
    private Map<String, String> previousPostHooks;

    @Before
    public void before() {
        MonitoringHelper.initMocks();
        previousPreHooks = UrlProvider.getUrlPreHooksMap();
        previousPostHooks = UrlProvider.getUrlPostHooksMap();
        Map<String, String> hooks = Collections.singletonMap("/test", "http://192.168.89.50:8080/hook");
        ReflectionTestUtils.setField(UrlProvider.class, "urlPreHooksMap", hooks);
        ReflectionTestUtils.setField(UrlProvider.class, "urlPostHooksMap", hooks);
        RequestContext context = RequestContext.getCurrentContext();
        context.clear();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/test");
        request.setContent("{}".getBytes());
        context.setRequest(request);
        context.setResponseDataStream(new ByteArrayInputStream("{}".getBytes()));
        restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(anyString(), any(), eq(String.class)))
            .thenThrow(new ResourceAccessException("Unable to reach 192.168.89.50 secret-token"));
    }

    @After
    public void after() {
        ReflectionTestUtils.setField(UrlProvider.class, "urlPreHooksMap", previousPreHooks);
        ReflectionTestUtils.setField(UrlProvider.class, "urlPostHooksMap", previousPostHooks);
        RequestContext.getCurrentContext().clear();
    }

    @Test
    public void test_should_not_expose_pre_hook_backend_details() {
        PreHookFilter filter = new PreHookFilter();
        ReflectionTestUtils.setField(filter, "restTemplate", restTemplate);
        try {
            filter.run();
            fail("Expected hook failure");
        } catch (RuntimeException exception) {
            assertFalse(exception.getCause().getMessage().contains("192.168.89.50"));
            assertFalse(exception.getCause().getMessage().contains("secret-token"));
        }
    }

    @Test
    public void test_should_not_expose_post_hook_backend_details() {
        PostHookFilter filter = new PostHookFilter();
        ReflectionTestUtils.setField(filter, "restTemplate", restTemplate);
        try {
            filter.run();
            fail("Expected hook failure");
        } catch (RuntimeException exception) {
            assertFalse(exception.getCause().getMessage().contains("192.168.89.50"));
            assertFalse(exception.getCause().getMessage().contains("secret-token"));
        }
    }
}
