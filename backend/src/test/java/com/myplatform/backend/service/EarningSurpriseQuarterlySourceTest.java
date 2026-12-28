package com.myplatform.backend.service;

import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.dto.EarningSurpriseDto.SurpriseType;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 분기 원본 경로 ({@link EarningSurpriseService#detectFromQuarterly}) — AUDIT 2026-08-21 R1.
 *
 * <p><b>이 테스트가 지키는 것</b>: R1 은 "일별 스냅샷 2행(오늘/어제)을 전분기 대비로 읽어
 * 변화율 ≈ 0 → earnings 死"였다. 새 경로가 같은 함정에 빠지지 않는지, 그리고 고치려다
 * <b>더 나쁜 결함</b>(누적값을 개별 분기로 오인한 유령 서프라이즈)을 만들지 않는지 고정한다.
 */
class EarningSurpriseQuarterlySourceTest {

    private StockQuarterlyFinancialRepository quarterlyRepo;
    private EarningSurpriseService service;

    private static final String CODE = "005930";

    @BeforeEach
    void setUp() {
        quarterlyRepo = mock(StockQuarterlyFinancialRepository.class);
        StockMasterService master = mock(StockMasterService.class);
        when(master.getNameOrDefault(anyString(), anyString())).thenReturn("삼성전자");
        when(master.getMarket(anyString())).thenReturn("KOSPI");

        service = new EarningSurpriseService(
                mock(StockFinancialDataRepository.class), quarterlyRepo, master,
                mock(TelegramNotificationService.class));
    }

    /** periodEnd 를 오늘 기준 상대 분기로 만들어 테스트가 날짜와 함께 썩지 않게 한다. */
    private static StockQuarterlyFinancial q(int quartersAgo, String rev, String op, String net,
                                             boolean cumulative) {
        YearMonth ym = quarterEndBefore(LocalDate.now()).minusMonths(3L * quartersAgo);
        return StockQuarterlyFinancial.builder()
                .stockCode(CODE)
                .fiscalPeriod(String.format("%04d%02d", ym.getYear(), ym.getMonthValue()))
                .periodEnd(ym.atEndOfMonth())
                .cumulative(cumulative)
                .revenue(rev == null ? null : new BigDecimal(rev))
                .operatingProfit(op == null ? null : new BigDecimal(op))
                .netIncome(net == null ? null : new BigDecimal(net))
                .source("KIS_INCOME_STMT")
                .collectedAt(LocalDateTime.now())
                .build();
    }

    /** DART 로 채운 개별 분기 행(누적 아님, source=DART_FNLTT). */
    private static StockQuarterlyFinancial dart(int quartersAgo, String rev, String op, String net) {
        StockQuarterlyFinancial row = q(quartersAgo, rev, op, net, false);
        row.setSource(StockQuarterlyFinancial.SOURCE_DART);
        return row;
    }

    /** 오늘 이전의 가장 가까운 분기말(3/6/9/12월). */
    private static YearMonth quarterEndBefore(LocalDate today) {
        YearMonth ym = YearMonth.from(today).minusMonths(1);
        while (ym.getMonthValue() % 3 != 0) ym = ym.minusMonths(1);
        return ym;
    }

    @Test
    @DisplayName("인접 2분기 영업이익 +20% 이상이면 POSITIVE — 레거시 경로에선 나올 수 없던 판정")
    void detectsPositiveFromAdjacentQuarters() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(4, "9000", "800", "600", false),      // 전년 동기 — 이보다 늘어야 점수를 받는다(모르면 미채점, 2026-11-12)
                q(3, "10000", "900", "700", false),     // 개별 분기로 판정되게 앞 분기를 채운다(연속 4분기)
                q(2, "10500", "950", "750", false),
                q(1, "10000", "1000", "800", false),
                q(0, "12000", "1500", "1200", false)));

        List<EarningSurpriseDto> out = service.detectFromQuarterly();

        assertThat(out).hasSize(1);
        EarningSurpriseDto dto = out.get(0);
        assertThat(dto.getSurpriseType()).isEqualTo(SurpriseType.POSITIVE);
        assertThat(dto.getOperatingProfitChangeRate()).isEqualByComparingTo("50.0");
        assertThat(dto.getStockName()).isEqualTo("삼성전자");
        // 신선도 가드가 의미를 갖는다 — 레거시는 reportDate 가 늘 '오늘'이라 항상 통과했다
        assertThat(dto.getLatestReportDate()).isBefore(LocalDate.now());
        // 월요일 알림이 읽는 것 — 언제 들어온 실적인지, 작년 같은 분기는 얼마였는지(2026-12-28)
        assertThat(dto.getLatestCollectedOn()).isEqualTo(LocalDate.now());
        assertThat(dto.getYearAgoOperatingProfit()).isEqualByComparingTo("800");
        assertThat(dto.getYearAgoNetIncome()).isEqualByComparingTo("600");
    }

    @Test
    @DisplayName("R1 재발 방지 — 하루 차이 두 행은 '전분기 대비'가 아니라 비교 자체를 안 한다")
    void refusesOneDayApartRows() {
        LocalDate today = LocalDate.now();
        StockQuarterlyFinancial yesterday = q(0, "10000", "1000", "800", false);
        yesterday.setPeriodEnd(today.minusDays(1));
        yesterday.setFiscalPeriod("209901");
        StockQuarterlyFinancial now = q(0, "10000", "1300", "800", false);
        now.setPeriodEnd(today);
        now.setFiscalPeriod("209902");

        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(yesterday, now));

        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    @Test
    @DisplayName("분기가 건너뛰어져 있으면(중간 결측) 비교하지 않는다 — 6개월치를 한 분기로 부풀리지 않게")
    void refusesSkippedQuarter() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(5, "10000", "1000", "800", false),      // 개별 분기로 판정되게 앞 분기를 채운다
                q(4, "10000", "1000", "800", false),
                q(3, "10000", "1000", "800", false),
                q(2, "10000", "1000", "800", false),
                q(0, "24000", "3000", "2400", false)));   // 1분기 전이 결측

        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    @Test
    @DisplayName("다음 분기 보고서 기한이 지났는데 그 분기를 모르면 판정하지 않는다 — 신영증권은 7~9월 영업이익이 1,211억 → 542억으로 줄었는데 "
            + "4~6월 분기로 '실적급증 +157%' 19점을 받아 12월 매수 후보에 올랐다(§4c.69)")
    void refusesQuarterSupersededByUnknownNext() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                at("202506", "757", "611"), at("202509", "361", "301"), at("202512", "370", "257"),
                at("202603", "470", "392"), at("202606", "1211", "943")));
        fiscalMonth("03");

        on(2026, 12, 14);
        assertThat(service.detectFromQuarterly()).as("기한 11/14 + 30일까지는 기다린다").hasSize(1);
        on(2026, 12, 24);
        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    @Test
    @DisplayName("다음이 사업보고서면(9월 결산의 4~6월 분기) 기한이 90일이라 더 기다린다 — 결산월을 몰라도 그렇게 본다")
    void waitsLongerForAnnualReport() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                at("202506", "50", "40"), at("202509", "60", "50"), at("202512", "70", "60"),
                at("202603", "80", "70"), at("202606", "120", "90")));
        on(2026, 12, 24);

        fiscalMonth("09");
        assertThat(service.detectFromQuarterly()).hasSize(1);
        service.dartCompanyRepository = null;
        assertThat(service.detectFromQuarterly()).as("결산월 모름").hasSize(1);
    }

    private void on(int year, int month, int day) {
        service.clock = java.time.Clock.fixed(LocalDate.of(year, month, day).atTime(9, 0).atZone(java.time.ZoneId.systemDefault()).toInstant(),
                java.time.ZoneId.systemDefault());
    }

    private void fiscalMonth(String month) {
        service.dartCompanyRepository = mock(com.myplatform.backend.dartfinancial.DartCompanyRepository.class);
        when(service.dartCompanyRepository.findAll()).thenReturn(List.of(com.myplatform.backend.dartfinancial.DartCompany.builder()
                .stockCode(CODE).corpCode("00136378").fiscalMonth(month).build()));
    }

    private static StockQuarterlyFinancial at(String period, String op, String net) {
        YearMonth ym = YearMonth.of(Integer.parseInt(period.substring(0, 4)), Integer.parseInt(period.substring(4)));
        return StockQuarterlyFinancial.builder().stockCode(CODE).fiscalPeriod(period).periodEnd(ym.atEndOfMonth())
                .cumulative(false).revenue(new BigDecimal("5000")).operatingProfit(new BigDecimal(op)).netIncome(new BigDecimal(net))
                .source(StockQuarterlyFinancial.SOURCE_DART).collectedAt(LocalDateTime.now()).build();
    }

    @Test
    @DisplayName("최신 분기가 200일보다 오래면 제외 — 수집 끊긴 종목의 옛 실적이 매일 붙지 않게")
    void refusesStaleQuarters() {
        // 5·6분기 전 = 15개월 이상 전 → 인접 쌍은 만들어지지만 노후로 탈락
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(9, "9000", "800", "600", false),        // 전년 동기 — 노후 가드가 없으면 점수를 받게(이 테스트가 그 가드만 보게)
                q(8, "10000", "900", "700", false),       // 개별 분기로 판정되게 앞 분기를 채운다
                q(7, "10500", "950", "750", false),
                q(6, "10000", "1000", "800", false),
                q(5, "12000", "1500", "1200", false)));

        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    @Test
    @DisplayName("누적(YTD) 원본은 개별 분기로 환산한 뒤 판정 — 누적 그대로 비교하면 유령 급증")
    void decumulatesBeforeComparing() {
        // 누적: 1분기 10000 / 반기 21000 / 3분기 33000 → 개별 Q2 11000, Q3 12000 (+9.1%)
        // 영업이익 누적 1000 / 2100 / 3600 → 개별 Q2 1100, Q3 1500 (+36.4% = POSITIVE)
        // 전년 동기(작년 3분기)도 누적에서 환산한다: 30000 − 19000 = 11000, 3200 − 1900 = 1300 (< 1500 — 전년 동기보다 늘었다)
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(6, "9000", "900", "700", true),
                q(5, "19000", "1900", "1500", true),
                q(4, "30000", "3200", "2500", true),
                q(3, "42000", "4500", "3500", true),
                q(2, "10000", "1000", "800", true),
                q(1, "21000", "2100", "1700", true),
                q(0, "33000", "3600", "2900", true)));

        List<EarningSurpriseDto> out = service.detectFromQuarterly();

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.POSITIVE);
        // 누적 그대로 비교했다면 3600/2100 = +71.4% 였을 것 — 개별 환산은 +36.4%
        assertThat(out.get(0).getOperatingProfitChangeRate()).isEqualByComparingTo("36.4");
        assertThat(out.get(0).getLatestOperatingProfit()).isEqualByComparingTo("1500");
    }

    @Test
    @DisplayName("분기 데이터가 아예 없으면 빈 목록 — '서프라이즈 0건'과 구분되게 경고 로그가 남는다")
    void emptySourceReturnsEmpty() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of());
        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    @Test
    @DisplayName("기본 설정은 레거시 경로 — 켜는 시점은 사람이 정한다(측정 표본 경계)")
    void defaultsToLegacySource() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(1, "10000", "1000", "800", false),
                q(0, "12000", "1500", "1200", false)));
        // 플래그 미주입 = false → detectEarningSurprises 는 레거시 저장소를 본다
        StockFinancialDataRepository legacy = mock(StockFinancialDataRepository.class);
        when(legacy.findLatestTwoQuartersPerStock()).thenReturn(List.<StockFinancialData>of());
        StockMasterService master = mock(StockMasterService.class);
        EarningSurpriseService s = new EarningSurpriseService(
                legacy, quarterlyRepo, master, mock(TelegramNotificationService.class));

        assertThat(s.detectEarningSurprises()).isEmpty();
        org.mockito.Mockito.verify(legacy).findLatestTwoQuartersPerStock();
        org.mockito.Mockito.verify(quarterlyRepo, org.mockito.Mockito.never()).findAllSince(any());
    }
    @Test
    @DisplayName("2분기 연속 적자 후 흑자 = 진짜 TURNAROUND")
    void consecutiveLossThenProfitIsTurnaround() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", "20", "10", false),       // 전년 동기 — 이보다 늘었다
                q(3, "9500", "30", "20", false),       // 개별 분기로 판정되게 앞 분기를 채운다
                q(2, "10000", "-50", "-40", false),    // prev2 적자
                q(1, "11000", "-20", "-15", false),    // prev 적자
                q(0, "12000", "80", "60", false));     // latest 흑자

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.TURNAROUND);
    }

    @Test
    @DisplayName("한 분기만 적자면 서프라이즈가 아니다 — 실측 209건 중 111건이 이 부류였다")
    void singleQuarterBlipIsNotASurprise() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", "20", "10", false),       // 전년 동기 — 이보다 늘었다(연속 적자 조건만으로 빠지게)
                q(3, "9500", "60", "45", false),       // 개별 분기로 판정되게 앞 분기를 채운다
                q(2, "10000", "70", "55", false),      // prev2 흑자 ← 여기가 차이
                q(1, "11000", "-20", "-15", false),    // prev 적자(한 분기 삐끗)
                q(0, "12000", "80", "60", false));     // latest 흑자

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("연속성 미달이면 변화율 경로로도 안 샌다 — 적자 분모는 성장률이 아니다")
    void blipDoesNotLeakIntoPositivePath() {
        // 100억 적자 → 1억 흑자면 (1-(-100))/100 = +101% 라 POSITIVE cr>=100 으로 20점을 받는다.
        // TURNAROUND 만 막고 변화율 경로를 열어두면 효과가 없다.
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", "0.5", "0.4", false),     // 전년 동기 — 이보다 늘었다(연속 적자 조건만으로 빠지게)
                q(3, "9500", "60", "45", false),       // 개별 분기로 판정되게 앞 분기를 채운다
                q(2, "10000", "70", "55", false),      // prev2 흑자 → 삐끗
                q(1, "11000", "-100", "-80", false),
                q(0, "12000", "1", "1", false));

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("적자와 무관한 POSITIVE 는 그대로 — 연속성 조건이 정상 경로를 건드리지 않는다")
    void normalPositiveIsUntouched() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", "50", "40", false),       // 전년 동기 — 이보다 늘었다
                q(3, "9500", "55", "45", false),       // 개별 분기로 판정되게 앞 분기를 채운다
                q(2, "10000", "60", "50", false),
                q(1, "11000", "100", "80", false),
                q(0, "12000", "150", "120", false));   // +50%

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.POSITIVE);
    }

    // ------------------------------------------------------------------ 전년 동기 확인 (2026-09-29)
    // 직전 분기 대비만 보면 계절성이 "급증"으로 읽힌다 — 1분기가 매년 약한 회사는 2분기마다 서프라이즈가 된다.
    // 2026-09-29 매수후보 1·2등(베뉴지·주성엔지니어링)이 둘 다 그 착시로 실적 20점을 받았다.

    @Test
    @DisplayName("실측 베뉴지 — 직전 분기 대비 +184% 지만 전년 동기(56억)보다 줄었으면(54억) 서프라이즈가 아니다")
    void realVenueGSeasonalSurgeIsNotASurprise() {
        // stock_quarterly_financial 019010 누적 원본 그대로(2025-03 ~ 2026-06). 개별 환산: 2025Q2 56 · 2026Q1 19 · 2026Q2 54
        List<EarningSurpriseDto> out = runWith(
                q(5, "91", "21", "113", true),
                q(4, "208", "77", "220", true),
                q(3, "344", "103", "543", true),
                q(2, "482", "150", "1011", true),
                q(1, "104", "19", "579", true),
                q(0, "230", "73", "2773", true));

        assertThat(out).as("계절성 착시 — 전년 동기 대비 -3.6%").isEmpty();
    }

    @Test
    @DisplayName("주성엔지니어링 패턴 — 2분기 연속 적자 뒤 흑자여도 전년 동기(66억)보다 한참 낮으면(14억) 흑자전환 점수가 아니다")
    void turnaroundBelowYearAgoIsNotASurprise() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "12000", "66", "50", false),       // 전년 동기
                q(3, "11000", "50", "40", false),       // 개별 분기로 판정되게 채운다
                q(2, "9000", "-40", "-30", false),      // prev2 적자
                q(1, "8000", "-70", "-55", false),      // prev 적자
                q(0, "10000", "14", "10", false));      // latest 흑자

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("전년 동기보다도 늘었으면 그대로 서프라이즈 — 변화율은 기존대로 직전 분기 대비")
    void yearOverYearGrowthKeepsSurprise() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "10000", "40", "30", false),       // 전년 동기 40
                q(3, "9500", "30", "25", false),        // 개별 분기로 판정되게 채운다
                q(2, "9200", "25", "20", false),
                q(1, "9000", "19", "15", false),
                q(0, "12000", "54", "40", false));      // 54 > 40

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.POSITIVE);
        assertThat(out.get(0).getOperatingProfitChangeRate()).isEqualByComparingTo("184.2");
    }

    @Test
    @DisplayName("전년 동기가 적자였고 지금 흑자면 전년 동기 대비로도 개선 — 흑자전환 유지")
    void yearAgoLossKeepsTurnaround() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "10000", "-30", "-25", false),     // 전년 동기 적자
                q(3, "10000", "-40", "-30", false),     // 개별 분기로 판정되게 채운다
                q(2, "10000", "-50", "-40", false),
                q(1, "11000", "-20", "-15", false),
                q(0, "12000", "80", "60", false));

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.TURNAROUND);
    }

    @Test
    @DisplayName("영업이익이 없어 순이익으로 판정한 경우 전년 동기 확인도 순이익으로")
    void netIncomeFallbackUsesNetIncomeYearOverYear() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "10000", null, "100", false),      // 전년 동기 순이익 100
                q(3, "10000", null, "70", false),       // 개별 분기로 판정되게 채운다
                q(2, "10000", null, "60", false),
                q(1, "10000", null, "50", false),
                q(0, "10000", null, "90", false));      // 직전 대비 +80%, 전년 동기 대비 -10%

        assertThat(out).isEmpty();
    }

    // ------------------------------------------------------------------ 전년 동기 모름 = 미채점 (2026-11-12)
    // 9/29 엔 '전년 동기 자료가 없으면 종전대로 통과'였다. 기술·수급 축은 모르면 미채점인데 실적만 모르는 채로 최고 20점을 줬다.

    /** 운영 12/28 펄어비스(263750) 3분기 206.65억 — 작년에 낸 3분기는 106.19억, 올해 보고서의 비교 칸은 227.1억이다. */
    @Test
    @DisplayName("재현: 작년 분기를 다시 적은 회사는 그 값으로 전년 동기를 본다 — 207억은 작년 106억보다 는 것이 아니라 227억보다 준 것이다")
    void restatedYearAgoQuarterDecides() {
        StockQuarterlyFinancial latest = dart(0, "2000", "206.65", "150");
        StockQuarterlyFinancial[] rows = {dart(4, "1800", "106.19", "90"), dart(3, "1700", "120", "95"), dart(2, "1750", "130", "99"),
                dart(1, "1800", "140", "100"), latest};
        assertThat(runWith(rows)).as("비교 칸을 모르면 종전대로 작년에 낸 값").hasSize(1);

        latest.setYearAgoOperatingProfit(new BigDecimal("227.10"));

        assertThat(runWith(rows)).as("전년 동기보다 줄었다 — 점수를 받는 판정이 아니다").isEmpty();
    }

    @Test
    @DisplayName("재현: 다시 적은 작년 값으로는 늘었으면 판정이 생긴다 — 신원(017000) 46.24억은 작년 58.8억이 아니라 33.47억과 견준다")
    void restatedYearAgoQuarterCanConfirmGrowth() {
        StockQuarterlyFinancial latest = dart(0, "2000", "46.24", "40");
        latest.setYearAgoOperatingProfit(new BigDecimal("33.47"));
        List<EarningSurpriseDto> out = runWith(dart(4, "1800", "58.80", "61"), dart(3, "1700", "20", "15"), dart(2, "1750", "25", "20"),
                dart(1, "1800", "30", "25"), latest);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getYearAgoOperatingProfit()).as("월요일 알림이 읽는 작년 값도 같다").isEqualByComparingTo("33.47");
    }

    @Test
    @DisplayName("작년 분기 행이 없는 종목은 비교 칸을 알아도 판정을 만들지 않는다 — 추천 후보를 넓히는 일은 따로 정한다")
    void comparativeColumnAloneDoesNotCreateAnAward() {
        StockQuarterlyFinancial latest = dart(0, "12000", "150", "120");
        latest.setYearAgoOperatingProfit(new BigDecimal("70"));

        assertThat(runWith(dart(3, "10000", "80", "60"), dart(2, "10500", "90", "70"), dart(1, "11000", "100", "80"), latest)).isEmpty();
    }

    @Test
    @DisplayName("전년 동기 자료가 없으면 점수를 주는 판정을 만들지 않는다 — 모르면 미채점(상장 1년 미만·분기 누락)")
    void missingYearAgoBaseMakesNoAward() {
        List<EarningSurpriseDto> out = runWith(
                q(3, "10000", "80", "60", false),       // 개별 분기로 판정되게 채운다(전년 동기 q(4)는 일부러 없다)
                q(2, "10500", "90", "70", false),
                q(1, "11000", "100", "80", false),
                q(0, "12000", "150", "120", false));    // 직전 대비 +50% — 전년 동기는 모른다

        assertThat(out).as("전년 동기를 모르면 실적 점수를 받는 판정이 없다").isEmpty();
    }

    @Test
    @DisplayName("실측 티엠씨(217590) — 2025-03 분기 행이 없어 전년 동기를 못 구하면 '개선 +37.6%'(12점)를 주지 않는다")
    void realTmcMissingQuarterMakesNoAward() {
        // 운영 저장 값(2026-11-12): KIS 누적 202406·202409·202412·202506·202509(202503 없음) + DART 개별 202512·202603·202606.
        // 202506 누적은 앞 분기(202503)가 없어 개별로 환산되지 않는다 → 전년 동기(202506) 모름.
        // 공개 수치로는 전년 동기 영업이익이 더 컸다(나중 보고서의 비교 칸: 2025 반기 누적 71.20 − 1분기 48.55 = 22.65억 > 13.42억).
        List<EarningSurpriseDto> out = runWith(
                q(8, "1979.00", "106.00", "64.00", true),
                q(7, "2840.00", "132.00", "54.00", true),
                q(6, "3757.00", "109.00", "92.00", true),
                q(4, "1852.00", "71.00", "13.00", true),
                q(3, "2650.00", "85.00", "25.00", true),
                dart(2, "758.90", "-21.04", "-30.65"),
                dart(1, "939.49", "9.75", "18.36"),
                dart(0, "1063.51", "13.42", "17.73"));

        assertThat(out).as("9.75억 → 13.42억(+37.6%)이지만 전년 동기를 모른다").isEmpty();
    }

    @Test
    @DisplayName("재현 계산 앤로보틱스(138360) — 저장된 분기 값으로는 '흑자전환', 반기보고서 기준 1·2분기로는 점수를 받는 판정이 아니다")
    void realNRoboticsTurnaroundDependsOnWhichReportSaysFirstQuarter() {
        // 운영 저장 값(2026-11-12, DART 로 채운 개별 분기). 1분기는 1분기 보고서 값, 2분기 = 반기 누적 − 그 값.
        StockQuarterlyFinancial[] older = {
                dart(7, "103.43", "9.16", "131.04"), dart(6, "67.39", "-1.50", "-66.27"),
                dart(5, "10.89", "-10.92", "30.38"), dart(4, "44.43", "-2.74", "14.46"),
                dart(3, "111.59", "22.92", "18.12"), dart(2, "66.80", "-3.45", "5.66")};

        List<StockQuarterlyFinancial> stored = new java.util.ArrayList<>(List.of(older));
        stored.add(dart(1, "23.85", "-1.11", "56.32"));
        stored.add(dart(0, "143.72", "4.87", "-12.48"));
        List<EarningSurpriseDto> asStored = runWith(stored.toArray(new StockQuarterlyFinancial[0]));
        assertThat(asStored).hasSize(1);
        assertThat(asStored.get(0).getSurpriseType()).as("−3.45 → −1.11 → 4.87: 2분기 연속 적자 뒤 흑자(실적 20점)")
                .isEqualTo(SurpriseType.TURNAROUND);

        // 반기보고서 기준(DartQuarterly.latestBasisQuarters — 공개 수치 2분기 매출 77억·영업이익 0억): 1분기 90.57·3.76, 2분기 77.00·0.00
        List<StockQuarterlyFinancial> restated = new java.util.ArrayList<>(List.of(older));
        restated.add(dart(1, "90.57", "3.76", "56.32"));
        restated.add(dart(0, "77.00", "0.00", "-12.48"));
        List<EarningSurpriseDto> asRestated = runWith(restated.toArray(new StockQuarterlyFinancial[0]));
        assertThat(asRestated).as("1분기가 이미 흑자 — 흑자전환도 급증도 아니다")
                .noneMatch(EarningSurpriseService::awardsPoints);
    }

    @Test
    @DisplayName("전년 동기를 몰라도 NEGATIVE 판정은 그대로 — 점수와 무관한 쪽은 손대지 않는다")
    void missingYearAgoKeepsNegative() {
        List<EarningSurpriseDto> out = runWith(
                q(3, "10000", "200", "150", false),
                q(2, "10000", "200", "150", false),
                q(1, "10000", "200", "150", false),
                q(0, "10000", "100", "80", false));     // 직전 대비 -50%, 전년 동기 없음

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.NEGATIVE);
    }

    @Test
    @DisplayName("전년 동기 대비 하락은 NEGATIVE 판정에는 손대지 않는다 — 점수를 주는 쪽만 확인한다")
    void negativeSurpriseIsUntouched() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "10000", "200", "150", false),
                q(3, "10000", "200", "150", false),     // 개별 분기로 판정되게 채운다
                q(2, "10000", "200", "150", false),
                q(1, "10000", "200", "150", false),
                q(0, "10000", "100", "80", false));     // 직전 대비 -50%

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.NEGATIVE);
    }

    /** 분기 행을 넣고 detectFromQuarterly 를 돌린다. */
    private List<EarningSurpriseDto> runWith(StockQuarterlyFinancial... rows) {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(rows));
        return service.detectFromQuarterly();
    }

    @Test
    @DisplayName("재현: 누적 여부를 판정 못 한 신규 상장 종목(분기 3개)은 서프라이즈를 만들지 않는다 — 반기 누적 21 vs 1분기 10 = 가짜 +110%")
    void undecidedNewListingMakesNoSurprise() {
        when(quarterlyRepo.findAllSince(any())).thenReturn(List.of(
                q(4, "90", "9", "7", false),       // 전년 동기 — 판정 불가 규칙이 없으면 점수를 받게(인접 쌍은 여전히 2개라 판정 불가)
                q(2, "400", "40", "30", false),    // 직전 사업연도 연간
                q(1, "100", "10", "8", false),     // 1분기
                q(0, "210", "21", "17", false)));  // 반기 누적 — 2분기 단독은 11

        assertThat(service.detectFromQuarterly()).isEmpty();
    }

    // 2026-10-19: 영업이익으로 비교할 수 없으면(결측·직전 정확히 0) 순이익으로 판정하는데, 그 흑자전환은 연속 적자 조건을 건너뛰었다
    // (8/28 에 영업이익 경로에서 막은 '한 분기 삐끗 = 최고점 20점'이 형제 경로에 남아 있었다)

    @Test
    @DisplayName("재현: 순이익으로 판정할 때도 한 분기만 적자면 흑자전환이 아니다")
    void netIncomeTurnaroundNeedsConsecutiveLoss() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", null, "5", false),        // 전년 동기 순이익 — 이보다 늘었다(연속 적자 조건만으로 빠지게)
                q(3, "9500", null, "25", false),       // 개별 분기로 판정되게 채운다
                q(2, "10000", null, "30", false),      // prev2 흑자
                q(1, "11000", null, "-5", false),      // prev 적자(한 분기 삐끗)
                q(0, "12000", null, "8", false));      // latest 흑자

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("순이익 기준도 2분기 연속 적자 뒤 흑자면 흑자전환")
    void netIncomeConsecutiveLossIsTurnaround() {
        List<EarningSurpriseDto> out = runWith(
                q(4, "9000", null, "5", false),        // 전년 동기 순이익 — 이보다 늘었다
                q(3, "9500", null, "25", false),
                q(2, "10000", null, "-30", false),     // prev2 적자
                q(1, "11000", null, "-5", false),      // prev 적자
                q(0, "12000", null, "8", false));      // latest 흑자

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSurpriseType()).isEqualTo(SurpriseType.TURNAROUND);
    }
}
