package app.supervpn.android.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One process-wide load. The Activity and service may disappear without cancelling it. */
internal class LibraryStartup(
    scope: CoroutineScope,
    read: () -> AppData,
    publish: (AppData) -> Unit,
    onFailure: () -> Unit,
) {
    enum class State { Loading, Ready, Failed }

    var state by mutableStateOf(State.Loading)
        private set

    private val job = scope.launch {
        try {
            val initial = withContext(Dispatchers.IO) {
                DefaultWebsiteRules.seedIfNeeded(read())
            }
            publish(initial)
            state = State.Ready
        } catch (cancelled: CancellationException) {
            state = State.Failed
            throw cancelled
        } catch (_: Exception) {
            // An inaccessible keystore must never turn into an empty, writable profile.
            state = State.Failed
            onFailure()
        }
    }

    suspend fun awaitReady(): Boolean {
        job.join()
        return state == State.Ready
    }
}
