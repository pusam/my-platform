package com.myplatform.backend.service;

import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartControllingFinancial;
import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.dto.EarningSurpriseDto.SurpriseType;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/**
 * 어닝 서프라이즈 감지 서비스 — 영업이익(없으면 순이익) 전분기 대비 ±20% / 적자→흑자 전환.
 * 분기 경로에서 점수를 주는 판정(POSITIVE·TURNAROUND)은 <b>전년 동기보다도 좋아졌을 때만</b> 남긴다(2026-09-29,
 * {@link #improvedYearOverYear} — 직전 분기 대비만 보면 계절성이 "급증"으로 읽힌다).
 *
 * <h3>입력 경로가 둘이다 (AUDIT 2026-08-21 R1)</h3>
 * <ul>
 *   <li><b>레거시</b> {@code stock_financial_data} — 이름과 달리 <b>일별 스냅샷</b>이다.
 *       매일 {@code reportDate=오늘} 로 TTM 합이 한 행씩 쌓이므로 "최신 2행"은 사실
 *       <b>오늘 vs 어제</b>이고, TTM 은 하루 사이 거의 안 변해 변화율 ≈ 0 →
 *       서프라이즈가 사실상 발생하지 않는다(= earnings 카테고리 死). 인접분기 가드(≤120일)는
 *       gap=1 이라 그대로 통과하고, {@code isEarningsReportFresh(200일)} 도
 *       reportDate 가 항상 오늘이라 no-op 이었다.</li>
 *   <li><b>분기</b> {@code stock_quarterly_financial} — KIS 손익계산서의 {@code stac_yymm}
 *       단위 원본. 비교가 진짜 "전분기 대비"가 되고 신선도 가드도 의미를 갖는다.</li>
 * </ul>
 *
 * <p><b>전환은 설정 한 줄</b>({@code recommendation.earnings.quarterly-source}, 기본 false).
 * 켜면 composite 의 earnings 입력이 실제로 살아나 <b>점수·후보 수가 움직인다</b> — 그래서
 * 수급 캡(P1-6)과 같은 방식으로 가역 플래그를 두고, 켜는 시점을 사람이 정해 기록한다
 * (측정 표본의 경계가 되기 때문). 판정 산식(임계 ±20%, POSITIVE 는 흑자 필수)은 두 경로가
 * <b>같은 함수</b>({@code classify})를 쓴다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EarningSurpriseService {

    private final StockFinancialDataRepository financialDataRepository;
    private final StockQuarterlyFinancialRepository quarterlyRepository;
    private final StockMasterService stockMasterService;
    private final TelegramNotificationService telegramService;

    /** 결산월 — 최신 분기의 다음 보고서가 언제까지 나와야 하는지 안다({@link QuarterlyFinancials#isSuperseded}). 없으면 모르는 것으로 본다. */
    @Autowired(required = false)
    DartCompanyRepository dartCompanyRepository;

    /** 분기 보고서의 접수일 — 월요일 알림이 새로 나온 실적과 우리가 다시 읽었을 뿐인 실적을 가른다. 없으면 모르는 것으로 본다. */
    @Autowired(required = false)
    private DartControllingFinancialRepository dartReportRepository;

    /** 이름을 올린 종목의 최근 위험 공시 한 줄(§4b.9, 2026-12-24) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @Autowired(required = false)
    private RiskManagementService riskManagementService;

    /** 이름을 올린 종목의 '거래 적음' 한 줄(§4b.9, 2026-12-28) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @Autowired(required = false)
    private ValueTradedValueService tradedValueService;

    /** 거래정지·상폐 종목은 알림에 올리지 않는다(§4.9). 없으면(단위 테스트) 거르지 않는다. */
    @Autowired(required = false)
    private StockStatusService stockStatusService;

    /** 월요일 실적 알림이 마지막으로 닿은 날 — 못 보낸 주의 실적을 다음 알림이 이어받는다. 없으면(단위 테스트) 달력대로다. */
    @Autowired(required = false)
    private RedisCacheService redisCacheService;
    private static final String DELIVERED = "earnings-alert-delivered";

    java.time.Clock clock = java.time.Clock.systemDefaultZone();

    /**
     * true 면 분기 원본 테이블을 입력으로 쓴다(R1 의 실제 수정). 기본 false = 레거시 경로 유지.
     *
     * <p>가역 플래그인 이유: 켜는 순간 earnings 가 살아나 composite 총점·validCount·후보 수가
     * 동시에 움직인다. 되돌릴 수 없는 변경으로 배포하면 "언제부터의 표본이 현재 산식인가"를
     * 나중에 특정할 수 없다.
     */
    @Value("${recommendation.earnings.quarterly-source:false}")
    private boolean useQuarterlySource;

    // 서프라이즈 임계값: 영업이익 변화율 ±20%
    private static final BigDecimal SURPRISE_THRESHOLD = new BigDecimal("20");
    private static final BigDecimal NEGATIVE_SURPRISE_THRESHOLD = new BigDecimal("-20");

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    // 캐시: 일별 갱신
    private volatile List<EarningSurpriseDto> cachedSurprises = new ArrayList<>();
    private volatile LocalDate cacheDate = null;

    /**
     * 어닝 서프라이즈 감지 — 소스는 {@code useQuarterlySource} 가 고른다(클래스 주석 참조).
     *
     * <p>당일 캐시. 단 <b>빈 결과는 캐시로 서빙하지 않는다</b>(위 조건의 {@code !isEmpty()}) —
     * "감지 실패"와 "서프라이즈 없음"이 하루 종일 구분 안 되는 상태로 굳는 것을 막는다(§4c).
     */
    public List<EarningSurpriseDto> detectEarningSurprises() {
        // 당일 캐시 사용
        if (cacheDate != null && cacheDate.equals(LocalDate.now()) && !cachedSurprises.isEmpty()) {
            log.debug("[어닝서프라이즈] 캐시 사용 - {}건", cachedSurprises.size());
            return cachedSurprises;
        }

        log.info("[어닝서프라이즈] 감지 시작 (소스: {})", useQuarterlySource ? "분기원본" : "일별스냅샷(레거시)");
        List<EarningSurpriseDto> surprises =
                useQuarterlySource ? detectFromQuarterly() : detectFromDailySnapshots();

        // 영업이익 변화율 절대값 기준 내림차순 정렬
        surprises.sort((a, b) -> {
            BigDecimal absA = a.getOperatingProfitChangeRate() != null
                    ? a.getOperatingProfitChangeRate().abs() : BigDecimal.ZERO;
            BigDecimal absB = b.getOperatingProfitChangeRate() != null
                    ? b.getOperatingProfitChangeRate().abs() : BigDecimal.ZERO;
            return absB.compareTo(absA);
        });

        cachedSurprises = surprises;
        cacheDate = LocalDate.now();

        log.info("[어닝서프라이즈] 감지 완료 - 총 {}건 (포지티브: {}, 네거티브: {}, 턴어라운드: {})",
                surprises.size(),
                surprises.stream().filter(x -> x.getSurpriseType() == SurpriseType.POSITIVE).count(),
                surprises.stream().filter(x -> x.getSurpriseType() == SurpriseType.NEGATIVE).count(),
                surprises.stream().filter(x -> x.getSurpriseType() == SurpriseType.TURNAROUND).count());
        return surprises;
    }

    /**
     * 분기 원본 경로 (R1 수정본) — {@code stock_quarterly_financial} 기준.
     *
     * <p>레거시와 다른 점: ① 비교 대상이 <b>정확히 3개월 차이</b>인 인접 분기(≤120일 근사 아님)
     * ② 누적(YTD) 원본은 개별 분기로 환산하되 <b>환산 불가면 제외</b>
     * ③ 최신 분기가 {@link #QUARTER_MAX_AGE_DAYS} 보다 오래됐거나 그 다음 분기의 보고서 기한이 지났으면 제외(수집 중단 종목의 옛 실적이
     * 매일 "오늘의 흑자전환"으로 붙는 것 차단 — 레거시에선 reportDate 가 항상 오늘이라 불가능했다).
     */
    List<EarningSurpriseDto> detectFromQuarterly() {
        List<EarningSurpriseDto> surprises = new ArrayList<>();
        LocalDate today = LocalDate.now(clock);

        List<StockQuarterlyFinancial> rows = quarterlyRepository.findAllSince(today.minusMonths(QUARTER_LOOKBACK_MONTHS));
        if (rows == null || rows.isEmpty()) {
            log.warn("[어닝서프라이즈] 분기 재무 데이터 없음 — 수집 배치 확인 필요(§4c: '서프라이즈 0건'과 다름)");
            return surprises;
        }

        Map<String, List<StockQuarterlyFinancial>> byStock = rows.stream()
                .collect(Collectors.groupingBy(StockQuarterlyFinancial::getStockCode));

        Map<String, Integer> fiscalMonths = fiscalMonths();
        int stale = 0, notEnough = 0, seasonal = 0, noYearAgo = 0;
        for (Map.Entry<String, List<StockQuarterlyFinancial>> e : byStock.entrySet()) {
            List<QuarterlyFinancials.Figures> individuals = QuarterlyFinancials.usableFromStored(e.getValue());
            QuarterlyFinancials.Figures[] pair = QuarterlyFinancials.latestAdjacentPair(individuals);
            if (pair == null) { notEnough++; continue; }

            if (outdated(pair[0].periodEnd(), fiscalMonths.get(e.getKey()), today)) { stale++; continue; }

            // 연속 적자 판정용 — 3분기 연속을 못 구하면 null(실측 0건)
            QuarterlyFinancials.Figures[] triple = QuarterlyFinancials.latestAdjacentTriple(individuals);
            BigDecimal prev2Op = (triple == null) ? null : triple[2].operatingProfit();
            BigDecimal prev2Net = (triple == null) ? null : triple[2].netIncome();

            String code = e.getKey();
            String name = stockMasterService.getNameOrDefault(code, code);
            String market = stockMasterService.getMarket(code);
            EarningSurpriseDto dto = classifyQuarterly(
                    toPeriod(code, name, market, pair[0]),
                    toPeriod(code, name, market, pair[1]),
                    prev2Op, prev2Net);
            if (dto == null) continue;
            // 작년 분기를 아는 종목만 견준다 — 비교 칸은 그 값을 바로잡는 데만 쓰고, 작년 분기 행이 없는 종목(상장 1년 미만)은 종전대로 판정하지 않는다
            QuarterlyFinancials.Figures yearAgo = QuarterlyFinancials.sameQuarterYearAgo(individuals, pair[0]);
            if (yearAgo != null) {
                yearAgo = QuarterlyFinancials.comparableYearAgo(e.getValue(), individuals, pair[0]);
                dto.setYearAgoOperatingProfit(yearAgo.operatingProfit());
                dto.setYearAgoNetIncome(yearAgo.netIncome());
            }
            dto.setLatestCollectedOn(collectedOn(e.getValue(), pair[0].periodEnd()));

            // 점수를 주는 판정은 전년 동기보다 좋아진 것이 확인될 때만(2026-09-29 · 2026-11-12) — 직전 분기 대비 급증이 계절성 착시일 수 있다.
            // 전년 동기를 모르면 점수를 주지 않는다(판정 없음 = 실적 미채점). 9/29 엔 모르면 통과였는데, 모르는 채로 최고 20점이 나갔다.
            if (awardsPoints(dto)) {
                Boolean improved = improvedYearOverYear(pair[0], yearAgo);
                if (Boolean.FALSE.equals(improved)) { seasonal++; continue; }
                if (!confirmedYearOverYear(improved)) { noYearAgo++; continue; }
            }
            surprises.add(dto);
        }

        log.info("[어닝서프라이즈] 분기원본 - 종목 {}개 중 판정 {}건 (점수 받는 판정 {}, 인접2분기 미확보 {}, 노후 {}, "
                        + "전년 동기보다 나빠 제외 {}, 전년 동기를 몰라 미채점 {})",
                byStock.size(), surprises.size(), countScoring(surprises), notEnough, stale, seasonal, noYearAgo);
        return surprises;
    }

    /** 그 분기 실적이 들어온 날 — 값이 바뀌어 다시 저장된 날(정정)도 새로 들어온 것으로 본다. 모르면 null. */
    private static LocalDate collectedOn(List<StockQuarterlyFinancial> rows, LocalDate periodEnd) {
        return rows.stream().filter(r -> periodEnd.equals(r.getPeriodEnd()) && r.getCollectedAt() != null)
                .map(r -> r.getCollectedAt().toLocalDate()).max(LocalDate::compareTo).orElse(null);
    }

    /** 그 분기가 '최신 실적'이라 하기엔 묵었는가 — 200일이 넘었거나, 다음 분기 보고서 기한이 지났는데 그 분기를 모른다(§4c.69). */
    static boolean outdated(LocalDate periodEnd, Integer fiscalMonth, LocalDate today) {
        return periodEnd.isBefore(today.minusDays(QUARTER_MAX_AGE_DAYS))
                || QuarterlyFinancials.isSuperseded(periodEnd, fiscalMonth, today);
    }

    /** 종목별 결산월 — 조회에 실패하면 빈 표(모름 = 긴 기한으로 본다). */
    private Map<String, Integer> fiscalMonths() {
        Map<String, Integer> out = new HashMap<>();
        if (dartCompanyRepository == null) return out;
        try {
            for (DartCompany company : dartCompanyRepository.findAll()) {
                if (company.getFiscalMonth() != null) out.put(company.getStockCode(), Integer.parseInt(company.getFiscalMonth()));
            }
        } catch (Exception e) {
            log.warn("[어닝서프라이즈] 결산월 조회 실패 — 다음 보고서 기한을 길게 본다: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 점수를 주는 판정(POSITIVE·TURNAROUND)을 남겨도 되는가 — 전년 동기보다 늘었다는 것이 <b>확인됐을 때만</b>(2026-11-12).
     *
     * <p>{@link #improvedYearOverYear} 의 null(전년 동기 분기·지표를 모름)을 9/29 에는 통과시켰다("결측은 차단 근거가 아니다").
     * 그런데 기술·수급 축은 모르면 미채점인데 실적만 모르는 채로 최고 20점을 줬다 — 2026-11-11 운영 11종목(거래대금 하한 안 5).
     * 티엠씨(217590)는 2025-03 분기 행이 빠져 전년 동기를 못 구했고 '개선 12점'을 받았지만 공개 수치로는 전년 동기보다 나빴다.
     * 모르면 판정을 만들지 않는다 — 그 종목의 실적 축은 다른 '판정 없음'과 똑같이 미채점이다(0 점으로 적지 않는다).
     */
    static boolean confirmedYearOverYear(Boolean improved) {
        return Boolean.TRUE.equals(improved);
    }

    /** composite 실적 점수를 받는 판정인가 — 전년 동기 확인은 이 둘에만 건다(NEGATIVE 는 점수와 무관). */
    static boolean awardsPoints(EarningSurpriseDto dto) {
        return dto.getSurpriseType() == SurpriseType.POSITIVE || dto.getSurpriseType() == SurpriseType.TURNAROUND;
    }

    /**
     * 전년 동기 대비 개선 여부 — 순수 함수(2026-09-29).
     *
     * <h4>왜</h4>
     * 판정은 직전 분기 대비라 <b>계절성</b>이 서프라이즈로 둔갑했다. 2026-09-29 운영 실측: 실적 만점(20점)
     * 410종목 중 136종목이 전년 동기 대비로는 개선이 아니었고, 그날 매수후보 1·2등이 둘 다 그 경우였다 —
     * 베뉴지(직전 19억 → 54억 +184%, 전년 동기 56억) · 주성엔지니어링(직전 -70억 → 14억 "흑자전환", 전년 동기 66억).
     * 두 종목 모두 실적 20점이 빠지면 35점이라 후보가 아니다.
     *
     * <p>변화율·임계(±20%)·흑자전환 연속성 규칙은 그대로 두고, <b>전년 동기보다 나빠진 경우만 뺀다</b>
     * (사용자 결정 2026-09-29: "+20% 이상"보다 느슨한 "증가" 기준 — 계절성 착시만 걸러내는 최소 변경).
     * 비교 대상은 판정과 같은 지표(영업이익, 둘 다 없으면 순이익).
     *
     * @return TRUE 개선(적자→흑자 포함) · FALSE 같거나 악화 · null 판정 불가(전년 동기 분기·지표 결측) —
     *         null 도 점수를 받지 못한다({@link #confirmedYearOverYear}, 2026-11-12 정정 — 9/29 엔 종전대로 통과시켰다)
     */
    static Boolean improvedYearOverYear(QuarterlyFinancials.Figures latest, QuarterlyFinancials.Figures yearAgo) {
        if (latest == null || yearAgo == null) return null;
        BigDecimal now = null, then = null;
        if (latest.operatingProfit() != null && yearAgo.operatingProfit() != null) {
            now = latest.operatingProfit();
            then = yearAgo.operatingProfit();
        } else if (latest.netIncome() != null && yearAgo.netIncome() != null) {
            now = latest.netIncome();
            then = yearAgo.netIncome();
        }
        if (now == null) return null;
        return now.compareTo(then) > 0;
    }

    private static Period toPeriod(String code, String name, String market,
                                   QuarterlyFinancials.Figures f) {
        return new Period(code, name, market, f.periodEnd(),
                f.revenue(), f.operatingProfit(), f.netIncome());
    }

    /** 레거시 경로 — 일별 스냅샷 테이블(위 클래스 주석 참조. R1 로 사실상 死). */
    private List<EarningSurpriseDto> detectFromDailySnapshots() {
        List<EarningSurpriseDto> surprises = new ArrayList<>();
        try {
            // 최근 2개 분기 데이터 조회
            List<StockFinancialData> allData = financialDataRepository.findLatestTwoQuartersPerStock();

            if (allData == null || allData.isEmpty()) {
                log.warn("[어닝서프라이즈] 재무 데이터 없음");
                return surprises;
            }

            // 종목별 그룹화
            Map<String, List<StockFinancialData>> groupedByStock = allData.stream()
                    .collect(Collectors.groupingBy(StockFinancialData::getStockCode));

            for (Map.Entry<String, List<StockFinancialData>> entry : groupedByStock.entrySet()) {
                List<StockFinancialData> quarters = entry.getValue();

                // 2개 분기 데이터가 있어야 비교 가능
                if (quarters.size() < 2) continue;

                // reportDate 내림차순 정렬 (최신이 먼저)
                quarters.sort((a, b) -> b.getReportDate().compareTo(a.getReportDate()));

                StockFinancialData latest = quarters.get(0);
                StockFinancialData previous = quarters.get(1);

                EarningSurpriseDto surprise = analyzeQuarters(latest, previous);
                if (surprise != null) {
                    surprises.add(surprise);
                }
            }

        } catch (Exception e) {
            log.error("[어닝서프라이즈] 감지 실패: {}", e.getMessage(), e);
        }

        return surprises;
    }

    /**
     * 분기 원본을 거슬러 올릴 개월 수 — 누적 환산엔 직전 분기가 필요해 넉넉히 잡는다.
     * 전년 동기 확인(2026-09-29)은 "최신 분기 − 12개월"의 개별 값이 필요하고 그 환산엔 다시 3개월 전 누적이
     * 필요해 최신 분기 기준 15개월 + 공시 지연까지 덮어야 한다 — 18 이면 늦게 공시한 종목이 빠져 24 로 올렸다.
     */
    private static final int QUARTER_LOOKBACK_MONTHS = 24;

    /**
     * 최신 분기가 이보다 오래면 판정 제외.
     *
     * <p>{@code RecommendationService.EARNINGS_MAX_AGE_DAYS} 와 같은 값(200)으로 맞춰 뒀다 —
     * 한국 분기 공시 주기(분기말 + 45일 내외) 상 200일이면 정상 종목은 절대 안 걸리고,
     * 수집이 끊긴 종목만 걸린다. 이 서비스에도 두는 이유는 텔레그램 알림·
     * {@code getPositiveSurpriseStockCodes()} 처럼 <b>추천 경로를 안 거치는 소비자</b>가 있기 때문.
     */
    static final int QUARTER_MAX_AGE_DAYS = 200;

    /**
     * 두 경로가 공유하는 비교 단위 — 어느 테이블에서 왔는지와 무관한 "한 시점의 실적 3종".
     */
    record Period(String stockCode, String stockName, String market, LocalDate periodEnd,
                  BigDecimal revenue, BigDecimal operatingProfit, BigDecimal netIncome) {}

    /** "전분기 대비" 비교로 인정하는 최대 reportDate 간격(일). 인접 분기 ≈ 90~92일. */
    private static final long MAX_QUARTER_GAP_DAYS = 120;

    /**
     * 두 분기 데이터 비교 분석 — package-private (EarningSurpriseClassifyTest).
     */
    EarningSurpriseDto analyzeQuarters(StockFinancialData latest, StockFinancialData previous) {
        // 인접 분기 가드(2026-07-28): 간격이 분기(≤120일)를 넘으면 연간 행(레거시 365일)이나
        // 결측 분기 건너뛴 비교 — "전분기 대비" 가 아니고 변화율이 뻥튀기되므로 스킵(§4c).
        if (latest.getReportDate() == null || previous.getReportDate() == null) return null;
        long gapDays = java.time.temporal.ChronoUnit.DAYS.between(
                previous.getReportDate(), latest.getReportDate());
        if (gapDays <= 0 || gapDays > MAX_QUARTER_GAP_DAYS) return null;

        return classify(
                new Period(latest.getStockCode(), latest.getStockName(), latest.getMarket(),
                        latest.getReportDate(), latest.getRevenue(),
                        latest.getOperatingProfit(), latest.getNetIncome()),
                new Period(previous.getStockCode(), previous.getStockName(), previous.getMarket(),
                        previous.getReportDate(), previous.getRevenue(),
                        previous.getOperatingProfit(), previous.getNetIncome()));
    }

    /**
     * 분기 경로 전용 분류 — <b>TURNAROUND 에 연속 적자 조건</b>을 건다(2026-08-28, 후보안 (나)).
     *
     * <h4>왜</h4>
     * 실측: TURNAROUND 209건 중 <b>111건(53%)이 "한 분기만 적자"</b>였다. 그건 턴어라운드가 아니라
     * 실적이 들쭉날쭉한 회사고, 그런데도 <b>최고점 20점</b>을 받고 있었다
     * (임계 20%를 겨우 넘긴 POSITIVE 는 8점인데 그 2.5배).
     *
     * <h4>왜 "조건 추가"가 아니라 "제외"인가</h4>
     * TURNAROUND 만 막으면 효과가 없다. {@code prevOp < 0} 이면 변화율이
     * {@code (latest − prev) / |prev|} 라 <b>적자 규모가 분모</b>가 되어,
     * 100억 적자 → 1억 흑자가 +101% 로 나오고 POSITIVE 경로에서 똑같이 20점을 받는다.
     * <b>적자를 기준으로 한 변화율은 성장률이 아니다</b> — 얼마나 깊이 잃었는지의 함수일 뿐이다.
     * 그래서 연속성 미달이면 변화율로 재분류하지 않고 <b>서프라이즈에서 뺀다.</b>
     *
     * <h4>레거시 경로는 무변경</h4>
     * 일별 스냅샷 경로는 3분기를 못 구하므로 {@link #classify} 를 그대로 쓴다.
     * 지금 살아 있는 건 레거시라, 이 변경은 <b>플래그를 켤 때만</b> 효과가 생긴다.
     *
     * @param prev2Op 직전의 직전 분기 영업이익. null = 3분기 연속 미확보(실측 0건)
     * @param prev2Net 직전의 직전 분기 순이익 — 영업이익으로 비교할 수 없어 순이익으로 판정할 때의 같은 조건(2026-10-19)
     */
    EarningSurpriseDto classifyQuarterly(Period latest, Period previous, BigDecimal prev2Op, BigDecimal prev2Net) {
        BigDecimal latestOp = latest.operatingProfit();
        BigDecimal prevOp = previous.operatingProfit();

        boolean lossToProfit = latestOp != null && prevOp != null
                && prevOp.signum() < 0 && latestOp.signum() > 0;
        if (lossToProfit && (prev2Op == null || prev2Op.signum() >= 0)) {
            // 한 분기 삐끗이거나 연속성 확인 불가 — 근거 없이 최고점을 주지 않는다(§4c).
            return null;
        }
        // 영업이익으로 비교할 수 없으면(어느 쪽이 없거나 직전이 정확히 0) classify 는 순이익으로 판정한다 — 그 흑자전환에도 같은
        // 연속 적자 조건을 건다(2026-10-19). 예전엔 이 경로가 조건을 건너뛰어 한 분기만 적자여도 순이익 흑자전환 20점을 받았다.
        boolean opComparable = latestOp != null && prevOp != null && prevOp.signum() != 0;
        BigDecimal latestNet = latest.netIncome();
        BigDecimal prevNet = previous.netIncome();
        boolean netLossToProfit = !opComparable && latestNet != null && prevNet != null
                && prevNet.signum() < 0 && latestNet.signum() > 0;
        if (netLossToProfit && (prev2Net == null || prev2Net.signum() >= 0)) {
            return null;
        }
        return classify(latest, previous);
    }

    /**
     * 서프라이즈 분류 — <b>두 입력 경로(일별 스냅샷 / 분기 원본)가 공유하는 단일 산식</b>.
     *
     * <p>여기엔 "비교해도 되는 두 시점인가" 판단이 없다. 그건 호출부의 책임이다
     * (레거시는 ≤120일 근사, 분기 경로는 정확히 3개월). 산식만 한 곳에 두어야
     * 소스를 바꿔도 임계·부호 규칙이 갈라지지 않는다.
     *
     * <p>임계 ±20%, POSITIVE 는 흑자(latest&gt;0) 필수 — 2026-07-28 회귀
     * ({@code EarningSurpriseClassifyTest}) 그대로다.
     */
    EarningSurpriseDto classify(Period latest, Period previous) {
        BigDecimal latestOp = latest.operatingProfit();
        BigDecimal prevOp = previous.operatingProfit();
        BigDecimal latestNet = latest.netIncome();
        BigDecimal prevNet = previous.netIncome();
        BigDecimal latestRev = latest.revenue();
        BigDecimal prevRev = previous.revenue();
        // 영업이익이 둘 다 없으면 비교 불가
        if (latestOp == null && latestNet == null) return null;

        SurpriseType surpriseType = null;
        BigDecimal opChangeRate = null;
        BigDecimal netChangeRate = null;
        BigDecimal revChangeRate = null;
        String summary;

        // 1. 적자→흑자 전환 체크 (영업이익 기준)
        if (latestOp != null && prevOp != null
                && prevOp.compareTo(BigDecimal.ZERO) < 0
                && latestOp.compareTo(BigDecimal.ZERO) > 0) {
            surpriseType = SurpriseType.TURNAROUND;
            opChangeRate = calculateChangeRate(latestOp, prevOp);
            summary = String.format("영업이익 적자→흑자 전환! (%.0f억 → %.0f억)", prevOp, latestOp);
        }
        // 2. 영업이익 변화율 계산
        else if (latestOp != null && prevOp != null
                && prevOp.compareTo(BigDecimal.ZERO) != 0) {
            opChangeRate = calculateChangeRate(latestOp, prevOp);

            // POSITIVE 는 흑자(latest>0) 필수(2026-07-28): 분모가 |prev| 라 적자 축소
            // (-1000억→-100억)도 +90% 로 나와 "실적개선"으로 오분류되던 버그 — 여전히 적자다.
            if (opChangeRate.compareTo(SURPRISE_THRESHOLD) >= 0
                    && latestOp.compareTo(BigDecimal.ZERO) > 0) {
                surpriseType = SurpriseType.POSITIVE;
                summary = String.format("영업이익 %.1f%% 증가 (%.0f억 → %.0f억)",
                        opChangeRate, prevOp, latestOp);
            } else if (opChangeRate.compareTo(NEGATIVE_SURPRISE_THRESHOLD) <= 0) {
                surpriseType = SurpriseType.NEGATIVE;
                summary = String.format("영업이익 %.1f%% 감소 (%.0f억 → %.0f억)",
                        opChangeRate, prevOp, latestOp);
            } else {
                return null; // 임계값 미달 또는 적자 지속(서프라이즈 아님)
            }
        }
        // 3. 영업이익 없으면 순이익으로 대체
        else if (latestNet != null && prevNet != null) {
            // 적자→흑자 전환 (순이익 기준)
            if (prevNet.compareTo(BigDecimal.ZERO) < 0
                    && latestNet.compareTo(BigDecimal.ZERO) > 0) {
                surpriseType = SurpriseType.TURNAROUND;
                netChangeRate = calculateChangeRate(latestNet, prevNet);
                summary = String.format("순이익 적자→흑자 전환! (%.0f억 → %.0f억)", prevNet, latestNet);
            } else if (prevNet.compareTo(BigDecimal.ZERO) != 0) {
                netChangeRate = calculateChangeRate(latestNet, prevNet);
                // 영업이익 경로와 동일 — POSITIVE 는 흑자(latest>0) 필수(적자 축소 오분류 방지)
                if (netChangeRate.compareTo(SURPRISE_THRESHOLD) >= 0
                        && latestNet.compareTo(BigDecimal.ZERO) > 0) {
                    surpriseType = SurpriseType.POSITIVE;
                    summary = String.format("순이익 %.1f%% 증가 (%.0f억 → %.0f억)",
                            netChangeRate, prevNet, latestNet);
                } else if (netChangeRate.compareTo(NEGATIVE_SURPRISE_THRESHOLD) <= 0) {
                    surpriseType = SurpriseType.NEGATIVE;
                    summary = String.format("순이익 %.1f%% 감소 (%.0f억 → %.0f억)",
                            netChangeRate, prevNet, latestNet);
                } else {
                    return null;
                }
            } else {
                return null;
            }
        } else {
            return null;
        }

        // 순이익 변화율 (아직 계산 안 한 경우)
        if (netChangeRate == null && latestNet != null && prevNet != null
                && prevNet.compareTo(BigDecimal.ZERO) != 0) {
            netChangeRate = calculateChangeRate(latestNet, prevNet);
        }

        // 매출 변화율
        if (latestRev != null && prevRev != null && prevRev.compareTo(BigDecimal.ZERO) != 0) {
            revChangeRate = calculateChangeRate(latestRev, prevRev);
        }

        return EarningSurpriseDto.builder()
                .stockCode(latest.stockCode())
                .stockName(latest.stockName())
                .market(latest.market())
                .latestOperatingProfit(latestOp)
                .previousOperatingProfit(prevOp)
                .operatingProfitChangeRate(opChangeRate)
                .latestNetIncome(latestNet)
                .previousNetIncome(prevNet)
                .netIncomeChangeRate(netChangeRate)
                .latestRevenue(latestRev)
                .revenueChangeRate(revChangeRate)
                .latestReportDate(latest.periodEnd())
                .previousReportDate(previous.periodEnd())
                .surpriseType(surpriseType)
                .summary(summary)
                .build();
    }

    /**
     * 변화율 계산 (%)
     */
    private BigDecimal calculateChangeRate(BigDecimal current, BigDecimal previous) {
        if (previous == null || previous.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }
        return current.subtract(previous)
                .divide(previous.abs(), 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(1, RoundingMode.HALF_UP);
    }

    private static final DateTimeFormatter QUARTER_MONTH = DateTimeFormatter.ofPattern("yyyy.MM");
    private static final int ALERT_LIMIT = 10;
    private static final int FILED_WITHIN_DAYS = 30;

    /** 지난번 이 알림이 나간 월요일 — 그날이 휴장이라 쉬었으면 그 전 월요일. */
    public static LocalDate previousAlertDay(LocalDate today, MarketCalendarService calendar) {
        LocalDate d = today.minusWeeks(1);
        while (calendar.isMarketClosed(d) && d.isAfter(today.minusWeeks(5))) d = d.minusWeeks(1);
        return d;
    }

    /**
     * 새 분기 실적 알림(월요일 08:00) — {@code since}(지난번 알림 날)부터 <b>새로 들어온</b> 분기 실적 중 이익이 크게 는 종목만. 없으면 보내지 않는다.
     *
     * <p>분기 실적은 석 달에 한 번 바뀌는데 판정 목록을 그대로 보내, 2026-11-30 부터 12-28 까지 다섯 번의 월요일에 같은 10종목이 같은 순서로
     * 나갔다. 순서도 변화율이라 직전 분기 이익이 0 에 가까운 회사가 늘 맨 위였다(드림텍 1.05억 → 135억 '+12,772%' — 작년 같은 분기는 106억이다).
     * 목록의 판정(직전 분기 +20% 또는 흑자 전환, 작년 같은 분기보다 증가)은 그대로 쓴다.
     */
    public void sendEarningSurpriseAlert(LocalDate previousAlertDay) {
        LocalDate delivered = redisCacheService == null ? null : redisCacheService.get(DELIVERED, "last", LocalDate.class);
        LocalDate since = delivered != null && delivered.isBefore(previousAlertDay) ? delivered : previousAlertDay;
        log.info("[어닝서프라이즈] 텔레그램 알림 시작 — {} 부터 들어온 실적만", since);

        List<EarningSurpriseDto> arrived = newlyReported(detectEarningSurprises(), since).stream()
                .filter(s -> stockStatusService == null || stockStatusService.isActive(s.getStockCode()))
                .collect(Collectors.toList());
        List<EarningSurpriseDto> fresh = arrived.stream().filter(s -> !filedLongAgo(s, since)).collect(Collectors.toList());
        if (fresh.size() < arrived.size()) {
            log.info("[어닝서프라이즈] 접수된 지 오래인 실적 {}건은 뺀다 — 보고서를 다시 읽었거나 처음 받았을 뿐이다", arrived.size() - fresh.size());
        }
        if (fresh.isEmpty()) {
            log.info("[어닝서프라이즈] 새로 들어온 실적 중 이익이 크게 는 종목 없음 - 알림 생략");
            rememberDelivered();
            return;
        }

        List<EarningSurpriseDto> shown = fresh.subList(0, Math.min(ALERT_LIMIT, fresh.size()));
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("<b>\uD83C\uDFAF 새 분기 실적 — 이익이 크게 는 종목 %,d곳%s</b>\n", fresh.size(),
                shown.size() < fresh.size() ? " 중 " + shown.size() + "곳" : ""));
        sb.append(String.format("%d/%d 뒤에 들어온 실적만 · 이익이 많이 는 순\n\n", since.getMonthValue(), since.getDayOfMonth()));

        int idx = 1;
        for (EarningSurpriseDto s : shown) {
            boolean turnaround = s.getSurpriseType() == SurpriseType.TURNAROUND;
            sb.append(String.format("%s <b>%d. %s</b> (%s)%s\n", turnaround ? "\uD83D\uDD04" : "\uD83D\uDCC8", idx++,
                    TelegramNotificationService.escapeHtml(s.getStockName()), s.getStockCode(), turnaround ? " 흑자 전환" : ""));
            if (tradedValueService != null) {
                sb.append(TelegramNotificationService.riskLine(tradedValueService.tradingNote(s.getStockCode())));
            }
            if (riskManagementService != null) {
                sb.append(TelegramNotificationService.riskLine(
                        riskManagementService.recentRiskNote(s.getStockCode(), s.getStockName())));
            }
            sb.append("   ").append(profitLine(s)).append('\n');
            if (s.getLatestRevenue() != null && s.getRevenueChangeRate() != null) {
                sb.append(String.format("   매출 %s (직전 분기보다 %+.1f%%)\n", eok(s.getLatestRevenue()), s.getRevenueChangeRate()));
            }
            if (s.getLatestReportDate() != null) {
                sb.append("   ").append(QUARTER_MONTH.format(s.getLatestReportDate())).append(" 분기\n");
            }
            sb.append("\n");
        }

        sb.append(String.format("⏰ %s\n", LocalDateTime.now().format(TIME_FORMATTER)));
        sb.append("━━━━━━━━━━━━━━━━\n");
        sb.append("\uD83E\uDD16 MyPlatform 실적 알림");

        if (!telegramService.deliverBriefing(sb.toString())) {
            log.warn("[어닝서프라이즈] 텔레그램에 닿지 않았다 — 다음 월요일에 {} 뒤의 실적부터 다시 알린다", since);
            return;
        }
        rememberDelivered();
        log.info("[어닝서프라이즈] 텔레그램 알림 발송 - 새 실적 {}건 중 {}건", fresh.size(), shown.size());
    }

    private void rememberDelivered() {
        if (redisCacheService != null) redisCacheService.put(DELIVERED, "last", LocalDate.now(clock), Duration.ofDays(60));
    }

    /** 이익이 크게 는 판정(증가·흑자 전환) 중 {@code since} 부터 들어온 것 — 늘어난 금액 순. 언제 들어왔는지 모르면 새 실적이라 하지 않는다. 순수. */
    static List<EarningSurpriseDto> newlyReported(List<EarningSurpriseDto> surprises, LocalDate since) {
        return surprises.stream()
                .filter(EarningSurpriseService::awardsPoints)
                .filter(s -> s.getLatestCollectedOn() != null && !s.getLatestCollectedOn().isBefore(since))
                .sorted(java.util.Comparator.comparing(EarningSurpriseService::increase,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .collect(Collectors.toList());
    }

    /**
     * 그 분기 보고서가 접수된 지 오래인가 — {@code since} 보다 {@value #FILED_WITHIN_DAYS}일 넘게 앞이면 새로 나온 실적이 아니다. 저장 시각만으로는
     * 가릴 수 없다: 못 읽던 칸을 다시 읽거나(2026-12-28 약 190건) 새 상장사를 처음 받아도 새로 찍힌다. 접수 뒤 며칠 늦게 읽는 일이 있어 여유를 둔다.
     * 정정해 다시 낸 보고서는 그 접수일이다. 접수일이나 결산월을 모르면 false.
     */
    private boolean filedLongAgo(EarningSurpriseDto s, LocalDate since) {
        if (dartReportRepository == null || dartCompanyRepository == null || s.getLatestReportDate() == null) return false;
        try {
            String fiscalMonth = dartCompanyRepository.findById(s.getStockCode()).map(DartCompany::getFiscalMonth).orElse(null);
            if (fiscalMonth == null) return false;
            LocalDate filedOn = DartControllingFinancial.filedOn(
                    dartReportRepository.findByStockCode(s.getStockCode()), Integer.parseInt(fiscalMonth), s.getLatestReportDate());
            return filedOn != null && filedOn.isBefore(since.minusDays(FILED_WITHIN_DAYS));
        } catch (Exception e) {
            log.warn("[어닝서프라이즈] {} 보고서 접수일 조회 실패 — 새 실적으로 본다: {}", s.getStockCode(), e.getMessage());
            return false;
        }
    }

    /** 판정이 본 이익 — 영업이익, 없으면 순이익({@link #classify} 와 같은 갈래). */
    private static boolean judgedByOperatingProfit(EarningSurpriseDto s) {
        return s.getOperatingProfitChangeRate() != null;
    }

    private static BigDecimal increase(EarningSurpriseDto s) {
        BigDecimal now = judgedByOperatingProfit(s) ? s.getLatestOperatingProfit() : s.getLatestNetIncome();
        BigDecimal before = judgedByOperatingProfit(s) ? s.getPreviousOperatingProfit() : s.getPreviousNetIncome();
        return now == null || before == null ? null : now.subtract(before);
    }

    /** '영업이익 135억 — 직전 분기 1.1억, 작년 같은 분기 106억' — 율은 적지 않는다(직전 분기가 0 에 가까우면 뜻 없이 커진다). */
    private static String profitLine(EarningSurpriseDto s) {
        boolean op = judgedByOperatingProfit(s);
        BigDecimal now = op ? s.getLatestOperatingProfit() : s.getLatestNetIncome();
        BigDecimal before = op ? s.getPreviousOperatingProfit() : s.getPreviousNetIncome();
        BigDecimal yearAgo = op ? s.getYearAgoOperatingProfit() : s.getYearAgoNetIncome();
        if (now == null || before == null) return s.getSummary();
        return (op ? "영업이익 " : "순이익 ") + eok(now) + " — 직전 분기 " + eok(before)
                + (yearAgo == null ? "" : ", 작년 같은 분기 " + eok(yearAgo));
    }

    private static String eok(BigDecimal v) {
        return String.format(v.abs().compareTo(BigDecimal.TEN) < 0 ? "%,.1f억" : "%,.0f억", v);
    }

    /**
     * 서프라이즈 종목의 stockCode Set 반환 (전략 스코어 연동용)
     */
    public Set<String> getPositiveSurpriseStockCodes() {
        return detectEarningSurprises().stream()
                .filter(s -> s.getSurpriseType() == SurpriseType.POSITIVE
                        || s.getSurpriseType() == SurpriseType.TURNAROUND)
                .map(EarningSurpriseDto::getStockCode)
                .collect(Collectors.toSet());
    }

    /**
     * 서프라이즈 유형별 stockCode Map 반환 (전략 스코어 세분화용)
     */
    public Map<String, SurpriseType> getSurpriseTypeMap() {
        return detectEarningSurprises().stream()
                .filter(s -> s.getSurpriseType() == SurpriseType.POSITIVE
                        || s.getSurpriseType() == SurpriseType.TURNAROUND)
                .collect(Collectors.toMap(
                        EarningSurpriseDto::getStockCode,
                        EarningSurpriseDto::getSurpriseType,
                        (a, b) -> a // 중복 시 첫 번째 유지
                ));
    }

    /**
     * 분기 소스 전환 판단용 진단 — <b>집계값만</b> 낸다(종목 코드·이름 미노출).
     *
     * <p>{@code /api/diagnostics/**} 는 permitAll 이고 그 계약이 "시스템 상태 메타데이터만"이다.
     * 서프라이즈 종목 목록은 매매 정보라 여기 실으면 그 계약이 깨진다 — 건수만 낸다.
     *
     * <p>이 진단이 필요한 이유: 플래그를 켜면 composite 의 earnings 입력이 살아나 총점·validCount·
     * 후보 수가 동시에 움직인다. "얼마나 움직이는지"를 <b>켜기 전에</b> 숫자로 보고 결정하려는 것이다.
     *
     * @param compare true 면 두 경로를 실제로 돌려 건수를 비교한다(전 종목 스캔이라 무겁다).
     *                false 면 수집 커버리지만 본다.
     */
    public Map<String, Object> diagnostics(boolean compare) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("quarterlySourceEnabled", useQuarterlySource);
        out.put("activeSource", useQuarterlySource ? "QUARTERLY" : "DAILY_SNAPSHOT_LEGACY");
        out.put("flagKey", "recommendation.earnings.quarterly-source");

        Map<String, Object> coverage = new LinkedHashMap<>();
        try {
            LocalDate since = LocalDate.now().minusMonths(QUARTER_LOOKBACK_MONTHS);
            long stocks = quarterlyRepository.countDistinctStocksSince(since);
            coverage.put("dataAvailable", true);
            coverage.put("distinctStocks", stocks);
            coverage.put("lookbackMonths", QUARTER_LOOKBACK_MONTHS);
            coverage.put("maxPeriodEnd", quarterlyRepository.findMaxPeriodEnd().orElse(null));
            coverage.put("lastCollectedAt", quarterlyRepository.findMaxCollectedAt().orElse(null));
            if (stocks == 0) {
                coverage.put("note", "분기 행 0건 — 수집 배치(08:30/15:38)가 한 번도 안 돌았거나 적재 실패. "
                        + "'서프라이즈 없음'이 아니라 '데이터 없음'이다(§4c). 이 상태로 플래그를 켜면 earnings 는 전멸한다.");
            }
        } catch (Exception e) {
            // §4c — 조회 실패를 0 으로 위장하지 않는다
            coverage.put("dataAvailable", false);
            coverage.put("error", String.valueOf(e.getMessage()));
        }
        out.put("coverage", coverage);

        if (!compare) {
            out.put("comparison", Map.of("skipped", true,
                    "hint", "?compare=true 로 두 경로 건수 비교 (전 종목 스캔이라 수 초 걸린다)"));
            return out;
        }

        Map<String, Object> cmp = new LinkedHashMap<>();
        try {
            List<EarningSurpriseDto> legacy = detectFromDailySnapshots();
            List<EarningSurpriseDto> quarterly = detectFromQuarterly();
            cmp.put("legacyTotal", legacy.size());
            cmp.put("legacyScoring", countScoring(legacy));
            cmp.put("quarterlyTotal", quarterly.size());
            cmp.put("quarterlyScoring", countScoring(quarterly));
            long covered = quarterlyRepository.countDistinctStocksSince(
                    LocalDate.now().minusMonths(QUARTER_LOOKBACK_MONTHS));
            cmp.put("quarterlyThreshold", thresholdSweep(quarterly, covered));
            cmp.put("turnaroundBreakdown", turnaroundBreakdown());
            cmp.put("note", "scoring = POSITIVE+TURNAROUND (composite earnings 8~20점이 붙는 부류). "
                    + "레거시가 0 에 가깝다면 그것이 R1 이 말한 'earnings 死'의 실측이다.");
        } catch (Exception e) {
            cmp.put("error", String.valueOf(e.getMessage()));
        }
        out.put("comparison", cmp);
        return out;
    }

    /**
     * 임계 스윕 — "임계를 X% 로 올리면 몇 종목이 남나".
     *
     * <p><b>왜 필요한가</b>(2026-08-27): 입력이 복구되자 quarterlyScoring 이 916/2,289 = <b>40%</b> 로
     * 나왔다. 40% 에 붙는 신호는 변별력이 없다. ±20% 임계는 <b>거의 안 터지던 입력</b>(~90종목) 위에서
     * 정해진 값이고 제대로 도는 상태로는 튜닝된 적이 없다 — 한국 주식 분기 영업이익은 계절성 때문에
     * QoQ ±20% 를 일상적으로 넘나든다.
     *
     * <p>임계를 추측으로 올리지 않기 위해 분포를 낸다. <b>올리는 방향만</b> 계산 가능하다 —
     * 현재 임계 미달 건은 {@code classify} 가 이미 null 로 버려서 표본에 없다.
     *
     * <p>TURNAROUND(적자→흑자)는 임계와 무관하므로 따로 센다. 이 값이 크면 임계를 올려도
     * 안 줄어든다는 뜻이고, 그때는 TURNAROUND 규칙 자체를 봐야 한다.
     */
    /**
     * TURNAROUND 연속성 분해 — <b>"직전 2분기 연속 적자 조건을 걸면 몇 건 남나"</b>(2026-08-28).
     *
     * <p><b>왜</b>: 현재 규칙은 {@code prevOp < 0 && latestOp > 0}(직전 1분기만)이라
     * 실측 226건(커버리지 2,289의 9.9%)이 나왔고, 임계와 무관해 earnings 변별력의 바닥을 만든다.
     * 변동성 큰 중소형주가 분기마다 적자·흑자를 오가는 것을 턴어라운드로 잡는 게 원인 후보다.
     *
     * <p>규칙을 추측으로 바꾸지 않기 위해 <b>먼저 잰다</b> — 임계 스윕을 만들었을 때와 같은 순서다.
     * 그때 임계 20%가 근거 없는 상수였던 것을 스윕이 드러냈다.
     *
     * <p><b>절대액 하한은 여기서 재지 않는다</b> — 재무 금액 단위가 100배 어긋나 있는 것이
     * 미해결이라(FLAGGED financial-unit-100x) 절대액 기준은 지금 의미가 없다. 연속성만 본다.
     */
    private Map<String, Object> turnaroundBreakdown() {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(clock);
        Map<String, Integer> fiscalMonths = fiscalMonths();
        long consecutive = 0;   // 직전 2분기 연속 적자 → 진짜 턴어라운드 후보
        long blip = 0;          // 직전 1분기만 적자 → 한 분기 삐끗(변동성)
        long undecidable = 0;   // 3분기 연속 확보 실패 → 판정 불가(§4c)

        try {
            List<StockQuarterlyFinancial> rows =
                    quarterlyRepository.findAllSince(today.minusMonths(QUARTER_LOOKBACK_MONTHS));
            Map<String, List<StockQuarterlyFinancial>> byStock = rows.stream()
                    .collect(Collectors.groupingBy(StockQuarterlyFinancial::getStockCode));

            for (Map.Entry<String, List<StockQuarterlyFinancial>> e : byStock.entrySet()) {
                List<QuarterlyFinancials.Figures> ind = QuarterlyFinancials.usableFromStored(e.getValue());

                QuarterlyFinancials.Figures[] pair = QuarterlyFinancials.latestAdjacentPair(ind);
                if (pair == null) continue;
                if (outdated(pair[0].periodEnd(), fiscalMonths.get(e.getKey()), today)) continue;

                // 현재 규칙이 TURNAROUND 로 잡는 조건과 동일하게 필터
                BigDecimal latestOp = pair[0].operatingProfit();
                BigDecimal prevOp = pair[1].operatingProfit();
                if (latestOp == null || prevOp == null) continue;
                if (!(prevOp.signum() < 0 && latestOp.signum() > 0)) continue;

                QuarterlyFinancials.Figures[] triple = QuarterlyFinancials.latestAdjacentTriple(ind);
                BigDecimal prev2Op = (triple == null) ? null : triple[2].operatingProfit();
                if (prev2Op == null) undecidable++;
                else if (prev2Op.signum() < 0) consecutive++;
                else blip++;
            }
        } catch (Exception e) {
            out.put("error", String.valueOf(e.getMessage()));
            return out;
        }

        out.put("current", consecutive + blip + undecidable);
        out.put("consecutiveLoss", consecutive);
        out.put("singleQuarterBlip", blip);
        out.put("undecidable", undecidable);
        out.put("note", "current = 현재 규칙(직전 1분기 적자)이 잡는 건수. "
                + "consecutiveLoss = 직전 2분기 연속 적자였던 건 — '(나) 연속성 하한' 안을 적용하면 이만큼 남는다. "
                + "singleQuarterBlip = 한 분기만 적자였던 건(변동성으로 의심되는 부류). "
                + "undecidable = 3분기 연속을 확보 못해 판정 불가 — 0 으로 세지 말 것(§4c). "
                + "절대액 하한은 재무 금액 단위 100배 문제가 미해결이라 여기서 재지 않는다.");
        return out;
    }

    private static Map<String, Object> thresholdSweep(List<EarningSurpriseDto> list, long coveredStocks) {
        Map<String, Object> out = new LinkedHashMap<>();

        long positive = list.stream().filter(d -> d.getSurpriseType() == SurpriseType.POSITIVE).count();
        long negative = list.stream().filter(d -> d.getSurpriseType() == SurpriseType.NEGATIVE).count();
        long turnaround = list.stream().filter(d -> d.getSurpriseType() == SurpriseType.TURNAROUND).count();
        out.put("byType", Map.of("POSITIVE", positive, "NEGATIVE", negative, "TURNAROUND", turnaround));

        List<Map<String, Object>> sweep = new ArrayList<>();
        for (int t : new int[]{20, 30, 50, 100, 200}) {
            long pos = list.stream()
                    .filter(d -> d.getSurpriseType() == SurpriseType.POSITIVE)
                    .filter(d -> d.getOperatingProfitChangeRate() != null
                            && d.getOperatingProfitChangeRate().doubleValue() >= t)
                    .count();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("threshold", t);
            row.put("positive", pos);
            row.put("turnaround", turnaround);              // 임계 무관
            row.put("scoring", pos + turnaround);
            row.put("shareOfCoveredPct", coveredStocks > 0
                    ? Math.round((pos + turnaround) * 1000.0 / coveredStocks) / 10.0 : null);
            sweep.add(row);
        }
        out.put("sweep", sweep);
        out.put("coveredStocks", coveredStocks);
        out.put("note", "shareOfCoveredPct = 분기 데이터가 있는 종목 중 earnings 점수를 받는 비율. "
                + "너무 높으면(예: 30%+) 신호가 아니라 상수에 가깝다 — 변별력이 없다. "
                + "turnaround 는 임계와 무관하므로, 임계를 올려도 안 줄면 TURNAROUND 규칙을 봐야 한다. "
                + "현재 임계(20) 미달 건은 표본에 없어 임계를 낮추는 방향은 계산할 수 없다.");
        return out;
    }

    private static long countScoring(List<EarningSurpriseDto> list) {
        return list.stream()
                .filter(d -> d.getSurpriseType() == SurpriseType.POSITIVE
                        || d.getSurpriseType() == SurpriseType.TURNAROUND)
                .count();
    }

    /**
     * 캐시 강제 갱신
     */
    public void refreshCache() {
        cacheDate = null;
        cachedSurprises = new ArrayList<>();
        detectEarningSurprises();
    }
}
