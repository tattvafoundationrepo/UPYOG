package org.egov.hrms.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.egov.common.contract.request.RequestInfo;
import org.egov.hrms.model.Employee;
import org.egov.hrms.repository.EmployeeRepository;
import org.egov.hrms.utils.ResponseInfoFactory;
import org.egov.hrms.web.contract.EmployeeResponse;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.egov.hrms.web.contract.User;
import org.egov.hrms.web.contract.UserResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** EmployeeService#search: exact search unchanged, partialMatch=true handled by HRMS. */
@ExtendWith(MockitoExtension.class)
class EmployeeServiceSearchTest {

	private static final String TENANT = "mh.mumbai";

	@Mock private UserService userService;
	@Mock private EmployeeRepository repository;
	@Mock private ResponseInfoFactory factory;
	@Mock private EmployeePartialMatchService partialMatchService;

	@InjectMocks private EmployeeService employeeService;

	private final RequestInfo requestInfo = new RequestInfo();

	private static EmployeeSearchCriteria criteria(Boolean partialMatch) {
		EmployeeSearchCriteria criteria = new EmployeeSearchCriteria();
		criteria.setTenantId(TENANT);
		criteria.setPartialMatch(partialMatch);
		criteria.setLimit(10);
		criteria.setOffset(0);
		return criteria;
	}

	private static UserResponse users(User... users) {
		UserResponse response = new UserResponse();
		response.setUser(new ArrayList<>(Arrays.asList(users)));
		return response;
	}

	private static Employee employee(String uuid) {
		Employee employee = new Employee();
		employee.setUuid(uuid);
		return employee;
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private Map<String, Object> userSearchSent() {
		ArgumentCaptor<Map<String, Object>> userSearch = ArgumentCaptor.forClass((Class) Map.class);
		verify(userService).getUser(any(), userSearch.capture());
		return userSearch.getValue();
	}

	private EmployeeSearchCriteria criteriaSentToRepository() {
		ArgumentCaptor<EmployeeSearchCriteria> sent = ArgumentCaptor.forClass(EmployeeSearchCriteria.class);
		verify(repository).fetchEmployees(sent.capture(), any());
		return sent.getValue();
	}

	@Test
	void exactSearch_codesAndPhone_stillUseEgovUserExactSearch() {
		EmployeeSearchCriteria criteria = criteria(null);
		criteria.setCodes(Collections.singletonList("4191458"));
		criteria.setPhone("9876543210");
		User user = User.builder().uuid("a1").build();
		when(userService.getUser(any(), anyMap())).thenReturn(users(user));
		when(repository.fetchEmployees(any(), any()))
				.thenReturn(new ArrayList<>(Collections.singletonList(employee("a1"))));

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		Map<String, Object> userSearch = userSearchSent();
		assertEquals("9876543210", userSearch.get("mobileNumber"));
		assertEquals("4191458", userSearch.get("UserName"));
		EmployeeSearchCriteria sent = criteriaSentToRepository();
		assertNull(sent.getTenantId());
		assertEquals(Collections.singletonList("a1"), sent.getUuids());
		assertSame(user, response.getEmployees().get(0).getUser());
		verify(partialMatchService, never()).normaliseFilters(any());
	}

	@Test
	void exactSearch_names_stillUseEgovUserExactNameSearch() {
		EmployeeSearchCriteria criteria = criteria(false);
		criteria.setNames(Collections.singletonList("Utkarsh Singh"));
		when(userService.getUser(any(), anyMap())).thenReturn(users());

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		assertEquals("Utkarsh Singh", userSearchSent().get("name"));
		assertTrue(response.getEmployees().isEmpty());
		verify(repository, never()).fetchEmployees(any(), any());
		verify(partialMatchService, never()).findUsersMatchingNameOrPhone(any(), any());
	}

	@Test
	void partialSearch_codes_areMatchedInDatabaseWithinTheTenant() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setCodes(Collections.singletonList("41"));
		when(repository.fetchEmployees(any(), any())).thenReturn(new ArrayList<>());

		employeeService.search(criteria, requestInfo);

		verify(partialMatchService).normaliseFilters(criteria);
		verify(userService, never()).getUser(any(), anyMap());
		EmployeeSearchCriteria sent = criteriaSentToRepository();
		assertEquals(TENANT, sent.getTenantId());
		assertEquals(Collections.singletonList("41"), sent.getCodes());
		assertNull(sent.getUuids());
	}

