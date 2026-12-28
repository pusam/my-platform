package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 배당 일정 조회(2026-12-29, 표시 전용) — KIS 예탁원정보(배당일정)를 종목 하나씩 묻는다. 규칙은 {@link DividendSchedule}.
 *
 * <p>전 종목을 한 번에 물을 수도 있지만 한 응답이 100행까지고 다음 쪽 조회가 없다(공식 문서) — 기준일이 몰린 날(12월 말·3월 말)은 잘린다.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DividendScheduleService {

    private final KoreaInvestmentService koreaInvestmentService;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    private record Cached(LocalDate day, List<DividendSchedule.Event> events) {
    }

    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    /** 그 종목의 현금배당 일정(지난 것 포함) — 하루 한 번만 부른다. 못 받으면 null(캐시하지 않는다), 빈 목록은 '아는 배당이 없다'다. */
    public List<DividendSchedule.Event> fetch(String stockCode) {
        if (stockCode == null || !stockCode.matches("[0-9A-Z]{6}")) return null;
        LocalDate today = LocalDate.now(clock);
        Cached cached = cache.get(stockCode);
        if (cached != null && cached.day().equals(today)) return cached.events();
        KoreaInvestmentService.KisPage page = koreaInvestmentService.getDividendSchedulePage(stockCode,
                today.minusDays(DividendSchedule.LOOKBACK_DAYS), today.plusDays(DividendSchedule.LOOKAHEAD_DAYS));
        if (page == null || page.body() == null) return null;
        JsonNode body = page.body();
        if (!"0".equals(body.path("rt_cd").asText()) || !body.path("output1").isArray()) {
            log.warn("[배당 일정] {} KIS 응답 오류: rt_cd={} msg={}", stockCode, body.path("rt_cd").asText(), body.path("msg1").asText().trim());
            return null;
        }
        List<DividendSchedule.Event> events = DividendSchedule.parse(stockCode, body.path("output1"));
        cache.put(stockCode, new Cached(today, events));
        return events;
    }

    /** 그 종목의 다음 배당 — 종목 상세용. 모르거나 없으면 null. */
    public DividendSchedule.Upcoming nextOf(String stockCode) {
        return next(fetch(stockCode));
    }

    /** 오늘 사도 받을 수 있는 가장 가까운 배당 — 모르거나 없으면 null. */
    public DividendSchedule.Upcoming next(Collection<DividendSchedule.Event> events) {
        return DividendSchedule.next(events, LocalDate.now(clock), marketCalendar);
    }
}
