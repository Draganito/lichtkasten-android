package ch.bojovic.lichtkasten

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ch.bojovic.lichtkasten.media.LibraryLoad
import ch.bojovic.lichtkasten.media.MediaItem
import ch.bojovic.lichtkasten.media.MediaStoreRepository
import ch.bojovic.lichtkasten.media.Sections
import ch.bojovic.lichtkasten.media.ThumbCache
import ch.bojovic.lichtkasten.ui.SelectionState
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MediaAccess { Unknown, Denied, Partial, Full }

data class LibraryState(
    val access: MediaAccess = MediaAccess.Unknown,
    /** The user answered a permission request with "don't allow" at least once this session. */
    val permissionRefused: Boolean = false,
    val loading: Boolean = false,
    val items: List<MediaItem> = emptyList(),
    /** [items] cut into month headers and cells, for the grid. */
    val sections: Sections = Sections.EMPTY,
    val selection: SelectionState = SelectionState(),
    /** Grid cell size in dp; pinch changes it, SharedPreferences keeps it. */
    val cellDp: Float = DEFAULT_CELL_DP,
    /** Index into [items] while the viewer is open, otherwise null. */
    val viewerIndex: Int? = null,
) {
    val selectedItems: List<MediaItem> get() = items.filter { it.id in selection.ids }

    companion object {
        const val MIN_CELL_DP = 64f
        const val MAX_CELL_DP = 240f
        const val DEFAULT_CELL_DP = 110f
    }
}

class LibraryViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = MediaStoreRepository(app.contentResolver)
    private val prefs = app.getSharedPreferences("lichtkasten", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(LibraryState())
    val state: StateFlow<LibraryState> = _state.asStateFlow()

    private var observeJob: Job? = null
    private var reloadJob: Job? = null

    init {
        viewModelScope.launch {
            val cell = withContext(Dispatchers.IO) { prefs.getFloat(KEY_CELL, LibraryState.DEFAULT_CELL_DP) }
            _state.update { it.copy(cellDp = cell.coerceIn(LibraryState.MIN_CELL_DP, LibraryState.MAX_CELL_DP)) }
        }
    }

    /**
     * Called by the Activity whenever the permission state is (re)checked.
     * [afterRequest] marks a check that follows the system dialog: a
     * Denied result there is a refusal and unlocks the settings hint.
     */
    fun onAccess(access: MediaAccess, afterRequest: Boolean = false) {
        val before = _state.value.access
        _state.update {
            it.copy(
                access = access,
                permissionRefused = it.permissionRefused || (afterRequest && access == MediaAccess.Denied),
            )
        }
        if (access == MediaAccess.Denied || access == MediaAccess.Unknown) {
            observeJob?.cancel()
            observeJob = null
            reloadJob?.cancel()
            reloadJob = null
            // Unknown is the state before the first check. Wiping there would
            // drop the cache on every cold start, before we know the answer.
            if (access == MediaAccess.Denied) {
                ThumbCache.wipe(getApplication())
                clearImageMemory()
            }
            _state.update {
                it.copy(items = emptyList(), sections = Sections.EMPTY, selection = SelectionState(), viewerIndex = null)
            }
            return
        }
        if (observeJob == null || before != access) startObserving()
    }

    private fun startObserving() {
        observeJob?.cancel()
        observeJob = viewModelScope.launch {
            repo.changes().collect { reload() }
        }
    }

    fun reload() {
        val generation = ThumbCache.beginLoad()
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            _state.update { it.copy(loading = it.items.isEmpty()) }
            val loaded = repo.loadAll()
            if (!shouldApplyLoad(generation, ThumbCache.generation(), _state.value.access)) return@launch
            when (loaded) {
                LibraryLoad.Failed -> _state.update { s ->
                    if (s.access == MediaAccess.Denied || s.access == MediaAccess.Unknown) s
                    else s.copy(loading = false)
                }
                is LibraryLoad.Ready -> {
                    val sections = withContext(Dispatchers.Default) { Sections.build(loaded.items) }
                    if (!shouldApplyLoad(generation, ThumbCache.generation(), _state.value.access)) return@launch
                    _state.update { s ->
                        if (!shouldApplyLoad(generation, ThumbCache.generation(), s.access)) s
                        else {
                            val ids = loaded.items.mapTo(HashSet()) { it.id }
                            val viewer = s.viewerIndex?.let { idx ->
                                // Keep the viewer on the same picture when the list shifts.
                                val current = s.items.getOrNull(idx)
                                current?.let { c -> loaded.items.indexOfFirst { it.id == c.id }.takeIf { it >= 0 } }
                                    ?: idx.coerceIn(0, (loaded.items.size - 1).coerceAtLeast(0)).takeIf { loaded.items.isNotEmpty() }
                            }
                            s.copy(
                                loading = false,
                                items = loaded.items,
                                sections = sections,
                                selection = s.selection.retain(ids),
                                viewerIndex = viewer,
                            )
                        }
                    }
                    if (!shouldApplyLoad(generation, ThumbCache.generation(), _state.value.access)) return@launch
                    val removed = withContext(Dispatchers.IO) {
                        ThumbCache.retain(getApplication(), loaded.items, generation) {
                            val access = _state.value.access
                            access == MediaAccess.Full || access == MediaAccess.Partial
                        }
                    }
                    if (removed > 0) clearImageMemory()
                }
            }
        }
    }

    private fun clearImageMemory() {
        SingletonImageLoader.get(getApplication()).memoryCache?.clear()
    }

    // ------------------------------------------------------------ grid size

    fun scaleCells(factor: Float) {
        if (factor == 1f) return
        _state.update { s ->
            s.copy(cellDp = (s.cellDp * factor).coerceIn(LibraryState.MIN_CELL_DP, LibraryState.MAX_CELL_DP))
        }
    }

    fun persistCellSize() {
        val cell = _state.value.cellDp
        viewModelScope.launch(Dispatchers.IO) { prefs.edit().putFloat(KEY_CELL, cell).apply() }
    }

    // ------------------------------------------------------------ selection

    fun enterSelection() = _state.update { it.copy(selection = it.selection.copy(active = true)) }

    fun exitSelection() = _state.update { it.copy(selection = SelectionState()) }

    fun toggle(item: MediaItem) = _state.update { it.copy(selection = it.selection.toggle(item.id)) }

    fun selectAll() = _state.update { s -> s.copy(selection = s.selection.selectAll(s.items.map { it.id })) }

    fun selectNone() = _state.update { it.copy(selection = it.selection.clear()) }

    // --------------------------------------------------------------- viewer

    fun openViewer(index: Int) = _state.update { it.copy(viewerIndex = index) }

    fun closeViewer() = _state.update { it.copy(viewerIndex = null) }

    fun onViewerPage(index: Int) = _state.update { if (it.viewerIndex == null) it else it.copy(viewerIndex = index) }

    private companion object {
        const val KEY_CELL = "cell_dp"
    }
}

/** A listing may replace the grid only while that load is still the newest and access remains. */
internal fun shouldApplyLoad(generation: Int, current: Int, access: MediaAccess): Boolean =
    generation == current && (access == MediaAccess.Full || access == MediaAccess.Partial)
