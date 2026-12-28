package com.myplatform.backend.newcomer;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.newcomer.WatchedList.Stock;
import com.myplatform.backend.preliminaryresult.PreliminaryResult;
import com.myplatform.backend.preliminaryresult.PreliminaryResultRepository;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.preliminaryresult.PreliminaryResultText;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
import com.myplatform.backend.service.DartDisclosureMonitorService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RecentQuarterResultService;
import com.myplatform.backend.service.RedisCacheService;
import com.myplatform.backend.service.TelegramNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 목록({@link WatchedList} — 저평가·주도주·마법의 공식·턴어라운드)에 있는 회사가 실적을 내면 한 통으로 알린다(2026-12-29).
 *
 * <p><b>왜</b>: 실적 알림은 보유·관심 종목만 본다. 지난 분기 주도주 상위 20곳 가운데 아홉이 두 달 동안 열두 날에 걸쳐 실적을 냈는데 알림이 온 것은
 * 관심종목 둘뿐이었다. 하루 두 번 공시 목록을 받아 숫자를 읽은 뒤(08시·16시 반) 그 목록 종목의 새 실적만 고른다 — 새 호출은 없다.
 *
 * <p>'보낸 공시' 기억은 5분 공시 감시와 같이 써서 관심종목은 둘 중 먼저 본 쪽이 한 번만 보낸다. 표시 전용이다(목록·순위·점수는 그대로).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ListResultAlertService {

    /** 이보다 오래된 발표는 새 소식이 아니다 — 처음 도는 날 읽는 지난 분기 공시 수백 건을 알리지 않는다. 설 연휴를 건널 만큼은 된다. */
    static final int RECENT_DAYS = 7;
    /** 숫자까지 적는 회사 수 — 넘치면 이름만. 텔레그램 한 통은 4,096자까지다. */
    static final int DETAILED = 12;

    private static final Comparator<PreliminaryResult> ORDER =
            Comparator.comparing(PreliminaryResult::getPeriodEnd).thenComparing(PreliminaryResult::getRceptNo);

    private final List<WatchedList> lists;
    private final PreliminaryResultRepository results;
    private final PreliminaryResultService preliminaryResults;
    private final RecentQuarterResultService recentQuarters;
    private final MarketCalendarService marketCalendar;
    private final EarningsDisclosureRepository disclosures;
    private final TelegramNotificationService telegram;
    private final RedisCacheService redisCacheService;
    private final Clock clock;

    /** 목록 회사의 새 실적이 있으면 한 통 보낸다 — 공시 원문을 읽은 뒤에 부른다. */
    public void sendNew() {
        LocalDate today = LocalDate.now(clock);
        Map<String, Listed> listed = listed();
        if (listed.isEmpty()) return;
        Map<String, List<PreliminaryResult>> byStock = results.findByStockCodeInAndStatusAndPeriodEndGreaterThanEqual(
                        listed.keySet(), PreliminaryResult.OK, today.minusMonths(6)).stream()
                .collect(Collectors.groupingBy(PreliminaryResult::getStockCode));
        List<Item> news = new ArrayList<>();
        listed.forEach((code, l) -> {
            Item i = newResult(l, byStock.getOrDefault(code, List.of()), today.minusDays(RECENT_DAYS));
            if (i != null) news.add(i);
        });
        if (news.isEmpty()) return;
        String names = news.stream().map(i -> i.name() + "(" + i.result().getStockCode() + ")").collect(Collectors.joining(", "));
        if (!telegram.deliverBriefing(message(news))) {
            log.warn("[목록 실적] 텔레그램에 닿지 않았다 — 기억하지 않고 다음 회차에 다시 알린다: {}", names);
            return;
        }
        news.forEach(i -> redisCacheService.put(DartDisclosureMonitorService.CACHE_SEEN, i.result().getRceptNo(), "1",
                DartDisclosureMonitorService.SEEN_TTL));
        log.info("[목록 실적] 새 실적 알림 1통 — {}", names);
    }

    /**
     * 모닝브리핑의 실적 일정(2026-12-29) — 오늘 내겠다고 예고한 목록 회사 한 줄, 그 주 첫 거래일엔 이번 주에 나올 회사를 날짜별로. 없는 날은 빈 글이라
     * 줄이 없다.
     */
    public String expectedResults() {
        Map<String, Listed> listed = listed();
        if (listed.isEmpty()) return "";
        LocalDate today = LocalDate.now(clock);
        return expectedToday(listed, today) + expectedThisWeek(listed, today);
    }

    private String expectedToday(Map<String, Listed> listed, LocalDate today) {
        Map<String, PreliminaryResult> notices = preliminaryResults.upcomingOf(listed.keySet());
        String names = listed.entrySet().stream()
                .filter(e -> notices.containsKey(e.getKey()) && today.equals(notices.get(e.getKey()).getExpectedOn()))
                .map(e -> TelegramNotificationService.escapeHtml(e.getValue().name())).collect(Collectors.joining(" · "));
        return names.isEmpty() ? "" : "📅 <b>오늘 실적 발표 예정</b>(회사 예고): " + names + "\n\n";
    }

    /** 예고를 내지 않는 회사(삼성전자·SK하이닉스 …)는 1년 전으로 어림한 날에 '쯤'을 붙인다. 못 읽으면 이 단락만 빠지고 잡에 '실패'로 남는다. */
    private String expectedThisWeek(Map<String, Listed> listed, LocalDate today) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        if (monday.datesUntil(today).anyMatch(d -> !marketCalendar.isMarketClosed(d))) return "";   // 이번 주에 이미 장이 열렸다 — 그날 말했다
        RecentQuarterResultService.Quarters quarters = recentQuarters.of(listed.keySet());
        if (!quarters.available()) {
            ScheduledJobRun.markFailed("모닝 브리핑 — 이번 주 실적 일정");
            return "";
        }
        Map<String, List<String>> byDay = new TreeMap<>();   // '2027-01-07' 다음에 '2027-01-07쯤'
        listed.forEach((code, l) -> {
            RecentQuarterResultService.Quarter q = quarters.byCode().get(code);
            LocalDate on = q == null ? null : q.nextResultOn() != null ? q.nextResultOn() : q.nextResultAround();
            if (on == null || on.isAfter(monday.plusDays(4)) || on.equals(today) && q.nextResultOn() != null) return;   // 오늘 예고한 것은 위 줄에 있다
            byDay.computeIfAbsent(on + (q.nextResultOn() != null ? "" : "쯤"), day -> new ArrayList<>())
                    .add(TelegramNotificationService.escapeHtml(l.name()));
        });
        if (byDay.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("📅 <b>이번 주 실적 발표</b>(목록 회사 · '쯤'은 1년 전으로 어림)\n");
        byDay.forEach((day, names) -> {
            LocalDate on = LocalDate.parse(day.substring(0, 10));
            sb.append(on.getMonthValue()).append('/').append(on.getDayOfMonth()).append(day.substring(10)).append(' ')
                    .append(String.join(" · ", names)).append('\n');
        });
        return sb.append('\n').toString();
    }

    /** 목록에 있는 종목들 — 두 목록에 있으면 앞 목록에서 한 번만 말한다. 못 읽은 목록은 빼고 잡에 '실패'로 남긴다. */
    private Map<String, Listed> listed() {
        Map<String, Listed> listed = new LinkedHashMap<>();
        for (WatchedList list : lists) {
            try {
                for (Stock s : list.stocks()) listed.putIfAbsent(s.code(), new Listed(list.title(), s.name()));
            } catch (Exception e) {
                log.warn("[목록 실적] {} 을(를) 읽지 못했다 — 나머지 목록만 본다: {}", list.title(), e.toString());
                ScheduledJobRun.markFailed("목록 실적 알림 " + list.title(), e);
            }
        }
        return listed;
    }

    /** 이 회사의 새 실적 — 이미 보냈거나, 오래됐거나, 이미 알린 숫자를 그대로 다시 낸 것이면 null. */
    private Item newResult(Listed l, List<PreliminaryResult> rows, LocalDate since) {
        PreliminaryResult now = rows.stream().max(ORDER).orElse(null);
        if (now == null || !isNews(now, since)) return null;
        PreliminaryResult before = rows.stream().filter(r -> r != now && r.getPeriodEnd().equals(now.getPeriodEnd()) && !isNews(r, since))
                .max(ORDER).orElse(null);   // 앞서 알린(또는 오래전에 낸) 같은 분기 숫자
        if (before != null && sameFigures(before, now)) return null;
        boolean fromAnnual = disclosures.findByRceptNo(now.getRceptNo()).map(d -> d.getReportNm().contains("손익구조")).orElse(false);
        return new Item(l.title(), l.name(), now, PreliminaryResultText.period(now, fromAnnual) + (before == null ? "" : " — 다시 낸 숫자"));
    }

    private boolean isNews(PreliminaryResult r, LocalDate since) {
        return !r.getAnnouncedOn().isBefore(since)
                && redisCacheService.get(DartDisclosureMonitorService.CACHE_SEEN, r.getRceptNo(), String.class) == null;
    }

    private static boolean sameFigures(PreliminaryResult a, PreliminaryResult b) {
        return same(a.getRevenue(), b.getRevenue()) && same(a.getOperatingProfit(), b.getOperatingProfit())
                && same(a.getNetIncome(), b.getNetIncome());
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? a == b : a.compareTo(b) == 0;
    }

    private record Listed(String title, String name) {}

    record Item(String listTitle, String name, PreliminaryResult result, String period) {}

    /** 한 통의 글 — 순수. 종목명은 남의 글이라 태그를 막는다. */
    static String message(List<Item> news) {
        StringBuilder sb = new StringBuilder("<b>📊 목록에 있는 회사가 실적을 냈습니다</b>\n회사가 먼저 낸 값이라 보고서에서 바뀔 수 있습니다 · 매수 신호가 아닙니다\n");
        String title = null;
        for (Item i : news.subList(0, Math.min(DETAILED, news.size()))) {
            if (!i.listTitle().equals(title)) {
                title = i.listTitle();
                sb.append("\n<b>").append(TelegramNotificationService.escapeHtml(title)).append("</b>\n");
            }
            sb.append("\n<b>").append(TelegramNotificationService.escapeHtml(i.name())).append("</b> (").append(i.result().getStockCode()).append(") ")
                    .append(i.period()).append('\n').append(PreliminaryResultText.figures(i.result()))
                    .append("🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=").append(i.result().getRceptNo()).append('\n');
        }
        if (news.size() > DETAILED) {
            sb.append("\n외 ").append(news.size() - DETAILED).append("곳: ").append(news.subList(DETAILED, news.size()).stream()
                    .map(i -> TelegramNotificationService.escapeHtml(i.name())).collect(Collectors.joining(", "))).append('\n');
        }
        return sb.toString();
    }
}
