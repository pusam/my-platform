import axios from 'axios';
import { TokenManager, UserManager } from './auth';
import { toast } from './toast';

// Axios 인스턴스 생성
const apiClient = axios.create({
  baseURL: '/api',
  timeout: 30000,  // 30초로 증가 (서버 응답 대기)
  headers: {
    'Content-Type': 'application/json'
  }
});

// ─── Refresh Token 자동 갱신 ───
// access token 은 15분. 만료가 30초 안으로 다가왔거나 이미 지난 요청은 **보내기 전에** 먼저 갱신한다(2026-11-10).
// 예전엔 만료된 토큰으로 보내 401 을 받고 나서야 갱신해, 열어 둔 탭의 폴링 3개(뉴스·환율·시장 상태)가 15분마다
// 401 을 하나씩 남겼다(11/9 밤 137번 — 서버에 WARN 2줄씩). 401 뒤 갱신은 그대로 둔다 — 브라우저와 서버 시계가
// 어긋났거나 미리 갱신이 실패한 경우의 안전망이다.
// 동시에 여러 요청이 갱신을 원하면 /refresh 는 한 번만 부르고 모두 그 결과를 기다린다(갱신 중 토큰 회전 경합 방지).
const REFRESH_AHEAD_MS = 30 * 1000;
let refreshInFlight = null;

// /refresh 자체는 별도 axios 인스턴스로 호출 — interceptor 재진입 방지.
const refreshClient = axios.create({ baseURL: '/api', timeout: 10000 });

/** 새 access token(실패·RT 없음이면 null). 진행 중인 갱신이 있으면 그것을 같이 기다린다. */
const refreshAccessToken = () => {
  if (refreshInFlight) return refreshInFlight;
  const refreshToken = TokenManager.getRefreshToken();
  if (!refreshToken) return Promise.resolve(null);
  refreshInFlight = refreshClient.post('/auth/refresh', { refreshToken })
    .then((resp) => {
      const data = resp.data;
      if (!data || !data.success || !data.token) return null;
      TokenManager.setToken(data.token);
      // 회전 유예 응답은 refreshToken=null — 저장된 RT 를 그대로 쓴다(§6)
      if (data.refreshToken) TokenManager.setRefreshToken(data.refreshToken);
      return data.token;
    })
    .catch(() => null)
    .finally(() => { refreshInFlight = null; });
  return refreshInFlight;
};

/** 보내기 전에 갱신할 요청인가 — 만료가 임박·경과했고, RT 가 있고, 인증 API 자체가 아닐 때. */
const shouldRefreshBeforeSend = (config) => {
  const url = config.url || '';
  if (url.startsWith('/auth/')) return false;   // 로그인·갱신·로그아웃은 그대로 보낸다
  if (!TokenManager.getRefreshToken()) return false;
  const left = TokenManager.msUntilExpiry();
  return left != null && left < REFRESH_AHEAD_MS;
};

// 요청 인터셉터 - 모든 요청에 JWT 토큰 추가(만료 임박이면 먼저 갱신)
apiClient.interceptors.request.use(
  async (config) => {
    let token = TokenManager.getToken();
    if (token && shouldRefreshBeforeSend(config)) {
      // 실패하면 옛 토큰으로 보낸다 — 401 이 오면 아래 응답 인터셉터가 한 번 더 시도하고, 그래도 안 되면 로그아웃한다(종전 경로)
      const fresh = await refreshAccessToken();
      if (fresh) token = fresh;
    }
    if (token) {
      config.headers.Authorization = `Bearer ${token}`;
    }
    return config;
  },
  (error) => {
    return Promise.reject(error);
  }
);

// 401 리다이렉트 중복 방지 (타이머 기반 자동 해제)
let isRedirecting = false;
let redirectTimer = null;

const handleAuthFailure = (originalError) => {
  if (isRedirecting) return Promise.reject(originalError);
  isRedirecting = true;
  UserManager.logout();
  clearTimeout(redirectTimer);
  redirectTimer = setTimeout(() => { isRedirecting = false; }, 3000);
  // 이미 로그인 화면이면 하드 리다이렉트(전체 새로고침) 생략 — 로그인 시도 중 잔여 401 이
  // 페이지를 리로드해 입력 중인 폼/에러 메시지를 날리던 것 방지. 토큰 정리는 위에서 이미 끝남.
  if (window.location.pathname !== '/login') {
    window.location.href = '/login';
  }
  return Promise.reject(originalError);
};

// 응답 인터셉터 - 401 시 refresh 시도 → 실패 시 로그아웃
apiClient.interceptors.response.use(
  (response) => response,
  async (error) => {
    if (error.response && error.response.status === 429) {
      toast.warning('요청이 너무 많습니다. 잠시 후 다시 시도해주세요.');
      return Promise.reject(error);
    }

    const originalRequest = error.config;
    if (!error.response || error.response.status !== 401 || !originalRequest || originalRequest._retry) {
      return Promise.reject(error);
    }

    const refreshToken = TokenManager.getRefreshToken();
    if (!refreshToken) {
      // RT 없으면 즉시 로그아웃 (legacy 토큰만 가진 사용자 또는 로그아웃 후 잔여 호출)
      return handleAuthFailure(error);
    }

    originalRequest._retry = true;

    // 진행 중인 갱신이 있으면 그 결과를 같이 기다린다(동시 401 여러 개 → /refresh 한 번)
    const newToken = await refreshAccessToken();
    if (!newToken) return handleAuthFailure(error);
    originalRequest.headers.Authorization = `Bearer ${newToken}`;
    return apiClient(originalRequest);
  }
);

export default apiClient;

