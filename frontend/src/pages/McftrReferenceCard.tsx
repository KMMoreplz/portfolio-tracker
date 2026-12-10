import { useEffect, useState } from 'react'
import { request } from '../api/client'
import { mcftrChange, mcftrClose, mcftrDate } from '../api/mcftrReference'
import type { McftrReference } from '../api/mcftrReference'

export default function McftrReferenceCard() {
  const [line, setLine] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    const controller = new AbortController()
    request<McftrReference>('/market-reference/mcftr', { signal: controller.signal })
      .then(value => {
        if (!value.available || value.close === null || value.date === null || value.source !== 'МосБиржа (ИСС)') {
          setLine(null)
          return
        }
        setLine(`${mcftrClose(value.close)} · ${mcftrChange(value.changePercent)} · ${mcftrDate(value.date)}`)
      })
      .catch(() => { if (!controller.signal.aborted) setLine(null) })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [])

  return <section className="card" aria-label="Справочный индекс MCFTR">
    <h2 className="card-title">Индекс МосБиржи полной доходности (MCFTR)</h2>
    <p>{loading ? 'Загрузка…' : line ?? 'Недоступно'}</p>
    <p className="muted small">МосБиржа (ИСС) · дата закрытия по МСК</p>
  </section>
}
