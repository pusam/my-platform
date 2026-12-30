<template>
  <div class="v2-dashboard">
    <GlobalNav />
    <div class="v2-content">
      <!-- 헤더 (4탭: 개요/분석/뉴스/매매) -->
      <DashboardHeader
        :activeTab="activeGnbTab"
        @open-search="showSearch = true"
        @tab-change="activeGnbTab = $event"
      />

      <!-- 데이터 갱신 상태 — 60초마다 다시 읽는 화면(시장 탭·발굴 종합판단)에서만. 백테스트는 다시 읽는 게 없다(2026-10-07) -->
      <div class="freshness-bar" v-if="showFreshness">
        <DataFreshness
          :lastUpdated="lastUpdated"
          :isRefreshing="isRefreshing"
          :nextRefreshIn="nextRefreshIn"
          @refresh="manualRefresh"
        />
      </div>

      <!-- ═══ 오늘 탭 (P-IA 3단계): 아침에 이 한 장만 보면 되는 '오늘의 결론' 홈 ═══ -->
      <div v-if="activeGnbTab === 'today'" class="tab-panel">
        <TodayBriefingTab
          ref="todayBriefing"
          :marketData="marketData"
          @open-stock="goToStock"
          @navigate="activeGnbTab = $event"
        >
          <!-- 시간대 신호(장전/장후) + 실시간 수급(장중) — 발굴에서 이동(2026-07-01). 슬롯=hub scope라 데이터·CSS 그대로. -->
          <template #phase-signals>
            <div class="today-signals section-card" v-if="currentPhaseKey !== 'during'">
              <div class="section-title-row">
                <h2><span class="section-icon">{{ marketPhase.icon }}</span> {{ marketPhase.title }}</h2>
                <span class="phase-badge" :class="marketPhase.class">{{ marketPhase.label }}</span>
              </div>
              <div v-if="phaseLoading" class="signal-skeleton">
                <div class="skel-row" v-for="i in 4" :key="i"><div class="skel-bar"></div></div>
              </div>
              <div v-else-if="phaseSignals.length" class="signal-list">
                <div v-for="(sig, i) in phaseSignals" :key="'sig-' + i" class="signal-card" :class="sig.type"
                     :role="sig.stockCode ? 'button' : null" :tabindex="sig.stockCode ? 0 : null"
                     @click="sig.stockCode && goToStock(sig.stockCode)"
                     @keydown.enter.self="sig.stockCode && goToStock(sig.stockCode)"
                     @keydown.space.self.prevent="sig.stockCode && goToStock(sig.stockCode)">
                  <div class="sig-badge">{{ sig.badge }}</div>
                  <div class="sig-info">
                    <span class="sig-name">{{ sig.stockName }}</span>
                    <span class="sig-reason">{{ sig.reason }}</span>
                  </div>
                  <div class="sig-right" v-if="sig.changeRate != null">
                    <span :class="signClass(sig.changeRate)">
                      {{ signedPercentOrDash(sig.changeRate) }}
                    </span>
                  </div>
                </div>
              </div>
              <div v-else class="empty-signal">{{ phaseEmptyText }}</div>
            </div>
            <SectionLiveSurge v-if="currentPhaseKey === 'during'" :active="currentPhaseKey === 'during'" :preview-count="6" />
          </template>
          <!-- 관심종목(접힘 기본) — 시간대 무관 상시 노출(목표가 편집은 장중에도 필요). 구 발굴 탭의 'pre' 게이트 잔재 제거 -->
          <template #watchlist>
            <div class="watchlist-summary section-card" v-if="watchlistItems.length">
              <div class="section-title-row">
                <h2><span class="section-icon">⭐</span> 관심종목 {{ watchlistItems.length }}</h2>
                <button class="more-link" :aria-expanded="watchlistExpanded ? 'true' : 'false'" @click="watchlistExpanded = !watchlistExpanded">
                  {{ watchlistExpanded ? '접기' : '펼치기' }}
                </button>
              </div>
              <div class="wl-list" v-if="watchlistExpanded">
                <!-- 행 클릭은 마우스 편의, 키보드는 종목명 버튼으로(2026-10-01) — 행 안에 목표가 입력·버튼이 있어 행을
                     버튼으로 두면 '버튼 안의 버튼'이 되고, 입력칸 Enter(저장)가 행의 Enter 로 번져 종목 화면으로 넘어갔다 -->
                <div v-for="item in watchlistItems.slice(0, 5)" :key="'wl-' + item.id" class="wl-row"
                     @click="goToStock(item.stockCode)">
                  <span class="wl-risk" v-if="watchlistRisks[item.stockCode]"
                        :class="watchlistRisks[item.stockCode].riskLevel === 'DANGER' ? 'danger' : 'warning'">
                    {{ watchlistRisks[item.stockCode].riskLevel === 'DANGER' ? '🔴' : '🟡' }}
                  </span>
                  <button type="button" class="wl-name wl-open" @click.stop="goToStock(item.stockCode)">{{ item.stockName }}</button>
                  <span class="wl-price" v-if="item.currentPrice">{{ Number(item.currentPrice).toLocaleString() }}</span>
                  <span class="wl-change" v-if="item.changeRate != null"
                        :class="signClass(item.changeRate)">
                    {{ signedPercentOrDash(item.changeRate) }}
                  </span>
                  <!-- 목표 매수가 알림(선택) — 현재가가 목표가 '이하' 도달 시 텔레그램(기존 checkWatchlistAlerts 파이프). @click.stop=행 이동 방지 -->
                  <span class="wl-target" @click.stop>
                    <template v-if="editingWatchId === item.id">
                      <input class="wl-target-input" type="number" inputmode="numeric" v-model="editingTargetInput"
                             placeholder="목표가" @keyup.enter="saveTarget(item)" @keyup.esc="cancelEditTarget" />
                      <button class="wl-target-btn save" @click="saveTarget(item)">저장</button>
                      <button class="wl-target-btn cancel" @click="cancelEditTarget">✕</button>
                    </template>
                    <button v-else class="wl-target-btn set" :class="{ 'has-target': item.targetPrice != null }"
                            @click="startEditTarget(item)">
                      🎯 {{ item.targetPrice != null ? Number(item.targetPrice).toLocaleString() + ' 이하' : '목표가' }}
                    </button>
                  </span>
                </div>
              </div>
            </div>
          </template>
        </TodayBriefingTab>
      </div>

      <!-- ═══ 라이브 패널: 시장 + 발굴 공유 (블록별 탭 게이팅, 소스 순서가 탭별 표시 순서) ═══ -->
      <div v-if="isLiveTab" class="tab-panel" :class="phaseBanner.cls">

        <!-- 시각대 강조 배너 (P-IA): 위젯 교체 X, 같은 탭 내 강조 전환 -->
        <div class="phase-strip" :class="phaseBanner.cls">
          <span class="phase-strip-icon">{{ phaseBanner.icon }}</span>
          <span class="phase-strip-label">{{ phaseBanner.label }}</span>
          <span class="phase-strip-hint">{{ phaseBanner.hint }}</span>
        </div>

        <!-- ① 시장 상태 바 → 시장 탭 -->
        <template v-if="activeGnbTab === 'market'">
        <div id="briefing-section-market" class="market-status-bar" v-if="marketData">
          <div class="msb-item" :class="getChangeClass(marketData.kospiChangeRate)">
            <span class="msb-label">KOSPI</span>
            <span class="msb-value">{{ formatChange(marketData.kospiChangeRate) }}%</span>
          </div>
          <div class="msb-divider"></div>
          <div class="msb-item" :class="getChangeClass(marketData.kosdaqChangeRate)">
            <span class="msb-label">KOSDAQ</span>
            <span class="msb-value">{{ formatChange(marketData.kosdaqChangeRate) }}%</span>
          </div>
          <!-- 지수가 지난 거래일 세션 값이면(장 전·휴장일) 그 날짜 — 오늘 등락처럼 보이지 않게(2026-10-19) -->
          <span v-if="indexBasisLabel" class="msb-basis">{{ indexBasisLabel }}</span>
          <div class="msb-divider"></div>
          <div class="msb-item">
            <span class="msb-label">ADR</span>
            <span class="msb-value">{{ marketData.adr != null ? marketData.adr : (marketData.combinedAdr || '-') }}</span>
          </div>
          <div class="msb-divider" v-if="globalData?.nasdaqFutures"></div>
          <!-- NQ=F(나스닥100 선물) 실시간 — '오늘' 탭의 간밤 나스닥(현물 지수 ^NDX, 직전 미국 세션)과 다른 값이라 이름을 나눈다(2026-10-07) -->
          <div class="msb-item" v-if="globalData?.nasdaqFutures" :class="getChangeClass(globalData.nasdaqFutures.changeRate)">
            <span class="msb-label" title="나스닥100 선물(NQ=F) 실시간 — 간밤 미국장의 나스닥(현물 지수)과 다르다">나스닥 선물</span>
            <span class="msb-value">{{ formatChange(globalData.nasdaqFutures.changeRate) }}%</span>
          </div>
        </div>
        <div v-else class="market-status-bar skeleton"><span>시장 데이터 로딩 중...</span></div>
        </template>

        <!-- ② 종합 추천(모멘텀) TOP10 은 '오늘' 탭으로 일원화 — 발굴 탭은 저평가/소외주 전용 (P-IA: 오늘=모멘텀, 발굴=저평가).
             모멘텀 점수(getTop5)는 오늘 탭(TodayBriefingTab)이 단독 노출. 발굴에서 중복 제거(2026-06). -->

        <!-- 섹터 상대강도 '덜 빠지는 섹터' 상시 배지 — 발굴 유니버스 필터(차트기법, 검증 전 베타).
             타이밍 신호는 '오늘' 탭으로 이동, 발굴엔 섹터강도만 남김. -->
        <div v-if="activeGnbTab === 'discover' && sectorStrength.length" class="sector-strength-row">
          <span class="sector-strength-label">덜 빠지는 섹터 <small>(베타)</small></span>
          <span v-for="s in sectorStrength.slice(0, 5)" :key="'ss-' + s.sector"
                class="sector-strength-badge"
                :class="s.rel_strength >= 0 ? 'positive' : 'negative'">
            {{ s.sector }} <b>{{ s.rel_strength >= 0 ? '+' : '' }}{{ s.rel_strength }}%p</b>
          </span>
        </div>
        <!-- 분석서버(python) 미가용 — '데이터 없음'과 구분 명시 -->
        <div v-else-if="activeGnbTab === 'discover' && !sectorStrengthAvailable" class="sector-strength-row">
          <span class="sector-strength-label">⚠ 섹터강도(베타) 분석서버 일시 미가용</span>
        </div>

        <!-- 발굴 첫 화면 = 목록(💎저평가 · 👑주도주)(2026-11-19, 사용자 "원하는 건 저평가 종목·국내 주도주"). 종합판단·백테스트는 아래 줄 그대로.
             나머지 목록 4트랙/기타 심화는 숨김(코드 보존). -->
        <div class="discover-nav" v-if="activeGnbTab === 'discover'">
          <!-- 목록 트랙 — 💎저평가·👑주도주. 나머지 4트랙은 숨김(종합판단 union 에 이미 포함). -->
          <div class="sub-tabs" v-if="discoverListVisible && shownDiscoverListTabs.length">
            <span class="sub-group-label">목록</span>
            <button v-for="st in shownDiscoverListTabs" :key="st.key"
              :class="['sub-tab-btn', { active: discoverGroup === 'list' && discoverListTab === st.key }]"
              @click="selectDiscoverList(st.key)">
              {{ st.label }}
            </button>
          </div>
          <div class="sub-tabs">
            <button v-for="st in discoverSubTabs" :key="st.key"
              :class="['sub-tab-btn', { active: discoverGroup === 'deep' && discoverSubTab === st.key }]"
              @click="selectDiscoverDeep(st.key)">
              {{ st.label }}
            </button>
          </div>
        </div>

        <!-- ②-a 저평가 TOP 10 (아직 안 오른 가치주) -->
        <div id="briefing-section-value" class="top-rec section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'value'">
          <div class="section-title-row">
            <h2><span class="section-icon">💎</span> 저평가 TOP {{ valueTop10.length > 0 ? valueTop10.length : 10 }}</h2>
            <span v-if="valueTopDataTime" class="rec-data-time">{{ valueTopDataTime }}</span>
          </div>
          <!-- 무엇을 재는지·무엇이 아닌지(2026-10-07) — 규칙 점수이고 성과는 아직 재 본 적이 없다 -->
          <p class="value-basis">{{ VALUE_LIST_BASIS }}</p>
          <!-- 시가총액 크기 선택(2026-11-19) — 전체 목록은 상위가 거의 작은 회사라 큰 회사만 따로 본다. 점수·순서 규칙은 같고 대상만 줄인다 -->
          <div class="value-size-chips" role="group" aria-label="시가총액 크기">
            <button v-for="c in VALUE_SIZE_CHOICES" :key="'vsz-' + c.minCapEok" type="button"
                    :class="['value-size-chip', { active: valueMinCapEok === c.minCapEok }]"
                    :aria-pressed="valueMinCapEok === c.minCapEok ? 'true' : 'false'"
                    @click="selectValueSize(c.minCapEok)">{{ c.label }}</button>
            <!-- 거래되는 종목만(2026-12-28) — 전체 목록 상위는 하루 5억 원도 거래되지 않는 종목이 대부분이다. 점수·순서는 같고 대상만 줄인다 -->
            <button v-if="showValueTradable" type="button"
                    :class="['value-size-chip', 'value-tradable-chip', { active: valueTradableOnly }]"
                    :aria-pressed="valueTradableOnly ? 'true' : 'false'"
                    @click="toggleValueTradable">{{ valueTradableOnly ? '✓ ' : '' }}거래되는 종목만</button>
          </div>
          <p v-if="valueTradedNote" class="value-basis value-warn">{{ valueTradedNote }}</p>
          <!-- 이 목록의 지난 성적(2026-12-28) — 사실만, 판정하지 않는다 -->
          <ListPerformanceLine :performance="valuePerformance" :peer-label="valuePeerLabel" :unmeasured="valuePerformanceUnmeasured"
                               :alternative="valuePerformanceAlternative"
                               note="지금의 순위 규칙을 그날 자료에 적용해 뽑았고, 위험 공시 감점은 넣지 못했습니다." />
          <div v-if="valueTopLoading" class="signal-skeleton">
            <div class="skel-row" v-for="i in 3" :key="'val-sk-'+i"><div class="skel-bar"></div></div>
          </div>
          <div v-else-if="valueTop10.length" class="rec-list">
            <div v-for="(rec, i) in valueTop10" :key="'val-' + i" class="rec-card" role="button" tabindex="0"
                 @click="goToStock(rec.stockCode)" @keydown.enter.self="goToStock(rec.stockCode)" @keydown.space.self.prevent="goToStock(rec.stockCode)">
              <span class="rec-rank">#{{ i + 1 }}</span>
              <div class="rec-info">
                <span class="rec-name">{{ rec.stockName }}</span>
                <!-- 순서를 정한 PER·PBR(2026-11-10) — 상위가 전부 만점이라 순서는 이 값으로 정해진다 -->
                <span v-if="valueMultiplesLine(rec, valueDividend)" class="rec-multiples">{{ valueMultiplesLine(rec, valueDividend) }}</span>
                <!-- 다음 배당(2026-12-29) — 금액이 정해졌고 아직 살 수 있을 때만. 얼마를 언제까지 사야 받는지 -->
                <span v-if="dividendDeadlineLine(valueDividend?.upcoming?.[rec.stockCode])" class="rec-multiples rec-dividend">{{ dividendDeadlineLine(valueDividend.upcoming[rec.stockCode]) }}</span>
                <!-- 최근 분기 이익(2026-12-28) — PER 은 지난 네 분기 이익이라 방금 적자로 돌아선 회사도 싸 보인다 -->
                <QuarterResultLine class="rec-multiples" :stock-code="rec.stockCode" :quarters="valueQuarter" />
                <!-- 하루 평균 거래대금(2026-12-28) — 하한(5억)이 안 되면 경고색. 폰에서도 보인다 -->
                <span v-if="valueTradedLine(rec, valueTraded)" class="rec-multiples"
                      :class="{ 'rec-traded-thin': valueTradedLine(rec, valueTraded).thin }">{{ valueTradedLine(rec, valueTraded).text }}</span>
                <!-- 외국인+기관 20거래일 순매수(2026-12-28) — 표시 전용. 표에 없는 종목은 줄을 만들지 않는다 -->
                <span v-if="valueNetLine(rec, valueNetBuy)" class="rec-multiples">{{ valueNetLine(rec, valueNetBuy).label }}
                  <b class="rec-net" :class="valueNetLine(rec, valueNetBuy).sign">{{ valueNetLine(rec, valueNetBuy).amount }}</b></span>
                <div class="rec-tags">
                  <span v-for="(tag, ti) in cardTags(rec.tags, 4)" :key="'vt-' + i + '-' + ti" class="rec-tag" :class="{ 'rec-tag-warn': isWarnTag(tag) }">{{ tag }}</span>
                </div>
              </div>
              <div class="rec-score-area">
                <div class="rec-score-head">
                  <span class="rec-score-num">{{ rec.totalScore }}</span>
                  <span class="rec-score-basis">/100</span>
                </div>
                <!-- 항목별 점수 분해 (PBR/ROE/부채/흑자) -->
                <div class="rec-detail-bars">
                  <div v-for="item in getValueScoreBreakdown(rec)" :key="item.key" class="rec-detail-row" :title="item.tooltip">
                    <span class="rec-detail-label">{{ item.label }}</span>
                    <div class="rec-detail-track">
                      <div class="rec-detail-fill" :style="{ width: (item.score / item.max * 100) + '%', background: item.color }"></div>
                    </div>
                    <span class="rec-detail-score" :style="{ color: item.score >= item.max * 0.7 ? item.color : 'rgba(255,255,255,0.4)' }">{{ item.score }}/{{ item.max }}</span>
                  </div>
                </div>
                <div class="rec-price-area">
                  <!-- 장이 열린 동안엔 지금 시세와 시각, 아니면 재무 수집 때의 주가를 언제 것인지와 함께(2026-12-30) -->
                  <template v-for="p in [valueCardPrice(rec)]" :key="rec.stockCode">
                    <span v-if="p.price" class="rec-current-price">{{ Number(p.price).toLocaleString('ko-KR') }}원</span>
                    <span class="rec-price-now">
                      <span v-if="p.change != null" class="rec-change" :class="signClass(p.change)">{{ signedPercentOrDash(p.change) }}</span>
                      <span v-if="p.basis" class="rec-price-basis">{{ p.basis }}</span>
                    </span>
                  </template>
                  <!-- 20·60거래일 등락(2026-12-30) — 싼 목록에서도 이미 크게 오른 종목은 그렇게 보이게 -->
                  <span v-for="m in valueMoves(rec)" :key="m.label" class="rec-price-basis rec-move">{{ m.label }}
                    <b class="rec-net" :class="m.sign">{{ m.text }}</b></span>
                </div>
              </div>
            </div>
          </div>
          <!-- 조회 실패를 '수집 중'으로 보이지 않는다(§4c) -->
          <div v-else-if="valueTopUnavailable" class="empty-signal">저평가 목록을 불러오지 못했습니다<br><small>잠시 뒤 다시 열어 주세요</small></div>
          <!-- 거래되는 종목만 골랐는데 비면 — 아직 못 쟀는지, 그런 종목이 없는지 가른다 -->
          <div v-else-if="valueTradableEmpty" class="empty-signal">{{ valueTradableEmpty }}<br><small>'거래되는 종목만'을 다시 누르면 전체를 봅니다</small></div>
          <!-- 크기를 고른 목록이 비면 '수집 중'이 아니다 — 그 크기에 점수를 받은 종목이 없는 것 -->
          <div v-else-if="valueMinCapEok > 0" class="empty-signal">이 크기에서 점수를 받은 종목이 없습니다<br><small>'전체'를 눌러 보세요</small></div>
          <div v-else class="empty-signal">저평가 종목 데이터 수집 중<br><small>PBR·ROE·부채비율 기반 가치주만 산정 (분기 단위 갱신)</small></div>
          <!-- 나머지 규칙·정의는 목록 아래(2026-12-28) — 위에 다 적으니 폰 첫 화면에 종목이 하나도 안 보였다 -->
          <p v-if="!valueTopLoading && valueTop10.length" class="value-basis value-foot">{{ valueListFoot }}</p>
        </div>

        <!-- ②-a2 주도주 TOP 20 (시가총액 1조 이상, 20거래일 평균 거래대금 순 — 표시 전용) -->
        <SectionLeaders v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'leaders'"
                        ref="leaders" :trading="currentPhaseKey === 'during'" @open-stock="goToStock" />

        <!-- ②-b 성장주 TOP 10 (발굴 탭 — 빠르게 크는 종목, 저평가와 짝) -->
        <div id="briefing-section-growth" class="top-rec section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'growth'">
          <div class="section-title-row">
            <h2><span class="section-icon">🚀</span> 성장주 TOP {{ growthTop10.length > 0 ? growthTop10.length : 10 }}</h2>
            <span v-if="growthTopDataTime" class="rec-data-time">{{ growthTopDataTime }}</span>
          </div>
          <div v-if="growthTopLoading" class="signal-skeleton">
            <div class="skel-row" v-for="i in 3" :key="'grw-sk-'+i"><div class="skel-bar"></div></div>
          </div>
          <div v-else-if="growthTop10.length" class="rec-list">
            <div v-for="(rec, i) in growthTop10" :key="'grw-' + i" class="rec-card" role="button" tabindex="0"
                 @click="goToStock(rec.stockCode)" @keydown.enter.self="goToStock(rec.stockCode)" @keydown.space.self.prevent="goToStock(rec.stockCode)">
              <span class="rec-rank">#{{ i + 1 }}</span>
              <div class="rec-info">
                <span class="rec-name">{{ rec.stockName }}</span>
                <div class="rec-tags">
                  <span v-for="(tag, ti) in cardTags(rec.tags, 4)" :key="'gt-' + i + '-' + ti" class="rec-tag" :class="{ 'rec-tag-warn': isWarnTag(tag) }">{{ tag }}</span>
                </div>
              </div>
              <div class="rec-score-area">
                <div class="rec-score-head">
                  <span class="rec-score-num">{{ rec.totalScore }}</span>
                  <span class="rec-score-basis">/100</span>
                </div>
                <!-- 항목별 점수 분해 (매출성장/이익성장/PEG) -->
                <div class="rec-detail-bars">
                  <div v-for="item in getGrowthScoreBreakdown(rec)" :key="item.key" class="rec-detail-row" :title="item.tooltip">
                    <span class="rec-detail-label">{{ item.label }}</span>
                    <div class="rec-detail-track">
                      <div class="rec-detail-fill" :style="{ width: (item.score / item.max * 100) + '%', background: item.color }"></div>
                    </div>
                    <span class="rec-detail-score" :style="{ color: item.score >= item.max * 0.7 ? item.color : 'rgba(255,255,255,0.4)' }">{{ item.score }}/{{ item.max }}</span>
                  </div>
                </div>
                <div class="rec-price-area">
                  <span v-if="rec.currentPrice" class="rec-current-price">{{ Number(rec.currentPrice).toLocaleString('ko-KR') }}원</span>
                  <span v-if="rec.changeRate != null" class="rec-change"
                        :class="signClass(rec.changeRate)">
                    {{ signedPercentOrDash(rec.changeRate) }}
                  </span>
                </div>
              </div>
            </div>
          </div>
          <div v-else class="empty-signal">성장주 데이터 수집 중<br><small>매출·이익 성장률 + PEG 기반 (분기 단위 갱신)</small></div>
        </div>

        <!-- ②-c 낙폭과대 반등 TOP 10 (발굴 탭 — 많이 빠진 과매도 + 반등 조짐, 추격의 반대) -->
        <div id="briefing-section-oversold" class="top-rec section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'oversold'">
          <div class="section-title-row">
            <h2><span class="section-icon">📉</span> 낙폭과대 반등 TOP {{ oversoldTop10.length > 0 ? oversoldTop10.length : 10 }}</h2>
            <span v-if="oversoldTopDataTime" class="rec-data-time">{{ oversoldTopDataTime }}</span>
          </div>
          <div v-if="oversoldTopLoading" class="signal-skeleton">
            <div class="skel-row" v-for="i in 3" :key="'ovs-sk-'+i"><div class="skel-bar"></div></div>
          </div>
          <div v-else-if="oversoldTop10.length" class="rec-list">
            <div v-for="(rec, i) in oversoldTop10" :key="'ovs-' + i" class="rec-card" role="button" tabindex="0"
                 @click="goToStock(rec.stockCode)" @keydown.enter.self="goToStock(rec.stockCode)" @keydown.space.self.prevent="goToStock(rec.stockCode)">
              <span class="rec-rank">#{{ i + 1 }}</span>
              <div class="rec-info">
                <span class="rec-name">{{ rec.stockName }}</span>
                <div class="rec-tags">
                  <span v-for="(tag, ti) in cardTags(rec.tags, 4)" :key="'ot-' + i + '-' + ti" class="rec-tag" :class="{ 'rec-tag-warn': isWarnTag(tag) }">{{ tag }}</span>
                </div>
              </div>
              <div class="rec-score-area">
                <div class="rec-score-head">
                  <span class="rec-score-num">{{ rec.totalScore }}</span>
                  <span class="rec-score-basis">/100</span>
                </div>
                <!-- 항목별 점수 분해 (RSI과매도/낙폭/반등) -->
                <div class="rec-detail-bars">
                  <div v-for="item in getOversoldScoreBreakdown(rec)" :key="item.key" class="rec-detail-row" :title="item.tooltip">
                    <span class="rec-detail-label">{{ item.label }}</span>
                    <div class="rec-detail-track">
                      <div class="rec-detail-fill" :style="{ width: (item.score / item.max * 100) + '%', background: item.color }"></div>
                    </div>
                    <span class="rec-detail-score" :style="{ color: item.score >= item.max * 0.7 ? item.color : 'rgba(255,255,255,0.4)' }">{{ item.score }}/{{ item.max }}</span>
                  </div>
                </div>
                <div class="rec-price-area">
                  <span v-if="rec.currentPrice" class="rec-current-price">{{ Number(rec.currentPrice).toLocaleString('ko-KR') }}원</span>
                  <span v-if="rec.changeRate != null" class="rec-change"
                        :class="signClass(rec.changeRate)">
                    {{ signedPercentOrDash(rec.changeRate) }}
                  </span>
                </div>
              </div>
            </div>
          </div>
          <div v-else class="empty-signal">낙폭과대 반등 후보 없음<br><small>RSI 과매도 + MA20 −5%↓ 낙폭 + 반등 조짐 (장중 갱신)</small></div>
        </div>

        <!-- ②-d 실적 서프라이즈 TOP 10 (흑자전환·영업이익 급증) -->
        <div id="briefing-section-earnings" class="top-rec section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'earnings'">
          <div class="section-title-row">
            <h2><span class="section-icon">💰</span> 실적 서프라이즈 TOP {{ earningsTop10.length > 0 ? earningsTop10.length : 10 }}</h2>
            <span v-if="earningsTopDataTime" class="rec-data-time">{{ earningsTopDataTime }}</span>
          </div>
          <div v-if="earningsTopLoading" class="signal-skeleton">
            <div class="skel-row" v-for="i in 3" :key="'ern-sk-'+i"><div class="skel-bar"></div></div>
          </div>
          <div v-else-if="earningsTop10.length" class="rec-list">
            <div v-for="(rec, i) in earningsTop10" :key="'ern-' + i" class="rec-card" role="button" tabindex="0"
                 @click="goToStock(rec.stockCode)" @keydown.enter.self="goToStock(rec.stockCode)" @keydown.space.self.prevent="goToStock(rec.stockCode)">
              <span class="rec-rank">#{{ i + 1 }}</span>
              <div class="rec-info">
                <span class="rec-name">{{ rec.stockName }}</span>
                <div class="rec-tags">
                  <span v-for="(tag, ti) in cardTags(rec.tags, 5)" :key="'et-' + i + '-' + ti" class="rec-tag" :class="{ 'rec-tag-warn': isWarnTag(tag) }">{{ tag }}</span>
                </div>
              </div>
              <div class="rec-score-area">
                <div class="rec-score-head">
                  <span class="rec-score-num">{{ rec.totalScore }}</span>
                  <span class="rec-score-basis">/100</span>
                </div>
                <div class="rec-price-area">
                  <span v-if="rec.currentPrice" class="rec-current-price">{{ Number(rec.currentPrice).toLocaleString('ko-KR') }}원</span>
                  <span v-if="rec.changeRate != null" class="rec-change"
                        :class="signClass(rec.changeRate)">
                    {{ signedPercentOrDash(rec.changeRate) }}
                  </span>
                </div>
              </div>
            </div>
          </div>
          <div v-else class="empty-signal">실적 서프라이즈 후보 없음<br><small>흑자전환·영업이익 급증 종목 (분기 실적 기반)</small></div>
        </div>

        <!-- ②-e 스마트머니(수급) TOP 10 (외국인·기관 순매수) -->
        <div id="briefing-section-smartmoney" class="top-rec section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'smartmoney'">
          <div class="section-title-row">
            <h2><span class="section-icon">🏦</span> 스마트머니 TOP {{ smartMoneyTop10.length > 0 ? smartMoneyTop10.length : 10 }}</h2>
            <span v-if="smartMoneyTopDataTime" class="rec-data-time">{{ smartMoneyTopDataTime }}</span>
          </div>
          <div v-if="smartMoneyTopLoading" class="signal-skeleton">
            <div class="skel-row" v-for="i in 3" :key="'smt-sk-'+i"><div class="skel-bar"></div></div>
          </div>
          <div v-else-if="smartMoneyTop10.length" class="rec-list">
            <div v-for="(rec, i) in smartMoneyTop10" :key="'smt-' + i" class="rec-card" role="button" tabindex="0"
                 @click="goToStock(rec.stockCode)" @keydown.enter.self="goToStock(rec.stockCode)" @keydown.space.self.prevent="goToStock(rec.stockCode)">
              <span class="rec-rank">#{{ i + 1 }}</span>
              <div class="rec-info">
                <span class="rec-name">{{ rec.stockName }}</span>
                <div class="rec-tags">
                  <span v-for="(tag, ti) in cardTags(rec.tags, 5)" :key="'st-' + i + '-' + ti" class="rec-tag" :class="{ 'rec-tag-warn': isWarnTag(tag) }">{{ tag }}</span>
                </div>
              </div>
              <div class="rec-score-area">
                <div class="rec-score-head">
                  <span class="rec-score-num">{{ rec.totalScore }}</span>
                  <span class="rec-score-basis">/100</span>
                </div>
                <div class="rec-price-area">
                  <span v-if="rec.currentPrice" class="rec-current-price">{{ Number(rec.currentPrice).toLocaleString('ko-KR') }}원</span>
                  <span v-if="rec.changeRate != null" class="rec-change"
                        :class="signClass(rec.changeRate)">
                    {{ signedPercentOrDash(rec.changeRate) }}
                  </span>
                </div>
              </div>
            </div>
          </div>
          <div v-else class="empty-signal">수급 우위 종목 없음<br><small>외국인·기관 연속/대량 순매수 (장중 갱신)</small></div>
        </div>

        <!-- ②-b 수급 현황 패널 → 시장 탭 -->
        <div id="briefing-section-supply" class="supply-panel section-card" v-if="activeGnbTab === 'market' && supplyPanelData">
          <div class="section-title-row">
            <h2><span class="section-icon">💰</span> 외국인·기관 수급 현황</h2>
          </div>
          <!-- 순매수 상위 10종목의 합 — 시장 전체 순매수가 아니다(2026-10-02). 순매수 순위 API 를 더한 값이라 늘 + 로 나온다. -->
          <div class="supply-summary">
            <div class="supply-item" v-for="inv in supplyPanelData.daily" :key="inv.type">
              <div class="supply-item-head">
                <span class="supply-label">{{ inv.label }}</span>
                <!-- 못 받았으면 '-' — 0 에서 더해 "+0억"(균형처럼)으로 보이던 것(2026-10-03) -->
                <span v-if="inv.amount == null" class="supply-amount">-</span>
                <span v-else class="supply-amount" :class="inv.amount >= 0 ? 'positive' : 'negative'">
                  {{ inv.amount >= 0 ? '+' : '' }}{{ inv.amount.toLocaleString() }}억
                </span>
              </div>
              <!-- 줄마다 그 값의 시점 — 장중 값(KIS 순위)과 전일 값(DB)이 한 이름표로 섞이던 것(2026-10-07). 장중 값은 가집계, DB 값은 그 행의 기준대로(2026-11-05) -->
              <div v-if="inv.basis" class="supply-day">{{ inv.basis }}</div>
            </div>
          </div>
          <div v-if="supplyPanelData.daily.length" class="supply-basis-note">{{ supplyPanelData.totalNote }}</div>
          <!-- 연속 순매수 종목 수(사실) — 예전 '진짜 반등 가능성' 판정은 위 합계(늘 +)로 갈려 사실상 항상 떴다 -->
          <div v-if="supplyPanelData.rallySignal" class="rally-indicator" :class="supplyPanelData.rallySignal.type">
            <span class="rally-icon">📌</span>
            <span class="rally-text">{{ supplyPanelData.rallySignal.message }}</span>
          </div>
          <!-- 연속매수 종목 -->
          <div v-if="supplyPanelData.consecutive.length" class="supply-consecutive">
            <div class="supply-sub-title">연속 순매수 종목(그날 상위 30 안)<span v-if="supplyPanelData.consecutiveThrough"> · {{ supplyPanelData.consecutiveThrough }}</span></div>
            <div v-for="item in supplyPanelData.consecutive.slice(0, 5)" :key="item.stockCode + item.investorType"
                 class="supply-stock-row" role="button" tabindex="0"
                 @click="goToStock(item.stockCode)" @keydown.enter.self="goToStock(item.stockCode)" @keydown.space.self.prevent="goToStock(item.stockCode)">
              <!-- 연기금 행도 온다(2026-10-03 응답에 PENSION 추가) — '기'(기관)로 보이지 않게 -->
              <span class="supply-investor-badge" :class="item.investorType === 'FOREIGN' ? 'foreign' : 'inst'">
                {{ item.investorType === 'FOREIGN' ? '외' : item.investorType === 'PENSION' ? '연' : '기' }}
              </span>
              <span class="supply-stock-name">{{ item.stockName }}</span>
              <span class="supply-days">{{ item.consecutiveDays }}일</span>
            </div>
          </div>
          <!-- 로딩·실패·없음을 구분한다 — 예전엔 연속 순매수가 없거나 실패해도 '로딩 중...'이 영구히 남았다(2026-10-03) -->
          <div v-else-if="supplyPanelData.state === 'loading'" class="empty-signal" style="padding:12px">수급 데이터 로딩 중...</div>
          <div v-else-if="supplyPanelData.consecutiveFailed" class="empty-signal" style="padding:12px">연속 순매수 종목을 불러오지 못했습니다</div>
          <div v-else class="empty-signal" style="padding:12px">2일 이상 연속 순매수 종목 없음</div>
        </div>

        <!-- 시간대신호(장전/장후)·실시간 수급(장중)·관심종목 → '오늘' 탭으로 이동(2026-07-01, A 슬림화).
             위 TodayBriefingTab 슬롯(#phase-signals/#watchlist)에서 렌더. 발굴 목록은 5트랙에 집중. -->

        <!-- 오늘 강세 섹터 → 시장 탭 -->
        <div id="briefing-section-strong-sectors" class="strong-sectors section-card" v-if="activeGnbTab === 'market' && strongSectors.length">
          <div class="section-title-row">
            <h2><span class="section-icon">🔥</span> 오늘 강세 섹터</h2>
            <span class="ss-disclaimer">평균 등락률 기준 · 30분 캐시</span>
          </div>
          <div class="ss-list">
            <div v-for="(sec, i) in strongSectors.slice(0, 5)" :key="'ss-' + i" class="ss-row">
              <div class="ss-row-head">
                <span class="ss-color-dot" :style="{ background: sec.color }"></span>
                <span class="ss-name">{{ sec.sectorName }}</span>
                <span class="ss-avg" :class="Number(sec.avgChangeRate) >= 0 ? 'positive' : 'negative'">
                  {{ Number(sec.avgChangeRate) >= 0 ? '+' : '' }}{{ Number(sec.avgChangeRate).toFixed(2) }}%
                </span>
                <span class="ss-count">{{ sec.stockCount }}종목</span>
              </div>
              <div class="ss-stocks">
                <span v-for="t in sec.topStocks" :key="t.stockCode"
                      class="ss-stock" role="button" tabindex="0"
                      @click="goToStock(t.stockCode)" @keydown.enter.self="goToStock(t.stockCode)" @keydown.space.self.prevent="goToStock(t.stockCode)">
                  {{ t.stockName }}
                  <span :class="Number(t.changeRate) >= 0 ? 'positive' : 'negative'">
                    {{ Number(t.changeRate) >= 0 ? '+' : '' }}{{ Number(t.changeRate).toFixed(1) }}%
                  </span>
                </span>
              </div>
              <div class="ss-keywords" v-if="sectorKeywordsMap[sec.sectorCode]?.length">
                <span class="ss-kw-label">키워드</span>
                <span v-for="kw in sectorKeywordsMap[sec.sectorCode]" :key="kw.keyword"
                      class="ss-keyword" :title="`뉴스 ${kw.frequency}회`">
                  {{ kw.keyword }}
                </span>
              </div>
            </div>
          </div>
        </div>

        <!-- 발굴 차트 패턴(Java ChartPatternService, 기하학 패턴 검출) — python 타이밍('차트 타이밍')과 별개 엔진(P2-15: 3 surface=3 엔진, 중복 아님) -->
        <div id="briefing-section-chart-signals" class="chart-signals section-card" v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && chartSignals.length">
          <div class="section-title-row">
            <h2><span class="section-icon">📐</span> 차트 패턴 {{ chartSignals.length }}</h2>
            <button class="more-link" :aria-expanded="chartSignalsExpanded ? 'true' : 'false'" @click="chartSignalsExpanded = !chartSignalsExpanded">
              {{ chartSignalsExpanded ? '접기' : '펼치기' }}
            </button>
          </div>
          <div class="cs-controls" v-if="chartSignalsExpanded">
            <div class="cs-filter">
              <button :class="['cs-filter-btn', { active: chartSignalFilter === 'ALL' }]"
                      @click="chartSignalFilter = 'ALL'">전체</button>
              <button :class="['cs-filter-btn bull', { active: chartSignalFilter === 'BULLISH' }]"
                      @click="chartSignalFilter = 'BULLISH'">↑상승</button>
              <button :class="['cs-filter-btn high', { active: chartSignalFilter === 'HIGH' }]"
                      @click="chartSignalFilter = 'HIGH'">신뢰도 강</button>
            </div>
            <span class="cs-disclaimer">
              {{ chartSignalsSource === 'WATCHLIST' ? '관심종목' : '거래량 상위' }}
            </span>
          </div>
          <div class="cs-list" v-if="chartSignalsExpanded">
            <div
              v-for="(sig, idx) in filteredChartSignals"
              :key="'cs-' + idx"
              class="cs-row" :class="'sig-' + (sig.topPattern?.signal || 'NEUTRAL').toLowerCase()"
              role="button" tabindex="0"
              @click="goToStock(sig.stockCode)" @keydown.enter.self="goToStock(sig.stockCode)" @keydown.space.self.prevent="goToStock(sig.stockCode)"
            >
              <span class="cs-name-block">
                <span class="cs-name">{{ getCsStockName(sig) }}</span>
                <span class="cs-code">{{ sig.stockCode }}</span>
              </span>
              <span v-if="compositeMap[sig.stockCode]"
                    class="cs-composite" :class="getCompositeClass(compositeMap[sig.stockCode].matched)"
                    :title="`5가지 신호 중 ${compositeMap[sig.stockCode].matched}개 매칭`">
                {{ compositeMap[sig.stockCode].matched }}/{{ compositeMap[sig.stockCode].total }}
              </span>
              <span class="cs-pattern">{{ sig.topPattern?.label }}</span>
              <span class="cs-confidence" :class="'cf-' + (sig.topPattern?.confidence || 'MEDIUM').toLowerCase()">
                {{ getCsConfidenceLabel(sig.topPattern?.confidence) }}
              </span>
              <span class="cs-signal" :class="'sg-' + (sig.topPattern?.signal || 'NEUTRAL').toLowerCase()">
                {{ getCsSignalLabel(sig.topPattern?.signal) }}
              </span>
              <span class="cs-extra" v-if="sig.totalPatternCount > 1">+{{ sig.totalPatternCount - 1 }}</span>
            </div>
          </div>
        </div>

        <!-- AI 전략 TOP 픽 카드는 종합 추천 TOP10에 흡수되어 제거됨.
             aiTopPicks 데이터는 phaseSignals(장전·장후)의 신호 카드 일부로 계속 사용됨. -->

        <!-- ⑤ 섹터 동향 — 거래대금(장중)/시장지도 토글 → 시장 탭 -->
        <div class="sector-combined" v-if="activeGnbTab === 'market'">
          <div class="sector-view-toggle" v-if="currentPhaseKey === 'during'">
            <button
              :class="['sector-toggle-btn', { active: activeSectorView === 'volume' }]"
              @click="activeSectorView = 'volume'"
            >📊 거래대금</button>
            <button
              :class="['sector-toggle-btn', { active: activeSectorView === 'map' }]"
              @click="activeSectorView = 'map'"
            >🗺️ 시장 지도</button>
          </div>
          <div v-if="currentPhaseKey === 'during' && activeSectorView === 'volume'" class="embedded-content">
            <SectorTradingPage :embedded="true" />
          </div>
          <SectionMarketMap
            v-else
            :sectorData="sectorData"
            :marketData="marketData"
            :globalData="globalData"
            :loading="sections.marketMap.loading"
            :error="sections.marketMap.error"
            @retry="loadMarketMap"
          />
        </div>

        <!-- 발굴 심화 콘텐츠 (서브탭 바는 상단으로 이동) — 그룹=deep 일 때만 표시 -->
        <template v-if="activeGnbTab === 'discover' && discoverGroup === 'deep'">
          <div class="embedded-content">
            <SectionTotalRecommendation v-if="discoverSubTab === 'total'" />
            <SectionJudgmentBoard ref="judgmentBoard" v-if="discoverSubTab === 'board'" @open-stock="goToStock" @switch-to-list="goDiscoverListDefault" @loaded="onBoardLoaded" />
            <AiStrategyDashboardPage v-if="discoverSubTab === 'ai-strategy'" :embedded="true" />
            <SectionBacktest v-if="discoverSubTab === 'backtest'" />
            <EarningsScreenerPage v-if="discoverSubTab === 'screener'" :embedded="true" />
            <SectionQuantTa v-if="discoverSubTab === 'quant-ta'" />
          </div>
        </template>

        <!-- 시장 탭 — 심화 도구 서브탭 (수급/시장타이밍/뉴스/글로벌) -->
        <template v-if="activeGnbTab === 'market'">
          <div class="sub-tabs">
            <button v-for="st in marketSubTabs" :key="st.key"
              :class="['sub-tab-btn', { active: marketSubTab === st.key }]"
              @click="marketSubTab = st.key">
              {{ st.label }}
            </button>
          </div>
          <div class="embedded-content">
            <InvestorAnalysisPage v-if="marketSubTab === 'investor'" :embedded="true" />
            <MarketTimingPage v-if="marketSubTab === 'timing'" :embedded="true" />
            <NewsPage v-if="marketSubTab === 'news'" :embedded="true" />
            <GlobalFuturesPage v-if="marketSubTab === 'global'" :embedded="true" />
          </div>
        </template>
      </div>

      <!-- ═══ 매매 탭 — 자동매매봇·페이퍼·봇성과 (관리자) ═══ -->
      <div v-if="activeGnbTab === 'trade'" class="tab-panel">
        <PaperTradingPage v-if="isAdmin" :embedded="true" />
        <div v-else class="empty-signal" style="padding:24px">매매(봇·페이퍼) 화면은 관리자 전용입니다.</div>
      </div>

      <!-- 종목 검색 모달 -->
      <StockSearchModal
        :visible="showSearch"
        @close="showSearch = false"
        @select="onStockSelect"
      />
    </div>
  </div>
</template>

<script>
import GlobalNav from '../components/GlobalNav.vue'
import DashboardHeader from '../components/v2/DashboardHeader.vue'
import DataFreshness from '../components/DataFreshness.vue'
import SectionMarketMap from '../components/v2/SectionMarketMap.vue'
import SectionQuantTa from '../components/v2/SectionQuantTa.vue'
import SectionLiveSurge from '../components/v2/SectionLiveSurge.vue'
import SectionBacktest from '../components/v2/SectionBacktest.vue'
import SectionJudgmentBoard from '../components/v2/SectionJudgmentBoard.vue'
import SectionLeaders from '../components/v2/SectionLeaders.vue'
import ListPerformanceLine from '../components/v2/ListPerformanceLine.vue'
import QuarterResultLine from '../components/v2/QuarterResultLine.vue'
import StockSearchModal from '../components/v2/StockSearchModal.vue'
import SectionTotalRecommendation from '../components/v2/SectionTotalRecommendation.vue'
import TodayBriefingTab from '../components/v2/TodayBriefingTab.vue'
// 분석 탭 (ResearchPage에서 흡수)
import AiStrategyDashboardPage from './AiStrategyDashboardPage.vue'
import EarningsScreenerPage from './EarningsScreenerPage.vue'
import SectorTradingPage from './SectorTradingPage.vue'
import InvestorAnalysisPage from './InvestorAnalysisPage.vue'
import MarketTimingPage from './MarketTimingPage.vue'
// 뉴스 탭
import NewsPage from './NewsPage.vue'
// 매매 탭 (PaperTradingPage 흡수)
import PaperTradingPage from './PaperTradingPage.vue'
// 시장 탭 — 글로벌 선물/환율 (embedded). async 로 별도 청크 유지(코드 스플리팅 보존, 글로벌 서브탭 열 때만 로드)
import { defineAsyncComponent } from 'vue'
const GlobalFuturesPage = defineAsyncComponent(() => import('./GlobalFuturesPage.vue'))
import {
  aiStrategyAPI, sectorAPI, marketAPI, tradingIndicatorAPI,
  investorAPI, screenerAPI, newsAPI,
  // v2 API 제거 — 모두 v1으로 통합 (v2 서버 없으면 503 에러 방지)
  watchlistAPI, paperTradingAPI,
  recommendationAPI, stockDetailAPI, quantTaAPI, stockAPI
} from '../utils/api'
import { botSummarySignal, investorReason, withUnifiedChange, signalCodes } from '../utils/phaseSignals'
import {
  topNetSum, supplyBasisLabel, supplyTotalNote, consecutiveThroughLabel, VALUE_LIST_BASIS, VALUE_LIST_RULES, valueMultiplesLine,
  VALUE_SIZE_CHOICES, normalizeValueSize, valueTradedLine, valueNetLine, valueMoves, valueNetNote, valueDividendNote, dividendDeadlineLine, quarterResultNote,
  isThinTraded, signClass, signedPercentOrDash
} from '../utils/marketDataLabels'

/** 발굴 심화 화면 키 — 이 값이 ?sub= 로 오면 심화(종합판단 등)로, 그 밖엔 목록(💎저평가·👑주도주)으로 연다. */
const DISCOVER_DEEP_SUBS = ['total', 'board', 'ai-strategy', 'backtest', 'screener', 'quant-ta']
/** 목록 줄에 보이는 트랙 가운데 ?sub= 로 바로 열 수 있는 것. */
const DISCOVER_LIST_SUBS = ['value', 'leaders']
/** 💎저평가에서 고른 시가총액 하한을 이 브라우저에 기억하는 자리. */
const VALUE_SIZE_STORAGE_KEY = 'discover.valueMinCapEok'
/** 💎저평가에서 '거래되는 종목만'을 켰는지 이 브라우저에 기억하는 자리. */
const VALUE_TRADABLE_STORAGE_KEY = 'discover.valueTradableOnly'
import { kstDateOf, closedTodayFromStatus, closedOn, tradingStartOn } from '../utils/marketPhase'
import { closeBasisLabel, todayKstIso, cardTags, isWarnTag } from '../utils/stockFormat'
import { quoteReader, liveQuote } from '../utils/liveQuotes'
import { KEEP_SCROLL } from '../utils/scrollPosition'

// ===================== 유틸: 타임아웃 래퍼 =====================
function withTimeout(promise, ms = 3000) {
  return Promise.race([
    promise,
    new Promise((_, reject) => setTimeout(() => reject(new Error('TIMEOUT')), ms))
  ])
}
// ===================== Java API 응답 → 프론트 포맷 변환 =====================
function transformMarketData(d) {
  if (!d) return null
  // Java API: { kospi: { indexClose, indexChangeRate }, kosdaq: { ... }, combinedAdr, diagnosis, analysisDate }
  if (d.kospiIndex) return d // 이미 올바른 포맷 (V2 API)
  if (d.kospi && d.kospi.indexClose != null) {
    // 당일 등락비 우선, 없으면 20일 ADR 사용
    const kospiDaily = d.kospi.dailyRatio ? Number(d.kospi.dailyRatio) : null
    const kosdaqDaily = d.kosdaq && d.kosdaq.dailyRatio ? Number(d.kosdaq.dailyRatio) : null
    const dailyRatio = (kospiDaily && kosdaqDaily) ? (kospiDaily + kosdaqDaily) / 2 :
                       (kospiDaily || kosdaqDaily || null)
    return {
      kospiIndex: Number(d.kospi.indexClose).toLocaleString('ko-KR', { minimumFractionDigits: 2 }),
      // 등락률을 모르면 null 그대로 — 0 으로 바꾸면 '+0.00%'(보합)로 읽힌다(2026-10-19, §4c)
      kospiChangeRate: d.kospi.indexChangeRate != null ? Number(d.kospi.indexChangeRate) : null,
      // 코스닥 행이 없거나 지수를 못 받은 날 서버는 빈 객체를 준다(indexClose=null) — Number(null) = 0 이라 '0.00' 으로 보였다(2026-12-10, §4c)
      kosdaqIndex: d.kosdaq && d.kosdaq.indexClose != null
        ? Number(d.kosdaq.indexClose).toLocaleString('ko-KR', { minimumFractionDigits: 2 }) : '-',
      kosdaqChangeRate: d.kosdaq && d.kosdaq.indexChangeRate != null ? Number(d.kosdaq.indexChangeRate) : null,
      // 지수 값의 세션 날짜 — 장 전·휴장일은 직전 거래일(2026-10-19). 오늘이 아니면 화면이 그 날짜를 붙인다
      indexAsOf: (d.kospi && d.kospi.indexAsOf) || (d.kosdaq && d.kosdaq.indexAsOf) || null,
      // ADR 판단 보류(시장 폭 데이터 부족, 2026-10-02)는 null 그대로 — 0 으로 바꾸면 "ADR 0"(극심한 공포)으로 읽힌다(§4c)
      adr: d.combinedAdr != null ? Number(d.combinedAdr) : null,
      dailyRatio: dailyRatio,
      marketStatus: d.diagnosis || '',
      analysisDate: d.analysisDate || null,
      // 오늘 휴장(주말·공휴일) — 백엔드 달력 단일 출처(2026-10-07). 시간대 배너가 평일 공휴일에 '장 진행 중'이라 하지 않게
      marketClosedToday: d.marketClosedToday === true
    }
  }
  return null
}

/** 오늘(phaseNow 의 한국 날짜) 장이 안 열리는가 — 주말이거나 백엔드 달력(시장 상태 응답)이 휴장이라고 했다. */
function isClosedDay(vm) {
  const wd = new Date(vm.phaseNow).toLocaleDateString('en-US', { timeZone: 'Asia/Seoul', weekday: 'short' })
  return wd === 'Sat' || wd === 'Sun' || closedOn(vm.closedTodayInfo, kstDateOf(vm.phaseNow)) || vm.marketData?.marketClosedToday === true
}

// ===================== 메인 컴포넌트 =====================

export default {
  name: 'StockTradingDashboardV2',
  components: {
    GlobalNav,
    DashboardHeader,
    DataFreshness,
    SectionMarketMap,
    SectionQuantTa,
    SectionLiveSurge,
    SectionBacktest,
    SectionJudgmentBoard,
    SectionLeaders,
    ListPerformanceLine,
    QuarterResultLine,
    StockSearchModal,
    SectionTotalRecommendation,
    TodayBriefingTab,
    AiStrategyDashboardPage,
    EarningsScreenerPage,
    SectorTradingPage,
    InvestorAnalysisPage,
    MarketTimingPage,
    NewsPage,
    PaperTradingPage,
    GlobalFuturesPage
  },
  provide() {
    return {
      openStock: (code) => this.$router.push(`/stock/${code}`)
    }
  },
  data() {
    return {
      // mount 시 1회만 읽음 — computed에서 매 렌더마다 localStorage 접근 회피
      isAdmin: localStorage.getItem('role') === 'ADMIN',
      activeGnbTab: this.resolveInitialTab(),
      // P-IA: 발굴 탭 deep-tool 서브탭 / 시장 탭 deep-tool 서브탭
      discoverSubTab: this.resolveInitialSubTab(),
      // ★ 발굴 기본 진입 그룹 — 'list'(목록: 💎저평가·👑주도주) / 'deep'(심화: 종합판단 보드). 2026-11-19 부터 기본은 목록
      //   (사용자 "원하는 건 저평가 종목·국내 주도주"). 종합판단을 첫 화면으로 되돌리려면 resolveInitialDiscoverGroup 의 기본값만 'deep' 으로.
      discoverGroup: this.resolveInitialDiscoverGroup(),
      marketSubTab: this.resolveInitialMarketSub(),
      // 발굴 종합판단 중심 축소(2026-07-01): board + backtest 만 노출.
      // 숨김(🎯종합·AI전략·스크리너·퀀트TA)은 렌더 블록/임포트/딥링크(?sub=) 보존 — nav 에서만 제외.
      discoverSubTabs: [
        { key: 'board', label: '🧭 종합판단' },
        { key: 'backtest', label: '백테스트' }
      ],
      // 목록 트랙 노출 — 2026-07-01 축소로 숨겼다가 2026-10-07 💎저평가, 2026-11-19 👑주도주(새 목록)를 보인다.
      // 나머지 4트랙은 그대로 숨김(종합판단 union 에 이미 포함) — 되살리려면 visibleDiscoverListKeys 에 키를 더한다.
      discoverListVisible: true,
      visibleDiscoverListKeys: ['value', 'leaders'],
      valueTopUnavailable: false,
      VALUE_LIST_BASIS,
      // 💎저평가 시가총액 하한(억 원) — 0 = 전체. 고른 값은 이 브라우저에 기억한다(2026-11-19).
      VALUE_SIZE_CHOICES,
      valueMinCapEok: this.resolveInitialValueSize(),
      // 거래되는 종목만(2026-12-28) — 기본 꺼짐. valueTraded = 서버가 말한 하한(억)·기준일·확인한 순위 깊이
      valueTradableOnly: this.resolveInitialValueTradable(),
      valueTraded: { floor: null, basisDate: null, depth: null },
      // 카드의 외국인+기관 20거래일 순매수(2026-12-28) — 서버가 수급 확정치에서 더한 값, 표시 전용
      valueNetBuy: null,
      // 배당수익률(2026-12-28, 표시 전용) — { basisDate, yieldPct: { 종목코드: % } }. 서버가 아직 받지 못했으면 null
      valueDividend: null,
      // 최근 분기 이익과 1년 전 같은 분기(2026-12-28) — 서버 응답의 quarter
      valueQuarter: null,
      // 고른 보기의 지난 성적 — '이 목록대로 샀다면'(2026-12-28). 아직 재지 않았으면 null
      valuePerformance: null,
      valueTradablePerformance: null,
      // 발굴 리스트 서브탭 — 하나만 표시 (기본 저평가, ?sub=leaders 면 주도주)
      discoverListTab: this.resolveInitialDiscoverList(),
      discoverListTabs: [
        { key: 'value', label: '💎 저평가' },
        { key: 'leaders', label: '👑 주도주' },
        { key: 'growth', label: '🚀 성장' },
        { key: 'oversold', label: '📉 낙폭과대' },
        { key: 'earnings', label: '💰 실적' },
        { key: 'smartmoney', label: '🏦 수급' }
      ],
      marketSubTabs: [
        { key: 'investor', label: '수급' },
        { key: 'timing', label: '시장타이밍' },
        { key: 'news', label: '뉴스' },
        { key: 'global', label: '글로벌' }
      ],
      showSearch: false,
      dataLoaded: { market: false },
      sections: {
        marketMap: { loading: true, error: false },
        aiStrategy: { loading: false, error: false },
        research: { loading: false, error: false }
      },
      aiStrategyData: null,  // phaseSignals에서 사용
      sectorData: [],
      marketData: {},
      globalData: {},
      screenerData: {},
      newsData: [],
      // 오늘의 핵심 요약
      watchlistItems: [],
      watchlistRisks: {},
      phaseNow: Date.now(),   // 시간대 국면(currentPhaseKey) 반응성용 1분 틱
      // 오늘 휴장 판정 { date: 'YYYY-MM-DD'(KST), closed } — 시장 데이터 객체와 따로 기억한다(조회 실패·빈 진단에도 지워지지 않게, 2026-10-19)
      closedTodayInfo: null,

      watchlistExpanded: false,   // 오늘 탭 관심종목 — 기본 접힘(가끔 봄, 2026-07-01 이동)
      editingWatchId: null,       // 목표가 인라인 편집 중인 관심종목 id (null=편집 안 함)
      editingTargetInput: '',     // 목표가 입력 임시값
      // 관심종목 차트 패턴 스캔 결과 (top 1 패턴/종목)
      chartSignals: [],
      chartSignalsSource: '', // 'WATCHLIST' or 'TOP_VOLUME'
      chartSignalFilter: 'ALL', // 'ALL' | 'BULLISH' | 'HIGH'
      chartSignalsExpanded: false, // 발굴 목록 차트신호 — 기본 접힘(2026-07-01 슬림화)
      // 종합 신호 점수 (stockCode → matchedCount/totalCount)
      compositeMap: {},
      // 오늘 강세 섹터
      strongSectors: [],
      // 섹터별 공통 키워드 (sectorCode → KeywordDto[])
      sectorKeywordsMap: {},
      // AI 종합 추천
      topRecommendations: [],
      topRecLoading: false,
      topRecDataTime: '',
      topRecRealtime: true,
      topRecDelta: {},
      topRecScoreMap: {},  // { stockCode: { tradingScore, fundamentalScore, ... } } — 트래커 단기/중장기 부가 표시용
      // 저평가 TOP 10 — 종합 추천과 별도 트랙
      valueTop10: [],
      valueTopLoading: false,
      valueTopDataTime: '',
      growthTop10: [],
      growthTopLoading: false,
      growthTopDataTime: '',
      oversoldTop10: [],
      oversoldTopLoading: false,
      oversoldTopDataTime: '',
      earningsTop10: [],
      earningsTopLoading: false,
      earningsTopDataTime: '',
      smartMoneyTop10: [],
      smartMoneyTopLoading: false,
      smartMoneyTopDataTime: '',
      // 섹터 상대강도('덜 빠지는 섹터') — 차트기법 발굴 필터(검증 전 베타). 발굴 탭 상단 배지.
      // (타이밍 신호는 '오늘' 탭 TodayBriefingTab 으로 이동)
      sectorStrength: [],   // [{sector, rel_strength, rank, sector_ret}]
      sectorStrengthAvailable: true,   // dataAvailable=false → 분석서버 미가용(빈 배지와 구분)
      // 섹터 카드 토글 — 장중 시간대 기본은 '거래대금', 그 외엔 '시장 지도(히트맵)'
      activeSectorView: 'map',
      supplyPanelData: null,
      // 시간대별 신호
      phaseLoading: false,
      phaseFailed: false,   // 장 전·장 후 신호의 수급 조회 실패 — '신호 없음'과 구분한다(2026-12-10)
      preMarketData: [],   // 장 전
      postMarketData: [],  // 장 후
      valueQuotes: {},     // 저평가 카드의 지금 시세(code → {price, change, at}) — 장이 열린 동안만 채운다(2026-12-30)
      phaseQuotes: {},     // 시간대 카드 등락률 — 시세 단일 경로(/api/stock/{code}) 값만(2026-10-03)
      investorTop5: [],    // 외국인/기관 TOP 5
      // 데이터 갱신 추적 — DataFreshness 컴포넌트용
      lastUpdated: null,
      isRefreshing: false,
      nextRefreshIn: 60,
      _countdownTimer: null
    }
  },
  inject: { toast: { default: () => ({ success(){}, error(){}, warning(){}, info(){} }) } },
  watch: {
    // 국면이 바뀌면 국면 데이터(장 전·장 후 신호, 오늘 결산의 봇 성과 줄)를 다시 읽는다(2026-10-19) — 예전엔 마운트 때 한 번만 읽어,
    // 평일 공휴일 판정이 늦게 오거나 08:00·20:00 경계를 넘어도 처음 국면의 데이터가 남았다.
    async currentPhaseKey(nv, ov) {
      if (!ov || nv === ov) return
      this.phaseLoading = true
      try {
        await this.loadPhaseData()
      } catch { /* ignore */ }
      this.phaseLoading = false
    },
    activeGnbTab(tab) {
      // P-IA: 글로벌은 시장 탭의 서브섹션으로 임베드됨 — 더 이상 별도 라우팅하지 않음.
      // 첫 진입이면 loadTabData 가 시장 지도를 읽고 그 Promise 를 돌려준다(아니면 null). 예전엔 loadTabData 가 dataLoaded 를
      // 이미 true 로 바꾼 뒤에 그 값을 봐서 첫 진입에 같은 지도를 두 번 불렀다(2026-10-07).
      const firstMap = this.loadTabData(tab)
      // 갱신 시각은 보이는 화면의 데이터 기준 — 다른 탭에서 받은 시각을 이 탭에 보이지 않는다(2026-10-07)
      this.lastUpdated = null
      // 60초 갱신은 보이는 탭의 데이터만 읽으므로(2026-10-07) 돌아온 탭은 바로 한 번 읽는다
      if (tab === 'market') this._markWhenReceived([firstMap || this.loadMarketMap(), this.loadSupplyPanel()], tab)
      else if (tab === 'today' && !firstMap) this.loadMarketLine()
      // 탭 전환 시 스크롤 초기화
      window.scrollTo({ top: 0, behavior: 'smooth' })
    },
    '$route.query.tab'(tab) {
      if (!tab && this.$route.path !== '/stock-dashboard') return   // 다른 화면으로 떠나는 중이다
      const mapped = tab ? this.mapLegacyTab(tab) : 'today'          // 탭이 없는 주소는 '오늘'이다(뒤로 가기)
      if (mapped !== this.activeGnbTab) this.activeGnbTab = mapped
    },
    // 발굴 화면 키(?sub=)는 허브가 이미 떠 있을 때도 따른다(2026-11-19) — 알림 종·시장 지도 '더 보기'처럼 허브 안에서 눌리는 링크가
    // 종합판단(?sub=board)을 가리켜도, 예전엔 sub 를 처음 열 때만 읽어 보고 있던 그룹(이제 기본이 목록)이 그대로였다.
    '$route.query.sub'(sub) {
      this.applyDiscoverSub(sub)
    },
    // 고른 탭·목록을 주소에 적는다(2026-12-28) — 허브 안에만 두면 종목을 보고 뒤로 오거나 새로 고칠 때 '오늘' 맨 위로 돌아갔다.
    // 방문 기록은 늘리지 않는다(뒤로 가기는 앞 화면으로).
    screenQuery(q) {
      this.$router?.replace({ query: Object.fromEntries(new URLSearchParams(q)), state: KEEP_SCROLL })
    },
    // 카드의 지금 시세(2026-12-30) — 목록을 받거나, 보고 있는 목록·장 상태가 바뀔 때 읽는다. 그 뒤로는 60초 갱신이 5분마다 다시 읽는다.
    valueTop10() {
      this.refreshListPrices()
    },
    livePriceList(list) {
      if (list !== 'value') this._valueQuoteReader?.stop()
      this.refreshListPrices()
    },
    phaseSignalCodes(codes) {
      this.loadPhaseQuotes(codes)
    },
    discoverSubTab() {
      // 종합판단 ↔ 백테스트 — 보드는 다시 마운트되며 스스로 읽고 @loaded 로 알린다. 그 전엔 이전 화면의 시각을 보이지 않는다(2026-10-07)
      this.lastUpdated = null
    },
    discoverGroup() {
      // 목록 ↔ 심화 — 💎저평가에서 종합판단으로 돌아오면 서브탭은 그대로 'board' 라 위 감시가 안 돈다. 새 보드가 읽기 전엔(또는
      // 읽기에 실패하면) 이전 보드의 시각을 보이지 않는다(2026-10-19)
      this.lastUpdated = null
    }
  },
  mounted() {
    // 초기 로드 스태거 — 한꺼번에 같은 KIS 창구로 몰려 EGW00201 을 유발하던 것 완화.
    // 백엔드 KisApiRateLimiter 가 400ms 간격으로 직렬화하지만, 큐가 과부하일 땐
    // 뒤쪽 요청이 10초 타임아웃을 맞을 수 있어 프론트에서 미리 간격을 둔다.
    const firstMap = this.loadTabData(this.activeGnbTab)   // 즉시 (시장맵/AI전략/수급 — 내부적으로도 스태거됨)
    // 갱신 시각은 받았을 때만(2026-10-07) — 예전엔 1.5초 뒤 결과와 무관하게 찍었다. 시장 탭은 지도가, 발굴 탭은 보드(@loaded)가 찍는다.
    if (this.activeGnbTab === 'market') this._markWhenReceived([firstMap], 'market')
    setTimeout(() => this.loadTodaySummary(), 400)  // 관심종목 + AI TOP5 등
    setTimeout(() => this.loadNews(), 1200)         // 뉴스는 비KIS 경로라 가장 늦어도 OK
    // 섹터 카드 초기 뷰 — 장중 시간대 기본은 거래대금, 그 외엔 시장 지도
    this.activeSectorView = this.currentPhaseKey === 'during' ? 'volume' : 'map'
    this.setupKeyboardShortcut()
    // 60초마다 트레이드 탭 데이터 자동 갱신 — 페이지 가시성에 따라 자동 일시정지/재개
    this._startPolling()
    this._startCountdown()
    // 시간대 국면 1분 틱 — currentPhaseKey 가 08:00/20:00 경계를 실시간 반영하게
    this._phaseTimer = setInterval(() => {
      this.phaseNow = Date.now()
      this._refreshClosedTodayIfStale()   // 날짜가 바뀌었으면 오늘 휴장 여부를 한 번 묻는다(2026-10-19)
    }, 60_000)
    this._refreshClosedTodayIfStale()
    this._onVisibilityChange = () => {
      if (document.hidden) {
        this._stopPolling()
      } else {
        this._startPolling()
        // 다시 보이는 순간 한 번 즉시 갱신 (탭 복귀 시 stale 화면 방지)
        if (this.isLiveTab || this.activeGnbTab === 'today') {
          this._refreshAll()
        }
      }
    }
    document.addEventListener('visibilitychange', this._onVisibilityChange)
  },
  beforeUnmount() {
    this.removeKeyboardShortcut()
    this._valueQuoteReader?.stop()
    this._stopPolling()
    this._stopCountdown()
    if (this._phaseTimer) { clearInterval(this._phaseTimer); this._phaseTimer = null }
    if (this._onVisibilityChange) {
      document.removeEventListener('visibilitychange', this._onVisibilityChange)
      this._onVisibilityChange = null
    }
  },
  computed: {
    // 차트 신호 필터링 (필터 + slice 8)
    filteredChartSignals() {
      const filter = this.chartSignalFilter
      let arr = this.chartSignals
      if (filter === 'BULLISH') {
        arr = arr.filter(s => s.topPattern?.signal === 'BULLISH')
      } else if (filter === 'HIGH') {
        arr = arr.filter(s => s.topPattern?.confidence === 'HIGH')
      }
      return arr.slice(0, 8)
    },

    /** 지금 보는 화면의 주소 조각. '오늘'은 비운다 — 주소에 탭이 없으면 '오늘'이 열린다. */
    screenQuery() {
      const tab = this.activeGnbTab
      if (tab === 'today') return ''
      const sub = tab === 'market' ? this.marketSubTab
        : tab !== 'discover' ? null
          : this.discoverGroup === 'deep' ? this.discoverSubTab : this.discoverListTab
      return `tab=${tab}` + (sub ? `&sub=${sub}` : '')
    },
    // P-IA: 라이브 시세/추천 데이터를 쓰는 탭(시장·발굴) — 폴링/스태거/freshness 게이트.
    // 매매(trade) 탭은 라이브 폴링 불필요(봇/페이퍼는 자체 갱신).
    isLiveTab() {
      return this.activeGnbTab === 'market' || this.activeGnbTab === 'discover'
    },
    // 갱신 시각 막대 — 60초마다 다시 읽는 화면만(2026-10-07). 발굴의 백테스트는 다시 읽는 게 없어 시각이 그 화면 것이 아니었다.
    showFreshness() {
      // 목록(💎저평가)은 60초마다 다시 읽지 않는다 — 그 화면에 '갱신 시각' 막대를 띄우지 않는다(2026-10-07)
      return this.activeGnbTab === 'market'
        || (this.activeGnbTab === 'discover' && this.discoverGroup !== 'list' && this.discoverSubTab === 'board')
    },
    /** 카드에 지금 시세를 붙일 목록(value·leaders) — 그 목록이 보이고 장이 열려 있을 때만, 아니면 null(2026-12-30). */
    livePriceList() {
      return this.activeGnbTab === 'discover' && this.discoverGroup === 'list' && this.currentPhaseKey === 'during'
        && DISCOVER_LIST_SUBS.includes(this.discoverListTab) ? this.discoverListTab : null
    },
    /** 목록 줄에 보일 트랙 — visibleDiscoverListKeys 순서가 아니라 discoverListTabs 순서. */
    // 💎저평가 '거래되는 종목만' 단추 — 서버가 하한을 껐으면(재 두었는데 하한이 null) 고를 기준이 없어 감춘다.
    showValueTradable() {
      return this.valueTraded.floor != null || !this.valueTraded.basisDate
    },
    // 이 목록에서 몇 종목이 하루 거래대금 하한에 못 미치는지(2026-12-28) — 목록 위 경고 한 줄. 아직 재지 않았거나 없으면 만들지 않는다.
    valueTradedNote() {
      const { floor, basisDate } = this.valueTraded
      if (!basisDate || this.valueTradableOnly) return null
      const thin = this.valueTop10.filter(r => isThinTraded(r, this.valueTraded)).length
      return thin
        ? `${this.valueTop10.length}종목 중 ${thin}종목은 하루 거래가 ${floor}억 원이 안 돼 화면 가격으로 사고팔기 어려울 수 있습니다`
        : null
    },
    // 목록 아래 한 문단 — 순서 규칙과 '하루 거래'의 정의, 거래되는 종목만 볼 때는 어디까지 확인했는지.
    valueListFoot() {
      const { floor, basisDate, depth } = this.valueTraded
      const extra = [quarterResultNote(this.valueQuarter), valueNetNote(this.valueNetBuy), valueDividendNote(this.valueDividend)].filter(Boolean).map(t => ` · ${t}`).join('')
      if (!basisDate) return VALUE_LIST_RULES + extra
      const day = `${Number(String(basisDate).slice(5, 7))}/${Number(String(basisDate).slice(8, 10))}`
      const only = this.valueTradableOnly && floor != null
        ? ` · ${floor}억 원 이상인 종목만 보는 중` + (depth ? `(순위 ${depth}위까지 확인)` : '') + ' — 점수와 순서는 그대로입니다'
        : ''
      return `${VALUE_LIST_RULES} · 하루 거래는 20거래일 평균 거래대금(KRX, ${day}까지)${extra}${only}`
    },
    // '거래되는 종목만'을 골랐는데 목록이 빈 이유 — 아직 못 쟀는지, 그런 종목이 없는지 가른다(§4c).
    valueTradableEmpty() {
      if (!this.valueTradableOnly) return null
      if (!this.valueTraded.basisDate) return '하루 거래대금을 아직 재지 못했습니다'
      return `하루 ${this.valueTraded.floor ?? 5}억 원 이상 거래되는 종목이 없습니다`
    },
    // 지난 성적과 견준 전체의 이름 — 고른 크기와 같은 크기의 종목 전체(서버 ValueListPerformanceService)
    valuePeerLabel() {
      return { 3000: '3천억 원 이상 전체', 10000: '1조 원 이상 전체' }[this.valueMinCapEok] || '전 종목'
    },
    // 순위 그대로의 성적 아래에 붙일 '거래되는 종목만 골랐다면'(2026-12-28) — 앞선 성적이 사기 어려운 종목에서 나왔는지 바로 보이게
    valuePerformanceAlternative() {
      const { floor } = this.valueTraded
      return this.valueTradablePerformance && floor != null
        ? { label: `하루 ${floor}억 원 이상 거래되는 종목만 골랐다면`, column: '거래되는 종목만', performance: this.valueTradablePerformance }
        : null
    },
    valuePerformanceUnmeasured() {
      return this.valueTradableOnly && this.valueTop10.length ? '거래되는 종목만 본 목록의 지난 성적은 아직 재지 못했습니다' : ''
    },
    shownDiscoverListTabs() {
      const keys = this.visibleDiscoverListKeys || []
      return (this.discoverListTabs || []).filter(t => keys.includes(t.key))
    },
    /** 오늘 장이 안 열리는 날인가(주말·휴장일) — 국면은 저녁과 같은 post 지만 '오늘 결산·장 마감'이라 하지 않는다(2026-12-30). */
    closedDay() { return isClosedDay(this) },
    /** 평소(08:00 거래 시작)보다 늦게 여는 날의 개장 시각 'HH:mm'(새해 첫 거래일·수능일) — 평소이거나 모르면 null(2026-12-30). */
    lateOpenAt() {
      const mins = tradingStartOn(this.closedTodayInfo, kstDateOf(this.phaseNow))
      return mins != null && mins > 480 ? this.closedTodayInfo.startsAt.slice(0, 5) : null
    },
    currentPhaseKey() {
      // phaseNow(1분 틱)에 반응해야 한다 — new Date() 만 읽으면 반응형 의존성이 없어
      // 마운트 시 1회 계산 후 영구 캐시돼 08:00/20:00 경계를 넘어도 배너/신호가 안 바뀐다.
      // 시각은 KST 고정(해외/UTC 기기에서 국면 오판정 방지).
      const d = new Date(this.phaseNow)
      // 주말·휴장일 → 장 후. 평일 공휴일(10/9 한글날 등)은 백엔드 달력이 시장 상태 응답에 실어 준다(2026-10-07) — 예전엔 주말만 알아서
      // 공휴일 08~20시 내내 '장 진행 중 · 실시간 추적 중'이었다. 화면에 두 번째 휴장 달력을 두지 않는다.
      // 판정은 날짜와 함께 따로 기억한다(2026-10-19) — 시장 데이터 객체에만 두면 상태 조회 실패(객체를 비운다)·빈 진단(변환이 null)
      // 뒤에 사라져 다시 '장 진행 중'이었다. 어제 받은 판정은 쓰지 않는다.
      if (isClosedDay(this)) return 'post'
      const [h, m] = d.toLocaleTimeString('en-GB', {
        timeZone: 'Asia/Seoul', hour12: false, hour: '2-digit', minute: '2-digit'
      }).split(':').map(Number)
      const mins = h * 60 + m
      // 거래 시작은 백엔드 달력(시장 상태의 tradingStartsAt) — 평소 08:00(NXT 프리마켓), 2026-11-19 수능일 10:00. 모르면 08:00(2026-11-10)
      const startMins = tradingStartOn(this.closedTodayInfo, kstDateOf(this.phaseNow)) ?? 480
      if (mins < startMins) return 'pre'  // 거래 시작 전
      if (mins < 1200) return 'during'   // 08:00~20:00 (프리+정규+애프터)
      return 'post'                       // 20:00~
    },
    // P-IA: 시각대 강조 배너 — 위젯 교체가 아니라 "같은 탭 내 강조"(장중=실시간 / 장후=결산).
    /** 지수 값이 오늘 세션이 아니면 '10/30 종가' — 오늘 탭 시장 한 줄과 같은 규칙(2026-10-19). */
    indexBasisLabel() {
      const asOf = this.marketData && this.marketData.indexAsOf
      return asOf && asOf !== todayKstIso() ? closeBasisLabel(asOf) : null
    },
    phaseBanner() {
      // '60초 자동 갱신'은 실제로 60초마다 다시 읽는 화면(갱신 막대가 뜨는 화면)에서만 — 💎저평가 목록·백테스트는 다시 읽지 않는다(2026-10-19)
      const duringHint = this.showFreshness ? '실시간 추적 중 · 60초 자동 갱신'
        : this.livePriceList ? '목록은 그대로 두고 주가만 5분마다 다시 읽습니다' : '이 화면은 자동으로 다시 읽지 않습니다'
      const banners = {
        pre:    { icon: '🌅', label: '장 준비',    hint: `${this.lateOpenAt ? `오늘은 ${this.lateOpenAt}에 엽니다` : '개장 전'} — 추천·관심종목 점검`, cls: 'phase-pre' },
        during: { icon: '🟢', label: '장 진행 중',  hint: duringHint, cls: 'phase-during' },
        post:   this.closedDay
          ? { icon: '📊', label: '오늘 휴장', hint: '마지막 거래일 결산 · 성과/수급 중심', cls: 'phase-post' }
          : { icon: '📊', label: '장 마감',    hint: '오늘 결산 · 성과/수급 중심',     cls: 'phase-post' }
      }
      return banners[this.currentPhaseKey] || banners.post
    },
    marketPhase() {
      const phases = {
        // empty = 다 읽고도 보여 줄 신호가 없을 때의 문구다 — '로딩 중'이라고 쓰면 실패·없음이 다음 국면까지 불러오는 중으로 보인다(2026-12-10)
        pre: { icon: '🌅', title: '오늘 장 준비', label: this.lateOpenAt ? `${this.lateOpenAt} 개장` : '장 전', class: 'phase-pre', empty: '장 전 신호가 아직 없습니다' },
        during: { icon: '📈', title: '실시간 신호', label: '장 진행 중', class: 'phase-during', empty: '오늘 감지된 신호가 없습니다' },
        post: this.closedDay
          ? { icon: '📊', title: '마지막 거래일 결산', label: '오늘 휴장', class: 'phase-post', empty: '마지막 거래일의 신호가 없습니다' }
          : { icon: '📊', title: '오늘 결산', label: '장 마감', class: 'phase-post', empty: '오늘 결산 신호가 없습니다' }
      }
      return phases[this.currentPhaseKey]
    },
    // 조회 실패는 '신호 없음'이 아니다(§4c)
    phaseEmptyText() {
      return this.phaseFailed ? '신호 데이터를 불러오지 못했습니다' : this.marketPhase.empty
    },
    rawPhaseSignals() {
      // 장중(during)엔 today-signals 카드 자체가 v-if로 숨김 — phaseSignals 호출 안 됨
      // (LiveSurge가 장중 신호 카드 상위호환)
      const phase = this.currentPhaseKey
      if (phase === 'pre') return this.preMarketSignals
      return this.postMarketSignals
    },
    // 등락률은 시세 단일 경로 값만 — 카드마다 다른 시각의 값(수급 수집 15:50·AI 스냅샷)이 섞이지 않게(utils/phaseSignals)
    phaseSignals() {
      return withUnifiedChange(this.rawPhaseSignals, this.phaseQuotes)
    },
    phaseSignalCodes() {
      return signalCodes(this.rawPhaseSignals)
    },
    preMarketSignals() {
      const signals = []
      // 나스닥 선물 방향은 상단 시장 상태 바와 중복되어 제거됨
      // AI 전략 TOP 픽
      this.aiTopPicks.slice(0, 2).forEach(p => {
        signals.push({
          type: 'ai', badge: p.strategyLabel, stockCode: p.stockCode,
          stockName: p.stockName, reason: `AI ${p.aiScore || p.score}점`,
          changeRate: p.changeRate
        })
      })
      // 전일 외국인 TOP
      this.investorTop5.slice(0, 2).forEach(t => {
        signals.push({
          type: 'investor', badge: '🌍 외국인', stockCode: t.stockCode,
          stockName: t.stockName, reason: investorReason(t),
          changeRate: null
        })
      })
      return signals.slice(0, 6)
    },
    // [제거] duringMarketSignals — 장중 today-signals 카드 숨김 + LiveSurge가 상위호환
    postMarketSignals() {
      const signals = []
      // 봇 성과
      this.postMarketData.forEach(d => signals.push(d))
      // 외국인 TOP
      this.investorTop5.slice(0, 3).forEach(t => {
        signals.push({
          type: 'investor', badge: '🌍 외국인', stockCode: t.stockCode,
          stockName: t.stockName, reason: investorReason(t),
          changeRate: null
        })
      })
      // AI 전략
      this.aiTopPicks.slice(0, 2).forEach(p => {
        signals.push({
          type: 'ai', badge: '🤖 다음 장 주목', stockCode: p.stockCode,
          stockName: p.stockName, reason: `AI ${p.aiScore || p.score}점`,
          changeRate: p.changeRate
        })
      })
      return signals.slice(0, 6)
    },
    aiTopPicks() {
      if (!this.aiStrategyData?.strategies) return []
      const picks = []
      const labels = { SCALPING: '⚡ 스캘핑', SWING: '📈 스윙', TURNAROUND: '🔄 턴어라운드', VALUE: '💎 밸류' }
      for (const [type, list] of Object.entries(this.aiStrategyData.strategies)) {
        if (Array.isArray(list) && list.length > 0) {
          picks.push({ ...list[0], strategyLabel: labels[type] || type })
        }
      }
      return picks.slice(0, 4)
    }
  },
  methods: {
    signClass,
    signedPercentOrDash,
    valueMultiplesLine,
    dividendDeadlineLine,
    valueTradedLine,
    valueNetLine,
    valueMoves,
    cardTags,
    isWarnTag,
    // ---- 차트 신호 universe 로드: watchlist 우선, 비었으면 거래량 상위 fallback ----
    async loadChartSignals() {
      try {
        if (this.watchlistItems.length) {
          const codes = this.watchlistItems.map(w => w.stockCode)
          const res = await quantTaAPI.scanPatterns(codes)
          if (res.data?.success) {
            this.chartSignals = res.data.data || []
            this.chartSignalsSource = 'WATCHLIST'
            this.loadCompositeBatch(this.chartSignals.map(s => s.stockCode))
            return
          }
        }
        // fallback: 거래량 상위
        const res = await quantTaAPI.scanTopVolume(30)
        if (res.data?.success) {
          this.chartSignals = res.data.data || []
          this.chartSignalsSource = 'TOP_VOLUME'
          this.loadCompositeBatch(this.chartSignals.map(s => s.stockCode))
        }
      } catch (e) {
        console.warn('차트 신호 로드 실패:', e?.message)
        this.chartSignals = []
      }
    },

    // ---- 오늘 강세 섹터 로드 ----
    async loadStrongSectors() {
      try {
        const res = await quantTaAPI.strongSectors()
        if (res.data?.success) {
          this.strongSectors = res.data.data || []
          // 강세 섹터 top 5 의 공통 키워드 fire-and-forget 로드
          for (const sec of this.strongSectors.slice(0, 5)) {
            this.loadSectorKeywords(sec.sectorCode)
          }
        }
      } catch (e) {
        console.warn('강세 섹터 로드 실패:', e?.message)
      }
    },

    async loadSectorKeywords(sectorCode) {
      try {
        const res = await quantTaAPI.sectorKeywords(sectorCode, 8)
        if (res.data?.success && res.data.data?.length) {
          // Vue reactivity for object key — 새 객체 할당
          this.sectorKeywordsMap = { ...this.sectorKeywordsMap, [sectorCode]: res.data.data }
        }
      } catch (e) {
        console.warn(`섹터 키워드 ${sectorCode} 실패:`, e?.message)
      }
    },

    // ---- 종합 신호 점수 batch 로드 (fire-and-forget) ----
    async loadCompositeBatch(codes) {
      if (!codes || !codes.length) return
      try {
        const res = await quantTaAPI.compositeBatch(codes)
        if (res.data?.success) {
          const map = {}
          for (const item of (res.data.data || [])) {
            map[item.stockCode] = { matched: item.matchedCount, total: item.totalCount }
          }
          this.compositeMap = map
        }
      } catch (e) {
        console.warn('종합 신호 batch 실패:', e?.message)
      }
    },

    // ---- 차트 신호 helpers ----
    getCompositeClass(matched) {
      if (matched >= 4) return 'cb-strong'
      if (matched >= 3) return 'cb-medium'
      if (matched >= 1) return 'cb-weak'
      return 'cb-none'
    },
    getCsStockName(sigOrCode) {
      // sig 객체면 백엔드 stockName 사용 (top-volume fallback 도 종목명 옴)
      if (typeof sigOrCode === 'object') {
        return sigOrCode.stockName || sigOrCode.stockCode
      }
      // 코드 string 으로 호출된 경우 watchlist 매핑
      const item = this.watchlistItems.find(w => w.stockCode === sigOrCode)
      return item ? item.stockName : sigOrCode
    },
    getCsConfidenceLabel(c) {
      return ({ HIGH: '강', MEDIUM: '중', LOW: '약' })[c] || '중'
    },
    getCsSignalLabel(s) {
      return ({ BULLISH: '↑상승', BEARISH: '↓하락', NEUTRAL: '관찰' })[s] || s || '중립'
    },

    // ---- polling 시작/중지 — 페이지 비가시 시 멈춰서 배터리/네트워크 절약 ----
    _startPolling() {
      if (this._refreshTimer) return
      this._refreshTimer = setInterval(() => {
        if (!this.isLiveTab && this.activeGnbTab !== 'today') return
        this._refreshAll()
      }, 60000)
    },
    _stopPolling() {
      if (this._refreshTimer) {
        clearInterval(this._refreshTimer)
        this._refreshTimer = null
      }
    },
    // ---- 트레이드 탭 핵심 데이터 일괄 갱신 + lastUpdated 추적 ----
    async _refreshAll() {
      if (this.isRefreshing) return
      this.isRefreshing = true
      try {
        // 보이는 탭의 데이터만(2026-10-07): 시장 지도(5콜)·수급 패널(3콜)은 시장 탭에만 있는데 발굴 탭에서도 60초마다 다시 읽었고,
        // 오늘 탭의 시장 한 줄(KOSPI·KOSDAQ·진단)은 반대로 한 번도 다시 읽지 않아 페이지를 연 시점 값이 그대로 보였다.
        const tab = this.activeGnbTab
        // 갱신 시각은 하나라도 실제로 받았을 때만(2026-10-07) — 예전엔 전부 실패해도 '방금 갱신'이었다. 다음 시도 카운트다운은 그대로 돈다.
        if (tab === 'discover') this.refreshListPrices()   // 기다리지 않는다 — 카드가 하나씩 채워진다
        await this._markWhenReceived([
          ...(tab === 'market' ? [this.loadMarketMap(), this.loadSupplyPanel()] : []),
          ...(tab === 'today' ? [this.loadMarketLine()] : []),
          this.$refs.todayBriefing?.refresh(),
          this.$refs.judgmentBoard?.refresh()
        ], tab)
        this.nextRefreshIn = 60
      } finally {
        this.isRefreshing = false
      }
    },
    /**
     * 보이는 화면의 데이터를 하나라도 실제로 받았을 때만 갱신 시각을 찍는다(2026-10-07) — 실패한 갱신을 '방금 갱신'으로 보이지 않게.
     * 로더는 받았으면 true 를 돌려준다(그 밖의 값은 못 받은 것). 기다리는 사이 다른 탭으로 옮겼으면 찍지 않는다 — 그 탭의 시각이 아니다.
     */
    async _markWhenReceived(loads, tab) {
      const results = await Promise.allSettled(loads)
      const received = results.some(r => r.status === 'fulfilled' && r.value === true)
      if (received && this.activeGnbTab === tab) this.lastUpdated = new Date()
      return received
    },
    /** 종합판단 보드가 스스로 읽은 결과(첫 표시·범위 토글·60초 갱신) — 받았을 때만 갱신 시각(2026-10-07) */
    onBoardLoaded(ok) {
      if (ok === true && this.activeGnbTab === 'discover') this.lastUpdated = new Date()
    },
    manualRefresh() {
      this._refreshAll()
    },
    _startCountdown() {
      if (this._countdownTimer) return
      this._countdownTimer = setInterval(() => {
        if (document.hidden) return
        if (!this.isLiveTab) return
        if (this.nextRefreshIn > 0) this.nextRefreshIn -= 1
      }, 1000)
    },
    _stopCountdown() {
      if (this._countdownTimer) {
        clearInterval(this._countdownTimer)
        this._countdownTimer = null
      }
    },
    // ---- 탭 키 호환 매핑 (레거시 쿼리/경로 → market/discover/trade) ----
    mapLegacyTab(tab) {
      // P-IA: 오늘(홈) / 시장(거시) / 발굴(추천·전략) / 매매(봇). 레거시 값도 흡수.
      const map = {
        today: 'today', home: 'today', briefing: 'today',
        market: 'market', sector: 'market', news: 'market', investor: 'market', timing: 'market', global: 'market',
        discover: 'discover', analysis: 'discover', research: 'discover', premarket: 'discover', live: 'discover',
        trade: 'trade', trading: 'trade', 'paper-trading': 'trade'
      }
      return map[tab] || 'discover'
    },
    // ---- 초기 탭 자동 선택 ----
    resolveInitialTab() {
      const requested = this.$route?.query?.tab
      if (requested) return this.mapLegacyTab(requested)
      // P-IA 3단계: 쿼리 없으면 무조건 '오늘' 홈 — 아침에 한 장으로 결론 보는 진입점.
      return 'today'
    },
    resolveInitialSubTab() {
      const sub = this.$route?.query?.sub
      return DISCOVER_DEEP_SUBS.includes(sub) ? sub : 'board'   // 심화 줄의 기본 = 종합판단 보드
    },
    // 발굴 기본 그룹 — 목록(💎저평가·👑주도주)(2026-11-19). 심화 화면 딥링크(?sub=board·backtest·…)만 'deep'.
    resolveInitialDiscoverGroup() {
      return DISCOVER_DEEP_SUBS.includes(this.$route?.query?.sub) ? 'deep' : 'list'
    },
    // 목록 첫 트랙 — ?sub=leaders 면 주도주, 그 밖은 저평가.
    resolveInitialDiscoverList() {
      const sub = this.$route?.query?.sub
      return DISCOVER_LIST_SUBS.includes(sub) ? sub : 'value'
    },
    // 💎저평가 시가총액 하한 — 이 브라우저에서 마지막으로 고른 값. 없거나 선택지에 없으면 전체(0).
    resolveInitialValueSize() {
      try {
        return normalizeValueSize(localStorage.getItem(VALUE_SIZE_STORAGE_KEY))
      } catch {
        return 0
      }
    },
    resolveInitialValueTradable() {
      try {
        return localStorage.getItem(VALUE_TRADABLE_STORAGE_KEY) === '1'
      } catch {
        return false
      }
    },
    resolveInitialMarketSub() {
      const sub = this.$route?.query?.sub
      const valid = ['investor', 'timing', 'news', 'global']
      return valid.includes(sub) ? sub : 'investor'
    },
    // ---- AI 추천 TOP 5 갱신 (장중 트래커에서 60초마다 호출) ----
    async refreshRecommendations() {
      try {
        const res = await recommendationAPI.getTop5()
        const body = res?.data || res
        this.topRecommendations = (body?.data) || []
        this.topRecDataTime = body?.dataTime || ''
        this.topRecRealtime = body?.realtime !== false
        this.topRecDelta = body?.delta || {}
        this.refreshTopRecScores()
      } catch { /* 갱신 실패 시 기존 값 유지 */ }
    },
    // 저평가 TOP 10 — 가치 데이터는 분기 단위라 자주 갱신 불필요. 첫 진입 + 30분 캐시.
    async refreshValueTop10() {
      const minCap = this.valueMinCapEok || 0
      const tradable = !!this.valueTradableOnly
      const view = `${minCap}:${tradable}`
      // 같은 보기를 이미 읽는 중이면 다시 부르지 않는다. 보기를 바꿨으면 새로 부르고, 늦게 온 이전 보기의 응답은 버린다(2026-11-19).
      if (this.valueTopLoading && this._valueLoadingView === view) return
      const seq = (this._valueReqSeq = (this._valueReqSeq || 0) + 1)
      this._valueLoadingView = view
      this.valueTopLoading = true
      try {
        const res = await recommendationAPI.getValueTop10(minCap, tradable)
        if (seq !== this._valueReqSeq) return
        const body = res?.data || res
        // 서버가 '계산 실패'라고 말하면(dataAvailable=false) 빈 목록을 '수집 중'으로 보이지 않는다(§4c)
        this.valueTopUnavailable = body?.dataAvailable === false
        this.valueTop10 = (body?.data) || []
        this.valueTopDataTime = body?.dataTime || ''
        this.valueTraded = {
          floor: body?.minAvgTradedValueEok ?? null, basisDate: body?.tradedBasisDate ?? null, depth: body?.tradedDepth ?? null
        }
        this.valuePerformance = body?.performance ?? null
        this.valueTradablePerformance = body?.tradablePerformance ?? null
        this.valueNetBuy = body?.netBuy ?? null
        this.valueDividend = body?.dividend ?? null
        this.valueQuarter = body?.quarter ?? null
      } catch {
        if (seq !== this._valueReqSeq) return
        // 갱신 실패 시 기존 값 유지 — 보여 줄 값이 없을 때만 '불러오지 못했습니다'
        if (!this.valueTop10.length) this.valueTopUnavailable = true
      }
      finally { if (seq === this._valueReqSeq) this.valueTopLoading = false }
    },
    /** 보고 있는 목록의 카드에 지금 시세를 붙인다(2026-12-30) — 장이 열린 동안만. */
    refreshListPrices() {
      if (this.livePriceList === 'leaders') this.$refs.leaders?.readPrices()
      if (this.livePriceList !== 'value') return
      this._valueQuoteReader ??= quoteReader((code, quote) => { this.valueQuotes = { ...this.valueQuotes, [code]: quote } })
      this._valueQuoteReader.read(this.valueTop10.map((rec) => rec.stockCode))
    },
    /** 저평가 카드의 가격 — 지금 시세(시각), 없으면 서버가 기억한 시세, 그것도 없으면 저장된 종가(언제 것인지). */
    valueCardPrice(rec) {
      return liveQuote(this.valueQuotes[rec.stockCode])
        || (rec.currentPrice ? { price: rec.currentPrice, change: rec.changeRate ?? null, basis: null }
          : { price: rec.valuePrice ?? null, change: null, basis: rec.valuePriceBasis ?? null })
    },
    // 💎저평가 시가총액 크기 선택(2026-11-19) — 점수·순서 규칙은 같고 대상만 줄인다. 다른 크기의 목록을 잠깐이라도 보이지 않게 먼저 비운다.
    selectValueSize(minCapEok) {
      const next = normalizeValueSize(minCapEok)
      if (this.valueMinCapEok === next) return
      this.valueMinCapEok = next
      try { localStorage.setItem(VALUE_SIZE_STORAGE_KEY, String(next)) } catch { /* 기억하지 못해도 화면은 그대로 쓴다 */ }
      this.reloadValueList()
    },
    // 💎저평가 '거래되는 종목만'(2026-12-28) — 켜고 끈다. 크기 선택과 함께 쓸 수 있다.
    toggleValueTradable() {
      this.valueTradableOnly = !this.valueTradableOnly
      try { localStorage.setItem(VALUE_TRADABLE_STORAGE_KEY, this.valueTradableOnly ? '1' : '0') } catch { /* 위와 같다 */ }
      this.reloadValueList()
    },
    // 보기를 바꾸면 이전 보기의 목록부터 비운다 — 다른 보기의 종목을 잠깐이라도 보이지 않게
    reloadValueList() {
      this.valueTop10 = []
      this.valueTopDataTime = ''
      this.valueTopUnavailable = false
      this.valuePerformance = null
      this.valueTradablePerformance = null
      this.valueNetBuy = null
      this.valueDividend = null
      this.valueQuarter = null
      this.refreshValueTop10()
    },
    // 성장주 TOP 10 — 저평가와 별도 트랙. 분기 데이터라 첫 진입 + 30분 캐시.
    async refreshGrowthTop10() {
      if (this.growthTopLoading) return
      this.growthTopLoading = true
      try {
        const res = await recommendationAPI.getGrowthTop10()
        const body = res?.data || res
        this.growthTop10 = (body?.data) || []
        this.growthTopDataTime = body?.dataTime || ''
      } catch { /* 갱신 실패 시 기존 값 유지 */ }
      finally { this.growthTopLoading = false }
    },
    // 발굴 리스트 서브탭 전환 — 선택 + 해당 리스트 lazy 로드.
    selectDiscoverList(key) {
      this.discoverGroup = 'list'
      this.discoverListTab = key
      this.ensureDiscoverListLoaded(key)
    },
    // 심화도구 탭 선택 — 그룹 전환 + 서브탭 지정(콘텐츠 하나만 표시).
    selectDiscoverDeep(key) {
      this.discoverGroup = 'deep'
      this.discoverSubTab = key
    },
    // 주소의 발굴 화면 키 적용 — 심화 키(board·backtest·…)면 그 심화 화면, 목록 키(value·leaders)면 그 목록.
    // 그 밖(없음·시장 탭의 sub)은 건드리지 않는다. 목록은 발굴 탭을 보고 있을 때만 읽는다(아니면 탭에 들어갈 때 loadTabData 가 읽는다).
    applyDiscoverSub(sub) {
      if (DISCOVER_DEEP_SUBS.includes(sub)) {
        this.selectDiscoverDeep(sub)
      } else if (DISCOVER_LIST_SUBS.includes(sub)) {
        this.discoverGroup = 'list'
        this.discoverListTab = sub
        if (this.activeGnbTab === 'discover') this.ensureDiscoverListLoaded(sub)
      }
    },
    // 빈 보드 폴백에서 '목록에서 발굴' — 목록 그룹 기본 트랙으로 전환.
    goDiscoverListDefault() {
      this.selectDiscoverList('value')
    },
    // 선택된 발굴 리스트가 비었으면 로드 (캐시되어 있으면 재호출 안 함).
    ensureDiscoverListLoaded(key) {
      if (key === 'value' && !this.valueTop10.length) this.refreshValueTop10()
      else if (key === 'growth' && !this.growthTop10.length) this.refreshGrowthTop10()
      else if (key === 'oversold' && !this.oversoldTop10.length) this.refreshOversoldTop10()
      else if (key === 'earnings' && !this.earningsTop10.length) this.refreshEarningsTop10()
      else if (key === 'smartmoney' && !this.smartMoneyTop10.length) this.refreshSmartMoneyTop10()
    },
    // 낙폭과대 반등 TOP 10 — RSI 과매도 + 낙폭 + 반등. 장중 변하므로 첫 진입 + 30분 캐시.
    async refreshOversoldTop10() {
      if (this.oversoldTopLoading) return
      this.oversoldTopLoading = true
      try {
        const res = await recommendationAPI.getOversoldTop10()
        const body = res?.data || res
        this.oversoldTop10 = (body?.data) || []
        this.oversoldTopDataTime = body?.dataTime || ''
      } catch { /* 갱신 실패 시 기존 값 유지 */ }
      finally { this.oversoldTopLoading = false }
    },
    // 실적 서프라이즈 TOP 10
    async refreshEarningsTop10() {
      if (this.earningsTopLoading) return
      this.earningsTopLoading = true
      try {
        const res = await recommendationAPI.getEarningsTop10()
        const body = res?.data || res
        this.earningsTop10 = (body?.data) || []
        this.earningsTopDataTime = body?.dataTime || ''
      } catch { /* 갱신 실패 시 기존 값 유지 */ }
      finally { this.earningsTopLoading = false }
    },
    // 스마트머니(수급) TOP 10
    async refreshSmartMoneyTop10() {
      if (this.smartMoneyTopLoading) return
      this.smartMoneyTopLoading = true
      try {
        const res = await recommendationAPI.getSmartMoneyTop10()
        const body = res?.data || res
        this.smartMoneyTop10 = (body?.data) || []
        this.smartMoneyTopDataTime = body?.dataTime || ''
      } catch { /* 갱신 실패 시 기존 값 유지 */ }
      finally { this.smartMoneyTopLoading = false }
    },
    // 섹터 상대강도('덜 빠지는 섹터') — 차트기법 발굴 필터(검증 전 베타). 발굴 탭 상단 배지.
    // 1h 백엔드 캐시라 발굴 탭 진입 시 1회만 로드. ⚠ 산식 미검증: 참고용 배지만(실거래 신호 아님).
    // (타이밍 신호는 '오늘' 탭 TodayBriefingTab 이 별도로 소비.)
    async refreshSectorStrength() {
      if (this.sectorStrength.length) return
      try {
        const res = await recommendationAPI.getSectorStrength()
        const body = res?.data || res
        this.sectorStrength = (body?.data?.ranked) || []
        this.sectorStrengthAvailable = body?.dataAvailable !== false   // 분석서버 미가용 구분
      } catch { this.sectorStrengthAvailable = false /* 네트워크 실패 = 미가용 */ }
    },
    // 트래커 단기/중장기 점수 보강 — 추천 totalScore와 상세 페이지 단기/중장기 산식이 달라
    // 같은 종목인데 점수가 달라 보이는 인지 부조화를 해소하기 위해 같이 표시.
    // batchScores 는 무거운 호출이라 실패해도 트래커는 totalScore 만으로 정상 동작.
    async refreshTopRecScores() {
      const codes = (this.topRecommendations || [])
        .slice(0, 5)
        .map(r => r.stockCode)
        .filter(Boolean)
      if (!codes.length) { this.topRecScoreMap = {}; return }
      try {
        const res = await stockDetailAPI.batchScores(codes)
        const data = res?.data?.data || res?.data || {}
        if (data && typeof data === 'object') this.topRecScoreMap = data
      } catch { /* 부가 표시 실패는 무시 */ }
    },

    // ---- 탭별 데이터 로딩 ----
    /** 탭 첫 진입 로드. 시장 지도를 여기서 처음 읽었으면 그 Promise(받았는지 true/false)를, 아니면 null 을 돌려준다(2026-10-07). */
    loadTabData(tab) {
      let firstMap = null
      // P-IA: 시장·발굴 탭은 라이브 시장 데이터(시장상태바·시장맵) + AI 스냅샷(phaseSignals용) 공유.
      // '오늘' 탭도 시장 한 줄 표시를 위해 marketData 로드 (후보/적중률은 컴포넌트가 자체 fetch).
      if ((tab === 'today' || tab === 'market' || tab === 'discover') && !this.dataLoaded.market) {
        // 스태거 발사 — 같은 KIS 창구로 몰리지 않게 500ms 간격(순서·간격 보존).
        // 시장맵(섹터 시세 Batch)이 가장 무거우므로 가장 먼저, AI 전략은 뒤로.
        firstMap = this.loadMarketMap()
        setTimeout(() => this.loadAiStrategy(), 500)   // phaseSignals(pre/post)용 aiTopPicks
        this.dataLoaded.market = true
      }
      // 발굴 탭 진입 — 현재 선택된 리스트 서브탭만 lazy 로드 (낙폭과대 스캔이 무거워 안 볼 땐 호출 안 함).
      // 모멘텀 TOP10 은 오늘 탭으로 일원화되어 발굴에선 미사용.
      if (tab === 'discover') {
        // 목록 그룹일 때만 리스트 lazy 로드(심화=종합판단 기본 진입 시 불필요한 호출 방지).
        if (this.discoverGroup === 'list') this.ensureDiscoverListLoaded(this.discoverListTab)
        this.refreshSectorStrength()   // 상단 '덜 빠지는 섹터' 배지(1h 캐시, 1회)
      }
      return firstMap
    },

    // ---- 뉴스 로딩 (공용) ----
    async loadNews() {
      try {
        let nd = null
        try {
          const res = await withTimeout(newsAPI.getTodayNews(), 10000)
          nd = this.extractData(res)
        } catch { /* 실패 */ }
        if (!Array.isArray(nd) || nd.length === 0) {
          try {
            const fallback = await newsAPI.getRecentNews()
            nd = this.extractData(fallback) || []
          } catch { nd = [] }
        }
        this.newsData = Array.isArray(nd) ? nd.slice(0, 10) : []
      } catch {
        this.newsData = []
      }
    },

    // ---- 오늘의 핵심 요약 로드 ----
    async loadTodaySummary() {
      // 관심종목
      try {
        const res = await watchlistAPI.getList()
        const list = this.extractData(res)
        this.watchlistItems = Array.isArray(list) ? list : []
        // 리스크 상태
        if (this.watchlistItems.length) {
          const codes = this.watchlistItems.map(w => w.stockCode)
          try {
            const riskRes = await watchlistAPI.getRiskStatus(codes)
            this.watchlistRisks = this.extractData(riskRes) || {}
          } catch { this.watchlistRisks = {} }
        }
      } catch { this.watchlistItems = [] }
      // 차트 패턴 스캔 — watchlist 우선, 비었으면 거래량 상위 fallback (모두 fire-and-forget)
      this.loadChartSignals()
      // 오늘 강세 섹터
      this.loadStrongSectors()

      // 발굴 리스트 — 발굴 탭을 보고 있을 때만, 목록 그룹의 현재 트랙만 로드 (나머지는 탭·서브탭 전환 시 lazy 로드).
      // 발굴 첫 화면이 목록이 되면서(2026-11-19) 탭 조건이 없으면 '오늘' 탭만 봐도 저평가 목록을 미리 읽게 된다 — 보는 화면만 읽는다.
      // (모멘텀 종합추천은 오늘 탭으로 일원화 — 여기서 미로드)
      if (this.activeGnbTab === 'discover' && this.discoverGroup === 'list') this.ensureDiscoverListLoaded(this.discoverListTab)

      // 수급 현황 패널
      this.loadSupplyPanel()

      // 시간대별 추가 데이터
      this.phaseLoading = true
      try {
        await this.loadPhaseData()
      } catch { /* ignore */ }
      this.phaseLoading = false
    },

    async loadPhaseData() {
      this.phaseQuotes = {}   // 다시 불러올 때 등락률도 새로 받는다
      // 외국인 TOP 5 (장 전 + 장 후 공통)
      try {
        const res = await investorAPI.getTopTrades('FOREIGN', 'BUY', 5)
        this.investorTop5 = this.extractData(res) || []
        this.phaseFailed = false
      } catch {
        this.investorTop5 = []
        this.phaseFailed = true
      }

      const phase = this.currentPhaseKey
      if (phase === 'post') {
        // 장 후: 봇 성과
        try {
          const res = await paperTradingAPI.getStatistics()
          // 계좌 누적 통계다 — '오늘 결산' 안에서 누적이라고 말한다(손익비 필드는 응답에 없다)
          const bot = botSummarySignal(this.extractData(res))
          this.postMarketData = bot ? [bot] : []
        } catch { this.postMarketData = [] }
      }
      this.loadPhaseQuotes(this.phaseSignalCodes)
    },

    goToStock(code) {
      if (code) this.$router.push(`/stock/${code}`)
    },

    // 시간대 카드 등락률 — 시세 단일 경로(StockPriceService)로 받은 종목만. 실패한 종목은 비워 둔다(옛 값 금지).
    async loadPhaseQuotes(codes) {
      const missing = (codes || []).filter(c => !(c in this.phaseQuotes))
      if (!missing.length) return
      const results = await Promise.allSettled(missing.map(c => Promise.resolve().then(() => stockAPI.getStockPrice(c))))
      const next = { ...this.phaseQuotes }
      results.forEach((r, i) => {
        const d = r.status === 'fulfilled' ? this.extractData(r.value) : null
        next[missing[i]] = { changeRate: d && d.changeRate != null ? d.changeRate : null }
      })
      this.phaseQuotes = next
    },

    // ---- 관심종목 목표 매수가 알림 설정 (기존 백엔드 checkWatchlistAlerts 파이프 재사용) ----
    startEditTarget(item) {
      this.editingWatchId = item.id
      this.editingTargetInput = item.targetPrice != null ? String(item.targetPrice) : ''
    },
    cancelEditTarget() {
      this.editingWatchId = null
      this.editingTargetInput = ''
    },
    async saveTarget(item) {
      const price = Number(String(this.editingTargetInput).trim())
      if (!isFinite(price) || price <= 0) { this.cancelEditTarget(); return }
      try {
        // 목표 매수가 = 현재가가 목표가 '이하'로 내려오면 알림(BELOW). 백엔드 WatchlistService.updateAlert 저장 →
        // 장중 5분 크론(checkWatchlistAlerts)이 도달 시 텔레그램 발송(신규 알림 경로 안 만듦 — 기존 재사용).
        const res = await watchlistAPI.setAlert(item.id, price, 'BELOW')
        const updated = this.extractData(res)
        // 전체 reload 대신 해당 항목만 로컬 반영 (updated 없으면 입력값).
        item.targetPrice = updated && updated.targetPrice != null ? updated.targetPrice : price
        item.alertCondition = 'BELOW'
        item.alertTriggered = false
      } catch (e) {
        // 실패 시 조용히 — 편집만 닫음 (토스트는 상위 인터셉터가 처리)
      } finally {
        this.cancelEditTarget()
      }
    },

    // ---- 종목 선택 → 상세 페이지 이동 ----
    onStockSelect(stock) {
      if (stock?.stockCode) {
        this.$router.push(`/stock/${stock.stockCode}`)
      }
    },

    // ---- helpers ----
    extractData(res) {
      if (!res?.data) return null
      return res.data.data !== undefined ? res.data.data : res.data
    },
    hasData(d) {
      if (!d) return false
      if (Array.isArray(d)) return d.length > 0
      if (typeof d === 'object') return Object.keys(d).length > 0
      return true
    },
    hasSectorData(arr) {
      if (!Array.isArray(arr) || arr.length === 0) return false
      return arr.some(s => s.sectorName || (s.totalTradingValue && s.totalTradingValue > 0))
    },
    hasSectorChangeRate(arr) {
      if (!Array.isArray(arr) || arr.length === 0) return false
      return arr.some(s => s.changeRate && s.changeRate !== 0)
    },
    flattenInvestorMap(data) {
      if (!data) return []
      if (Array.isArray(data)) return data.length > 0 ? data : []
      if (typeof data === 'object') {
        const merged = []
        const seen = new Set()
        for (const [key, arr] of Object.entries(data)) {
          if (Array.isArray(arr)) {
            for (const item of arr) {
              const id = item.stockCode || JSON.stringify(item)
              if (!seen.has(id)) {
                seen.add(id)
                merged.push(item)
              }
            }
          }
        }
        return merged
      }
      return []
    },
    async loadSupplyPanel() {
      // 패널 즉시 노출 (v-if 통과) — 데이터는 비동기 도착 후 갱신.
      // 기존 직렬 await 3회 누적 지연 동안 v-if 가 false 라 메뉴 자체가 늦게 떴음.
      if (!this.supplyPanelData) {
        this.supplyPanelData = { daily: [], consecutive: [], consecutiveThrough: null, rallySignal: null, state: 'loading', consecutiveFailed: false }
      }
      try {
        // 3개 호출 병렬화 — 직렬 누적 시간 제거 (consecutive-buy 가 캐시 콜드면 특히 느렸음)
        const [consRes, fRes, iRes] = await Promise.allSettled([
          investorAPI.getAllConsecutiveBuy(2),
          investorAPI.getTopTradesRealtime('FOREIGN', 10)
            .catch(() => investorAPI.getTopTrades('FOREIGN', 'BUY', 10)),
          investorAPI.getTopTradesRealtime('INSTITUTION', 10)
            .catch(() => investorAPI.getTopTrades('INSTITUTION', 'BUY', 10))
        ])

        // consecutive 응답은 Map<String, List<...>> 형태일 수 있어 flatten 필요.
        // 기존엔 raw 를 array 로 가정하고 .map() 호출 → 객체일 때 빈 catch 진입해 "로딩 중..." 표시.
        let consecutive = []
        const consecutiveFailed = consRes.status !== 'fulfilled'
        if (!consecutiveFailed) {
          const cd = this.extractData(consRes.value)
          consecutive = this.flattenInvestorMap(cd)
        }

        // 당일 순매수 금액 — realtime(Redis L2 + KIS 워머) 우선, 미스 시 DB 폴백.
        // KisInvestorDataCollector 일배치는 16시 cron 이라 장중 DB 는 비거나 어제자.
        // 실패·빈 응답은 null(utils/marketDataLabels.topNetSum) — 0 으로 채우면 "+0억"(균형)으로 보인다(2026-10-03)
        const fData = fRes.status === 'fulfilled' ? this.extractData(fRes.value) : null
        const iData = iRes.status === 'fulfilled' ? this.extractData(iRes.value) : null
        const foreignNet = topNetSum(fData)
        const instNet = topNetSum(iData)

        // 사실만 적는다(2026-10-02): 외국인 3일+ 연속 순매수 종목 수.
        // 예전엔 위 합계(순매수 상위 10종목의 합 — 늘 +)를 '외국인 순매수'로 보고 "진짜 반등 가능성"/"순매도 — 주의"를 갈랐다.
        // 합계가 구조적으로 + 라 순매도 분기는 닿지 않았고, 3일 연속 종목이 하나만 있어도 늘 '진짜 반등'이었다(검증된 적 없는 판정).
        const foreign3Day = consecutive.filter(c => c.investorType === 'FOREIGN' && (c.consecutiveDays || 0) >= 3).length
        const rallySignal = foreign3Day > 0
          ? { type: 'info', message: `외국인 3일+ 연속 순매수 ${foreign3Day}종목` }
          : null

        this.supplyPanelData = {
          daily: [
            { type: 'foreign', label: '외국인 상위 10', amount: foreignNet == null ? null : Math.round(foreignNet), basis: supplyBasisLabel(fData) },
            { type: 'inst', label: '기관 상위 10', amount: instNet == null ? null : Math.round(instNet), basis: supplyBasisLabel(iData) }
          ],
          consecutive,
          totalNote: supplyTotalNote([fData, iData]),
          consecutiveThrough: consecutiveThroughLabel(consecutive),
          rallySignal,
          state: 'ready',
          consecutiveFailed
        }
        // 받았는지 — 세 호출 중 하나라도 응답을 받았으면(빈 목록도 응답이다 — 10시 전 기관 순위는 비는 게 정상)
        return !consecutiveFailed || fData != null || iData != null
      } catch (e) {
        this.supplyPanelData = { daily: [], consecutive: [], consecutiveThrough: null, rallySignal: null, state: 'ready', consecutiveFailed: true }
        return false
      }
    },
    getScoreBreakdown(rec) {
      // 종합 추천 = 4 카테고리 (실적·수급·기술·섹터). 저평가/AI전략 별도 트랙.
      const items = [
        { key: 'earn', label: '실적', raw: rec.earnings, color: '#22c55e' },
        { key: 'supply', label: '수급', raw: rec.supplyDemand, color: '#3b82f6' },
        { key: 'tech', label: '기술적', raw: rec.technical, color: '#f59e0b' },
        { key: 'sector', label: '섹터', raw: rec.sectorMomentum, color: '#ef4444' },
      ]
      return items.map(item => ({
        ...item,
        score: item.raw != null && item.raw >= 0 ? item.raw : -1,
        isNA: item.raw == null || item.raw < 0
      }))
    },
    getValueScoreBreakdown(rec) {
      // 저평가 4 항목 분해 — PBR(8) + ROE×(1/PBR)(5) + 부채비율(4) + 흑자+자본(3) = 20점 만점.
      return [
        { key: 'pbr', label: 'PBR', score: rec.valuePbrScore || 0, max: 8, color: '#06b6d4',
          tooltip: 'PBR ≤ 0.7 → 8점 / ≤ 1.0 → 6점 / ≤ 1.5 → 4점 / ≤ 2.0 → 2점' },
        { key: 'roe', label: 'ROE/PBR', score: rec.valueRoeCombinedScore || 0, max: 5, color: '#8b5cf6',
          tooltip: 'ROE × (1/PBR) — 마법공식 변형. ≥15 → 5점, ≥10 → 4점, ≥7 → 3점, ≥4 → 1점' },
        { key: 'debt', label: '부채율', score: rec.valueDebtScore || 0, max: 4, color: '#10b981',
          tooltip: '부채비율 ≤ 50% → 4점 / ≤ 100% → 3점 / ≤ 200% → 1점' },
        { key: 'profit', label: '흑자', score: rec.valueProfitEquityScore || 0, max: 3, color: '#f59e0b',
          tooltip: '영업이익 + 자본총계 모두 양수 → 3점 (재무 안정성)' },
      ]
    },
    getGrowthScoreBreakdown(rec) {
      // 성장 3 항목 — 매출성장(7) + 이익성장(8) + PEG(5) = 20점 만점.
      return [
        { key: 'rev', label: '매출성장', score: rec.growthRevScore || 0, max: 7, color: '#06b6d4',
          tooltip: '매출성장률 ≥30% → 7점 / ≥20 → 5 / ≥10 → 3 / ≥0 → 1' },
        { key: 'profit', label: '이익성장', score: rec.growthProfitScore || 0, max: 8, color: '#8b5cf6',
          tooltip: '순이익성장률 ≥50% → 8점 / ≥30 → 6 / ≥15 → 4 / ≥0 → 2' },
        { key: 'peg', label: 'PEG', score: rec.growthPegScore || 0, max: 5, color: '#10b981',
          tooltip: 'PEG(PER/EPS성장률) ≤0.7 → 5점 / ≤1.0 → 4 / ≤1.5 → 2 / ≤2.0 → 1 (낮을수록 저평가 성장주)' },
      ]
    },
    getOversoldScoreBreakdown(rec) {
      // 낙폭과대 반등 3 항목 — RSI과매도(8) + 낙폭/이격도(7) + 반등조짐(5) = 20점 만점.
      return [
        { key: 'rsi', label: 'RSI과매도', score: rec.oversoldRsiScore || 0, max: 8, color: '#06b6d4',
          tooltip: 'RSI ≤25 → 8점 / ≤30 → 6 / ≤35 → 4 / ≤40 → 2 (낮을수록 과매도)' },
        { key: 'drop', label: '낙폭', score: rec.oversoldDropScore || 0, max: 7, color: '#8b5cf6',
          tooltip: 'MA20 대비 이격도 ≤-25% → 7점 / ≤-18 → 5 / ≤-12 → 3 / ≤-5 → 1 (많이 빠질수록)' },
        { key: 'rebound', label: '반등조짐', score: rec.oversoldReboundScore || 0, max: 5, color: '#10b981',
          tooltip: '당일 양봉 +3, 거래량 20일평균 ×1.5↑ +2 (돌아서는 신호)' },
      ]
    },
    getRecGradeClass(score, validCount) {
      if (validCount != null && validCount < 3) return 'grade-low-confidence'
      if (score >= 75) return 'grade-strong'
      if (score >= 60) return 'grade-buy'
      if (score >= 40) return 'grade-hold'
      return 'grade-exclude'
    },
    getRecGradeLabel(score, validCount) {
      if (validCount != null && validCount < 3) return '⚠ 데이터부족'
      if (score >= 75) return '🔴 강력매수'
      if (score >= 60) return '🟡 매수고려'
      if (score >= 40) return '⚪ 관망'
      return '🔵 제외'
    },
    getChangeClass(rate) {
      if (rate == null) return ''
      return Number(rate) >= 0 ? 'positive' : 'negative'
    },
    formatChange(rate) {
      if (rate == null) return '-'
      const n = Number(rate)
      return (n >= 0 ? '+' : '') + n.toFixed(2)
    },
    formatNewsTime(dateStr) {
      if (!dateStr) return ''
      try {
        const d = new Date(dateStr)
        const now = new Date()
        const diff = now - d
        if (diff < 3600000) return Math.floor(diff / 60000) + '분 전'
        if (diff < 86400000) return Math.floor(diff / 3600000) + '시간 전'
        return d.toLocaleDateString('ko-KR', { month: 'short', day: 'numeric' })
      } catch { return '' }
    },

    /** 시장 상태 응답의 휴장 판정을 날짜와 함께 기억한다 — 칸이 없으면 기존 판정을 그대로 둔다(실패로 지우지 않는다). */
    noteClosedToday(raw, nowMs = Date.now()) {
      const closed = closedTodayFromStatus(raw)
      if (closed !== null) {
        const startsAt = raw && typeof raw.tradingStartsAt === 'string' ? raw.tradingStartsAt : undefined
        this.closedTodayInfo = startsAt ? { date: kstDateOf(nowMs), closed, startsAt } : { date: kstDateOf(nowMs), closed }
      }
    },

    /**
     * 오늘 휴장 판정이 없으면(날짜가 바뀌었거나 아직 못 받음) 시장 상태를 한 번 묻는다 — 발굴 탭처럼 상태를 다시 읽지 않는 화면을 열어
     * 둔 채 날짜가 바뀌어도 전날 판정이 남지 않게(2026-10-19). 실패하면 10분 뒤 다시.
     */
    async _refreshClosedTodayIfStale() {
      const today = kstDateOf(Date.now())
      if (this.closedTodayInfo && this.closedTodayInfo.date === today) return
      const now = Date.now()
      if (this._closedTodayAskedAt && now - this._closedTodayAskedAt < 600_000) return
      this._closedTodayAskedAt = now
      try {
        const res = await withTimeout(marketAPI.getStatus(), 10000)
        this.noteClosedToday(this.extractData(res))
      } catch { /* 10분 뒤 다시 */ }
    },

    // Section B: 시장 지도 (V2 → Java, changeRate 검증 포함)
    /** 오늘 탭 시장 한 줄만 — 시장 상태 1콜(시장 지도의 5콜 중 하나와 같은 변환). 실패면 줄을 숨긴다(옛 값을 지금 값처럼 두지 않는다). */
    async loadMarketLine() {
      try {
        const res = await withTimeout(marketAPI.getStatus(), 10000)
        const raw = this.extractData(res)
        this.noteClosedToday(raw)
        const line = transformMarketData(raw)
        this.marketData = line || {}
        return line != null
      } catch {
        this.marketData = {}
        return false
      }
    },

    async loadMarketMap() {
      try {
        this.sections.marketMap.loading = true
        this.sections.marketMap.error = false
        // 선행 섹터·USD/KRW 는 부르지 않는다(2026-10-07) — 시장 지도 컴포넌트는 globalData 에서 나스닥 선물만 쓰고(상태 바),
        // 두 값은 시장지표 탭이 없어진 뒤 받아서 버리기만 했다(60초마다 2콜).
        const [sectorRes, marketRes, nasdaqRes] = await Promise.allSettled([
          withTimeout(sectorAPI.getSectorTrading('TODAY'), 15000).catch(() => null),
          withTimeout(marketAPI.getStatus(), 10000),
          withTimeout(tradingIndicatorAPI.getNasdaqFutures(), 10000)
        ])
        let sectorArr = []
        if (sectorRes.status === 'fulfilled' && sectorRes.value) {
          const d = this.extractData(sectorRes.value)
          const arr = Array.isArray(d) ? d : (d?.sectors || [])
          if (this.hasSectorData(arr)) {
            sectorArr = arr
          }
        }
        this.sectorData = sectorArr
        let transformed = null
        if (marketRes.status === 'fulfilled') {
          const d = this.extractData(marketRes.value)
          this.noteClosedToday(d)
          transformed = transformMarketData(d)
          this.marketData = transformed || {}
        } else {
          this.marketData = {}
        }
        // globalData를 한번에 새 객체로 할당 (Vue 반응성 보장)
        const newGlobalData = { nasdaqFutures: null }
        if (nasdaqRes.status === 'fulfilled') {
          const d = this.extractData(nasdaqRes.value)
          newGlobalData.nasdaqFutures = (d && d.price) ? d : null
        }
        this.globalData = newGlobalData
        // 받았는지 — 섹터·시장 상태·나스닥 선물 중 하나라도 화면에 쓸 값이 왔으면
        return sectorArr.length > 0 || transformed != null || newGlobalData.nasdaqFutures != null
      } catch {
        this.sectorData = []
        this.marketData = {}
        this.globalData = {}
        this.sections.marketMap.error = true
        return false
      } finally {
        this.sections.marketMap.loading = false
      }
    },

    // Section A: AI 전략 (V2 → Java, 3초 타임아웃)
    async loadAiStrategy() {
      try {
        this.sections.aiStrategy.loading = true
        this.sections.aiStrategy.error = false
        try {
          const res = await withTimeout(aiStrategyAPI.getLatest(), 15000)
          const d = this.extractData(res)
          const hasStocks = d?.strategies && Object.values(d.strategies).some(arr => arr && arr.length > 0)
          if (hasStocks) { this.aiStrategyData = d; return }
        } catch (e) { /* API 실패 */ }
        this.sections.aiStrategy.error = true
      } catch {
        this.aiStrategyData = null
        this.sections.aiStrategy.error = true
      } finally {
        this.sections.aiStrategy.loading = false
      }
    },

    // [제거] loadSmartMoney — dashboard에 SectionSmartMoney 위젯 없음.
    //       ResearchPage가 자체 loadSmartMoney를 가지고 있어 정보는 그쪽에서 표시됨.
    //       이 dashboard에서 호출하던 KIS API 4종은 헛호출이라 제거.

    // Section D: AI 리서치 (V2 → Java, 3초 타임아웃)
    async loadResearch() {
      try {
        this.sections.research.loading = true
        this.sections.research.error = false
        const screenerRes = await withTimeout(
          screenerAPI.getSummary(), 15000
        ).catch(() => null)
        const sd = screenerRes ? this.extractData(screenerRes) : null
        const hasScreener = sd && (sd.magicFormula?.length || sd.lowPeg?.length || sd.turnaround?.length)
        this.screenerData = hasScreener ? sd : {}
      } catch {
        this.screenerData = {}
        this.sections.research.error = true
      } finally {
        this.sections.research.loading = false
      }
    },

    setupKeyboardShortcut() {
      this._onKeydown = (e) => {
        if ((e.ctrlKey || e.metaKey) && e.key === 'k') {
          e.preventDefault()
          this.showSearch = true
        }
        if (e.key === 'Escape') {
          this.showSearch = false
        }
      }
      window.addEventListener('keydown', this._onKeydown)
    },

    removeKeyboardShortcut() {
      window.removeEventListener('keydown', this._onKeydown)
    }
  }
}
</script>

<style scoped>
.v2-dashboard {
  min-height: 100vh;
  background: linear-gradient(180deg, var(--bg-hub-top, #0f0f1a) 0%, #1a1a2e 40%, #16213e 100%);
  color: white;
}

.v2-content {
  max-width: 1400px;
  margin: 0 auto;
  padding: 20px 24px 60px;
}

.freshness-bar {
  display: flex;
  justify-content: flex-end;
  margin: -8px 0 12px;
}
@media (max-width: 480px) {
  .freshness-bar { margin: -4px 0 10px; justify-content: center; }
}

/* ===== 분석 서브탭 ===== */
.sub-tabs {
  display: flex;
  gap: 4px;
  background: rgba(255,255,255,0.04);
  padding: 4px;
  border-radius: 12px;
  margin-bottom: 20px;
  overflow-x: auto;
}
/* 발굴 네비 — 목록·심화 단추를 한 줄에(2026-12-28, 예전엔 두 줄이라 목록이 그만큼 아래로 밀렸다) */
.discover-nav { display: flex; gap: 6px; }
.discover-nav .sub-tabs { margin-bottom: 0; }
.sub-group-label {
  flex: 0 0 auto; align-self: center; white-space: nowrap;
  font-size: 11px; font-weight: 700; opacity: 0.5; padding: 0 8px 0 4px;
}
.sub-tab-btn {
  padding: 8px 16px;
  border: none;
  background: transparent;
  color: rgba(255,255,255,0.5);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  border-radius: 9px;
  transition: all 0.2s;
  white-space: nowrap;
}
.sub-tab-btn:hover {
  color: rgba(255,255,255,0.75);
  background: rgba(255,255,255,0.04);
}
.sub-tab-btn.active {
  background: rgba(102,126,234,0.18);
  color: #a5b4fc;
  font-weight: 600;
}
/* 💎저평가 시가총액 크기 선택(2026-11-19) — 서브탭보다 한 단계 작은 단추(목록 안의 보기 선택). 좁은 화면에선 줄바꿈 */
.value-size-chips { display: flex; flex-wrap: wrap; gap: 6px; margin: 0 0 12px; }
.value-size-chip {
  padding: 5px 12px;
  border: 1px solid var(--border-light, rgba(255,255,255,0.1));
  background: transparent;
  color: rgba(255,255,255,0.6);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  border-radius: 5px;
  transition: all 0.15s;
  white-space: nowrap;
}
.value-size-chip:hover { color: rgba(255,255,255,0.85); background: rgba(255,255,255,0.04); }
.value-size-chip.active {
  background: #242b3b;
  border-color: #3a4460;
  color: #c5c9ff;
  font-weight: 600;
}
/* 크기(하나만 고른다)와 다른 축(켜고 끈다)이라 조금 띄운다 */
.value-tradable-chip { margin-left: 8px; }
.rec-net { font-weight: 600; }
.rec-net.positive { color: var(--stock-up, #f87171); }
.rec-net.negative { color: var(--stock-down, #60a5fa); }
.rec-multiples.rec-dividend { color: #6ee7b7; }
.rec-multiples.rec-traded-thin { color: #fbbf24; }   /* .rec-multiples 가 뒤에 있어 한 클래스로는 회색으로 덮인다 */
.value-size-chip:focus-visible { outline: 2px solid var(--primary-start, #8b93ff); outline-offset: 1px; }
.embedded-content {
  min-height: 400px;
}

/* ===== 섹터 동향 통합 카드 (거래대금 ↔ 시장지도 토글) ===== */
.sector-combined { display: flex; flex-direction: column; gap: 8px; }
.sector-view-toggle {
  display: flex; gap: 4px;
  background: rgba(255,255,255,0.04);
  padding: 4px;
  border-radius: 10px;
  align-self: flex-start;
}
.sector-toggle-btn {
  padding: 6px 14px;
  border: none;
  background: transparent;
  color: rgba(255,255,255,0.55);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  border-radius: 7px;
  transition: all 0.15s;
}
.sector-toggle-btn:hover { color: rgba(255,255,255,0.85); }
.sector-toggle-btn.active {
  background: rgba(102,126,234,0.18);
  color: #a5b4fc;
}

/* ===== 시장 상태 바 ===== */
.market-status-bar {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 10px 16px;
  background: rgba(255,255,255,0.03);
  border: 1px solid rgba(255,255,255,0.06);
  border-radius: 10px;
  flex-wrap: wrap;
}
.market-status-bar.skeleton { justify-content: center; color: rgba(255,255,255,0.5); font-size: 13px; }
.msb-item { display: flex; align-items: center; gap: 6px; }
.msb-label { font-size: 12px; color: rgba(255,255,255,0.6); font-weight: 600; }
.msb-value { font-size: 14px; font-weight: 700; color: rgba(255,255,255,0.8); }
.msb-item.positive .msb-value { color: #ef4444; }
.msb-item.negative .msb-value { color: #3b82f6; }
.msb-divider { width: 1px; height: 16px; background: rgba(255,255,255,0.1); }
.msb-basis { font-size: 11px; color: var(--text-muted); }

/* ===== 오늘의 신호 ===== */
.signal-list { display: flex; flex-direction: column; gap: 8px; }
.signal-card {
  display: flex; align-items: center; gap: 12px;
  padding: 12px; border-radius: 10px; cursor: pointer;
  background: rgba(255,255,255,0.03); border: 1px solid rgba(255,255,255,0.06);
  transition: all 0.15s;
}
.signal-card:hover { background: rgba(255,255,255,0.06); }
.signal-card.hot { border-left: 3px solid #ef4444; }
.signal-card.radar { border-left: 3px solid #f59e0b; }
.sig-badge { font-size: 11px; font-weight: 700; white-space: nowrap; }
.sig-info { flex: 1; min-width: 0; }
.sig-name { font-size: 14px; font-weight: 600; color: rgba(255,255,255,0.9); display: block; }
.sig-reason { font-size: 12px; color: rgba(255,255,255,0.6); }
.sig-right { font-size: 13px; font-weight: 700; }
.empty-signal { text-align: center; padding: 32px 16px; color: rgba(255,255,255,0.5); font-size: 13px; }
.empty-signal::before { content: '📭'; display: block; font-size: 28px; margin-bottom: 8px; opacity: 0.6; }

/* 추세눌림(보조) — 미검증 시그널 배너 + 섹터 상대강도 배지 */
.unverified-banner {
  margin: 4px 0 12px; padding: 8px 12px; border-radius: 8px;
  background: rgba(245, 158, 11, 0.12); border: 1px solid rgba(245, 158, 11, 0.4);
  color: #fbbf24; font-size: 12px; line-height: 1.5;
}
.sector-strength-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-bottom: 12px; }
.sector-strength-label { font-size: 12px; color: rgba(255,255,255,0.5); margin-right: 2px; }
.sector-strength-badge {
  font-size: 12px; padding: 3px 8px; border-radius: 12px;
  background: rgba(255,255,255,0.06); border: 1px solid rgba(255,255,255,0.1);
}
.sector-strength-badge.positive { color: #f87171; }
.sector-strength-badge.negative { color: #60a5fa; }

/* ===== 섹터 기회 발굴 (수급 주도 섹터 × 유망 종목) ===== */
.so-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(260px, 100%), 1fr));
  gap: 12px;
}
.so-sector-card {
  background: rgba(255,255,255,0.03);
  border: 1px solid rgba(255,255,255,0.08);
  border-radius: 12px;
  padding: 12px;
}
.so-sector-head {
  display: flex; justify-content: space-between; align-items: center;
  padding-bottom: 8px;
  border-bottom: 1px solid rgba(255,255,255,0.06);
  margin-bottom: 8px;
}
.so-sector-name { font-size: 14px; font-weight: 700; color: rgba(255,255,255,0.9); }
.so-sector-rate { font-size: 13px; font-weight: 700; }
.so-picks { display: flex; flex-direction: column; gap: 6px; }
.so-pick-row {
  display: flex; gap: 10px; align-items: flex-start;
  padding: 8px; border-radius: 8px;
  background: rgba(255,255,255,0.02);
  cursor: pointer;
  transition: background 0.15s;
}
.so-pick-row:hover { background: rgba(255,255,255,0.06); }
.so-pick-rank {
  font-size: 11px; font-weight: 700; color: rgba(255,255,255,0.6);
  padding-top: 2px; min-width: 20px;
}
.so-pick-main { flex: 1; min-width: 0; }
.so-pick-name-row {
  display: flex; justify-content: space-between; align-items: center;
  margin-bottom: 2px;
}
.so-pick-name { font-size: 13px; font-weight: 600; color: rgba(255,255,255,0.9); }
.so-pick-score {
  font-size: 11px; font-weight: 700;
  color: #4ade80;
  background: rgba(74,222,128,0.12);
  padding: 1px 6px; border-radius: 8px;
}
.so-pick-meta {
  display: flex; gap: 8px; align-items: baseline;
  font-size: 11px; color: rgba(255,255,255,0.5);
  margin-bottom: 4px;
}
.so-pick-price { color: rgba(255,255,255,0.65); }
.so-pick-tags { display: flex; flex-wrap: wrap; gap: 4px; }
.so-tag {
  font-size: 11px;
  padding: 1px 6px; border-radius: 6px;
  background: rgba(255,255,255,0.06);
  color: rgba(255,255,255,0.6);
}

/* ===== AI 종합 추천 ===== */
.rec-data-time {
  font-size: 11px; font-weight: 600; color: rgba(255,255,255,0.5);
  padding: 2px 8px; border-radius: 4px;
  background: rgba(34,197,94,0.1);
}
.rec-data-time.is-cached {
  background: rgba(245,158,11,0.1); color: #f59e0b;
}
/* 목록 카드 안쪽 여백(2026-12-28) — 공용 .section-card 는 배경·테두리만 준다. 여백이 없어 제목과 줄이 테두리에 붙어 있었다.
   SectionLeaders 의 바깥 요소도 이 규칙을 받는다(scoped 는 자식 컴포넌트의 뿌리까지 닿는다) */
.top-rec.section-card,
.today-signals.section-card,
.watchlist-summary.section-card,
.supply-panel.section-card,
.strong-sectors.section-card,
.chart-signals.section-card { padding: 16px 18px; }
/* 접힌 관심종목 — 제목 한 줄뿐이라 밑줄과 아래 여백이 빈 칸으로 보인다 */
.watchlist-summary .section-title-row:last-child { margin-bottom: 0; padding-bottom: 0; border-bottom: 0; }
.rec-list { display: flex; flex-direction: column; gap: 6px; }
/* 순위 · 이름과 배수 · 항목 점수 · 점수와 가격을 옆으로 놓는다(2026-12-28) — 점수 칸에 전부 세로로 쌓아 한 종목이 180px 였다 */
.rec-card {
  display: grid; grid-template-columns: auto minmax(0, 1fr) auto auto; grid-template-rows: auto 1fr;
  align-items: center; column-gap: 14px; row-gap: 2px;
  padding: 10px 14px; border-radius: 10px; cursor: pointer;
  background: rgba(255,255,255,0.03); border: 1px solid rgba(255,255,255,0.06);
  transition: all 0.15s;
}
.rec-card:hover { background: rgba(255,255,255,0.06); border-color: rgba(255,255,255,0.12); }
.rec-rank {
  grid-area: 1 / 1 / 3 / 2;
  font-size: 14px; font-weight: 800; color: #f59e0b;
  min-width: 28px; text-align: center;
  position: relative;
}
.rec-card:first-child .rec-rank { color: #ef4444; }
/* 장중 실시간 추적 인디케이터 — 트래커 위젯 흡수 */
.rec-live-dot {
  display: inline-block;
  width: 6px; height: 6px; border-radius: 50%;
  background: #4ade80;
  margin-left: 3px;
  vertical-align: middle;
  animation: rec-pulse 2s infinite;
}
@keyframes rec-pulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.4; transform: scale(0.85); }
}
/* 단기/중장기 부가 점수 — 상세 페이지와 매칭 */
.rec-score-detail {
  font-size: 11px; color: rgba(255,255,255,0.5);
  font-weight: 500; margin-left: 4px; white-space: nowrap;
}
.rec-info { grid-area: 1 / 2 / 3 / 3; min-width: 0; }
.rec-name { font-size: 14px; font-weight: 600; color: rgba(255,255,255,0.9); display: block; }
.rec-multiples { display: block; font-size: 12px; color: rgba(255,255,255,0.65); margin-top: 2px; font-variant-numeric: tabular-nums; }
.rec-tags { display: flex; gap: 4px; flex-wrap: wrap; margin-top: 3px; }
.rec-tag {
  font-size: 11px; padding: 1px 6px; border-radius: 4px;
  background: rgba(102,126,234,0.12); color: #8b9cf7; font-weight: 600;
}
/* ⚠ 경고 꼬리표(위험 공시·과열) — '오늘' 카드(.cc-tag-warn)와 같은 적색 톤 */
.rec-tag-warn { background: rgba(248,113,113,0.14); color: #fca5a5; }
.rec-score-area { display: contents; }   /* 안의 세 덩이(점수·항목·가격)를 카드 격자에 바로 놓는다 */
.rec-score-head { grid-area: 1 / 4 / 2 / 5; min-width: 104px; display: flex; align-items: baseline; justify-content: flex-end; gap: 3px; line-height: 1.3; }
.rec-delta { font-size: 11px; font-weight: 700; padding: 0 3px; border-radius: 3px; }
.rec-delta.positive { color: #ef4444; background: rgba(239,68,68,0.1); }
.rec-delta.negative { color: #3b82f6; background: rgba(59,130,246,0.1); }
/* 등급 기준선 범례 */
.rec-legend { display: flex; justify-content: center; gap: 12px; padding: 8px 0 4px; border-top: 1px solid rgba(255,255,255,0.06); margin-top: 8px; }
.rec-legend-item { font-size: 11px; color: rgba(255,255,255,0.55); display: flex; align-items: center; gap: 4px; }
.legend-dot { width: 8px; height: 8px; border-radius: 2px; }
.legend-dot.grade-strong { background: #ef4444; }
.legend-dot.grade-buy { background: #f59e0b; }
.legend-dot.grade-hold { background: rgba(255,255,255,0.3); }
.legend-dot.grade-exclude { background: rgba(59,130,246,0.3); }
.rec-score-num { font-size: 20px; font-weight: 800; color: rgba(255,255,255,0.9); }
.rec-score-basis { font-size: 11px; color: rgba(255,255,255,0.55); margin-left: 2px; }
.rec-grade { font-size: 11px; font-weight: 700; margin-left: 4px; }
.rec-grade.grade-strong { color: #ef4444; }
.rec-grade.grade-buy { color: #f59e0b; }
.rec-grade.grade-hold { color: rgba(255,255,255,0.5); }
.rec-grade.grade-exclude { color: #3b82f6; }
.rec-grade.grade-low-confidence { color: #f59e0b; font-size: 11px; }
.rec-bar-track { height: 4px; background: rgba(255,255,255,0.06); border-radius: 2px; margin-bottom: 4px; }
.rec-bar-fill { height: 100%; border-radius: 2px; transition: width 0.4s ease; }
.rec-bar-fill.grade-strong { background: linear-gradient(90deg, #ef4444, #f87171); }
.rec-bar-fill.grade-buy { background: linear-gradient(90deg, #f59e0b, #fbbf24); }
.rec-bar-fill.grade-hold { background: rgba(255,255,255,0.2); }
.rec-bar-fill.grade-exclude { background: rgba(59,130,246,0.3); }
/* 세부 항목별 바 */
.rec-detail-bars { grid-area: 1 / 3 / 3 / 4; width: 190px; display: flex; flex-direction: column; gap: 2px; }
.rec-detail-row { display: flex; align-items: center; gap: 4px; }
.rec-detail-label { font-size: 11px; color: rgba(255,255,255,0.55); width: 52px; text-align: right; flex-shrink: 0; white-space: nowrap; }
.rec-detail-track { flex: 1; height: 3px; background: rgba(255,255,255,0.06); border-radius: 2px; min-width: 40px; }
.rec-detail-fill { height: 100%; border-radius: 2px; transition: width 0.4s ease; }
.rec-detail-score { font-size: 11px; font-weight: 700; width: 24px; text-align: right; flex-shrink: 0; white-space: nowrap; }
.rec-detail-track.na { opacity: 0.3; }
.rec-detail-na-line { height: 1px; margin-top: 1px; background: repeating-linear-gradient(90deg, rgba(255,255,255,0.2) 0, rgba(255,255,255,0.2) 3px, transparent 3px, transparent 6px); }
.na-text { color: rgba(255,255,255,0.6); font-size: 11px; }
.rec-price-area { grid-area: 2 / 4 / 3 / 5; align-self: start; display: flex; flex-direction: column; align-items: flex-end; gap: 2px; }
.rec-current-price { font-size: 12px; color: rgba(255,255,255,0.7); font-weight: 500; }
.rec-change { font-size: 12px; font-weight: 600; display: block; text-align: right; }
.rec-price-basis { font-size: 11px; color: var(--text-muted, #8a95a3); white-space: nowrap; }
.rec-price-now { display: flex; flex-wrap: wrap; justify-content: flex-end; align-items: baseline; gap: 0 4px; }

/* ===== 수급 현황 패널 ===== */
.supply-summary { display: flex; gap: 12px; margin-bottom: 10px; }
.supply-item { flex: 1; display: flex; flex-direction: column; align-items: stretch; gap: 2px; padding: 10px 14px; border-radius: 8px; background: rgba(255,255,255,0.03); border: 1px solid rgba(255,255,255,0.06); }
.supply-label { font-size: 13px; color: rgba(255,255,255,0.5); font-weight: 600; }
.supply-amount { font-size: 16px; font-weight: 800; }
.supply-day { font-size: 12px; color: rgba(255,255,255,0.55); }
.supply-amount.positive { color: #ef4444; }
.supply-amount.negative { color: #3b82f6; }
.supply-sub-title { font-size: 11px; color: rgba(255,255,255,0.6); margin-bottom: 6px; font-weight: 600; }
.supply-consecutive { margin-top: 4px; }
.supply-stock-row { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border-radius: 8px; cursor: pointer; transition: background 0.15s; }
.supply-stock-row:hover { background: rgba(255,255,255,0.04); }
.supply-investor-badge { font-size: 11px; font-weight: 800; width: 20px; height: 20px; border-radius: 4px; display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
/* 배지 자기 배경(#331e25·#18273f) 위 4.13/4.07 로 미달 — 도메인 토큰으로 5.62/5.89 (2026-09-22 실측). */
.supply-investor-badge.foreign { background: rgba(239,68,68,0.15); color: var(--signal-buy, #f87171); }
.supply-investor-badge.inst { background: rgba(59,130,246,0.15); color: var(--signal-sell, #60a5fa); }
.supply-stock-name { flex: 1; font-size: 13px; font-weight: 600; color: rgba(255,255,255,0.85); }
.supply-days { font-size: 11px; color: rgba(255,255,255,0.6); font-weight: 600; }
.supply-basis-note { font-size: 11px; color: rgba(255,255,255,0.55); margin: -4px 0 8px; }
.supply-item-head { display: flex; justify-content: space-between; align-items: center; width: 100%; }
/* 시장 반등 인디케이터 */
.rally-indicator { display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-radius: 8px; margin-bottom: 8px; font-size: 12px; font-weight: 600; }
.rally-indicator.real { background: rgba(34,197,94,0.08); border: 1px solid rgba(34,197,94,0.2); color: #22c55e; }
.rally-indicator.fake { background: rgba(239,68,68,0.08); border: 1px solid rgba(239,68,68,0.2); color: #ef4444; }
.rally-indicator.info { background: rgba(148,163,184,0.08); border: 1px solid rgba(148,163,184,0.25); color: rgba(255,255,255,0.85); }
.rally-icon { font-size: 14px; }
.rally-text { flex: 1; }
.phase-badge { font-size: 11px; font-weight: 700; padding: 3px 10px; border-radius: 6px; }
/* 배지에만 — 같은 phase-* 클래스가 시장·발굴 탭 패널(.tab-panel)에도 붙어, 패널 전체가 배지 배경(초록 15%)과
   배지 글자색으로 칠해져 있었다(2026-10-01). */
.phase-badge.phase-pre { background: rgba(245,158,11,0.15); color: #f59e0b; }
.phase-badge.phase-during { background: rgba(34,197,94,0.15); color: #22c55e; }
.phase-badge.phase-post { background: rgba(102,126,234,0.15); color: #8b9cf7; }
.signal-card.global { border-left: 3px solid #8b5cf6; }
.signal-card.ai { border-left: 3px solid #3b82f6; }
.signal-card.investor { border-left: 3px solid #10b981; }
.signal-card.bot { border-left: 3px solid #6366f1; }
.signal-skeleton { display: flex; flex-direction: column; gap: 8px; padding: 8px 0; }
.skel-row { height: 48px; border-radius: 10px; background: rgba(255,255,255,0.04); }
.skel-bar { width: 60%; height: 12px; margin: 18px 16px; border-radius: 4px; background: rgba(255,255,255,0.08); animation: skeleton-pulse 1.5s infinite; }
@keyframes skeleton-pulse { 0%,100% { opacity: 0.5; } 50% { opacity: 0.2; } }

/* ===== 관심종목 요약 ===== */
.wl-list { display: flex; flex-direction: column; gap: 4px; }
.wl-row {
  display: flex; align-items: center; gap: 8px;
  padding: 8px 12px; border-radius: 8px; cursor: pointer;
  transition: background 0.15s;
}
.wl-row:hover { background: rgba(255,255,255,0.04); }
.wl-risk { font-size: 12px; }
.wl-risk.danger { } .wl-risk.warning { }
.wl-name { flex: 1; font-size: 13px; font-weight: 600; color: rgba(255,255,255,0.85); }
/* 종목명 버튼 — 글자 그대로 보이게 버튼 모양만 지운다(포커스 테두리는 전역 :focus-visible) */
.wl-open { background: none; border: 0; padding: 0; margin: 0; cursor: pointer; text-align: left; min-width: 0; }
.wl-open:hover { text-decoration: underline; }
.wl-price { font-size: 13px; color: rgba(255,255,255,0.6); font-variant-numeric: tabular-nums; }
.wl-change { font-size: 12px; font-weight: 700; min-width: 64px; text-align: right; white-space: nowrap; }
/* 목표 매수가 알림 (선택) */
.wl-target { display: inline-flex; align-items: center; gap: 4px; }
.wl-target-btn {
  font-size: 11px; padding: 2px 7px; border-radius: 6px; cursor: pointer;
  background: rgba(148,163,184,0.14); color: #cbd5e1; border: 1px solid rgba(148,163,184,0.2);
  white-space: nowrap;
}
.wl-target-btn.has-target { background: rgba(56,189,248,0.16); color: #7dd3fc; border-color: rgba(56,189,248,0.35); }
.wl-target-btn.save { background: rgba(56,189,248,0.2); color: #e0f2fe; border-color: rgba(56,189,248,0.4); }
.wl-target-btn.cancel { padding: 2px 6px; }
.wl-target-input {
  width: 74px; font-size: 11px; padding: 2px 6px; border-radius: 6px;
  background: rgba(0,0,0,0.25); color: #e2e8f0; border: 1px solid rgba(148,163,184,0.35);
}

/* ===== 오늘 강세 섹터 카드 ===== */
.strong-sectors .ss-disclaimer {
  font-size: 11px; color: rgba(255,255,255,0.6);
  padding: 2px 8px; background: rgba(255,255,255,0.05); border-radius: 10px;
}
.ss-list { display: flex; flex-direction: column; gap: 8px; }
.ss-row {
  padding: 10px 12px;
  background: rgba(255,255,255,0.03);
  border-radius: 8px;
  border-left: 3px solid rgba(255,255,255,0.1);
}
.ss-row-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.ss-color-dot { width: 10px; height: 10px; border-radius: 50%; flex-shrink: 0; }
.ss-name { font-size: 13px; font-weight: 700; color: #fff; flex: 1; }
.ss-avg {
  font-size: 13px; font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.ss-count { font-size: 11px; color: rgba(255,255,255,0.5); }
.ss-stocks { display: flex; flex-wrap: wrap; gap: 6px; }
.ss-stock {
  font-size: 11px;
  padding: 3px 8px;
  min-height: 26px;   /* WCAG 2.5.8 — 23px 였다(2026-10-01 1280px 실측) */
  display: inline-flex;
  align-items: center;
  background: rgba(255,255,255,0.05);
  border-radius: 6px;
  cursor: pointer;
  transition: background 0.15s;
}
.ss-stock:hover { background: rgba(99,102,241,0.18); }
.ss-keywords {
  display: flex; flex-wrap: wrap; gap: 4px;
  margin-top: 6px; padding-top: 6px;
  border-top: 1px dashed rgba(255,255,255,0.08);
  align-items: center;
}
.ss-kw-label { font-size: 11px; color: rgba(255,255,255,0.6); margin-right: 4px; }
.ss-keyword {
  font-size: 11px;
  padding: 2px 7px;
  background: rgba(99,102,241,0.15);
  color: #a5b4fc;
  border-radius: 8px;
  font-weight: 500;
}

/* ===== 차트 신호 카드 ===== */
.chart-signals .cs-controls {
  display: flex; align-items: center; gap: 8px; margin-left: auto;
}
.chart-signals .cs-disclaimer {
  font-size: 11px; color: rgba(255,255,255,0.6);
  padding: 2px 8px; background: rgba(255,255,255,0.05); border-radius: 10px;
}
.cs-filter { display: flex; gap: 2px; padding: 2px; background: rgba(255,255,255,0.04); border-radius: 8px; }
.cs-filter-btn {
  padding: 4px 10px; border: none; background: transparent;
  color: rgba(255,255,255,0.55); font-size: 11px; font-weight: 600;
  border-radius: 6px; cursor: pointer; transition: all 0.15s;
}
.cs-filter-btn:hover { color: rgba(255,255,255,0.85); }
.cs-filter-btn.active { background: rgba(99,102,241,0.25); color: #fff; }
.cs-filter-btn.bull.active { background: rgba(239,68,68,0.25); color: #f87171; }
.cs-filter-btn.high.active { background: rgba(34,197,94,0.25); color: #4ade80; }
.cs-list { display: flex; flex-direction: column; gap: 4px; }
.cs-row {
  display: grid;
  grid-template-columns: 1fr auto auto auto auto auto;
  align-items: center; gap: 8px;
  padding: 8px 12px; border-radius: 8px; cursor: pointer;
  transition: background 0.15s;
  border-left: 3px solid transparent;
}
.cs-row:hover { background: rgba(255,255,255,0.05); }
.cs-row.sig-bullish { border-left-color: #ef4444; }   /* 한국 관행 */
.cs-row.sig-bearish { border-left-color: #3b82f6; }
.cs-row.sig-neutral { border-left-color: var(--text-muted, #9494bd); }
.cs-name-block { display: flex; align-items: baseline; gap: 6px; min-width: 0; }
.cs-name { font-size: 13px; font-weight: 600; color: rgba(255,255,255,0.9); }
.cs-code { font-size: 11px; color: rgba(255,255,255,0.6); font-variant-numeric: tabular-nums; }
.cs-pattern { font-size: 12px; color: rgba(255,255,255,0.65); }
.cs-confidence, .cs-signal {
  font-size: 11px; padding: 1px 7px; border-radius: 8px;
}
.cs-confidence.cf-high { background: rgba(34,197,94,0.18); color: #4ade80; }
.cs-confidence.cf-medium { background: rgba(234,179,8,0.18); color: #facc15; }
.cs-confidence.cf-low { background: rgba(156,163,175,0.18); color: #d1d5db; }
.cs-signal.sg-bullish { background: rgba(239,68,68,0.18); color: #f87171; }
.cs-signal.sg-bearish { background: rgba(59,130,246,0.18); color: #60a5fa; }
.cs-signal.sg-neutral { background: rgba(156,163,175,0.18); color: #d1d5db; }
.cs-extra { font-size: 11px; color: rgba(255,255,255,0.6); }
.cs-composite {
  font-size: 11px; font-weight: 700;
  padding: 2px 7px; border-radius: 8px;
  font-variant-numeric: tabular-nums;
  border: 1px solid;
}
.cs-composite.cb-strong { background: rgba(34,197,94,0.18); color: #4ade80; border-color: rgba(34,197,94,0.4); }
.cs-composite.cb-medium { background: rgba(234,179,8,0.18); color: #facc15; border-color: rgba(234,179,8,0.4); }
.cs-composite.cb-weak { background: rgba(249,115,22,0.18); color: #fb923c; border-color: rgba(249,115,22,0.4); }
.cs-composite.cb-none { background: rgba(156,163,175,0.12); color: rgba(255,255,255,0.6); border-color: rgba(156,163,175,0.2); }

/* ===== AI TOP 픽 ===== */
.top-picks-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; }
.pick-card {
  background: rgba(255,255,255,0.03); border: 1px solid rgba(255,255,255,0.06);
  border-radius: 10px; padding: 12px; cursor: pointer; text-align: center;
  transition: all 0.15s;
}
.pick-card:hover { background: rgba(255,255,255,0.06); border-color: rgba(255,255,255,0.12); }
.pick-strategy { font-size: 11px; color: rgba(255,255,255,0.6); margin-bottom: 4px; }
.pick-name { font-size: 14px; font-weight: 700; color: rgba(255,255,255,0.9); margin-bottom: 4px; }
.pick-score { font-size: 18px; font-weight: 800; color: #ef4444; margin-bottom: 4px; }
.pick-tags { display: flex; gap: 4px; justify-content: center; flex-wrap: wrap; }
.pick-tag { font-size: 11px; padding: 1px 6px; border-radius: 4px; background: rgba(102,126,234,0.12); color: #8b9cf7; }

/* 등락색 — 디자인 토큰 단일 출처(common.css --stock-up/--stock-down). 화면별 hex 하드코딩 금지 */
.positive { color: var(--stock-up, #f87171) !important; }
.positive::before { content: '▲ '; font-size: 0.75em; }
.negative { color: var(--stock-down, #60a5fa) !important; }
.negative::before { content: '▼ '; font-size: 0.75em; }

@media (max-width: 768px) {
  .market-status-bar { gap: 4px; padding: 8px 10px; }
  .msb-label { font-size: 11px; } .msb-value { font-size: 12px; }
  .top-picks-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .pick-score { font-size: 16px; }

  /* 차트 신호 카드 — 6 column 좁은 화면 압축 */
  .cs-row {
    grid-template-columns: 1fr auto auto auto;  /* 이름블록 / composite / signal / extra */
    gap: 6px; padding: 7px 10px;
  }
  .cs-pattern { display: none; }     /* 패턴명 숨김 — confidence 뱃지로 대체 */
  .cs-confidence { display: none; }  /* 신뢰도 숨김 — composite 점수로 충분 */
  .cs-name { font-size: 12px; }
  .cs-code { font-size: 11px; }
}

/* ───── 모바일 대응: 480~600px ───── */
@media (max-width: 600px) {
  /* AI 추천 TOP5 — 점수 영역 공간 압축 */
  .top-rec.section-card,
  .today-signals.section-card,
  .watchlist-summary.section-card,
  .supply-panel.section-card,
  .strong-sectors.section-card,
  .chart-signals.section-card { padding: 12px 10px; }
  /* 한 종목이 세로 240px 라 한 화면에 셋만 보였다(2026-12-28) — 왼쪽 이름·배수, 오른쪽 점수·가격, 항목 점수는 아래 한 줄 */
  .rec-card {
    grid-template-columns: auto minmax(0, 1fr) auto; grid-template-rows: auto auto auto;
    column-gap: 8px; row-gap: 0; align-items: start; padding: 8px 10px;
  }
  .rec-rank { min-width: 22px; font-size: 13px; }
  .rec-name { font-size: 13px; }
  .rec-score-head { grid-area: 1 / 3 / 2 / 4; min-width: 0; line-height: 1.2; }
  .rec-price-area { grid-area: 2 / 3 / 3 / 4; }
  .rec-detail-bars { grid-area: 3 / 1 / 4 / 4; width: auto; flex-flow: row wrap; justify-content: space-between; gap: 2px 10px; margin-top: 5px; }
  .rec-score-num { font-size: 17px; }
  .rec-score-basis { display: none; }       /* 5/5항목 라벨 모바일 숨김 */
  .rec-detail-label, .rec-detail-score { width: auto; }
  .rec-detail-track { display: none; }
  .rec-tag:not(.rec-tag-warn) { display: none; }   /* 일반 태그 숨김 — 점수에 집중. ⚠ 경고는 폰에서도 보인다(2026-12-24) */
  .rec-current-price { font-size: 11px; }
  .rec-change { font-size: 11px; }
  .rec-grade { font-size: 11px; }
  .rec-legend { gap: 8px; }
  .rec-legend-item { font-size: 11px; }

  /* 수급 패널 */
  .supply-summary { gap: 8px; }
  .supply-item { padding: 8px 10px; }
  .supply-amount { font-size: 14px; }
  .supply-stock-row { padding: 6px 8px; gap: 6px; }
  .supply-stock-name { font-size: 12px; }

  /* 시간대별 신호 */
  .signal-card { padding: 10px; gap: 8px; }
  .sig-name { font-size: 13px; }
  .sig-reason { font-size: 11px; }

  /* 섹터 기회 — 모바일은 1열 */
  .so-grid { grid-template-columns: 1fr; }

  /* 관심종목 */
  .wl-row { padding: 7px 8px; gap: 6px; }
  .wl-name { font-size: 12px; }
  .wl-price { font-size: 12px; }
  .wl-change { font-size: 11px; min-width: 58px; }

  /* 분석 sub-tabs — 화면 가득 채우지 말고 가로 스크롤 */
  .sub-tab-btn { padding: 7px 12px; font-size: 12px; }
  .discover-nav .sub-tabs { min-width: 0; gap: 2px; }
  .discover-nav .sub-tab-btn { padding: 7px 8px; }
  .value-tradable-chip { margin-left: 0; }   /* 줄이 바뀌면 띄운 만큼 들여 쓴 것처럼 보인다 */
  /* 모바일: 그룹 라벨(목록/심화) 숨기고 아이콘 탭만 — 두 줄로 이미 구분됨 */
  .sub-group-label { display: none; }
}

/* ───── 매우 작은 화면(아이폰 mini 등): 380px 이하 ───── */
@media (max-width: 380px) {
  .rec-grade { display: none; }             /* 강력매수/매수고려 라벨 숨김 — 색깔로 구분 */
}

/* Tab Panel */
.tab-panel {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

/* ===== P-IA: 시각대 강조 배너 (위젯 교체 X, 같은 탭 내 강조) ===== */
.phase-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 14px;
  border-radius: 10px;
  font-size: 13px;
  border: 1px solid rgba(255,255,255,0.08);
  background: rgba(255,255,255,0.03);
}
.phase-strip-icon { font-size: 14px; flex-shrink: 0; }
.phase-strip-label { font-weight: 700; color: rgba(255,255,255,0.92); white-space: nowrap; }
.phase-strip-hint { font-size: 12px; color: rgba(255,255,255,0.55); }
/* 장중: 실시간 강조(초록 펄스) */
.phase-strip.phase-during {
  border-color: rgba(34,197,94,0.35);
  background: rgba(34,197,94,0.08);
}
.phase-strip.phase-during .phase-strip-icon { animation: phase-pulse 1.6s infinite; }
.phase-strip.phase-during .phase-strip-label { color: #4ade80; }
/* 장전: 준비(앰버) */
.phase-strip.phase-pre {
  border-color: rgba(245,158,11,0.3);
  background: rgba(245,158,11,0.07);
}
.phase-strip.phase-pre .phase-strip-label { color: #fbbf24; }
/* 장후: 결산(차분한 블루-그레이) */
.phase-strip.phase-post {
  border-color: rgba(96,165,250,0.25);
  background: rgba(96,165,250,0.06);
}
.phase-strip.phase-post .phase-strip-label { color: #93c5fd; }
@keyframes phase-pulse { 0%,100% { opacity: 1; } 50% { opacity: 0.35; } }

/* 장중엔 추천 카드(발굴) 살짝 강조 — 실시간 추적 대상 부각 */
.tab-panel.phase-during .top-rec { border-color: rgba(34,197,94,0.25); }
/* 장후엔 강세섹터/수급(시장) 강조 — 결산 중심 */
.tab-panel.phase-post .strong-sectors,
.tab-panel.phase-post .supply-panel { border-color: rgba(96,165,250,0.25); }

/* News Panel in Market Tab */
.news-panel {
  background: var(--border-light);
  border: 1px solid rgba(255,255,255,0.1);
  border-radius: 20px;
  padding: 24px;
}
.section-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
}
.section-title-row h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: rgba(255,255,255,0.95);
}
.section-icon { margin-right: 6px; }
.more-link { font-size: 13px; color: var(--primary-start); text-decoration: none; }
button.more-link { padding: 4px 8px; background: none; border: 0; cursor: pointer; }   /* 브라우저 기본 회색 단추로 보였다 */
.more-link:hover { color: #8b9cf7; }

.news-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 4px;
  border-bottom: 1px solid rgba(255,255,255,0.04);
  gap: 12px;
}
.news-row:last-child { border-bottom: none; }
.news-title {
  flex: 1;
  font-size: 13px;
  color: rgba(255,255,255,0.8);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.news-time {
  font-size: 11px;
  color: rgba(255,255,255,0.6);
  flex-shrink: 0;
}

.empty-msg {
  text-align: center;
  color: rgba(255,255,255,0.6);
  font-size: 13px;
  padding: 20px 0;
}

@media (max-width: 768px) {
  .v2-content { padding: 12px 16px 40px; }
  .tab-panel { gap: 14px; }
}
/* 칸 사이를 좁혀 첫 화면에서 종목이 보이게(2026-12-28) */
@media (max-width: 600px) {
  .tab-panel { gap: 12px; }
}
</style>

<!-- 브리핑→섹션 스크롤 도착 강조 (scoped 외부) -->
<style>
.briefing-scroll-flash {
  animation: briefing-flash 1.4s ease-out;
}
@keyframes briefing-flash {
  0%   { box-shadow: 0 0 0 0 rgba(124, 58, 237, 0.55); }
  20%  { box-shadow: 0 0 0 6px rgba(124, 58, 237, 0.35); }
  100% { box-shadow: 0 0 0 0 rgba(124, 58, 237, 0); }
}
.value-basis {
  margin: 0 0 10px;
  font-size: 0.75rem;
  line-height: 1.5;
  color: var(--text-muted, #7878a0);
  word-break: keep-all;
  overflow-wrap: break-word;
}
.value-warn { color: #fbbf24; }
.value-foot { margin: 10px 0 0; }
</style>