// API 함수들
export const authAPI = {
  // 로그인 — apiClient 경유(baseURL /api + 인터셉터 일관). 로그인 실패는 200+success:false 로
  // 내려오므로 401 자동갱신 인터셉터의 영향을 받지 않음(에러 메시지 정상 노출).
  login(username, password) {
    return apiClient.post('/auth/login', {
      username,
      password
    });
  },

  // 회원가입
  signup(signupData) {
    return apiClient.post('/auth/signup', signupData);
  },

  // 로그아웃 — 서버 Redis 의 AT/RT 삭제(옛 RT 재인증 차단). 실패해도 호출측은 로컬 로그아웃 진행(fail-open).
  logout() {
    return apiClient.post('/auth/logout');
  }
};

// Gold Price API
export const goldAPI = {
  // 금 시세 조회
  getPrice() {
    return apiClient.get('/gold/price');
  },
  // 최근 30일 금 시세 조회 (차트용)
  getMonthlyHistory() {
    return apiClient.get('/gold/history/month');
  }
};

// Silver Price API
export const silverAPI = {
  // 은 시세 조회
  getPrice() {
    return apiClient.get('/silver/price');
  },
  // 최근 30일 은 시세 조회 (차트용)
  getMonthlyHistory() {
    return apiClient.get('/silver/history/month');
  }
};

// Board API
export const boardAPI = {
  // 전체 게시글 목록
  getBoards(page = 0, size = 10) {
    return apiClient.get('/board', { params: { page, size } });
  },
  // 내 게시글 목록
  getMyBoards(page = 0, size = 10) {
    return apiClient.get('/board/my', { params: { page, size } });
  },
  // 게시글 상세
  getBoard(id) {
    return apiClient.get(`/board/${id}`);
  },
  // 게시글 삭제
  deleteBoard(id) {
    return apiClient.delete(`/board/${id}`);
  }
};

// User API
export const userSettingsAPI = {
  // 프로필 조회
  getProfile() {
    return apiClient.get('/user/profile');
  },
  // 프로필 수정
  updateProfile(data) {
    return apiClient.put('/user/profile', data);
  },
  // 비밀번호 변경
  changePassword(data) {
    return apiClient.put('/user/password', data);
  },
  // 프로필 이미지 업로드
  uploadProfileImage(file) {
    const formData = new FormData();
    formData.append('file', file);
    return apiClient.post('/user/profile/image', formData, {
      headers: { 'Content-Type': 'multipart/form-data' }
    });
  },
  // 프로필 이미지 삭제
  deleteProfileImage() {
    return apiClient.delete('/user/profile/image');
  },
  // 승인 대기 사용자 목록 (관리자용)
  getPendingUsers() {
    return apiClient.get('/user/pending');
  },
  // 사용자 승인/거부 (관리자용)
  approveUser(userId, status) {
    return apiClient.put(`/user/${userId}/approval`, { status });
  }
};

// Asset API
export const assetAPI = {
  // 자산 등록
  addAsset(data) {
    return apiClient.post('/asset', data);
  },
  // 내 자산 목록
  getMyAssets() {
    return apiClient.get('/asset');
  },
  // 자산 요약 (손익 포함)
  getAssetSummary() {
    return apiClient.get('/asset/summary');
  },
  // 자산 삭제
  deleteAsset(assetId) {
    return apiClient.delete(`/asset/${assetId}`);
  }
};

// File Management API
export const fileAPI = {
  // 폴더 내용 조회
  getFolderContent(folderId = null) {
    return apiClient.get('/files/folders', { params: { folderId } });
  },
  // 폴더 생성
  createFolder(parentId, name) {
    return apiClient.post('/files/folders', null, { params: { parentId, name } });
  },
  // 파일 업로드
  uploadFile(folderId, file, uploadDate) {
    const formData = new FormData();
    formData.append('file', file);
    if (folderId) formData.append('folderId', folderId);
    if (uploadDate) formData.append('uploadDate', uploadDate);

    return apiClient.post('/files/upload', formData, {
      headers: { 'Content-Type': 'multipart/form-data' },
      timeout: 300000  // 5분 (대용량 파일 업로드 대기)
    });
  },
  // 폴더 삭제
  deleteFolder(folderId) {
    return apiClient.delete(`/files/folders/${folderId}`);
  },
  // 파일 삭제
  deleteFile(fileId) {
    return apiClient.delete(`/files/${fileId}`);
  },
  // 파일 다운로드 URL
  getDownloadUrl(fileId) {
    return `/api/files/download/${fileId}`;
  }
};

// Finance API
export const financeAPI = {
  // 월별 거래 내역 조회
  getMonthlyTransactions(year, month) {
    return apiClient.get(`/finance/transactions?year=${year}&month=${month}`);
  },
  // 전체 거래 내역 조회
  getAllTransactions() {
    return apiClient.get('/finance/transactions/all');
  },
  // 거래 등록
  addTransaction(data) {
    return apiClient.post('/finance/transactions', data);
  },
  // 거래 삭제
  deleteTransaction(id) {
    return apiClient.delete(`/finance/transactions/${id}`);
  },
  // 고정 수입/지출 목록 조회
  getRecurring(type = null) {
    const params = type ? { type } : {};
    return apiClient.get('/finance/recurring', { params });
  },
  // 고정 수입/지출 등록
  addRecurring(data) {
    return apiClient.post('/finance/recurring', data);
  },
  // 고정 수입/지출 수정 (금액 변경 시 히스토리 기록)
  updateRecurring(id, data) {
    return apiClient.put(`/finance/recurring/${id}`, data);
  },
  // 고정 수입/지출 비활성화
  deactivateRecurring(id) {
    return apiClient.put(`/finance/recurring/${id}/deactivate`);
  },
  // 고정 수입/지출 삭제
  deleteRecurring(id) {
    return apiClient.delete(`/finance/recurring/${id}`);
  }
};

