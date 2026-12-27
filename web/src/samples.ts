import quote from '../../examples/quotes.csv?raw'
import evidence from '../../examples/evidence.csv?raw'
import observations from '../../examples/observations.csv?raw'
import sales from '../../examples/orders.csv?raw'
import { api } from './api'

export const samples: Record<string, { name: string; text: string }> = {
  QUOTE: { name: '样例-供应商报价.csv', text: quote },
  EVIDENCE: { name: '样例-评价与竞品.csv', text: evidence },
  OBSERVATION: { name: '样例-库存与反馈.csv', text: observations },
  SALES: { name: '样例-经营报表.csv', text: sales },
}
export async function upload(base: string, shop: string, kind: string, file: File) {
  const data = new FormData()
  data.append('file', file)
  data.append('kind', kind)
  data.append('shop', shop)
  return api<{ id: string; count: number; duplicate: boolean }>(base + '/materials', 'POST', data)
}
export function sampleFile(kind: string) {
  const { name, text } = samples[kind]
  return new File([text], name, { type: 'text/csv' })
}
