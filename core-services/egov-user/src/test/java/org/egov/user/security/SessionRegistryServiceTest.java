package org.egov.user.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyLong;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * The "one active token per user" registry behind single-session enforcement (CWE-1018): in-memory semantics, and
 * the Redis mode that makes it hold across replicas without ever breaking a login.
 */
public class SessionRegistryServiceTest {

    private static final long TTL_SECONDS = 604800L;
    private static final String KEY = SessionRegistryService.userKey("alice", "mh.mumbai", "EMPLOYEE");
    private static final String REDIS_KEY = "user:session:active:" + KEY;

    // ── In-memory registry ─────────────────────────────────────────────────────────────────────────────────

    @Test
    public void swap_firstLogin_hasNoPreviousToken() {
        assertNull(inMemory().swap(KEY, "token-1"));
    }

    @Test
    public void swap_secondLogin_returnsTheFirstToken() {
        SessionRegistryService registry = inMemory();
        registry.swap(KEY, "token-1");

        assertEquals("a new login must surface the previous token so it can be revoked",
                "token-1", registry.swap(KEY, "token-2"));
    }

    @Test
    public void swap_sameTokenAgain_returnsItself() {
        SessionRegistryService registry = inMemory();
        registry.swap(KEY, "token-1");

        assertEquals("token-1", registry.swap(KEY, "token-1"));
    }

    @Test
    public void swap_differentUsersTenantsAndTypes_areTrackedIndependently() {
        SessionRegistryService registry = inMemory();

        assertNull(registry.swap(SessionRegistryService.userKey("alice", "mh.mumbai", "EMPLOYEE"), "a1"));
        assertNull("bob's first login must not see alice's token",
                registry.swap(SessionRegistryService.userKey("bob", "mh.mumbai", "EMPLOYEE"), "b1"));
        assertNull("same username on a different tenant is a distinct session key",
                registry.swap(SessionRegistryService.userKey("alice", "mh.other", "EMPLOYEE"), "a2"));
        assertNull("same username as a different user type is a distinct session key",
                registry.swap(SessionRegistryService.userKey("alice", "mh.mumbai", "CITIZEN"), "a3"));
    }

    @Test
    public void userKey_normalizesCaseAndSurroundingWhitespaceOfUsername() {
        assertEquals(SessionRegistryService.userKey("alice", "mh.mumbai", "EMPLOYEE"),
                SessionRegistryService.userKey("  Alice ", "mh.mumbai", "EMPLOYEE"));
    }

    // ── Redis-backed registry ──────────────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    public void swap_withRedis_usesAtomicGetAndSetAndRefreshesTheTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.getAndSet(REDIS_KEY, "token-2")).thenReturn("token-1");

        String previous = registry(redis, true).swap(KEY, "token-2");

        assertEquals("must return the token GETSET replaced (the session to invalidate)", "token-1", previous);
        verify(values, times(1)).getAndSet(REDIS_KEY, "token-2");
        verify(redis, times(1)).expire(eq(REDIS_KEY), eq(TTL_SECONDS), eq(TimeUnit.SECONDS));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void swap_whenRedisFails_fallsBackToInMemory() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.getAndSet(anyString(), anyString())).thenThrow(new RuntimeException("redis down"));
        SessionRegistryService registry = registry(redis, true);

        assertNull("fallback first login has no previous token", registry.swap(KEY, "token-1"));
        assertEquals("fallback still enforces within this instance despite Redis being down",
                "token-1", registry.swap(KEY, "token-2"));
    }

    @Test
    public void swap_withRedisDisabled_neverTouchesRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SessionRegistryService registry = registry(redis, false);

        assertNull(registry.swap(KEY, "token-1"));
        assertEquals("token-1", registry.swap(KEY, "token-2"));
        verify(redis, never()).opsForValue();
        verify(redis, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    public void swap_withRedisEnabledButNoTemplate_usesInMemory() {
        SessionRegistryService registry = registry(null, true);

        assertNull(registry.swap(KEY, "token-1"));
        assertEquals("token-1", registry.swap(KEY, "token-2"));
    }

    private static SessionRegistryService inMemory() {
        return registry(null, false);
    }

    @SuppressWarnings("unchecked")
    private static SessionRegistryService registry(StringRedisTemplate redis, boolean redisEnabled) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        return new SessionRegistryService(provider, redisEnabled, TTL_SECONDS);
    }
}
