import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useState,
  type ReactNode,
} from 'react'
import { request, restoreBrowserSession, signInBrowser, signOutBrowser, UNAUTHORIZED_EVENT } from '../api/client'
import type { AuthUser } from '../api/types'

interface AuthContextValue {
  user: AuthUser | null
  /** true — первоначальная проверка сессии завершилась. */
  ready: boolean
  login(email: string, password: string): Promise<void>
  register(email: string, password: string): Promise<void>
  logout(): Promise<void>
}

const AuthContext = createContext<AuthContextValue | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<AuthUser | null>(null)
  const [ready, setReady] = useState(false)

  useEffect(() => {
    const controller = new AbortController()
    // One-way cleanup of credentials left by older builds; never read or send them.
    try { localStorage.removeItem('pt.token') } catch { /* Storage is optional. */ }
    restoreBrowserSession(controller.signal)
      .then((authenticated) => authenticated ? request<AuthUser>('/auth/me', { signal: controller.signal }) : null)
      .then((me) => {
        if (!controller.signal.aborted) setUser(me)
      })
      .catch(() => {
        if (!controller.signal.aborted) setUser(null)
      })
      .finally(() => {
        if (!controller.signal.aborted) setReady(true)
      })
    return () => controller.abort()
  }, [])

  useEffect(() => {
    const onUnauthorized = () => setUser(null)
    window.addEventListener(UNAUTHORIZED_EVENT, onUnauthorized)
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, onUnauthorized)
  }, [])

  const login = useCallback(async (email: string, password: string) => {
    await signInBrowser(email, password)
    setUser(await request<AuthUser>('/auth/me'))
  }, [])

  const register = useCallback(async (email: string, password: string) => {
    await signInBrowser(email, password, { register: true })
    setUser(await request<AuthUser>('/auth/me'))
  }, [])

  const logout = useCallback(async () => {
    await signOutBrowser()
  }, [])

  return (
    <AuthContext.Provider value={{ user, ready, login, register, logout }}>
      {children}
    </AuthContext.Provider>
  )
}

export function useAuth(): AuthContextValue {
  const value = useContext(AuthContext)
  if (!value) {
    throw new Error('useAuth должен вызываться внутри AuthProvider')
  }
  return value
}
