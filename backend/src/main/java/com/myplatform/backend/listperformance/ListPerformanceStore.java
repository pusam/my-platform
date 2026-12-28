package com.myplatform.backend.listperformance;

import com.myplatform.backend.service.RedisCacheService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 잰 결과 보관(2026-12-28) — 메모리, 재시작을 넘기려고 Redis 사본. 언제든 다시 잴 수 있는 값이라 표를 만들지 않는다. */
@Component
@RequiredArgsConstructor
public class ListPerformanceStore {

    static final String CACHE = "listPerformance";
    /** 이만큼 다시 재지 못하면 보이지 않는다 — 지난 성적이라 하루 이틀 늦어도 틀린 말은 아니다(기간을 같이 적는다). */
    static final Duration TTL = Duration.ofDays(14);

    private final RedisCacheService redisCacheService;
    private final Map<String, Report> reports = new ConcurrentHashMap<>();

    /** @param through 이 날의 종가까지 넣어 쟀다 */
    public record Report(LocalDate through, List<ListPerformance.Horizon> horizons) {}

    /** 잰 적이 없으면 null. */
    public Report get(String list) {
        Report r = reports.get(list);
        if (r != null) return r;
        Report stored = redisCacheService.get(CACHE, list, Report.class);
        if (stored != null && stored.horizons() != null) reports.put(list, stored);
        return stored == null || stored.horizons() == null ? null : stored;
    }

    public void put(String list, Report report) {
        reports.put(list, report);
        redisCacheService.put(CACHE, list, report, TTL);
    }
}
