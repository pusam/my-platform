import { createApp } from 'vue'
import { createRouter, createWebHistory } from 'vue-router'
import App from './App.vue'
import { TokenManager, UserManager } from './utils/auth'
import { consumeInjectedAuthToken } from './utils/nativeBridge'
import { installAppUpdate } from './utils/appUpdate'

// 초기 로딩에 필요한 페이지만 정적 import
import Login from './views/Login.vue'
import NotFound from './views/NotFound.vue'
import Signup from './views/Signup.vue'
import ForgotPassword from './views/ForgotPassword.vue'

// 나머지는 lazy loading (코드 스플리팅)
const AdminDashboard = () => import('./views/AdminDashboard.vue')
const UserDashboard = () => import('./views/UserDashboard.vue')
const BoardPage = () => import('./views/BoardPage.vue')
// GoldPricePage, SilverPricePage, OilPricePage → GlobalFuturesPage에 탭으로 통합됨 (redirect)
const MyContentPage = () => import('./views/MyContentPage.vue')
const SettingsPage = () => import('./views/SettingsPage.vue')
const AssetManagement = () => import('./views/AssetManagement.vue')
const FileManager = () => import('./views/FileManager.vue')
const FinanceManagement = () => import('./views/FinanceManagement.vue')
const CarManagement = () => import('./views/CarManagement.vue')
const DietManagement = () => import('./views/DietManagement.vue')
const ExerciseManagement = () => import('./views/ExerciseManagement.vue')
const LottoAnalyzerPage = () => import('./views/LottoAnalyzerPage.vue')
const UserManagement = () => import('./views/UserManagement.vue')
const ActivityLogs = () => import('./views/ActivityLogs.vue')
// /research, /paper-trading 등 레거시 경로는 StockTradingDashboardV2 sub-tab으로 redirect
const StockDetailDashboard = () => import('./views/StockDetailDashboard.vue')
const StockTradingDashboardV2 = () => import('./views/StockTradingDashboardV2.vue')
const GlobalFuturesPage = () => import('./views/GlobalFuturesPage.vue')
const BatchJobMonitor = () => import('./components/admin/BatchJobMonitor.vue')
// 판정 관제실 — 운영자 전용 콘솔(주식 허브 탭이 아니라 별도 라우트).
const ControlRoomView = () => import('./views/ControlRoomView.vue')
// 내 사이트 바로가기 — 주식 화면이 아닌 운영 편의 화면(로그인 뒤, 본인 목록만).
const SiteLinksPage = () => import('./views/SiteLinksPage.vue')

