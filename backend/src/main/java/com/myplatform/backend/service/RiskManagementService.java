package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto;
import com.myplatform.backend.dto.RiskAnalysisDto.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 리스크 관리 통합 서비스
 *
 * [기능]
 * 1. DART 공시 조회 → 위험 키워드 필터링
 * 2. 네이버 뉴스 검색 → 악재 뉴스 수집
 * 3. 규칙 기반 종합 리스크 점수 산출
 *
 * [리스크 레벨]
 * - SAFE (0~30점): 매매 가능
 * - WARNING (31~79점): 주의 필요
 * - DANGER (80~100점): 매수 금지
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RiskManagementService {

    private final DartService dartService;
    private final NaverSearchService naverSearchService;
    private final GoogleNewsService googleNewsService;
    // 블로킹 IO(DART/뉴스) 전용 풀 — executor 미지정 supplyAsync 는 ForkJoin commonPool(병렬도 코어-1)에서
    // 돌아, 코어 2 컨테이너에선 워커 1개가 외부 IO 에 막히면 commonPool 소비자 전체가 굶는다.
    // StockDetailService 와 같은 상세화면 경로라 같은 풀 공유.
    @org.springframework.beans.factory.annotation.Qualifier("stockDetailExecutor")
    private final java.util.concurrent.Executor stockDetailExecutor;

    // DANGER 임계값 (이 점수 이상이면 매수 금지)
    private static final int DANGER_THRESHOLD = 80;
    private static final int WARNING_THRESHOLD = 31;

    /**
     * 종목 리스크 종합 분석 (종목명만)
     */
    public RiskAnalysisDto analyzeRisk(String stockName) {
        return analyzeRisk(stockName, null);
    }

    /**
     * 종목 리스크 종합 분석 (종목코드 포함)
     *
     * @param stockName 종목명 (예: 삼성전자)
     * @param stockCode 종목코드 (예: 005930) - 네이버 금융 뉴스 크롤링용
     * @return 리스크 분석 결과
     */
    public RiskAnalysisDto analyzeRisk(String stockName, String stockCode) {
        log.info("[RiskManagement] 리스크 분석 시작: {} (코드: {})", stockName, stockCode);
        long startTime = System.currentTimeMillis();

        // 1. DART 공시 + 네이버 뉴스 병렬 조회 — 전용 executor + 실패는 빈 리스트로 흡수
        //    (.exceptionally 가 없으면 실패한 future 의 getNow 가 예외를 다시 던진다)
        // stockCode 를 받고도 이름 단독 경로를 타면 corpCode 이름 매칭 실패 시 KOSPI 한정(corp_cls=Y)
        // 전체검색 폴백으로 흘러 KOSDAQ 종목 공시가 조용히 빈 결과("위험 없음" 위장)가 된다 — 코드 우선.
        CompletableFuture<List<DartDisclosure>> disclosuresFuture =
                CompletableFuture.supplyAsync(() -> fetchDisclosures(stockCode, stockName), stockDetailExecutor)
                        .exceptionally(ex -> null);   // 실패 = 미확인(null) — 빈 목록('공시 없음')과 구분
        CompletableFuture<List<NewsItem>> newsFuture =
                CompletableFuture.supplyAsync(() -> fetchNews(stockName, stockCode), stockDetailExecutor)
                        .exceptionally(ex -> List.of());

        List<DartDisclosure> disclosures = null;
        List<NewsItem> news = List.of();

        try {
            // 두 조회 합산 20초 상한 — 이전엔 get(20s) 2회 직렬이라 최악 40초 대기였다
            CompletableFuture.allOf(disclosuresFuture, newsFuture).get(20, TimeUnit.SECONDS);
            disclosures = disclosuresFuture.getNow(null);
            news = newsFuture.getNow(List.of());
        } catch (Exception e) {
            log.warn("[RiskManagement] 데이터 조회 타임아웃/오류: {}", e.getMessage());
            // 완료된 쪽 결과만 회수, 미완료 공시는 미확인(null)으로 진행(부분 데이터 분석)
            if (disclosuresFuture.isDone()) disclosures = disclosuresFuture.getNow(null);
            if (newsFuture.isDone()) news = newsFuture.getNow(List.of());
        }
        boolean disclosuresChecked = disclosures != null;
        if (disclosures == null) disclosures = List.of();

        log.info("[RiskManagement] 데이터 조회 완료: 공시 {}건, 뉴스 {}건, {}ms",
                disclosures.size(), news.size(), System.currentTimeMillis() - startTime);

        // 2. 위험 공시 즉시 체크 (발견 시 DANGER 반환)
        List<DartDisclosure> dangerousDisclosures = dartService.filterDangerousDisclosures(disclosures);
        if (!dangerousDisclosures.isEmpty()) {
            log.warn("[RiskManagement] 위험 공시 발견: {} - {}건", stockName, dangerousDisclosures.size());
            RiskAnalysisDto danger = buildDangerResult(stockName, dangerousDisclosures, news);
            danger.setDisclosuresChecked(true);
            return danger;
        }

        // 3. 규칙 기반 리스크 분석
        RiskAnalysisDto result = performRuleBasedAnalysis(stockName, disclosures, news);
        result.setDisclosuresChecked(disclosuresChecked);
        if (!disclosuresChecked) {
            String why = "공시 조회 실패 — 공시 위험은 확인하지 못했습니다";
            result.setReason(NOTHING_FOUND.equals(result.getReason()) ? why : why + " · " + result.getReason());
        }

        long elapsed = System.currentTimeMillis() - startTime;
        log.info("[RiskManagement] 리스크 분석 완료: {} - Score: {}, Status: {}, 총 {}ms",
                stockName, result.getRiskScore(), result.getStatus(), elapsed);

        return result;
    }

    /**
     * DART 공시 조회 — 종목코드 우선 매핑 (corpCode 캐시 hit).
     * stockCode 가 null 이면 stockName 으로 fallback (기존 동작).
     */
    private List<DartDisclosure> fetchDisclosures(String stockCode, String stockName) {
        // 조회 실패·DART 미가용·종목 매핑 실패는 null(미확인) — 빈 목록('공시 없음')으로 흘리면 '안전'이 된다(2026-10-03, §4c).
        // 코드 우선 + 실패=null 규약은 quickDangerCheck 와 같은 searchDisclosuresOrNull 단일 경로.
        try {
            List<DartDisclosure> found = dartService.searchDisclosuresOrNull(stockCode, stockName);
            if (found == null) {
                log.warn("[RiskManagement] DART 공시 미확인(미가용·매핑 실패·조회 실패): {} ({})", stockName, stockCode);
            }
            return found;
        } catch (Exception e) {
            log.error("[RiskManagement] DART 공시 조회 실패: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 네이버 금융 종목 뉴스 조회
     * 1순위: 네이버 금융 종목별 뉴스 (종목코드 기반 - 금융 뉴스만 정확히 제공)
     * 2순위: 네이버 검색 API (종목명 기반 - API 키 필요)
     */
    private List<NewsItem> fetchNews(String stockName, String stockCode) {
        // 1순위: Google News RSS (종목명 기반, 빠르고 관련성 높음)
        try {
            List<NewsItem> googleNews = googleNewsService.searchNews(stockName);
            if (!googleNews.isEmpty()) {
                log.info("[RiskManagement] Google News {}건 조회 성공 (종목: {})", googleNews.size(), stockName);
                return googleNews;
            }
        } catch (Exception e) {
            log.warn("[RiskManagement] Google News RSS 실패: {}", e.getMessage());
        }

        // 2순위: 네이버 금융 종목별 뉴스 크롤링 (종목코드 기반)
        if (stockCode != null && !stockCode.isEmpty()) {
            try {
                List<NewsItem> financeNews = naverSearchService.searchStockNewsByCode(stockCode);
                if (!financeNews.isEmpty()) {
                    log.info("[RiskManagement] 네이버 금융 뉴스 {}건 조회 성공 (종목: {})", financeNews.size(), stockCode);
                    return financeNews;
                }
            } catch (Exception e) {
                log.warn("[RiskManagement] 네이버 금융 뉴스 크롤링 실패: {}", e.getMessage());
            }
        }

        // 3순위: 네이버 검색 API (종목명 기반)
        if (naverSearchService.isAvailable()) {
            try {
                List<NewsItem> searchNews = naverSearchService.searchStockNews(stockName);
                if (!searchNews.isEmpty()) {
                    return searchNews;
                }
            } catch (Exception e) {
                log.warn("[RiskManagement] 네이버 검색 API 실패: {}", e.getMessage());
            }
        }

        log.warn("[RiskManagement] 뉴스 조회 실패 - 종목: {}, 코드: {}", stockName, stockCode);
        return List.of();
    }

    /** 공시까지 확인했을 때만 하는 말이다 — 공시를 못 봤으면 붙이지 않는다(2026-12-30). */
    private static final String NOTHING_FOUND = "특별한 위험 요소가 발견되지 않았습니다.";

    /**
     * 규칙 기반 분석
     */
    private RiskAnalysisDto performRuleBasedAnalysis(String stockName,
                                                      List<DartDisclosure> disclosures,
                                                      List<NewsItem> news) {
        int riskScore = 0;
        StringBuilder reason = new StringBuilder();

        // 1. 공시 기반 점수
        List<DartDisclosure> dangerous = disclosures.stream()
                .filter(DartDisclosure::isDangerous)
                .toList();
        if (!dangerous.isEmpty()) {
            riskScore += 80;
            reason.append("위험 공시 ").append(dangerous.size()).append("건 발견. ");
        }

        // 2. 뉴스 기반 점수
        int riskNewsCount = naverSearchService.countRiskNews(news);
        if (riskNewsCount >= 5) {
            riskScore += 30;
            reason.append("부정적 뉴스 다수(").append(riskNewsCount).append("건). ");
        } else if (riskNewsCount >= 2) {
            riskScore += 15;
            reason.append("부정적 뉴스 존재(").append(riskNewsCount).append("건). ");
        }

        // 점수 정규화
        riskScore = Math.min(100, riskScore);
        RiskStatus status = determineStatus(riskScore);

        if (reason.length() == 0) {
            reason.append(NOTHING_FOUND);
        }

        return RiskAnalysisDto.builder()
                .stockName(stockName)
                .riskScore(riskScore)
                .status(status)
                .reason(reason.toString().trim())
                .aiAnalysis("AI 분석 불가 - 규칙 기반 분석 결과")
                .dangerousDisclosures(dangerous)
                .relatedNews(news)
                .analyzedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 위험 공시 발견 시 즉시 DANGER 반환
     */
    private RiskAnalysisDto buildDangerResult(String stockName,
                                               List<DartDisclosure> dangerousDisclosures,
                                               List<NewsItem> news) {
        String keywords = dangerousDisclosures.stream()
                .map(DartDisclosure::getMatchedKeyword)
                .distinct()
                .collect(Collectors.joining(", "));

        String reason = String.format("위험 공시 발견: %s", keywords);

        return RiskAnalysisDto.builder()
                .stockName(stockName)
                .riskScore(100)
                .status(RiskStatus.DANGER)
                .reason(reason)
                .aiAnalysis("위험 키워드가 포함된 공시가 발견되어 즉시 DANGER 판정되었습니다. " +
                        "해당 종목의 매수를 권장하지 않습니다.")
                .dangerousDisclosures(dangerousDisclosures)
                .relatedNews(news != null ? news : List.of())
                .analyzedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 종목 알림에 붙일 최근 위험 공시 한 줄(2026-12-24) — {@link #riskNote}. 표시 전용이다(목록·순위·점수에 쓰지 않는다).
     * 재현: 08:30 '마법의 공식 유망주!' 1위로 나간 피델릭스는 회계처리 위반으로 정지됐다가 12/9 에야 풀린 종목이고 서버도 08:00 에
     * '위험 공시 발견'이라 적어 뒀는데, 알림엔 PER·ROE 만 있었다.
     */
    public String recentRiskNote(String stockCode, String stockName) {
        return riskNote(fetchDisclosures(stockCode, stockName));
    }

    static final String RISK_UNKNOWN_NOTE = "최근 공시를 확인하지 못했습니다 — 위험 공시가 있는지 모릅니다";

    /** 조회 실패(null)는 '모른다', 위험 공시가 없으면 null(줄을 만들지 않는다), 있으면 건수와 가장 최근 것의 접수일·제목. */
    static String riskNote(List<DartDisclosure> disclosures) {
        if (disclosures == null) return RISK_UNKNOWN_NOTE;
        List<DartDisclosure> risky = disclosures.stream().filter(DartDisclosure::isDangerous).toList();
        if (risky.isEmpty()) return null;
        // 응답은 최신순이지만 순서에 기대지 않는다. 같은 날이면 앞의 것(나중에 접수된 것).
        DartDisclosure latest = risky.get(0);
        for (DartDisclosure d : risky) {
            if (dateOf(d).compareTo(dateOf(latest)) > 0) latest = d;
        }
        String date = dateOf(latest);
        String day = date.length() == 8 ? date.substring(4, 6) + "/" + date.substring(6) + " " : "";
        String title = latest.getReportNm() == null ? "" : latest.getReportNm().replaceAll("\\s+", " ").trim();
        return "최근 3개월 위험 공시 " + risky.size() + "건 — " + day + title;
    }

    private static String dateOf(DartDisclosure d) {
        return d.getRceptDt() == null ? "" : d.getRceptDt().trim();
    }

    /**
     * 공시 정보를 AI 분석용 텍스트로 변환
     */
    private String formatDisclosuresForAi(List<DartDisclosure> disclosures) {
        if (disclosures.isEmpty()) {
            return "최근 3개월간 특이 공시가 없습니다.";
        }

        StringBuilder sb = new StringBuilder();
        int index = 1;
        for (DartDisclosure d : disclosures) {
            sb.append(String.format("[공시 %d]\n", index++));
            sb.append("제목: ").append(d.getReportNm()).append("\n");
            sb.append("접수일: ").append(d.getRceptDt()).append("\n");
            if (d.isDangerous()) {
                sb.append("⚠️ 위험 키워드 발견: ").append(d.getMatchedKeyword()).append("\n");
            }
            sb.append("\n");

            // 최대 10개까지만
            if (index > 10) break;
        }
        return sb.toString();
    }

    /**
     * 점수에 따른 상태 결정
     */
    private RiskStatus determineStatus(int score) {
        if (score >= DANGER_THRESHOLD) {
            return RiskStatus.DANGER;
        } else if (score >= WARNING_THRESHOLD) {
            return RiskStatus.WARNING;
        } else {
            return RiskStatus.SAFE;
        }
    }

    /**
     * 매수 가능 여부 확인 (간편 API)
     *
     * @param stockName 종목명
     * @return true면 매수 가능, false면 매수 금지
     */
    public boolean isSafeToBuy(String stockName) {
        RiskAnalysisDto result = analyzeRisk(stockName);
        return result.getStatus() != RiskStatus.DANGER;
    }

    /**
     * 빠른 위험 체크 (공시만 확인)
     * - 뉴스/AI 분석 없이 공시만 빠르게 확인
     * - 1시간 메모리 캐시: RecommendationService.scoreValueStability 가 calculate 마다 200+종목을
     *   순회하며 호출 — DART API 종목당 2~3초로 calculate 가 5~10분 걸리던 진짜 병목.
     *   공시는 분 단위로 바뀌지 않으므로 1시간 캐시로 충분.
     */
    public boolean quickDangerCheck(String stockName) {
        return quickDangerCheck(null, stockName);
    }

    /**
     * 종목코드 우선 위험 체크 — corpCode 캐시 hit 으로 정확한 공시 조회.
     * stockCode 매핑이 stockName 매핑보다 안정적 (회사명 표기 차이 영향 없음).
     * 캐시 key 는 stockCode 우선 — 코드별로 캐싱되어 다른 호출에서도 재사용.
     */
    public boolean quickDangerCheck(String stockCode, String stockName) {
        // 추천 페널티용 — 미확인(null)은 차단 근거가 아니라 false(fail-open, §4c 결측 근거 차단 금지). 화면은 quickDangerStatus 를 쓴다.
        return Boolean.TRUE.equals(quickDangerStatus(stockCode, stockName));
    }

    /**
     * 빠른 위험 체크 3상태 — true=위험 공시 있음, false=없음(확인함), <b>null=확인 불가</b>(DART 미가용·매핑 실패·조회 실패).
     * 화면이 미확인을 '🟢 안전'으로 그리지 않게(2026-10-03).
     */
    public Boolean quickDangerStatus(String stockCode, String stockName) {
        String cacheKey = (stockCode != null && !stockCode.isBlank()) ? stockCode : stockName;
        if (cacheKey == null) return null;
        DangerCheckCacheEntry cached = dangerCheckCache.get(cacheKey);
        if (cached != null && cached.isValid()) {
            return cached.result;
        }
        List<DartDisclosure> disclosures;
        try {
            disclosures = dartService.searchDisclosuresOrNull(stockCode, stockName);
        } catch (Exception e) {
            log.warn("[RiskManagement] quickDangerCheck 공시 조회 예외 — 미확인 처리: {}", e.getMessage());
            disclosures = null;
        }
        if (disclosures == null) {
            // DART 미가용·corpCode 미해결·조회 실패 = '미확인'. 페널티는 못 주지만(§4c — 결측 근거 차단 금지)
            // '안전'으로 1시간 캐시하면 장애 동안 위험 종목이 무페널티 고정되므로 캐시하지 않는다.
            return null;
        }
        boolean result = dartService.hasDangerousDisclosure(disclosures);
        dangerCheckCache.put(cacheKey, new DangerCheckCacheEntry(result));
        return result;
    }

    private static final long DANGER_CHECK_TTL_MS = 60 * 60 * 1000L; // 1시간
    private final java.util.concurrent.ConcurrentHashMap<String, DangerCheckCacheEntry> dangerCheckCache
            = new java.util.concurrent.ConcurrentHashMap<>();

    private static class DangerCheckCacheEntry {
        final boolean result;
        final long timestamp;
        DangerCheckCacheEntry(boolean result) {
            this.result = result;
            this.timestamp = System.currentTimeMillis();
        }
        boolean isValid() {
            return System.currentTimeMillis() - timestamp < DANGER_CHECK_TTL_MS;
        }
    }
}
