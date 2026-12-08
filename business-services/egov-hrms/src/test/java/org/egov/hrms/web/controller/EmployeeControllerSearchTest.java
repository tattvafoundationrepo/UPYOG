package org.egov.hrms.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.Collections;

import org.egov.hrms.service.EmployeeService;
import org.egov.hrms.web.contract.EmployeeResponse;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.egov.hrms.web.validator.EmployeeValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Query parameters of /employees/_search as the HRMS inbox sends them. */
@ExtendWith(MockitoExtension.class)
class EmployeeControllerSearchTest {

	private static final String BODY = "{\"RequestInfo\": {\"apiId\": \"Rainmaker\"}}";

	@Mock private EmployeeService employeeService;
	@Mock private EmployeeValidator validator;

	@InjectMocks private EmployeeController controller;

	private MockMvc mockMvc;

	@BeforeEach
	void setUp() {
		mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
		when(employeeService.search(any(), any()))
				.thenReturn(EmployeeResponse.builder().employees(new ArrayList<>()).build());
	}

	private EmployeeSearchCriteria criteriaReceived() {
		ArgumentCaptor<EmployeeSearchCriteria> criteria = ArgumentCaptor.forClass(EmployeeSearchCriteria.class);
		verify(employeeService).search(criteria.capture(), any());
		return criteria.getValue();
	}

	@Test
	void search_bindsPartialMatchWithTheOtherParameters() throws Exception {
		mockMvc.perform(post("/employees/_search?tenantId=mh.mumbai&limit=10&offset=0&sortOrder=ASC"
						+ "&codes=4191458&partialMatch=true&_=1796708131834")
						.contentType(MediaType.APPLICATION_JSON).content(BODY))
				.andExpect(status().isOk());

		EmployeeSearchCriteria criteria = criteriaReceived();
		assertEquals(Boolean.TRUE, criteria.getPartialMatch());
		assertEquals(Collections.singletonList("4191458"), criteria.getCodes());
		assertEquals("mh.mumbai", criteria.getTenantId());
		assertEquals(Integer.valueOf(10), criteria.getLimit());
	}

	@Test
	void search_withoutPartialMatch_leavesItUnset() throws Exception {
		mockMvc.perform(post("/employees/_search?tenantId=mh.mumbai&codes=4191458")
						.contentType(MediaType.APPLICATION_JSON).content(BODY))
				.andExpect(status().isOk());

		assertNull(criteriaReceived().getPartialMatch());
	}
}
