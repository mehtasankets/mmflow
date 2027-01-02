export const SESSION_STORAGE_KEY = 'mmflow-user-session'
export const SESSION_EXPIRED_EVENT = 'mmflow-session-expired'

export const clearStoredSession = () => {
    window.localStorage.removeItem(SESSION_STORAGE_KEY)
}

export const notifySessionExpired = () => {
    clearStoredSession()
    window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT))
}
