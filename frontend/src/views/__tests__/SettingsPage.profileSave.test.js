import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

/**
 * 설정 화면의 프로필 저장 — 빈 이메일은 '지움'으로 저장된다(2026-12-11).
 * 그래서 프로필을 받지 못한 화면의 빈칸은 저장하지 않는다 — 그대로 보내면 이메일이 조용히 지워진다.
 */
vi.mock('../../utils/api', () => ({
  default: { get: vi.fn(() => Promise.resolve({ data: {} })), post: vi.fn(() => Promise.resolve({ data: {} })) },
  userSettingsAPI: { getProfile: vi.fn(), updateProfile: vi.fn() }
}))
vi.mock('../../utils/webauthn', () => ({
  isWebauthnSupported: () => false,
  registerWebauthn: vi.fn(),
  listCredentials: vi.fn(),
  deleteCredential: vi.fn()
}))
vi.mock('../../utils/auth', () => ({ UserManager: { logout: vi.fn() } }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))

import { userSettingsAPI } from '../../utils/api'
import SettingsPage from '../SettingsPage.vue'

const PROFILE = { username: 'bob', name: '홍길동', email: 'bob@example.com', phone: '010-0000-0000', role: 'USER' }

const mountPage = async () => {
  const w = mount(SettingsPage, { global: { stubs: { BackButton: true, RouterLink: true } } })
  await flushPromises()
  return w
}
const saveProfile = async (w) => {
  await w.findAll('button').find((b) => b.text() === '프로필 저장').trigger('click')
  await flushPromises()
}

describe('SettingsPage — 프로필 저장', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    userSettingsAPI.getProfile.mockResolvedValue({ data: { success: true, data: { ...PROFILE } } })
    userSettingsAPI.updateProfile.mockImplementation((sent) =>
      Promise.resolve({ data: { success: true, data: { ...PROFILE, ...sent } } }))
  })

  it('이메일을 비우고 저장하면 빈 이메일을 보낸다', async () => {
    const w = await mountPage()

    await w.find('input[type="email"]').setValue('')
    await saveProfile(w)

    expect(userSettingsAPI.updateProfile).toHaveBeenCalledWith({
      name: '홍길동', email: '', phone: '010-0000-0000'
    })
    expect(w.text()).toContain('프로필이 저장되었습니다.')
  })

  it.each([
    ['조회가 실패하면', () => userSettingsAPI.getProfile.mockRejectedValue(new Error('502'))],
    ['조회가 거절되면', () => userSettingsAPI.getProfile.mockResolvedValue({ data: { success: false } })]
  ])('프로필 %s 저장하지 않고 까닭을 말한다 — 빈칸이 이메일을 지우지 않게', async (_, fail) => {
    fail()
    const w = await mountPage()

    await w.find('input[placeholder="이름을 입력하세요"]').setValue('홍길동')
    await saveProfile(w)

    expect(userSettingsAPI.updateProfile).not.toHaveBeenCalled()
    expect(w.text()).toContain('프로필을 불러오지 못했습니다')
  })
})