const router = createRouter({
  history: createWebHistory(),
  scrollBehavior(to, from, savedPosition) {
    // 브라우저 뒤로가기 시 이전 스크롤 위치 복원
    if (savedPosition) {
      return savedPosition
    }
    // 그 외에는 항상 맨 위로
    return { top: 0, behavior: 'smooth' }
  },
  routes: [
    {
      path: '/',
      redirect: '/login'
    },
    {
      path: '/login',
      name: 'Login',
      component: Login
    },
    {
      path: '/signup',
      name: 'Signup',
      component: Signup
    },
    {
      path: '/forgot-password',
      name: 'ForgotPassword',
      component: ForgotPassword
    },
    {
      path: '/dashboard',
      redirect: '/user'
    },
    {
      path: '/admin',
      name: 'AdminDashboard',
      component: AdminDashboard,
      // /admin/users, /admin/logs, /admin/batch 는 adminOnly 있는데 메인은 빠져있던 누락 보정.
      // 백엔드 SecurityConfig 가 /api/admin/** 를 hasRole("ADMIN") 으로 막아 데이터는 안 새지만
      // 일반 USER 가 페이지 진입해서 빈 화면/401 보는 UX 깨짐 방지.
      meta: { requiresAuth: true, adminOnly: true }
    },
    {
      path: '/user',
      name: 'UserDashboard',
      component: UserDashboard,
      meta: { requiresAuth: true }
    },
    {
      path: '/board',
      name: 'BoardPage',
      component: BoardPage,
      meta: { requiresAuth: true }
    },
    {
      path: '/gold',
      redirect: '/global-futures'
    },
    {
      path: '/silver',
      redirect: '/global-futures'
    },
    {
      path: '/my-content',
      name: 'MyContent',
      component: MyContentPage,
      meta: { requiresAuth: true }
    },
    {
      path: '/settings',
      name: 'Settings',
      component: SettingsPage,
      meta: { requiresAuth: true }
    },
    {
      path: '/asset',
      name: 'AssetManagement',
      component: AssetManagement,
      meta: { requiresAuth: true }
    },
    {
      path: '/files',
      name: 'FileManager',
      component: FileManager,
      meta: { requiresAuth: true }
    },
    {
      path: '/finance',
      name: 'FinanceManagement',
      component: FinanceManagement,
      meta: { requiresAuth: true }
    },
    {
      path: '/car',
      name: 'CarManagement',
      component: CarManagement,
      meta: { requiresAuth: true }
    },
    {
      path: '/diet',
      name: 'DietManagement',
      component: DietManagement,
      meta: { requiresAuth: true }
    },
    {
      path: '/exercise',
      name: 'ExerciseManagement',
      component: ExerciseManagement,
      meta: { requiresAuth: true }
    },
    {
      path: '/lotto',
      name: 'LottoAnalyzerPage',
      component: LottoAnalyzerPage,
      meta: { requiresAuth: true }
    },
    {
      path: '/sector',
      redirect: '/stock-dashboard?tab=market'
    },
    {
      path: '/news',
      redirect: '/stock-dashboard?tab=market&sub=news'
    },
    {
      path: '/investor',
      redirect: '/stock-dashboard?tab=market&sub=investor'
    },
    {
      path: '/investor-trades',
      redirect: '/stock-dashboard?tab=market&sub=investor'
    },
    {
      path: '/consecutive-buy',
      redirect: '/stock-dashboard?tab=market&sub=investor'
    },
    {
      path: '/investor-surge',
      redirect: '/stock-dashboard?tab=market&sub=investor'
    },
    {
      path: '/investor-stock/:stockCode',
      redirect: to => `/stock/${to.params.stockCode}`
    },
    {
      path: '/earnings-screener',
      redirect: '/stock-dashboard?tab=discover&sub=screener'
    },
    {
      path: '/research',
      redirect: '/stock-dashboard?tab=discover'
    },
    {
      path: '/market-timing',
      redirect: '/stock-dashboard?tab=market&sub=timing'
    },
    {
      path: '/trading-indicators',
      redirect: '/stock-dashboard'
    },
    {
      path: '/stock-dashboard',
      name: 'StockTradingDashboardV2',
      component: StockTradingDashboardV2,
      meta: { requiresAuth: true }
    },
    {
      path: '/ai-stock',
      redirect: '/stock-dashboard?tab=discover'
    },
    {
      path: '/ai-strategy',
      redirect: '/stock-dashboard?tab=discover&sub=ai-strategy'
    },
    {
      path: '/stock-detail',
      redirect: '/stock-dashboard'
    },
    {
      path: '/stock/:stockCode',
      name: 'StockDetailWithCode',
      component: StockDetailDashboard,
      meta: { requiresAuth: true }
    },
    {
      // redirect 레코드의 meta 는 가드에서 평가되지 않는다(최종 목적지 meta 만 적용) —
      // 죽은 adminOnly 를 남겨두면 "가드가 있다"고 오인하므로 제거. 실권한은 백엔드가 게이트.
      path: '/paper-trading',
      redirect: '/stock-dashboard?tab=trade'
    },
    {
      path: '/oil',
      redirect: '/global-futures'
    },
    {
      path: '/global-futures',
      name: 'GlobalFutures',
      component: GlobalFuturesPage,
      meta: { requiresAuth: true }
    },
    {
      path: '/admin/users',
      name: 'UserManagement',
      component: UserManagement,
      meta: { requiresAuth: true, adminOnly: true }
    },
    {
      path: '/admin/logs',
      name: 'ActivityLogs',
      component: ActivityLogs,
      meta: { requiresAuth: true, adminOnly: true }
    },
    {
      path: '/admin/batch',
      name: 'BatchJobMonitor',
      component: BatchJobMonitor,
      meta: { requiresAuth: true, adminOnly: true }
    },
    {
      // 판정 관제실 — 읽기 전용 운영 콘솔.
      // ⚠ "새 주식 화면(라우트) 금지 → 탭/서브탭에 흡수" 규칙의 명시적 예외다. 관제실은 종목을
      //   보는 주식 허브 화면이 아니라 판정/게이트/플래그를 보는 운영 콘솔이라 GNB 4탭에
      //   들어갈 자리가 없다. 상세는 docs/CONTROL_ROOM.md.
      path: '/control-room',
      name: 'ControlRoom',
      component: ControlRoomView,
      meta: { requiresAuth: true, adminOnly: true }
    },
    {
      // 내 사이트 바로가기 — 한 서버에 올린 개인 사이트들의 주소 모음(2026-11-12).
      // 주식 화면이 아니라 운영 편의 화면이다: 종목·시세·추천 화면은 여전히 허브 탭에 흡수한다(새 주식 라우트 금지 그대로).
      // 목록은 화면 파일에 없고 로그인한 요청에만 API(/api/site-links)가 본인 것만 준다 — 여기에 주소를 적지 말 것.
      path: '/sites',
      name: 'SiteLinks',
      component: SiteLinksPage,
      meta: { requiresAuth: true }
    },
    {
      // 없는 경로는 빈 화면이 아니라 "없다"고 말한다(2026-09-21 디자인 점검).
      // 이전엔 catch-all 이 없어 오타 주소가 콘솔 에러도 없이 완전히 빈 화면으로 떨어졌다 —
      // 사용자가 "사이트가 죽었다"와 구분할 수 없었다. requiresAuth 는 걸지 않는다:
      // 비로그인 상태의 오타까지 /login 으로 튕기면 원래 주소를 잃는다.
      path: '/:pathMatch(.*)*',
      name: 'NotFound',
      component: NotFound
    }
  ]
})

