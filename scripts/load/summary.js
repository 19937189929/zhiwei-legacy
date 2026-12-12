// 把 k6 的汇总写成 JSON（run_load.py 读取后生成报告），终端只打印一行摘要。
export function handleSummary(data) {
  const out = __ENV.SUMMARY_FILE || '/results/summary.json'
  const m = data.metrics
  const reqs = m.http_reqs ? m.http_reqs.values : { count: 0, rate: 0 }
  const dur = m.http_req_duration ? m.http_req_duration.values : {}
  const failed = m.http_req_failed ? m.http_req_failed.values.rate : 0
  const line = `requests=${reqs.count} rps=${reqs.rate.toFixed(1)} p50=${(dur['p(50)'] || 0).toFixed(0)}ms ` +
    `p95=${(dur['p(95)'] || 0).toFixed(0)}ms p99=${(dur['p(99)'] || 0).toFixed(0)}ms failed=${(failed * 100).toFixed(2)}%\n`
  return { stdout: line, [out]: JSON.stringify(data, null, 2) }
}
