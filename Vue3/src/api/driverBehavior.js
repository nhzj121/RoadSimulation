/** 复用地图的 HTTP 客户端。批量接口直接返回 Batch，没有额外的 data 包装。
 * @param {import('axios').AxiosInstance} http
 * @param {string} runId
 * @param {import('../types/simulation').DriverBehaviorQuery['assignments']} assignments
 * @param {AbortSignal} signal
 * @returns {Promise<import('../types/simulation').DriverBehaviorBatch>}
 */
export async function queryDriverBehaviors(http, runId, assignments, signal) {
  const response = await http.post('/api/simulation/driver-behaviors/query',
    { runId, assignments }, { signal, timeout: 10000 })
  return response.data
}
