package org.egov.hrms.web.validator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;

import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.Role;
import org.egov.common.contract.request.User;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.egov.tracer.model.CustomException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class EmployeeValidatorSearchTest {

	@InjectMocks private EmployeeValidator validator;

	private static RequestInfo employeeRequest() {
		Role role = Role.builder().code("HRMS_ADMIN").tenantId("mh.mumbai").build();
		User userInfo = User.builder().type("EMPLOYEE").roles(Collections.singletonList(role)).build();
		return RequestInfo.builder().userInfo(userInfo).build();
	}

	private static EmployeeSearchCriteria codeSearch(String tenantId, Boolean partialMatch) {
		EmployeeSearchCriteria criteria = new EmployeeSearchCriteria();
		criteria.setTenantId(tenantId);
		criteria.setCodes(Collections.singletonList("41"));
		criteria.setPartialMatch(partialMatch);
		return criteria;
	}

	@Test
	void partialSearch_withoutTenantId_isRejected() {
		CustomException error = assertThrows(CustomException.class,
				() -> validator.validateSearchRequest(employeeRequest(), codeSearch(null, true)));

		assertTrue(error.getErrors().containsKey("ERR_HRMS_INVALID_SEARCH_PARTIAL"));
	}

	@Test
	void partialSearch_withTenantId_isAccepted() {
		assertDoesNotThrow(() -> validator.validateSearchRequest(employeeRequest(), codeSearch("mh.mumbai", true)));
	}

	@Test
	void exactSearch_withoutTenantId_isStillAccepted() {
		assertDoesNotThrow(() -> validator.validateSearchRequest(employeeRequest(), codeSearch(null, null)));
	}
}
