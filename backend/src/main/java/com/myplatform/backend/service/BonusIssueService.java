package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 무상증자 일정 보관(2026-12-24) — 권리락 ~ 신주 상장 사이의 종목에서 EPS·BPS 의 분모에 더할 주식 수를 준다. 규칙은 {@link BonusIssues}.
 *
 * <p>KIS 예탁원정보(무상증자일정)는 종목코드를 비우면 전 종목을 한 번에 준다. 재무 수집 회차가 시작할 때와 부팅 때 받아 메모리에 둔다
 * (하루 두 번·회차당 6~7호출). 실패하면 직전에 받은 일정을 그대로 쓴다 — 일정은 권리락 몇 주 전에 나와 하루 이틀 낡아도 거의 같다.
 * 한 번도 못 받았으면 {@link #isLoaded()} 가 false 고, 그 회차의 요약 줄이 '일정 미수신'을 말한다.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BonusIssueService {

    /** 기준일 조회 범위 — 뒤로는 권리락 ~ 상장이 가장 길었던 29일에 여유를, 앞으로는 기준일이 권리락 다음 영업일(연휴면 더 뒤)인 것을 덮는다. */
    static final int LOOKBACK_DAYS = 75;
    static final int LOOKAHEAD_DAYS = 14;
    /** 한 번에 묻는 기간(일). 한 응답은 100행까지고 다음 쪽 표시가 오지 않는다는 공개 실측이 있어 짧게 나눈다(가장 많은 달이 62행). */
    static final int WINDOW_DAYS = 15;
    static final int PAGE_CAP = 100;
    private static final int ATTEMPTS = 2;

    private final KoreaInvestmentService koreaInvestmentService;
    private final Clock clock;

    private volatile List<BonusIssues.Event> events = List.of();
    private volatile boolean loaded = false;

    /** 일정을 한 번이라도 받았는가 — 아니면 {@link #pendingShares} 의 0 은 '없다'가 아니라 '모른다'다. */
    public boolean isLoaded() {
        return loaded;
    }

    /** 그날 권리락은 지났는데 아직 상장되지 않은 무상신주 수({@link BonusIssues#pendingShares}). */
    public long pendingShares(String stockCode, LocalDate asOf, long listedShares) {
        return BonusIssues.pendingShares(events, stockCode, asOf, listedShares);
    }

    /** 오늘 신주 상장을 기다리는 종목코드(비상장 회사도 섞여 있다 — 쓰는 쪽이 우리 종목인지 가린다). */
    public List<String> codesAwaitingListing() {
        return BonusIssues.codesAwaitingListing(events, LocalDate.now(clock));
    }

    /** 일정을 새로 받는다 — 한 구간이라도 실패하면 직전 일정을 그대로 두고 false. */
    public synchronized boolean refresh() {
        LocalDate today = LocalDate.now(clock);
        LocalDate end = today.plusDays(LOOKAHEAD_DAYS);
        List<JsonNode> rows = new ArrayList<>();
        for (LocalDate from = today.minusDays(LOOKBACK_DAYS); !from.isAfter(end); from = from.plusDays(WINDOW_DAYS)) {
            LocalDate to = from.plusDays(WINDOW_DAYS - 1L).isAfter(end) ? end : from.plusDays(WINDOW_DAYS - 1L);
            KoreaInvestmentService.KisPage page = fetch(from, to);
            if (page == null) {
                log.warn("[무상증자] 일정 조회 실패({} ~ {}) — {}", from, to, loaded
                        ? "직전에 받은 일정 " + events.size() + "건을 그대로 쓴다"
                        : "아직 받은 일정이 없다. 권리락 뒤 신주 상장 전 종목의 PER·PBR 이 실제보다 낮게 나온다");
                return false;
            }
            JsonNode output = page.body().path("output1");
            output.forEach(rows::add);
            if (output.size() >= PAGE_CAP || "M".equals(page.trCont()) || "F".equals(page.trCont())) {
                log.warn("[무상증자] {} ~ {} 일정이 {}건이고 더 있을 수 있다(tr_cont={}) — 조회 구간을 더 나눌 것", from, to, output.size(), page.trCont());
            }
        }
        BonusIssues.Parsed parsed = BonusIssues.parse(rows);
        if (parsed.implausible() > 0) {
            log.warn("[무상증자] 신주 수가 배정율과 맞지 않는 줄 {}건을 뺐다 — 응답 칸의 뜻이 바뀌었는지 볼 것", parsed.implausible());
        }
        events = parsed.events();
        loaded = true;
        log.info("[무상증자] 일정 {}줄 → {}건(칸이 빈 줄 {} 제외) · 신주 상장을 기다리는 종목코드 {}", rows.size(), events.size(),
                parsed.incomplete(), codesAwaitingListing());
        return true;
    }

    /** 정상 응답만 — 실패(토큰·HTTP·rt_cd≠0)는 한 번 더 부르고 그래도 안 되면 null. 빈 목록은 '일정 없음'이라 실패가 아니다. */
    private KoreaInvestmentService.KisPage fetch(LocalDate from, LocalDate to) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            KoreaInvestmentService.KisPage page = koreaInvestmentService.getBonusIssuePage(from, to);
            if (page != null && page.body() != null && "0".equals(page.body().path("rt_cd").asText())
                    && page.body().path("output1").isArray()) {
                return page;
            }
            if (page != null && page.body() != null) {
                log.warn("[무상증자] KIS 응답 오류({} ~ {}): rt_cd={} msg={}", from, to,
                        page.body().path("rt_cd").asText(), page.body().path("msg1").asText().trim());
            }
        }
        return null;
    }
}
