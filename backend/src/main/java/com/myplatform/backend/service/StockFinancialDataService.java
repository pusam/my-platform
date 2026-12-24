package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 주식 재무 데이터 수집 서비스
 * - KIS API를 통해 PER, PBR, ROE 등 재무 지표 수집
 * - 전 종목 수집(원버튼 배치 1단계)·단일 종목 수집 — 둘 다 배치와 같은 수집기 경로
 *   ({@link StockFinancialDataCollector#collectStockFinancialDataSimple})
 * - 각 종목별 수집은 독립 트랜잭션으로 처리 (StockFinancialDataCollector)
 *
 * <p>순매수 상위 재수집(23:00·수동·전체삭제 후 재수집)은 2026-09-28 은퇴 — 배치가 이미 쓴 당일 행을
 * 옛 수집기 복사본으로 덮어 시총 0·PEG 삭제를 만들었다({@code NightlyFinancialRecollectRetiredTest}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StockFinancialDataService {

    private final StockFinancialDataRepository stockFinancialDataRepository;
    private final com.myplatform.backend.repository.StockMasterRepository stockMasterRepository;
    private final StockFinancialDataCollector collector;
    private final SseEmitterService sseEmitterService;
    private final StockStatusService stockStatusService;

    /** 무상증자 일정 — 회차를 시작할 때 새로 받는다. 필드 주입(없으면 상장주식수만으로 계산한다). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BonusIssueService bonusIssueService;

    /**
     * 특정 종목 재무 데이터 수동 수집
     */
    public boolean collectSingleStock(String stockCode) {
        // 배치(원버튼 1단계)와 같은 경로 — 예전 완전판은 hts_avls(이미 억원)를 1e8 로 또 나눠 시총 0 을
        // 썼다(2026-09-28 은퇴). 수동 수집이 배치와 다른 값을 쓰면 어느 쪽이 맞는지 다시 갈린다.
        return collector.collectStockFinancialDataSimple(stockCode);
    }

    /**
     * 수집된 재무 데이터 건수 조회
     */
    public long getDataCount() {
        return stockFinancialDataRepository.count();
    }

    // 아래 3개는 수집 상태 화면용 카운트다. 원래 FinancialDataCrawlerService 에 있었는데 그 클래스의 크롤
    // (분기·영업이익률·종목명)이 2026-09-23 전부 은퇴해 카운트만 남았고, 'Crawler' 라는 이름이 거짓이 되어
    // 클래스를 지우고 재무 데이터 서비스로 옮겼다. 쿼리는 그대로(예전 findAll 전체 적재 → COUNT 쿼리 교체분).

    /** 영업이익률이 없는 종목 수 — 이제 KIS 1단계만 채운다(네이버 보충 크롤 은퇴). */
    public long countMissingOperatingMargin() {
        return stockFinancialDataRepository.countMissingOperatingMargin();
    }

    /** 영업이익률이 있는 종목 수. */
    public long countWithOperatingMargin() {
        return stockFinancialDataRepository.countWithOperatingMargin();
    }

    /** 성장률 데이터(epsGrowth 또는 profitGrowth)가 있는 종목 수 — PEG 스크리너용. */
    public long countWithGrowthData() {
        return stockFinancialDataRepository.countWithGrowthData();
    }

    /**
     * 마지막 데이터 업데이트 시간 조회
     */
    public LocalDateTime getLastUpdatedAt() {
        return stockFinancialDataRepository.findLastUpdatedAt().orElse(null);
    }

    /**
     * 데이터 상태 정보 조회 (건수 + 마지막 업데이트 시간)
     */
    public Map<String, Object> getDataStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("count", stockFinancialDataRepository.count());
        status.put("lastUpdatedAt", getLastUpdatedAt());
        return status;
    }

    /**
     * 재무 수집 유니버스 — 기존 수집분 ∪ stock_master 활성 KOSPI/KOSDAQ (AUDIT 2026-08-21 R5).
     *
     * <p><b>왜 합집합인가</b>: 기존은 {@code findAllStockCodes()}(= 이미 재무가 있는 종목)만 돌아
     * <b>자기참조</b>였다. 신규 상장은 영원히 안 들어오고, 테이블이 비면 부트스트랩도 불가능했다.
     * 그렇다고 stock_master 로 <b>교체</b>하면 KRX 동기화가 실패 중일 때(실제로 그런 기간이 있었다)
     * 유니버스가 통째로 쪼그라들어 기존 수집분까지 갱신이 끊긴다.
     *
     * <p>합집합은 그 두 실패 모드를 다 피한다 — 마스터가 비어도 종전과 동일하게 돌고,
     * 마스터가 살아 있으면 신규 상장이 자동으로 들어온다. 어느 쪽도 <b>줄어들지 않는다</b>.
     *
     * <p>마스터 조회 실패는 삼키고 기존 목록으로 진행한다(§4c — 조회 실패를 '종목 없음'으로
     * 만들지 않는다). 대신 어느 쪽에서 몇 건이 왔는지 로그로 남겨 유니버스 축소를 관측 가능하게 한다.
     */
    List<String> resolveCollectionUniverse() {
        List<String> existing = stockFinancialDataRepository.findAllStockCodes();
        // ⚠ 형식이 틀린 코드는 실재 종목일 수 없다 — 유니버스가 자기참조라 한 번 들어온 쓰레기 코드가
        //    매일 재수집되며 영구히 남는다(2026-09-23 실측: stock_code='finance' 가 9/23 유니버스를
        //    2,662 → 2,663 으로 늘렸다. KIS 는 없는 코드에도 200 을 주니 수집기가 또 빈 행을 저장한다).
        //    기준은 StockCodeFormat 단일 출처(6자리 영숫자 — \d{6} 이면 신형 영문 코드가 빠진다).
        //    R5 합집합 불변식은 그대로다: 실제 종목은 한 개도 줄지 않는다.
        java.util.LinkedHashSet<String> union = new java.util.LinkedHashSet<>();
        int dropped = 0;
        for (String code : (existing == null ? List.<String>of() : existing)) {
            if (com.myplatform.backend.util.StockCodeFormat.isValid(code)) union.add(code);
            else dropped++;
        }
        int existingCount = union.size();

        int added = 0;
        try {
            List<String> masterCodes = stockMasterRepository.findActiveEquityCodes();
            if (masterCodes != null) {
                for (String code : masterCodes) {
                    if (!com.myplatform.backend.util.StockCodeFormat.isValid(code)) { dropped++; continue; }
                    if (union.add(code)) added++;
                }
            }
        } catch (Exception e) {
            log.warn("[재무수집] stock_master 유니버스 조회 실패 — 기존 {}종목으로만 진행: {}",
                    existingCount, e.getMessage());
        }

        // 상장폐지 코드는 뺀다(2026-10-07) — 기존 수집분(자기참조)에 오래전 상폐 코드가 남아 매 회차 KIS 를 두 번씩 부르고 시총 0 인
        // 빈 행을 썼다(10/6 운영 63종목 — 이름 칸이 코드인 000010·000090 … + KIND 시드가 지우지 않는 동양생명·현대홈쇼핑). 온전한 KIS
        // 종목마스터에 없을 때만 — 동기화 전·잘린 목록이면 아무것도 빼지 않는다(R5 '줄지 않는다'는 그 경우 그대로). 거래량 정지는
        // 상장 유지라 남긴다.
        int delisted = 0;
        List<String> delistedSample = new java.util.ArrayList<>();
        for (java.util.Iterator<String> it = union.iterator(); it.hasNext(); ) {
            String code = it.next();
            if (stockStatusService.isKnownDelisted(code)) {
                it.remove();
                delisted++;
                if (delistedSample.size() < 10) delistedSample.add(code);
            }
        }

        log.info("[재무수집] 유니버스 {}종목 (기존 {} + 마스터 신규 {}{})",
                union.size(), existingCount, added, delisted > 0 ? " − 상폐 " + delisted : "");
        if (delisted > 0) {
            log.info("[재무수집] KIS 종목마스터에 없는(상폐) {}종목 제외 — 예: {}", delisted, delistedSample);
        }
        if (dropped > 0) {
            // 조용히 거르면 쓰레기 코드가 어디서 오는지 아무도 모른다(§4c 침묵 금지).
            log.warn("[재무수집] 형식이 틀린 종목코드 {}건을 유니버스에서 제외했다 — 재무 테이블/마스터에 잘못된 코드가 있다",
                    dropped);
        }
        return new java.util.ArrayList<>(union);
    }

    /**
     * 전 종목 재무 데이터 수집
     */
    public Map<String, Object> collectAllStocksFinancialData() {
        Map<String, Object> result = new HashMap<>();
        long startTime = System.currentTimeMillis();

        log.info("========== 전 종목 재무 데이터 수집 시작 ==========");

        List<String> allStockCodes = resolveCollectionUniverse();
        int totalCount = allStockCodes.size();
        log.info("수집 대상 종목 수: {}", totalCount);

        if (totalCount == 0) {
            result.put("success", false);
            result.put("message", "수집할 종목이 없습니다. 먼저 기본 재무 데이터를 수집하세요.");
            ScheduledJobRun.markFailed("재무 데이터 수집 — 수집할 종목이 없다");
            return result;
        }

        int successCount = 0;
        int failCount = 0;
        int progressInterval = Math.max(totalCount / 20, 1);
        collector.drainStateSummary();   // 지난 수동 수집이 남긴 집계를 비운다 — 아래 요약은 이번 회차만
        if (bonusIssueService != null) bonusIssueService.refresh();   // 권리락 ~ 신주 상장 사이 종목의 주식 수(2026-12-24)

        for (int i = 0; i < allStockCodes.size(); i++) {
            String stockCode = allStockCodes.get(i);

            try {
                if (i > 0) {
                    Thread.sleep(300);
                }

                // 각 종목 독립 트랜잭션으로 수집
                boolean collected = collector.collectStockFinancialDataSimple(stockCode);
                if (collected) {
                    successCount++;
                } else {
                    failCount++;
                }

                if ((i + 1) % progressInterval == 0 || i == totalCount - 1) {
                    int progress = (int) (((i + 1) * 100.0) / totalCount);
                    log.info("진행률: {}/{} ({}%) - 성공: {}, 실패: {}",
                            i + 1, totalCount, progress, successCount, failCount);

                    // SSE 진행률 전송 (collect-all-in-one 태스크)
                    sseEmitterService.sendProgress("collect-all-in-one", i + 1, totalCount,
                            successCount, failCount, stockCode);
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("수집 중단됨");
                ScheduledJobRun.markFailed("재무 데이터 수집 — " + totalCount + "종목 중 " + i + "종목까지 받고 중단됐다");
                break;
            } catch (Exception e) {
                log.error("종목 {} 수집 실패: {}", stockCode, e.getMessage());
                failCount++;
            }
        }
        // 종목을 '받았다'에는 KIS 재무 호출만 실패한 종목도 든다(직전 값을 이어 쓴다 — CLAUDE.md §4c.64) — 그 장애는 관제실이 말한다
        ScheduledJobRun.markFailedIfMost("재무 데이터 수집", failCount, totalCount);

        long elapsedTime = System.currentTimeMillis() - startTime;
        log.info("========== 전 종목 재무 데이터 수집 완료 ==========");
        log.info("총 {}개 종목 중 성공: {}, 실패: {}, 소요시간: {}초",
                totalCount, successCount, failCount, elapsedTime / 1000);
        // 종목별 줄은 DEBUG 라(2026-10-06) 되풀이되는 데이터 상태는 여기 한 줄로 본다 — 숫자가 갑자기 뛰면 응답이 바뀐 것이다
        log.info("종목별 데이터 상태(이번 회차, 종목 수): {}", collector.drainStateSummary());

        result.put("success", true);
        result.put("total", totalCount);
        result.put("successCount", successCount);
        result.put("failCount", failCount);
        result.put("elapsedSeconds", elapsedTime / 1000);
        result.put("message", String.format("전 종목 수집 완료 (성공: %d, 실패: %d)", successCount, failCount));

        return result;
    }

    /**
     * 특정 종목 목록의 재무 데이터 수집
     */
    public Map<String, Object> collectStocksFinancialData(List<String> stockCodes) {
        Map<String, Object> result = new HashMap<>();
        long startTime = System.currentTimeMillis();

        log.info("지정 종목 재무 데이터 수집 시작: {}개", stockCodes.size());
        collector.drainStateSummary();

        int successCount = 0;
        int failCount = 0;

        for (int i = 0; i < stockCodes.size(); i++) {
            String stockCode = stockCodes.get(i);

            try {
                if (i > 0) {
                    Thread.sleep(300);
                }

                if (collector.collectStockFinancialDataSimple(stockCode)) {
                    successCount++;
                } else {
                    failCount++;
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                failCount++;
            }
        }

        long elapsedTime = System.currentTimeMillis() - startTime;
        log.info("지정 종목 재무 데이터 수집 완료 — 성공 {}, 실패 {} · 종목별 데이터 상태: {}",
                successCount, failCount, collector.drainStateSummary());

        result.put("success", true);
        result.put("total", stockCodes.size());
        result.put("successCount", successCount);
        result.put("failCount", failCount);
        result.put("elapsedSeconds", elapsedTime / 1000);

        return result;
    }
}
