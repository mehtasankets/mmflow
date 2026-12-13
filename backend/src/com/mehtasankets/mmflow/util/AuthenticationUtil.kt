package com.mehtasankets.mmflow.util

import com.mehtasankets.mmflow.app.isProdMode
import com.mehtasankets.mmflow.app.loggedInUsersCache
import com.mehtasankets.mmflow.domain.User
import com.mehtasankets.mmflow.domain.UserSession
import io.ktor.application.ApplicationCall
import io.ktor.sessions.sessions

class UnauthorizedException(message: String = "Unauthenticated call") : RuntimeException(message)

object AuthenticationUtil {
    fun authenticate(
        call: ApplicationCall,
        loggedInUsers: Map<String, User> = loggedInUsersCache
    ): Pair<Boolean, String> {
        val userSession = call.sessions.get(Constants.USER_SESSION_HEADER) as? UserSession
        if (userSession == null || userSession.sessionId == "unknown") {
            return false to "unknown"
        }
        if (isProdMode() && !loggedInUsers.containsKey(userSession.sessionId)) {
            return false to userSession.sessionId
        }
        return true to userSession.sessionId
    }
}
