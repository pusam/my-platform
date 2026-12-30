package com.myplatform.backend.service;

import com.myplatform.backend.entity.StockMaster;
import com.myplatform.backend.repository.StockMasterRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 종목명은 거래소 이름이다(2026-12-30).
 *
 * <p>재현: 매일 06:20 시드가 KIND 의 회사명으로 종목명을 덮었다 — 현대차는 '현대자동차', KT 는 '케이티', KT&G 는 '케이티앤지'(운영 45종목).
 * 장 마감 뒤엔 KIS 수급 순위에 든 종목만 거래소 이름으로 돌아와 같은 종목이 하루에도 두 이름을 오갔고, 아침·낮엔 검색창에 '현대차'를
 * 쳐도 현대차증권만 나왔다. 08:30 텔레그램과 주도주 목록엔 '엘에스일렉트릭'으로 나갔다.
 */
class StockMasterExchangeNameTest {

    private final StockMasterRepository repository = mock(StockMasterRepository.class);
    private final StockMasterService service = new StockMasterService(repository, new SimpleMeterRegistry());

    private void stored(Map<String, String> names) {
        List<StockMaster> rows = new ArrayList<>();
        names.forEach((code, name) -> rows.add(StockMaster.builder().stockCode(code).stockName(name).market("KOSPI").build()));
        when(repository.findAll()).thenReturn(rows);
        when(repository.rename(anyString(), anyString())).thenReturn(1);
        service.warmup();
    }

    private static StockMasterService.KrxRow kind(String code, String companyName) {
        return new StockMasterService.KrxRow(code, companyName, "KOSPI", "자동차용 엔진 및 자동차 제조업", null);
    }

    @Test
    @DisplayName("재현: 06:20 시드가 지나가도 종목명은 거래소 이름이고, 회사명은 검색용으로 따로 남는다")
    void dailySeedKeepsTheExchangeName() {
        stored(Map.of("005380", "현대자동차", "033780", "케이티앤지", "005930", "삼성전자"));

        assertThat(service.applyExchangeNames(Map.of("005380", "현대차", "033780", "KT&G", "005930", "삼성전자"))).isEqualTo(2);
        assertThat(service.getName("005380")).isEqualTo("현대차");
        assertThat(service.getName("033780")).isEqualTo("KT&G");
        verify(repository, never()).rename("005930", "삼성전자");   // 같은 이름은 다시 쓰지 않는다

        assertThat(service.upsertBatchFromKrx(List.of(kind("005380", "현대자동차")))).isEqualTo(1);

        assertThat(service.getName("005380")).isEqualTo("현대차");
        verify(repository).upsert("005380", "현대차", "현대자동차", "KOSPI", "자동차용 엔진 및 자동차 제조업", null, "KRX");
    }

    @Test
    @DisplayName("거래소 이름을 아직 못 받았거나 그 파일에 없는 종목은 회사명을 쓴다")
    void companyNameUntilTheExchangeNameArrives() {
        stored(Map.of("005930", "삼성전자"));
        service.upsertBatchFromKrx(List.of(kind("005380", "현대자동차")));
        assertThat(service.getName("005380")).isEqualTo("현대자동차");

        service.applyExchangeNames(Map.of("005930", "삼성전자"));
        service.upsertBatchFromKrx(List.of(kind("0091L0", "엔키화이트햇")));
        assertThat(service.getName("0091L0")).isEqualTo("엔키화이트햇");
    }

    @Test
    @DisplayName("손으로 넣은 이름과 종목표에 없는 코드(ETF·ELW)는 건드리지 않는다")
    void manualRowsAndUnknownCodesStay() {
        stored(Map.of("005380", "내가 적은 이름"));
        when(repository.rename("005380", "현대차")).thenReturn(0);   // source=MANUAL

        assertThat(service.applyExchangeNames(Map.of("005380", "현대차", "069500", "KODEX 200"))).isZero();

        assertThat(service.getName("005380")).isEqualTo("내가 적은 이름");
        assertThat(service.getName("069500")).isNull();
        verify(repository, never()).rename("069500", "KODEX 200");
        verify(repository, never()).upsertNameOnly(any(), any(), any());
    }

    @Test
    @DisplayName("한꺼번에 너무 많은 이름이 바뀌면 파일 형식이 바뀐 것이다 — 하나도 쓰지 않는다")
    void brokenFileIsNotApplied() {
        Map<String, String> now = new HashMap<>();
        Map<String, String> broken = new HashMap<>();
        for (int i = 0; i <= StockMasterService.MAX_RENAMES; i++) {
            String code = String.format("%06d", 1_000 + i);
            now.put(code, "회사" + i);
            broken.put(code, "KR7" + i);
        }
        stored(now);

        assertThat(service.applyExchangeNames(broken)).isZero();
        service.upsertBatchFromKrx(List.of(kind("001000", "회사0")));

        assertThat(service.getName("001000")).isEqualTo("회사0");
        verify(repository, never()).rename(anyString(), anyString());
    }
}
