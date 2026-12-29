package com.huanchengfly.tieba.post.ui.page.search

import com.huanchengfly.tieba.post.App
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.api.TiebaApi
import com.huanchengfly.tieba.post.api.retrofit.exception.getErrorCode
import com.huanchengfly.tieba.post.api.retrofit.exception.getErrorMessage
import com.huanchengfly.tieba.post.arch.BaseViewModel
import com.huanchengfly.tieba.post.arch.CommonUiEvent
import com.huanchengfly.tieba.post.arch.PartialChange
import com.huanchengfly.tieba.post.arch.PartialChangeProducer
import com.huanchengfly.tieba.post.arch.UiEvent
import com.huanchengfly.tieba.post.arch.UiIntent
import com.huanchengfly.tieba.post.arch.UiState
import com.huanchengfly.tieba.post.models.database.SearchHistory
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import org.litepal.LitePal
import org.litepal.extension.delete
import org.litepal.extension.deleteAll
import org.litepal.extension.find

class SearchViewModel :
    BaseViewModel<SearchUiIntent, SearchPartialChange, SearchUiState, SearchUiEvent>() {
    override fun createInitialState() = SearchUiState()

    override fun createPartialChangeProducer(): PartialChangeProducer<SearchUiIntent, SearchPartialChange, SearchUiState> =
        SearchPartialChangeProducer

    override fun dispatchEvent(partialChange: SearchPartialChange): UiEvent? =
        when (partialChange) {
            is SearchPartialChange.ClearSearchHistory.Success -> CommonUiEvent.Toast(
                App.INSTANCE.getString(R.string.toast_clear_success)
            )

            is SearchPartialChange.ClearSearchHistory.Failure -> CommonUiEvent.Toast(
                App.INSTANCE.getString(R.string.toast_clear_failure, partialChange.errorMessage)
            )

            is SearchPartialChange.DeleteSearchHistory.Failure -> CommonUiEvent.Toast(
                App.INSTANCE.getString(R.string.toast_delete_failure, partialChange.errorMessage)
            )

            is SearchPartialChange.SubmitKeyword -> SearchUiEvent.KeywordChanged(partialChange.keyword)

            else -> null
        }

    private object SearchPartialChangeProducer :
        PartialChangeProducer<SearchUiIntent, SearchPartialChange, SearchUiState> {
        @OptIn(ExperimentalCoroutinesApi::class)
        override fun toPartialChangeFlow(intentFlow: Flow<SearchUiIntent>): Flow<SearchPartialChange> =
            merge(
                intentFlow.filterIsInstance<SearchUiIntent.Init>()
                    .flatMapConcat { produceInitPartialChange() },
                intentFlow.filterIsInstance<SearchUiIntent.ClearSearchHistory>()
                    .flatMapConcat { produceClearHistoryPartialChange() },
                intentFlow.filterIsInstance<SearchUiIntent.DeleteSearchHistory>()
                    .flatMapConcat { it.producePartialChange() },
                intentFlow.filterIsInstance<SearchUiIntent.SubmitKeyword>()
                    .flatMapConcat { it.producePartialChange() },
                intentFlow.filterIsInstance<SearchUiIntent.KeywordInputChanged>()
                    .distinctUntilChanged()
                    .flatMapLatest { it.producePartialChange() },
            )

        private const val HISTORY_LIMIT = 30

        private fun recentHistory(): List<SearchHistory> =
            LitePal.order("timestamp DESC, id DESC").limit(HISTORY_LIMIT).find<SearchHistory>()

        private fun produceInitPartialChange() = flow<SearchPartialChange.Init> {
            emit(SearchPartialChange.Init.Success(recentHistory()))
        }.catch {
            emit(SearchPartialChange.Init.Failure(it.getErrorCode(), it.getErrorMessage()))
        }.flowOn(Dispatchers.IO)

        private fun produceClearHistoryPartialChange() =
            flow<SearchPartialChange.ClearSearchHistory> {
                LitePal.deleteAll<SearchHistory>()
                emit(SearchPartialChange.ClearSearchHistory.Success)
            }.catch {
                emit(SearchPartialChange.ClearSearchHistory.Failure(it.getErrorMessage()))
            }.flowOn(Dispatchers.IO)

        private fun SearchUiIntent.DeleteSearchHistory.producePartialChange() =
            flow<SearchPartialChange.DeleteSearchHistory> {
                LitePal.delete<SearchHistory>(id)
                emit(SearchPartialChange.DeleteSearchHistory.Success(id))
            }.catch {
                emit(SearchPartialChange.DeleteSearchHistory.Failure(it.getErrorMessage()))
            }.flowOn(Dispatchers.IO)

        private fun SearchUiIntent.SubmitKeyword.producePartialChange() =
            flow<SearchPartialChange.SubmitKeyword> {
                val query = keyword.trim()
                val histories = if (query.isEmpty()) null else runCatching {
                    SearchHistory(query).saveOrUpdate("content = ?", query)
                    val recent = recentHistory()
                    if (recent.size == HISTORY_LIMIT) {
                        val last = recent.last()
                        LitePal.deleteAll<SearchHistory>(
                            "timestamp < ? OR (timestamp = ? AND id < ?)",
                            last.timestamp.toString(), last.timestamp.toString(), last.id.toString()
                        )
                    }
                    recent
                }.getOrNull()
                emit(SearchPartialChange.SubmitKeyword(query, histories))
            }.flowOn(Dispatchers.IO)

        private fun SearchUiIntent.KeywordInputChanged.producePartialChange() =
            flow<SearchPartialChange.KeywordInputChanged> {
                emit(SearchPartialChange.KeywordInputChanged.Success(emptyList()))
                if (keyword.isBlank()) return@flow
                // Delay inside flatMapLatest so even clearing the input cancels the previous request.
                delay(500)
                TiebaApi.getInstance().searchSuggestionsFlow(keyword).collect { response ->
                    emit(SearchPartialChange.KeywordInputChanged.Success(response.data_?.list.orEmpty()))
                }
            }.catch {
                emit(SearchPartialChange.KeywordInputChanged.Failure(it.getErrorMessage()))
            }
    }
}

