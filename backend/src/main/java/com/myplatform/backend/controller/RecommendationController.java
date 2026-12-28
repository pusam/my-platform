package com.myplatform.backend.controller;

import com.myplatform.backend.service.JudgmentBoardService;
import com.myplatform.backend.service.RecentNetBuyService;
import com.myplatform.backend.service.RecentQuarterResultService;
import com.myplatform.backend.service.ValueDividendService;
import com.myplatform.backend.service.RecommendationService;
import com.myplatform.backend.service.ValueListPerformanceService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/recommendation")
@RequiredArgsConstructor
public class RecommendationController {

    private final RecommendationService recommendationService;
    private final JudgmentBoardService judgmentBoardService;
    private final ValueListPerformanceService valueListPerformanceService;
    private final RecentNetBuyService recentNetBuyService;
    private final ValueDividendService valueDividendService;
    private final RecentQuarterResultService recentQuarterResultService;

    @GetMapping("/top5")
    public ResponseEntity<?> getTop5() {
        var response = recommendationService.getTop5();
        // LinkedHashMap — 거래대금 하한 칸은 모르면 null 이다(Map.of 는 null 을 못 담는다)(2026-11-11).
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("success", response.isDataAvailable());
        body.put("dataAvailable", response.isDataAvailable());
        body.put("data", response.getItems());
        body.put("dataTime", response.getDataTime());
        body.put("realtime", response.isRealtime());
        body.put("delta", response.getDelta());
        body.put("minAvgTradedValueEok", response.getMinAvgTradedValueEok());
        body.put("belowLiquidityFloorCount", response.getBelowLiquidityFloorCount());
        body.put("candidateCount", response.getCandidateCount());
        body.put("netBuy", netBuyOf(response));
        body.put("quarter", recentQuarterResultService.of(codesOf(response)));   // 최근 분기 이익·다음 실적 예고일(2026-12-29) — 표시 전용
        return ResponseEntity.ok(body);
    }

    /**
     * 종합 판단 보드(B안) — 매수후보를 신뢰도 3계층(검증/참고-미검증/역상관 의심) 신호로 비교.
     * 종합점수 산식 무변경, 미검증 신호(차트타이밍·섹터강도·간밤 미국장)는 표시만(점수 미편입).
     */
    @GetMapping("/judgment-board")
    public ResponseEntity<?> getJudgmentBoard(@RequestParam(defaultValue = "momentum") String scope) {
        return ResponseEntity.ok(Map.of(
                "success", true,
                "data", judgmentBoardService.getBoard(scope)
        ));
    }

