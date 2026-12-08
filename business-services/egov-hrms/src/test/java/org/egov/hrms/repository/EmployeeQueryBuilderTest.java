package org.egov.hrms.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class EmployeeQueryBuilderTest {

	private static final String TENANT = "mh.mumbai";

	private static final String PARTIAL_CODE_CLAUSE =
			"regexp_replace(lower(employee.code), '[[:space:]-]', '', 'g') LIKE ? ESCAPE '!'";

	private final EmployeeQueryBuilder queryBuilder = new EmployeeQueryBuilder();

	private static EmployeeSearchCriteria criteria(Boolean partialMatch, String... codes) {
		EmployeeSearchCriteria criteria = new EmployeeSearchCriteria();
		criteria.setTenantId(TENANT);
		criteria.setCodes(new ArrayList<>(Arrays.asList(codes)));
		criteria.setPartialMatch(partialMatch);
		return criteria;
	}

	private static String whereClause(EmployeeSearchCriteria criteria, List<Object> params) {
		StringBuilder builder = new StringBuilder();
		new EmployeeQueryBuilder().addWhereClause(criteria, builder, params);
		return builder.toString();
	}

	private static long placeholders(String query) {
		return query.chars().filter(c -> c == '?').count();
	}

	@Test
	void codes_withoutPartialMatch_keepExactCaseInsensitiveMatch() {
		List<Object> params = new ArrayList<>();

		String where = whereClause(criteria(null, "EMP-0018", "4191458"), params);

		assertEquals(" employee.tenantid = ? and lower(employee.code) IN ( ?, ?)", where);
		assertEquals(Arrays.asList(TENANT, "emp-0018", "4191458"), params);
	}

	@Test
	void codes_withPartialMatchFalse_keepExactMatch() {
		List<Object> params = new ArrayList<>();

		String where = whereClause(criteria(false, "4191458"), params);

		assertEquals(" employee.tenantid = ? and lower(employee.code) IN ( ?)", where);
		assertEquals(Arrays.asList(TENANT, "4191458"), params);
	}

	@Test
	void codes_withPartialMatch_matchAnyPartIgnoringCaseSpacesAndDashes() {
		List<Object> params = new ArrayList<>();

		String where = whereClause(criteria(true, "41", " EMP-00 18 ", "--", "41"), params);

		assertEquals(" employee.tenantid = ? and (" + PARTIAL_CODE_CLAUSE + " OR " + PARTIAL_CODE_CLAUSE + ")", where);
		assertEquals(Arrays.asList(TENANT, "%41%", "%emp0018%"), params);
	}

	@Test
	void codes_withPartialMatch_matchOneDigit() {
		List<Object> params = new ArrayList<>();

		String where = whereClause(criteria(true, "4"), params);

		assertEquals(" employee.tenantid = ? and (" + PARTIAL_CODE_CLAUSE + ")", where);
		assertEquals(Arrays.asList(TENANT, "%4%"), params);
	}

	@Test
	void codes_withPartialMatch_escapeLikeWildcards() {
		List<Object> params = new ArrayList<>();

		whereClause(criteria(true, "a%b_c!"), params);

		assertEquals("%a!%b!_c!!%", params.get(1));
	}

	@Test
	void codes_withPartialMatchAndOnlySeparators_addNoCodeFilter() {
		List<Object> params = new ArrayList<>();

		String where = whereClause(criteria(true, " ", "-"), params);

		assertEquals(" employee.tenantid = ?", where);
		assertEquals(Collections.singletonList(TENANT), params);
	}

	@Test
	void employeeSearchQuery_withPartialCodes_filtersBeforePaging() {
		ReflectionTestUtils.setField(queryBuilder, "defaultLimit", 200);
		EmployeeSearchCriteria criteria = criteria(true, "419");
		criteria.setLimit(10);
		criteria.setOffset(0);
		List<Object> params = new ArrayList<>();

		String query = queryBuilder.getEmployeeSearchQuery(criteria, params);

		assertTrue(query.contains("WHERE  employee.tenantid = ? and (" + PARTIAL_CODE_CLAUSE + ")"));
		assertTrue(query.endsWith("WHERE offset_ > 0 AND offset_ <= 10"));
		assertEquals(Arrays.asList(TENANT, "%419%"), params);
		assertEquals(params.size(), placeholders(query));
	}

	@Test
	void employeeUuidSearchQuery_usesEmployeeFiltersWithoutJoinsOrPagingAndCapsRows() {
		EmployeeSearchCriteria criteria = criteria(true, "419");
		criteria.setIsActive(true);
		criteria.setUuids(Arrays.asList("u1", "u2"));
		List<Object> params = new ArrayList<>();

		String query = queryBuilder.getEmployeeUuidSearchQuery(criteria, 20001, params);

		assertEquals("SELECT employee.uuid FROM eg_hrms_employee employee WHERE  employee.tenantid = ? and ("
				+ PARTIAL_CODE_CLAUSE + ") and employee.uuid IN ( ?, ?) and employee.active = ? LIMIT ?", query);
		assertEquals(Arrays.asList(TENANT, "%419%", "u1", "u2", true, 20001), params);
		assertFalse(query.contains("JOIN"));
	}
}
