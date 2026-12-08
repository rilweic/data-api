import axios, { type AxiosInstance, type InternalAxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiResponse } from './types'

interface TokenScopedRequestConfig extends InternalAxiosRequestConfig {
  _requestToken?: string | null
}

export function createApiClient(baseURL: string, tokenStorageKey = 'data_api_token'): AxiosInstance {
  const client = axios.create({
    baseURL,
    timeout: 15000,
  })

  client.interceptors.request.use((rawConfig) => {
    const config = rawConfig as TokenScopedRequestConfig
    const token = localStorage.getItem(tokenStorageKey)
    config._requestToken = token
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    return config
  })

  client.interceptors.response.use(
    (resp) => {
      const body = resp.data as ApiResponse<unknown>
      if (body && typeof body.code === 'string' && body.code !== '0') {
        const requestToken = (resp.config as TokenScopedRequestConfig | undefined)?._requestToken
        const currentToken = localStorage.getItem(tokenStorageKey)
        if (!requestToken || !currentToken || currentToken === requestToken) {
          ElMessage.error(body.message || '请求失败')
        }
        return Promise.reject(new Error(body.message || body.code))
      }
      return resp
    },
    (error) => {
      if (axios.isCancel(error)) {
        return Promise.reject(error)
      }
      const requestToken = (error.config as TokenScopedRequestConfig | undefined)?._requestToken
      const currentToken = localStorage.getItem(tokenStorageKey)
      // Ignore stale responses/401s belonging to a previous account session after account switch!
      if (requestToken && currentToken && currentToken !== requestToken) {
        return Promise.reject(error)
      }
      const msg = error.response?.data?.message || error.message || '网络异常'
      if (error.response?.status === 401) {
        if (!currentToken || currentToken === requestToken) {
          localStorage.removeItem(tokenStorageKey)
          window.dispatchEvent(new CustomEvent('data-api:unauthorized', { detail: tokenStorageKey }))
        }
      }
      ElMessage.error(msg)
      return Promise.reject(error)
    },
  )

  return client
}
