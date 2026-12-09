package org.egov.user.persistence.repository;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-only access to egov-otp's token table, {@code eg_token}, for what egov-otp's API does not tell: whether a
 * rejected OTP had expired, and which OTP was sent last. egov-otp owns the table and its schema; this class only reads
 * it, which relies on egov-user and egov-otp using the same database, as in a standard DIGIT deployment.
 */
@Repository
public class OtpTokenRepository {

    // egov-otp's own validity check (TokenRepository), negated: tokens past their time to live that were never used.
    private static final String LATEST_EXPIRED_OTPS_QUERY = "SELECT tokennumber FROM eg_token"
            + " WHERE tokenidentity = :identity AND tenantid = :tenantId AND validated = 'N'"
            + " AND ((extract(epoch from now()) * 1000 - createddatenew) / 1000)::int > ttlsecs"
            + " ORDER BY createddatenew DESC LIMIT :limit";
    // The token sent last to the identity, whatever its state. createddatenew is NULL only on tokens created before
    // egov-otp recorded it, which are older than any other; createddate breaks ties.
    private static final String LATEST_OTP_ID_QUERY = "SELECT id FROM eg_token"
            + " WHERE tokenidentity = :identity AND tenantid = :tenantId"
            + " ORDER BY createddatenew DESC NULLS LAST, createddate DESC LIMIT 1";
    private static final String OTP_COUNT_BY_ID_QUERY = "SELECT COUNT(*) FROM eg_token WHERE id = :id";

    private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;

    public OtpTokenRepository(NamedParameterJdbcTemplate namedParameterJdbcTemplate) {
        this.namedParameterJdbcTemplate = namedParameterJdbcTemplate;
    }

    /**
     * The stored OTPs of the identity's latest tokens that expired without being used, newest first, at most
     * {@code limit}: BCrypt hashes, or the OTPs themselves when egov-otp does not encrypt them.
     */
    public List<String> findLatestExpiredOtps(String identity, String tenantId, int limit) {
        Map<String, Object> params = new HashMap<>();
        params.put("identity", identity);
        params.put("tenantId", tenantId);
        params.put("limit", limit);
        return namedParameterJdbcTemplate.queryForList(LATEST_EXPIRED_OTPS_QUERY, params, String.class);
    }

    /** The id (egov-otp's {@code UUID}) of the token created last for the identity, if it has any. */
    public Optional<String> findLatestOtpId(String identity, String tenantId) {
        Map<String, Object> params = new HashMap<>();
        params.put("identity", identity);
        params.put("tenantId", tenantId);
        List<String> ids = namedParameterJdbcTemplate.queryForList(LATEST_OTP_ID_QUERY, params, String.class);
        // id is character(36): trimmed in case of padding.
        return ids.stream().findFirst().map(String::trim);
    }

    /** Whether the table holds the token with this id (egov-otp's {@code UUID}). A primary-key lookup. */
    public boolean otpExists(String id) {
        Integer count = namedParameterJdbcTemplate.queryForObject(OTP_COUNT_BY_ID_QUERY,
                Collections.singletonMap("id", id), Integer.class);
        return count != null && count > 0;
    }
}
