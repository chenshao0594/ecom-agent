export const loginStages: Record<string, string> = {
  QUEUED: '等待分配',
  STARTING: '创建桌面',
  WAITING: '等待接管',
  MANUAL: '人工登录',
  SUSPENDED: '接管已暂停',
  READY: '等待交还',
  VERIFYING: '正在核验',
  EXCHANGING: '正在核验',
  AUTHORIZED: '已核验',
  PAUSED: '未通过',
  STOPPED: '已停止',
}

export type Meter = {
  engine?: string
  meter_state?: string
  input_units?: number | null
  output_units?: number | null
  elapsed_ms?: number | null
}

export function consumption(row: Meter) {
  const input = row.input_units,
    output = row.output_units
  if (input != null && output != null) {
    const units = row.engine === 'REPLAY' ? '模拟 Token' : 'Token'
    return `输入 ${input} · 输出 ${output} · 合计 ${input + output} ${units}`
  }
  if (input != null || output != null)
    return `输入 ${input ?? '未知'} · 输出 ${output ?? '未知'} · Token 总数未知`
  if (row.meter_state === 'RESERVED') return '等待调用'
  if (row.meter_state === 'STARTED') return '等待计量'
  if (row.meter_state === 'UNKNOWN' || row.meter_state === 'SETTLED') return 'Token 未知'
  return '0 Token · 未调用模型'
}

export function duration(ms?: number | null) {
  if (ms == null) return '耗时未记录'
  if (ms < 1000) return `耗时 ${ms} 毫秒`
  if (ms < 60000) return `耗时 ${(ms / 1000).toFixed(2)} 秒`
  return `耗时 ${Math.floor(ms / 60000)} 分 ${Math.floor((ms % 60000) / 1000)} 秒`
}

export function taskResult(tenant: string, tenantId: number, task: string) {
  return (
    '/?targetTenant=' + tenantId + '#/' + encodeURIComponent(tenant) + '/tasks/' + encodeURIComponent(task)
  )
}