	@Test
	void partialSearch_codesFound_attachUsersAsBefore() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setCodes(Collections.singletonList("41"));
		User user = User.builder().uuid("a1").build();
		when(repository.fetchEmployees(any(), any()))
				.thenReturn(new ArrayList<>(Collections.singletonList(employee("a1"))));
		when(userService.getUser(any(), anyMap())).thenReturn(users(user));

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		Map<String, Object> userSearch = userSearchSent();
		assertEquals(Collections.singletonList("a1"), userSearch.get("uuid"));
		assertEquals(TENANT, userSearch.get("tenantId"));
		assertSame(user, response.getEmployees().get(0).getUser());
	}

	@Test
	void partialSearch_names_restrictTheEmployeeQueryToMatchingUsers() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setNames(Collections.singletonList("utk"));
		User user = User.builder().uuid("a1").build();
		Map<String, User> matches = new LinkedHashMap<>();
		matches.put("a1", user);
		when(partialMatchService.findUsersMatchingNameOrPhone(criteria, requestInfo)).thenReturn(matches);
		when(repository.fetchEmployees(any(), any()))
				.thenReturn(new ArrayList<>(Collections.singletonList(employee("a1"))));

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		assertEquals(Collections.singletonList("a1"), criteriaSentToRepository().getUuids());
		assertSame(user, response.getEmployees().get(0).getUser());
		verify(userService, never()).getUser(any(), anyMap());
	}

	@Test
	void partialSearch_phoneWithoutMatches_returnsNoEmployees() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setPhone("4696");
		when(partialMatchService.findUsersMatchingNameOrPhone(criteria, requestInfo))
				.thenReturn(new LinkedHashMap<String, User>());

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		assertTrue(response.getEmployees().isEmpty());
		verify(repository, never()).fetchEmployees(any(), any());
	}

	@Test
	void partialSearch_roles_stillUseEgovUserButWithoutPhoneOrCodes() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setRoles(Collections.singletonList("EMPLOYEE"));
		criteria.setPhone("4696");
		criteria.setCodes(Collections.singletonList("41"));
		when(userService.getUser(any(), anyMap())).thenReturn(users(User.builder().uuid("a1").build()));
		when(partialMatchService.findUsersMatchingNameOrPhone(criteria, requestInfo))
				.thenReturn(new LinkedHashMap<String, User>());

		employeeService.search(criteria, requestInfo);

		Map<String, Object> userSearch = userSearchSent();
		assertEquals(Collections.singletonList("EMPLOYEE"), userSearch.get("roleCodes"));
		assertTrue(!userSearch.containsKey("mobileNumber") && !userSearch.containsKey("UserName"));
		verify(repository, never()).fetchEmployees(any(), any());
	}

	@Test
	void partialSearch_rolesWithoutUsers_skipsNameAndPhoneMatching() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setRoles(Collections.singletonList("EMPLOYEE"));
		criteria.setNames(Collections.singletonList("utk"));
		when(userService.getUser(any(), anyMap())).thenReturn(users());

		EmployeeResponse response = employeeService.search(criteria, requestInfo);

		assertTrue(response.getEmployees().isEmpty());
		verify(partialMatchService, never()).findUsersMatchingNameOrPhone(any(), any());
		verify(repository, never()).fetchEmployees(any(), any());
	}

	@Test
	void partialSearch_keepsOtherEmployeeFiltersAndPaging() {
		EmployeeSearchCriteria criteria = criteria(true);
		criteria.setCodes(Collections.singletonList("41"));
		criteria.setDepartments(Collections.singletonList("DEPT_25"));
		criteria.setIsActive(true);
		criteria.setOffset(20);
		when(repository.fetchEmployees(any(), any())).thenReturn(new ArrayList<>());

		employeeService.search(criteria, requestInfo);

		EmployeeSearchCriteria sent = criteriaSentToRepository();
		List<String> departments = sent.getDepartments();
		assertEquals(Collections.singletonList("DEPT_25"), departments);
		assertEquals(Boolean.TRUE, sent.getIsActive());
		assertEquals(Integer.valueOf(20), sent.getOffset());
		assertEquals(Integer.valueOf(10), sent.getLimit());
	}
}