// Stock Price API
export const stockAPI = {
  // 종목 검색
  searchStocks(keyword) {
    return apiClient.get('/stock/search', { params: { keyword } });
  },
  // 종목 시세 조회
  getStockPrice(stockCode) {
    return apiClient.get(`/stock/${stockCode}`);
  }
};

// Sector Trading API
export const sectorAPI = {
  // 섹터별 거래대금 조회 (period: TODAY, MIN_5, MIN_30)
  // 타임아웃 120초 - 종목 시세 조회가 오래 걸릴 수 있음
  getSectorTrading(period = 'TODAY') {
    return apiClient.get('/sector/trading', { params: { period }, timeout: 120000 });
  },
  // 특정 섹터 상세 조회
  getSectorDetail(sectorCode) {
    return apiClient.get(`/sector/trading/${sectorCode}`, { timeout: 120000 });
  },
  // 캐시 새로고침
  refreshSectorTrading() {
    return apiClient.post('/sector/trading/refresh', {}, { timeout: 120000 });
  },
  // 섹터 로테이션 (전일 대비 자금 흐름)
  getSectorRotation() {
    return apiClient.get('/sector/trading/rotation');
  },
  // 섹터 기회 발굴 — 주도 섹터 × 유망 종목 TOP N
  // 서버가 Redis/메모리 캐시에서 조합만 함 (KIS 재호출 X)
  getSectorOpportunities(topSectors = 4, picksPerSector = 3) {
    return apiClient.get('/sector/opportunities', {
      params: { topSectors, picksPerSector }
    });
  }
};

// Car Record API
export const carAPI = {
  // 정비 기록 목록 조회
  getRecords(type = null) {
    const params = type ? { type } : {};
    return apiClient.get('/car/records', { params });
  },
  // 정비 기록 등록
  addRecord(data) {
    return apiClient.post('/car/records', data);
  },
  // 정비 기록 삭제
  deleteRecord(id) {
    return apiClient.delete(`/car/records/${id}`);
  },
  // 정비 요약 정보
  getSummary() {
    return apiClient.get('/car/summary');
  }
};

// 내 사이트 바로가기 (/sites) — 로그인한 본인 목록만. 주소는 서버 표에만 있다(화면 번들에 넣지 않는다).
export const siteLinksAPI = {
  list() {
    return apiClient.get('/site-links');
  },
  add(data) {
    return apiClient.post('/site-links', data);
  },
  update(id, data) {
    return apiClient.put(`/site-links/${id}`, data);
  },
  remove(id) {
    return apiClient.delete(`/site-links/${id}`);
  }
};

// Diet API (식단 관리)
export const dietAPI = {
  getRecords(type = null) {
    const params = type ? { type } : {};
    return apiClient.get('/diet/records', { params });
  },
  addRecord(data) {
    return apiClient.post('/diet/records', data);
  },
  updateRecord(id, data) {
    return apiClient.put(`/diet/records/${id}`, data);
  },
  deleteRecord(id) {
    return apiClient.delete(`/diet/records/${id}`);
  },
  getSummary() {
    return apiClient.get('/diet/summary');
  }
};

// Exercise API (운동 관리)
export const exerciseAPI = {
  getRecords(type = null) {
    const params = type ? { type } : {};
    return apiClient.get('/exercise/records', { params });
  },
  addRecord(data) {
    return apiClient.post('/exercise/records', data);
  },
  updateRecord(id, data) {
    return apiClient.put(`/exercise/records/${id}`, data);
  },
  deleteRecord(id) {
    return apiClient.delete(`/exercise/records/${id}`);
  },
  getSummary() {
    return apiClient.get('/exercise/summary');
  }
};

// News Summary API
export const newsAPI = {
  // 오늘의 뉴스 조회
  getTodayNews() {
    return apiClient.get('/news/today');
  },
  // 최근 뉴스 조회
  getRecentNews() {
    return apiClient.get('/news/recent');
  },
  // 뉴스 수동 수집 (관리자용)
  fetchNews() {
    return apiClient.post('/news/fetch', {}, { timeout: 120000 });
  },
  // 최신 뉴스 폴링 (minutes 이내 수집된 뉴스, urgent 플래그 포함)
  pollNews(minutes = 15) {
    return apiClient.get('/news/poll', { params: { minutes } });
  }
};

// Admin API
// 판정 관제실 — 읽기 전용 조회 + AI 크루. 전 엔드포인트 ADMIN 전용(SecurityConfig URL 규칙).
export const controlRoomAPI = {
  // KPI + 판정 캘린더 + FLAGGED + 불변식. 계산은 전부 백엔드가 끝낸 상태로 온다.
  getSnapshot(month) {
    return apiClient.get('/control-room/snapshot', { params: month ? { month } : {} });
  },

  // 지시 1건 → 5턴 백그라운드 실행. 즉시 세션을 돌려주므로 이후는 폴링.
  // 409=동시 실행 중 / 429=일일 상한 도달 — 둘 다 조용히 넘기지 말고 화면에 사유를 표시할 것.
  startCrewSession(instruction) {
    return apiClient.post('/control-room/crew/sessions', { instruction });
  },

  getCrewSession(id) {
    return apiClient.get(`/control-room/crew/sessions/${id}`);
  },

  getCrewSessions() {
    return apiClient.get('/control-room/crew/sessions');
  },

  // 모델 재확인 — 키/모델 설정을 고친 뒤 컨테이너 재시작 없이 크루 가용 상태를 갱신한다.
  // 실패해도 200 + disabledReason 으로 사유가 온다(숨기지 않는다).
  verifyCrew() {
    return apiClient.post('/control-room/crew/verify');
  }
};

