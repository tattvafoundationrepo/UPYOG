package org.egov.hrms.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.egov.common.contract.request.RequestInfo;
import org.egov.hrms.config.PropertiesManager;
import org.egov.hrms.repository.EmployeeRepository;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.egov.hrms.web.contract.User;
import org.egov.hrms.web.contract.UserResponse;
import org.egov.tracer.model.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class EmployeePartialMatchServiceTest {

	private static final String TENANT = "mh.mumbai";
	private static final int MAX_EMPLOYEES = 4;
	private static final int USER_BATCH_SIZE = 2;

	@Mock private EmployeeRepository repository;
	@Mock private UserService userService;
	@Mock private PropertiesManager propertiesManager;

	private final RequestInfo requestInfo = new RequestInfo();

	private EmployeePartialMatchService service;

	/** Users egov-user knows, by uuid. */
	private final Map<String, User> users = new HashMap<>();

	@BeforeEach
	void setUp() {
		service = new EmployeePartialMatchService(repository, userService, propertiesManager);
		lenient().when(propertiesManager.getPartialSearchMaxEmployees()).thenReturn(MAX_EMPLOYEES);
		lenient().when(propertiesManager.getPartialSearchUserBatchSize()).thenReturn(USER_BATCH_SIZE);
		addUser("a1", "Utkarsh Singh", "9876469612");
		addUser("a2", "Ravi Singh", "9123456780");
		addUser("a3", null, null);
		addUser("a4", "Asha Utkal", "+91 98764-69699");
		lenient().when(userService.getUser(any(), anyMap())).thenAnswer(call -> {
			Map<String, Object> userSearch = call.getArgument(1);
			@SuppressWarnings("unchecked")
			List<String> uuids = (List<String>) userSearch.get("uuid");
			List<User> found = new ArrayList<>();
			uuids.stream().filter(users::containsKey).forEach(uuid -> found.add(users.get(uuid)));
			UserResponse response = new UserResponse();
			response.setUser(found);
			return response;
		});
	}

	private void addUser(String uuid, String name, String mobileNumber) {
		users.put(uuid, User.builder().uuid(uuid).name(name).mobileNumber(mobileNumber).build());
	}

	private void employeesPassingOtherFilters(String... uuids) {
		when(repository.fetchEmployeeUuids(any(), anyInt())).thenReturn(new ArrayList<>(Arrays.asList(uuids)));
	}

	private static EmployeeSearchCriteria search(List<String> names, String phone) {
		EmployeeSearchCriteria criteria = new EmployeeSearchCriteria();
		criteria.setTenantId(TENANT);
		criteria.setPartialMatch(true);
		criteria.setNames(names);
		criteria.setPhone(phone);
		return criteria;
	}

	@Test
	void normaliseFilters_dropsBlankNamesAndKeepsPhoneDigits() {
		EmployeeSearchCriteria criteria = search(Arrays.asList(" ", "  Utk  "), "+91 98-76");

		service.normaliseFilters(criteria);

		assertEquals(Collections.singletonList("Utk"), criteria.getNames());
		assertEquals("919876", criteria.getPhone());
	}

	@Test
	void normaliseFilters_withNothingToMatch_removesNameAndPhoneFilters() {
		EmployeeSearchCriteria criteria = search(Arrays.asList(" ", ""), "abc");

		service.normaliseFilters(criteria);

		assertNull(criteria.getNames());
		assertNull(criteria.getPhone());
	}

	@Test
	void find_withNameWordsInAnyOrder_matchesIgnoringCase() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4");

		Map<String, User> matches = service.findUsersMatchingNameOrPhone(
				search(Collections.singletonList("SINGH utk"), null), requestInfo);

		assertEquals(Collections.singletonList("a1"), new ArrayList<>(matches.keySet()));
	}

	@Test
	void find_withSeveralNames_matchesAnyOfThem() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4");

		Map<String, User> matches = service.findUsersMatchingNameOrPhone(
				search(Arrays.asList("ravi", "utkal"), null), requestInfo);

		assertEquals(Arrays.asList("a2", "a4"), new ArrayList<>(matches.keySet()));
	}

	@Test
	void find_withPhoneDigits_matchesPartOfTheMobileNumber() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4");

		Map<String, User> matches = service.findUsersMatchingNameOrPhone(search(null, "4696"), requestInfo);

		assertEquals(Arrays.asList("a1", "a4"), new ArrayList<>(matches.keySet()));
	}

	@Test
	void find_withNameAndPhone_requiresBoth() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4");

		Map<String, User> matches = service.findUsersMatchingNameOrPhone(
				search(Collections.singletonList("utk"), "9699"), requestInfo);

		assertEquals(Collections.singletonList("a4"), new ArrayList<>(matches.keySet()));
	}

	@Test
	void find_loadsUsersOfTheTenantInBatchesByUuid() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4");

		service.findUsersMatchingNameOrPhone(search(Collections.singletonList("utk"), null), requestInfo);

		@SuppressWarnings({"unchecked", "rawtypes"})
		ArgumentCaptor<Map<String, Object>> userSearches = ArgumentCaptor.forClass((Class) Map.class);
		verify(userService, times(2)).getUser(eq(requestInfo), userSearches.capture());
		assertEquals(Arrays.asList("a1", "a2"), userSearches.getAllValues().get(0).get("uuid"));
		assertEquals(Arrays.asList("a3", "a4"), userSearches.getAllValues().get(1).get("uuid"));
		assertEquals(TENANT, userSearches.getAllValues().get(0).get("tenantId"));
	}

	@Test
	void find_whenUserServiceReturnsNoUserList_matchesNothing() {
		employeesPassingOtherFilters("a1");
		UserResponse failedSearch = new UserResponse();
		failedSearch.setUser(null);
		doReturn(failedSearch).when(userService).getUser(any(), anyMap());

		assertTrue(service.findUsersMatchingNameOrPhone(search(Collections.singletonList("utk"), null), requestInfo)
				.isEmpty());
	}

	@Test
	void find_whenMoreEmployeesThanMayBeLoaded_rejectsWithoutCallingUserService() {
		employeesPassingOtherFilters("a1", "a2", "a3", "a4", "a5");

		CustomException error = assertThrows(CustomException.class, () -> service.findUsersMatchingNameOrPhone(
				search(Collections.singletonList("utk"), null), requestInfo));

		assertEquals("ERR_HRMS_PARTIAL_SEARCH_TOO_BROAD", error.getCode());
		verify(repository).fetchEmployeeUuids(any(), eq(MAX_EMPLOYEES + 1));
		verify(userService, never()).getUser(any(), anyMap());
	}
}
