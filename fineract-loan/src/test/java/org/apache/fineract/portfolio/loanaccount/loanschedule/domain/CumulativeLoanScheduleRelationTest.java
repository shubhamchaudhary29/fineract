/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.portfolio.loanaccount.loanschedule.domain;

import static java.math.BigDecimal.ZERO;
import static java.util.Collections.emptyList;
import static org.apache.fineract.organisation.monetary.domain.MonetaryCurrency.fromApplicationCurrency;
import static org.apache.fineract.organisation.workingdays.domain.RepaymentRescheduleType.MOVE_TO_NEXT_WORKING_DAY;
import static org.apache.fineract.portfolio.common.domain.DayOfWeekType.INVALID;
import static org.apache.fineract.portfolio.common.domain.PeriodFrequencyType.MONTHS;
import static org.apache.fineract.portfolio.common.domain.PeriodFrequencyType.YEARS;
import static org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleType.CUMULATIVE;
import static org.apache.fineract.portfolio.loanproduct.domain.LoanPreCloseInterestCalculationStrategy.NONE;
import static org.apache.fineract.portfolio.loanproduct.domain.RepaymentStartDateType.DISBURSEMENT_DATE;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.monetary.mapper.CurrencyMapper;
import org.apache.fineract.organisation.workingdays.domain.WorkingDays;
import org.apache.fineract.portfolio.common.domain.DaysInMonthType;
import org.apache.fineract.portfolio.common.domain.DaysInYearType;
import org.apache.fineract.portfolio.loanaccount.data.HolidayDetailDTO;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanproduct.domain.AmortizationMethod;
import org.apache.fineract.portfolio.loanproduct.domain.InterestCalculationPeriodMethod;
import org.apache.fineract.portfolio.loanproduct.domain.InterestMethod;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

/**
 * Compares two cumulative loan schedules, or a schedule with its own principal, where the relation between them is
 * known without working out the expected amounts by hand. Each relation runs over many product setups.
 */
class CumulativeLoanScheduleRelationTest {

    private static final MathContext MC = new MathContext(19, RoundingMode.HALF_EVEN);
    private static final BigDecimal THREE = BigDecimal.valueOf(3);
    private static final LocalDate DISBURSEMENT = LocalDate.of(2025, 1, 31);
    private static final ApplicationCurrency USD = new ApplicationCurrency("USD", "US Dollar", 2, 0, "currency.USD", "$");
    private static final ApplicationCurrency JPY = new ApplicationCurrency("JPY", "Japanese Yen", 0, 0, "currency.JPY", "Y");
    private static final ApplicationCurrency KWD = new ApplicationCurrency("KWD", "Kuwaiti Dinar", 3, 0, "currency.KWD", "KD");

    private record Setup(ApplicationCurrency currency, InterestMethod interestMethod, AmortizationMethod amortization,
            InterestCalculationPeriodMethod interestPeriod, int installments, String annualRate, String principal) {

        Setup with(final InterestMethod method) {
            return new Setup(currency, method, amortization, interestPeriod, installments, annualRate, principal);
        }

        Setup timesPrincipal(final BigDecimal factor) {
            return new Setup(currency, interestMethod, amortization, interestPeriod, installments, annualRate,
                    new BigDecimal(principal).multiply(factor).toPlainString());
        }

        @Override
        public String toString() {
            return currency.getCode() + " " + principal + " " + interestMethod + " " + amortization + " " + interestPeriod + " "
                    + installments + "x " + annualRate + "%";
        }
    }

