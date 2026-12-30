import quote from '../../examples/quotes.csv?raw'
import evidence from '../../examples/evidence.csv?raw'
import orderBook from '../../examples/tiktok-order-book.csv?raw'
import settlementBook from '../../examples/tiktok-settlement-book.csv?raw'
import stockBook from '../../examples/tiktok-stock-book.csv?raw'
import observations from '../../examples/observations.csv?raw'
import payouts from '../../examples/tiktok-payouts.csv?raw'
import receipts from '../../examples/bank-receipts.csv?raw'
import performance from '../../examples/performance.csv?raw'
import sales from '../../examples/orders.csv?raw'
import { api } from './api'

export const samples: Record<string, { name: string; text: string }> = {
  QUOTE: { name: '样例-供应商报价.csv', text: quote },
  EVIDENCE: { name: '样例-评价与竞品.csv', text: evidence },
  OBSERVATION: { name: '样例-库存与反馈.csv', text: observations },
  PAYOUT_BOOK: { name: 'TikTok-平台打款明细.csv', text: payouts },
  BANK_BOOK: { name: '银行到账明细.csv', text: receipts },
  PERFORMANCE: { name: '样例-转化与库存周转.csv', text: performance },
  ORDER_BOOK: { name: 'TikTok-订单核对表.csv', text: orderBook },
  SETTLEMENT_BOOK: { name: 'TikTok-结算核对表.csv', text: settlementBook },
  STOCK_BOOK: { name: 'TikTok-库存核对表.csv', text: stockBook },
  SALES: { name: '样例-经营报表.csv', text: sales },
}
export async function upload(base: string, shop: string, kind: string, file: File) {
  const data = new FormData()
  data.append('file', file)
  data.append('kind', kind)
  data.append('shop', shop)
  return api<{ id: string; count: number; duplicate: boolean; archivePending?: boolean; archived?: boolean }>(
    base + '/materials',
    'POST',
    data,
  )
}
export function sampleFile(kind: string) {
  const { name, text } = samples[kind]
  return new File([text], name, { type: 'text/csv' })
}
