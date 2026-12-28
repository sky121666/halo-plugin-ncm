export interface HttpErrorLike {
  isAxiosError?: boolean
  message?: string
  response?: {
    status?: number
    data?: Record<string, unknown>
  }
}

export function isAxiosError(error: unknown): error is HttpErrorLike {
  if (typeof error !== 'object' || error === null) return false
  const candidate = error as HttpErrorLike
  return candidate.isAxiosError === true || (candidate.response !== null && typeof candidate.response === 'object')
}