export const adminAPI = {
  // 서버 상태 조회
  getServerStatus() {
    return apiClient.get('/admin/server/status');
  },

  // 사용자 관리
  getAllUsers() {
    return apiClient.get('/admin/users');
  },
  // 페이지네이션 사용자 조회 — 1000명 초과 환경. 응답 data는 Page 구조 (content/totalPages/...)
  getUsersPage(page = 0, size = 50) {
    return apiClient.get('/admin/users/page', { params: { page, size } });
  },
  getUser(id) {
    return apiClient.get(`/admin/users/${id}`);
  },
  updateUserRole(id, role) {
    return apiClient.put(`/admin/users/${id}/role`, { role });
  },
  updateUserStatus(id, status) {
    return apiClient.put(`/admin/users/${id}/status`, { status });
  },
  deleteUser(id) {
    return apiClient.delete(`/admin/users/${id}`);
  },
  unlockUser(id) {
    return apiClient.post(`/admin/users/${id}/unlock`);
  },
  getUserStats() {
    return apiClient.get('/admin/users/stats');
  },

  // 활동 로그
  getLogs(page = 0, size = 20, username = null, actionType = null) {
    const params = { page, size };
    if (username) params.username = username;
    if (actionType) params.actionType = actionType;
    return apiClient.get('/admin/logs', { params });
  },
  getRecentLogs() {
    return apiClient.get('/admin/logs/recent');
  }
};

// Notification API
export const notificationAPI = {
  // 알림 목록 조회
  getNotifications(page = 0, size = 20) {
    return apiClient.get('/notifications', { params: { page, size } });
  },
  // 읽지 않은 알림 수 조회
  getUnreadCount() {
    return apiClient.get('/notifications/unread-count');
  },
  // 알림 읽음 처리
  markAsRead(notificationId) {
    return apiClient.put(`/notifications/${notificationId}/read`);
  },
  // 모든 알림 읽음 처리
  markAllAsRead() {
    return apiClient.put('/notifications/read-all');
  }
};

// Export API
export const exportAPI = {
  // 자산 Excel 내보내기
  exportAssetsExcel() {
    return apiClient.get('/export/assets?format=xlsx', { responseType: 'blob' });
  },
  // 자산 CSV 내보내기
  exportAssetsCsv() {
    return apiClient.get('/export/assets?format=csv', { responseType: 'blob' });
  },
  // 가계부 Excel 내보내기
  exportFinanceExcel(year = null, month = null) {
    let url = '/export/finance?format=xlsx';
    if (year && month) {
      url += `&year=${year}&month=${month}`;
    }
    return apiClient.get(url, { responseType: 'blob' });
  },
  // 가계부 CSV 내보내기
  exportFinanceCsv(year = null, month = null) {
    let url = '/export/finance?format=csv';
    if (year && month) {
      url += `&year=${year}&month=${month}`;
    }
    return apiClient.get(url, { responseType: 'blob' });
  }
};

// 시장 지표 API
export const marketAPI = {
  // 현재 시장 상태 조회
  getStatus() {
    return apiClient.get('/market/status');
  },
  // 간단 시장 상태 (위젯용)
  getSimpleStatus() {
    return apiClient.get('/market/status/simple');
  },
  // ADR 히스토리 조회
  getAdrHistory(days = 60) {
    return apiClient.get('/market/adr/history', { params: { days } });
  },
  // AI 시장 예측 (향후 5일)
  getForecast() {
    return apiClient.get('/market/forecast', { timeout: 60000 });
  },
  // 시장 데이터 수집
  collectData() {
    return apiClient.post('/market/collect');
  },
  // (기간별 수집 collectDataForPeriod 는 2026-10-02 화면과 함께 뺐다 — 과거 등락 종목 수는 받을 소스가 없다)
  // 급등주 (당일 등락률 상위 TOP 50)
  getPriceRise() {
    return apiClient.get('/market/price-rise');
  },
  // 급락주 (당일 등락률 하위 TOP 50)
  getPriceFall() {
    return apiClient.get('/market/price-fall');
  }
};

// 텔레그램 알림 API
export const telegramAPI = {
  // 텔레그램 상태 확인
  getStatus() {
    return apiClient.get('/telegram/status');
  },
  // 테스트 메시지 발송
  sendTest() {
    return apiClient.post('/telegram/test');
  },
  // 주식 알림 테스트
  sendStockAlertTest() {
    return apiClient.post('/telegram/test-stock-alert');
  },
  // 숏스퀴즈 알림 테스트
  sendSqueezeAlertTest() {
    return apiClient.post('/telegram/test-squeeze-alert');
  },
  // 채널별 테스트
  testChannel(channel) {
    return apiClient.post('/telegram/test-channel', null, { params: { channel } });
  },
  // 커스텀 메시지 발송
  sendMessage(message) {
    return apiClient.post('/telegram/send', null, { params: { message } });
  }
};

