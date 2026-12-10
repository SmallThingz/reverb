package app.smallthingz.reverb

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One observer for an activity's Home alert and Incidents list, including while switching routes. */
internal class NativeIncidentHistory(val controller: IncidentHistoryController, scope: CoroutineScope) {
    constructor(activity: ComponentActivity) : this(IncidentHistoryController(activity), activity.lifecycleScope)

    val states: StateFlow<IncidentHistoryUiState> by lazy(LazyThreadSafetyMode.NONE) {
        val history = MutableStateFlow(controller.state)
        scope.launch { controller.observeHistory { history.value = it } }
        history.asStateFlow()
    }
}
