package com.myplatform.backend.service;

import com.myplatform.backend.dto.PaperTradingDto.*;
import com.myplatform.backend.util.OrderSession;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * 매매 서비스 공통 인터페이스
 * - VirtualTradeService (모의투자)
 * - RealTradeService (실전투자)
 */
public interface TradeService {

    /**
     * 매도 세율 — 2026-01-01 부터 0.20%: 코스피 = 증권거래세 0.05% + 농어촌특별세 0.15%, 코스닥 = 증권거래세 0.20%
     * (증권거래세법 시행령 제5조, 2025-12-31 개정). <b>단일 출처</b>: REAL·VIRTUAL·백테스트가 이 값을 쓴다.
     * 실제 현금은 KIS 가 실세율로 부과하므로 이 값은 기록/집계 정확도용이다.
     *
     * <p>⚠ 시행령이 해마다 1월 1일에 바꿀 수 있다(2023년 0.20 → 2024년 0.18 → 2025년 0.15 → 2026년 0.20). 2025년 값이 2026-12-24 까지
     * 남아 모의매매·백테스트·게이트가 건마다 0.05%p 후했다 — 휴장일 달력을 갱신할 때 같이 확인할 것. 바꾸면
     * {@code TrustGateRules.ROUND_TRIP_COST_PCT} 도 같이(시험이 둘을 묶는다).
     */
    BigDecimal SELL_TAX_RATE = new BigDecimal("0.0020");

    /**
     * 매수 처리
     * @param stockCode 종목코드
     * @param price 매수가격 (시장가일 경우 현재가)
     * @param quantity 매수수량
     * @param reason 매수사유 (AUTO_BUY, MANUAL 등)
     * @return 거래내역 DTO
     */
    TradeHistoryDto buy(String stockCode, BigDecimal price, Integer quantity, String reason);

    /**
     * 매수 처리 (종목명 포함)
     * @param stockCode 종목코드
     * @param stockName 종목명
     * @param price 매수가격 (시장가일 경우 현재가)
     * @param quantity 매수수량
     * @param reason 매수사유 (AUTO_BUY, MANUAL 등)
     * @return 거래내역 DTO
     */
    default TradeHistoryDto buy(String stockCode, String stockName, BigDecimal price, Integer quantity, String reason) {
        return buy(stockCode, price, quantity, reason);
    }

    /**
     * 매도 처리
     * @param stockCode 종목코드
     * @param price 매도가격 (시장가일 경우 현재가)
     * @param quantity 매도수량
     * @param reason 매도사유 (STOP_LOSS, TAKE_PROFIT, TIME_CUT, MANUAL 등)
     * @return 거래내역 DTO
     */
    TradeHistoryDto sell(String stockCode, BigDecimal price, Integer quantity, String reason);

    /**
     * 매도 처리 (주문 세션 지정 — NXT/연장장 방어 청산용, 2026-09-14 대비).
     * <b>기본 구현은 세션을 무시하고 REGULAR 로 위임</b> — VirtualTradeService(KIS 미경유) 및
     * 세션 미구분 호출부의 현행 동작 보존. RealTradeService 만 override 해 KIS 주문에 세션을 전달한다.
     * @param session {@link OrderSession#REGULAR}(현행) 또는 {@link OrderSession#NXT_EXTENDED}(NXT 방어청산)
     */
    default TradeHistoryDto sell(String stockCode, BigDecimal price, Integer quantity, String reason, OrderSession session) {
        return sell(stockCode, price, quantity, reason);
    }

    /**
     * 계좌 요약 조회
     * @return 계좌 요약 정보
     */
    AccountSummaryDto getAccountSummary();

    /**
     * 포트폴리오 조회
     * @return 보유종목 목록
     */
    List<PortfolioItemDto> getPortfolio();

    /**
     * 포트폴리오 조회 — <b>조회 실패와 "보유 없음"을 구분</b>한다(2026-08-05 봇 감사).
     *
     * <p><b>왜 필요한가</b>: {@link #getPortfolio()} 는 KIS 잔고 조회가 실패해도 <b>빈 목록</b>을 준다.
     * 봇 매도·청산 경로가 이를 "보유 없음"으로 해석해 <b>실제로 보유 중인 포지션을 메모리·DB에서 삭제</b>했고,
     * 그 포지션은 손절·익절·타임컷·강제청산 대상에서 전부 빠져 무기한 방치됐다(§4c 결측을 실값으로 위장).
     *
     * <p>매매 판단(특히 <b>포지션 삭제</b>)을 하는 코드는 반드시 이 메서드를 쓸 것.
     * 단순 조회·표시는 {@link #getPortfolio()} 로 충분하다.
     *
     * @return 조회 성공 시 보유목록(빈 목록 = 진짜 보유 없음), <b>조회 실패 시 {@link Optional#empty()}</b>
     */
    default Optional<List<PortfolioItemDto>> tryGetPortfolio() {
        // 기본 구현(VIRTUAL 등 로컬 DB 기반) — 실패 개념이 없으므로 항상 성공으로 본다.
        return Optional.of(getPortfolio());
    }

    /**
     * 포트폴리오 현재가 업데이트
     */
    void updatePortfolioPrices();

    /**
     * 매매 모드 반환
     * @return VIRTUAL 또는 REAL
     */
    String getTradeMode();
}