// Paper Trading (모의투자) API
export const paperTradingAPI = {
  // ===== 주간 매매 리포트 (admin) =====
  getLatestWeeklyReport(mode = 'REAL') {
    return apiClient.get('/admin/trading/diary/latest', { params: { mode } });
  },
  getRecentWeeklyReports(mode = 'REAL') {
    return apiClient.get('/admin/trading/diary/recent', { params: { mode } });
  },
  generateWeeklyReport(mode = 'REAL') {
    return apiClient.post('/admin/trading/diary/generate', null, {
      params: { mode },
      timeout: 60000  // AI 생성 시간 고려
    });
  },

  // 계좌 요약 조회
  getAccountSummary() {
    return apiClient.get('/paper-trading/account/summary');
  },
  // 포트폴리오 조회 — refresh=true 면 서버가 현재가(시세 단일 경로)로 평가손익을 갱신한 뒤 돌려준다.
  // 갱신 없이 읽으면 DB 에 저장된 마지막 시세의 손익이다(봇이 꺼지면 며칠 묵는다, 2026-10-03).
  getPortfolio(refresh = false) {
    return refresh
      ? apiClient.get('/paper-trading/portfolio', { params: { refresh: true } })
      : apiClient.get('/paper-trading/portfolio');
  },
  // 거래 내역 조회 (페이징)
  getTradeHistory(page = 0, size = 20) {
    return apiClient.get('/paper-trading/trades', { params: { page, size } });
  },
  // 거래 통계 조회
  getStatistics() {
    return apiClient.get('/paper-trading/statistics');
  },
  // 수동 매수/매도
  placeTrade(data) {
    return apiClient.post('/paper-trading/trades', data);
  },
  // 계좌 초기화 (초기 자본금 지정 가능)
  initializeAccount(initialBalance = null) {
    return apiClient.post('/paper-trading/account/initialize', { initialBalance });
  },
  // 봇 상태 조회
  getBotStatus() {
    return apiClient.get('/paper-trading/bot/status');
  },
  // 봇 시작 (모드 선택: VIRTUAL 또는 REAL)
  startBot(mode = 'VIRTUAL') {
    return apiClient.post(`/paper-trading/bot/start?mode=${mode}`);
  },
  // 봇 중지
  stopBot() {
    return apiClient.post('/paper-trading/bot/stop');
  },
  // 포트폴리오 현재가 업데이트
  refreshPortfolio() {
    return apiClient.post('/paper-trading/portfolio/refresh');
  },
  // 봇 모드 조회
  getBotMode() {
    return apiClient.get('/paper-trading/bot/mode');
  },
  // 실전투자 계좌 요약 조회
  getRealAccountSummary() {
    return apiClient.get('/paper-trading/real/account/summary');
  },
  // 실전투자 포트폴리오 조회
  getRealPortfolio() {
    return apiClient.get('/paper-trading/real/portfolio');
  },
  // 실전투자 수동 매수/매도
  placeRealTrade(data) {
    return apiClient.post('/paper-trading/real/trades', data);
  },
  // 봇 성과 분석 조회 (mode: REAL | VIRTUAL)
  getBotPerformance(days = 30, mode = 'VIRTUAL') {
    return apiClient.get('/paper-trading/bot-performance', { params: { days, mode } });
  }
};

// (환율 exchangeRateAPI 는 2026-10-02 뺐다 — 화면의 USD/KRW 는 globalFuturesAPI 의 KRW 시세 한 곳에서 읽는다.
//  /exchange-rate(수출입은행)는 키가 설정된 적이 없어 늘 비어 있었다.)

// Trading Indicator API (트레이딩 지표)
export const tradingIndicatorAPI = {
  // VWAP 조회
  getVwap(stockCode) {
    return apiClient.get(`/trading-indicators/vwap/${stockCode}`);
  },
  // 나스닥 선물 조회
  getNasdaqFutures() {
    return apiClient.get('/trading-indicators/global/nasdaq-futures');
  },
  // S&P 500 선물 조회
  getSP500Futures() {
    return apiClient.get('/trading-indicators/global/sp500-futures');
  },
  // 글로벌 악재 필터 체크
  checkGlobalHalt() {
    return apiClient.get('/trading-indicators/global/halt-check');
  },
  // 주도 섹터 랭킹
  getLeadingSectors() {
    return apiClient.get('/trading-indicators/sectors/leading');
  },
  // 섹터 상세
  getSectorDetail(sectorCode) {
    return apiClient.get(`/trading-indicators/sectors/${sectorCode}`);
  },
  // RSI 다이버전스 탐지 (가격 데이터 직접 전달)
  detectDivergence(prices, lookbackPeriod = 40) {
    return apiClient.post('/trading-indicators/divergence/detect', {
      prices,
      lookbackPeriod
    });
  },
  // 종목코드로 RSI 다이버전스 탐지
  detectDivergenceByStock(stockCode, lookbackPeriod = 40) {
    return apiClient.get(`/trading-indicators/divergence/${stockCode}?lookbackPeriod=${lookbackPeriod}`);
  },
  // 종합 분석
  getComprehensive(stockCode) {
    return apiClient.get(`/trading-indicators/comprehensive/${stockCode}`);
  }
};

// Quant Screener API (퀀트 스크리너)
export const screenerAPI = {
  // 마법의 공식 스크리너
  getMagicFormula(limit = 30, minMarketCap = null) {
    const params = { limit };
    if (minMarketCap) params.minMarketCap = minMarketCap;
    return apiClient.get('/screener/magic-formula', { params });
  },
  // PEG 스크리너 (저평가 성장주)
  getLowPegStocks(limit = 30, maxPeg = null, minEpsGrowth = null) {
    const params = { limit };
    if (maxPeg) params.maxPeg = maxPeg;
    if (minEpsGrowth) params.minEpsGrowth = minEpsGrowth;
    return apiClient.get('/screener/peg', { params });
  },
  // 턴어라운드 스크리너 (흑자전환 종목)
  getTurnaroundStocks(limit = 30) {
    return apiClient.get('/screener/turnaround', { params: { limit } });
  },
  // 스크리너 요약
  getSummary() {
    return apiClient.get('/screener/summary');
  }
};

