import { Navigate, Route, Routes } from 'react-router-dom'
import { useAuth } from './auth/AuthContext'
import Layout from './components/Layout'
import AccountsPage from './pages/AccountsPage'
import AuthPage from './pages/AuthPage'
import CalendarPage from './pages/CalendarPage'
import DashboardPage from './pages/DashboardPage'
import LegacyDashboardPage from './pages/LegacyDashboardPage'
import { SelectedLedgerProvider } from './SelectedLedger'
import RebalancePage from './pages/RebalancePage'
import SecurityPage from './pages/SecurityPage'
import SettingsPage from './pages/SettingsPage'
import TransactionsPage from './pages/TransactionsPage'
import { PortfoliosProvider } from './portfolios/PortfoliosContext'

export default function App() {
  const { user, ready } = useAuth()

  if (!ready) {
    return <div className="page-loading">Загрузка…</div>
  }

  if (!user) {
    return (
      <Routes>
        <Route path="/login" element={<AuthPage mode="login" />} />
        <Route path="/register" element={<AuthPage mode="register" />} />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    )
  }

  return (
    <SelectedLedgerProvider key={user.id}>
      <Routes>
        <Route element={<Layout />}>
          <Route path="/" element={<DashboardPage />} />
          <Route path="/legacy" element={<PortfoliosProvider><LegacyDashboardPage /></PortfoliosProvider>} />
          <Route path="/accounts" element={<AccountsPage />} />
          <Route path="/accounts/:accountId" element={<AccountsPage />} />
          <Route path="/transactions" element={<PortfoliosProvider><TransactionsPage /></PortfoliosProvider>} />
          <Route path="/calendar" element={<CalendarPage />} />
          <Route path="/rebalance" element={<RebalancePage />} />
          <Route path="/security/:ticker" element={<SecurityPage />} />
          <Route path="/settings" element={<SettingsPage />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Route>
        <Route path="/login" element={<Navigate to="/" replace />} />
        <Route path="/register" element={<Navigate to="/" replace />} />
      </Routes>
    </SelectedLedgerProvider>
  )
}
