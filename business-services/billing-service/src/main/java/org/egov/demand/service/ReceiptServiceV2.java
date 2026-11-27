package org.egov.demand.service;

import static org.egov.demand.util.Constants.ADVANCE_TAXHEAD_JSONPATH_CODE;
import static org.egov.demand.util.Constants.MDMS_CODE_FILTER;
import static org.egov.demand.util.Constants.MODULE_NAME;
import static org.egov.demand.util.Constants.TAXHEAD_MASTERNAME;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.egov.common.contract.request.RequestInfo;
import org.egov.demand.model.AdvSettlement;
import org.egov.demand.model.AdvSettlementRequest;
import org.egov.demand.model.BillAccountDetailV2;
import org.egov.demand.model.BillDetailV2;
import org.egov.demand.model.BillV2;
import org.egov.demand.model.Demand;
import org.egov.demand.model.DemandCriteria;
import org.egov.demand.model.DemandDetail;
import org.egov.demand.model.FiDimensions;
import org.egov.demand.model.FiFlow;
import org.egov.demand.model.FiReport;
import org.egov.demand.model.FiReportType;
import org.egov.demand.model.GstAdvanceMap;
import org.egov.demand.model.PaymentBackUpdateAudit;
import org.egov.demand.model.PaymentMarketInfo;
import org.egov.demand.producer.Producer;
import org.egov.demand.repository.CollectionFiRowMerger;
import org.egov.demand.repository.DemandRepository;
import org.egov.demand.repository.RegularCollectionPlan;
import org.egov.demand.util.Constants;
import org.egov.demand.util.DishonourDate;
import org.egov.demand.util.Util;
import org.egov.demand.web.contract.BillRequestV2;
import org.egov.demand.web.contract.DemandRequest;
import org.egov.demand.web.validator.DemandValidatorV1;
import org.egov.mdms.model.MdmsCriteriaReq;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.DocumentContext;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ReceiptServiceV2 {

	@Autowired
	private DemandService demandService;

	@Autowired
	DemandValidatorV1 demandValidatorV1;

	@Autowired
	private Util util;

	@Autowired
	private DemandRepository demandRepository;
    
	 @Autowired
	 private Producer producer;

	/**
	 * Split a receipt that pays arrears AND takes an advance into two vouchers instead of
	 * booking the whole amount to the advance account. Off by default: it changes the row
	 * shape of an existing flow, so it is enabled only after UAT sign-off.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.fi.mixed.receipt.split.enabled:false}")
	private boolean mixedReceiptSplitEnabled;

	/**
	 * Split a receipt that pays a deposit AND other demands into a deposit voucher and a regular one,
	 * instead of crediting the whole receipt to Security Deposit (340100300). Off by default: with it
	 * false every receipt containing a deposit posts exactly as before.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.fi.deposit.receipt.split.enabled:false}")
	private boolean depositReceiptSplitEnabled;

	/**
	 * Decide advance-vs-regular from the payment's own advance fields rather than from an advance
	 * carry-forward head left on the licensee's demands. Off by default: with it false the flow is
	 * chosen exactly as before.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.fi.advance.flow.from.payment.enabled:false}")
	private boolean advanceFlowFromPaymentEnabled;

	/**
	 * Unwind EVERY advance the cancelled receipt paid, not just the first one found.
	 *
	 * <p>A single payment can carry a licence advance and a rental advance on separate bills. The
	 * demand search orders by taxperiodfrom, so the rental vessel — which rides on the last
	 * existing rent month — always sorted ahead of the licence vessel, which is stamped with the
	 * fiscal year being prepaid. The old {@code findFirst()} therefore reopened the rent demands
	 * and left the licence demand marked paid with its advance destroyed and its advance-settlement
	 * relief still posted.
	 *
	 * <p>Defaults on: the previous behaviour is wrong in every case where a receipt pays more than
	 * one advance, and identical where it pays one. Kept as a property only as a kill switch.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.advance.reversal.all.vessels.enabled:true}")
	private boolean reverseAllAdvanceVessels;

	/**
	 * On cancellation, unwind only the advances this receipt actually paid.
	 *
	 * <p>An advance row that has been fully drawn on stays flagged unpaid, so it rides on every later
	 * bill of its service as a line the receipt pays nothing on. Picking advances by their state
	 * (a negative collection) treated such a row as part of the cancelled receipt: cancelling or
	 * dishonouring a later licence-fee receipt reopened the fee an earlier cash advance had settled,
	 * zeroed that advance and posted its settlement reversal (UAT 29-10-2026: 5000008365 receipt
	 * 000255, 5000008377 receipt 000259). The receipt that funds an advance always records the money
	 * on that advance's bill line, so a line with an explicit zero {@code amountPaid} is left alone.
	 *
	 * <p>Defaults on. Kept as a property only as a kill switch: false restores the previous behaviour.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.advance.reversal.only.paid.vessels.enabled:true}")
	private boolean reverseOnlyPaidAdvanceVessels;

	/**
	 * One line per GL on a collection voucher (BMC 30-10-2026): a receipt paying several months posts one
	 * credit per receivable GL with the months added up, instead of one per month. Applies to receipts
	 * taken while on; their reversal mirrors them merged. The per-month parts are kept on the merged leg
	 * (demand_split), so open balances read exactly as before.
	 *
	 * <p>Needs the demand_split column (emarket-v1 docs/sql/add_fi_collection_demand_split.sql); without
	 * it nothing is merged whatever this says. Default off. Turning it off later is safe: legs already
	 * merged keep reading back through the column.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.fi.collection.merge.same.gl.enabled:false}")
	private boolean mergeSameGlCollectionLegs;

	/**
	 * The only business service whose settled demands may be published to the penalty-regeneration
	 * topic. The consumer re-drives rent calculation over the settled demand's period, so a licence
	 * settlement — whose period is a whole fiscal year — must never reach it. The licence penalty
	 * needs no message of its own: rent calculation reads licence dues from the database, and the
	 * licence demand is already back to unpaid by the time this is published.
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.advance.reversal.penalty.businessservice:TX.Emarket_Rental_Fees}")
	private String penaltyReversalBusinessService;

	/** Fallback for the above, so a blank override cannot silently stop every penalty regeneration. */
	static final String DEFAULT_PENALTY_REVERSAL_BUSINESSSERVICE = "TX.Emarket_Rental_Fees";

	/**
	 * True when a settled demand belongs to the service the penalty-regeneration consumer understands.
	 * An unknown service (the settled demand no longer exists) is NOT published: the consumer would
	 * re-drive rent calculation for a demand nothing can price.
	 */
	boolean isPublishableToPenaltyTopic(String settledBusinessService) {

		String expected = penaltyReversalBusinessService;
		if (expected == null || expected.trim().isEmpty())
			expected = DEFAULT_PENALTY_REVERSAL_BUSINESSSERVICE;

		return settledBusinessService != null && expected.trim().equalsIgnoreCase(settledBusinessService.trim());
	}


	public void updateDemandFromReceipt(BillRequestV2 billReq, Boolean isReceiptCancellation) {

		log.info("nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn");

		if (billReq == null || billReq != null && CollectionUtils.isEmpty(billReq.getBills())) {

			log.info(" no data found in payment for update : {} " + billReq);
			return;
		}

		if (isReceiptCancellation) {
			removeStaleRentalAdvanceCarryForwardDetails(billReq);
		}

		Set<String> demandIds = new HashSet<>();
		billReq.getBills().forEach(bill -> {

			bill.getBillDetails().forEach(billDetail -> {
				demandIds.add(billDetail.getDemandId());
			});
		});

		updateDemandFromBill(billReq, demandIds, isReceiptCancellation);
	}

	/**
	 * During cancellation, if the latest (highest fromPeriod) rental advance
	 * carry-forward billDetail has non-zero amount, remove all older billDetails
	 * that have the same taxhead with zero amount — they represent previously
	 * settled demands that must not be reversed by this cancellation.
	 */
	private void removeStaleRentalAdvanceCarryForwardDetails(BillRequestV2 billReq) {
		final String RENTAL_ADVANCE_CARRYFORWARD = "TX.EMARKET_RENTAL_ADVANCE_CARRYFORWARD";

		for (BillV2 bill : billReq.getBills()) {
			List<BillDetailV2> billDetails = bill.getBillDetails();
			if (billDetails == null || billDetails.size() < 2) {
				continue;
			}

			// Find all billDetails that contain the rental advance carryforward taxhead
			List<BillDetailV2> advanceCarryForwardDetails = billDetails.stream()
					.filter(bd -> bd.getBillAccountDetails() != null
							&& bd.getBillAccountDetails().stream()
							.anyMatch(bad -> RENTAL_ADVANCE_CARRYFORWARD.equals(bad.getTaxHeadCode())))
					.collect(Collectors.toList());

			if (advanceCarryForwardDetails.size() < 2) {
				continue;
			}

			// Find the latest billDetail by fromPeriod
			BillDetailV2 latestDetail = advanceCarryForwardDetails.stream()
					.max(Comparator.comparingLong(BillDetailV2::getFromPeriod))
					.orElse(null);

			if (latestDetail == null) {
				continue;
			}

			// If multiple advance billDetails share the same fromPeriod as the latest,
			// resolve by checking demand createdTime from DB — keep only the most recently created one
			Long latestFromPeriod = latestDetail.getFromPeriod();
			List<BillDetailV2> samePeriodAdvanceDetails = advanceCarryForwardDetails.stream()
					.filter(bd -> bd.getFromPeriod().equals(latestFromPeriod))
					.collect(Collectors.toList());

			if (samePeriodAdvanceDetails.size() > 1) {
				Set<String> samePeriodDemandIds = samePeriodAdvanceDetails.stream()
						.map(BillDetailV2::getDemandId)
						.collect(Collectors.toSet());
				String tenantId = bill.getTenantId();
				DemandCriteria criteria = DemandCriteria.builder()
						.tenantId(tenantId)
						.demandId(samePeriodDemandIds)
						.build();
				List<Demand> demandsFromDb = demandRepository.getDemands(criteria);

				// Pick the demand with the latest createdTime
				String latestDemandId = demandsFromDb.stream()
						.max(Comparator.comparingLong(d -> d.getAuditDetails().getCreatedTime()))
						.map(Demand::getId)
						.orElse(null);

				if (latestDemandId != null) {
					latestDetail = samePeriodAdvanceDetails.stream()
							.filter(bd -> latestDemandId.equals(bd.getDemandId()))
							.findFirst()
							.orElse(latestDetail);
				}
				log.info("Multiple advance billDetails with same fromPeriod {}. Resolved latest demandId: {}",
						latestFromPeriod, latestDetail.getDemandId());
			}

			// Check if the latest billDetail has non-zero amount
			boolean latestHasNonZeroAmount = latestDetail.getBillAccountDetails().stream()
					.anyMatch(bad -> RENTAL_ADVANCE_CARRYFORWARD.equals(bad.getTaxHeadCode())
							&& bad.getAmount().compareTo(BigDecimal.ZERO) != 0);

			if (!latestHasNonZeroAmount) {
				continue;
			}

			// Remove all older billDetails with the advance taxhead, keep only the latest
			final BillDetailV2 finalLatestDetail = latestDetail;
			billDetails.removeIf(bd -> bd != finalLatestDetail
					&& bd.getBillAccountDetails() != null
					&& bd.getBillAccountDetails().stream().anyMatch(bad ->
							RENTAL_ADVANCE_CARRYFORWARD.equals(bad.getTaxHeadCode())));

			log.info("Filtered stale rental advance carry-forward billDetails. Remaining billDetails count: {}",
					billDetails.size());
		}
	}

	/**
	 * Ids of demands that appear on these bills only as lines with an explicit zero {@code amountPaid}:
	 * the receipt paid nothing on them. A demand with any non-zero line, or any line whose
	 * {@code amountPaid} is missing, is left out, so an unknown amount keeps the previous behaviour.
	 */
	static Set<String> demandsCarriedUnpaid(List<BillV2> bills) {
		Set<String> zeroOnly = new HashSet<>();
		Set<String> paidOrUnknown = new HashSet<>();
		if (bills == null)
			return zeroOnly;
		for (BillV2 bill : bills) {
			if (bill == null || bill.getBillDetails() == null)
				continue;
			for (BillDetailV2 detail : bill.getBillDetails()) {
				if (detail == null || detail.getDemandId() == null)
					continue;
				BigDecimal paid = detail.getAmountPaid();
				if (paid != null && paid.compareTo(BigDecimal.ZERO) == 0)
					zeroOnly.add(detail.getDemandId());
				else
					paidOrUnknown.add(detail.getDemandId());
			}
		}
		zeroOnly.removeAll(paidOrUnknown);
		return zeroOnly;
	}

	/**
	 * Update the demand collection details based on the bill
	 * 
	 * @param billRequest
	 * @param demandIds
	 * @param isReceiptCancellation
	 * @return
	 */
	public void updateDemandFromBill(BillRequestV2 billRequest, Set<String> demandIds, Boolean isReceiptCancellation) {

		log.info("uuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuu");

		List<BillV2> bills = billRequest.getBills();
		String tenantId = bills.get(0).getTenantId();
		RequestInfo requestInfo = billRequest.getRequestInfo();
		Map<String, String> mapOfBillIdAndStatus = new HashMap<>();

		DemandCriteria demandCriteria = DemandCriteria.builder().demandId(demandIds).tenantId(tenantId).build();
		List<Demand> demandsToBeUpdated = demandService.getDemands(demandCriteria, requestInfo);
		Map<String, Demand> demandIdMap = demandsToBeUpdated.stream()
				.collect(Collectors.toMap(Demand::getId, Function.identity()));
		DocumentContext mdmsData = getTaxHeadMaster(tenantId, billRequest.getRequestInfo());

		for (BillV2 bill : bills) {
			String advanceTaxhead = getAdvanceTaxhead(bill.getBusinessService(), mdmsData);
			mapOfBillIdAndStatus.put(bill.getId(), bill.getStatus().toString());
			for (BillDetailV2 billDetail : bill.getBillDetails())
				updateDemandFromBillDetail(billDetail, demandIdMap.get(billDetail.getDemandId()), isReceiptCancellation,
						advanceTaxhead);
		}

		String paymentId = util.getValueFromAdditionalDetailsForKey(bills.get(0).getAdditionalDetails(),
				Constants.PAYMENT_ID_KEY);
		String currentTransactionNumber = util.getValueFromAdditionalDetailsForKey(bills.get(0).getAdditionalDetails(),
				"transactionNumber");

		// The date the money actually changed hands. A collection voucher is recognised when the
		// payment is received, not over the demand's tax period — a March demand settled in August
		// belongs in August's books. Resolved from the payment being processed; null leaves the
		// previous behaviour (the demand's tax period) untouched.
		Long collectionDate = demandRepository.getCollectionDate(paymentId, currentTransactionNumber);
		log.info("Collection date for payment {} / txn {}: {}", paymentId, currentTransactionNumber, collectionDate);

		PaymentBackUpdateAudit paymentBackUpdateAudit = PaymentBackUpdateAudit.builder()
				.isReceiptCancellation(isReceiptCancellation)
				.isBackUpdateSucces(true)
				.paymentId(paymentId)
				.build();

		DemandRequest demandRequest = DemandRequest.builder()
				.requestInfo(billRequest.getRequestInfo())
				.demands(demandsToBeUpdated)
				.build();

        List<AdvSettlement> settledDemandIds = null;

		// Demands on this receipt's bills only as lines it paid nothing on — e.g. an earlier advance,
		// already drawn on, that rides along because it is still flagged unpaid. Empty with the
		// kill switch off, so the cancellation below behaves exactly as before.
		final Set<String> carriedUnpaid = isReceiptCancellation && reverseOnlyPaidAdvanceVessels
				? demandsCarriedUnpaid(bills)
				: Collections.emptySet();
		// Demands reopened because an advance this receipt paid had settled them.
		final Set<String> reopenedBySettlement = new HashSet<>();

		/**
		 * Business service of each settled demand, captured while the demand objects are in hand so
		 * the penalty publish below can tell a rent settlement from a licence one. Deliberately not
		 * derived from the consumer code: the rent-penalty code ends in "prf", which also ends in
		 * the rent suffix "rf".
		 */
		final Map<String, String> settledDemandBusinessService = new HashMap<>();

	    if(isReceiptCancellation){
		    // Every advance vessel the receipt paid. See reverseAllAdvanceVessels for why the old
		    // findFirst() stranded the licence side of a receipt that took two advances.
		    List<String> advanceDemandIds =
                demandRequest.getDemands().stream()
                .filter(d -> d.getDemandDetails() != null)
                .filter(d->
                        d.getDemandDetails().stream()
                                .anyMatch(dd ->
                                        dd.getTaxHeadMasterCode() != null &&  
                                        dd.getTaxHeadMasterCode().contains("ADVANCE") && (dd.getTaxAmount().compareTo(BigDecimal.ZERO) > 0 
										  || dd.getCollectionAmount().compareTo(BigDecimal.ZERO) < 0)
                                )
                )
                .map(Demand::getId)
                .filter(Objects::nonNull)
                .filter(id -> !carriedUnpaid.contains(id))
                .distinct()
                .collect(Collectors.toList());

		 		// With the kill switch off, behave exactly as before: the first vessel only.
		 		if (!reverseAllAdvanceVessels && advanceDemandIds.size() > 1)
		 			advanceDemandIds = advanceDemandIds.subList(0, 1);

		 		if(!advanceDemandIds.isEmpty()){
                    // One settlement row per (advance, settled demand). A demand large enough to draw
                    // on two advances of the same service appears once per advance; keep it once so it
                    // is neither zeroed twice nor published twice.
                    Map<String, AdvSettlement> bySettledDemand = new LinkedHashMap<>();
                    for (String advanceDemandId : advanceDemandIds) {
                        List<AdvSettlement> rows = demandRepository.getSettledDemandIdsByAdvanceDemandId(advanceDemandId);
                        if (rows == null)
                            continue;
                        for (AdvSettlement row : rows)
                            if (row.getSettledDemandId() != null)
                                bySettledDemand.putIfAbsent(row.getSettledDemandId(), row);
                    }
                    settledDemandIds = new ArrayList<>(bySettledDemand.values());
                    reopenedBySettlement.addAll(bySettledDemand.keySet());
                    if(!settledDemandIds.isEmpty()){
						DemandCriteria searchCriteria = DemandCriteria.builder()
					.tenantId(tenantId)
					.demandId(new HashSet<>(bySettledDemand.keySet()))
					.build();
			         List<Demand> demandsFromSearch = demandRepository.getDemands(searchCriteria);
					 demandsFromSearch.forEach(demand -> {
					 	settledDemandBusinessService.put(demand.getId(), demand.getBusinessService());
			         	demand.getDemandDetails().forEach(demandDetail -> {
			         		if(demandDetail.getCollectionAmount().compareTo(BigDecimal.ZERO) > 0){
			         			demandDetail.setCollectionAmount(BigDecimal.ZERO);
			         		}
			         	});
			         });
			          // A demand settled by an advance is created AFTER that advance's receipt, so it
			          // cannot also be on the receipt's bills. Guarded anyway: a duplicate here would
			          // be sent through the update twice.
			          Set<String> alreadyInRequest = demandRequest.getDemands().stream()
			                  .map(Demand::getId)
			                  .filter(Objects::nonNull)
			                  .collect(Collectors.toSet());
			          demandsFromSearch.stream()
			                  .filter(d -> !alreadyInRequest.contains(d.getId()))
			                  .forEach(d -> demandRequest.getDemands().add(d));
					}	
		 		}					
		}			

	    if(isReceiptCancellation) {
		demandRequest.getDemands().forEach(d -> {
			if (d.getDemandDetails() == null)
				return;
			// An advance this receipt paid nothing on keeps its balance; one an unwound advance had
			// settled is still zeroed, as before.
			if (carriedUnpaid.contains(d.getId()) && !reopenedBySettlement.contains(d.getId()))
				return;
			d.getDemandDetails().forEach(dd -> {
				String code = dd.getTaxHeadMasterCode();
				if (code != null && code.contains("ADVANCE")) {
					dd.setTaxAmount(BigDecimal.ZERO);
					dd.setCollectionAmount(BigDecimal.ZERO);
				}
			});
		});
	  }



		demandService.updateAsync(demandRequest, paymentBackUpdateAudit);




		List<FiReport> collectionReportList = new ArrayList<>();

		if (!isReceiptCancellation) {
			
		 Demand rentDemand = demandRequest.getDemands().get(0);
			Demand d = new Demand();
			d.setConsumerCode(rentDemand.getConsumerCode());
			d.setBusinessService(rentDemand.getBusinessService());
			d.setId(rentDemand.getId());
			d.setTaxPeriodFrom(rentDemand.getTaxPeriodFrom());
			d.setTaxPeriodTo(rentDemand.getTaxPeriodTo());
			// Narrowed to the receipt being processed. A demand paid more than once (a bounced
			// cheque then cash) otherwise yields several rows in arbitrary order, and get(0)
			// would supply another receipt's total, advance JSON and payment mode.
			List<PaymentMarketInfo> infoList = demandRepository
					.getMarketEssentialInfo(demandRequest.getDemands().get(0).getId(), currentTransactionNumber);
			PaymentMarketInfo marketInfo = infoList.isEmpty() ? null : infoList.get(0);
			if (marketInfo != null) {
				d.setFund(marketInfo.getFund());
				d.setFundCenter(marketInfo.getFundCenter());
				d.setBusinessArea(marketInfo.getBusinessArea());
				d.setPaymentMode(marketInfo.getPaymentMode());
				d.setFunctionalArea(marketInfo.getFunctionalArea());
				d.setFiReceiptNo(currentTransactionNumber != null && !currentTransactionNumber.isEmpty()
						? currentTransactionNumber : marketInfo.getTransactionNumber());
				// Where the money was actually taken. Only the interim receipt (the money leg) uses it;
				// the four fields above stay the licensee's market and carry every other leg.
				d.setCollectingDimensions(resolveCollectingDimensions(marketInfo));
				log.info("additioanl market info from db" + marketInfo);
			}
			GstAdvanceMap gstAdvanceMap = marketInfo == null ? null
					: extractGstAdvanceFromAdditionalDetails(marketInfo);
			// Defensive: a malformed/empty payment JSON yields a null map. Substitute an
			// empty map so total stays 0 and no FI rows are produced, instead of NPE-ing
			// the Kafka consumer (the demand collection update has already been published).
			if (gstAdvanceMap == null)
				gstAdvanceMap = GstAdvanceMap.builder().build();

			FiFlow flow = determineFiFlow(demandRequest.getDemands(), gstAdvanceMap);
			// Every flow below books what the receipt APPLIED to dues. The paise a cash receipt was
			// rounded up by are added afterwards, once per receipt, by addCoinNote.
			BigDecimal coinNote = verifiedCoinNote(gstAdvanceMap, bills);
			BigDecimal total = nz(gstAdvanceMap.getTotalAmountPaid()).subtract(coinNote);
			BigDecimal cgst = flow == FiFlow.GST_REGULAR
					? sumDetails(demandRequest.getDemands(), "CGST")
					: nz(gstAdvanceMap.getCgstAmount());
			BigDecimal sgst = flow == FiFlow.GST_REGULAR
					? sumDetails(demandRequest.getDemands(), "SGST")
					: nz(gstAdvanceMap.getSgstAmount());
			log.info("Collection FI flow={} total={} coinNote={} cgst={} sgst={}", flow, total, coinNote, cgst, sgst);

			// BMC 24-Sep-2026 entries: the regular credit goes on the receivable accounts each paid
			// demand actually debited. Inactive (today's single line) unless a paid demand carries a
			// per-head balance or is a dishonour charge recognised at collection.
			// A deposit voucher has no receivable leg to place, so it is not even looked up.
			// A receipt that pays a deposit together with other demands (a transfer's licence fee +
			// deposit + transfer fee, a permission's premium + deposit) is split: only the deposit
			// goes to Security Deposit, the rest clears its receivables like any regular receipt.
			List<FiReport> report = flow == FiFlow.DEPOSIT && depositReceiptSplitEnabled
					? buildDepositSplitRows(d, demandRequest.getDemands(), bills, demandIdMap, total, gstAdvanceMap,
							collectionDate)
					: null;

			if (report == null) {
				RegularCollectionPlan regularPlan = flow == FiFlow.DEPOSIT ? null : regularCollectionPlan(bills, demandIdMap);
				report = buildCollectionRows(d, flow, total, cgst, sgst, gstAdvanceMap, false, collectionDate,
						regularPlan);
			}
			demandRepository.addCoinNote(report, d, coinNote, false, collectionDate);

			// Label only; the accounting rows are unaffected. Every collection — advance or
			// regular — is a market collection. The advance is identified downstream by its
			// GL codes, not by the report type.
			report.forEach(r -> r.setReportType(FiReportType.UPMKT_COLL));

			// Last, so the money leg already carries any Coin Note and every leg its final values.
			if (mergeSameGlCollectionLegs && demandRepository.hasDemandSplitColumn())
				report = CollectionFiRowMerger.merge(report, demandRepository::isMoneyLeg);

			collectionReportList.addAll(report);
			demandRepository.batchInsertCollectionFiReports(collectionReportList);
		} else {


			log.info("Receipt is cancelled , so generating collection FI report");
			Demand rentDemand = demandRequest.getDemands().get(0);
		
			Demand d = new Demand();
			d.setConsumerCode(rentDemand.getConsumerCode());
			d.setBusinessService(rentDemand.getBusinessService());
			d.setId(rentDemand.getId());
			d.setTaxPeriodFrom(rentDemand.getTaxPeriodFrom());
			d.setTaxPeriodTo(rentDemand.getTaxPeriodTo());
			// Narrowed to the receipt being cancelled, so the reversal gives back what that
			// receipt posted rather than another payment's figures.
			List<PaymentMarketInfo> infoList = demandRepository
					.getMarketEssentialInfo(demandRequest.getDemands().get(0).getId(), currentTransactionNumber);
			PaymentMarketInfo marketInfo = infoList.isEmpty() ? null : infoList.get(0);
			if (marketInfo != null) {
				d.setFund(marketInfo.getFund());
				d.setFundCenter(marketInfo.getFundCenter());
				d.setBusinessArea(marketInfo.getBusinessArea());
				d.setPaymentMode(marketInfo.getPaymentMode());
				d.setFunctionalArea(marketInfo.getFunctionalArea());
				d.setFiReceiptNo(currentTransactionNumber != null && !currentTransactionNumber.isEmpty()
						? currentTransactionNumber : marketInfo.getTransactionNumber());
				// Read back from the POSTED document, PER LEG, and given back as booked, the interim
				// receipt included. SAP nets each account per business area and fund centre, so a
				// reversal carrying different values from its original never clears. A receipt posted
				// under the old values is corrected by fix_interim_receipt_dimensions.sql, which
				// re-states the collection and its reversal together.
				//
				// Unconditional, because the backlog this protects exists whether or not the flag is
				// on now.
				d.setPostedLegDimensions(demandRepository.getPostedCollectionDimensions(
						d.getFiReceiptNo(), d.getConsumerCode()));
				// The interim-receipt rule for this payment, resolved from the PAYMENT being cancelled
				// (its own collecting ward), not from whoever is cancelling it. Used only when the
				// money leg has nothing complete to give back: no FI rows at all, or a posted row
				// missing a value other than its business area.
				d.setCollectingDimensions(resolveCollectingDimensions(marketInfo));
				log.info("additioanl from dbbbbbbbbbbbbbbbbbbbbbbbbb" + marketInfo);
			}
			GstAdvanceMap gstAdvanceMap = marketInfo == null ? null
					: extractGstAdvanceFromAdditionalDetails(marketInfo);
			// Defensive: a malformed/empty payment JSON yields a null map. Substitute an
			// empty map so total stays 0 and no FI rows are produced, instead of NPE-ing
			// the Kafka consumer (the demand collection update has already been published).
			if (gstAdvanceMap == null)
				gstAdvanceMap = GstAdvanceMap.builder().build();

			FiFlow flow = determineFiFlow(demandRequest.getDemands(), gstAdvanceMap);
			// Same split as the forward path: the flows reverse what was applied, the coin is given back
			// separately (only when the reversal is rebuilt; a mirrored one already carries it).
			BigDecimal coinNote = verifiedCoinNote(gstAdvanceMap, bills);
			BigDecimal total = nz(gstAdvanceMap.getTotalAmountPaid()).subtract(coinNote);
			BigDecimal cgst = flow == FiFlow.GST_REGULAR
					? sumDetails(demandRequest.getDemands(), "CGST")
					: nz(gstAdvanceMap.getCgstAmount());
			BigDecimal sgst = flow == FiFlow.GST_REGULAR
					? sumDetails(demandRequest.getDemands(), "SGST")
					: nz(gstAdvanceMap.getSgstAmount());
			// Give back exactly what was posted, not what today's rules would recompute.
			// Advance GST was previously booked for one month whatever the advance covered;
			// recomputing here would reverse months x that figure for every receipt taken
			// before the fix and drive the advance GL deeply negative. Reading the receipt's
			// own posted rows makes pre-fix and post-fix receipts both reverse correctly.
			Map<String, BigDecimal> postedAdvanceGst = demandRepository.getPostedAdvanceGst(d.getFiReceiptNo(), d.getConsumerCode());
			if (postedAdvanceGst.containsKey("439300200"))
				cgst = nz(postedAdvanceGst.get("439300200"));
			if (postedAdvanceGst.containsKey("439300201"))
				sgst = nz(postedAdvanceGst.get("439300201"));

			// Same principle applied to the flow itself. Whether a receipt is an advance is decided
			// behind a property, so a receipt taken under one setting must not be reversed under
			// another — that would debit the advance account for a receipt that credited the
			// receivable, or vice versa, leaving both GLs wrong by the whole receipt while the
			// voucher still balanced. Null means the posted document says neither (a deposit, or
			// no document), and the computed flow stands. Deposits never match either GL.
			ReversalPosting asPosted = reversalAsPosted(flow, cgst, sgst, postedAdvanceGst,
					d.getFiReceiptNo(), demandRequest.getDemands());
			flow = asPosted.flow;
			cgst = asPosted.cgst;
			sgst = asPosted.sgst;

			log.info("Reversal FI flow={} total={} cgst={} sgst={} (postedAdvanceGst={})",
					flow, total, cgst, sgst, postedAdvanceGst);

			// A dishonour reversal is dated the bank return date the clerk entered (carried over by
			// BillingServiceConsumer); a plain cancellation, or a dishonour without one, keeps the
			// collection date as before.
			Long dishonourDate = DishonourDate.fromAdditionalDetails(bills.get(0).getAdditionalDetails());
			Long reversalDate = dishonourDate != null ? dishonourDate : collectionDate;
			log.info("Reversal FI date for payment {}: {} (dishonour date {})", paymentId, reversalDate, dishonourDate);

			List<FiReport> report = mirroredReversal(d, dishonourDate);
			if (report.isEmpty()) {
				report = buildCollectionRows(d, flow, total, cgst, sgst, gstAdvanceMap, true, reversalDate, null);
				demandRepository.addCoinNote(report, d, coinNote, true, reversalDate);
			} else
				log.info("Reversal of receipt {} mirrors its {} posted legs", d.getFiReceiptNo(), report.size());

			// Label only (accounting rows unchanged): receipt cancellation -> collection reversal.
			report.forEach(r -> r.setReportType(FiReportType.UPMKT_COLREV));

			collectionReportList.addAll(report);

			demandRepository.batchInsertCollectionFiReports(collectionReportList);

			// Cancelling an advance also unwinds every demand-side GST net-off that drew on it.
			// The collection reversal above credits the whole GST advance back; without these
			// compensating rows the releases already posted on the settled demands would leave
			// the advance GL negative and GST payable understated by 63.90 x N. The rows are
			// mirrored from what was actually posted (not recomputed), and a demand with no
			// netting legs contributes nothing — so a cancellation with nothing to undo is
			// byte-identical to today.
			if (settledDemandIds != null && !settledDemandIds.isEmpty()) {
				List<FiReport> nettingReversals = new ArrayList<>();
				for (AdvSettlement settled : settledDemandIds) {
					// null doc date: each reversal leg keeps the date of the leg it mirrors, so the
					// original net-off and its reversal always land in the same GST return window.
					// Stamping the cancelled demand's taxPeriodFrom would split the pair whenever
					// the original was clamped forward to the advance receipt date.
					nettingReversals.addAll(demandRepository.buildGstNettingReversalFiReports(
							settled.getSettledDemandId(), null));
					// Put the re-opened demand's dues back on the receivable and give the
					// advance liability back — the collection reversal only unwinds the
					// receipt side, leaving the demand-side split standing.
					nettingReversals.addAll(demandRepository.buildAdvanceSettlementReversalFiReports(
							settled.getSettledDemandId()));
					// And unwind the per-tax-head 4-Series pair. Cancelling the receipt is the
					// OTHER route by which a demand-against-advance comes undone — emarket-v1's
					// DemandReversalService covers cancelling the demand itself — and neither can
					// assume the other has run. Without this a bounced advance cheque returns the
					// dues to the receivable while the 4-Series account stays debited and the
					// revenue stays credited twice. Empty when the demand carried no pair.
					nettingReversals.addAll(demandRepository.buildFourSeriesReversalFiReports(
							settled.getSettledDemandId()));
				}
				if (!nettingReversals.isEmpty()) {
					demandRepository.batchInsertDemandFiReports(nettingReversals);
					log.info("Reversed {} GST netting rows across {} settled demands",
							nettingReversals.size(), settledDemandIds.size());
				}
			}

			if (isReceiptCancellation && settledDemandIds != null && !settledDemandIds.isEmpty()) {
		    log.info("Publishing settled demand ids to create penalty demands on payment reversal"+ settledDemandIds.toString());
			for(AdvSettlement settledDemandId : settledDemandIds){
			   // Rent settlements only. The consumer re-drives rent calculation over the settled
			   // demand's period; a licence settlement carries a whole fiscal year, which would
			   // price a twelve-month "month". The licence penalty needs no message — rent
			   // calculation reads licence dues from the database, and the demand update above has
			   // already committed the licence demand back to unpaid.
			   String settledBusinessService = settledDemandBusinessService.get(settledDemandId.getSettledDemandId());
			   if (!isPublishableToPenaltyTopic(settledBusinessService)) {
				   log.info("Skipping penalty publish for settled demand {} on business service {}",
						   settledDemandId.getSettledDemandId(), settledBusinessService);
				   continue;
			   }
	 		   settledDemandId.setRequestInfo(billRequest.getRequestInfo());
			   log.info("Publishing settled demand ids to create penalty demands on payment reversal"+ settledDemandIds.toString());
		        producer.push("create-penalty-demand-onpayment-reversal", settledDemandId);
			}
        }

		}

	}

	public GstAdvanceMap extractGstAdvanceFromAdditionalDetails(PaymentMarketInfo info) {

		Object raw = info.getAdditionalDetails();

		JsonNode root;

		try {
			ObjectMapper mapper = new ObjectMapper();

			if (raw instanceof String) {
				// Case 1: Proper JSON string
				root = mapper.readTree((String) raw);

			} else if (raw instanceof Map) {
				// Case 2: Already deserialized (LinkedHashMap etc.)
				root = mapper.valueToTree(raw);

			} else {
				return null; // Unsupported type
			}

			JsonNode paymentInfo = root.path("paymentInfo");

			BigDecimal cgstAmount = null, sgstAmount = null, collectionAmount = null;
			String cgstGl = null, sgstGl = null, collectionGl = null;
			BigDecimal rentalAdvancePaid = null;
			BigDecimal licenseAdvancePaid = null;

			// ---- CGST ----
			JsonNode acgst = paymentInfo.path("advance_CGST");
			if (acgst.has("amount"))
				cgstAmount = acgst.get("amount").decimalValue();
			if (acgst.has("glcode"))
				cgstGl = acgst.get("glcode").asText();

			// ---- SGST ----
			JsonNode asgst = paymentInfo.path("advance_SGST");
			if (asgst.has("amount"))
				sgstAmount = asgst.get("amount").decimalValue();
			if (asgst.has("glcode"))
				sgstGl = asgst.get("glcode").asText();

			// ---- COLLECTION only if both GST exist ----

			JsonNode coll = paymentInfo.path("collection");
			if (coll.has("amount"))
				collectionAmount = coll.get("amount").decimalValue();
			if (coll.has("glcode"))
				collectionGl = coll.get("glcode").asText();

			// ---- rentalAdvancePaid (ROOT LEVEL) ----
			if (root.has("rentalAdvancePaid") && !root.get("rentalAdvancePaid").isNull()) {
				rentalAdvancePaid = root.get("rentalAdvancePaid").decimalValue();
			}

			// ---- licenseAdvancePaid (ROOT LEVEL) ----
			if (root.has("licenseAdvancePaid") && !root.get("licenseAdvancePaid").isNull()) {
				licenseAdvancePaid = root.get("licenseAdvancePaid").decimalValue();
			}

			// ---- advance GST amounts (ROOT LEVEL advanceRentalHeads map) ----
			// The paymentInfo.advance_CGST/advance_SGST nodes carry only a glcode (no amount),
			// so the actual advance GST amounts are sourced from advanceRentalHeads.
			//
			// advanceRentalHeads is a PER-MONTH map (RentService.getrentalFeeForAdvance builds
			// it from one month's rent and multiplies only the cash total by the month count).
			// The GST must be scaled the same way, or a 12-month advance credits the full cash
			// to Advance while paying Government one month's tax — the advance-GST asset can
			// then never absorb the twelve monthly releases. The receipt PDF already multiplies.
			JsonNode advanceRentalHeads = root.path("advanceRentalHeads");
			if (advanceRentalHeads.isObject()) {
				BigDecimal months = advanceMonthCount(root);
				if (advanceRentalHeads.hasNonNull("CGST"))
					cgstAmount = advanceRentalHeads.get("CGST").decimalValue().multiply(months);
				if (advanceRentalHeads.hasNonNull("SGST"))
					sgstAmount = advanceRentalHeads.get("SGST").decimalValue().multiply(months);
			}

			// Amount actually collected. Prefer totalAmountPaid (the cash received);
			// fall back to totalDue to preserve the prior behaviour when
			// totalAmountPaid is not populated on the payment record.
			BigDecimal paidAmount = isPositive(info.getTotalAmountPaid())
					? info.getTotalAmountPaid()
					: info.getTotalDue();

			// ---- coinNoteAdjustment (ROOT LEVEL) ----
			// Written by emarket-v1 on a cash receipt rounded up to the rupee. Anything outside
			// (0, 1) is not a coin rounding and is ignored, so a malformed value cannot move money.
			BigDecimal coinNote = null;
			if (root.hasNonNull("coinNoteAdjustment") && root.get("coinNoteAdjustment").isNumber()) {
				BigDecimal c = root.get("coinNoteAdjustment").decimalValue();
				if (c.signum() > 0 && c.compareTo(BigDecimal.ONE) < 0)
					coinNote = c;
			}

			log.info("rentalAdvancePaiddddddddddd" + rentalAdvancePaid);
			return GstAdvanceMap.builder()
					.cgstAmount(cgstAmount)
					.cgstGlCode(cgstGl)
					.sgstAmount(sgstAmount)
					.sgstGlCode(sgstGl)
					.collectionAmount(paidAmount)
					.collectionGlCode(collectionGl)
					.totalAmountPaid(paidAmount)
					.rentalAdvancePaid(rentalAdvancePaid)
					.licenseAdvancePaid(licenseAdvancePaid)
					.coinNoteAdjustment(coinNote)
					.build();

		} catch (Exception e) {
			e.printStackTrace();
			return null;
		}
	}

	/**
	 * Collection FI rows for one receipt, splitting a mixed receipt when enabled.
	 *
	 * <p>A mixed receipt pays existing dues AND takes an advance in one payment. The single
	 * flow returned by {@link #determineFiFlow} books the whole amount to the advance
	 * account, including the arrears portion that should clear the receivable. When the flag
	 * is on and both parts are non-zero, the receipt is emitted as two vouchers: the regular
	 * legs for the dues portion and the advance legs for the advance portion. In every other
	 * case — flag off, pure advance, pure regular, deposit — this delegates unchanged.
	 */
	private List<FiReport> buildCollectionRows(Demand d, FiFlow flow, BigDecimal total,
			BigDecimal cgst, BigDecimal sgst, GstAdvanceMap m, boolean reversal, Long collectionDate,
			RegularCollectionPlan regularPlan) {

		boolean advanceFlow = flow == FiFlow.NON_GST_ADVANCE || flow == FiFlow.GST_ADVANCE;
		BigDecimal advancePart = nz(m.getRentalAdvancePaid()).add(nz(m.getLicenseAdvancePaid()));
		BigDecimal regularPart = total.subtract(advancePart);

		boolean mixed = advanceFlow
				&& isPositive(advancePart)
				&& isPositive(regularPart);

		// A cancellation gives back exactly what was posted, so it follows the ORIGINAL
		// document rather than today's property. The split is behind a flag, and a receipt
		// taken before it was switched on — or after it was switched back off — would
		// otherwise be reversed under rules it was never booked under, leaving the advance
		// account and the receivable each wrong by the arrears portion.
		boolean split = mixed && (reversal
				? demandRepository.wasCollectionSplit(d.getFiReceiptNo())
				: mixedReceiptSplitEnabled);

		if (!split)
			return demandRepository.buildCollectionFiReports(d, flow, total, cgst, sgst, reversal, collectionDate,
					regularPlan);

		log.info("Mixed receipt for consumer {}: advance={} regular={}; splitting vouchers",
				d.getConsumerCode(), advancePart, regularPart);

		// Advance GST belongs entirely to the advance voucher (it was computed on the advance
		// months); the regular portion clears already-demanded dues whose GST was recognised
		// at demand time, so its voucher carries no GST legs of its own.
		FiFlow advanceOnly = flow;
		List<FiReport> rows = new ArrayList<>(
				demandRepository.buildCollectionFiReports(d, advanceOnly, advancePart, cgst, sgst, reversal, collectionDate));
		rows.addAll(
				demandRepository.buildCollectionFiReports(d, FiFlow.NON_GST_REGULAR, regularPart,
						BigDecimal.ZERO, BigDecimal.ZERO, reversal, collectionDate, regularPlan));
		return rows;
	}

	/**
	 * What this receipt paid, per demand and per demand line, read from the apportioned bills it
	 * carries (bill order is kept, so credits are placed in the order the bill lists the demands).
	 * A bill detail's amountPaid is used when present, otherwise the sum of its lines' adjusted
	 * amounts. Never fails the receipt: any problem yields an inactive plan, i.e. today's voucher.
	 */
	RegularCollectionPlan regularCollectionPlan(List<BillV2> bills, Map<String, Demand> demandsById) {
		return regularCollectionPlan(bills, demandsById, Collections.emptySet());
	}

	/** As above, leaving out the demands in {@code excludedDemandIds} (the deposit of a split receipt). */
	RegularCollectionPlan regularCollectionPlan(List<BillV2> bills, Map<String, Demand> demandsById,
			Set<String> excludedDemandIds) {
		Map<String, BigDecimal> paidByDemand = new LinkedHashMap<>();
		Map<String, BigDecimal> paidByDetail = new HashMap<>();
		try {
			for (BillV2 bill : bills) {
				if (bill.getBillDetails() == null)
					continue;
				for (BillDetailV2 bd : bill.getBillDetails()) {
					if (bd.getDemandId() == null || excludedDemandIds.contains(bd.getDemandId()))
						continue;
					BigDecimal lines = BigDecimal.ZERO;
					if (bd.getBillAccountDetails() != null) {
						for (BillAccountDetailV2 bad : bd.getBillAccountDetails()) {
							BigDecimal adj = nz(bad.getAdjustedAmount());
							lines = lines.add(adj);
							if (bad.getDemandDetailId() != null)
								paidByDetail.merge(bad.getDemandDetailId(), adj, BigDecimal::add);
						}
					}
					BigDecimal paid = bd.getAmountPaid() != null ? bd.getAmountPaid() : lines;
					paidByDemand.merge(bd.getDemandId(), paid, BigDecimal::add);
				}
			}
			return demandRepository.regularCollectionPlan(paidByDemand, paidByDetail, demandsById);
		} catch (RuntimeException e) {
			log.error("Could not build the per-head collection plan; posting the single receivable line", e);
			return null;
		}
	}

	/**
	 * Collection rows for a receipt that pays a deposit together with other demands: a deposit voucher
	 * for what the deposit demands received (Cr 340100300, referenced to the deposit demand) and, for
	 * the rest, the voucher the other demands would get on their own (regular, per-head or advance).
	 *
	 * <p>Before this, {@link #determineFiFlow} made the whole receipt a deposit, so a transfer's licence
	 * fee and transfer fee (MARKET/26-27/000126, Rs 1,900) and a permission's premium and debris
	 * (MARKET/26-27/000136, Rs 15,200) were credited to Security Deposit and their receivables, debited
	 * when the demands were raised, never cleared.
	 *
	 * @return null when the receipt is not mixed (nothing but deposit, or the bills do not show what
	 *         the deposit received); the caller then posts it as before
	 */
	List<FiReport> buildDepositSplitRows(Demand d, List<Demand> demands, List<BillV2> bills,
			Map<String, Demand> demandsById, BigDecimal total, GstAdvanceMap m, Long collectionDate) {

		List<Demand> deposits = new ArrayList<>();
		List<Demand> others = new ArrayList<>();
		for (Demand demand : demands)
			(isDepositDemand(demand) ? deposits : others).add(demand);
		if (deposits.isEmpty() || others.isEmpty())
			return null;

		Set<String> depositIds = deposits.stream().map(Demand::getId).collect(Collectors.toSet());
		BigDecimal depositPart = BigDecimal.ZERO;
		for (BillV2 bill : bills) {
			if (bill.getBillDetails() == null)
				continue;
			for (BillDetailV2 bd : bill.getBillDetails()) {
				if (bd.getDemandId() == null || !depositIds.contains(bd.getDemandId()))
					continue;
				// As regularCollectionPlan reads a bill detail: amountPaid, else its lines' adjusted amounts.
				BigDecimal paid = bd.getAmountPaid();
				if (paid == null && bd.getBillAccountDetails() != null) {
					paid = BigDecimal.ZERO;
					for (BillAccountDetailV2 bad : bd.getBillAccountDetails())
						paid = paid.add(nz(bad.getAdjustedAmount()));
				}
				depositPart = depositPart.add(nz(paid));
			}
		}
		BigDecimal rest = total.subtract(depositPart);
		if (!isPositive(depositPart) || !isPositive(rest)) {
			log.warn("Receipt {} pays a deposit with other demands but the split could not be made "
					+ "(deposit paid {}, total {}); posting it whole as a deposit", d.getFiReceiptNo(), depositPart, total);
			return null;
		}

		FiFlow restFlow = determineFiFlow(others, m);
		BigDecimal cgst = restFlow == FiFlow.GST_REGULAR ? sumDetails(others, "CGST") : nz(m.getCgstAmount());
		BigDecimal sgst = restFlow == FiFlow.GST_REGULAR ? sumDetails(others, "SGST") : nz(m.getSgstAmount());
		log.info("Deposit receipt {} split: deposit={} rest={} as {}", d.getFiReceiptNo(), depositPart, rest, restFlow);

		List<FiReport> rows = new ArrayList<>(demandRepository.buildCollectionFiReports(referencedTo(d, deposits.get(0)),
				FiFlow.DEPOSIT, depositPart, BigDecimal.ZERO, BigDecimal.ZERO, false, collectionDate));
		// The per-head plan for the non-deposit part, built for every flow except DEPOSIT, exactly as a receipt with
		// no deposit builds it (handleCollection: flow == DEPOSIT ? null : regularCollectionPlan(...)). It used to be
		// built only for the two REGULAR flows, so a receipt paying dues + deposit + a rent advance (an ADVANCE flow)
		// credited the whole dues part to the control receivable 431409936 instead of the per-head receivables the
		// demands debited (UAT run 6, MARKET/26-27/000557: Cr 431409936 10695.38). buildCollectionRows applies the plan
		// to the regular (dues) half only, so the advance half is unchanged.
		RegularCollectionPlan plan = restFlow == FiFlow.DEPOSIT ? null
				: regularCollectionPlan(bills, demandsById, depositIds);
		rows.addAll(buildCollectionRows(referencedTo(d, others.get(0)), restFlow, rest, cgst, sgst, m, false,
				collectionDate, plan));
		return rows;
	}

	/**
	 * The reversal of a receipt whose forward document must be given back exactly as posted, or empty when
	 * the caller should rebuild it from the flow as before.
	 * <ul>
	 * <li>Per-head credits (BMC 24-Sep-2026, "Cheque Reversal Entry"): mirrored leg for leg.</li>
	 * <li>A split deposit receipt (it credits Security Deposit AND another account): mirrored leg for leg.</li>
	 * </ul>
	 * Decided by the POSTED document only, deliberately without the receipt's flow: by the time a cancellation
	 * gets here {@link #reversalAsPosted} has turned a split receipt's DEPOSIT flow into the regular or advance
	 * flow of its other half, so a flow test would never see the split (and rebuilt the whole receipt onto the
	 * receivable, leaving the deposit on 340100300 for ever).
	 */
	List<FiReport> mirroredReversal(Demand d, Long dishonourDate) {
		List<FiReport> report = demandRepository.mirrorPerHeadCollection(d.getFiReceiptNo(), d.getConsumerCode(),
				dishonourDate);
		if (report.isEmpty())
			report = demandRepository.mirrorSplitDepositCollection(d.getFiReceiptNo(), d.getConsumerCode(),
					dishonourDate);
		return report;
	}

	/** The receipt's voucher header (dimensions, receipt no., payment mode) referenced to another demand. */
	private static Demand referencedTo(Demand receipt, Demand target) {
		Demand r = new Demand();
		r.setConsumerCode(target.getConsumerCode());
		r.setBusinessService(target.getBusinessService());
		r.setId(target.getId());
		r.setTaxPeriodFrom(target.getTaxPeriodFrom());
		r.setTaxPeriodTo(target.getTaxPeriodTo());
		r.setFund(receipt.getFund());
		r.setFundCenter(receipt.getFundCenter());
		r.setBusinessArea(receipt.getBusinessArea());
		r.setFunctionalArea(receipt.getFunctionalArea());
		r.setPaymentMode(receipt.getPaymentMode());
		r.setFiReceiptNo(receipt.getFiReceiptNo());
		r.setCollectingDimensions(receipt.getCollectingDimensions());
		return r;
	}

	private static boolean isDepositDemand(Demand d) {
		return "TX.Emarket_Deposit_Fees".equalsIgnoreCase(d.getBusinessService())
				|| (d.getDemandDetails() != null && d.getDemandDetails().stream()
						.anyMatch(dd -> "DEPOSIT".equalsIgnoreCase(dd.getTaxHeadMasterCode())));
	}

	/**
	 * Post the interim receipt (the money leg of a collection voucher) on BMC's interim-receipt
	 * dimensions: Business Area = the CFC ward where the money was taken, Fund Centre = that
	 * business area + 130000, Functional Area = 00301000000. Every other leg keeps the market the
	 * licensee's stall sits in.
	 *
	 * <p>OFF by code default; application.properties ships it true. With it off, the collection
	 * keeps the market on every leg. A reversal gives back exactly what was posted either way. The
	 * flag only decides what a reversal with nothing complete to give back falls back to.
	 *
	 * <p>A document whose legs carry two business areas is what BMC's own SAP collection upload
	 * already contains (NeedClarification.xlsx: the cheque leg at the CFC's 4090, the receivable
	 * legs at the property's 4100).
	 */
	@org.springframework.beans.factory.annotation.Value("${emarket.fi.collection.cfc.dimensions.enabled:false}")
	private boolean collectionCfcDimensionsEnabled = false;

	/**
	 * Number of dot-separated segments a ward tenant has: {@code mh.mumbai.zone1.warda}. The city
	 * tenant has two and a zone three, so anything shallower cannot identify a CFC.
	 */
	private static final int WARD_TENANT_DEPTH = 4;

	/**
	 * The interim-receipt dimensions for this receipt, or null when the rule is switched off.
	 *
	 * <p>The business area is the collecting CFC's ward, and it is taken ONLY from
	 * {@code collectingWardTenant} in the payment's additionalDetails. emarket-v1 writes that key
	 * from the collector's own role grants, and only when the collector holds a ward-level CFC grant.
	 * {@code egcl_payment.tenantid} is deliberately not used. It is whatever the browser sent, and
	 * SUPERUSER receipts MARKET/26-27/000029, 031 and 032 carried ward C there although emarket-v1
	 * had withheld the ward.
	 *
	 * <p>BMC: when there is no ward, the ward has no business area, or a superuser took the
	 * collection, the business area is the licensee's MARKET's ward business area. That also covers
	 * an online or citizen payment and a bulk collection. The fund centre and functional area still
	 * follow the rule, because they are fixed for every interim receipt.
	 */
	private FiDimensions resolveCollectingDimensions(PaymentMarketInfo marketInfo) {

		if (!collectionCfcDimensionsEnabled)
			return null;

		String wardTenant = wardTenantOrNull(collectingWardTenantFrom(marketInfo));

		FiDimensions ward = wardTenant == null ? null : demandRepository.getCfcWardDimensions(wardTenant);
		if (ward != null)
			return ward;

		return demandRepository.interimReceiptDimensions(marketInfo.getFund(), marketInfo.getBusinessArea());
	}

	/** {@code collectingWardTenant} out of the payment JSON, or null when absent or unreadable. */
	private String collectingWardTenantFrom(PaymentMarketInfo marketInfo) {
		String json = marketInfo.getAdditionalDetails();
		if (json == null || json.trim().isEmpty())
			return null;
		try {
			// Local mapper, matching extractGstAdvanceFromAdditionalDetails above. readTree only
			// produces a JsonNode, so this never touches the @Builder models that need Spring's
			// configured mapper to deserialize.
			JsonNode node = new ObjectMapper().readTree(json).path("collectingWardTenant");
			return node.isMissingNode() || node.isNull() ? null : node.asText(null);
		} catch (Exception e) {
			// Same posture as extractGstAdvanceFromAdditionalDetails: a payment JSON we cannot read
			// is a reason to keep today's dimensions, never a reason to fail the collection.
			log.warn("Could not read collectingWardTenant from payment additionalDetails: {}", e.getMessage());
			return null;
		}
	}

	private static String wardTenantOrNull(String tenantId) {
		if (tenantId == null)
			return null;
		String trimmed = tenantId.trim();
		if (trimmed.isEmpty())
			return null;
		return trimmed.split("\\.").length >= WARD_TENANT_DEPTH ? trimmed : null;
	}

	/**
	 * Number of months an advance covers, from the payment's own additionalDetails.
	 *
	 * <p>Written only by the rental-advance path ({@code PaymentCollectionService}). Absent for
	 * a licence-fee advance, a deposit, and every payment recorded before this field existed —
	 * all of which fall back to 1 and so keep exactly the behaviour they have today.
	 */
	private static BigDecimal advanceMonthCount(JsonNode root) {

		JsonNode node = root.path("advanceMonthCount");
		if (node.isMissingNode() || node.isNull())
			return BigDecimal.ONE;

		BigDecimal months = node.decimalValue();
		return isPositive(months) ? months : BigDecimal.ONE;
	}

	private static boolean isPositive(BigDecimal v) {
		return v != null && v.compareTo(BigDecimal.ZERO) > 0;
	}

	private static BigDecimal nz(BigDecimal v) {
		return v == null ? BigDecimal.ZERO : v;
	}

	/**
	 * The Coin Note to post for this receipt, or zero. The payment JSON's value is used only when it is exactly the
	 * cash received less what collection-services applied to the bills (paymentAppliedTotal, set by the consumer),
	 * to the paisa. Anything else, including a value written straight into a payment by hand, is ignored and the
	 * receipt is booked exactly as it was before Coin Note existed.
	 */
	BigDecimal verifiedCoinNote(GstAdvanceMap m, List<BillV2> bills) {
		BigDecimal coin = m == null ? null : m.getCoinNoteAdjustment();
		if (coin == null || coin.signum() <= 0)
			return BigDecimal.ZERO;
		try {
			String applied = bills == null || bills.isEmpty() ? null
					: util.getValueFromAdditionalDetailsForKey(bills.get(0).getAdditionalDetails(),
							Constants.PAYMENT_APPLIED_TOTAL_KEY);
			if (applied != null && !applied.trim().isEmpty()) {
				BigDecimal expected = nz(m.getTotalAmountPaid()).subtract(new BigDecimal(applied.trim()));
				if (expected.subtract(coin).abs().compareTo(new BigDecimal("0.005")) <= 0)
					return coin;
			}
			log.warn("Coin Note {} of a receipt does not match cash received {} less applied {}; not posted",
					coin, m.getTotalAmountPaid(), applied);
		} catch (RuntimeException e) {
			log.warn("Coin Note {} could not be verified; not posted", coin, e);
		}
		return BigDecimal.ZERO;
	}

	/**
	 * Sum the taxAmount of all demand details whose taxHeadMasterCode equals the
	 * given code (case-insensitive). Used to source the regular-collection GST
	 * amounts from the demand's own CGST/SGST detail lines.
	 */
	private BigDecimal sumDetails(List<Demand> demands, String exactCode) {
		return demands.stream()
				.filter(d -> d.getDemandDetails() != null)
				.flatMap(d -> d.getDemandDetails().stream())
				.filter(dd -> exactCode.equalsIgnoreCase(dd.getTaxHeadMasterCode()))
				.map(dd -> nz(dd.getTaxAmount()))
				.reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	/** The flow and GST a reversal must use, once the posted document has had its say. */
	static final class ReversalPosting {
		final FiFlow flow; final BigDecimal cgst; final BigDecimal sgst;
		ReversalPosting(FiFlow flow, BigDecimal cgst, BigDecimal sgst) {
			this.flow = flow; this.cgst = cgst; this.sgst = sgst;
		}
	}

	/**
	 * Reconcile a cancellation against the document that was actually posted.
	 *
	 * <p>Whether a receipt counts as an advance is decided behind a property, so a receipt taken
	 * under one setting must not be reversed under another: that would debit the advance account
	 * for a receipt which credited the receivable, or the reverse, leaving both GLs wrong by the
	 * full receipt value while the voucher still balanced.
	 *
	 * <p>When the posted document says neither — a deposit, or nothing on file — the computed flow
	 * stands untouched.
	 */
	ReversalPosting reversalAsPosted(FiFlow computed, BigDecimal cgst, BigDecimal sgst,
			Map<String, BigDecimal> postedAdvanceGst, String receiptNo, List<Demand> demands) {

		Boolean postedAsAdvance = demandRepository.wasPostedAsAdvance(receiptNo);
		if (postedAsAdvance == null)
			return new ReversalPosting(computed, cgst, sgst);

		if (postedAsAdvance) {
			// The GST on an advance voucher is whatever that voucher actually put on the advance
			// GLs — never what the demands carry. A receipt booked with no advance GST at all must
			// reverse with none, or the reversal invents CGST/SGST legs the original never had and
			// strands them on the payable and advance accounts.
			BigDecimal postedCgst = nz(postedAdvanceGst.get("439300200"));
			BigDecimal postedSgst = nz(postedAdvanceGst.get("439300201"));
			FiFlow asPosted = isPositive(postedCgst) || isPositive(postedSgst)
					? FiFlow.GST_ADVANCE : FiFlow.NON_GST_ADVANCE;
			if (asPosted != computed)
				log.warn("Reversing receipt {} as {} because that is how it was posted, not the {} "
						+ "today's rules would choose", receiptNo, asPosted, computed);
			return new ReversalPosting(asPosted, postedCgst, postedSgst);
		}

		// A regular voucher takes its GST from the demands it settled, not from the advance GLs —
		// those belong to a voucher this receipt never posted.
		BigDecimal demandCgst = sumDetails(demands, "CGST");
		BigDecimal demandSgst = sumDetails(demands, "SGST");
		FiFlow asPosted = isPositive(demandCgst) || isPositive(demandSgst)
				? FiFlow.GST_REGULAR : FiFlow.NON_GST_REGULAR;
		if (asPosted == computed)
			return new ReversalPosting(computed, cgst, sgst);

		log.warn("Reversing receipt {} as {} because that is how it was posted, not the {} "
				+ "today's rules would choose", receiptNo, asPosted, computed);
		return new ReversalPosting(asPosted, demandCgst, demandSgst);
	}

	/**
	 * Determine which of the 5 emarket collection flows this payment represents.
	 * Precedence: Deposit -> Advance -> Regular (mixed-flow payments are not split
	 * in this iteration). GST is detected from advanceRentalHeads for advance and
	 * from the demand's own CGST/SGST detail lines for regular collections.
	 */
	private FiFlow determineFiFlow(List<Demand> demands, GstAdvanceMap m) {

		boolean isDeposit = demands.stream().anyMatch(ReceiptServiceV2::isDepositDemand);
		if (isDeposit)
			return FiFlow.DEPOSIT;

		// The payment's own record of what it took. PaymentCollectionService writes these on every
		// receipt — the amount when an advance was collected, an explicit null when it was not —
		// so they are authoritative for THIS receipt.
		boolean paymentTookAdvance = isPositive(m.getRentalAdvancePaid())
				|| isPositive(m.getLicenseAdvancePaid());

		// An advance carry-forward line stays on a licensee's demands after the advance is taken,
		// and keeps sitting there at 0.00 once it is exhausted. Reading it as "this is an advance
		// receipt" books every later ORDINARY collection from that licensee to 350410215 instead
		// of clearing the receivable — the licence then shows dues outstanding in SAP that the
		// demand ledger says are paid. The head says the licensee once took an advance; only the
		// payment says whether this receipt is one.
		boolean demandCarriesAdvanceHead = demands.stream()
				.filter(d -> d.getDemandDetails() != null)
				.flatMap(d -> d.getDemandDetails().stream())
				.anyMatch(dd -> dd.getTaxHeadMasterCode() != null
						&& dd.getTaxHeadMasterCode().contains("ADVANCE"));

		// An advance taken when nothing is due is collected against a zero-value demand carrying
		// only that carry-forward head, so the head alone cannot be dropped as a signal without
		// the payment being trusted first — and on that receipt the payment does carry the amount.
		boolean isAdvance = advanceFlowFromPaymentEnabled
				? paymentTookAdvance
				: (demandCarriesAdvanceHead || paymentTookAdvance);

		boolean hasGst;
		if (isAdvance) {
			hasGst = isPositive(m.getCgstAmount()) || isPositive(m.getSgstAmount());
		} else {
			hasGst = demands.stream()
					.filter(d -> d.getDemandDetails() != null)
					.flatMap(d -> d.getDemandDetails().stream())
					.anyMatch(dd -> dd.getTaxHeadMasterCode() != null
							&& dd.getTaxHeadMasterCode().contains("GST")
							&& !"GST_CA".equalsIgnoreCase(dd.getTaxHeadMasterCode())
							&& isPositive(dd.getTaxAmount()));
		}

		if (isAdvance)
			return hasGst ? FiFlow.GST_ADVANCE : FiFlow.NON_GST_ADVANCE;
		return hasGst ? FiFlow.GST_REGULAR : FiFlow.NON_GST_REGULAR;
	}

	/**
	 * Updates the collection amount in the incoming demand object based on the
	 * billDetail object
	 * 
	 * @param billDetail
	 */
	private void updateDemandFromBillDetail(BillDetailV2 billDetail, Demand demand, Boolean isRecieptCancellation,
			String advanceTaxHead) {

		if (billDetail.getAmount().compareTo(BigDecimal.ZERO) != 0
				&& billDetail.getAmountPaid().compareTo(BigDecimal.ZERO) == 0)
			return;

		Map<String, List<DemandDetail>> taxHeadCodeDemandDetailgroup = demand.getDemandDetails().stream()
				.collect(Collectors.groupingBy(DemandDetail::getTaxHeadMasterCode));

		for (BillAccountDetailV2 billAccDetail : billDetail.getBillAccountDetails()) {

			/*
			 * Ignoring billaccount details with no taxhead codes
			 * to avoid saving collection only information
			 */
			if (null == billAccDetail.getTaxHeadCode())
				return;

			List<DemandDetail> currentDetails = taxHeadCodeDemandDetailgroup.get(billAccDetail.getTaxHeadCode());

			int length = 0;

			if (!CollectionUtils.isEmpty(currentDetails)) {
				length = currentDetails.size();
				Collections.sort(currentDetails, Comparator.comparing(DemandDetail::getTaxAmount));
			}

			/*
			 * if single demand detail corresponds to single billAccountDetail then update
			 * directly
			 */
			if (length == 1) {

				updateSingleDemandDetail(currentDetails.get(0), billAccDetail, isRecieptCancellation, advanceTaxHead);
			}
			/*
			 * if multiple demandDetails point to one BillAccountDetial
			 */
			else if (length > 1) {

				updateMultipleDemandDetails(currentDetails, billAccDetail, isRecieptCancellation);
			} else {

				/*
				 * if no demand detail found for the corresponding billAccountDetail
				 * then add the new DemandDetail in the demand
				 */
				DemandDetail newAdvanceDetail = DemandDetail.builder()
						.taxHeadMasterCode(billAccDetail.getTaxHeadCode())
						.taxAmount(billAccDetail.getAmount())
						.collectionAmount(BigDecimal.ZERO)
						.tenantId(demand.getTenantId())
						.demandId(demand.getId())
						.build();

				demand.getDemandDetails().add(newAdvanceDetail);
			}
		}
	}

	/**
	 * Method to handle update if single demandDetail is presnt for a
	 * BillAccountDetail
	 * 
	 * @param currentDetail         the demand detail object to be updated
	 * 
	 * @param billAccDetail         bill account detail object from which values
	 *                              needs to fetched
	 * 
	 * @param isRecieptCancellation if the call is made for payment or cancellation
	 */
	private void updateSingleDemandDetail(DemandDetail currentDetail, BillAccountDetailV2 billAccDetail,
			Boolean isRecieptCancellation, String advanceTaxHead) {

		BigDecimal oldCollectedAmount = currentDetail.getCollectionAmount();
		BigDecimal newAmount = billAccDetail.getAdjustedAmount();

		if (advanceTaxHead != null && billAccDetail.getTaxHeadCode().equalsIgnoreCase(advanceTaxHead))
			currentDetail.setTaxAmount(billAccDetail.getAmount().add(oldCollectedAmount));

		if (isRecieptCancellation)
			currentDetail.setCollectionAmount(oldCollectedAmount.subtract(newAmount));
		else
			currentDetail.setCollectionAmount(oldCollectedAmount.add(newAmount));
	}

	/**
	 * Method to handle update if multiple demand details are present for a single
	 * Bill account detail
	 * 
	 * @param demandDetails         List of demand details to updated
	 * @param billAccDetail         the bill account detail with the
	 *                              paid-amount/Adjusted amount
	 * @param isRecieptCancellation to identify if the method call is for payment or
	 *                              cancellation
	 */
	private void updateMultipleDemandDetails(List<DemandDetail> demandDetails, BillAccountDetailV2 billAccDetail,
			Boolean isRecieptCancellation) {

		BigDecimal amtPaid = billAccDetail.getAdjustedAmount();

		if (!isRecieptCancellation)
			updateDetailsForPayment(demandDetails, amtPaid);
		else
			updateDetailsForCancellation(demandDetails, amtPaid);

	}

	/**
	 * Method to handle receipt cancellation in case of multiple Demand detail
	 * present for a single billAccountDetail
	 * 
	 * The incoming list of demand details are sorted in Ascending to aid adjusting
	 * negative values first
	 * 
	 * @param demandDetails List of details to be updated
	 * 
	 * @param amtPaid       Adjusted amount from bill Acc detail
	 */
	private void updateDetailsForCancellation(List<DemandDetail> demandDetails, BigDecimal amtPaid) {

		log.info("receipttttttttttttttttttttttttttttttttttttt cancellation   ");

		if (amtPaid.compareTo(BigDecimal.ZERO) == 0)
			return;

		for (DemandDetail detail : demandDetails) {

			if (detail.getTaxAmount().compareTo(BigDecimal.ZERO) == 0)
				continue;
			/*
			 * amount to be set in collectionAmount field of demandDetail after adjustments
			 */
			BigDecimal resultantCollectionAmt;

			BigDecimal currentDetailCollectionAmt = detail.getCollectionAmount();
			Boolean isTaxPositive = detail.getTaxAmount().compareTo(BigDecimal.ZERO) > 0;

			if (isTaxPositive && currentDetailCollectionAmt.compareTo(amtPaid) >= 0) {

				resultantCollectionAmt = currentDetailCollectionAmt.subtract(amtPaid);
				amtPaid = BigDecimal.ZERO;
			} else {

				resultantCollectionAmt = BigDecimal.ZERO;
				amtPaid = amtPaid.subtract(currentDetailCollectionAmt);
			}

			detail.setCollectionAmount(resultantCollectionAmt);
		}
	}

	/**
	 * Method to handle payment in case of multiple Demand details present for a
	 * single billAccountDetail
	 * 
	 * The incoming list of demand details are sorted in Ascending to aid adjusting
	 * negative values first
	 * 
	 * @param demandDetails List of details to be updated
	 * 
	 * @param amountPaid    Adjusted amount from bill Acc detail
	 */
	private void updateDetailsForPayment(List<DemandDetail> demandDetails, BigDecimal amountPaid) {

		log.info("yyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyy");

		for (DemandDetail detail : demandDetails) {

			if (detail.getTaxAmount().compareTo(detail.getCollectionAmount()) == 0
					|| detail.getTaxAmount().compareTo(BigDecimal.ZERO) == 0)
				continue;
			/*
			 * amount to be set in collectionAmount field of demandDetail after adjustments
			 */
			BigDecimal resultantCollectionAmt;

			BigDecimal currentDetailTax = detail.getTaxAmount();
			BigDecimal currentDetailCollection = detail.getCollectionAmount();

			BigDecimal currentDetailTaxCollectionDifference = currentDetailTax.subtract(currentDetailCollection);
			Boolean isTaxPositive = detail.getTaxAmount().compareTo(BigDecimal.ZERO) > 0;
			/*
			 * if current demandDetail i sPositive AND difference is lesser than incoming
			 * amount of
			 * 
			 * BillAccountDetail, then add the whole value to result
			 * 
			 * In case of negative value the exact tax will be adjusted.
			 */
			if (isTaxPositive && currentDetailTaxCollectionDifference.compareTo(amountPaid) >= 0) {

				resultantCollectionAmt = currentDetailCollection.add(amountPaid);
				amountPaid = BigDecimal.ZERO;
			} else {
				/*
				 * if difference of demandDetail is lesser than Incoming amount, then add the
				 * 
				 * difference to resulantAmount and subtract the same from incoming amount
				 */
				resultantCollectionAmt = currentDetailCollection.add(currentDetailTaxCollectionDifference);
				amountPaid = amountPaid.subtract(currentDetailTaxCollectionDifference);
			}

			detail.setCollectionAmount(resultantCollectionAmt);
		}
	}

	/**
	 * Fetches the required master data from MDMS service
	 * 
	 * @return
	 */
	private DocumentContext getTaxHeadMaster(String tenantId, RequestInfo requestInfo) {
		/*
		 * Preparing the mdms request with billing service master and calling the mdms
		 * search API
		 */
		MdmsCriteriaReq mdmsReq = util.prepareMdMsRequest(tenantId, MODULE_NAME,
				Collections.singletonList(TAXHEAD_MASTERNAME), MDMS_CODE_FILTER,
				requestInfo);
		DocumentContext mdmsData = util.getAttributeValues(mdmsReq);

		return mdmsData;
	}

	private String getAdvanceTaxhead(String businessService, DocumentContext mdmsData) {
		// Create the jsonPath to fetch the advance taxhead for the given
		// businessService
		String jsonpath = ADVANCE_TAXHEAD_JSONPATH_CODE;
		jsonpath = jsonpath.replace("{}", businessService);

		List<String> taxHeads = mdmsData.read(jsonpath);

		if (CollectionUtils.isEmpty(taxHeads))
			return null;

		String advanceTaxHeadCode = taxHeads.get(0);

		return advanceTaxHeadCode;
	}

}
