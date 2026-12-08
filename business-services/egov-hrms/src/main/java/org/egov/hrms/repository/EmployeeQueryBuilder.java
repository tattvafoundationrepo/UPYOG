package org.egov.hrms.repository;

import org.apache.commons.lang3.StringUtils;
import org.egov.hrms.config.PropertiesManager;
import org.egov.hrms.web.contract.EmployeeSearchCriteria;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class EmployeeQueryBuilder {

	/** Same characters as [[:space:]-] in EmployeeQueries.HRMS_NORMALISED_CODE. */
	private static final Pattern CODE_SEPARATORS = Pattern.compile("[\\s-]");
	
	@Value("${egov.hrms.default.pagination.limit}")
	private Integer defaultLimit;

	@Autowired
	private PropertiesManager properties;
	
	/**
	 * Returns query for searching employees
	 * 
	 * @param criteria
	 * @return
	 */
	public String getEmployeeSearchQuery(EmployeeSearchCriteria criteria,List <Object> preparedStmtList ) {
		StringBuilder builder = new StringBuilder(EmployeeQueries.HRMS_GET_EMPLOYEES);
		addWhereClause(criteria, builder, preparedStmtList);
		return paginationClause(criteria, builder);
	}

	/**
	 * Returns query for the uuids of employees matching the employee table filters of the criteria (no joins, no
	 * paging), at most maxRows of them.
	 */
	public String getEmployeeUuidSearchQuery(EmployeeSearchCriteria criteria, int maxRows,
			List<Object> preparedStmtList) {
		StringBuilder builder = new StringBuilder(EmployeeQueries.HRMS_GET_EMPLOYEE_UUIDS);
		addWhereClause(criteria, builder, preparedStmtList);
		builder.append(" LIMIT ?");
		preparedStmtList.add(maxRows);
		return builder.toString();
	}

	public String getEmployeeCountQuery(String tenantId, List <Object> preparedStmtList ) {
		StringBuilder builder = new StringBuilder(EmployeeQueries.HRMS_COUNT_EMP_QUERY);
		if(tenantId.equalsIgnoreCase(properties.stateLevelTenantId)){
			builder.append("LIKE ? ");
			preparedStmtList.add(tenantId+"%");
		}
		else{
			builder.append("= ? ");
			preparedStmtList.add(tenantId);
		}
		builder.append("GROUP BY active");
		return builder.toString();
	}
	
	public String getPositionSeqQuery() {
		return EmployeeQueries.HRMS_POSITION_SEQ;
	}
	
	/**
	 * Adds where clause to the query based on the requirement.
	 *  @param criteria
	 * @param builder
	 * @param preparedStmtList
	 */
	public void addWhereClause(EmployeeSearchCriteria criteria, StringBuilder builder, List<Object> preparedStmtList) {
		if(!StringUtils.isEmpty(criteria.getTenantId())) {
			builder.append(" employee.tenantid = ?");
			preparedStmtList.add(criteria.getTenantId());
		}
			else
			builder.append(" employee.tenantid NOTNULL");
		
		if(!CollectionUtils.isEmpty(criteria.getCodes()) && criteria.partialMatchRequested()){
			addPartialCodeClause(criteria.getCodes(), builder, preparedStmtList);
		}
		else if(!CollectionUtils.isEmpty(criteria.getCodes())){
			List<String> codes = criteria.getCodes().stream().map(String::toLowerCase).collect(Collectors.toList());
			builder.append(" and lower(employee.code) IN (").append(createQuery(codes)).append(")");
			addToPreparedStatement(preparedStmtList, codes);
		}
		if(!CollectionUtils.isEmpty(criteria.getIds())){
			builder.append(" and employee.id IN (").append(createQuery(criteria.getIds())).append(")");
			addToPreparedStatement(preparedStmtList, criteria.getIds());
		}
		if(!CollectionUtils.isEmpty(criteria.getUuids())){
			builder.append(" and employee.uuid IN (").append(createQuery(criteria.getUuids())).append(")");
			addToPreparedStatement(preparedStmtList, criteria.getUuids());
		}
		if(!CollectionUtils.isEmpty(criteria.getEmployeestatuses())){
			builder.append(" and employee.employeestatus IN (").append(createQuery(criteria.getEmployeestatuses())).append(")");
			addToPreparedStatement(preparedStmtList, criteria.getEmployeestatuses());
		}
		if(!CollectionUtils.isEmpty(criteria.getEmployeetypes())){
			builder.append(" and employee.employeetype IN (").append(createQuery(criteria.getEmployeetypes())).append(")");
			addToPreparedStatement(preparedStmtList, criteria.getEmployeetypes());
		}
		if(criteria.getIsActive() != null){
			builder.append(" and employee.active = ?");
			preparedStmtList.add(criteria.getIsActive());
		}
	}
	
	/**
	 * Matches employees whose code contains any of the given parts, ignoring case, whitespace and dashes on both
	 * sides. Parts that are empty once normalised are skipped; with none left no code filter is added.
	 */
	private void addPartialCodeClause(List<String> codes, StringBuilder builder, List<Object> preparedStmtList) {
		List<String> parts = codes.stream()
				.filter(Objects::nonNull)
				.map(code -> CODE_SEPARATORS.matcher(code.toLowerCase(Locale.ROOT)).replaceAll(""))
				.filter(part -> !part.isEmpty())
				.distinct()
				.collect(Collectors.toList());
		if(parts.isEmpty())
			return;
		String partClause = EmployeeQueries.HRMS_NORMALISED_CODE + " LIKE ? ESCAPE '"
				+ EmployeeQueries.HRMS_LIKE_ESCAPE + "'";
		builder.append(" and (").append(String.join(" OR ", Collections.nCopies(parts.size(), partClause))).append(")");
		parts.forEach(part -> preparedStmtList.add("%" + escapeLike(part) + "%"));
	}

	/** Makes %, _ and the escape character match literally inside a LIKE pattern. */
	private static String escapeLike(String value) {
		String escape = EmployeeQueries.HRMS_LIKE_ESCAPE;
		return value.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
	}

	public String paginationClause(EmployeeSearchCriteria criteria, StringBuilder builder) {
		String pagination = EmployeeQueries.HRMS_PAGINATION_WRAPPER;
		pagination = pagination.replace("{}", builder.toString());
		if(null != criteria.getOffset())
			pagination = pagination.replace("$offset", criteria.getOffset().toString());
		else
			pagination = pagination.replace("$offset", "0");
		
		if(null != criteria.getLimit()){
			Integer limit = criteria.getLimit() + criteria.getOffset();
			pagination = pagination.replace("$limit", limit.toString());
		}
		else
			pagination = pagination.replace("$limit", defaultLimit.toString());
		
		return pagination;
	}

	public String getAssignmentSearchQuery(EmployeeSearchCriteria criteria, List<Object> preparedStmtList) {
		StringBuilder builder = new StringBuilder(EmployeeQueries.HRMS_GET_ASSIGNMENT);
		addWhereClauseAssignment(criteria, builder, preparedStmtList);
		return builder.toString();
	}

	private void addWhereClauseAssignment(EmployeeSearchCriteria criteria, StringBuilder builder, List<Object> preparedStmtList) {
		if(!CollectionUtils.isEmpty(criteria.getDepartments())){
			builder.append(" and assignment.department IN (").append(createQuery(criteria.getDepartments())).append(")");
			addToPreparedStatement(preparedStmtList, criteria.getDepartments());
		}
		if(!CollectionUtils.isEmpty(criteria.getDesignations())){
			builder.append(" and assignment.designation IN (").append(createQuery(criteria.getDesignations())+")");
			addToPreparedStatement(preparedStmtList,criteria.getDesignations());
		}
		if(!CollectionUtils.isEmpty(criteria.getPositions())){
			builder.append(" and assignment.position IN (").append(createQuery(criteria.getPositions())+")");
			addToPreparedStatement(preparedStmtList,criteria.getPositions());
		}
		if(null != criteria.getAsOnDate()) {
			builder.append( " and case when assignment.todate is null then assignment.fromdate <= ? else assignment.fromdate <= ? and assignment.todate > ? end");
			preparedStmtList.add(criteria.getAsOnDate());
			preparedStmtList.add(criteria.getAsOnDate());
			preparedStmtList.add(criteria.getAsOnDate());
		}


	}


	private String createQuery(List<?> ids) {
		StringBuilder builder = new StringBuilder();
		int length = ids.size();
		for (int i = 0; i < length; i++) {
			builder.append(" ?");
			if (i != length - 1)
				builder.append(",");
		}
		return builder.toString();
	}

	private void addToPreparedStatement(List<Object> preparedStmtList, List<?> ids) {
		ids.forEach(id -> {
			preparedStmtList.add(id);
		});
	}

	public String getUnassignedEmployeesSearchQuery(EmployeeSearchCriteria criteria, List<Object> preparedStmtList) {
		StringBuilder builder = new StringBuilder(EmployeeQueries.HRMS_GET_UNASSIGNED_EMPLOYEES);
		addWhereClauseAssignment(criteria, builder, preparedStmtList);
		return builder.toString();
	}


}
