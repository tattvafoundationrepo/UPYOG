package org.egov.user.persistence.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The expired-OTP and latest-OTP lookups against egov-otp's {@code eg_token} table (its V20170303153029 and
 * V20170921000000 migrations), on an in-memory H2 database in PostgreSQL mode.
 */
public class OtpTokenRepositoryTest {

    private static final long TTL_SECONDS = 900L;

    private NamedParameterJdbcTemplate jdbcTemplate;
    private OtpTokenRepository repository;

    @Before
    public void setUp() {
        SimpleDriverDataSource dataSource = new SimpleDriverDataSource(new org.h2.Driver(),
                "jdbc:h2:mem:otp_tokens;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
        jdbcTemplate.getJdbcOperations().execute("CREATE TABLE eg_token ("
                + "id character(36) PRIMARY KEY, tenantid character varying(256) NOT NULL, "
                + "tokennumber character varying(128) NOT NULL, tokenidentity character varying(100) NOT NULL, "
                + "validated CHARACTER(1) NOT NULL DEFAULT 'N', ttlsecs bigint NOT NULL, "
                + "createddate timestamp NOT NULL, lastmodifieddate timestamp, createdby bigint NOT NULL, "
                + "lastmodifiedby bigint, version bigint, createddatenew bigint)");
        repository = new OtpTokenRepository(jdbcTemplate);
    }

    @After
    public void tearDown() {
        jdbcTemplate.getJdbcOperations().execute("DROP TABLE eg_token");
    }

    @Test
    public void findLatestExpiredOtps_returnsOnlyTheUnusedExpiredOtpsOfTheIdentity_newestFirst() {
        long now = databaseNowMillis();
        insertToken("expired-older", "9999999999", "mh.mumbai", "N", now - 3_000_000L);
        insertToken("expired-newer", "9999999999", "mh.mumbai", "N", now - 1_000_000L);
        insertToken("expired-used", "9999999999", "mh.mumbai", "Y", now - 1_500_000L);
        insertToken("still-valid", "9999999999", "mh.mumbai", "N", now - 10_000L);
        insertToken("other-identity", "8888888888", "mh.mumbai", "N", now - 1_000_000L);
        insertToken("other-tenant", "9999999999", "mh", "N", now - 1_000_000L);

        List<String> expired = repository.findLatestExpiredOtps("9999999999", "mh.mumbai", 3);

        assertEquals(Arrays.asList("expired-newer", "expired-older"), expired);
    }

    @Test
    public void findLatestExpiredOtps_returnsAtMostTheLimit() {
        long now = databaseNowMillis();
        insertToken("expired-1", "9999999999", "mh.mumbai", "N", now - 4_000_000L);
        insertToken("expired-2", "9999999999", "mh.mumbai", "N", now - 3_000_000L);
        insertToken("expired-3", "9999999999", "mh.mumbai", "N", now - 2_000_000L);
        insertToken("expired-4", "9999999999", "mh.mumbai", "N", now - 1_000_000L);

        assertEquals(Arrays.asList("expired-4", "expired-3"), repository.findLatestExpiredOtps("9999999999",
                "mh.mumbai", 2));
    }

    @Test
    public void findLatestExpiredOtps_withoutExpiredOtps_returnsEmpty() {
        insertToken("still-valid", "9999999999", "mh.mumbai", "N", databaseNowMillis());

        assertTrue(repository.findLatestExpiredOtps("9999999999", "mh.mumbai", 3).isEmpty());
        assertEquals(Collections.emptyList(), repository.findLatestExpiredOtps("7777777777", "mh.mumbai", 3));
    }

    @Test
    public void findLatestOtpId_returnsTheNewestTokenOfTheIdentity_whateverItsState() {
        long now = databaseNowMillis();
        insertToken("first-sent", "9999999999", "mh.mumbai", "N", now - 120_000L);
        insertToken("resent", "9999999999", "mh.mumbai", "Y", now - 60_000L);
        insertToken("other-identity", "8888888888", "mh.mumbai", "N", now);
        insertToken("other-tenant", "9999999999", "mh", "N", now);

        assertEquals(Optional.of("resent"), repository.findLatestOtpId("9999999999", "mh.mumbai"));
    }

    @Test
    public void findLatestOtpId_ranksTokensWithoutCreationMillisAsOldest() {
        // createddatenew was added to eg_token later. PostgreSQL sorts NULLs first in DESC order, hence NULLS LAST in
        // the query; H2 1.4.199 sorts them last anyway, so here this only shows such rows never count as the latest.
        long now = databaseNowMillis();
        insertToken("latest", "9999999999", "mh.mumbai", "N", now - 60_000L);
        jdbcTemplate.update("INSERT INTO eg_token (id, tenantid, tokennumber, tokenidentity, validated, ttlsecs, "
                + "createddate, createdby) VALUES ('legacy', 'mh.mumbai', 'legacy', '9999999999', 'N', 900, "
                + "CURRENT_TIMESTAMP, 0)", new HashMap<String, Object>());

        assertEquals(Optional.of("latest"), repository.findLatestOtpId("9999999999", "mh.mumbai"));
    }

    @Test
    public void otpExists_isTrueOnlyForATokenInTheTable() {
        insertToken("6f1c2a4e-1111-4b7a-9d55-0a1b2c3d4e5f", "9999999999", "mh.mumbai", "Y", databaseNowMillis());

        assertTrue(repository.otpExists("6f1c2a4e-1111-4b7a-9d55-0a1b2c3d4e5f"));
        assertFalse(repository.otpExists("6f1c2a4e-2222-4b7a-9d55-0a1b2c3d4e5f"));
    }

    @Test
    public void findLatestOtpId_withoutTokens_isEmpty() {
        assertEquals(Optional.empty(), repository.findLatestOtpId("9999999999", "mh.mumbai"));
    }

    /**
     * "Now" as the query sees it. On PostgreSQL {@code extract(epoch from now())} is the real epoch, the clock egov-otp
     * writes {@code createddatenew} with; H2 computes it from local time, so outside UTC it is off by the zone offset.
     * Tokens are dated from the database's own value so that the test checks the query's logic in any time zone.
     */
    private long databaseNowMillis() {
        return jdbcTemplate.getJdbcOperations()
                .queryForObject("SELECT extract(epoch from now()) * 1000", Number.class).longValue();
    }

    /** A token as egov-otp saves it; the id doubles as the stored OTP so the result shows which rows came back. */
    private void insertToken(String id, String identity, String tenantId, String validated, long createdMillis) {
        Map<String, Object> token = new HashMap<>();
        token.put("id", id);
        token.put("tenantId", tenantId);
        token.put("identity", identity);
        token.put("validated", validated);
        token.put("ttl", TTL_SECONDS);
        token.put("createdDate", new Timestamp(createdMillis));
        token.put("createdMillis", createdMillis);
        jdbcTemplate.update("INSERT INTO eg_token (id, tenantid, tokennumber, tokenidentity, validated, ttlsecs, "
                + "createddate, createdby, version, createddatenew) VALUES (:id, :tenantId, :id, :identity, "
                + ":validated, :ttl, :createdDate, 0, 0, :createdMillis)", token);
    }
}