// TA(기술적 분석) 퀀트 API — DB 캐시만, AI/외부 호출 없음
export const quantTaAPI = {
  // 조건 조합 종목 필터링
  // filter: { rsiBelow, rsiAbove, goldenCross, arrangedUp, aboveMa20, belowMa20,
  //           volumeRatioMin, bollingerLowerTouch, bollingerSqueeze, changeRateMin, changeRateMax }
  screen(filter, limit = 50) {
    return apiClient.post('/quant-ta/screen', { filter, limit });
  },
  // 종목 리스트 상관관계 매트릭스
  correlation(stockCodes, days = 60) {
    return apiClient.post('/quant-ta/correlation', { stockCodes, days });
  },
  // 차트 패턴 검출 (더블탑/바텀, H&S/역, 삼각수렴)
  patterns(stockCode) {
    return apiClient.get(`/quant-ta/${stockCode}/patterns`);
  },
  // 지지/저항 레벨 검출 (피벗 클러스터링)
  supportResistance(stockCode) {
    return apiClient.get(`/quant-ta/${stockCode}/support-resistance`);
  },
  // 다종목 차트 패턴 일괄 스캔 (최대 50종목)
  scanPatterns(stockCodes) {
    return apiClient.post('/quant-ta/scan/patterns', { stockCodes });
  },
  // 거래량 상위 fallback — watchlist 비어있을 때 사용
  scanTopVolume(limit = 30) {
    return apiClient.get('/quant-ta/scan/top-volume', { params: { limit } });
  },
  // Volume Profile (가격대별 누적 거래량)
  volumeProfile(stockCode) {
    return apiClient.get(`/quant-ta/${stockCode}/volume-profile`);
  },
  // 종합 신호 평가 (5가지 — 패턴/지지선/저평가/수급/AI)
  compositeSignal(stockCode) {
    return apiClient.get(`/quant-ta/${stockCode}/composite`);
  },
  compositeBatch(stockCodes) {
    return apiClient.post('/quant-ta/composite/batch', { stockCodes });
  },
  // 종합 추천 ranking (거래량 상위 universe → 5개 신호 점수 정렬)
  compositeRanking(limit = 30) {
    return apiClient.get('/quant-ta/composite/ranking', { params: { limit } });
  },
  // 관련 종목 (같은 섹터 + correlation 0.5+)
  relatedStocks(stockCode, limit = 5) {
    return apiClient.get(`/quant-ta/${stockCode}/related`, { params: { limit } });
  },
  // 오늘 강세 섹터 (평균 등락률 +0.5% 이상)
  strongSectors() {
    return apiClient.get('/quant-ta/strong-sectors');
  },
  // 섹터 공통 키워드 (NewsSummary co-occurrence)
  sectorKeywords(sectorCode, limit = 8) {
    return apiClient.get(`/quant-ta/sectors/${sectorCode}/keywords`, { params: { limit } });
  },
  // universe 현황 (스크리너 가용 종목 수)
  universeStatus() {
    return apiClient.get('/quant-ta/universe-status');
  },
  // 거래량 상위 N개 일봉 일괄 수집 (admin)
  collectHistory(topN = 200) {
    return apiClient.post('/quant-ta/collect-history', { topN });
  },
  // 수집 진행률
  collectHistoryProgress() {
    return apiClient.get('/quant-ta/collect-history/progress');
  },
  // 종목 코드 → 종목명 매핑
  resolveNames(stockCodes) {
    return apiClient.post('/quant-ta/resolve-names', { stockCodes });
  },
  // history의 빈 종목명 일괄 보정 (admin)
  backfillNames() {
    return apiClient.post('/quant-ta/backfill-names');
  }
};

// 매매 안전장치 (admin only)
export const tradingSafetyAPI = {
  // 현재 상태 조회
  getStatus() {
    return apiClient.get('/admin/trading/safety/status');
  },
  // 비상 정지 ON
  enableKillSwitch(reason = null) {
    return apiClient.post('/admin/trading/safety/kill-switch/enable', { reason });
  },
  // 비상 정지 OFF
  disableKillSwitch(reason = null) {
    return apiClient.post('/admin/trading/safety/kill-switch/disable', { reason });
  }
};

// 공매도 거래 비중 API(2026-10-02 — 잔고 출처가 죽어 KIS 공매도 상위종목·일별추이로. 잔고 아님, 표시 전용)
export const shortSellingAPI = {
  // 최신 기준일의 공매도 거래 비중 상위 종목 — { dataAvailable, asOf, lastCollection, data }
  getTop(limit = 30) {
    return apiClient.get('/short-selling/top', { params: { limit } });
  },
  // 종목의 직전 마감일 공매도 거래 비중 — { dataAvailable, asOf, shortVolumeShare, ... }
  getStockShare(stockCode) {
    return apiClient.get(`/short-selling/${stockCode}`);
  },
  // 수동 수집 — 18:30 크론과 같은 경로(KIS 상위종목)
  collect() {
    return apiClient.post('/short-selling/collect', null, { timeout: 120000 });
  }
};

// AI Strategy Snapshot API (스냅샷 기반 - DB 조회만)
export const aiStrategyAPI = {
  // 모든 전략의 최신 스냅샷 조회
  getLatest() {
    return apiClient.get('/ai-strategy/latest');
  },
  // 특정 전략의 최신 스냅샷 조회
  getLatestByType(strategyType) {
    return apiClient.get(`/ai-strategy/latest/${strategyType}`);
  },
  // 스냅샷 통계 조회 (관리용)
  getStats() {
    return apiClient.get('/ai-strategy/stats');
  },
  // 수동 스냅샷 수집 (테스트/관리용)
  collectSnapshots() {
    return apiClient.post('/ai-strategy/collect');
  },
  // AI 전략 성과 분석 (백테스트)
  getPerformance(days = 30) {
    return apiClient.get('/ai-strategy/performance', { params: { days }, timeout: 60000 });
  }
};