sealed interface SearchUiIntent : UiIntent {
    data object Init : SearchUiIntent

    data object ClearSearchHistory : SearchUiIntent

    data class DeleteSearchHistory(val id: Long) : SearchUiIntent

    data class SubmitKeyword(val keyword: String) : SearchUiIntent

    data class KeywordInputChanged(val keyword: String) : SearchUiIntent
}

sealed interface SearchPartialChange : PartialChange<SearchUiState> {
    sealed class Init : SearchPartialChange {
        override fun reduce(oldState: SearchUiState): SearchUiState = when (this) {
            is Success -> oldState.copy(searchHistories = searchHistories.toImmutableList())
            is Failure -> oldState
        }

        data class Success(val searchHistories: List<SearchHistory>) : Init()

        data class Failure(val errorCode: Int, val errorMessage: String) : Init()
    }

    sealed class ClearSearchHistory : SearchPartialChange {
        override fun reduce(oldState: SearchUiState): SearchUiState = when (this) {
            Success -> oldState.copy(searchHistories = persistentListOf())
            is Failure -> oldState
        }

        data object Success : ClearSearchHistory()

        data class Failure(
            val errorMessage: String,
        ) : ClearSearchHistory()
    }

    sealed class DeleteSearchHistory : SearchPartialChange {
        override fun reduce(oldState: SearchUiState): SearchUiState = when (this) {
            is Success -> oldState.copy(
                searchHistories = oldState.searchHistories.filterNot { it.id == id }
                    .toImmutableList()
            )

            is Failure -> oldState
        }

        data class Success(val id: Long) : DeleteSearchHistory()

        data class Failure(
            val errorMessage: String,
        ) : DeleteSearchHistory()
    }

    data class SubmitKeyword(
        val keyword: String,
        val histories: List<SearchHistory>?,
    ) : SearchPartialChange {
        override fun reduce(oldState: SearchUiState): SearchUiState {
            if (keyword.isEmpty()) {
                return oldState.copy(
                    isKeywordEmpty = true,
                    suggestions = persistentListOf()
                )
            }
            return oldState.copy(
                keyword = keyword,
                isKeywordEmpty = false,
                searchHistories = histories?.toImmutableList() ?: oldState.searchHistories
            )
        }
    }

    sealed class KeywordInputChanged : SearchPartialChange {
        override fun reduce(oldState: SearchUiState): SearchUiState = when (this) {
            is Success -> oldState.copy(suggestions = suggestions.toImmutableList())
            is Failure -> oldState
        }

        data class Success(val suggestions: List<String>) : KeywordInputChanged()

        data class Failure(
            val errorMessage: String,
        ) : KeywordInputChanged()
    }
}

data class SearchUiState(
    val keyword: String = "",
    val isKeywordEmpty: Boolean = true,
    val searchHistories: ImmutableList<SearchHistory> = persistentListOf(),
    val suggestions: ImmutableList<String> = persistentListOf(),
) : UiState

sealed interface SearchUiEvent : UiEvent {
    data class KeywordChanged(val keyword: String) : SearchUiEvent
}