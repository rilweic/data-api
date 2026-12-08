import axios, { type AxiosInstance } from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiResponse } from './types'

export function createApiClient(baseURL: string, tokenStorageKey = 'data_api_token'): AxiosInstance {
  const client = axios.create({
    baseURL,
    timeout: 15000,
  })

  client.interceptors.request.use((config) => {
    const token = localStorage.getItem(tokenStorageKey)
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    return config
  })

  client.interceptors.response.use(
    (resp) => {
      const body = resp.data as ApiResponse<unknown>
      if (body && typeof body.code === 'string' && body.code !== '0') {
        ElMessage.error(body.message || '请求失败')
        return Promise.reject(new Error(body.message || body.code))
      }
      return resp
    },
    (error) => {
      const msg = error.response?.data?.message || error.message || '网络异常'
      if (error.response?.status === 401) {
        localStorage.removeItem(tokenStorageKey)
      }
      ElMessage.error(msg)
      return Promise.reject(error)
    },
  )

  return client
}
