package com.myplatform.backend.service;

import java.util.List;

/**
 * 화면에 보이는데 외국인·기관 일별 수급은 받지 않던 종목을 내어 주는 곳(2026-12-28).
 *
 * <p>확정치는 추천 후보와 최근 순위에 든 종목만 받아서, 저평가 목록 83종목 중 56종목·주도주 297종목 중 49종목은 수급이 통째로 비어 있었다.
 * {@link InvestorFinalDataService} 가 순위를 만든 <b>뒤에</b> 이 종목들을 더 받는다 — 표시 전용이고 순위(추천의 수급 축)에는 넣지 않는다.
 */
public interface SupplyDisplaySource {

    /** 로그에 쓰는 이름. */
    String supplySourceName();

    /** 종목코드 — 순서·중복·이미 받은 종목은 부르는 쪽이 정리한다. */
    List<String> supplyDisplayCodes();
}
