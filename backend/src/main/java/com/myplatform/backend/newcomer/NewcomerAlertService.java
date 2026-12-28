package com.myplatform.backend.newcomer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.newcomer.WatchedList.Stock;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.RedisCacheService;
import com.myplatform.backend.service.RiskManagementService;
import com.myplatform.backend.service.TelegramNotificationService;
import com.myplatform.backend.service.ValueTradedValueService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 아침(08:30) '새로 든 종목' 알림(2026-12-28) — 지켜보는 목록({@link WatchedList})에 <b>새로 든 종목만</b> 한 통으로 보낸다.
 *
 * <p><b>왜</b>: 예전 08:30 알림은 마법의 공식 5종목과 턴어라운드 2종목을 날마다 통째로 보냈는데, 두 목록은 분기 실적으로 정해져 거의 바뀌지
 * 않는다 — 12/15 부터 12/28 까지 아침마다 같은 일곱 종목이 왔다. 정작 사용자가 보고 싶다고 한 저평가·주도주 목록은 텔레그램에 없었다.
 * 이제 네 목록에 새 이름이 들어온 날만 알린다. 재 보니 저평가 TOP 10 은 주 1회, 주도주 상위 20 은 주 2회쯤이다.
 *
 * <p>목록·순위·점수는 바꾸지 않는다(표시 전용). '새로 들었다'는 살 만하다는 뜻이 아니라서 근거와 위험 공시·거래 적음 줄을 같이 싣는다(§4b.9).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NewcomerAlertService {

    /** 목록에서 이만큼 빠져 있다가 돌아와야 다시 '새로 든 종목'이다 — 순위 끝에서 들락날락하는 종목을 되풀이해 알리지 않는다. */
    static final int FORGET_AFTER_DAYS = 14;
    /** 한 목록에서 근거까지 적는 종목 수 — 넘치면 이름만. 텔레그램 한 통은 4,096자까지다. */
    static final int DETAILED_PER_LIST = 5;

    private static final String MEMORY = "morning-newcomers";
    /** 서버가 오래 꺼져 있어도 목록 전체가 '새로 든 종목'이 되지 않을 만큼. */
    private static final Duration MEMORY_TTL = Duration.ofDays(60);
    private static final int PRICE_LOOKBACK_DAYS = 14;

    private final List<WatchedList> lists;
    private final TelegramNotificationService telegram;
    private final RiskManagementService riskManagementService;
    private final ValueTradedValueService tradedValueService;
    private final StockFinancialDataRepository financialRepository;
    private final RedisCacheService redisCacheService;
    private final Clock clock;

    /** 목록별 {종목 → 마지막으로 그 목록에 있던 날}. 재시작 뒤엔 Redis 가 이어 준다. */
    private final Map<String, Map<String, LocalDate>> memory = new ConcurrentHashMap<>();

    /** 목록마다 지난번 뒤에 새로 든 종목을 찾아 있으면 한 통 보낸다. 처음 세는 목록은 지금 이름들을 한 번 보인다. */
    public void sendNewcomers() {
        LocalDate today = LocalDate.now(clock);
        List<Section> arrived = new ArrayList<>();
        List<Section> first = new ArrayList<>();
        List<String> summary = new ArrayList<>();
        Map<String, Map<String, LocalDate>> counted = new HashMap<>();   // 보낸 다음에야 기억한다
        for (WatchedList list : lists) {
            List<Stock> now;
            try {
                now = list.stocks();
            } catch (Exception e) {
                log.warn("[아침알림] {} 을(를) 읽지 못했다 — 이 목록은 건너뛰고 기억은 그대로 둔다: {}", list.title(), e.toString());
                ScheduledJobRun.markFailed("아침 알림 " + list.title(), e);
                continue;
            }
            if (now.isEmpty()) {
                summary.add(list.key() + " 0");
                continue;
            }
            Map<String, LocalDate> seen = recall(list.key());
            List<Stock> fresh = seen == null ? now : now.stream().filter(s -> !seen.containsKey(s.code())).toList();
            summary.add(list.key() + " " + now.size() + (seen == null ? "(처음)" : "(새로 " + fresh.size() + ")"));
            if (!fresh.isEmpty()) (seen == null ? first : arrived).add(new Section(list.title(), lines(list, fresh, today, seen == null)));
            counted.put(list.key(), withToday(seen, now, today));
        }
        if (arrived.isEmpty() && first.isEmpty()) {
            counted.forEach(this::remember);
            log.info("[아침알림] 새로 든 종목이 없어 보내지 않는다 — {}", String.join(" · ", summary));
            return;
        }
        if (!telegram.deliverSignal(message(arrived, first))) {
            log.warn("[아침알림] 텔레그램에 닿지 않았다 — 기억하지 않고 다음 거래일 아침에 다시 알린다: {}", String.join(" · ", summary));
            return;
        }
        counted.forEach(this::remember);
        log.info("[아침알림] 새로 든 종목 알림 1통 — {}{}", String.join(" · ", summary), arrived.stream()
                .flatMap(s -> s.lines().stream()).map(l -> l.name() + "(" + l.code() + ")")
                .collect(Collectors.joining(", ", arrived.isEmpty() ? "" : ": ", "")));
    }

    /** 알림에 실을 줄 — 위험 공시·거래 적음은 여기서만 묻는다(새 종목에만 부르므로 하루 몇 건이다). */
    private List<Line> lines(WatchedList list, List<Stock> stocks, LocalDate today, boolean namesOnly) {
        Map<String, BigDecimal> prices = namesOnly ? Map.of() : previousPrices(stocks.stream().map(Stock::code).toList(), today);
        List<Line> out = new ArrayList<>(stocks.size());
        for (Stock s : stocks) {
            List<String> warnings = new ArrayList<>();
            if (list.checksTrading()) addIfPresent(warnings, tradedValueService.tradingNote(s.code()));
            addIfPresent(warnings, riskManagementService.recentRiskNote(s.code(), s.name()));
            out.add(new Line(s.name(), s.code(), prices.get(s.code()), s.detail(), warnings));
        }
        return out;
    }

    private static void addIfPresent(List<String> out, String note) {
        if (note != null && !note.isBlank()) out.add(note);
    }

    /**
     * 직전 거래일 시세 — 그날 15:38 에 저장한 재무 행의 값. 오늘 행은 쓰지 않는다: 08:30 부터 쌓이는 그 값은 넥스트레이드 장전 시세라
     * '직전 거래일'이 아니다. 못 읽으면 가격 없이 보낸다.
     */
    private Map<String, BigDecimal> previousPrices(Collection<String> codes, LocalDate today) {
        Map<String, BigDecimal> out = new HashMap<>();
        try {
            for (StockFinancialData f : financialRepository.findDailyRowsOf(codes, today.minusDays(PRICE_LOOKBACK_DAYS))) {   // 날짜 내림차순
                if (f.getReportDate() == null || !f.getReportDate().isBefore(today)) continue;
                if (f.getCurrentPrice() != null && f.getCurrentPrice().signum() > 0) out.putIfAbsent(f.getStockCode(), f.getCurrentPrice());
            }
        } catch (Exception e) {
            log.warn("[아침알림] 직전 거래일 시세를 읽지 못했다 — 가격 없이 보낸다: {}", e.getMessage());
        }
        return out;
    }

    // ==================== 기억 ====================

    private Map<String, LocalDate> recall(String key) {
        Map<String, LocalDate> known = memory.get(key);
        return known != null ? known : redisCacheService.get(MEMORY, key, new TypeReference<Map<String, LocalDate>>() {});
    }

    /** 오늘 목록을 더하고 오래 빠져 있던 종목은 잊는다. 잊는 기준은 '이번에 센 날'이라 서버가 오래 꺼져 있던 것은 세지 않는다. */
    private static Map<String, LocalDate> withToday(Map<String, LocalDate> seen, List<Stock> now, LocalDate today) {
        Map<String, LocalDate> next = new TreeMap<>();
        if (seen != null) {
            seen.forEach((code, day) -> {
                if (!day.isBefore(today.minusDays(FORGET_AFTER_DAYS))) next.put(code, day);
            });
        }
        for (Stock s : now) next.put(s.code(), today);
        return next;
    }

    private void remember(String key, Map<String, LocalDate> next) {
        memory.put(key, next);
        redisCacheService.put(MEMORY, key, next, MEMORY_TTL);
    }

    // ==================== 글 ====================

    record Section(String title, List<Line> lines) {}

    record Line(String name, String code, BigDecimal price, String detail, List<String> warnings) {}

    /** 한 통의 글 — 순수(테스트 대상). 종목명·공시 제목은 남의 글이라 태그를 막는다. */
    static String message(List<Section> arrived, List<Section> first) {
        StringBuilder sb = new StringBuilder();
        if (!arrived.isEmpty()) {
            sb.append("<b>🆕 목록에 새로 든 종목</b>\n가격은 직전 거래일 시세 · 매수 신호가 아닙니다\n");
            for (Section s : arrived) {
                sb.append("\n<b>").append(TelegramNotificationService.escapeHtml(s.title())).append("</b>\n");
                s.lines().stream().limit(DETAILED_PER_LIST).forEach(l -> sb.append(detailed(l)));
                if (s.lines().size() > DETAILED_PER_LIST) {
                    sb.append("• 그 밖에 ").append(names(s.lines().subList(DETAILED_PER_LIST, s.lines().size()))).append('\n');
                }
            }
        }
        if (!first.isEmpty()) {
            if (!arrived.isEmpty()) sb.append('\n');
            sb.append("<b>📋 지금 목록에 있는 종목</b>\n앞으로는 새로 든 종목이 있는 날만 알립니다 · 매수 신호가 아닙니다\n");
            for (Section s : first) {
                sb.append("\n<b>").append(TelegramNotificationService.escapeHtml(s.title())).append("</b>\n").append(names(s.lines())).append('\n');
            }
        }
        boolean marked = first.stream().anyMatch(s -> s.lines().stream().anyMatch(l -> !l.warnings().isEmpty()))
                || arrived.stream().anyMatch(s -> s.lines().stream().skip(DETAILED_PER_LIST).anyMatch(l -> !l.warnings().isEmpty()));
        if (marked) sb.append("\n⚠ 최근 3개월 위험 공시가 있거나 하루 거래가 적은 종목(확인하지 못한 것 포함)\n");
        return sb.append("\n━━━━━━━━━━━━━━━━\n🤖 MyPlatform 목록 알림").toString();
    }

    private static String detailed(Line l) {
        StringBuilder sb = new StringBuilder("• <b>").append(TelegramNotificationService.escapeHtml(l.name())).append("</b> (")
                .append(l.code()).append(")").append(l.price() == null ? "" : String.format(" %,.0f원", l.price())).append('\n')
                .append("   ").append(TelegramNotificationService.escapeHtml(l.detail())).append('\n');
        for (String w : l.warnings()) sb.append("   ").append(TelegramNotificationService.riskLine(w));
        return sb.toString();
    }

    private static String names(List<Line> lines) {
        return lines.stream().map(l -> TelegramNotificationService.escapeHtml(l.name()) + (l.warnings().isEmpty() ? "" : "⚠"))
                .collect(Collectors.joining(", "));
    }
}
