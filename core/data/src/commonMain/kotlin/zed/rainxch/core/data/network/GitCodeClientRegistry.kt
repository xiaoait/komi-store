package zed.rainxch.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository

class GitCodeClientRegistry(
    private val proxyConfigFlow: StateFlow<ProxyConfig>,
    private val hostTokenRepository: HostTokenRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val clients = mutableMapOf<String, GitCodeApiClient>()

    init {
        proxyConfigFlow
            .drop(1)
            .distinctUntilChanged()
            .onEach { _ ->
                mutex.withLock {
                    clients.values.forEach { it.close() }
                    clients.clear()
                }
            }.launchIn(scope)
    }

    suspend fun clientFor(host: String): GitCodeApiClient {
        // Fold atomgit.com to the canonical gitcode.com so the client
        // host, token lookup host and stored token host always match.
        val key = HostNames.normalize(host)
        return mutex.withLock {
            clients.getOrPut(key) {
                GitCodeApiClient(key, proxyConfigFlow.value, hostTokenRepository)
            }
        }
    }

    suspend fun close() {
        mutex.withLock {
            clients.values.forEach { it.close() }
            clients.clear()
        }
        scope.cancel()
    }
}