    private record Installment(BigDecimal principal, BigDecimal interest) {
    }

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default", "Asia/Kolkata", null));
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(new EnumMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DISBURSEMENT))));
        MoneyHelper.initializeTenantRoundingMode("default", 6);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
        MoneyHelper.clearCacheForTenant("default");
    }

    /**
     * Three rounded amounts and one rounded triple amount can be two units of the currency's smallest digit apart. On a
     * declining balance the difference also carries over to the next installments a little, so up to four units are
     * allowed. The last installment takes the rest of every installment before it, thus its limit grows with their
     * number.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("setupsWithInterest")
    void triplePrincipalTriplesEveryInstallment(final Setup setup) {
        final List<Installment> single = schedule(setup);
        final List<Installment> triple = schedule(setup.timesPrincipal(THREE));
        final BigDecimal unit = BigDecimal.ONE.movePointLeft(setup.currency().getDecimalPlaces());
        final Offset<BigDecimal> installmentLimit = Offset.offset(unit.multiply(BigDecimal.valueOf(4)));
        final Offset<BigDecimal> lastInstallmentLimit = Offset.offset(unit.multiply(BigDecimal.valueOf(2L * setup.installments())));

        assertThat(triple).hasSameSizeAs(single);
        for (int i = 0; i < single.size(); i++) {
            final Offset<BigDecimal> limit = i == single.size() - 1 ? lastInstallmentLimit : installmentLimit;
            assertThat(triple.get(i).principal()).as("principal of installment %d", i + 1)
                    .isCloseTo(single.get(i).principal().multiply(THREE), limit);
            assertThat(triple.get(i).interest()).as("interest of installment %d", i + 1).isCloseTo(single.get(i).interest().multiply(THREE),
                    limit);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("flatSetupsWithoutInterest")
    void flatAndDecliningBalanceAreTheSameWithoutInterest(final Setup setup) {
        final List<Installment> flat = schedule(setup);
        final List<Installment> declining = schedule(setup.with(InterestMethod.DECLINING_BALANCE));

        assertThat(flat).allSatisfy(installment -> assertThat(installment.interest()).isZero());
        assertThat(declining).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(flat);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allSetups")
    void installmentsAddUpToThePrincipalInEveryCurrency(final Setup setup) {
        final List<Installment> schedule = schedule(setup);

        assertThat(schedule).hasSize(setup.installments());
        assertThat(schedule.stream().map(Installment::principal).reduce(ZERO, BigDecimal::add)).isEqualByComparingTo(setup.principal());
        assertThat(schedule).allSatisfy(installment -> {
            assertThat(installment.principal()).isNotNegative();
            assertThat(installment.interest()).isNotNegative();
            assertThat(installment.principal().stripTrailingZeros().scale()).isLessThanOrEqualTo(setup.currency().getDecimalPlaces());
            assertThat(installment.interest().stripTrailingZeros().scale()).isLessThanOrEqualTo(setup.currency().getDecimalPlaces());
        });
    }

    private static Stream<Setup> setupsWithInterest() {
        return setups("1.5", "12", "36.5");
    }

    private static Stream<Setup> setupsWithoutInterest() {
        return setups("0");
    }

    private static Stream<Setup> flatSetupsWithoutInterest() {
        return setupsWithoutInterest().filter(setup -> setup.interestMethod().isFlat());
    }

    private static Stream<Setup> allSetups() {
        return Stream.concat(setupsWithoutInterest(), setupsWithInterest());
    }

    private static Stream<Setup> setups(final String... annualRates) {
        final List<Setup> setups = new ArrayList<>();
        for (final ApplicationCurrency currency : List.of(USD, JPY, KWD)) {
            for (final InterestMethod method : List.of(InterestMethod.FLAT, InterestMethod.DECLINING_BALANCE)) {
                for (final AmortizationMethod amortization : List.of(AmortizationMethod.EQUAL_INSTALLMENTS,
                        AmortizationMethod.EQUAL_PRINCIPAL)) {
                    for (final InterestCalculationPeriodMethod period : List.of(InterestCalculationPeriodMethod.DAILY,
                            InterestCalculationPeriodMethod.SAME_AS_REPAYMENT_PERIOD)) {
                        for (final int installments : List.of(1, 3, 7, 12, 36)) {
                            for (final String rate : annualRates) {
                                for (final String principal : List.of("10000", "9973")) {
                                    setups.add(new Setup(currency, method, amortization, period, installments, rate, principal));
                                }
                            }
                        }
                    }
                }
            }
        }
        return setups.stream();
    }

    private static List<Installment> schedule(final Setup setup) {
        final DefaultScheduledDateGenerator dates = new DefaultScheduledDateGenerator();
        final DefaultPaymentPeriodsInOneYearCalculator periods = new DefaultPaymentPeriodsInOneYearCalculator();
        final LoanTransactionRepository transactions = Mockito.mock(LoanTransactionRepository.class);
        final CurrencyMapper currencies = Mockito.mock(CurrencyMapper.class);
        final AbstractCumulativeLoanScheduleGenerator generator = setup.interestMethod().isFlat()
                ? new CumulativeFlatInterestLoanScheduleGenerator(dates, periods, transactions, currencies)
                : new CumulativeDecliningBalanceInterestLoanScheduleGenerator(dates, periods, transactions, currencies);

        return generator.generate(MC, terms(setup), new HashSet<>(), holidays()).getPeriods().stream()
                .filter(LoanScheduleModelPeriod::isRepaymentPeriod)
                .map(period -> new Installment(period.principalDue(), period.interestDue())).toList();
    }

    private static HolidayDetailDTO holidays() {
        return new HolidayDetailDTO(false, emptyList(),
                new WorkingDays("FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,TU,WE,TH,FR,SA,SU", MOVE_TO_NEXT_WORKING_DAY.getValue(), false, false),
                false, false);
    }

    private static LoanApplicationTerms terms(final Setup setup) {
        final Money principal = Money.of(fromApplicationCurrency(setup.currency()), new BigDecimal(setup.principal()));
        final BigDecimal rate = new BigDecimal(setup.annualRate());
        return LoanApplicationTerms.assembleFrom(setup.currency().toData(), setup.installments(), MONTHS, setup.installments(), 1, MONTHS,
                null, null, null, INVALID, setup.amortization(), setup.interestMethod(), rate, YEARS, rate, setup.interestPeriod(), false,
                principal, DISBURSEMENT, null, DISBURSEMENT.plusMonths(1), null, null, null, null, null,
                Money.of(fromApplicationCurrency(setup.currency()), ZERO), false, null, emptyList(), null, null, DaysInMonthType.ACTUAL,
                DaysInYearType.DAYS_365, false, null, null, null, null, null, ZERO, null, NONE, null, ZERO, emptyList(), true, 0, false,
                holidays(), false, false, false, null, false, false, null, false, DISBURSEMENT_DATE, DISBURSEMENT, CUMULATIVE,
                LoanScheduleProcessingType.HORIZONTAL, null, false, null, null, null, false, null, false, null, null, null, false, null,
                null, null, false, false, null);
    }
}
