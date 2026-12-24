package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.RiskAnalysisDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.AlertHistory;
import com.myplatform.backend.entity.InvestorStockDaily;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.repository.AlertHistoryRepository;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import com.myplatform.core.util.DateTimeUtil;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 관심종목 실시간 리스크 알리미
 * - 장중 10분 주기로 관심종목 감시
 * - 4대 리스크 조건 감지 → 텔레그램 즉시 알림
 * - 새 위험만 알린다 — 공시는 직전 거래일 이후 접수분을 접수번호당 한 번, 가격·수급은 종류별 하루 한 번(2026-10-07)
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class WatchlistRiskMonitorService {

    private final StockWatchlistRepository watchlistRepository;
    private final AlertHistoryRepository alertHistoryRepository;
    private final StockPriceService stockPriceService;
    private final DartService dartService;
    private final InvestorStockDailyRepository investorStockDailyRepository;   // 종목별 외국인·기관 확정치(16:15)
    private final TelegramNotificationService telegramService;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendar;   // 휴장일 게이트(2026-10-07)
    // 보낸 공시 기억 — DART 공시 감시와 같은 집합(dartSeen, 10일)을 쓴다(2026-10-19). 알림 이력은 24시간만 봐서 7일 창을 못 덮고,
    // 두 감시가 같은 리스크 채널로 같은 공시를 따로 보내던 것도 이걸로 없앤다. Redis 장애면 이력(24시간)만 남는다(놓치는 쪽보다 낫다).
    private final RedisCacheService redisCacheService;

    private static final String ALERT_TYPE_RISK = "WATCHLIST_RISK";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    /** 외국인 순매도 전환으로 볼 크기(억원) — 직전 거래일은 순매수였는데 오늘 이만큼 이상 팔았을 때. */
    private static final BigDecimal SELLOFF_NET_EOK = new BigDecimal("-50");

    // 리스크 레벨
    public enum RiskLevel {
        DANGER,   // 🔴 위험
        WARNING   // 🟡 주의
    }

    /**
     * 거래시간(NXT 8:00~20:00 + KRX 정규장) 10분 주기 리스크 감시
     */
    @Scheduled(scheduler = "cacheScheduler", cron = "0 0/10 8-19 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledRiskMonitor() {
        // 휴장일엔 돌지 않는다(2026-10-07) — 급락 판정은 시세 등락률을 보는데 휴장일 시세는 직전 거래일 값이라, 직전 거래일에 −3% 였던
        // 관심종목이면 쿨다운(1시간)마다 '장중 급락' 알림이 다시 나갈 수 있었다. 공시 위험은 최근 7일 접수분을 보므로 다음 거래일 첫 감시가 잡는다.
        if (marketCalendar.isMarketClosed()) { log.debug("관심종목 리스크 감시 — 휴장일 스킵"); return; }
        // 10분 cron — TTL 8분 으로 다음 cron 까지 락 풀림. monitorWatchlistRisks 는 public 이라 직접 호출도 가능 — 락은 cron 만 보호.
        if (!schedulerLockService.tryLock("watchlist-risk.monitor", Duration.ofMinutes(8))) {
            log.debug("관심종목 리스크 감시 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        monitorWatchlistRisks();
    }

    /**
     * 관심종목 전체 리스크 스캔
     */
    public List<WatchlistRiskDto> monitorWatchlistRisks() {
        // 모든 사용자의 활성 관심종목 수집 (중복 제거)
        List<StockWatchlist> allWatchlist = watchlistRepository.findByIsActiveAndAlertTriggeredAndTargetPriceIsNotNull(true, false);
        // targetPrice null인 것도 포함해야 하므로 전체 활성 목록 조회 — DB 단 필터
        List<StockWatchlist> allActive = watchlistRepository.findByIsActiveTrue();

        Set<String> uniqueCodes = allActive.stream()
                .map(StockWatchlist::getStockCode)
                .collect(Collectors.toSet());

        if (uniqueCodes.isEmpty()) return Collections.emptyList();

        // 배치로 시세 조회
        Map<String, StockPriceDto> priceMap;
        try {
            priceMap = stockPriceService.getStockPrices(new ArrayList<>(uniqueCodes));
        } catch (Exception e) {
            log.warn("[리스크모니터] 시세 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("관심종목 리스크 감시 — 시세 조회", e);
            return Collections.emptyList();
        }

        List<WatchlistRiskDto> allRisks = new ArrayList<>();

        for (String stockCode : uniqueCodes) {
            StockPriceDto price = priceMap.get(stockCode);
            String stockName = allActive.stream()
                    .filter(w -> stockCode.equals(w.getStockCode()))
                    .map(StockWatchlist::getStockName)
                    .findFirst().orElse(stockCode);

            List<RiskDetail> risks = new ArrayList<>();

            // ① DART 부정적 공시
            checkDartRisk(stockCode, stockName, risks);

            // ② 외국인 순매도 급전환
            checkForeignSelloff(stockCode, risks);

            // ③ 거래량 급감
            checkVolumeDrop(stockCode, price, risks);

            // ④ 주가 급락
            checkPriceDrop(stockCode, price, risks);

            if (!risks.isEmpty()) {
                RiskLevel level = risks.stream().anyMatch(r -> r.getLevel() == RiskLevel.DANGER)
                        ? RiskLevel.DANGER : RiskLevel.WARNING;

                WatchlistRiskDto dto = WatchlistRiskDto.builder()
                        .stockCode(stockCode)
                        .stockName(stockName)
                        .currentPrice(price != null ? price.getCurrentPrice() : null)
                        .changeRate(price != null ? price.getChangeRate() : null)
                        .riskLevel(level)
                        .risks(risks)
                        .detectedAt(DateTimeUtil.kstNow())
                        .build();

                allRisks.add(dto);
                sendRiskAlert(dto);
            }
        }

        if (!allRisks.isEmpty()) {
            log.info("[리스크모니터] 관심종목 리스크 감지 {}건", allRisks.size());
        }

        return allRisks;
    }

    /**
     * 관심종목의 현재 리스크 상태 조회 (프론트엔드용)
     */
    public Map<String, WatchlistRiskDto> getCurrentRiskStatus(List<String> stockCodes) {
        Map<String, WatchlistRiskDto> result = new HashMap<>();
        if (stockCodes == null || stockCodes.isEmpty()) return result;

        Map<String, StockPriceDto> priceMap;
        try {
            priceMap = stockPriceService.getStockPrices(stockCodes);
        } catch (Exception e) {
            return result;
        }

        for (String code : stockCodes) {
            StockPriceDto price = priceMap.get(code);
            List<RiskDetail> risks = new ArrayList<>();

            checkVolumeDrop(code, price, risks);
            checkPriceDrop(code, price, risks);

            if (!risks.isEmpty()) {
                RiskLevel level = risks.stream().anyMatch(r -> r.getLevel() == RiskLevel.DANGER)
                        ? RiskLevel.DANGER : RiskLevel.WARNING;
                result.put(code, WatchlistRiskDto.builder()
                        .stockCode(code)
                        .riskLevel(level)
                        .risks(risks)
                        .build());
            }
        }
        return result;
    }

    // ==================== 4대 리스크 체크 ====================

    private void checkDartRisk(String stockCode, String stockName, List<RiskDetail> risks) {
        if (!dartService.isAvailable()) return;
        try {
            List<RiskAnalysisDto.DartDisclosure> disclosures = dartService.searchDisclosuresByStockCode(stockCode, stockName);
            List<RiskAnalysisDto.DartDisclosure> dangerous = dartService.filterDangerousDisclosures(disclosures);

            // 새 공시만 — 최근 7일 접수분 중 아직 안 보낸 것 전부(2026-10-19). 3개월 창을 매번 다시 보면 한 번 나온 위험 공시가 석 달 동안
            // 매 감시마다 알림이었고(10/6 SK하이닉스 8번), 10/7 에 좁힌 '직전 거래일 다음 날부터' 창은 마지막 감시(19:50) 뒤 접수분·조회 실패한
            // 날의 공시를 영영 놓쳤고 둘째 공시는 첫째에 밀려 끝내 안 나갔다. 7일 창 + 10일 기억(공시 감시와 공용)이면 한 번씩 나간다.
            LocalDate today = DateTimeUtil.kstNow().toLocalDate();
            for (RiskAnalysisDto.DartDisclosure d : dangerous) {
                if (d == null) continue;
                if (!DartDisclosureMonitorService.isRecentReceipt(d.getRceptDt(), d.getRceptNo(), today)) continue;
                if (alreadySentDisclosure(d.getRceptNo())) continue;
                risks.add(RiskDetail.builder()
                        .type("DART_DANGER")
                        .level(RiskLevel.DANGER)
                        .message("부정적 공시: " + d.getReportNm())
                        .detail(d.getMatchedKeyword() != null ? "키워드: " + d.getMatchedKeyword() : null)
                        .sourceId(d.getRceptNo())
                        .build());
            }
        } catch (Exception e) {
            log.debug("[리스크모니터] DART 조회 실패 [{}]: {}", stockCode, e.getMessage());
        }
    }

    /**
     * 외국인 순매도 전환 — 종목별 확정치({@code investor_stock_daily}, 16:15 수집)로 본다(2026-12-24). 예전엔 투자자 순위표의 BUY 행만
     * 읽었는데 그 행은 그날 순매수 상위라 음수가 없다 — '−50억 이하'가 성립할 수 없어 만든 뒤(3월) 한 번도 나가지 않았다.
     */
    private void checkForeignSelloff(String stockCode, List<RiskDetail> risks) {
        try {
            LocalDate today = DateTimeUtil.kstNow().toLocalDate();
            LocalDate previous = marketCalendar.minusTradingDays(today, 1);
            RiskDetail selloff = foreignSelloff(today, previous,
                    investorStockDailyRepository.findByStockCodeAndTradeDateBetween(stockCode, previous, today));
            if (selloff != null) risks.add(selloff);
        } catch (Exception e) {
            log.debug("[리스크모니터] 외국인 매매 조회 실패 [{}]: {}", stockCode, e.getMessage());
        }
    }

    /**
     * 전환 판정 — 순수. 오늘과 직전 거래일의 확정치가 둘 다 있을 때만 말한다: 오늘 값이 없으면(16:15 전) 어제의 전환을 '오늘' 일로 되풀이하게 되고,
     * 직전 거래일 값이 없으면 전환인지 알 수 없다(§4c).
     */
    static RiskDetail foreignSelloff(LocalDate today, LocalDate previous, List<InvestorStockDaily> rows) {
        BigDecimal todayNet = null;
        BigDecimal previousNet = null;
        for (InvestorStockDaily row : rows) {
            if (today.equals(row.getTradeDate())) todayNet = row.getForeignNet();
            else if (row.getTradeDate() != null && row.getTradeDate().equals(previous)) previousNet = row.getForeignNet();
        }
        if (todayNet == null || previousNet == null) return null;
        if (previousNet.signum() <= 0 || todayNet.compareTo(SELLOFF_NET_EOK) > 0) return null;
        return RiskDetail.builder()
                .type("FOREIGN_SELLOFF")
                .level(RiskLevel.WARNING)
                .message(String.format("외국인 순매도 전환 %,.0f억", todayNet))
                .detail(String.format("장 마감 확정치 — 직전 거래일(%d/%d) +%,.0f억 → 오늘 %,.0f억",
                        previous.getMonthValue(), previous.getDayOfMonth(), previousNet, todayNet))
                .build();
    }

    private void checkVolumeDrop(String stockCode, StockPriceDto price, List<RiskDetail> risks) {
        if (price == null || price.getVolume() == null || price.getPreviousDayVolume() == null) return;
        if (price.getPreviousDayVolume().compareTo(BigDecimal.ZERO) <= 0) return;

        BigDecimal volumeRatio = price.getVolume()
                .divide(price.getPreviousDayVolume(), 4, java.math.RoundingMode.HALF_UP);

        // 전일 대비 30% 이하 (70% 급감)
        if (volumeRatio.compareTo(new BigDecimal("0.3")) <= 0) {
            int dropPercent = (int) ((1 - volumeRatio.doubleValue()) * 100);
            risks.add(RiskDetail.builder()
                    .type("VOLUME_DROP")
                    .level(RiskLevel.WARNING)
                    .message(String.format("거래량 급감 -%d%%", dropPercent))
                    .detail("전일 대비 거래량 " + (int)(volumeRatio.doubleValue() * 100) + "%")
                    .build());
        }
    }

    private void checkPriceDrop(String stockCode, StockPriceDto price, List<RiskDetail> risks) {
        if (price == null || price.getChangeRate() == null) return;

        BigDecimal changeRate = price.getChangeRate();

        if (changeRate.compareTo(new BigDecimal("-5")) <= 0) {
            risks.add(RiskDetail.builder()
                    .type("PRICE_CRASH")
                    .level(RiskLevel.DANGER)
                    .message(String.format("급락 %s%%", changeRate))
                    .detail("장중 -5% 이상 급락")
                    .build());
        } else if (changeRate.compareTo(new BigDecimal("-3")) <= 0) {
            risks.add(RiskDetail.builder()
                    .type("PRICE_DROP")
                    .level(RiskLevel.WARNING)
                    .message(String.format("하락 %s%%", changeRate))
                    .detail("장중 -3% 이상 하락")
                    .build());
        }
    }

    // ==================== 알림 발송 ====================

    private void sendRiskAlert(WatchlistRiskDto dto) {
        // 새 위험 항목만 — 공시는 접수번호, 가격·수급은 종류별 하루 한 번(2026-10-07). 예전엔 종목 단위 1시간 쿨다운이라 같은 위험이
        // 매시간 다시 나갔다. 알림 이력은 24시간 뒤 지워지므로(InvestorSurgeService.cleanupExpiredAlerts) 키는 하루 안의 반복만 막는다.
        LocalDateTime now = DateTimeUtil.kstNow();
        LocalDate today = now.toLocalDate();
        List<RiskDetail> fresh = dto.getRisks().stream()
                .filter(r -> !alertHistoryRepository.existsRecentAlert(alertKey(dto.getStockCode(), r, today), now.minusHours(24)))
                .collect(Collectors.toList());
        if (fresh.isEmpty()) return;
        RiskLevel level = fresh.stream().anyMatch(r -> r.getLevel() == RiskLevel.DANGER) ? RiskLevel.DANGER : RiskLevel.WARNING;

        String emoji = level == RiskLevel.DANGER ? "🔴" : "🟡";
        String levelText = level == RiskLevel.DANGER ? "위험" : "주의";

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("<b>%s [%s] 리스크 감지 — %s</b>\n\n", emoji, levelText, dto.getStockName()));
        sb.append(String.format("📊 <b>%s</b> (%s)\n", dto.getStockName(), dto.getStockCode()));

        if (dto.getCurrentPrice() != null) {
            sb.append(String.format("💰 현재가: <b>%s원</b>", formatPrice(dto.getCurrentPrice())));
            if (dto.getChangeRate() != null) {
                sb.append(String.format(" (%s%s%%)",
                        dto.getChangeRate().compareTo(BigDecimal.ZERO) >= 0 ? "+" : "",
                        dto.getChangeRate()));
            }
            sb.append("\n");
        }

        sb.append("\n🔍 <b>감지 항목</b>\n");
        for (RiskDetail risk : fresh) {
            String riskEmoji = risk.getLevel() == RiskLevel.DANGER ? "🔴" : "🟡";
            sb.append(String.format("  %s %s\n", riskEmoji, risk.getMessage()));
            if (risk.getDetail() != null) {
                sb.append(String.format("    → %s\n", risk.getDetail()));
            }
        }

        sb.append(String.format("\n⏰ %s\n", DateTimeUtil.kstNow().format(TIME_FMT)));
        sb.append("━━━━━━━━━━━━━━━━\n🤖 MyPlatform 리스크 알리미");

        telegramService.sendRisk(sb.toString());
        // 보낸 공시는 공용 기억에 — 7일 창 안에서 다음 날(이력 24시간 뒤) 다시 나가지 않게, 공시 감시도 다시 보내지 않게
        for (RiskDetail risk : fresh) {
            if ("DART_DANGER".equals(risk.getType()) && risk.getSourceId() != null) rememberSentDisclosure(risk.getSourceId());
        }

        // 알림 이력 저장 — 항목마다 그 키로(다음 감시가 같은 항목을 다시 보내지 않게)
        for (RiskDetail risk : fresh) {
            AlertHistory history = new AlertHistory();
            history.setAlertKey(alertKey(dto.getStockCode(), risk, today));
            history.setStockCode(dto.getStockCode());
            history.setStockName(dto.getStockName());
            history.setInvestorType("SYSTEM");
            history.setAlertType(ALERT_TYPE_RISK);
            history.setSentAt(now);
            alertHistoryRepository.save(history);
        }

        log.info("[리스크모니터] 알림 발송: {} [{}] - {}",
                dto.getStockName(), level,
                fresh.stream().map(RiskDetail::getType).collect(Collectors.joining(",")));
    }

    private String formatPrice(BigDecimal price) {
        return String.format("%,.0f", price);
    }

    // ==================== DTO ====================

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class WatchlistRiskDto {
        private String stockCode;
        private String stockName;
        private BigDecimal currentPrice;
        private BigDecimal changeRate;
        private RiskLevel riskLevel;
        private List<RiskDetail> risks;
        private LocalDateTime detectedAt;
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class RiskDetail {
        private String type;      // DART_DANGER, FOREIGN_SELLOFF, VOLUME_DROP, PRICE_DROP, PRICE_CRASH
        private RiskLevel level;
        private String message;
        private String detail;
        private String sourceId;  // DART 접수번호 — 같은 공시를 다시 알리지 않는 키(2026-10-07). 그 밖은 null
    }

    /** 이미 보낸 공시인가 — 공시 감시와 공용 기억(dartSeen). 조회 실패면 모른다 → 보낸다(이력 24시간이 하루 안 반복은 막는다). */
    private boolean alreadySentDisclosure(String rceptNo) {
        if (rceptNo == null || rceptNo.isBlank()) return false;
        try {
            return redisCacheService.get(DartDisclosureMonitorService.CACHE_SEEN, rceptNo, String.class) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private void rememberSentDisclosure(String rceptNo) {
        try {
            redisCacheService.put(DartDisclosureMonitorService.CACHE_SEEN, rceptNo, "1", DartDisclosureMonitorService.SEEN_TTL);
        } catch (Exception e) {
            log.debug("[리스크모니터] 보낸 공시 기억 실패 {}: {}", rceptNo, e.getMessage());
        }
    }

    /** 알림 이력 키(칸 50자) — 공시는 접수번호 하나당, 그 밖은 종류별 하루 한 번(2026-10-07). 순수. */
    static String alertKey(String stockCode, RiskDetail r, LocalDate today) {
        if ("DART_DANGER".equals(r.getType())) {
            String id = r.getSourceId() != null ? r.getSourceId() : String.valueOf(r.getMessage());
            String key = stockCode + "_WLD_" + id;
            return key.length() > 50 ? key.substring(0, 50) : key;
        }
        return stockCode + "_WL_" + r.getType() + "_" + today.format(java.time.format.DateTimeFormatter.ofPattern("MMdd"));
    }
}
