package org.egov.demand.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.egov.demand.model.DemandDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The GL-master lookup behind {@link DemandRepository#receivableGlFor} for lines that carry no stamped advglcode.
 *
 * <p>UAT 10-12-2026 14:21: one failed read (a 30 s connection wait) replaced the cache with an EMPTY map for ten
 * minutes, and every penalty raised in that window posted Dr and Cr on its income GL with no receivable. A failed
 * read must now keep the last good map and retry after a minute; a successful read behaves exactly as before.
 */
public class FourSeriesLookupCacheTest {

    private static final String PENALTY_GL = "140409942";
    private static final String PENALTY_4S = "431409979";

    private DemandRepository repo;
    private DataSource dataSource;
    private boolean failNext;
    private boolean emptyTable;

    @BeforeEach
    void setUp() throws Exception {
        repo = new DemandRepository();
        dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(inv -> {
            if (failNext)
                throw new SQLException("Connection is not available, request timed out after 30000ms.");
            Connection c = mock(Connection.class);
            Statement st = mock(Statement.class);
            ResultSet rs = mock(ResultSet.class);
            when(c.createStatement()).thenReturn(st);
            when(st.executeQuery(anyString())).thenReturn(rs);
            when(rs.next()).thenReturn(!emptyTable, false);
            when(rs.getString(1)).thenReturn("STALLAGE_PENALTY");
            when(rs.getString(2)).thenReturn(PENALTY_GL);
            when(rs.getString(3)).thenReturn(PENALTY_4S);
            return c;
        });
        set("jdbcTemplate", new JdbcTemplate(dataSource));
    }

    private void set(String field, Object value) throws Exception {
        Field f = DemandRepository.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(repo, value);
    }

    /** Pretend the cache was filled {@code agoMs} milliseconds ago. */
    private void age(long agoMs) throws Exception {
        set("fourSeriesByRevenueGlLoadedAt", System.currentTimeMillis() - agoMs);
    }

    private static DemandDetail penalty(String advGl) {
        Map<String, Object> add = new HashMap<>();
        add.put("glcode", PENALTY_GL);
        if (advGl != null)
            add.put("advglcode", advGl);
        return DemandDetail.builder().id("d").taxHeadMasterCode("STALLAGE_PENALTY").taxAmount(new BigDecimal("2080"))
                .collectionAmount(BigDecimal.ZERO).additionalDetails(add).build();
    }

    @Test
    void aSuccessfulReadResolvesTheReceivableAndIsCachedForTenMinutes() throws Exception {
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        age(9 * 60_000L);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(1)).getConnection();
        age(10 * 60_000L + 1);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(2)).getConnection();
    }

    @Test
    void aFailedRefreshKeepsTheLastGoodMasterInsteadOfPostingOnTheIncomeGl() throws Exception {
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        age(10 * 60_000L + 1);
        failNext = true;
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)), "the UAT 10-12 case: still the receivable");
        // Within the retry minute: no new attempt, still the kept master.
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        age(59_000L);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(2)).getConnection();
        // After a minute it tries again; still failing, still the kept master.
        age(60_000L + 1);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(3)).getConnection();
        // Recovered: a fresh read, and the normal ten-minute cache again.
        failNext = false;
        age(60_000L + 1);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(4)).getConnection();
        age(5 * 60_000L);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(4)).getConnection();
    }

    @Test
    void aFailureWithNoEarlierReadFallsBackAsBeforeButOnlyForAMinute() throws Exception {
        failNext = true;
        assertEquals(PENALTY_GL, repo.receivableGlFor(penalty(null)), "nothing known yet: own GL, as before");
        assertEquals(PENALTY_GL, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(1)).getConnection();
        failNext = false;
        age(60_000L + 1);
        assertEquals(PENALTY_4S, repo.receivableGlFor(penalty(null)), "retried after a minute, not ten");
        verify(dataSource, times(2)).getConnection();
    }

    @Test
    void aStampedLineNeverReadsTheMaster() throws Exception {
        failNext = true;
        assertEquals("431409978", repo.receivableGlFor(penalty("431409978")));
        verify(dataSource, never()).getConnection();
    }

    @Test
    void aSuccessfullyReadEmptyMasterIsCachedForTheFullTenMinutesAsBefore() throws Exception {
        emptyTable = true;
        assertEquals(PENALTY_GL, repo.receivableGlFor(penalty(null)));
        age(5 * 60_000L);
        assertEquals(PENALTY_GL, repo.receivableGlFor(penalty(null)));
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    void withNoDatabaseTheLookupIsEmptyAndNothingThrows() throws Exception {
        set("jdbcTemplate", null);
        assertEquals(PENALTY_GL, repo.receivableGlFor(penalty(null)));
        assertEquals("431409979", repo.receivableGlFor(penalty("431409979")));
    }
}
