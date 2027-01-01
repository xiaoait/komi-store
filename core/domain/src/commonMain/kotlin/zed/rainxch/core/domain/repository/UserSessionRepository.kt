package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.flowOf
import zed.rainxch.core.domain.model.account.LoginInfo
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile

interface UserSessionRepository {
    fun isUserLoggedIn(): Flow<Boolean>

    fun getUser(): Flow<UserProfile?>

    fun loginInfo(): Flow<LoginInfo?> = flowOf(null)

    suspend fun isCurrentlyUserLoggedIn(): Boolean

    val lastKnownSession: SessionSnapshot?

    suspend fun primeSession()

    fun clearLastKnownSession()

    val sessionExpiredEvent: SharedFlow<Unit>

    suspend fun notifySessionExpired(tokenKey: String?)

    suspend fun notifyRequestSucceeded(tokenKey: String?)

    suspend fun logout()
}
