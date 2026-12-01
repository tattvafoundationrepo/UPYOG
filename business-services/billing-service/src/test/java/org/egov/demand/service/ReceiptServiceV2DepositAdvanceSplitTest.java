package org.egov.demand.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.egov.demand.model.BillDetailV2;
import org.egov.demand.model.BillV2;
import org.egov.demand.model.Demand;
import org.egov.demand.model.DemandDetail;
import org.egov.demand.model.FiReport;
import org.egov.demand.model.GstAdvanceMap;
import org.egov.demand.repository.DemandRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * UAT run 6 (27-11-2026), MARKET/26-27/000557: a receipt paying dues + security deposit + a rent advance credited the
 * whole dues part to the control receivable 431409936. BMC's 24-Sep-2026 entries: a collection credits the receivable
 * each paid demand actually debited. The per-head plan was built for the REGULAR flows only, and this receipt's
 * non-deposit part is an ADVANCE flow, so its dues half got no plan. A receipt without a deposit (000564) was right.
 *
 * <p>The repository is a SPY over a real instance: the real voucher builder runs; only the open per-head balances the
 * posted demands left are stubbed, as the database would return them.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class ReceiptServiceV2DepositAdvanceSplitTest {

	private static final String SECURITY_DEPOSIT = "340100300";
	private static final String CONTROL_RECEIVABLE = "431409936";
	private static final String RENT_RECEIVABLE = "431409938";
	private static final String LICENCE_RECEIVABLE = "431409940";
	private static final String ADVANCE = "350410215";
	private static final String CASH = "450100100";

	@Spy
	private DemandRepository demandRepository = new DemandRepository();

	@InjectMocks
	private ReceiptServiceV2 receiptServiceV2;

	@BeforeEach
	void setUp() {
		ReflectionTestUtils.setField(demandRepository, "cashBankGlCode", CASH);
		ReflectionTestUtils.setField(demandRepository, "chequeBankGlCode", "450210010");
		ReflectionTestUtils.setField(receiptServiceV2, "mixedReceiptSplitEnabled", true);
		// What the posted demand vouchers left open: lf debited 431409940, rf debited 431409938.
		Map<String, Map<String, BigDecimal>> open = new HashMap<>();
		open.put("lf-1", Collections.singletonMap(LICENCE_RECEIVABLE, new BigDecimal("900")));
		open.put("rf-1", Collections.singletonMap(RENT_RECEIVABLE, new BigDecimal("1520")));
		doReturn(open).when(demandRepository).openReceivableByDemand(any());
	}

	private static Demand demand(String id, String consumerCode, String businessService, String head, String amount) {
		Demand d = new Demand();
		d.setId(id);
		d.setConsumerCode(consumerCode);
		d.setBusinessService(businessService);
		d.setTaxPeriodFrom(1775001600000L);
		d.setTaxPeriodTo(1806517799000L);
		DemandDetail dd = new DemandDetail();
		dd.setTaxHeadMasterCode(head);
		dd.setTaxAmount(new BigDecimal(amount));
		List<DemandDetail> details = new ArrayList<>();
		details.add(dd);
		d.setDemandDetails(details);
		return d;
	}

	private static BillV2 bill(String demandId, String paid) {
		BillDetailV2 bd = new BillDetailV2();
		bd.setDemandId(demandId);
		bd.setAmountPaid(new BigDecimal(paid));
		BillV2 b = new BillV2();
		b.setBillDetails(Collections.singletonList(bd));
		return b;
	}

	private static Demand receipt(Demand first) {
		Demand d = new Demand();
		d.setId(first.getId());
		d.setConsumerCode(first.getConsumerCode());
		d.setBusinessService(first.getBusinessService());
		d.setFund("11");
		d.setFundCenter("4030420102");
		d.setBusinessArea("4030");
		d.setFunctionalArea("55800000000");
		d.setPaymentMode("CASH");
		d.setFiReceiptNo("MARKET/26-27/000557");
		return d;
	}

	private static BigDecimal sum(List<FiReport> rows, Predicate<FiReport> p) {
		return rows.stream().filter(p).map(FiReport::getCollectionAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	private static boolean credit(FiReport r, String gl) {
		return "50".equals(r.getPostingKey()) && gl.equals(r.getGlCode());
	}

	@Test
	@DisplayName("Dues + deposit + rent advance: dues clear their own receivables, never the control 431409936")
	void duesOfADepositAndAdvanceReceiptClearPerHead() {
		Demand lf = demand("lf-1", "5000008749lf", "TX.Emarket_License_Fees", "TX.EMARKET_LICENSE_FEES", "900");
		Demand rf = demand("rf-1", "5000008749rf", "TX.Emarket_Rental_Fees", "STALLAGE", "1520");
		Demand df = demand("df-1", "5000008749df", "TX.Emarket_Deposit_Fees", "DEPOSIT", "5000");
		List<Demand> demands = Arrays.asList(lf, rf, df);
		// rf's bill carries the dues 1520 plus the advance 1000 taken on it.
		List<BillV2> bills = Arrays.asList(bill("lf-1", "900"), bill("rf-1", "2520"), bill("df-1", "5000"));
		Map<String, Demand> byId = new HashMap<>();
		demands.forEach(d -> byId.put(d.getId(), d));
		GstAdvanceMap m = GstAdvanceMap.builder().totalAmountPaid(new BigDecimal("8420"))
				.rentalAdvancePaid(new BigDecimal("1000")).build();

		List<FiReport> rows = receiptServiceV2.buildDepositSplitRows(receipt(lf), demands, bills, byId,
				new BigDecimal("8420"), m, 1795737600000L);

		assertTrue(rows != null && !rows.isEmpty(), "the receipt is split");
		assertEquals(0, sum(rows, r -> "40".equals(r.getPostingKey())).compareTo(sum(rows, r -> "50".equals(r.getPostingKey()))),
				"balanced");
		assertEquals(0, new BigDecimal("5000").compareTo(sum(rows, r -> credit(r, SECURITY_DEPOSIT))), "deposit only to SD");
		assertEquals(0, new BigDecimal("1000").compareTo(sum(rows, r -> credit(r, ADVANCE))), "the advance to 350410215");
		assertEquals(0, new BigDecimal("900").compareTo(sum(rows, r -> credit(r, LICENCE_RECEIVABLE))), "lf clears 431409940");
		assertEquals(0, new BigDecimal("1520").compareTo(sum(rows, r -> credit(r, RENT_RECEIVABLE))), "rf clears 431409938");
		assertEquals(0, BigDecimal.ZERO.compareTo(sum(rows, r -> credit(r, CONTROL_RECEIVABLE))),
				"nothing to the control receivable (000557 put 10695.38 there)");
		assertEquals(0, new BigDecimal("8420").compareTo(sum(rows, r -> "40".equals(r.getPostingKey()) && CASH.equals(r.getGlCode()))),
				"the bank receives the whole receipt");
		rows.forEach(r -> assertEquals("MARKET/26-27/000557", r.getDocumentHeaderText()));
	}

	@Test
	@DisplayName("Dues + deposit, no advance: unchanged, per-head as before")
	void depositWithoutAdvanceUnchanged() {
		Demand lf = demand("lf-1", "5000008749lf", "TX.Emarket_License_Fees", "TX.EMARKET_LICENSE_FEES", "900");
		Demand df = demand("df-1", "5000008749df", "TX.Emarket_Deposit_Fees", "DEPOSIT", "5000");
		List<Demand> demands = Arrays.asList(lf, df);
		Map<String, Demand> byId = new HashMap<>();
		demands.forEach(d -> byId.put(d.getId(), d));
		List<FiReport> rows = receiptServiceV2.buildDepositSplitRows(receipt(lf), demands,
				Arrays.asList(bill("lf-1", "900"), bill("df-1", "5000")), byId, new BigDecimal("5900"),
				GstAdvanceMap.builder().totalAmountPaid(new BigDecimal("5900")).build(), 1795737600000L);
		assertEquals(0, new BigDecimal("900").compareTo(sum(rows, r -> credit(r, LICENCE_RECEIVABLE))));
		assertEquals(0, new BigDecimal("5000").compareTo(sum(rows, r -> credit(r, SECURITY_DEPOSIT))));
		assertEquals(0, BigDecimal.ZERO.compareTo(sum(rows, r -> credit(r, CONTROL_RECEIVABLE))));
	}
}