// Investor Trade API (투자자 매매)
export const investorAPI = {
  // 투자자별 상위 매수/매도 종목
  getTopTrades(investorType, tradeType, limit = 50) {
    return apiClient.get('/investor/top-trades', {
      params: { investorType, tradeType, limit }
    });
  },
  // 실시간 상위 매매 (장중: KIS API 직접, 장외: DB)
  getTopTradesRealtime(investorType, limit = 10) {
    return apiClient.get('/investor/top-trades/realtime', {
      params: { investorType, limit }
    });
  },
  // 전체 투자자 상위 매매 (외국인+기관 통합)
  getAllTopTrades(tradeType = 'BUY', limit = 50) {
    return apiClient.get('/investor/all-top-trades', {
      params: { tradeType, limit }
    });
  },
  // 데이터 수집 (당일)
  collect() {
    return apiClient.post('/investor/collect');
  },
  // 연속 매수 종목 전체 조회
  getAllConsecutiveBuy(minDays = 3) {
    return apiClient.get('/investor/consecutive-buy/all', { params: { minDays } });
  },
  // 수급 급증 종목 전체 조회
  getAllSurgeStocks(minChange = null) {
    const params = {};
    if (minChange) params.minChange = minChange;
    return apiClient.get('/investor/surge/all', { params });
  },
  // 수급 급증 스냅샷 수집
  collectSurge() {
    return apiClient.post('/investor/surge/collect');
  },
  // 외국인+기관 공통 순매수 종목
  getCommonSurgeStocks(minChange = null) {
    const params = {};
    if (minChange) params.minChange = minChange;
    return apiClient.get('/investor/surge/common', { params });
  }
  // [제거] getConvictionSignals — SectionConviction 위젯 제거 후 미사용. 백엔드 엔드포인트는 보존.
};

// Risk Analysis API (리스크 분석)
export const riskAPI = {
  // 종합 리스크 분석 (최대 90초 - DART/뉴스/AI 분석 포함)
  checkRisk(stockName, stockCode) {
    return apiClient.get('/risk/check', { params: { stockName, stockCode: stockCode || undefined }, timeout: 90000 });
  },
  // 빠른 위험 체크 (공시만)
  quickCheck(stockName, stockCode) {
    return apiClient.get('/risk/quick', { params: { stockName, stockCode: stockCode || undefined } });
  },
  // 매수 가능 여부 확인
  isSafeToBuy(stockName) {
    return apiClient.get('/risk/safe', { params: { stockName } });
  },
  // 여러 종목 일괄 체크
  batchCheck(stockNames) {
    return apiClient.post('/risk/batch', { stockNames });
  }
};

// Stock Detail API (종목 종합 상세)
export const stockDetailAPI = {
  // 종목 종합 상세 조회 (수급/재무/리스크/AI 분석 통합) — 레거시 (전체 한방 호출)
  getSummary(stockCode) {
    return apiClient.get(`/stock/${stockCode}/summary`, { timeout: 90000 });
  },
  // 1단계: 빠른 데이터 (시세/수급/차트/재무) — 3~5초
  getQuick(stockCode) {
    return apiClient.get(`/stock/${stockCode}/quick`, { timeout: 30000 });
  },
  // 2단계: 무거운 데이터 (리스크/AI/피어) — 캐시히트 1초, 미스 10~30초
  getHeavy(stockCode) {
    return apiClient.get(`/stock/${stockCode}/heavy`, { timeout: 60000 });
  },
  // 종목 펀더멘털 진단 (재무/수급/기술적 분석)
  getDiagnosis(stockCode) {
    return apiClient.get(`/analysis/diagnosis/${stockCode}`, { timeout: 60000 });
  },
  // 배치 점수 조회 (스크리너 듀얼 점수용)
  batchScores(stockCodes) {
    return apiClient.post('/analysis/batch-scores', { stockCodes }, { timeout: 90000 });
  }
};

// 배치 잡 모니터링 API
export const batchJobAPI = {
  getExecutions(params = {}) {
    return apiClient.get('/admin/batch-jobs', { params });
  },
  getSummary() {
    return apiClient.get('/admin/batch-jobs/summary');
  },
  getJobNames() {
    return apiClient.get('/admin/batch-jobs/names');
  }
};

// 관심종목 API
export const watchlistAPI = {
  getList() {
    return apiClient.get('/watchlist');
  },
  add(stockCode, stockName) {
    return apiClient.post('/watchlist', { stockCode, stockName });
  },
  setAlert(id, targetPrice, alertCondition) {
    return apiClient.put(`/watchlist/${id}/alert`, { targetPrice, alertCondition });
  },
  delete(id) {
    return apiClient.delete(`/watchlist/${id}`);
  },
  checkBookmark(stockCode) {
    return apiClient.get('/watchlist/check', { params: { stockCode } });
  },
  getRiskStatus(stockCodes) {
    return apiClient.post('/watchlist/risk-status', stockCodes);
  }
};

// 수동 매매 저널 API (V43/V44) — 내 매수/매도 기록 + 매수 시점 신호 스냅샷 + 3거래일 적중률.
// 봇/주문 경로와 완전 분리(기록 전용 — 실제 주문 아님).
export const manualJournalAPI = {
  list() {
    return apiClient.get('/manual-journal');
  },
  listByStock(stockCode) {
    return apiClient.get(`/manual-journal/by-stock/${stockCode}`);
  },
  stats() {
    return apiClient.get('/manual-journal/stats');
  },
  recordBuy(data) {
    return apiClient.post('/manual-journal', data);
  },
  close(id, sellPrice, sellAt = null) {
    return apiClient.put(`/manual-journal/${id}/close`, { sellPrice, sellAt });
  },
  // 섹터 집중 경고(경고만, 차단 없음). mapped:false = 매핑 밖(§4c 미표시).
  sectorExposure(stockCode) {
    return apiClient.get('/manual-journal/sector-exposure', { params: { stockCode } });
  }
};

