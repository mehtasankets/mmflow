import { observable, action } from 'mobx'
import User from './User'
import authService from '../api/AuthService'
import {
    SESSION_EXPIRED_EVENT,
    SESSION_STORAGE_KEY,
    clearStoredSession
} from '../api/Session'

const defaultUser = new User("", "unknown", "", "")

class UserStore {
    // User info
    @observable user = defaultUser

    @observable isAuthenticated = false

    constructor() {
        this.restoreSession()
        window.addEventListener(SESSION_EXPIRED_EVENT, this.clearSession)
    }

    @action clearSession = () => {
        this.user = defaultUser
        this.isAuthenticated = false
        clearStoredSession()
    }

    @action restoreSession = () => {
        const serializedUser = window.localStorage.getItem(SESSION_STORAGE_KEY)
        if (!serializedUser) {
            return
        }

        try {
            const user = JSON.parse(serializedUser)
            if (!user.sessionId) {
                clearStoredSession()
                return
            }
            this.user = new User(user.sessionId, user.idToken, user.displayName, user.profilePicUrl)
            this.isAuthenticated = true
        } catch (e) {
            console.error("From userStore.restoreSession:", e)
            clearStoredSession()
        }
    }

    persistSession = (user) => {
        window.localStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify({
            sessionId: user.sessionId,
            idToken: user.idToken,
            displayName: user.displayName,
            profilePicUrl: user.profilePicUrl
        }))
    }

    @action login = async (user, callback) => {
        try {
            user.sessionId = await authService.login(user)
            this.user = user
            this.isAuthenticated = true
            this.persistSession(user)
            callback()
        } catch (e) {
            console.error("From userStore.login:", e)
            this.clearSession()
        }
    }

    @action logout = async (callback) => {
        try {
            await authService.logout(this.user)
        } catch (e) {
            console.error("From userStore.logout:", e)
        } finally {
            this.clearSession()
            callback()
        }
    }

    @action loginForDev = async (callback) => {
        const user = new User("", "dev-user", "Local Dev User", "")
        try {
            user.sessionId = await authService.login(user)
            this.user = user
            this.isAuthenticated = true
            this.persistSession(user)
            callback()
        } catch (e) {
            console.error("From userStore.loginForDev:", e)
            this.clearSession()
        }
    }
}

const userStore = new UserStore()
export default userStore