// Navigation guard for authentication
router.beforeEach((to, from, next) => {
  const hasToken = TokenManager.hasToken()
  const atValid = hasToken && TokenManager.isTokenValid()
  // AT(15분) 가 만료됐어도 RT(7일) 가 있으면 API 계층(401 인터셉터)이 자동 갱신하므로 세션 유지.
  // 예전엔 exp 만 보고 RT 까지 지워서 로그인 15분 뒤 첫 이동에 강제 로그아웃되던 버그.
  const canRefresh = !!TokenManager.getRefreshToken()
  const sessionAlive = atValid || canRefresh

  // AT 만료·손상 + RT 도 없을 때만 세션 정리 (RT 가 있으면 보존)
  if (hasToken && !atValid && !canRefresh) {
    UserManager.logout()
  }

  // 인증이 필요한 페이지인데 살아있는 세션이 없는 경우
  if (to.meta.requiresAuth && !sessionAlive) {
    next('/login')
    return
  }

  // ADMIN 전용 페이지 가드
  if (to.meta.adminOnly && localStorage.getItem('role') !== 'ADMIN') {
    next('/user')
    return
  }

  // 이미 살아있는 세션이 있는 상태에서 로그인 접근 시 유저 대시보드로
  if (to.path === '/login' && sessionAlive) {
    next('/user')
    return
  }

  next()
})

// 네이티브 앱(지문 로그인 성공) 토큰 수신 → 자동 로그인
consumeInjectedAuthToken((token) => {
  if (!token) return
  TokenManager.setToken(token)
  if (window.location.pathname === '/login' || window.location.pathname === '/') {
    router.push('/user').catch(() => {})
  }
})

const app = createApp(App)

// 전역 에러 핸들러 — Vue 렌더/setup/watch/mounted 등에서 발생하는 미처리 예외를 캐치.
// 기존엔 silently 무시되어 디버깅 어려웠음. 콘솔에 컨텍스트와 함께 출력.
// 차후 Sentry 등 도입 시 여기서 ship.
app.config.errorHandler = (err, instance, info) => {
  const componentName = instance?.$options?.name || instance?.$?.type?.name || 'unknown'
  console.error(`[Vue ${info}] ${componentName}:`, err)
}

// 라우터 navigation 실패 핸들러 — push().catch 누락 시 silent 실패 회피
router.onError((err) => {
  console.error('[Router Error]', err)
})

// 배포한 새 버전을 열려 있는 화면이 따라가게 한다 — 옛 화면이 새로고침할 때까지 남던 문제(2026-12-28)
installAppUpdate(router)

app.use(router)
app.mount('#app')
