package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 글로벌 선물 시세 서비스 (Yahoo Finance + KIS API 기반)
 *
 * - 코스피200 선물 — KIS API (정규장 + 야간선물 지원)
 * - 나스닥100 선물 (NQ=F)
 * - S&P500 선물 (ES=F)
 * - 다우 선물 (YM=F)
 * - WTI 원유 선물 (CL=F)
 * - 금 선물 (GC=F)
 * - 구리 선물 (HG=F)
 * - 달러 인덱스 (DX-Y.NYB)
 * - 유로/달러 (EURUSD=X), 달러/엔 (USDJPY=X)
 * - 달러/원 (KRW=X)
 * - VIX 공포지수 (^VIX)
 * - 미국 10년물 금리 (^TNX)
 * - CNN Fear & Greed Index
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GlobalFuturesService {

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final KisApiService kisApiService;
    private final MarketCalendarService marketCalendar;

    private static final String YAHOO_FINANCE_URL = "https://query1.finance.yahoo.com/v8/finance/chart/%s?interval=1d&range=1d";

    // 선물 종목 정의 (Yahoo Finance 심볼)
    private static final Map<String, FuturesInfo> FUTURES_MAP = new LinkedHashMap<>();

    /**
     * 미국 현물 지수 — '간밤 미국장'(OvernightUsMarketService) 전용이라 선물 목록(getAllFuturesQuotes·isKnownSymbol)에는
     * 넣지 않는다(2026-10-04). ES=F·NQ=F 는 CME 선물이라 08시(KST)엔 새 세션이 1시간째 거래 중이고 Yahoo 등락률은 그
     * 1시간치다 — 운영 스냅샷 9/15: SOX(현물) −5.86% 인 날 ES +0.05%·NQ +0.03%. 간밤 정규장 움직임은 현물 지수 등락률이다.
     */
    private static final Map<String, FuturesInfo> CASH_INDEX_MAP = new LinkedHashMap<>();
    static {
        CASH_INDEX_MAP.put("SPX", new FuturesInfo("SPX", "^GSPC", "S&P500 지수", "S&P500", "index", "NYSE"));
        CASH_INDEX_MAP.put("NDX", new FuturesInfo("NDX", "^NDX", "나스닥100 지수", "나스닥100", "index", "NASDAQ"));
    }

    static {
        // ⚠ ^KS200 은 KOSPI200 "현물 지수"(Yahoo) — KIS 선물 경로 실패 시의 근사 폴백이지 선물가가 아님(§4c 인지).
        FUTURES_MAP.put("KM", new FuturesInfo("KM", "^KS200", "코스피200 선물", "코스피200", "index", "KRX"));
        FUTURES_MAP.put("NQ", new FuturesInfo("NQ", "NQ=F", "나스닥100 선물", "나스닥100", "index", "CME"));
        FUTURES_MAP.put("ES", new FuturesInfo("ES", "ES=F", "S&P500 E-mini", "S&P500", "index", "CME"));
        FUTURES_MAP.put("YM", new FuturesInfo("YM", "YM=F", "다우 E-mini", "다우존스", "index", "CBOT"));
        // 작업3 — 필라델피아 반도체 지수(간밤 미국장 tilt 용, 한국 반도체 비중 커 별도 추적). Yahoo 지수라 marketState=None 가능.
        FUTURES_MAP.put("SOX", new FuturesInfo("SOX", "^SOX", "필라델피아 반도체", "SOX", "index", "PHLX"));
        FUTURES_MAP.put("CL", new FuturesInfo("CL", "CL=F", "WTI 원유", "WTI", "commodity", "NYMEX"));
        FUTURES_MAP.put("BZ", new FuturesInfo("BZ", "BZ=F", "브렌트유", "Brent", "commodity", "ICE"));
        FUTURES_MAP.put("GC", new FuturesInfo("GC", "GC=F", "금 선물", "Gold", "commodity", "COMEX"));
        FUTURES_MAP.put("HG", new FuturesInfo("HG", "HG=F", "구리 선물", "Copper", "commodity", "COMEX"));
        FUTURES_MAP.put("DXY", new FuturesInfo("DXY", "DX-Y.NYB", "달러 인덱스", "DXY", "currency", "ICE"));
        FUTURES_MAP.put("6E", new FuturesInfo("6E", "EURUSD=X", "유로/달러", "EUR/USD", "currency", "CME"));
        FUTURES_MAP.put("6J", new FuturesInfo("6J", "USDJPY=X", "달러/엔", "USD/JPY", "currency", "CME"));
        FUTURES_MAP.put("KRW", new FuturesInfo("KRW", "KRW=X", "달러/원", "USD/KRW", "currency", "FX"));
        FUTURES_MAP.put("VIX", new FuturesInfo("VIX", "^VIX", "VIX 공포지수", "VIX", "volatility", "CBOE"));
        FUTURES_MAP.put("US10Y", new FuturesInfo("US10Y", "^TNX", "미국 10년물 금리", "US10Y", "bond", "CBOE"));
    }

    // 캐시 (60초)
    private final ConcurrentHashMap<String, CachedFutures> cache = new ConcurrentHashMap<>();
    private static final long CACHE_DURATION_MS = 60 * 1000;

    @Data
    @Builder
    public static class FuturesQuote {
        private String symbol;
        private String name;
        private String shortName;
        private String category;      // index, commodity, currency
        private String exchange;
        private BigDecimal currentPrice;
        private BigDecimal changePrice;
        private BigDecimal changeRate;
        private BigDecimal highPrice;
        private BigDecimal lowPrice;
        private BigDecimal volume;
        private String sign;          // 1:상한, 2:상승, 3:보합, 4:하한, 5:하락
        private String tradingTime;   // 실제 마켓 체결 시간 (Yahoo regularMarketTime)
        private String marketStatus;  // OPEN, CLOSED, PRE, POST
        private long dataAgeMinutes;  // 데이터 경과 시간 (분)
        private boolean stale;        // 데이터가 오래되었는지 (30분 이상)
        private LocalDateTime fetchedAt;
        private boolean success;
        private String errorMessage;
    }

    @Data
    public static class FuturesInfo {
        private final String symbol;        // 내부 키 (KM, NQ, CL 등)
        private final String yahooSymbol;   // Yahoo Finance 심볼
        private final String name;
        private final String shortName;
        private final String category;
        private final String exchange;
    }

    private static class CachedFutures {
        FuturesQuote quote;
        long timestamp;

        CachedFutures(FuturesQuote quote) {
            this.quote = quote;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isValid() {
            return System.currentTimeMillis() - timestamp < CACHE_DURATION_MS;
        }
    }

    /**
     * 전체 선물 시세 일괄 조회
     */
    public List<FuturesQuote> getAllFuturesQuotes() {
        List<FuturesQuote> quotes = new ArrayList<>();

        for (Map.Entry<String, FuturesInfo> entry : FUTURES_MAP.entrySet()) {
            FuturesQuote quote = getFuturesQuote(entry.getKey());
            quotes.add(quote);
        }

        return quotes;
    }

    /**
     * 개별 선물 시세 조회
     * - KM(코스피200 선물): KIS API 우선, Yahoo 폴백
     * - 기타: Yahoo Finance
     */
    /**
     * Yahoo 경로의 표시 이름 — KM 의 Yahoo 심볼 ^KS200 은 코스피200 <b>현물 지수</b>다. KIS 선물 조회가 실패해 여기로 오면
     * '코스피200 선물'이라 부르지 않는다(2026-10-03 — 예전엔 현물 지수가 선물·야간선물 카드에 선물 이름으로 떴다). 순수.
     */
    static String yahooDisplayName(String symbol, String mappedName) {
        if ("KM".equals(symbol)) return "코스피200 지수(현물 — 선물 조회 실패)";
        return mappedName;
    }

    /** 이 서비스가 아는 심볼(맵 키)인가 — 호출부가 Yahoo 티커를 넘기는 실수를 테스트로 막는다(AutoTradingBotVixSymbolTest). */
    static boolean isKnownSymbol(String symbol) {
        return symbol != null && FUTURES_MAP.containsKey(symbol);
    }

    public FuturesQuote getFuturesQuote(String symbol) {
        // 캐시 확인
        CachedFutures cached = cache.get(symbol);
        if (cached != null && cached.isValid()) {
            return cached.quote;
        }

        FuturesInfo info = FUTURES_MAP.containsKey(symbol) ? FUTURES_MAP.get(symbol) : CASH_INDEX_MAP.get(symbol);
        if (info == null) {
            return FuturesQuote.builder()
                    .symbol(symbol)
                    .success(false)
                    .errorMessage("알 수 없는 선물 심볼: " + symbol)
                    .fetchedAt(LocalDateTime.now())
                    .build();
        }

        // KM(코스피200): KIS API로 선물 데이터 조회 시도
        if ("KM".equals(symbol)) {
            FuturesQuote kisQuote = fetchKospiNightFutures(info);
            if (kisQuote != null && kisQuote.isSuccess()) {
                cache.put(symbol, new CachedFutures(kisQuote));
                return kisQuote;
            }
            log.info("[코스피선물] KIS API 실패, Yahoo 폴백 사용");
        }

        try {
            String url = String.format(YAHOO_FINANCE_URL, info.getYahooSymbol());

            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            headers.set("Accept", "application/json");

            HttpEntity<String> request = new HttpEntity<>(headers);
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, request, String.class);

            if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null) {
                log.warn("[해외선물] {} Yahoo Finance 응답 오류: {}", symbol, response.getStatusCode());
                return createErrorQuote(info, "API 응답 오류");
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode result = root.path("chart").path("result").get(0);

            if (result == null) {
                log.warn("[해외선물] {} Yahoo Finance 결과 없음", symbol);
                return createErrorQuote(info, "데이터 없음");
            }

            JsonNode meta = result.path("meta");
            BigDecimal currentPrice = parseBd(meta.path("regularMarketPrice").asText());
            BigDecimal prevClose = parseBd(meta.path("chartPreviousClose").asText());

            if (currentPrice == null) {
                return createErrorQuote(info, "현재가 없음");
            }

            // 등락 계산 — 모르면 null, 낮은 가격도 정밀하게(changeOf)
            Change change = changeOf(currentPrice, prevClose);
            BigDecimal changePrice = change.price();
            BigDecimal changeRate = change.rate();
            int scale = priceScale(currentPrice);

            // 고가/저가 — Yahoo 는 일부 지수(VIX·^TNX)에 0 을 준다: 0 은 모름(2026-10-02, 화면 '고가 0.00' 위장)
            BigDecimal highPrice = zeroAsMissing(parseBd(meta.path("regularMarketDayHigh").asText()));
            BigDecimal lowPrice = zeroAsMissing(parseBd(meta.path("regularMarketDayLow").asText()));
            BigDecimal volumeBd = parseBd(meta.path("regularMarketVolume").asText());

            // indicators fallback
            if (highPrice == null || lowPrice == null) {
                JsonNode indicators = result.path("indicators").path("quote").get(0);
                if (indicators != null) {
                    if (highPrice == null) highPrice = zeroAsMissing(getLastFromArray(indicators.path("high")));
                    if (lowPrice == null) lowPrice = zeroAsMissing(getLastFromArray(indicators.path("low")));
                    if (volumeBd == null) volumeBd = getLastFromArray(indicators.path("volume"));
                }
            }

            // 실제 마켓 체결 시간 추출
            String tradingTime = null;
            long regularMarketTimeEpoch = meta.path("regularMarketTime").asLong(0);
            if (regularMarketTimeEpoch > 0) {
                String timezone = meta.path("exchangeTimezoneName").asText("America/New_York");
                try {
                    ZonedDateTime marketTime = Instant.ofEpochSecond(regularMarketTimeEpoch)
                            .atZone(ZoneId.of(timezone));
                    ZonedDateTime kst = marketTime.withZoneSameInstant(ZoneId.of("Asia/Seoul"));
                    tradingTime = kst.format(DateTimeFormatter.ofPattern("MM/dd HH:mm (E)", Locale.KOREAN)) + " KST";
                } catch (Exception e) {
                    log.debug("시간 변환 실패: {}", e.getMessage());
                }
            }

            // 마켓 상태 — 응답에 없으면 null(모름). 예전엔 없을 때 "CLOSED" 로 채워 장중(10/2 11:28)에도 머리말이
            // "장마감"이었다(2026-10-02 화면 점검). 모르는 것을 닫혔다고 말하지 않는다(§4c) — 화면은 null 이면 배지를 안 그린다.
            String marketStatus = marketStateOrNull(meta);

            // 데이터 경과 시간 계산
            long dataAgeMinutes = 0;
            boolean stale = false;
            if (regularMarketTimeEpoch > 0) {
                long nowEpoch = Instant.now().getEpochSecond();
                dataAgeMinutes = (nowEpoch - regularMarketTimeEpoch) / 60;
                stale = dataAgeMinutes > 30; // 30분 이상 경과 시 stale
            }

            // sign 결정 — 등락을 모르면 부호도 모른다(null)
            String sign = null;
            if (changeRate != null) {
                sign = "3"; // 보합
                if (changeRate.compareTo(BigDecimal.ZERO) > 0) sign = "2"; // 상승
                else if (changeRate.compareTo(BigDecimal.ZERO) < 0) sign = "5"; // 하락
            }

            FuturesQuote quote = FuturesQuote.builder()
                    .symbol(symbol)
                    .name(yahooDisplayName(symbol, info.getName()))
                    .shortName(info.getShortName())
                    .category(info.getCategory())
                    .exchange(info.getExchange())
                    .currentPrice(currentPrice.setScale(scale, RoundingMode.HALF_UP))
                    .changePrice(changePrice)
                    .changeRate(changeRate)
                    .highPrice(highPrice != null ? highPrice.setScale(scale, RoundingMode.HALF_UP) : null)
                    .lowPrice(lowPrice != null ? lowPrice.setScale(scale, RoundingMode.HALF_UP) : null)
                    .volume(volumeBd)
                    .sign(sign)
                    .tradingTime(tradingTime)
                    .marketStatus(marketStatus)
                    .dataAgeMinutes(dataAgeMinutes)
                    .stale(stale)
                    .fetchedAt(LocalDateTime.now())
                    .success(true)
                    .build();

            cache.put(symbol, new CachedFutures(quote));
            log.debug("[해외선물] {} - {}p ({}%)", info.getName(), currentPrice, changeRate);
            return quote;

        } catch (Exception e) {
            log.error("[해외선물] {} 조회 실패: {}", symbol, e.getMessage());
        }

        return createErrorQuote(info, "조회 실패");
    }

    /**
     * 코스피 영향 예측 생성 (복합 가중치 모델)
     *
     * 가중치 배분:
     * - 나스닥100 선물: 35% (미국 기술주 연동)
     * - S&P500 선물: 15% (글로벌 대형주)
     * - WTI 원유: 15% (에너지·인플레 리스크)
     * - 달러/원 환율: 20% (외국인 자금 흐름 핵심)
     * - VIX 공포지수: 15% (시장 변동성)
     */
    public Map<String, Object> getKospiImpactAnalysis() {
        List<FuturesQuote> quotes = getAllFuturesQuotes();
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        Map<String, Object> analysis = analyzeImpact(quotes, now, lastUsSession(now));
        analysis.put("fearGreed", getFearGreedIndex());
        return analysis;
    }

    /** 코스피가 아직 반영하지 못한 미국 세션의 나스닥100 현물 등락률 — 그 시간대가 아니거나 모르면 null. */
    public Double lastNdxSessionRate() {
        return lastUsSession(LocalDateTime.now(ZoneId.of("Asia/Seoul"))).ndxRate();
    }

    /** 코스피가 아직 반영하지 못한 직전 미국 세션 — 그 시간대가 아니거나 시세가 없으면 비어 있다. */
    private LastUsSession lastUsSession(LocalDateTime kstNow) {
        if (!usCloseNotYetInKospi(kstNow, marketCalendar)) return LastUsSession.NONE;
        return new LastUsSession(OvernightUsMarketService.sessionRateOrNull(getFuturesQuote("NDX"), kstNow, marketCalendar),
                OvernightUsMarketService.sessionRateOrNull(getFuturesQuote("SPX"), kstNow, marketCalendar));
    }

    /** 가중 지표 수 — 나스닥100·S&P500·WTI·달러/원·VIX. */
    static final int IMPACT_FACTOR_TOTAL = 5;

    /**
     * 점수·등급 계산(네트워크 없음, 테스트 대상). 가중 지표를 하나도 받지 못하면 판단 보류 — 점수는 50(중립)에서 시작해
     * 지표만큼 움직이므로, 지표가 없을 때의 50·'보합 출발 예상'은 계산값이 아니라 시작값이었다(2026-10-03, §4c).
     */
    Map<String, Object> analyzeImpact(List<FuturesQuote> quotes) {
        return analyzeImpact(quotes, LocalDateTime.now(ZoneId.of("Asia/Seoul")));
    }

    /**
     * '출발 예상'은 코스피가 열리기 전(장 시작 전·마감 뒤·주말 — 다음 출발)에만 맞는 말이다. 평일 09:00~15:30 엔 이미 열린 장이라
     * 해외 지표가 가리키는 방향이라고만 말한다(2026-10-06 화면 점검: 09:30 에 '보합 출발 예상'). 휴장 평일도 이 말은 틀리지 않는다.
     * 순수 함수.
     */
    static String directionHeadline(String direction, LocalDateTime kstNow) {
        boolean weekday = kstNow != null && kstNow.getDayOfWeek() != DayOfWeek.SATURDAY
                && kstNow.getDayOfWeek() != DayOfWeek.SUNDAY;
        boolean inSession = weekday && !kstNow.toLocalTime().isBefore(LocalTime.of(9, 0))
                && kstNow.toLocalTime().isBefore(LocalTime.of(15, 30));
        return inSession ? direction + " — 해외 지표 기준" : direction + " 출발 예상";
    }

    /** 'VIX ≥25 지난 값 — 위기 판정 건너뜀' 로그를 마지막으로 남긴 상태(날짜:구간) — 같은 상태면 되풀이하지 않는다(§5). */
    private final java.util.concurrent.atomic.AtomicReference<String> staleCrisisSkipLogged =
            new java.util.concurrent.atomic.AtomicReference<>("");

    Map<String, Object> analyzeImpact(List<FuturesQuote> quotes, LocalDateTime kstNow) {
        return analyzeImpact(quotes, kstNow, LastUsSession.NONE);
    }

    /**
     * 직전 미국 세션의 현물 지수 등락률 — 모르면 null. 선물은 새 CME 세션 기준이라 간밤 낙폭을 담지 못한다(2026-11-06: 나스닥100 현물
     * −6.36% 인 아침에 선물 −0.52% → '보합 출발 예상').
     */
    record LastUsSession(Double ndxRate, Double spxRate) {
        static final LastUsSession NONE = new LastUsSession(null, null);
    }

    /** 이보다 이른 새벽(화~토)엔 미국 장이 아직 열려 있을 수 있다 — 서머타임 기준 마감(05:00 KST). */
    private static final LocalTime US_CLOSED = LocalTime.of(5, 0);
    /** 그날 밤 미국 장이 열리는 시각 — 서머타임 기준(22:30 KST). */
    private static final LocalTime US_OPEN = LocalTime.of(22, 30);

    /**
     * 미국 장이 끝난 뒤 코스피가 아직 안 열렸나 — 순수 함수. 평소엔 평일 05:00~09:00, 토 05:00 부터 월 09:00 까지다. 여는 시각과 휴장일은 달력이
     * 정한다(2026-12-24): 평일 휴장일(12/25)은 09:00 이 지나도 열리지 않으니 그날 밤 미국 장이 열릴 때까지, 연초 개장일(1/4)은 10:00 까지.
     */
    static boolean usCloseNotYetInKospi(LocalDateTime kstNow, MarketCalendarService calendar) {
        LocalDate today = kstNow.toLocalDate();
        LocalTime t = kstNow.toLocalTime();
        DayOfWeek day = kstNow.getDayOfWeek();
        if (day == DayOfWeek.SUNDAY) return true;
        if (day != DayOfWeek.MONDAY && t.isBefore(US_CLOSED)) return false;
        if (!calendar.isMarketClosed(today)) return t.isBefore(calendar.marketOpenOf(today));
        return day == DayOfWeek.SATURDAY || t.isBefore(US_OPEN);
    }

    Map<String, Object> analyzeImpact(List<FuturesQuote> quotes, LocalDateTime kstNow, LastUsSession lastSession) {
        Map<String, Object> analysis = new LinkedHashMap<>();

        // 종목별 추출
        Map<String, FuturesQuote> quoteMap = new LinkedHashMap<>();
        for (FuturesQuote q : quotes) {
            if (q.isSuccess()) quoteMap.put(q.getSymbol(), q);
        }

        // 복합 점수 계산 (0~100, 50=중립)
        double weightedScore = 50.0;
        List<Map<String, Object>> riskFactors = new ArrayList<>();

        // 1) 나스닥100 (가중치 35%) — 코스피가 아직 반영 못 한 미국 세션이 있으면 그 현물 등락률, 아니면 선물
        FuturesQuote nq = quoteMap.get("NQ");
        Double nqRate = lastSession.ndxRate() != null ? lastSession.ndxRate() : rateOf(nq);
        if (nqRate != null) {
            double nqContrib = clampContrib(nqRate * 7.0); // ±1% → ±7점
            weightedScore += nqContrib * 0.35;
            riskFactors.add(createFactor(lastSession.ndxRate() != null ? "나스닥100 간밤" : "나스닥100", nqRate, indexFactorSignal(nqRate), 35));
        }

        // 2) S&P500 (가중치 15%) — 같은 규칙
        FuturesQuote es = quoteMap.get("ES");
        Double esRate = lastSession.spxRate() != null ? lastSession.spxRate() : rateOf(es);
        if (esRate != null) {
            double esContrib = clampContrib(esRate * 6.0);
            weightedScore += esContrib * 0.15;
            riskFactors.add(createFactor(lastSession.spxRate() != null ? "S&P500 간밤" : "S&P500", esRate, indexFactorSignal(esRate), 15));
        }

        // 3) WTI 원유 (가중치 15%) - 유가 급등은 코스피에 악재
        FuturesQuote cl = quoteMap.get("CL");
        if (cl != null && cl.getChangeRate() != null) {
            double clRate = cl.getChangeRate().doubleValue();
            // 유가 상승 → 코스피 약세 (역방향), 단 소폭(±2% 이내)은 무시
            double clContrib = 0;
            if (Math.abs(clRate) > 2.0) {
                clContrib = clampContrib(-clRate * 3.0); // 유가 5% 급등 → -15점
            } else {
                clContrib = clampContrib(-clRate * 1.5);
            }
            weightedScore += clContrib * 0.15;
            String clSignal = clRate > 3.0 ? "NEGATIVE" : clRate < -3.0 ? "POSITIVE" : "NEUTRAL";
            riskFactors.add(createFactor("WTI 원유", clRate, clSignal, 15));
        }

        // 4) 달러/원 환율 (가중치 20%) - 원화 약세(환율 상승)는 외국인 이탈 → 코스피 약세
        FuturesQuote krw = quoteMap.get("KRW");
        if (krw != null && krw.getChangeRate() != null) {
            double krwRate = krw.getChangeRate().doubleValue();
            // 환율 상승(원화 약세) → 코스피 하락
            double krwContrib = clampContrib(-krwRate * 8.0); // ±0.5% → ±4점
            weightedScore += krwContrib * 0.20;
            String krwSignal = krwRate > 0.3 ? "NEGATIVE" : krwRate < -0.3 ? "POSITIVE" : "NEUTRAL";
            riskFactors.add(createFactor("달러/원", krwRate, krwSignal, 20));
        }

        // 5) VIX 공포지수 (가중치 15%) - VIX 상승 → 공포 → 코스피 약세
        FuturesQuote vix = quoteMap.get("VIX");
        if (vix != null && vix.getCurrentPrice() != null) {
            double vixLevel = vix.getCurrentPrice().doubleValue();
            double vixRate = vix.getChangeRate() != null ? vix.getChangeRate().doubleValue() : 0;
            boolean vixStale = vix.isStale() || vix.getDataAgeMinutes() > 120;

            double vixContrib = 0;

            if (vixStale) {
                // ★ stale 데이터: 가중치 절반으로 축소 (2시간+ 지난 데이터는 신뢰도 낮음)
                if (vixLevel >= 30) vixContrib = -7;
                else if (vixLevel >= 25) vixContrib = -5;
                else if (vixLevel >= 20) vixContrib = -2;
                else if (vixLevel < 15) vixContrib = 1;
                log.debug("[코스피 전망] VIX stale 데이터 ({}분 전) — 가중치 절반 적용", vix.getDataAgeMinutes());
            } else {
                // 실시간 데이터: 정상 가중치
                if (vixLevel >= 30) vixContrib = -15;
                else if (vixLevel >= 25) vixContrib = -10;
                else if (vixLevel >= 20) vixContrib = -5;
                else if (vixLevel < 15) vixContrib = 3;

                // VIX 급등/급락 시 추가 조정 (stale이 아닐 때만)
                if (vixRate > 10) vixContrib -= 8;
                else if (vixRate > 5) vixContrib -= 4;
                else if (vixRate <= -10) vixContrib += 8;
                else if (vixRate <= -5) vixContrib += 5;
            }

            vixContrib = clampContrib(vixContrib);
            weightedScore += vixContrib * 0.15;

            String vixSignal;
            if (vixStale) {
                vixSignal = "NEUTRAL"; // stale 데이터는 중립 처리
            } else if (vixLevel >= 25) {
                vixSignal = "NEGATIVE";
            } else if (vixLevel < 18) {
                vixSignal = "POSITIVE";
            } else {
                vixSignal = "NEUTRAL";
            }
            riskFactors.add(createFactor("VIX", vixRate, vixSignal, 15));
        }

        // KOSPI200 보정 (stale 데이터는 제외 — 전날 야간선물 데이터로 오늘 분석 왜곡 방지)
        FuturesQuote kospi = quoteMap.get("KM");
        if (kospi != null && kospi.getChangeRate() != null && !kospi.isStale()) {
            double kRate = kospi.getChangeRate().doubleValue();
            weightedScore += clampContrib(kRate * 3.0) * 0.10; // 소폭 보정
        }

        // 최종 점수 클램핑 (5~95)
        Integer impactScore = (int) Math.max(5, Math.min(95, Math.round(weightedScore)));

        // ============================================================
        // 임계값 오버라이드: 극단적 시장 상황 감지 시 가중치 점수 무시
        // ============================================================
        boolean thresholdOverride = false;
        List<String> overrideReasons = new ArrayList<>();

        // 조건 1: VIX >= 25 (공포 구간)
        // ★ stale 데이터(2시간+)인 경우 CRISIS 오버라이드 발동하지 않음
        if (vix != null && vix.getCurrentPrice() != null) {
            double vixLevel = vix.getCurrentPrice().doubleValue();
            double vixChangeRate = vix.getChangeRate() != null ? vix.getChangeRate().doubleValue() : 0;
            boolean vixStale = vix.isStale() || vix.getDataAgeMinutes() > 120;

            if (vixStale) {
                // stale 데이터: CRISIS 오버라이드 발동하지 않음 (가중치 점수만 반영). 로그는 정말 건너뛴 때(VIX ≥25)만,
                // 같은 상태면 하루 한 번 — 예전엔 VIX 15 에도 '(≥25)'라고 30초마다 남겼다(2026-10-07).
                if (vixLevel >= 25) {
                    String key = (kstNow != null ? kstNow.toLocalDate() : LocalDate.now(ZoneId.of("Asia/Seoul")))
                            + (vixLevel >= 30 ? ":30" : ":25");
                    if (!key.equals(staleCrisisSkipLogged.getAndSet(key))) {
                        log.info("[코스피 전망] VIX {} (≥25) but stale ({}분 전) — CRISIS 오버라이드 스킵",
                                String.format("%.1f", vixLevel), vix.getDataAgeMinutes());
                    }
                } else {
                    staleCrisisSkipLogged.set("");
                }
            } else {
                staleCrisisSkipLogged.set("");
                boolean isVixCalming = vixChangeRate <= -5.0;

                boolean subIndicatorsPositive = false;
                if (isVixCalming) {
                    boolean wtiOk = true;
                    boolean krwOk = true;
                    if (cl != null && cl.getChangeRate() != null) {
                        wtiOk = cl.getChangeRate().doubleValue() < 5.0;
                    }
                    if (krw != null && krw.getChangeRate() != null) {
                        krwOk = krw.getChangeRate().doubleValue() < 0.5;
                    }
                    subIndicatorsPositive = wtiOk && krwOk;
                }

                boolean marketCalming = isVixCalming && subIndicatorsPositive;

                if (vixLevel >= 30 && !marketCalming) {
                    thresholdOverride = true;
                    overrideReasons.add(String.format("VIX %.1f (극심한 공포)", vixLevel));
                } else if (vixLevel >= 25 && !marketCalming) {
                    thresholdOverride = true;
                    overrideReasons.add(String.format("VIX %.1f (공포)", vixLevel));
                } else if (vixLevel >= 25 && marketCalming) {
                    log.info("[코스피 전망] VIX {} (≥25) but 진정 국면 — VIX 변동 {}%, 오버라이드 해제",
                            String.format("%.1f", vixLevel), String.format("%.1f", vixChangeRate));
                }
            }
        }

        // 조건 2: WTI 원유 +10% 이상 폭등
        if (cl != null && cl.getChangeRate() != null) {
            double clRate = cl.getChangeRate().doubleValue();
            if (clRate >= 10.0) {
                thresholdOverride = true;
                overrideReasons.add(String.format("WTI 원유 +%.1f%% 폭등", clRate));
            }
        }

        // 조건 3: 브렌트유 +10% 이상 폭등
        FuturesQuote bz = quoteMap.get("BZ");
        if (bz != null && bz.getChangeRate() != null) {
            double bzRate = bz.getChangeRate().doubleValue();
            if (bzRate >= 10.0) {
                thresholdOverride = true;
                overrideReasons.add(String.format("브렌트유 +%.1f%% 폭등", bzRate));
            }
        }

        // 조건 4: 나스닥 -3% 이상 폭락
        if (nqRate != null && nqRate <= -3.0) {
            thresholdOverride = true;
            overrideReasons.add(String.format(lastSession.ndxRate() != null ? "나스닥 간밤 %.1f%% 폭락" : "나스닥 %.1f%% 폭락", nqRate));
        }

        // 등급 + 코멘트 결정
        String impact;
        String alertLevel;
        String comment;

        if (thresholdOverride) {
            // 임계값 오버라이드 → 강제 최악 등급
            impact = "NEGATIVE";
            alertLevel = "CRISIS";
            impactScore = 3; // 게이지 바 좌측 극단
            String reasons = String.join(" + ", overrideReasons);
            comment = buildComment(quoteMap, "폭락 경계 — " + reasons, lastSession);
            log.warn("[코스피 전망] 임계값 오버라이드 발동: {}", reasons);
        } else if (riskFactors.isEmpty()) {
            impact = null;
            alertLevel = "UNKNOWN";
            impactScore = null;
            comment = "해외 시세를 불러오지 못해 판단 보류 — 점수를 만들지 않았습니다.";
        } else if (impactScore <= 20) {
            impact = "NEGATIVE";
            alertLevel = "EXTREME_NEGATIVE";
            comment = buildComment(quoteMap, "극심한 하방 변동성 경고", lastSession);
        } else if (impactScore <= 35) {
            impact = "NEGATIVE";
            alertLevel = "NEGATIVE";
            comment = buildComment(quoteMap, "코스피 하방 압력 주의", lastSession);
        } else if (impactScore <= 45) {
            impact = "NEGATIVE";
            alertLevel = "WEAK_NEGATIVE";
            comment = buildComment(quoteMap, directionHeadline("소폭 약세", kstNow), lastSession);
        } else if (impactScore <= 55) {
            impact = "NEUTRAL";
            alertLevel = "NEUTRAL";
            comment = buildComment(quoteMap, directionHeadline("보합", kstNow), lastSession);
        } else if (impactScore <= 65) {
            impact = "POSITIVE";
            alertLevel = "WEAK_POSITIVE";
            comment = buildComment(quoteMap, directionHeadline("소폭 강세", kstNow), lastSession);
        } else if (impactScore <= 80) {
            impact = "POSITIVE";
            alertLevel = "POSITIVE";
            comment = buildComment(quoteMap, "코스피 긍정적 흐름 예상", lastSession);
        } else {
            impact = "POSITIVE";
            alertLevel = "EXTREME_POSITIVE";
            comment = buildComment(quoteMap, "강한 상승 모멘텀 예상", lastSession);
        }

        // 일부 지표만 받았으면 몇 개로 계산했는지 밝힌다 — 빠진 지표는 0(중립)으로 더해진 셈이다
        if (!riskFactors.isEmpty() && riskFactors.size() < IMPACT_FACTOR_TOTAL) {
            comment = comment + String.format(" (지표 %d/%d개로 계산 — 나머지는 시세 없음)",
                    riskFactors.size(), IMPACT_FACTOR_TOTAL);
        }

        analysis.put("impact", impact);
        analysis.put("alertLevel", alertLevel);
        analysis.put("impactScore", impactScore);
        analysis.put("comment", comment);
        analysis.put("factorCount", riskFactors.size());
        analysis.put("factorTotal", IMPACT_FACTOR_TOTAL);
        analysis.put("riskFactors", riskFactors);
        analysis.put("quotes", quotes);
        analysis.put("fetchedAt", LocalDateTime.now());

        return analysis;
    }

    /** 지수 선물 이름표의 보합권(±%) — 이 안의 움직임은 중립(2026-10-07). 점수 계산과 무관한 표시 규칙. */
    static final double INDEX_FLAT_BAND_PCT = 0.1;

    /**
     * 나스닥100·S&P500 선물의 '긍정/부정/중립' 이름표 — 순수 함수(2026-10-07 화면 점검). 예전엔 기여도 부호(0 초과면 긍정)라
     * 화면에 '+0.00%'·'+0.02%'로 보이는 움직임도 긍정·부정이 됐다. 같은 표의 WTI(±3%)·달러/원(±0.3%)처럼 보합권을 둔다.
     * 점수(impactScore)는 종전대로 등락률 전체를 쓴다.
     */
    static String indexFactorSignal(double rate) {
        if (rate >= INDEX_FLAT_BAND_PCT) return "POSITIVE";
        if (rate <= -INDEX_FLAT_BAND_PCT) return "NEGATIVE";
        return "NEUTRAL";
    }

    private double clampContrib(double value) {
        return Math.max(-20, Math.min(20, value));
    }

    private static Double rateOf(FuturesQuote q) {
        return q != null && q.getChangeRate() != null ? q.getChangeRate().doubleValue() : null;
    }

    private Map<String, Object> createFactor(String name, double changeRate, String signal, int weight) {
        Map<String, Object> factor = new LinkedHashMap<>();
        factor.put("name", name);
        factor.put("changeRate", Math.round(changeRate * 100.0) / 100.0);
        factor.put("signal", signal);
        factor.put("weight", weight);
        return factor;
    }

    /** 전일 대비 등락(차액·등락률). 모르면 둘 다 null. */
    record Change(BigDecimal price, BigDecimal rate) {}

    /**
     * 전일 종가 대비 등락 — 등락률은 반올림 전 차액으로 낸다(2026-10-06 화면 점검). 예전엔 차액을 소수 둘째 자리로 먼저 반올림해
     * 유로/달러(1.12)의 −0.0005·−0.04% 가 '0.00 (0.00%)'였다. 전일 종가가 없으면 모름(null) — 예전엔 0(보합)으로 채웠다(§4c).
     * 순수 함수.
     */
    static Change changeOf(BigDecimal current, BigDecimal prevClose) {
        if (current == null || prevClose == null || prevClose.signum() <= 0) return new Change(null, null);
        BigDecimal raw = current.subtract(prevClose);
        BigDecimal rate = raw.divide(prevClose, 8, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP);
        return new Change(raw.setScale(priceScale(current), RoundingMode.HALF_UP), rate);
    }

    /** 표시 자릿수 — 10 미만 가격(유로/달러·구리 등)은 소수 넷째 자리, 나머지는 둘째 자리. 순수 함수. */
    static int priceScale(BigDecimal price) {
        return price != null && price.abs().compareTo(BigDecimal.TEN) < 0 ? 4 : 2;
    }

    private String buildComment(Map<String, FuturesQuote> quoteMap, String headline, LastUsSession lastSession) {
        StringBuilder sb = new StringBuilder(headline).append(".");

        FuturesQuote nq = quoteMap.get("NQ");
        if (lastSession.ndxRate() != null) {
            sb.append(String.format(" 간밤 나스닥 %+.2f%%", lastSession.ndxRate()));
        } else if (nq != null && nq.getChangeRate() != null) {
            // NQ 는 나스닥 100 선물 — 지수(^NDX)와 다른 값이다(아시아 시간에도 움직인다)
            sb.append(String.format(" 나스닥 선물 %+.2f%%", nq.getChangeRate().doubleValue()));
        }

        FuturesQuote cl = quoteMap.get("CL");
        if (cl != null && cl.getChangeRate() != null && Math.abs(cl.getChangeRate().doubleValue()) > 1.0) {
            sb.append(String.format(", WTI %+.2f%%", cl.getChangeRate().doubleValue()));
        }

        FuturesQuote krw = quoteMap.get("KRW");
        if (krw != null && krw.getCurrentPrice() != null) {
            sb.append(String.format(", 원/달러 %.0f원", krw.getCurrentPrice().doubleValue()));
        }

        FuturesQuote vix = quoteMap.get("VIX");
        if (vix != null && vix.getCurrentPrice() != null) {
            double vixLevel = vix.getCurrentPrice().doubleValue();
            sb.append(String.format(", VIX %.1f(%s)", vixLevel, VixZone.label(vixLevel)));
        }

        sb.append(".");
        return sb.toString();
    }

    // ==================== 코스피200 선물 (KIS API) ====================

    // KIS 코스피 선물 마지막 성공 데이터 (장 갭 05:00~09:00 대비)
    private volatile FuturesQuote lastKisKospiQuote = null;

    /**
     * KIS API를 통한 코스피200 선물 현재가 조회
     * - 정규장(09:00~15:45) + 야간(18:00~05:00) 모두 지원
     * - 장 갭(05:00~09:00) 시 마지막 KIS 성공 데이터 반환
     */
    private FuturesQuote fetchKospiNightFutures(FuturesInfo info) {
        try {
            String contractCode = calculateFrontMonthCode();
            log.debug("[코스피선물] 근월물 코드: {}", contractCode);

            Map<String, Object> data = kisApiService.getFuturesCurrentPrice(contractCode);
            if (data == null || data.isEmpty()) {
                // KIS 실패 시 마지막 성공 데이터 반환 (장 갭 대비)
                if (lastKisKospiQuote != null) {
                    log.debug("[코스피선물] KIS API 미응답, 마지막 성공 데이터 사용 ({})",
                            lastKisKospiQuote.getTradingTime());
                    return lastKisKospiQuote;
                }
                return null;
            }

            // KIS API 필드 파싱 (futs_prpr / stck_prpr 등 다양한 필드명 대응)
            BigDecimal currentPrice = parseBd(getField(data, "futs_prpr", "stck_prpr"));
            if (currentPrice == null) {
                log.warn("[코스피선물] 현재가 필드를 찾을 수 없음. 응답 키: {}", data.keySet());
                return null;
            }

            BigDecimal changePrice = parseBd(getField(data, "futs_prdy_vrss", "prdy_vrss"));
            BigDecimal changeRate = parseBd(getField(data, "futs_prdy_ctrt", "prdy_ctrt"));
            BigDecimal highPrice = parseBd(getField(data, "futs_hgpr", "stck_hgpr"));
            BigDecimal lowPrice = parseBd(getField(data, "futs_lwpr", "stck_lwpr"));
            BigDecimal volume = parseBd(getField(data, "acml_vol"));
            String sign = getField(data, "prdy_vrss_sign");

            // 선물 이름 결정 (KIS 응답에 이름이 있으면 사용)
            String futuresName = getField(data, "rprs_mrkt_kor_name", "bstp_kor_isnm");
            if (futuresName == null || futuresName.isBlank()) {
                futuresName = "코스피200 선물";
            }

            // 시장 세션 판별 (KST 기준)
            ZonedDateTime nowKst = ZonedDateTime.now(ZoneId.of("Asia/Seoul"));
            int hour = nowKst.getHour();
            String marketStatus;
            boolean stale;
            if (hour >= 9 && hour < 16) {
                marketStatus = "OPEN";      // 정규장
                stale = false;
            } else if (hour >= 18 || hour < 5) {
                marketStatus = "NIGHT";     // 야간선물
                stale = false;
            } else {
                marketStatus = "CLOSED";    // 장 마감 (05:00~09:00, 16:00~18:00)
                stale = true;
            }

            // KIS 선물 시세 응답엔 체결 시각이 없다 — 이 시각은 조회 시각이다(데이터 시각처럼 보이지 않게 '조회'를 붙인다)
            String tradingTime = "조회 " + nowKst.format(DateTimeFormatter.ofPattern("MM/dd HH:mm (E)", Locale.KOREAN)) + " KST";

            FuturesQuote quote = FuturesQuote.builder()
                    .symbol("KM")
                    .name(futuresName)
                    .shortName("코스피200")
                    .category("index")
                    .exchange("KRX")
                    .currentPrice(currentPrice.setScale(2, RoundingMode.HALF_UP))
                    .changePrice(changePrice != null ? changePrice.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO)
                    .changeRate(changeRate != null ? changeRate.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO)
                    .highPrice(highPrice != null ? highPrice.setScale(2, RoundingMode.HALF_UP) : null)
                    .lowPrice(lowPrice != null ? lowPrice.setScale(2, RoundingMode.HALF_UP) : null)
                    .volume(volume)
                    .sign(sign != null ? sign : "3")
                    .tradingTime(tradingTime)
                    .marketStatus(marketStatus)
                    .dataAgeMinutes(0)
                    .stale(stale)
                    .fetchedAt(LocalDateTime.now())
                    .success(true)
                    .build();

            // 성공 데이터 저장 (장 갭 시 폴백용)
            lastKisKospiQuote = quote;
            return quote;

        } catch (Exception e) {
            log.error("[코스피선물] KIS API 조회 실패: {}", e.getMessage());
            // 실패 시 마지막 성공 데이터 반환
            if (lastKisKospiQuote != null) {
                log.debug("[코스피선물] 예외 발생, 마지막 성공 데이터 사용");
                return lastKisKospiQuote;
            }
            return null;
        }
    }

    /**
     * KOSPI200 선물 근월물 코드 계산.
     * 분기 만기: 3월, 6월, 9월, 12월 두번째 목요일.
     *
     * <p><b>코드 형식(2026-07-16 KIS 선물 마스터 {@code fo_idx_code.mst} 실물 확정)</b>:
     * {@code "1A01" + 연도끝자리 + 월2자리} — 예: 2026년 9월물 = {@code 1A01609}, 2027년 3월물 = {@code 1A01703}.
     * 구형 {@code "101"+월코드(3/6/9/C)+연도끝자리}(예 10166)는 마스터에 존재하지 않는 코드였음(grep ^101 = 0건)
     * — 이 버그로 KIS 선물 경로가 항상 빈 응답 → Yahoo 폴백이었다. ⚠ 단 마스터 코드로도 파생 시세
     * 권한/계좌 요건 미충족이면 여전히 빈 응답(2026-07-16 프로브에서 확인) — 그 경우도 폴백은 동일하게 동작.
     */
    String calculateFrontMonthCode() {
        return calculateFrontMonthCode(LocalDate.now());
    }

    /** 순수 계산(테스트 대상) — {@code today} 기준 근월물. 만기일 당일까지는 해당 분기물 유지. */
    static String calculateFrontMonthCode(LocalDate today) {
        int[] quarterMonths = {3, 6, 9, 12};

        for (int month : quarterMonths) {
            int year = today.getYear();
            if (month < today.getMonthValue()) {
                continue; // 이미 지난 분기
            }

            // 해당 분기월의 두 번째 목요일 계산
            LocalDate firstDay = LocalDate.of(year, month, 1);
            LocalDate firstThursday = firstDay.with(java.time.temporal.TemporalAdjusters.firstInMonth(DayOfWeek.THURSDAY));
            LocalDate secondThursday = firstThursday.plusWeeks(1);

            if (today.isBefore(secondThursday) || today.isEqual(secondThursday)) {
                // 만기일 이전이면 이 근월물 사용
                return frontMonthCode(year, month);
            }
        }

        // 올해 모든 분기가 지났으면 내년 3월물
        return frontMonthCode(today.getYear() + 1, 3);
    }

    /** 마스터 단축코드 조립 — "1A01" + 연도끝자리 + 월(2자리). fo_idx_code.mst 레이아웃과 동형. */
    private static String frontMonthCode(int year, int month) {
        return String.format("1A01%d%02d", year % 10, month);
    }

    private String getField(Map<String, Object> data, String... keys) {
        for (String key : keys) {
            Object val = data.get(key);
            if (val != null) {
                String s = val.toString().trim();
                if (!s.isEmpty() && !"0".equals(s)) return s;
            }
        }
        // 0도 유효한 값일 수 있으므로 재검사
        for (String key : keys) {
            Object val = data.get(key);
            if (val != null) return val.toString().trim();
        }
        return null;
    }

    public void clearCache() {
        cache.clear();
        fearGreedCache = null;
        log.info("해외선물 캐시 클리어됨");
    }

    // ==================== CNN Fear & Greed Index ====================
    private static final String FEAR_GREED_URL = "https://production.dataviz.cnn.io/index/fearandgreed/graphdata";
    private volatile Map<String, Object> fearGreedCache = null;
    private volatile long fearGreedCacheTime = 0;
    private static final long FEAR_GREED_CACHE_MS = 5 * 60 * 1000; // 5분 캐시

    /** Yahoo chart meta 의 marketState — 없거나 비면 null(모름). 순수 함수(테스트 대상). */
    static String marketStateOrNull(com.fasterxml.jackson.databind.JsonNode meta) {
        if (meta == null) return null;
        com.fasterxml.jackson.databind.JsonNode v = meta.get("marketState");
        if (v == null || v.isNull()) return null;
        String s = v.asText("").trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * CNN Fear & Greed Index 조회
     * @return { score: 25, rating: "Extreme Fear", previousClose: 28, change: -3 }
     */
    public Map<String, Object> getFearGreedIndex() {
        if (fearGreedCache != null && System.currentTimeMillis() - fearGreedCacheTime < FEAR_GREED_CACHE_MS) {
            return fearGreedCache;
        }

        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            headers.set("Accept", "application/json, text/plain, */*");
            headers.set("Referer", "https://edition.cnn.com/markets/fear-and-greed");
            headers.set("Accept-Language", "en-US,en;q=0.9");

            HttpEntity<String> request = new HttpEntity<>(headers);
            ResponseEntity<String> response = restTemplate.exchange(FEAR_GREED_URL, HttpMethod.GET, request, String.class);

            if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null) {
                log.warn("[Fear&Greed] API 응답 오류: {}", response.getStatusCode());
                return createFearGreedError("API 응답 오류");
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode fng = root.path("fear_and_greed");

            if (fng.isMissingNode()) {
                return createFearGreedError("데이터 없음");
            }

            double score = fng.path("score").asDouble(0);
            String rating = fng.path("rating").asText("Unknown");
            double previousClose = fng.path("previous_close").asDouble(0);
            double change = score - previousClose;

            // 한국어 등급 매핑
            String ratingKr;
            String level;
            if (score <= 25) { ratingKr = "극심한 공포"; level = "extreme-fear"; }
            else if (score <= 45) { ratingKr = "공포"; level = "fear"; }
            else if (score <= 55) { ratingKr = "중립"; level = "neutral"; }
            else if (score <= 75) { ratingKr = "탐욕"; level = "greed"; }
            else { ratingKr = "극심한 탐욕"; level = "extreme-greed"; }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("score", Math.round(score));
            result.put("rating", rating);
            result.put("ratingKr", ratingKr);
            result.put("level", level);
            result.put("previousClose", Math.round(previousClose));
            result.put("change", Math.round(change));
            result.put("fetchedAt", LocalDateTime.now().toString());

            fearGreedCache = result;
            fearGreedCacheTime = System.currentTimeMillis();
            log.debug("[Fear&Greed] Score: {} ({})", Math.round(score), rating);
            return result;

        } catch (Exception e) {
            log.error("[Fear&Greed] 조회 실패: {}", e.getMessage());
            return createFearGreedError("조회 실패: " + e.getMessage());
        }
    }

    private Map<String, Object> createFearGreedError(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("errorMessage", message);
        result.put("score", null);      // 모름 — 50(중립)으로 채우지 않는다
        result.put("ratingKr", "데이터 없음");
        result.put("level", "neutral");
        result.put("change", null);
        return result;
    }

    private FuturesQuote createErrorQuote(FuturesInfo info, String message) {
        return FuturesQuote.builder()
                .symbol(info.getSymbol())
                .name(info.getName())
                .shortName(info.getShortName())
                .category(info.getCategory())
                .exchange(info.getExchange())
                .success(false)
                .errorMessage(message)
                .fetchedAt(LocalDateTime.now())
                .build();
    }

    private BigDecimal parseBd(String value) {
        if (value == null || value.isEmpty() || "null".equals(value) || "-".equals(value)) {
            return null;
        }
        try {
            return new BigDecimal(value.replace(",", ""));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 정확히 0 인 고가·저가는 '모름'(순수). Yahoo 가 VIX·미국채 금리 같은 지수에 고가/저가 0 을 줘서 시세표에 "0.00" 이
     * 찍혔다(2026-10-02). 음수 가격은 실재할 수 있어(2020 WTI) 0 만 결측으로 본다.
     */
    static BigDecimal zeroAsMissing(BigDecimal v) {
        return v != null && v.signum() == 0 ? null : v;
    }

    private BigDecimal getLastFromArray(JsonNode array) {
        if (array == null || !array.isArray() || array.isEmpty()) return null;
        JsonNode last = array.get(array.size() - 1);
        if (last == null || last.isNull()) return null;
        return parseBd(last.asText());
    }
}
