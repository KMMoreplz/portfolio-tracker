import { useState } from 'react'
import { NavLink, Outlet } from 'react-router-dom'
import { useAuth } from '../auth/AuthContext'
import { useSelectedLedger } from '../SelectedLedger'

const NAV_ITEMS = [
  { to: '/', label: 'Дашборд', end: true },
  { to: '/accounts', label: 'Счета и журнал', end: false },
  { to: '/transactions', label: 'Сделки', end: false },
  { to: '/calendar', label: 'Дивидендный календарь', end: false },
  { to: '/rebalance', label: 'Ребалансировка', end: false },
  { to: '/settings', label: 'Настройки', end: false },
]

/** Шапка с навигацией и выходом; содержимое страниц — <Outlet/>. */
export default function Layout() {
  const { user, logout } = useAuth()
  const { selected } = useSelectedLedger()
  const [leaving, setLeaving] = useState(false)
  const [logoutError, setLogoutError] = useState('')

  async function signOut() {
    setLogoutError('')
    setLeaving(true)
    try {
      await logout()
    } catch (error) {
      setLogoutError(error instanceof Error ? error.message : 'Не удалось выйти из приложения')
    } finally {
      setLeaving(false)
    }
  }

  return (
    <div className="app">
      <header className="app-header">
        <div className="app-brand">Portfolio Tracker</div>
        <nav className="app-nav">
          {NAV_ITEMS.map((item) => (
            <NavLink
              key={item.to}
              to={item.to === '/accounts' && selected ? `/accounts/${encodeURIComponent(selected)}` : item.to}
              end={item.end}
              className={({ isActive }) => (isActive ? 'nav-link active' : 'nav-link')}
            >
              {item.label}
            </NavLink>
          ))}
        </nav>
        <div className="app-user">
          <span className="app-user-email">{user?.email}</span>
          <button type="button" className="btn btn-ghost" disabled={leaving} onClick={signOut}>
            Выйти
          </button>
        </div>
      </header>
      {logoutError && <p role="alert">{logoutError}</p>}
      <main className="app-main">
        <Outlet />
      </main>
    </div>
  )
}
