package com.myplatform.backend.leaders;

import com.myplatform.backend.listperformance.ListPerformanceStore;
import com.myplatform.backend.service.RecentQuarterResultService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 주도주 목록 조회 — 저장된 결과만 읽는다(이 주소가 KIS 를 부르거나 계산을 일으키지 않는다). 로그인 필수({@code /api/**} 기본 규칙).
 */
@RestController
@RequestMapping("/api/leaders")
@RequiredArgsConstructor
@Slf4j
public class LeaderStockController {

    private final LeaderStockService leaderStockService;
    private final LeaderListPerformanceService performanceService;
    private final RecentQuarterResultService quarterResultService;

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(defaultValue = "20") int limit) {
        // LinkedHashMap — 실패 응답엔 data 가 없다(Map.of 는 null 을 못 담는다)
        Map<String, Object> body = new LinkedHashMap<>();
        try {
            LeaderStockService.LeaderList list = leaderStockService.getLeaders(limit);
            body.put("success", true);
            body.put("dataAvailable", true);
            body.put("data", list);
            body.put("performance", performance());
            // 최근 분기 이익(2026-12-28) — 표시 전용. 못 읽으면 available=false 이고 목록은 그대로 나간다
            body.put("quarter", quarterResultService.of(list.items().stream().map(LeaderStockService.LeaderItem::stockCode).toList()));
        } catch (Exception e) {
            // 조회 실패를 빈 목록('아직 계산 전')으로 보이지 않는다(§4c)
            log.warn("[주도주] 목록 조회 실패: {}", e.getMessage());
            body.put("success", false);
            body.put("dataAvailable", false);
        }
        return ResponseEntity.ok(body);
    }

    /** 이 목록의 지난 성적 — 아직 없거나 못 읽으면 null(화면은 그 줄을 그리지 않는다). 목록은 그대로 나간다. */
    private ListPerformanceStore.Report performance() {
        try {
            return performanceService.latest();
        } catch (Exception e) {
            log.warn("[주도주] 지난 성적 조회 실패: {}", e.getMessage());
            return null;
        }
    }
}
