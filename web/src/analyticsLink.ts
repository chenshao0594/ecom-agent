export type AnalyticsLink = {
  kind: string
  report: string
  item?: string
  revision?: number
  metric?: string
}

export function analyticsLink(target: string, connection: string, kind: string): AnalyticsLink | undefined {
  const [source, reportKind, report, item, revision, metric] = target.split('~')
  if (source !== connection || !report || !/^[a-f0-9-]{36}$/.test(report)) return
  if (reportKind !== kind && !(kind === 'LIVES' && ['LIVE_MARKETING', 'LIVE_AFFILIATE'].includes(reportKind)))
    return
  if (item && (!/^\d{1,40}$/.test(item) || !/^[1-9]\d*$/.test(revision))) return
  if (metric && !['ONRR', 'NBFR', 'RETURNS'].includes(metric)) return
  return { kind: reportKind, metric, report, item, revision: item ? Number(revision) : undefined }
}
