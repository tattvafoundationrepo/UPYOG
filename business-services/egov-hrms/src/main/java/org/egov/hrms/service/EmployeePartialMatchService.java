package org.egov.hrms.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.egov.common.contract.request.RequestInfo;
import org.egov.hrms.config.PropertiesManager;
import org.egov.hrms.repository.EmployeeRepository;
import org.egov.hrms.utils.ErrorConstants;
import org.egov.hrms.utils.HRMSConstants;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.egov.hrms.web.contract.User;
import org.egov.hrms.web.contract.UserResponse;
import org.egov.tracer.model.CustomException;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * Name and phone part of the employee search with partialMatch=true. Names and mobile numbers are stored encrypted
 * by egov-user, which can only match them exactly, so the users of the employees that pass the other filters are
 * loaded from egov-user (which decrypts them) and matched here. Matched values are never logged.
 */
@Slf4j
@Service
public class EmployeePartialMatchService {

	private static final Pattern WHITESPACE = Pattern.compile("\\s+");

	private static final Pattern NON_DIGITS = Pattern.compile("\\D");

	private static final int MIN_USER_BATCH_SIZE = 1;

	private final EmployeeRepository repository;

	private final UserService userService;

	private final PropertiesManager propertiesManager;

	public EmployeePartialMatchService(EmployeeRepository repository, UserService userService,
			PropertiesManager propertiesManager) {
		this.repository = repository;
		this.userService = userService;
		this.propertiesManager = propertiesManager;
	}

	/**
	 * Drops name and phone filters that hold nothing to match (blank names, a phone without digits) so they neither
	 * filter nor empty the result, and keeps only the digits of the phone.
	 *
	 * @param criteria
	 */
	public void normaliseFilters(EmployeeSearchCriteria criteria) {
		if(criteria.getNames() != null) {
			List<String> names = criteria.getNames().stream()
					.filter(StringUtils::isNotBlank)
					.map(String::trim)
					.collect(Collectors.toList());
			criteria.setNames(names.isEmpty() ? null : names);
		}
		if(criteria.getPhone() != null) {
			String digits = NON_DIGITS.matcher(criteria.getPhone()).replaceAll("");
			criteria.setPhone(digits.isEmpty() ? null : digits);
		}
	}

	/**
	 * Finds the users of the employees matching the employee table filters of the criteria whose name contains every
	 * word of any one of the names (case ignored) and whose mobile number contains the phone digits. Expects tenantId
	 * to be set and the filters to be normalised by {@link #normaliseFilters(EmployeeSearchCriteria)}.
	 *
	 * @param criteria
	 * @param requestInfo
	 * @return matching users by uuid, which is also the employee uuid
	 * @throws CustomException ERR_HRMS_PARTIAL_SEARCH_TOO_BROAD when more employees pass the other filters than may be
	 *                         loaded
	 */
	public Map<String, User> findUsersMatchingNameOrPhone(EmployeeSearchCriteria criteria, RequestInfo requestInfo) {
		int maxEmployees = propertiesManager.getPartialSearchMaxEmployees();
		// One row more than allowed tells "exactly at the limit" apart from "over the limit".
		List<String> employeeUuids = repository.fetchEmployeeUuids(criteria, maxEmployees + 1);
		if(employeeUuids.size() > maxEmployees) {
			log.warn("Partial employee search rejected for tenantId={}: more than {} employees to check",
					criteria.getTenantId(), maxEmployees);
			throw new CustomException(ErrorConstants.HRMS_PARTIAL_SEARCH_TOO_BROAD_CODE,
					ErrorConstants.HRMS_PARTIAL_SEARCH_TOO_BROAD_MSG);
		}

		List<List<String>> nameWordGroups = nameWordGroups(criteria.getNames());
		String phoneDigits = criteria.getPhone();
		int batchSize = Math.max(MIN_USER_BATCH_SIZE, propertiesManager.getPartialSearchUserBatchSize());
		Map<String, User> matchingUsers = new LinkedHashMap<>();
		for(int from = 0; from < employeeUuids.size(); from += batchSize) {
			List<String> batch = employeeUuids.subList(from, Math.min(from + batchSize, employeeUuids.size()));
			for(User user : fetchUsers(criteria.getTenantId(), batch, requestInfo)) {
				if(nameMatches(user.getName(), nameWordGroups) && phoneMatches(user.getMobileNumber(), phoneDigits))
					matchingUsers.put(user.getUuid(), user);
			}
		}
		log.info("Partial employee search tenantId={} employeesChecked={} matched={}", criteria.getTenantId(),
				employeeUuids.size(), matchingUsers.size());
		return matchingUsers;
	}

	private List<User> fetchUsers(String tenantId, List<String> uuids, RequestInfo requestInfo) {
		Map<String, Object> userSearchCriteria = new HashMap<>();
		userSearchCriteria.put(HRMSConstants.HRMS_USER_SEARCH_CRITERA_TENANTID, tenantId);
		userSearchCriteria.put(HRMSConstants.HRMS_USER_SEARCH_CRITERA_UUID, new ArrayList<>(uuids));
		UserResponse userResponse = userService.getUser(requestInfo, userSearchCriteria);
		if(userResponse == null || userResponse.getUser() == null)
			return Collections.emptyList();
		return userResponse.getUser();
	}

	/** An empty list of groups means no name filter. */
	private static boolean nameMatches(String name, List<List<String>> nameWordGroups) {
		if(nameWordGroups.isEmpty())
			return true;
		if(name == null)
			return false;
		String lowerCaseName = name.toLowerCase(Locale.ROOT);
		return nameWordGroups.stream().anyMatch(words -> words.stream().allMatch(lowerCaseName::contains));
	}

	/** A null phone means no phone filter. */
	private static boolean phoneMatches(String mobileNumber, String phoneDigits) {
		if(phoneDigits == null)
			return true;
		return mobileNumber != null && NON_DIGITS.matcher(mobileNumber).replaceAll("").contains(phoneDigits);
	}

	private static List<List<String>> nameWordGroups(List<String> names) {
		if(CollectionUtils.isEmpty(names))
			return Collections.emptyList();
		return names.stream()
				.map(name -> Arrays.asList(WHITESPACE.split(name.trim().toLowerCase(Locale.ROOT))))
				.collect(Collectors.toList());
	}
}
