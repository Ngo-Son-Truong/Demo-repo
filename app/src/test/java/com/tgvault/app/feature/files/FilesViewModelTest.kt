package com.tgvault.app.feature.files

import androidx.lifecycle.SavedStateHandle
import com.tgvault.app.data.transfer.TransferScheduler
import com.tgvault.app.domain.model.DriveConfig
import com.tgvault.app.domain.repository.ConfigRepository
import com.tgvault.app.domain.repository.NodeRepository
import com.tgvault.app.domain.repository.TransferRepository
import io.mockk.any
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FilesViewModelTest {
    private lateinit var mainDispatcher: TestDispatcher

    @Before
    fun setUp() {
        mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `search button opens query field and blank query stays active`() =
        runTest(mainDispatcher) {
            val nodeRepository = mockk<NodeRepository>()
            every { nodeRepository.observeChildren(any(), any()) } returns flowOf(emptyList())
            every { nodeRepository.observeAllFiles(any()) } returns flowOf(emptyList())
            every { nodeRepository.searchByName(any()) } returns flowOf(emptyList())
            every { nodeRepository.observeFolderStats() } returns flowOf(emptyMap())
            val configRepository = mockk<ConfigRepository>()
            every { configRepository.config } returns flowOf(DriveConfig.DEFAULT)
            val viewModel =
                FilesViewModel(
                    nodeRepository = nodeRepository,
                    transferRepository = mockk<TransferRepository>(relaxed = true),
                    transferScheduler = mockk<TransferScheduler>(relaxed = true),
                    configRepository = configRepository,
                    savedStateHandle = SavedStateHandle(),
                )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.uiState.collect()
            }
            runCurrent()

            viewModel.startSearch()
            runCurrent()

            assertTrue(viewModel.uiState.value.searching)
            assertEquals("", viewModel.uiState.value.query)
            assertFalse(viewModel.uiState.value.hasSearchQuery)

            viewModel.onQueryChange("report")
            runCurrent()
            assertTrue(viewModel.uiState.value.hasSearchQuery)

            viewModel.onQueryChange("")
            runCurrent()
            assertTrue(viewModel.uiState.value.searching)
            assertFalse(viewModel.uiState.value.hasSearchQuery)

            viewModel.closeSearch()
            runCurrent()
            assertFalse(viewModel.uiState.value.searching)
        }
}
