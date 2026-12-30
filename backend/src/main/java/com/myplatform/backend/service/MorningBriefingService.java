package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.ConsecutiveBuyDto;
import com.myplatform.backend.dto.MarketTimingDto;
import com.myplatform.backend.dto.ScreenerResultDto;
import com.myplatform.backend.dto.WatchlistDto;
import com.myplatform.backend.entity.RecommendationSnapshot;
import com.myplatform.backend.newcomer.ListResultAlertService;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 모닝 브리핑 서비스
 * - 매일 07:30 장 시작 전 텔레그램으로 전일 시장 요약 발송
 * - 시장 상태, 외국인/기관 연속매수, 관심종목, 마법의 공식 종목 정보 포함
 * - 브리핑 발송 후 재료 분류 워밍 (V31) — 최신 추천 BUY 컷 이상 종목의 뉴스 재료를
 *   미리 분류해 호재/악재 알림이 장 시작 전 도착하게 함 (화면 조회 없이도).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MorningBriefingService {

    private final InvestorTradeService investorTradeService;
    private final WatchlistService watchlistService;
    private final MarketTimingService marketTimingService;
    private final QuantScreenerService quantScreenerService;
    private final TelegramNotificationService telegramNotificationService;
    private final RecommendationSnapshotRepository snapshotRepository;
    private final StockCatalystService stockCatalystService;

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final String DEFAULT_USERNAME = "admin";

    /** 재료 워밍 대상 컷 — 종합추천 BUY 임계(55)와 동일. */
    static final int CATALYST_WARM_SCORE_CUT = 55;
    /** 워밍 상한 — 종목당 네이버+Gemini 1회씩이라 Gemini quota 보호 위해 제한. */
    static final int CATALYST_WARM_MAX = 5;

    /** 연속 매수 집계일 판정용 달력(2026-10-19) — 필드 주입, 없으면(단위 테스트) 날짜만 적고 노후 판정은 하지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    MarketCalendarService marketCalendar;

    /** 이름을 올린 종목의 최근 위험 공시 한 줄(§4b.9, 2026-12-24) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RiskManagementService riskManagementService;

    /** 이름을 올린 종목의 '거래 적음' 한 줄(§4b.9, 2026-12-28) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ValueTradedValueService tradedValueService;

    /** '오늘 실적 발표 예정' 한 줄(§ia.9, 2026-12-29) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ListResultAlertService listResults;

    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM/dd");

    java.time.LocalDateTime now() { return java.time.LocalDateTime.now(); }

    /**
     * 모닝 브리핑 발송
     */
    public void sendMorningBriefing() {
        log.info("=== 모닝 브리핑 생성 시작 ===");

        StringBuilder sb = new StringBuilder();
        LocalDate day = now().toLocalDate();
        String today = day.format(DATE_FORMATTER);

        sb.append(String.format("<b>\uD83C\uDF05 모닝 브리핑 (%s)</b>\n\n", today));

        // 늦게 여는 날·다음 평일이 휴장인 날만 한 줄(§4c.55)
        if (marketCalendar != null) sb.append(marketCalendar.sessionNotice(day));

        // 0. 목록 회사의 실적 일정 — 오늘(회사 예고) · 그 주 첫 거래일엔 이번 주. 없는 날은 줄이 없다
        appendExpectedResults(sb);

        // 1. 시장 상태 요약
        appendMarketStatus(sb);

        // 2. 외국인 연속 매수 TOP 5
        appendConsecutiveBuys(sb, "FOREIGN", "외국인", "\uD83C\uDFE6");

        // 3. 기관 연속 매수 TOP 5
        appendConsecutiveBuys(sb, "INSTITUTION", "기관", "\uD83C\uDFDB\uFE0F");

        // 4. 관심종목 현황
        appendWatchlist(sb);

        // 5. 마법의 공식 TOP 3
        appendMagicFormula(sb);

        // 푸터
        sb.append("━━━━━━━━━━━━━━━━\n");
        sb.append("\uD83E\uDD16 MyPlatform 모닝 브리핑");

        String message = sb.toString();
        telegramNotificationService.sendMessage(message);

        log.info("=== 모닝 브리핑 발송 완료 ===");

        // 6. 재료 분류 워밍 (V31) — 브리핑 발송 후 실행. 실패해도 브리핑에는 영향 없음.
        //    분류 과정에서 호재→시그널 / 악재→리스크 채널 알림이 자동 발송된다.
        warmCatalysts();
    }

    /**
     * '이번 주 실적 발표' 줄을 기다리는 한도(2026-12-30) — 저평가 목록을 새로 만들며 종목마다 DART 에 위험 공시를 하나씩 묻는다. DART 가 응답하지
     * 않는 아침엔 7분까지 걸려 브리핑 전체가 늦는다. 넘으면 그 줄 없이 보낸다(평소 6~15초).
     */
    private Duration expectedResultsWait = Duration.ofSeconds(60);

    private void appendExpectedResults(StringBuilder sb) {
        if (listResults == null) return;
        CompletableFuture<String> line = new CompletableFuture<>();
        Thread asking = new Thread(ScheduledJobRun.carry(() -> {
            try {
                line.complete(listResults.expectedResults());
            } catch (Throwable e) {
                line.completeExceptionally(e);
            }
        }), "briefing-results");
        asking.setDaemon(true);
        asking.start();
        try {
            sb.append(line.get(expectedResultsWait.toMillis(), TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[모닝브리핑] 실적 일정 조회 실패 — 그 줄 없이 보낸다: {}", e.toString());
            ScheduledJobRun.markFailed("모닝 브리핑 — 실적 발표 예정", e);
        }
    }

    /**
     * 최신 추천 스냅샷의 BUY 컷(55점) 이상 종목 재료를 미리 분류 (최대 5종목).
     *
     * 기존엔 사용자가 오늘 탭/결론 카드를 열어야 분류가 트리거됐는데, 이 워밍으로
     * 장 시작 전(07:30 브리핑 직후)에 분류 + 호재/악재 알림이 선제 도착한다.
     * 일캐시 구조라 이미 오늘 분류된 종목은 스킵되고, 사용자가 나중에 화면을 열면
     * 캐시 히트로 즉시 배지가 뜬다.
     */
    void warmCatalysts() {
        try {
            List<RecommendationSnapshot> latest = snapshotRepository.findLatestSnapshot();
            if (latest == null || latest.isEmpty()) {
                log.debug("[모닝브리핑] 재료 워밍 — 추천 스냅샷 없음, 스킵");
                return;
            }
            // 상한 CATALYST_WARM_MAX 종목을 모아 배치 1콜로 분류(P2-CAT1) — RPM 실질 1/N.
            Set<String> seen = new HashSet<>();
            List<StockCatalystService.StockRef> refs = new ArrayList<>();
            for (RecommendationSnapshot s : latest) {
                if (refs.size() >= CATALYST_WARM_MAX) break;
                if (s.getTotalScore() < CATALYST_WARM_SCORE_CUT) continue;
                if (!seen.add(s.getStockCode())) continue;
                refs.add(new StockCatalystService.StockRef(s.getStockCode(), s.getStockName()));
            }
            int warmed = stockCatalystService.classifyBatch(refs);
            log.info("[모닝브리핑] 재료 워밍 완료 — 요청 {}종목 → {}건 저장 (BUY 컷 {}점 이상, 상한 {}, Gemini 1콜/배치)",
                    refs.size(), warmed, CATALYST_WARM_SCORE_CUT, CATALYST_WARM_MAX);
        } catch (Exception e) {
            log.warn("[모닝브리핑] 재료 워밍 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("모닝 브리핑 — 재료 분류", e);
        }
    }

    /**
     * 시장 상태 요약 섹션
     */
    void appendMarketStatus(StringBuilder sb) {
        try {
            MarketTimingDto timing = marketTimingService.getCurrentMarketTiming();
            sb.append("\uD83D\uDCCA <b>시장 상태</b>\n");

            if (timing != null && timing.getCombinedAdr() != null) {
                String conditionLabel = timing.getOverallCondition() != null
                        ? timing.getOverallCondition().getLabel()
                        : "데이터 없음";
                sb.append(String.format("ADR: %.1f | 상태: %s\n",
                        timing.getCombinedAdr(), conditionLabel));

                if (timing.getDiagnosis() != null) {
                    sb.append(String.format("💬 %s\n", timing.getDiagnosis()));
                }
            } else if (timing != null && timing.getDiagnosis() != null && !timing.getDiagnosis().isBlank()) {
                // ADR 판단 보류(2026-10-02) — "데이터 없음" 한 마디 대신 왜 없는지(시장 폭 수집 공백·유효일)를 그대로 싣는다
                sb.append(String.format("ADR 판단 보류\n💬 %s\n", timing.getDiagnosis().trim()));
            } else {
                sb.append("데이터 없음\n");
            }
            // 화면의 '오래됨' 배지와 같은 판정(거래일, MarketTimingService.breadthStale) — 묵은 ADR 을 오늘 아침 상태로 읽지 않게(2026-12-30)
            if (timing != null && Boolean.TRUE.equals(timing.getDataStale()) && timing.getAnalysisDate() != null) {
                sb.append(String.format("⚠ 최신 집계가 아닙니다 — %s까지의 등락 집계입니다(수집 정체 의심)\n",
                        timing.getAnalysisDate().format(MONTH_DAY)));
            }
            sb.append("\n");
        } catch (Exception e) {
            log.warn("모닝 브리핑 - 시장 상태 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("모닝 브리핑 — 시장 상태", e);
            sb.append("\uD83D\uDCCA <b>시장 상태</b>\n");
            sb.append("조회 실패\n\n");
        }
    }

    /**
     * 연속 매수 종목 섹션 — 머리줄에 집계가 끝난 장 마감일을 적는다(2026-10-19). 연속 매수는 투자자 일별 표의 마지막 거래일에서
     * 끝나서, 전날 장 마감 수집이 빠지면 며칠 전 연속 매수가 날짜 없이 "오늘 아침의 TOP 5"로 나갔다. 그 날이 07:30 기준 마지막
     * 장 마감 거래일이 아니면 한 줄로 말한다(07:30 크론만 보낸다 — 그 시각엔 전 거래일 장 마감 집계가 있어야 한다).
     */
    void appendConsecutiveBuys(StringBuilder sb, String investorType, String investorLabel, String emoji) {
        try {
            List<ConsecutiveBuyDto> stocks = investorTradeService.getConsecutiveBuyStocks(investorType, 3);
            LocalDate through = latestEndDate(stocks);
            sb.append(String.format("%s <b>%s 연속 매수 TOP 5</b>%s\n", emoji, investorLabel,
                    through == null ? "" : " (" + through.format(MONTH_DAY) + " 장 마감까지)"));
            if (through != null && marketCalendar != null && !marketCalendar.isFreshWithin(through, now(), 0)) {
                LocalDate expected = marketCalendar.lastClosedTradingDay(now());
                sb.append(String.format("⚠ 최신 수집분이 아닙니다 — %s 수급 집계가 없습니다(수집 정체 의심)\n",
                        expected.format(MONTH_DAY)));
            }

            if (stocks != null && !stocks.isEmpty()) {
                int count = Math.min(stocks.size(), 5);
                for (int i = 0; i < count; i++) {
                    ConsecutiveBuyDto stock = stocks.get(i);
                    sb.append(String.format("%d. %s (%s) - %d일 연속",
                            i + 1, stock.getStockName(), stock.getStockCode(), stock.getConsecutiveDays()));

                    if (stock.getTotalNetBuyAmount() != null) {
                        sb.append(String.format(" (누적 %s억)", formatAmount(stock.getTotalNetBuyAmount())));
                    }
                    sb.append("\n");
                }
            } else {
                sb.append("해당 종목 없음\n");
            }
            sb.append("\n");
        } catch (Exception e) {
            log.warn("모닝 브리핑 - {} 연속매수 조회 실패: {}", investorLabel, e.getMessage());
            ScheduledJobRun.markFailed("모닝 브리핑 — " + investorLabel + " 연속 매수", e);
            sb.append(String.format("%s <b>%s 연속 매수 TOP 5</b>\n", emoji, investorLabel));
            sb.append("조회 실패\n\n");
        }
    }

    /** 목록의 연속 매수 종료일 중 가장 늦은 날 — 모르면 null. */
    private static LocalDate latestEndDate(List<ConsecutiveBuyDto> stocks) {
        if (stocks == null) return null;
        LocalDate latest = null;
        for (ConsecutiveBuyDto s : stocks) {
            LocalDate end = s == null ? null : s.getEndDate();
            if (end != null && (latest == null || end.isAfter(latest))) latest = end;
        }
        return latest;
    }

    /**
     * 관심종목 현황 섹션
     */
    private void appendWatchlist(StringBuilder sb) {
        try {
            List<WatchlistDto.WatchlistItem> items = watchlistService.getWatchlist(DEFAULT_USERNAME);
            sb.append("⭐ <b>관심종목</b>\n");

            if (items != null && !items.isEmpty()) {
                for (WatchlistDto.WatchlistItem item : items) {
                    sb.append(String.format("• %s (%s)", item.getStockName(), item.getStockCode()));

                    if (item.getCurrentPrice() != null) {
                        sb.append(String.format(" %s원", formatPrice(item.getCurrentPrice())));
                    }
                    if (item.getTargetPrice() != null) {
                        sb.append(String.format(" (목표가: %s)", formatPrice(item.getTargetPrice())));
                    }
                    if (item.getChangeRate() != null) {
                        sb.append(String.format(" %+.2f%%", item.getChangeRate()));
                    }
                    sb.append("\n");
                }
            } else {
                sb.append("등록된 관심종목 없음\n");
            }
            sb.append("\n");
        } catch (Exception e) {
            log.warn("모닝 브리핑 - 관심종목 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("모닝 브리핑 — 관심종목", e);
            sb.append("⭐ <b>관심종목</b>\n");
            sb.append("조회 실패\n\n");
        }
    }

    /**
     * 마법의 공식 TOP 3 섹션
     */
    private void appendMagicFormula(StringBuilder sb) {
        try {
            List<ScreenerResultDto> stocks = quantScreenerService.getMagicFormulaStocks(3, null);
            sb.append("✨ <b>마법의 공식 TOP 3</b>\n");

            if (stocks != null && !stocks.isEmpty()) {
                for (int i = 0; i < stocks.size(); i++) {
                    ScreenerResultDto stock = stocks.get(i);
                    sb.append(String.format("%d. %s (%s)", i + 1, stock.getStockName(), stock.getStockCode()));

                    if (stock.getPer() != null) {
                        sb.append(String.format(" PER %.1f", stock.getPer()));
                    }
                    if (stock.getRoe() != null) {
                        sb.append(String.format(" ROE %.1f%%", stock.getRoe()));
                    }
                    sb.append("\n").append(tradingLineOf(stock.getStockCode())).append(riskLineOf(stock.getStockCode(), stock.getStockName()));
                }
            } else {
                sb.append("해당 종목 없음\n");
            }
            sb.append("\n");
        } catch (Exception e) {
            log.warn("모닝 브리핑 - 마법의 공식 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("모닝 브리핑 — 마법의 공식", e);
            sb.append("✨ <b>마법의 공식 TOP 3</b>\n");
            sb.append("조회 실패\n\n");
        }
    }

    /** 최근 위험 공시 줄 — 없으면 빈 문자열. */
    private String riskLineOf(String stockCode, String stockName) {
        return riskManagementService == null ? ""
                : TelegramNotificationService.riskLine(riskManagementService.recentRiskNote(stockCode, stockName));
    }

    /** 하루 거래가 적으면 그 말 한 줄 — 적지 않으면 빈 문자열. */
    private String tradingLineOf(String stockCode) {
        return tradedValueService == null ? "" : TelegramNotificationService.riskLine(tradedValueService.tradingNote(stockCode));
    }

    /**
     * 가격 포맷팅 (천 단위 콤마)
     */
    private String formatPrice(BigDecimal price) {
        if (price == null) return "N/A";
        return String.format("%,.0f", price);
    }

    /**
     * 금액 포맷팅 (소수점 1자리)
     */
    private String formatAmount(BigDecimal amount) {
        if (amount == null) return "0";
        return String.format("%,.1f", amount);
    }
}
