package com.myplatform.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.myplatform.backend.dto.ConsecutiveBuyDto;
import com.myplatform.backend.dto.InvestorDataStatusDto;
import com.myplatform.backend.dto.InvestorTradeDto;
import com.myplatform.backend.dto.StockInvestorDetailDto;
import com.myplatform.backend.util.ConfirmedNetBuys;
import com.myplatform.backend.entity.InvestorDailyTrade;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 투자자별 매매 정보 조회 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvestorTradeService {

    private final InvestorDailyTradeRepository investorTradeRepository;
    private final KisInvestorDataCollector kisInvestorDataCollector;
    private final KoreaInvestmentService koreaInvestmentService;
    private final RedisCacheService redisCacheService;
    private final MarketCalendarService marketCalendarService;
    /** 장중 순위 행의 조회 시각 — 테스트가 고정한다(수능일 리허설 2026-11-10). */
    java.time.Clock clock = java.time.Clock.systemDefaultZone();   // 예전 LocalDateTime.now() 와 같은 시간대

    /** 종목별 수급 확정치 — 있으면 종목 상세 일별 값이 이 표를 읽는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.myplatform.backend.repository.InvestorStockDailyRepository investorStockDailyRepository;
    /** 일봉 — 수급 표의 저녁 종가 대신 그 날짜의 KRX 종가 봉을 보인다(2026-11-11). 없으면 저장 값 그대로. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.myplatform.backend.repository.StockPriceHistoryRepository stockPriceHistoryRepository;
    /** 자기 자신(프록시) — @Transactional/@CacheEvict 가 붙은 메서드를 내부에서 호출할 때 사용.
     *  같은 클래스 내부 직접 호출은 프록시를 안 거쳐 어노테이션이 통째로 무시된다. */
    private final org.springframework.beans.factory.ObjectProvider<InvestorTradeService> selfProvider;

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalTime MARKET_OPEN = LocalTime.of(8, 0);   // 프리마켓 포함
    private static final LocalTime MARKET_CLOSE = LocalTime.of(20, 0);  // 애프터마켓 포함

    /**
     * 투자자 유형별 상위 매수/매도 종목 조회 (최대 50개)
     *
     * [성능 최적화] DB 쿼리 단계에서 tradeType 필터링 + Pageable로 limit 처리
     * - 기존: 전체 조회 → 메모리 filter → limit (비효율적)
     * - 개선: WHERE tradeType + ORDER BY rankNum + LIMIT (DB 레벨 처리)
     *
     * @param investorType FOREIGN(외국인), INSTITUTION(기관), INDIVIDUAL(개인)
     * @param tradeType BUY(매수), SELL(매도)
     * @param limit 조회할 종목 수 (기본 50)
     */
    /** 수급 테이블 최신 거래일(없으면 null) — 소비자 측 노후(staleness) 가드용. */
    public LocalDate getLatestTradeDate() {
        return investorTradeRepository.findLatestTradeDate();
    }

    public List<InvestorTradeDto> getTopTradesByInvestor(String investorType, String tradeType, Integer limit) {
        if (limit == null || limit <= 0) {
            limit = 50;
        }

        // 가장 최근 거래일의 데이터 조회
        LocalDate latestDate = investorTradeRepository.findLatestTradeDate();
        if (latestDate == null) {
            log.warn("투자자별 거래 데이터가 없습니다.");
            return Collections.emptyList();
        }

        // [최적화] DB 쿼리에서 tradeType 필터 + Pageable로 limit 처리
        // 중복 종목 가능성을 고려하여 limit보다 여유있게 조회
        Pageable pageable = PageRequest.of(0, limit * 2);
        List<InvestorDailyTrade> trades = investorTradeRepository
                .findTopTradesByInvestorAndTradeType(investorType, tradeType.toUpperCase(), latestDate, pageable);

        // 중복 종목 제거 (stockCode 기준, 첫 번째만 유지) 후 limit 적용
        Set<String> seenStocks = new HashSet<>();
        final int finalLimit = limit;
        return trades.stream()
                .filter(t -> seenStocks.add(t.getStockCode())) // 중복 제거
                .limit(finalLimit)
                .map(this::entityToDto)
                .collect(Collectors.toList());
    }

    /**
     * 장중 실시간 투자자별 상위 매매 종목 조회 (KIS API 직접 호출)
     * - 장중(09:00~15:30): KIS API 실시간 호출
     * - 장외: DB 조회 폴백
     */
    public List<InvestorTradeDto> getTopTradesRealtime(String investorType, int limit) {
        // Redis L2 캐시 조회 (워머가 30초마다 갱신)
        List<InvestorTradeDto> cached = redisCacheService.get(
                "smartMoneyRealtime", investorType,
                new TypeReference<List<InvestorTradeDto>>() {});
        if (cached != null && !cached.isEmpty()) {
            log.debug("[SmartMoney] Redis L2 HIT - {} {}건", investorType, cached.size());
            return cached.size() > limit ? cached.subList(0, limit) : cached;
        }

        // Redis MISS 시 KIS 직접 호출은 하지 않는다 — 프론트 트래픽이 KIS 를 때리지 않게.
        // 워머가 주기적으로 Redis 를 갱신하므로 Redis MISS 는 정상 상태가 아님. DB 폴백만 사용.
        // (2026-04-23 장애 재발 방지 — 프론트 요청 × EGW00201 백오프 누적으로 서버 다운)
        return getTopTradesByInvestor(investorType, "BUY", limit);
    }

    /**
     * KIS API 직접 호출로 외국인/기관 실시간 순매수 상위 종목 조회 (워머 전용).
     *
     * <p>공개 API {@link #getTopTradesRealtime} 는 Redis-only + DB 폴백을 유지해 프론트 트래픽이
     * KIS 를 직접 때리지 않게 한다(2026-04-23 장애 재발 방지). 이 메서드는
     * {@code MarketCacheWarmerService} 에서만 호출되어 Redis L2 를 KIS 실시간 데이터로 채운다.
     */
    public List<InvestorTradeDto> refreshSmartMoneyFromKis(String investorType, int limit) {
        String kisInvestorCode = "FOREIGN".equals(investorType) ? "1" : "2";
        JsonNode response = koreaInvestmentService.getForeignInstitutionTotal(kisInvestorCode, true, true);
        if (response == null) {
            log.warn("[SmartMoney KIS] 응답 없음 - {}", investorType);
            return Collections.emptyList();
        }
        return parseKisRealtimeResponse(response, investorType, limit);
    }

    /**
     * KIS API 실시간 응답을 InvestorTradeDto로 변환
     */
    private List<InvestorTradeDto> parseKisRealtimeResponse(JsonNode response, String investorType, int limit) {
        List<InvestorTradeDto> result = new ArrayList<>();

        String rtCd = response.has("rt_cd") ? response.get("rt_cd").asText() : "";
        if (!"0".equals(rtCd)) return result;

        JsonNode output = response.get("output");
        if (output == null || !output.isArray()) return result;

        String netBuyField = "FOREIGN".equals(investorType) ? "frgn_ntby_tr_pbmn" : "orgn_ntby_tr_pbmn";
        int rank = 1;
        // 장중엔 그 시각까지의 잠정 집계다 — 언제 받은 값인지 행에 남긴다(2026-10-07)
        java.time.LocalDateTime fetchedAt = java.time.LocalDateTime.now(clock != null ? clock : java.time.Clock.systemDefaultZone());
        Boolean intraday = intradayAt(fetchedAt);

        for (JsonNode item : output) {
            if (rank > limit) break;

            String stockCode = getJsonText(item, "mksc_shrn_iscd");
            String stockName = getJsonText(item, "hts_kor_isnm");
            if (stockCode.isEmpty() || stockName.isEmpty()) continue;

            BigDecimal netBuyRaw = getJsonBigDecimal(item, netBuyField);
            // 백만원 → 억원
            BigDecimal netBuyAmount = netBuyRaw.divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

            BigDecimal currentPrice = getJsonBigDecimal(item, "stck_prpr");
            BigDecimal changeRate = getJsonBigDecimal(item, "prdy_ctrt");

            InvestorTradeDto dto = new InvestorTradeDto();
            dto.setStockCode(stockCode);
            dto.setStockName(stockName);
            dto.setNetBuyAmount(netBuyAmount);
            dto.setCurrentPrice(currentPrice);
            dto.setChangeRate(changeRate);
            dto.setInvestorType(investorType);
            dto.setRankNum(rank);
            dto.setTradeDate(LocalDate.now());
            dto.setAsOf(fetchedAt);
            dto.setIntraday(intraday);

            result.add(dto);
            rank++;
        }

        return result;
    }

    /** 조회 시각이 그날 장중인가 — 마감 10분 뒤 전(InvestorDailyConfirmation 과 같은 경계). */
    Boolean intradayAt(java.time.LocalDateTime fetchedAt) {
        java.time.LocalTime close = marketCalendarService != null ? marketCalendarService.marketCloseOf(fetchedAt.toLocalDate()) : null;
        return !InvestorDailyConfirmation.isConfirmedWindow(fetchedAt, close);
    }

    private String getJsonText(JsonNode node, String field) {
        if (node == null || !node.has(field)) return "";
        return node.get(field).asText("");
    }

    private BigDecimal getJsonBigDecimal(JsonNode node, String field) {
        if (node == null || !node.has(field)) return BigDecimal.ZERO;
        try {
            return new BigDecimal(node.get(field).asText("0").replace(",", ""));
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /**
     * 전체 투자자의 상위 매매 종목 조회 (외국인, 기관, 연기금, 개인 각각 50개씩)
     *
     * [개선] PENSION(연기금) 투자자 추가
     */
    public Map<String, List<InvestorTradeDto>> getAllInvestorTopTrades(String tradeType, Integer limit) {
        Map<String, List<InvestorTradeDto>> result = new LinkedHashMap<>();  // 순서 유지

        result.put("FOREIGN", getTopTradesByInvestor("FOREIGN", tradeType, limit));
        result.put("INSTITUTION", getTopTradesByInvestor("INSTITUTION", tradeType, limit));
        result.put("PENSION", getTopTradesByInvestor("PENSION", tradeType, limit));  // 연기금 추가
        result.put("INDIVIDUAL", getTopTradesByInvestor("INDIVIDUAL", tradeType, limit));

        overlayBarCloses(result.values().stream().flatMap(List::stream).collect(Collectors.toList()));
        return result;
    }

    /** 응답 행의 종가·등락률을 그 날짜의 일봉으로 — 봉을 한 번에 읽는다. 조회 실패면 저장 값 그대로(2026-11-11). */
    private void overlayBarCloses(List<InvestorTradeDto> rows) {
        if (stockPriceHistoryRepository == null || rows.isEmpty()) return;
        List<String> codes = rows.stream().map(InvestorTradeDto::getStockCode).filter(Objects::nonNull).distinct().collect(Collectors.toList());
        LocalDate from = rows.stream().map(InvestorTradeDto::getTradeDate).filter(Objects::nonNull)
                .min(LocalDate::compareTo).orElse(null);
        if (codes.isEmpty() || from == null) return;
        try {
            overlayBarCloses(rows, stockPriceHistoryRepository.findByStockCodesSince(codes, from.minusDays(BAR_LOOKBACK_DAYS)),
                    marketCalendarService::isMarketClosed);
        } catch (Exception e) {
            log.warn("[매매 동향] 일봉 조회 실패 — 수급 표의 종가 그대로 보인다: {}", e.getMessage());
        }
    }

    /** 앞 거래일 봉을 찾을 창 — 긴 연휴를 덮는다. */
    private static final int BAR_LOOKBACK_DAYS = 14;

    /**
     * 수급 표의 종가·등락률은 그날 저녁 받은 값이라 다음 날 16:15 회차 전까지 KRX 종가와 다르다(2026-11-11 실측 — SK하이닉스 표
     * 1,208,000 vs KRX 1,212,000). 그 날짜 봉이 있으면(아침 07:40 재수집 뒤 KRX 종가) 응답의 종가를 봉 종가로, 등락률을 바로 앞
     * 거래일 봉 대비로 바꾼다 — 앞 봉이 없거나 그 사이에 거래일이 비면(봉 결측) 등락률은 원래 값. 봉이 없으면 그대로. 순수 함수(행을 고친다).
     */
    static void overlayBarCloses(List<InvestorTradeDto> rows, List<com.myplatform.backend.entity.StockPriceHistory> bars,
                                 java.util.function.Predicate<LocalDate> marketClosed) {
        Map<String, java.util.TreeMap<LocalDate, BigDecimal>> closes = barCloses(bars);
        for (InvestorTradeDto r : rows) {
            if (r == null || r.getTradeDate() == null) continue;
            java.util.TreeMap<LocalDate, BigDecimal> byDate = closes.get(r.getStockCode());
            BigDecimal close = byDate == null ? null : byDate.get(r.getTradeDate());
            if (close == null) continue;
            r.setCurrentPrice(close);
            Map.Entry<LocalDate, BigDecimal> prev = byDate.lowerEntry(r.getTradeDate());
            if (prev != null && adjacentTradingDays(prev.getKey(), r.getTradeDate(), marketClosed)) {
                r.setChangeRate(close.divide(prev.getValue(), 6, java.math.RoundingMode.HALF_UP)
                        .subtract(BigDecimal.ONE).multiply(BigDecimal.valueOf(100)).setScale(2, java.math.RoundingMode.HALF_UP));
            }
        }
    }

    /** 종목별 날짜 → 종가(0 이하·결측 봉은 뺀다). */
    private static Map<String, java.util.TreeMap<LocalDate, BigDecimal>> barCloses(List<com.myplatform.backend.entity.StockPriceHistory> bars) {
        Map<String, java.util.TreeMap<LocalDate, BigDecimal>> closes = new HashMap<>();
        if (bars == null) return closes;
        for (com.myplatform.backend.entity.StockPriceHistory b : bars) {
            if (b == null || b.getStockCode() == null || b.getTradeDate() == null
                    || b.getClosePrice() == null || b.getClosePrice().signum() <= 0) continue;
            closes.computeIfAbsent(b.getStockCode(), k -> new java.util.TreeMap<>()).put(b.getTradeDate(), b.getClosePrice());
        }
        return closes;
    }

    /** prev 와 date 사이에 거래일이 없다(prev 가 바로 앞 거래일). */
    private static boolean adjacentTradingDays(LocalDate prev, LocalDate date, java.util.function.Predicate<LocalDate> marketClosed) {
        for (LocalDate d = prev.plusDays(1); d.isBefore(date); d = d.plusDays(1)) {
            if (!marketClosed.test(d)) return false;
        }
        return true;
    }

    /**
     * 특정 종목의 투자자별 매매 이력 조회 (최근 30일)
     */
    public StockInvestorDetailDto getStockInvestorDetail(String stockCode, Integer days) {
        if (days == null || days <= 0) {
            days = 30;
        }

        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(days);

        List<InvestorDailyTrade> trades = investorTradeRepository
                .findByStockCodeAndDateRange(stockCode, startDate, endDate);
        List<com.myplatform.backend.entity.InvestorStockDaily> confirmed = confirmedRows(stockCode, startDate, endDate);

        if (trades.isEmpty() && confirmed.isEmpty()) {
            return null;
        }

        // 종목 정보 — 확정치 표엔 이름이 없다
        String stockName = trades.isEmpty() ? null : trades.get(0).getStockName();

        // 일자별로 그룹화
        Map<LocalDate, List<InvestorDailyTrade>> tradesByDate = trades.stream()
                .collect(Collectors.groupingBy(InvestorDailyTrade::getTradeDate));

        // 일자별 투자자별 매매 데이터 생성
        List<StockInvestorDetailDto.DailyInvestorTrade> dailyTrades = tradesByDate.entrySet().stream()
                .sorted(Map.Entry.<LocalDate, List<InvestorDailyTrade>>comparingByKey().reversed())
                .map(entry -> {
                    LocalDate date = entry.getKey();
                    List<InvestorDailyTrade> dayTrades = entry.getValue();

                    // 투자자별로 그룹화
                    Map<String, List<InvestorDailyTrade>> tradesByInvestor = dayTrades.stream()
                            .collect(Collectors.groupingBy(InvestorDailyTrade::getInvestorType));

                    // 종가 추출 (외국인/기관/연기금 중 하나에서)
                    BigDecimal closePrice = dayTrades.stream()
                            .filter(t -> t.getCurrentPrice() != null && t.getCurrentPrice().compareTo(BigDecimal.ZERO) > 0)
                            .map(InvestorDailyTrade::getCurrentPrice)
                            .findFirst()
                            .orElse(null);

                    return StockInvestorDetailDto.DailyInvestorTrade.builder()
                            .tradeDate(date)
                            .closePrice(closePrice)
                            .foreign(buildInvestorSummary(tradesByInvestor.get("FOREIGN")))
                            .institution(buildInvestorSummary(tradesByInvestor.get("INSTITUTION")))
                            .individual(buildInvestorSummary(tradesByInvestor.get("INDIVIDUAL")))
                            .pension(buildInvestorSummary(tradesByInvestor.get("PENSION")))
                            .build();
                })
                .collect(Collectors.toList());

        return StockInvestorDetailDto.builder()
                .stockCode(stockCode)
                .stockName(stockName)
                .dailyTrades(overlayDetailBarCloses(overlayConfirmed(dailyTrades, confirmed), stockCode, startDate, endDate))
                .confirmedFrom(confirmed.stream().map(com.myplatform.backend.entity.InvestorStockDaily::getTradeDate)
                        .min(LocalDate::compareTo).orElse(null))
                .build();
    }

    /** 일별 종가를 그 날짜의 일봉 종가로(2026-11-11 — 매매 동향 표와 같은 이유). 봉이 없거나 조회가 실패하면 그대로. */
    private List<StockInvestorDetailDto.DailyInvestorTrade> overlayDetailBarCloses(
            List<StockInvestorDetailDto.DailyInvestorTrade> days, String stockCode, LocalDate from, LocalDate to) {
        if (stockPriceHistoryRepository == null || days.isEmpty()) return days;
        try {
            Map<String, java.util.TreeMap<LocalDate, BigDecimal>> closes =
                    barCloses(stockPriceHistoryRepository.findByStockCodeAndDateRange(stockCode, from, to));
            java.util.TreeMap<LocalDate, BigDecimal> byDate = closes.getOrDefault(stockCode, new java.util.TreeMap<>());
            for (StockInvestorDetailDto.DailyInvestorTrade d : days) {
                BigDecimal close = d.getTradeDate() == null ? null : byDate.get(d.getTradeDate());
                if (close != null) d.setClosePrice(close);
            }
        } catch (Exception e) {
            log.warn("[투자자 상세] {} 일봉 조회 실패 — 수급 표의 종가 그대로 보인다: {}", stockCode, e.getMessage());
        }
        return days;
    }

    /** 종목별 확정치 — 조회가 실패하면 순위 행만으로 간다. */
    private List<com.myplatform.backend.entity.InvestorStockDaily> confirmedRows(String stockCode, LocalDate from, LocalDate to) {
        if (investorStockDailyRepository == null) return List.of();
        try {
            return investorStockDailyRepository.findByStockCodeAndTradeDateBetween(stockCode, from, to);
        } catch (Exception e) {
            log.warn("[투자자 상세] {} 확정치 조회 실패 — 순위 행으로 보인다: {}", stockCode, e.getMessage());
            return List.of();
        }
    }

    /**
     * 여러 종목의 확정치 — 조회가 실패하면 순위 행만으로 센다. 화면용으로만 받은 행(V81)은 뺀다: 이 일수는 추천 수급 점수·봇이 읽는다.
     * 그 종목이 순위에 들면 순위 회차(16:15·18:10)가 표시를 지우고, 그때부터 센다.
     */
    private List<com.myplatform.backend.entity.InvestorStockDaily> confirmedRows(Collection<String> stockCodes, LocalDate from, LocalDate to) {
        if (investorStockDailyRepository == null || stockCodes.isEmpty()) return List.of();
        try {
            return investorStockDailyRepository.findByStockCodeInAndTradeDateBetween(stockCodes, from, to).stream()
                    .filter(row -> !row.isDisplayOnly()).toList();
        } catch (Exception e) {
            log.warn("[연속 순매수] 확정치 조회 실패 — 순위 행으로 센다: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 확정치가 있는 날은 그 값으로 — 순위 행은 그 종목이 상위 30 에 든 날만 있어 표·누적 그래프에 구멍이 났다(2026-11-06). 순수 함수.
     * 확정치엔 순매수만 있어 매수·매도는 모른다(null). 개인은 확정치에 없어 순위 행 그대로다.
     */
    static List<StockInvestorDetailDto.DailyInvestorTrade> overlayConfirmed(
            List<StockInvestorDetailDto.DailyInvestorTrade> rankDays,
            List<com.myplatform.backend.entity.InvestorStockDaily> confirmed) {
        java.util.TreeMap<LocalDate, StockInvestorDetailDto.DailyInvestorTrade> byDate =
                new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        for (StockInvestorDetailDto.DailyInvestorTrade d : rankDays) byDate.put(d.getTradeDate(), d);
        for (com.myplatform.backend.entity.InvestorStockDaily c : confirmed) {
            StockInvestorDetailDto.DailyInvestorTrade rank = byDate.get(c.getTradeDate());
            byDate.put(c.getTradeDate(), StockInvestorDetailDto.DailyInvestorTrade.builder()
                    .tradeDate(c.getTradeDate())
                    .closePrice(c.getClosePrice() != null ? c.getClosePrice() : rank != null ? rank.getClosePrice() : null)
                    .foreign(netOnly(c.getForeignNet()))
                    .institution(netOnly(c.getInstitutionNet()))
                    .pension(netOnly(c.getPensionNet()))
                    .individual(rank != null ? rank.getIndividual() : null)
                    .build());
        }
        return new ArrayList<>(byDate.values());
    }

    private static StockInvestorDetailDto.InvestorTradeSummary netOnly(BigDecimal net) {
        return net == null ? null : StockInvestorDetailDto.InvestorTradeSummary.builder().netBuyAmount(net).build();
    }

    /**
     * 투자자별 매매 요약 — <b>행이 없으면 null</b>(2026-08-27 표시층 감사 A-1).
     *
     * <p><b>왜 0 이 아니라 null 인가</b>: 이 데이터의 원천은 KIS <b>순매수 상위 순위</b> API 라
     * ({@code KisInvestorDataCollector.collectInvestorRanking} — 상위권만 반환) 그 종목이 그날 상위권에
     * 못 들면 <b>행 자체가 없다</b>. 그걸 {@code ZERO} 로 채우면 화면이 "순매수 0억"으로 그리고
     * 사용자는 <b>"그날 외국인이 사지도 팔지도 않았다"</b>로 읽는다 — 사실은 "데이터가 없다"이다.
     * 투자 판단에서 둘은 정반대 의미다.
     *
     * <p>프론트는 이미 §4c 를 지키게 돼 있었다({@code InvestorTrendTab.vue:303-319} 의
     * {@code value == null → '-'}). 그 가드가 <b>여기서 0 을 만들어 보내는 바람에</b>
     * 한 번도 발동하지 못했다. null 을 돌려주면 그쪽이 저절로 작동한다.
     *
     * <p>실측 0(그날 상위권에 들었고 순매수가 정확히 0)은 그대로 0 으로 나간다 — 구분되는 상태다.
     *
     * <p>package-private = 테스트 가시성({@code InvestorSummaryNullTest}).
     */
    StockInvestorDetailDto.InvestorTradeSummary buildInvestorSummary(List<InvestorDailyTrade> trades) {
        if (trades == null || trades.isEmpty()) {
            return null;   // 미수집 — "순매수 0억"으로 위장하지 않는다(§4c)
        }

        BigDecimal totalBuy = BigDecimal.ZERO;
        BigDecimal totalSell = BigDecimal.ZERO;
        BigDecimal totalNetBuy = BigDecimal.ZERO;

        for (InvestorDailyTrade trade : trades) {
            // netBuyAmount를 직접 사용 (가장 신뢰할 수 있는 데이터)
            if (trade.getNetBuyAmount() != null) {
                totalNetBuy = totalNetBuy.add(trade.getNetBuyAmount());
            }
            if (trade.getBuyAmount() != null) {
                totalBuy = totalBuy.add(trade.getBuyAmount());
            }
            if (trade.getSellAmount() != null) {
                totalSell = totalSell.add(trade.getSellAmount());
            }
        }

        // netBuyAmount가 있으면 그것을 사용, 없으면 buy-sell 계산
        BigDecimal netBuy = totalNetBuy.compareTo(BigDecimal.ZERO) != 0
                ? totalNetBuy
                : totalBuy.subtract(totalSell);

        return StockInvestorDetailDto.InvestorTradeSummary.builder()
                .buyAmount(totalBuy)
                .sellAmount(totalSell)
                .netBuyAmount(netBuy)
                .build();
    }

    /**
     * Entity -> DTO 변환
     */
    private InvestorTradeDto entityToDto(InvestorDailyTrade entity) {
        return InvestorTradeDto.builder()
                .stockCode(entity.getStockCode())
                .stockName(entity.getStockName())
                .tradeDate(entity.getTradeDate())
                .investorType(entity.getInvestorType())
                .investorTypeName(getInvestorTypeName(entity.getInvestorType()))
                .netBuyAmount(entity.getNetBuyAmount())
                .buyAmount(entity.getBuyAmount())
                .sellAmount(entity.getSellAmount())
                .currentPrice(entity.getCurrentPrice())
                .changeRate(entity.getChangeRate())
                .tradeVolume(entity.getTradeVolume())
                .rankNum(entity.getRankNum())
                .dataBasis(entity.getDataBasis())
                .build();
    }

    /**
     * 투자자 유형 한글명 반환
     */
    private String getInvestorTypeName(String investorType) {
        switch (investorType) {
            case "FOREIGN":
                return "외국인";
            case "INSTITUTION":
                return "기관";
            case "INDIVIDUAL":
                return "개인";
            case "PENSION":
                return "연기금";
            case "INVEST_TRUST":
                return "투신";
            default:
                return investorType;
        }
    }

    /**
     * 특정 일자의 투자자별 매매 데이터 수집 (한국투자증권 API 호출)
     *
     * [중복 방지] 수집 전 해당 날짜 기존 데이터 삭제 후 재수집
     * - Duplicate entry 에러 방지
     * - 삭제와 저장이 하나의 트랜잭션에서 처리됨
     *
     * [캐시 초기화] 새 데이터가 수집되면 연속 매수 캐시 전체 초기화
     * - 신규 데이터가 들어오면 연속 매수 패턴이 변경될 수 있으므로
     */
    @Transactional
    @CacheEvict(value = "consecutiveBuys", allEntries = true)
    public Map<String, Integer> collectInvestorTradeData(LocalDate tradeDate) {
        // 그날 행이 이미 확정치면 가집계로 되돌리지 않는다 — 아래 삭제가 확정치를 지운다
        if (investorTradeRepository.existsByTradeDateAndDataBasis(tradeDate, InvestorDailyTrade.BASIS_FINAL)) {
            log.info("투자자별 매매 데이터 수집 건너뜀: {} — 이미 확정치로 다시 만든 날", tradeDate);
            return Map.of();
        }
        log.info("투자자별 매매 데이터 수집 시작: {} (consecutiveBuys 캐시 초기화)", tradeDate);

        // 기존 데이터 삭제 (중복 방지) - Native Query로 즉시 삭제
        boolean hasExistingData = investorTradeRepository.existsByTradeDate(tradeDate);
        if (hasExistingData) {
            log.info("기존 데이터 삭제 시작: {}", tradeDate);
            investorTradeRepository.deleteByTradeDate(tradeDate);
            log.info("기존 데이터 삭제 완료: {} (Native DELETE 실행됨)", tradeDate);
        }

        // 삭제 확인
        boolean stillExists = investorTradeRepository.existsByTradeDate(tradeDate);
        if (stillExists) {
            log.error("데이터 삭제 실패! 여전히 데이터가 존재합니다: {}", tradeDate);
        } else {
            log.info("데이터 삭제 확인: {} 데이터 없음", tradeDate);
        }

        Map<String, Integer> result = kisInvestorDataCollector.collectDailyInvestorTrades(tradeDate);

        // 연기금 단일 출처 = KIS 기관 순위 응답의 fund_ntby_tr_pbmn. 전체 시장(FID_INPUT_ISCD=0000) 조회라 KOSDAQ 도
        // 들어 있다(2026-09 실측: 연기금 행의 20.6% 가 KOSDAQ 종목). 예전의 "KRX 보충"(KIS 0건이면 KOSPI 폴백 +
        // "KOSDAQ 은 KIS 가 못 받는다"며 상시 KOSDAQ)은 data.krx.co.kr 이 이 용도로 죽어 400 ERROR 만 남기고 행을 한 번도
        // 만든 적이 없어 2026-09-28 은퇴했다(KrxInvestorSupplementRetiredTest). 0건이면 0건으로 둔다(§4c, 대체값 금지).
        if (!investorTradeRepository.existsByInvestorTypeAndTradeDate("PENSION", tradeDate)) {
            log.warn("KIS 연기금 수집 결과 0건 — 보충 소스 없음(KRX 은퇴), 그날 연기금은 비어 있다: {}", tradeDate);
        }

        return result;
    }

    /** 확정치로 순위를 다시 만든 뒤 — 연속 매수는 그 표로 계산한다. */
    @CacheEvict(value = "consecutiveBuys", allEntries = true)
    public void evictConsecutiveBuys() {
        log.debug("consecutiveBuys 캐시 초기화");
    }

    /**
     * 당일 데이터 수집
     * 주의: KIS API는 항상 당일 실시간 데이터만 반환합니다.
     * 과거 날짜를 지정해도 당일 데이터가 반환되므로, 오늘 날짜로만 수집합니다.
     */
    @Transactional
    /**
     * 수동 수집(관리자 버튼·API)이 지금 저장해도 되는가 — 안 되면 그 이유, 되면 null. 순수 함수(2026-10-03).
     *
     * <p>정규 수집(15:50·16:00·18:00·부팅)은 휴장일과 장 마감 전을 거르는데 수동 경로만 주말만 봤다. KIS 는 당일 값만 주고
     * 장중엔 그 시각까지의 잠정 집계라, 장중에 저장하면 그날 일별 기록이 되어 종합추천 수급 축이 잠정치로 계산되고
     * (10/1 감사의 부팅 경로와 같은 문제), 평일 공휴일엔 직전 거래일 값이 '오늘' 날짜로 쌓인다(9/28 유령 행).
     * 예전엔 매매 동향 화면이 조회 결과가 비면 이 수집을 <b>자동으로</b> 불렀다 — 화면을 연 것만으로 기록이 바뀌었다.
     */
    static String manualCollectRefusal(java.time.LocalDateTime now, boolean marketClosed) {
        return manualCollectRefusal(now, marketClosed, null);
    }

    /** 그날 마감을 받는 판정 — 수능일엔 15:50 도 장중이다. */
    static String manualCollectRefusal(java.time.LocalDateTime now, boolean marketClosed, LocalTime marketClose) {
        if (marketClosed) {
            return "휴장일 — 수집하지 않습니다(KIS 는 휴장일에도 직전 거래일 값을 오늘 날짜로 줍니다).";
        }
        LocalTime confirmedFrom = InvestorDailyConfirmation.confirmedFrom(marketClose);
        if (!InvestorDailyConfirmation.isConfirmedWindow(now, marketClose)) {
            return "그날 마지막 집계 전(" + confirmedFrom + " 이전) — 일별 기록은 그 뒤의 값만 저장합니다. "
                    + confirmedFrom + " 정규 수집을 기다려 주세요.";
        }
        return null;
    }

    public String manualCollectRefusalNow() {
        java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul"));
        return manualCollectRefusal(now, marketCalendarService.isMarketClosed(now.toLocalDate()));
    }

    public Map<String, Object> collectRecentData(int days) {
        Map<String, Object> result = new HashMap<>();

        LocalDate today = LocalDate.now();

        // 주말이면 수집하지 않음
        if (today.getDayOfWeek().getValue() >= 6) {
            result.put("message", "주말에는 데이터를 수집하지 않습니다.");
            result.put("totalCollected", 0);
            return result;
        }

        // 오늘 날짜로만 수집 (KIS API는 당일 데이터만 반환)
        Map<String, Integer> dayResult = collectInvestorTradeData(today);
        result.put(today.toString(), dayResult);

        int totalCollected = dayResult.values().stream().mapToInt(Integer::intValue).sum();
        result.put("totalCollected", totalCollected);
        log.info("당일 데이터 수집 완료: {} - 총 {}건", today, totalCollected);

        return result;
    }

    // ==================== 백테스트 정밀 수급 CSV export (P-백로그: 수량×종가 근사 → 실금액 대체) ====================

    /**
     * InvestorDailyTrade → 백테스트 flows CSV.
     * 스키마: date,stock_code,frgn_net_eok,inst_net_eok (억원) — python-backend
     * app/backtest/investor_flows.load_flows_csv 가 소비하는 정확한 형식.
     */
    @Transactional(readOnly = true)
    public String exportFlowsCsv(LocalDate from, LocalDate to) {
        return buildFlowsCsv(investorTradeRepository.aggregateNetByDateStockInvestor(from, to));
    }

    /**
     * (일자,종목,투자자,순매수합) 집계 행 → CSV 피벗. 순수 함수(테스트 대상).
     * 한쪽 투자자만 랭킹에 있는 (일자,종목)은 없는 쪽을 빈칸으로 — 0(균형)으로 위장하지 않는다(§4c,
     * pandas read_csv 는 빈칸을 NaN 으로 읽어 미수집으로 처리).
     */
    static String buildFlowsCsv(List<Object[]> rows) {
        StringBuilder sb = new StringBuilder("date,stock_code,frgn_net_eok,inst_net_eok\n");
        java.util.LinkedHashMap<String, BigDecimal[]> pivot = new java.util.LinkedHashMap<>();
        for (Object[] r : rows) {
            String key = r[0] + "," + r[1];   // date,stockCode
            BigDecimal[] cell = pivot.computeIfAbsent(key, k -> new BigDecimal[2]);
            if ("FOREIGN".equals(r[2])) cell[0] = (BigDecimal) r[3];
            else if ("INSTITUTION".equals(r[2])) cell[1] = (BigDecimal) r[3];
        }
        for (Map.Entry<String, BigDecimal[]> e : pivot.entrySet()) {
            sb.append(e.getKey()).append(',')
              .append(e.getValue()[0] != null ? e.getValue()[0].stripTrailingZeros().toPlainString() : "").append(',')
              .append(e.getValue()[1] != null ? e.getValue()[1].stripTrailingZeros().toPlainString() : "").append('\n');
        }
        return sb.toString();
    }

    /**
     * 연속 매수 종목 조회
     * 특정 투자자가 N일 연속으로 순매수 상위에 오른 종목 찾기
     *
     * [성능 최적화]
     * - 기존: 30일간 등장한 모든 종목을 전수 조사 (비효율적)
     * - 개선: 가장 최근 거래일에 매수한 종목만 후보군으로 추려서 분석
     *         (오늘 매수하지 않은 종목은 이미 연속이 끊긴 것이므로 제외)
     *
     * [캐싱] 장 마감 후 하루에 한 번 변경되므로 1시간 TTL 캐시 적용
     * - Cache Key: investorType + "_" + minDays (예: "FOREIGN_5")
     * - 데이터 수집 시 캐시 자동 초기화
     *
     * @param investorType 투자자 유형 (FOREIGN, INSTITUTION, INDIVIDUAL)
     * @param minDays 최소 연속 일수 (기본 3일)
     */
    @Cacheable(
            value = "consecutiveBuys",
            key = "#investorType + '_' + (#minDays != null ? #minDays : 3)",
            unless = "#result == null || #result.isEmpty()"
    )
    public List<ConsecutiveBuyDto> getConsecutiveBuyStocks(String investorType, Integer minDays) {
        if (minDays == null || minDays < 1) {
            minDays = 3;
        }

        // 최근 거래일 목록 조회 (최대 30일)
        List<LocalDate> tradeDates = investorTradeRepository.findDistinctTradeDates(investorType);
        if (tradeDates.isEmpty()) {
            log.info("거래 데이터가 없습니다. 투자자: {}", investorType);
            return Collections.emptyList();
        }

        log.info("거래일 수: {} (투자자: {})", tradeDates.size(), investorType);

        // 데이터가 minDays보다 적으면 빈 결과 반환 (사용자가 요청한 기준을 낮추지 않음)
        if (tradeDates.size() < minDays) {
            log.info("데이터가 {}일뿐이므로 {}일 연속 매수 종목을 찾을 수 없습니다.", tradeDates.size(), minDays);
            return Collections.emptyList();
        }

        // 최근 30일 데이터만 분석
        int daysToAnalyze = Math.min(tradeDates.size(), 30);
        LocalDate latestDate = tradeDates.get(0);  // 가장 최근 거래일
        LocalDate startDate = tradeDates.get(daysToAnalyze - 1);

        // 해당 기간의 매수 데이터 조회
        List<InvestorDailyTrade> buyTrades = investorTradeRepository
                .findBuyTradesForConsecutiveAnalysis(investorType, startDate, latestDate);

        if (buyTrades.isEmpty()) {
            log.info("매수 데이터가 없습니다. 투자자: {}, 기간: {} ~ {}", investorType, startDate, latestDate);
            return Collections.emptyList();
        }

        // ========== [개선 1] 후보군 추출: 가장 최근 거래일에 매수한 종목만 ==========
        // 오늘(latestDate) 매수하지 않은 종목은 이미 연속이 끊긴 것이므로 분석 대상에서 제외
        Set<String> candidateStocks = buyTrades.stream()
                .filter(t -> t.getTradeDate().equals(latestDate))
                .map(InvestorDailyTrade::getStockCode)
                .collect(Collectors.toSet());

        log.debug("후보 종목 수: {} (최근 거래일 {} 매수 종목)", candidateStocks.size(), latestDate);

        // 일자별로 종목 코드 집합 만들기
        Map<LocalDate, Set<String>> dailyStocks = new LinkedHashMap<>();

        // ========== [개선 3] 날짜 비교로 확실하게 최신 데이터 저장 ==========
        Map<String, InvestorDailyTrade> latestTradeByStock = new HashMap<>();

        for (InvestorDailyTrade trade : buyTrades) {
            dailyStocks.computeIfAbsent(trade.getTradeDate(), k -> new HashSet<>())
                    .add(trade.getStockCode());

            // merge로 날짜 비교하여 확실하게 최신 데이터 저장
            latestTradeByStock.merge(
                    trade.getStockCode(),
                    trade,
                    (existing, newTrade) -> {
                        if (newTrade.getTradeDate() == null) return existing;
                        if (existing.getTradeDate() == null) return newTrade;
                        return newTrade.getTradeDate().isAfter(existing.getTradeDate())
                                ? newTrade : existing;
                    }
            );
        }

        // 종목별 일별 순매수 금액 맵 (null 처리)
        Map<String, Map<LocalDate, BigDecimal>> stockDailyAmounts = buyTrades.stream()
                .collect(Collectors.groupingBy(
                        InvestorDailyTrade::getStockCode,
                        Collectors.toMap(
                                InvestorDailyTrade::getTradeDate,
                                t -> t.getNetBuyAmount() != null ? t.getNetBuyAmount() : BigDecimal.ZERO,
                                (a, b) -> a
                        )
                ));

        // 일수는 확정치로 — 순위 행은 그날 상위 30 에 든 날만 있어 순위 밖으로 밀린 날 연속이 끊겼다(2026-11-06).
        // 목록에 드는 종목은 그대로 최근 거래일 순위 안이다(후보군은 위에서 순위 행으로 정했다).
        for (com.myplatform.backend.entity.InvestorStockDaily row : confirmedRows(candidateStocks, startDate, latestDate)) {
            BigDecimal net = ConfirmedNetBuys.netOf(row, investorType);
            if (net == null) continue;
            Set<String> stocksOnDate = dailyStocks.computeIfAbsent(row.getTradeDate(), k -> new HashSet<>());
            if (net.signum() > 0) {
                stocksOnDate.add(row.getStockCode());
                stockDailyAmounts.computeIfAbsent(row.getStockCode(), k -> new HashMap<>()).put(row.getTradeDate(), net);
            } else {
                stocksOnDate.remove(row.getStockCode());
            }
        }

        // 연속 매수 종목 찾기
        List<ConsecutiveBuyDto> result = new ArrayList<>();

        // ========== [개선 1] 후보군만 순회 (성능 최적화) ==========
        for (String stockCode : candidateStocks) {
            // 거래일 달력 기준 연속 매수일 — 수집 결측일은 연속을 끊는다(§4c, resolveConsecutiveBuyDates)
            List<LocalDate> streak = resolveConsecutiveBuyDates(
                    stockCode, latestDate, startDate, dailyStocks, marketCalendarService::isMarketClosed);

            int consecutiveDays = streak.size();
            LocalDate consecutiveEndDate = streak.isEmpty() ? null : streak.get(0);
            LocalDate consecutiveStartDate = streak.isEmpty() ? null : streak.get(streak.size() - 1);
            BigDecimal totalAmount = BigDecimal.ZERO;

            Map<LocalDate, BigDecimal> amounts = stockDailyAmounts.get(stockCode);
            if (amounts != null) {
                for (LocalDate date : streak) {
                    BigDecimal amt = amounts.get(date);
                    if (amt != null) {
                        totalAmount = totalAmount.add(amt);
                    }
                }
            }

            if (consecutiveDays >= minDays) {
                InvestorDailyTrade latestTrade = latestTradeByStock.get(stockCode);

                BigDecimal avgAmount = consecutiveDays > 0
                        ? totalAmount.divide(BigDecimal.valueOf(consecutiveDays), 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;

                ConsecutiveBuyDto dto = ConsecutiveBuyDto.builder()
                        .stockCode(stockCode)
                        .stockName(latestTrade.getStockName())
                        .investorType(investorType)
                        .investorTypeName(getInvestorTypeName(investorType))
                        .consecutiveDays(consecutiveDays)
                        .totalNetBuyAmount(totalAmount)
                        .avgDailyAmount(avgAmount)
                        .startDate(consecutiveStartDate)
                        .endDate(consecutiveEndDate)
                        .dataBasis(latestTrade.getDataBasis())
                        .currentPrice(latestTrade.getCurrentPrice())
                        .changeRate(latestTrade.getChangeRate())
                        .build();

                result.add(dto);
            }
        }

        // 연속 일수 내림차순, 누적 금액 내림차순 정렬
        result.sort((a, b) -> {
            int dayCompare = b.getConsecutiveDays().compareTo(a.getConsecutiveDays());
            if (dayCompare != 0) return dayCompare;
            return b.getTotalNetBuyAmount().compareTo(a.getTotalNetBuyAmount());
        });

        log.info("연속 매수 종목 조회 완료: {} - {}개 (후보군: {}, 최소 {}일)",
                investorType, result.size(), candidateStocks.size(), minDays);

        return result;
    }

    /**
     * 거래일 달력 기준 연속 매수일 계산 — streak 에 속한 날짜를 최신→과거 순으로 반환하는 순수 함수.
     *
     * <p>latestDate 부터 역행하며 주말·공휴일은 건너뛴다. 단 <b>거래일인데 dailyStocks 에
     * 그 날짜 행이 통째로 없으면 수집 결측</b>(그날 매수 여부를 알 수 없음)이므로 연속을 끊는다 —
     * 이전 구현은 "데이터가 있는 날짜"만 이어 세어 결측일을 인접일처럼 붙여 consecutiveDays 를
     * 부풀렸다(§4c 위반). 임시공휴일 등 달력 미수록 휴일은 결측으로 보여 끊길 수 있으나
     * 과소 판정 방향이라 안전한 열화다.
     */
    static List<LocalDate> resolveConsecutiveBuyDates(String stockCode,
                                                      LocalDate latestDate,
                                                      LocalDate earliestDate,
                                                      Map<LocalDate, Set<String>> dailyStocks,
                                                      java.util.function.Predicate<LocalDate> isMarketClosed) {
        List<LocalDate> streak = new ArrayList<>();
        LocalDate d = latestDate;
        while (!d.isBefore(earliestDate)) {
            if (isMarketClosed.test(d)) {
                d = d.minusDays(1);
                continue;
            }
            Set<String> stocksOnDate = dailyStocks.get(d);
            if (stocksOnDate == null || !stocksOnDate.contains(stockCode)) {
                break;
            }
            streak.add(d);
            d = d.minusDays(1);
        }
        return streak;
    }

    /**
     * 전체 투자자의 연속 매수 종목 조회
     *
     * [개선] PENSION(연기금) 투자자 추가
     */
    public Map<String, List<ConsecutiveBuyDto>> getAllConsecutiveBuyStocks(Integer minDays) {
        Map<String, List<ConsecutiveBuyDto>> result = new LinkedHashMap<>();  // 순서 유지

        result.put("FOREIGN", getConsecutiveBuyStocks("FOREIGN", minDays));
        result.put("INSTITUTION", getConsecutiveBuyStocks("INSTITUTION", minDays));
        result.put("PENSION", getConsecutiveBuyStocks("PENSION", minDays));  // 연기금 추가
        result.put("INDIVIDUAL", getConsecutiveBuyStocks("INDIVIDUAL", minDays));

        return result;
    }

    /**
     * 연속 매수 캐시 초기화
     * - 수동으로 캐시를 비우고 싶을 때 사용
     * - 장 마감(16:00) 스케줄러에서 자동 호출
     */
    @CacheEvict(value = "consecutiveBuys", allEntries = true)
    public void clearConsecutiveBuysCache() {
        log.info("연속 매수 캐시 초기화 완료 (consecutiveBuys)");
    }

    /**
     * 장 마감 후 캐시 자동 초기화 (매일 15:55)
     * - 15:50 InvestorTradeScheduler.collectAfterMarketClose 직후, 16:05 warmConsecutiveBuys 직전에 실행
     * - 순서: 15:50 수집(@CacheEvict 포함) → 15:55 evict(보강) → 16:05 warm(최종 캐시 채우기)
     * - 기존 16:10은 16:05 warm 결과를 도로 비워버려 워밍이 무의미해지는 버그였음
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 55 15 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledCacheEvict() {
        clearConsecutiveBuysCache();
        log.info("장 마감 후 연속 매수 캐시 스케줄 초기화 완료 (15:55)");
    }

    /**
     * 데이터 수집 상태 조회
     */
    public InvestorDataStatusDto getDataStatus() {
        // 외국인 거래일 수
        List<LocalDate> foreignDates = investorTradeRepository.findDistinctTradeDates("FOREIGN");
        LocalDate foreignLatestDate = foreignDates.isEmpty() ? null : foreignDates.get(0);
        LocalDate foreignOldestDate = foreignDates.isEmpty() ? null : foreignDates.get(foreignDates.size() - 1);

        // 기관 거래일 수
        List<LocalDate> instDates = investorTradeRepository.findDistinctTradeDates("INSTITUTION");
        LocalDate institutionLatestDate = instDates.isEmpty() ? null : instDates.get(0);

        // 전체 최근 거래일
        LocalDate latestDate = investorTradeRepository.findLatestTradeDate();

        // 데이터 충분 여부 (최소 3일)
        boolean hasEnoughData = foreignDates.size() >= 3 && instDates.size() >= 3;
        String message = hasEnoughData
                ? "충분한 데이터가 있습니다. (" + foreignDates.size() + "일치)"
                : "데이터 수집 중입니다. 매일 15:50에 자동 수집되며, 3일 이상 누적되면 연속 매수 패턴 분석이 가능합니다. (현재 " + foreignDates.size() + "일치)";

        return InvestorDataStatusDto.builder()
                .foreignTradeDays(foreignDates.size())
                .foreignLatestDate(foreignLatestDate)
                .foreignOldestDate(foreignOldestDate)
                .institutionTradeDays(instDates.size())
                .institutionLatestDate(institutionLatestDate)
                .latestTradeDate(latestDate)
                .hasEnoughData(hasEnoughData)
                .message(message)
                .build();
    }
}
