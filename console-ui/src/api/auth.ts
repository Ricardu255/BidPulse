import { request } from './client'
import { IS_MOCK, setAuth } from '@/auth'
import type { AuthUser, Role } from '@/auth'

interface LoginResponse {
  accessToken: string
  refreshToken: string
  username: string
  role: Role
  accessExpiresAt: string
  refreshExpiresAt: string
}

/** 登录：真实后端返回签名 token；mock 模式直接进入管理员身份。 */
export async function login(username: string, password: string): Promise<AuthUser> {
  if (IS_MOCK) {
    const user: AuthUser = { username: username || 'mock-admin', role: 'ADMIN' }
    setAuth('mock-token', user)
    return user
  }
  const result = await request<LoginResponse>('/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  })
  if (result.role !== 'VIEWER' && result.role !== 'OPERATOR' && result.role !== 'ADMIN') {
    throw new Error('服务端返回了未知角色')
  }
  setAuth(result.accessToken, { username: result.username, role: result.role }, result.refreshToken)
  return { username: result.username, role: result.role }
}

/** 注销：撤销服务端 refresh 白名单（best-effort，网络失败也照样本地登出）。 */
export async function logout(refreshToken: string | null): Promise<void> {
  if (IS_MOCK || !refreshToken) return
  try {
    await request('/auth/logout', {
      method: 'POST',
      body: JSON.stringify({ refreshToken }),
    })
  } catch {
    // 本地登出继续进行；服务端 jti 等自然过期
  }
}
