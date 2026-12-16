import { createContext, useContext, useState, type ReactNode } from 'react'

const Selection = createContext<{ selected: string; select: (id: string) => void }>({ selected: '', select: () => {} })
export function SelectedLedgerProvider({ children }: { children: ReactNode }) {
  const [selected, select] = useState('')
  return <Selection.Provider value={{ selected, select }}>{children}</Selection.Provider>
}
export const useSelectedLedger = () => useContext(Selection)
