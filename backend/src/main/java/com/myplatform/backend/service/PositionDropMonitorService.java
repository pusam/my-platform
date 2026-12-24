package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.NewsSummaryDto;
import com.myplatform.backend.dto.PaperTradingDto.PortfolioItemDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.core.util.DateTimeUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 실전 보유 종목 평가손실 경고 + 관련 뉴스 + 텔레그램 알림.
 *
 * 흐름:
 *   1) 장중(거래일만) 2분마다 실전 포트폴리오 조회
 *   2) 평단 대비 손익률 -3% 이하 + 쿨다운(30분) 통과한 종목 선별
 *   3) 최근 6시간 뉴스 중 해당 종목명이 제목/요약에 포함된 것 추림
 *   4) Gemini 에게 관련 여부 요약 요청(실패하면 제목 그대로)
 *   5) 텔레그램 리스크 채널로 발송
 *
 * <p>이름표(2026-10-03): 트리거는 <b>평단 대비 평가손실</b>이지 그날의 급락이 아니다 — 예전 제목 "보유 종목 급락"은
 * 그날 오른 종목에도 붙었다. 오늘 등락률은 시세 단일 경로에서 따로 붙인다(모르면 생략).
 *
 * 이 서비스는 프론트 요청과 무관 — 백그라운드 모니터로만 동작.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PositionDropMonitorService {

    private static final double DROP_THRESHOLD_PCT = -3.0;  // -3% 이하
    private static final Duration COOLDOWN = Duration.ofMinutes(30);
    private static final int NEWS_LOOKBACK_HOURS = 6;

    private final RealTradeService realTradeService;
    private final StockPriceService stockPriceService;
    private final NewsService newsService;
    private final GeminiService geminiService;
    private final TelegramNotificationService telegramService;
    private final KoreaInvestmentService kisService;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendarService;

    // 종목별 마지막 알림 시각 — 서버 재기동 시 초기화 (쿨다운 리셋은 허용)
    private final Map<String, LocalDateTime> lastAlertTime = new ConcurrentHashMap<>();

    /**
     * 장중 2분마다 점검. 장외에는 동작 안 함.
     */
    @Scheduled(cron = "0 */2 9-15 * * MON-FRI", zone = "Asia/Seoul")
    public void checkDrops() {
        if (!kisService.isRealTradingConfigured()) return;
        // MON-FRI cron 은 공휴일을 모른다 — KIS 는 휴장일에도 직전 값을 주므로 그대로 두면 휴장일에 알림이 나간다
        if (marketCalendarService.isMarketClosed(DateTimeUtil.kstNow().toLocalDate())) return;
        // 2분 cron — TTL 90초. 알림 쿨다운(30분)은 lastAlertTime 으로 별도 관리이므로
        // 락은 한 인스턴스만 KIS 호출/Gemini 호출하도록 보호하는 용도.
        if (!schedulerLockService.tryLock("position-drop.check", Duration.ofSeconds(90))) {
            log.debug("[PositionDrop] 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }

        try {
            // tryGetPortfolio: 조회 실패와 "보유 없음"을 구분(2026-09-02, §4c) — 실패는 WARN 으로 남기고 이번 회차만 건너뛴다.
            List<PortfolioItemDto> portfolio = realTradeService.tryGetPortfolio().orElse(null);
            if (portfolio == null) {
                log.warn("[PositionDrop] KIS 실잔고 조회 실패 — 이번 회차 급락 감시 건너뜀(다음 회차 재시도)");
                ScheduledJobRun.markFailed("보유 종목 급락 감시 — KIS 실잔고 조회 실패");
                return;
            }
            if (portfolio.isEmpty()) return;

            for (PortfolioItemDto item : portfolio) {
                evaluateAndAlert(item);
            }
        } catch (Exception e) {
            log.warn("[PositionDrop] 급락 감지 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("보유 종목 급락 감시", e);
        }
    }

    private void evaluateAndAlert(PortfolioItemDto item) {
        BigDecimal rate = item.getProfitRate();
        if (rate == null || rate.doubleValue() > DROP_THRESHOLD_PCT) return;

        // 쿨다운 체크 — 같은 종목에 30분 간격 이상으로만 알림
        String code = item.getStockCode();
        LocalDateTime last = lastAlertTime.get(code);
        if (last != null && Duration.between(last, DateTimeUtil.kstNow()).compareTo(COOLDOWN) < 0) {
            return;
        }

        try {
            // 오늘 등락률은 시세 단일 경로에서(§1) — 예전엔 현재가가 비었을 때만 붙어 거의 늘 빠졌다. 현재가 보강도 같은 값으로.
            BigDecimal currentPrice = item.getCurrentPrice();
            BigDecimal dailyChangeRate = null;
            StockPriceDto price = stockPriceService.getStockPrice(code);
            if (price != null) {
                dailyChangeRate = price.getChangeRate();
                if (currentPrice == null || currentPrice.signum() == 0) currentPrice = price.getCurrentPrice();
            }

            String reason = buildReason(item, currentPrice, dailyChangeRate);
            telegramService.sendRisk(reason);
            lastAlertTime.put(code, DateTimeUtil.kstNow());
            log.info("[PositionDrop] 평가손실 경고 발송: {} ({}) 손익률 {}%",
                    item.getStockName(), code, rate);
        } catch (Exception e) {
            log.warn("[PositionDrop] {} 알림 실패: {}", code, e.getMessage());
            ScheduledJobRun.markFailed("평가손실 알림", e);
        }
    }

    private String buildReason(PortfolioItemDto item, BigDecimal currentPrice, BigDecimal dailyRate) {
        String stockName = item.getStockName() != null ? item.getStockName() : item.getStockCode();
        BigDecimal rate = item.getProfitRate();

        StringBuilder msg = new StringBuilder();
        msg.append("🔴 <b>보유 종목 평가손실 −3% 이하</b> (평단 대비)\n\n");
        msg.append(String.format("<b>%s</b> (%s)\n", TelegramNotificationService.escapeHtml(stockName), item.getStockCode()));
        if (currentPrice != null) {
            msg.append(String.format("현재가: %,d원\n", currentPrice.longValue()));
        }
        msg.append(String.format("평단 대비 손익률: %.2f%%", rate.doubleValue()));
        if (dailyRate != null) {
            msg.append(String.format(" (당일 %+.2f%%)", dailyRate.doubleValue()));
        }
        msg.append("\n");
        if (item.getQuantity() != null) {
            msg.append(String.format("보유수량: %d주", item.getQuantity()));
            if (item.getProfitLoss() != null) {
                msg.append(String.format(", 평가손익: %,d원",
                        item.getProfitLoss().longValue()));
            }
            msg.append("\n");
        }

        // 관련 뉴스 — Gemini 요약은 '추정'(미검증)이라고 밝히고, 실패하면 제목을 그대로 둔다
        String newsReason = summarizeRelatedNews(stockName);
        if (newsReason != null && !newsReason.isBlank()) {
            msg.append("\n📰 <b>관련 뉴스</b>\n").append(TelegramNotificationService.escapeHtml(newsReason));
        } else {
            msg.append("\n📰 최근 6시간 수집 뉴스 중 종목명이 들어간 기사 없음");
        }

        return msg.toString();
    }

    /**
     * 종목명이 제목/요약에 포함된 최근 뉴스를 찾아 Gemini 로 한 줄 요약('Gemini 추정' 표기).
     * 뉴스 없으면 null. Gemini 실패 시 뉴스 제목 최대 3개 — 예전엔 주석만 그렇고 코드는 null 을 돌려 "관련 최근 뉴스 없음"이
     * 나갔다(2026-10-03, 관련 기사가 있는데 없다고 말함).
     */
    private String summarizeRelatedNews(String stockName) {
        if (stockName == null || stockName.isBlank()) return null;
        try {
            LocalDateTime since = DateTimeUtil.kstNow().minusHours(NEWS_LOOKBACK_HOURS);
            List<NewsSummaryDto> all = newsService.getNewsSince(since);
            if (all == null || all.isEmpty()) return null;

            List<NewsSummaryDto> related = new ArrayList<>();
            for (NewsSummaryDto n : all) {
                String title = n.getTitle();
                String summary = n.getSummary();
                if ((title != null && title.contains(stockName))
                        || (summary != null && summary.contains(stockName))) {
                    related.add(n);
                    if (related.size() >= 5) break;
                }
            }
            if (related.isEmpty()) return null;

            // Gemini 한 줄 요약 시도
            StringBuilder promptBody = new StringBuilder();
            promptBody.append("종목: ").append(stockName).append("\n최근 관련 뉴스:\n");
            for (int i = 0; i < related.size(); i++) {
                promptBody.append(i + 1).append(". ").append(related.get(i).getTitle());
                if (related.get(i).getSummary() != null) {
                    String s = related.get(i).getSummary();
                    if (s.length() > 120) s = s.substring(0, 120) + "...";
                    promptBody.append(" - ").append(s);
                }
                promptBody.append("\n");
            }
            promptBody.append("""

                    위 뉴스를 바탕으로 이 종목이 급락한 추정 이유를 한국어로 2문장 이내로 요약.
                    뉴스가 주가 하락과 직접 관련이 없으면 "직접적 악재 없음, 시장 전반 요인 가능" 이라고만 답변.
                    """);

            String ai = null;
            try {
                ai = geminiService.chat(promptBody.toString());
            } catch (Exception e) {
                log.debug("[PositionDrop] Gemini 요약 실패: {}", e.getMessage());
            }
            if (ai != null && !ai.isBlank()) return "(Gemini 추정 · 미검증) " + ai.trim();
            return titlesOnly(related);
        } catch (Exception e) {
            log.debug("[PositionDrop] 뉴스 조회 실패: {}", e.getMessage());
        }
        return null;
    }

    /** 관련 기사 제목 최대 3개 — 요약 없이 사실만. */
    static String titlesOnly(List<NewsSummaryDto> related) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (NewsSummaryDto r : related) {
            if (r.getTitle() == null || r.getTitle().isBlank()) continue;
            if (n > 0) sb.append("\n");
            sb.append("- ").append(r.getTitle());
            if (++n >= 3) break;
        }
        return n == 0 ? null : sb.toString();
    }
}