    /**
     * 저평가 TOP 10 — 종합 추천(매수 신호) 과 별도 트랙.
     * PBR/ROE/부채비율/흑자 기반 가치주 점수만 사용.
     */
    @GetMapping("/value-top10")
    public ResponseEntity<?> getValueTop10(@RequestParam(defaultValue = "0") int minCapEok,
                                           @RequestParam(defaultValue = "false") boolean tradable) {
        // 시가총액 하한(2026-11-19) — 정해 둔 선택지만 받는다. 모르는 값에 다른 목록을 조용히 주지 않는다.
        if (!RecommendationService.VALUE_MIN_CAP_CHOICES_EOK.contains(minCapEok)) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "minCapEok 는 " + RecommendationService.VALUE_MIN_CAP_CHOICES_EOK + " 중 하나여야 합니다"));
        }
        var response = recommendationService.getValueTop10View(minCapEok, tradable);
        // LinkedHashMap — 거래대금 하한·잰 날짜는 모르면 null 이다(Map.of 는 null 을 못 담는다)
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("success", response.isDataAvailable());
        body.put("dataAvailable", response.isDataAvailable());
        body.put("data", response.getItems());
        body.put("dataTime", response.getDataTime());
        body.put("realtime", response.isRealtime());
        body.put("minCapEok", minCapEok);
        body.put("minCapChoicesEok", RecommendationService.VALUE_MIN_CAP_CHOICES_EOK);
        body.put("tradable", tradable);
        body.put("minAvgTradedValueEok", response.getMinAvgTradedValueEok());
        body.put("tradedBasisDate", response.getTradedBasisDate());
        body.put("tradedDepth", response.getTradedDepth());
        // 이 목록의 지난 성적(2026-12-28) — 순위 그대로의 성적은 사기 어려운 종목에서 나왔을 수 있어, 거래되는 종목만 골랐을 때의 성적을 같이 준다
        body.put("performance", valueListPerformanceService.of(minCapEok, tradable));
        body.put("tradablePerformance", tradable ? null : valueListPerformanceService.of(minCapEok, true));
        body.put("netBuy", netBuyOf(response));
        // 카드의 배당수익률(2026-12-28) — 표시 전용. 아침에 받아 둔 값만 읽는다(이 요청이 바깥 사이트를 기다리지 않는다). 아직 받지 못했으면 null
        body.put("dividend", valueDividendService.of(codesOf(response)));
        // 카드의 최근 분기 이익(2026-12-28) — 표시 전용. PER 은 지난 네 분기 이익으로 나눈 값이라 방금 적자로 돌아선 회사도 싸 보인다
        body.put("quarter", recentQuarterResultService.of(codesOf(response)));
        return ResponseEntity.ok(body);
    }

    /** 카드의 외국인+기관 20거래일 순매수(2026-12-28) — 표시 전용(점수·순서와 무관). 👑주도주 목록의 순매수 칸과 같은 계산이다. */
    private RecentNetBuyService.Window netBuyOf(RecommendationService.Top5Response response) {
        return recentNetBuyService.of(codesOf(response));
    }

    private static java.util.List<String> codesOf(RecommendationService.Top5Response response) {
        return response.getItems().stream().map(RecommendationService.RecommendationDto::getStockCode).toList();
    }

    /**
     * 성장주 TOP 10 — 매출·이익 성장률 + PEG 기반. 저평가와 짝(싸다/빠르게 큰다), 별도 트랙.
     */
    @GetMapping("/growth-top10")
    public ResponseEntity<?> getGrowthTop10() {
        var response = recommendationService.getGrowthTop10();
        return ResponseEntity.ok(Map.of(
                "success", response.isDataAvailable(),
                "dataAvailable", response.isDataAvailable(),
                "data", response.getItems(),
                "dataTime", response.getDataTime(),
                "realtime", response.isRealtime()
        ));
    }

    /**
     * 낙폭과대 반등 TOP 10 — RSI 과매도 + MA20 낙폭 + 반등 조짐. 추격의 정반대, 별도 트랙.
     */
    @GetMapping("/oversold-top10")
    public ResponseEntity<?> getOversoldTop10() {
        var response = recommendationService.getOversoldTop10();
        return ResponseEntity.ok(Map.of(
                "success", response.isDataAvailable(),
                "dataAvailable", response.isDataAvailable(),
                "data", response.getItems(),
                "dataTime", response.getDataTime(),
                "realtime", response.isRealtime()
        ));
    }

    /**
     * 실적 서프라이즈 TOP 10 — 흑자전환/영업이익 급증. 별도 트랙.
     */
    @GetMapping("/earnings-top10")
    public ResponseEntity<?> getEarningsTop10() {
        var response = recommendationService.getEarningsTop10();
        return ResponseEntity.ok(Map.of(
                "success", response.isDataAvailable(),
                "dataAvailable", response.isDataAvailable(),
                "data", response.getItems(),
                "dataTime", response.getDataTime(),
                "realtime", response.isRealtime()
        ));
    }

    /**
     * 스마트머니(수급) TOP 10 — 외국인·기관 연속/대량 순매수. 별도 트랙.
     */
    @GetMapping("/smartmoney-top10")
    public ResponseEntity<?> getSmartMoneyTop10() {
        var response = recommendationService.getSmartMoneyTop10();
        return ResponseEntity.ok(Map.of(
                "success", response.isDataAvailable(),
                "dataAvailable", response.isDataAvailable(),
                "data", response.getItems(),
                "dataTime", response.getDataTime(),
                "realtime", response.isRealtime()
        ));
    }

    /**
     * STRONG_BUY + 강한 가치 동시 충족 빈도 — phase 35.
     * phase 34 의 STRONG+VALUE +2 보너스가 dead code 인지 운영 데이터로 확인.
     */
    @GetMapping("/strong-value-frequency")
    public ResponseEntity<?> getStrongValueFrequency(
            @RequestParam(defaultValue = "30") int days) {
        return ResponseEntity.ok(Map.of(
                "success", true,
                "data", recommendationService.getStrongValueFrequency(days)
        ));
    }
}