// Oil Price API (원유 시세)
export const oilAPI = {
  getPrice() {
    return apiClient.get('/oil/price');
  },
  getMonthlyHistory() {
    return apiClient.get('/oil/history/month');
  }
};

// 글로벌 선물 API (해외선물/야간선물)
export const globalFuturesAPI = {
  getAllQuotes() {
    return apiClient.get('/global-futures/quotes', { timeout: 30000 });
  },
  getQuote(symbol) {
    return apiClient.get(`/global-futures/quotes/${symbol}`);
  },
  getKospiImpact() {
    return apiClient.get('/global-futures/kospi-impact', { timeout: 30000 });
  }
};

// 실적공시 API
// Preemptive Radar API (선점 레이더)
// AI 종합 추천 API
export const recommendationAPI = {
  getTop5() {
    return apiClient.get('/recommendation/top5', { timeout: 30000 });
  },
  // 저평가 TOP 10 — 종합 추천과 별도 트랙. PBR·ROE 기반 가치주.
  // minCapEok: 시가총액 하한(억 원) — 0 이면 전체(종전 주소 그대로). 선택지는 백엔드가 정한 0·3000·10000 뿐.
  // tradable: 20거래일 평균 거래대금이 하한(5억 원) 이상으로 확인된 종목만(2026-12-28).
  getValueTop10(minCapEok = 0, tradable = false) {
    const config = { timeout: 30000 };
    const params = {};
    if (Number(minCapEok) > 0) params.minCapEok = Number(minCapEok);
    if (tradable) params.tradable = true;
    if (Object.keys(params).length) config.params = params;
    return apiClient.get('/recommendation/value-top10', config);
  },
  // 주도주 목록 — 시가총액 1조 원 이상, 20거래일 평균 거래대금 순. 저장된 결과만 읽는다(표시 전용).
  getLeaders(limit = 20) {
    return apiClient.get('/leaders', { params: { limit }, timeout: 15000 });
  },
  // 성장주 TOP 10 — 매출·이익 성장률 + PEG 기반. 저평가와 짝.
  getGrowthTop10() {
    return apiClient.get('/recommendation/growth-top10', { timeout: 30000 });
  },
  // 낙폭과대 반등 TOP 10 — RSI 과매도 + MA20 낙폭 + 반등 조짐.
  getOversoldTop10() {
    return apiClient.get('/recommendation/oversold-top10', { timeout: 30000 });
  },
  // 실적 서프라이즈 TOP 10 — 흑자전환/영업이익 급증.
  getEarningsTop10() {
    return apiClient.get('/recommendation/earnings-top10', { timeout: 30000 });
  },
  // 스마트머니(수급) TOP 10 — 외국인·기관 순매수.
  getSmartMoneyTop10() {
    return apiClient.get('/recommendation/smartmoney-top10', { timeout: 30000 });
  },
  // 추세눌림(보조) TOP 10 — 차트기법(정배열+눌림목). ⚠ 미검증 보조 시그널. 유니버스 스캔이라 timeout 여유.
  getTrendPullbackTop10() {
    return apiClient.get('/recommendation/trend-pullback-top10', { timeout: 60000 });
  },
  // 섹터 상대강도('덜 빠지는 섹터') — 차트기법 발굴 필터. ⚠ 미검증 보조 시그널.
  getSectorStrength() {
    return apiClient.get('/recommendation/sector-strength', { timeout: 60000 });
  }
};

// 유튜브 참고 의견 — 저장된 분석 결과만 읽는다(화면이 자막 수집·분석을 트리거하지 않음). 추천 점수·순위와 무관.
// 관리자 경로(/admin/**)는 SecurityConfig URL 규칙이 ADMIN 으로 막는다.
export const youtubeOpinionAPI = {
  getStock(stockCode) {
    return apiClient.get(`/youtube-opinions/stocks/${encodeURIComponent(stockCode)}`);
  },
  // 여러 종목 한 번에(최대 20) — 목록에서 종목마다 부르지 말 것
  getSummary(codes) {
    return apiClient.get('/youtube-opinions/summary', { params: { codes: codes.join(',') } });
  },
  getConfig() {
    return apiClient.get('/admin/youtube-opinions/config');
  },
  getVideos() {
    return apiClient.get('/admin/youtube-opinions/videos');
  },
  registerVideo(payload) {
    return apiClient.post('/admin/youtube-opinions/videos', payload);
  },
  uploadTranscript(videoId, format, content) {
    return apiClient.post(`/admin/youtube-opinions/videos/${encodeURIComponent(videoId)}/transcript`,
      { format, content }, { timeout: 60000 });
  },
  analyze(videoId) {
    return apiClient.post(`/admin/youtube-opinions/videos/${encodeURIComponent(videoId)}/analyze`);
  },
  getRuns(videoId) {
    return apiClient.get(`/admin/youtube-opinions/videos/${encodeURIComponent(videoId)}/runs`);
  },
  getReviewQueue() {
    return apiClient.get('/admin/youtube-opinions/review');
  },
  review(opinionId, decision, stockCode) {
    return apiClient.post(`/admin/youtube-opinions/opinions/${opinionId}/review`,
      stockCode ? { decision, stockCode } : { decision });
  }
};

// 간편 사용을 위한 export
export const signup = (signupData) => authAPI.signup(signupData);
export const getPendingUsers = () => userSettingsAPI.getPendingUsers();
export const approveUser = (userId, status) => userSettingsAPI.approveUser(userId, status);

