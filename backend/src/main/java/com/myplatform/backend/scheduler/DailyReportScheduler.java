package com.myplatform.backend.scheduler;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.PaperTradingDto.AccountSummaryDto;
import com.myplatform.backend.dto.PaperTradingDto.PortfolioItemDto;
import com.myplatform.backend.entity.AiStrategySnapshot;
import com.myplatform.backend.entity.AiStrategySnapshot.StrategyType;
import com.myplatform.backend.repository.AiStrategySnapshotRepository;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RiskManagementService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.backend.service.TelegramNotificationService;
import com.myplatform.backend.service.VirtualTradeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 일일 포트폴리오 리포트 스케줄러
 * - 매일 장 마감 후 (16:00) 포트폴리오 요약을 텔레그램으로 발송
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DailyReportScheduler {

    private final VirtualTradeService virtualTradeService;
    private final AiStrategySnapshotRepository aiStrategySnapshotRepository;
    private final TelegramNotificationService telegramNotificationService;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendar;   // 휴장일 게이트(2026-10-07)

    /** 이름을 올린 종목의 최근 위험 공시 한 줄(2026-12-24) — 없으면(단위테스트) 붙이지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RiskManagementService riskManagementService;

    @Value("${alert.scheduler.enabled:false}")
    private boolean schedulerEnabled;

    /**
     * 매일 평일 16:00 장 마감 후 일일 리포트 발송
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 16 * * MON-FRI", zone = "Asia/Seoul")
    public void sendDailyReport() {
        if (!schedulerEnabled) {
            log.debug("스케줄러 비활성화 상태 - 일일 리포트 생략");
            return;
        }
        // 휴장일엔 보내지 않는다(2026-10-07) — 매매가 없는 날의 '일일 리포트'는 직전 거래일 내용을 되풀이할 뿐이다.
        if (marketCalendar.isMarketClosed()) { log.debug("휴장일 - 일일 리포트 생략"); return; }

        if (!schedulerLockService.tryLock("daily-report.send", Duration.ofMinutes(30))) {
            log.debug("일일 리포트 다른 인스턴스에서 발송 중 — 스킵 (텔레그램 중복 방지)");
            return;
        }

        log.info("=== 일일 포트폴리오 리포트 시작 ===");

        try {
            String report = buildDailyReport();
            telegramNotificationService.sendMessage(report);
            log.info("=== 일일 포트폴리오 리포트 발송 완료 ===");
        } catch (Exception e) {
            log.error("일일 포트폴리오 리포트 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("일일 리포트", e);
        }
    }

    /**
     * 수동 트리거 (테스트용)
     */
    public String buildDailyReport() {
        StringBuilder sb = new StringBuilder();

        String today = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy.MM.dd (E)"));
        sb.append(String.format("<b>📊 일일 포트폴리오 리포트</b>\n"));
        sb.append(String.format("📅 %s\n\n", today));

        // 1. 계좌 요약
        try {
            AccountSummaryDto summary = virtualTradeService.getAccountSummary();
            sb.append("<b>💰 계좌 요약 (모의투자)</b>\n");
            sb.append(String.format("• 총 자산: <b>%s원</b>\n", formatPrice(summary.getCurrentBalance().add(summary.getTotalEvaluation()))));
            sb.append(String.format("• 현금: %s원\n", formatPrice(summary.getCurrentBalance())));
            sb.append(String.format("• 투자금: %s원\n", formatPrice(summary.getTotalInvested())));
            sb.append(String.format("• 평가금: %s원\n", formatPrice(summary.getTotalEvaluation())));

            String profitSign = summary.getTotalProfitLoss().compareTo(BigDecimal.ZERO) >= 0 ? "+" : "";
            sb.append(String.format("• 총 손익: <b>%s%s원 (%s%s%%)</b>\n",
                    profitSign, formatPrice(summary.getTotalProfitLoss()),
                    profitSign, summary.getTotalProfitRate().setScale(2, RoundingMode.HALF_UP).toPlainString()));

            if (summary.getTotalTradeCount() > 0) {
                sb.append(String.format("• 승률: %s%% (%d승 %d패)\n",
                        summary.getWinRate().setScale(1, RoundingMode.HALF_UP).toPlainString(),
                        summary.getWinCount(), summary.getLoseCount()));
            }
            sb.append("\n");

            // 2. 보유 종목
            List<PortfolioItemDto> portfolio = virtualTradeService.getPortfolio();
            if (!portfolio.isEmpty()) {
                sb.append(String.format("<b>📈 보유 종목 (%d개)</b>\n", portfolio.size()));
                for (PortfolioItemDto item : portfolio) {
                    String itemSign = item.getProfitRate().compareTo(BigDecimal.ZERO) >= 0 ? "+" : "";
                    sb.append(String.format("• %s: %s원 (%s%s%%)\n",
                            item.getStockName(),
                            formatPrice(item.getCurrentPrice()),
                            itemSign, item.getProfitRate().setScale(2, RoundingMode.HALF_UP).toPlainString()));
                }
                sb.append("\n");
            }
        } catch (Exception e) {
            log.warn("포트폴리오 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("일일 리포트 — 포트폴리오", e);
            sb.append("💰 포트폴리오 조회 실패\n\n");
        }

        // 3. AI 전략 TOP 추천
        try {
            sb.append("<b>🤖 AI 오늘의 추천</b>\n");
            boolean hasRecommendation = false;

            for (StrategyType type : StrategyType.values()) {
                List<AiStrategySnapshot> snapshots = aiStrategySnapshotRepository.findLatestByStrategyType(type);
                if (!snapshots.isEmpty()) {
                    AiStrategySnapshot top = snapshots.get(0);
                    String label = getStrategyLabel(type);
                    sb.append(String.format("• %s 1위: <b>%s</b> (AI %d점)%s\n",
                            label, top.getStockName(), top.getScore(), notTodayNote(top.getCreatedAt())));
                    if (riskManagementService != null) {
                        sb.append(TelegramNotificationService.riskLine(
                                riskManagementService.recentRiskNote(top.getStockCode(), top.getStockName())));
                    }
                    hasRecommendation = true;
                }
            }

            if (!hasRecommendation) {
                sb.append("• 오늘의 추천 데이터 없음\n");
            }
        } catch (Exception e) {
            log.warn("AI 전략 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("일일 리포트 — AI 전략", e);
        }

        sb.append("\n━━━━━━━━━━━━━━━━\n");
        sb.append("🤖 MyPlatform 일일 리포트");

        return sb.toString();
    }

    /** 후보가 없는 회차는 저장하지 않아 직전 스냅샷이 남는다 — 오늘 것이 아니면 그 날짜를 적는다(2026-12-24). */
    private static String notTodayNote(LocalDateTime createdAt) {
        if (createdAt == null || createdAt.toLocalDate().equals(LocalDate.now())) return "";
        return " — " + createdAt.format(DateTimeFormatter.ofPattern("MM/dd")) + " 회차";
    }

    private String formatPrice(BigDecimal price) {
        if (price == null) return "0";
        return String.format("%,.0f", price);
    }

    private String getStrategyLabel(StrategyType type) {
        return switch (type) {
            case SCALPING -> "⚡ 스캘핑";
            case SWING -> "📈 스윙";
            case TURNAROUND -> "🔄 턴어라운드";
            case VALUE -> "💎 가치투자";
        };
    }
}
