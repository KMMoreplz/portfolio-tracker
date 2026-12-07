/** Обёртка fetch: серверная сессия и отдельная привязка текущей вкладки. */

export class ApiError extends Error {
  readonly status: number
  readonly fieldErrors: Record<string, string>
  readonly code?: string

  constructor(status: number, message: string, fieldErrors: Record<string, string>, code?: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.fieldErrors = fieldErrors
    this.code = code
  }
}

/** Истечение, смена личности или отказ проверки CSRF. */
export const UNAUTHORIZED_EVENT = 'pt:unauthorized'

export interface RequestOptions {
  method?: string
  body?: unknown
  /** true — ходить в market-data-service (префикс /market), иначе portfolio-service (/api). */
  market?: boolean
  signal?: AbortSignal
}

interface CsrfToken { headerName: string; token: string }
interface BoundSession { readonly userId: string; readonly csrf: CsrfToken }
const safeMethods = new Set(['GET', 'HEAD', 'OPTIONS', 'TRACE'])
const userHeader = 'X-Session-User'
// A JS module instance belongs to this tab, not to the shared cookie jar.
let session: BoundSession | null = null
let signingIn = false

function sessionChanged() {
  return new ApiError(401, 'Сессия изменилась или истекла. Войдите снова.', {})
}

function invalidate(expected: BoundSession | null) {
  if (!expected || session !== expected) return
  session = null
  window.dispatchEvent(new Event(UNAUTHORIZED_EVENT))
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  if (options.market) return (await exchange<T>(path, options)).payload

  const expected = session
  if (!expected) throw sessionChanged()
  try {
    return (await exchange<T>(path, options, expected.csrf, expected)).payload
  } catch (error) {
    // Never refresh or retry a mutation after a refusal. A domain 403 is not a CSRF refusal.
    if (!options.signal?.aborted && error instanceof ApiError && (error.status === 401 || error.code === 'CSRF')) {
      invalidate(expected)
    }
    throw error
  }
}

async function readCsrf(signal?: AbortSignal) {
  const { payload: csrf, userId } = await exchange<CsrfToken>('/auth/csrf', { signal })
  if (csrf?.headerName !== 'X-CSRF-TOKEN' || typeof csrf.token !== 'string' || csrf.token.length === 0) {
    throw new ApiError(0, 'Не удалось получить CSRF-токен', {})
  }
  return { csrf, userId }
}

/** Called once on entry; never called as recovery for a refused action. */
export async function restoreBrowserSession(signal?: AbortSignal): Promise<boolean> {
  const snapshot = await readCsrf(signal)
  signal?.throwIfAborted()
  if (!snapshot.userId) return false
  session = { ...snapshot, userId: snapshot.userId }
  return true
}

/** Explicit credential transition (or initial demo login when no session exists). */
export async function signInBrowser(email: string, password: string,
                                    { register = false, signal }: { register?: boolean; signal?: AbortSignal } = {}) {
  if (signingIn) throw new ApiError(0, 'Дождитесь завершения входа', {})
  signingIn = true
  const previous = session
  try {
    const { csrf } = previous ?? await readCsrf(signal)
    if (register) await exchange('/auth/register', { body: { email, password }, signal }, csrf)
    const login = await exchange<void>('/auth/login', { body: new URLSearchParams({ email, password }), signal }, csrf)
    if (!login.userId) throw sessionChanged()
    invalidate(previous)
    // Spring creates a new session and invalidates the previous CSRF token on successful login.
    const snapshot = await readCsrf(signal)
    signal?.throwIfAborted()
    if (snapshot.userId !== login.userId) throw sessionChanged()
    session = { csrf: snapshot.csrf, userId: login.userId }
  } catch (error) {
    invalidate(previous)
    throw error
  } finally {
    signingIn = false
  }
}

export async function signOutBrowser(): Promise<void> {
  const expected = session
  if (!expected) return
  try {
    await exchange('/auth/logout', { method: 'POST' }, expected.csrf)
    invalidate(expected)
  } catch (error) {
    if (error instanceof ApiError && (error.status === 401 || error.code === 'CSRF')) invalidate(expected)
    throw error
  }
}

async function exchange<T>(path: string, options: RequestOptions, csrf?: CsrfToken, expected?: BoundSession) {
  const base = options.market ? '/market' : '/api'
  const form = options.body instanceof URLSearchParams
  const body = form ? options.body as URLSearchParams : options.body !== undefined ? JSON.stringify(options.body) : undefined
  const method = (options.method ?? (body !== undefined ? 'POST' : 'GET')).toUpperCase()
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined && !form) headers['Content-Type'] = 'application/json'
  if (!options.market && !safeMethods.has(method)) {
    if (!csrf) throw sessionChanged()
    headers[csrf.headerName] = csrf.token
  }

  let response: Response
  try {
    response = await fetch(base + path, {
      method,
      headers,
      body,
      signal: options.signal,
      credentials: options.market ? 'omit' : 'include',
      redirect: 'error',
    })
  } catch {
    throw new ApiError(0, 'Сервер недоступен — проверьте, что backend запущен', {})
  }

  // Compare exact decimal strings even when a database identity exceeds Number.MAX_SAFE_INTEGER.
  const userId = response.headers.get(userHeader)
  if (expected && (expected !== session ||
      ((response.ok || userId !== null) && userId !== expected.userId))) throw sessionChanged()
  if (response.status === 204) return { payload: undefined as T, userId }

  const text = await response.text()
  if (expected && expected !== session) throw sessionChanged()
  let payload: unknown = null
  if (text) {
    try {
      payload = JSON.parse(text)
    } catch {
      payload = null
    }
  }

  if (!response.ok) {
    const body = payload as { error?: string; message?: string; fieldErrors?: Array<{ field: string; message: string }> } | null
    const fieldErrors: Record<string, string> = {}
    for (const error of body?.fieldErrors ?? []) {
      fieldErrors[error.field] = error.message
    }
    throw new ApiError(response.status, body?.message ?? `Ошибка запроса (${response.status})`, fieldErrors, body?.error)
  }

  return { payload: payload as T, userId }
}
