package com.notepay.feature.transaction.list

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.adaptive.DetailPaneEmptyState
import com.notepay.core.designsystem.adaptive.LocalWindowLayout
import com.notepay.core.designsystem.adaptive.WindowLayout
import com.notepay.core.designsystem.component.calendar.CompactMonthCalendar
import com.notepay.core.designsystem.component.calendar.buildMonthGrid
import com.notepay.core.designsystem.component.dialog.ConfirmDeleteDialog
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.localizedName
import com.notepay.core.navigation.NotePayAnimatedContent
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.feature.transaction.component.DateRangePreset
import com.notepay.feature.transaction.component.sheet.WalletPickerSheet
import com.notepay.feature.transaction.detail.TransactionDetailContent
import com.notepay.feature.transaction.detail.TransactionDetailUiState
import com.notepay.feature.transaction.detail.TransactionDetailViewModel
import com.notepay.feature.transaction.list.sheet.DateRangeBottomSheet
import com.notepay.feature.transaction.list.sheet.FilterBottomSheet
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

@Composable
fun TransactionListRoute(
    onBack: () -> Unit = {},
    onTransactionClick: (Long) -> Unit = {},
    onEditTransaction: (Long) -> Unit = {},
    onCreateBillSplit: (Long) -> Unit = {},
    onCreateSubscription: (name: String, amountCents: Long) -> Unit = { _, _ -> },
    onFeedback: suspend (UiFeedback) -> Boolean = { false },
    viewModel: TransactionListViewModel = hiltViewModel(),
    detailViewModel: TransactionDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val hapticFeedbackEnabled by viewModel.hapticFeedbackEnabled.collectAsStateWithLifecycle()
    val detailState by detailViewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.feedback.collect { feedback ->
            launch { onFeedback(feedback) }
        }
    }
    LaunchedEffect(detailViewModel) {
        detailViewModel.feedback.collect { feedback ->
            launch { onFeedback(feedback) }
        }
    }

    TransactionListScreen(
        state = state,
        detailState = detailState,
        hapticFeedbackEnabled = hapticFeedbackEnabled,
        onBack = onBack,
        onTransactionClick = onTransactionClick,
        onEditTransaction = onEditTransaction,
        onCreateBillSplit = onCreateBillSplit,
        onCreateSubscription = onCreateSubscription,
        onFeedback = onFeedback,
        onToggleViewMode = viewModel::toggleViewMode,
        onOpenWalletPicker = viewModel::openWalletPicker,
        onQueryChanged = viewModel::onQueryChanged,
        onOpenDateRangeSheet = viewModel::openDateRangeSheet,
        onOpenFilterSheet = viewModel::openFilterSheet,
        onGoToToday = viewModel::onGoToToday,
        onPreviousMonth = viewModel::onPreviousMonth,
        onNextMonth = viewModel::onNextMonth,
        onSelectDateRangePreset = viewModel::setDateRangePreset,
        onResetFilters = viewModel::resetFilters,
        onApplyFilters = viewModel::applyFilters,
        onSelectWallet = viewModel::selectWallet,
        onDeleteTransaction = viewModel::delete,
        onSelectDetailTransaction = detailViewModel::select,
        onRetryDetailSync = detailViewModel::retrySync,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionListScreen(
    state: TransactionListUiState,
    detailState: TransactionDetailUiState,
    hapticFeedbackEnabled: Boolean,
    onBack: () -> Unit = {},
    onTransactionClick: (Long) -> Unit = {},
    onEditTransaction: (Long) -> Unit = {},
    onCreateBillSplit: (Long) -> Unit = {},
    onCreateSubscription: (name: String, amountCents: Long) -> Unit = { _, _ -> },
    onFeedback: suspend (UiFeedback) -> Boolean = { false },
    onToggleViewMode: () -> Unit = {},
    onOpenWalletPicker: (Boolean) -> Unit = {},
    onQueryChanged: (String) -> Unit = {},
    onOpenDateRangeSheet: (Boolean) -> Unit = {},
    onOpenFilterSheet: (Boolean) -> Unit = {},
    onGoToToday: () -> Unit = {},
    onPreviousMonth: () -> Unit = {},
    onNextMonth: () -> Unit = {},
    onSelectDateRangePreset: (DateRangePreset) -> Unit = {},
    onResetFilters: () -> Unit = {},
    onApplyFilters: (TransactionType?, Boolean, Set<String>) -> Unit = { _, _, _ -> },
    onSelectWallet: (Long?) -> Unit = {},
    onDeleteTransaction: (Transaction) -> Unit = {},
    onSelectDetailTransaction: (Long?) -> Unit = {},
    onRetryDetailSync: () -> Unit = {},
) {

    // Xuất CSV của đúng danh sách đang nhìn thấy. Dựng nội dung ngay trước khi mở hộp chọn
    // tệp nên tệp luôn khớp bộ lọc hiện tại, không phải đọc lại cơ sở dữ liệu.
    val onExportCsv = rememberCsvExporter(
        transactions = state.transactions,
        walletsMap = state.walletsMap,
        onFeedback = onFeedback,
    )

    val dateRangeSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val filterSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val walletPickerSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var selectedCalendarDate by remember { mutableStateOf<LocalDate?>(null) }
    var pendingDeleteTransaction by remember { mutableStateOf<Transaction?>(null) }

    // Thanh hành động gập lại khi thẻ thống kê (mục đầu của danh sách) đã cuộn khỏi đỉnh.
    // derivedStateOf chỉ phát recomposition khi vượt ngưỡng thay vì mỗi pixel cuộn nên không
    // có chi phí recompose theo từng khung hình.
    val listState = rememberLazyListState()
    // Chế độ lịch có cấu trúc mục khác hẳn (lịch đứng trước danh sách) nên phải giữ vị trí
    // cuộn riêng; dùng chung listState sẽ khiến đổi chế độ là nhảy sang một vị trí lạ.
    val calendarListState = rememberLazyListState()
    val isActionBarCollapsed by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 24
        }
    }
    val coroutineScope = rememberCoroutineScope()
    val searchFocusRequester = remember { FocusRequester() }
    var pendingSearchFocus by remember { mutableStateOf(false) }

    // Ô nhập chỉ tồn tại khi thanh đã mở nên chỉ xin focus sau khi header bung ra.
    LaunchedEffect(pendingSearchFocus, isActionBarCollapsed) {
        if (pendingSearchFocus && !isActionBarCollapsed) {
            searchFocusRequester.requestFocus()
            pendingSearchFocus = false
        }
    }

    // Đổi tháng thì bỏ chọn ngày: highlight cũ không còn thuộc lưới đang xem.
    LaunchedEffect(state.calendarYear, state.calendarMonth) {
        selectedCalendarDate = null
    }

    // Tablet/foldable: danh sách bên trái, chi tiết bên phải. Lựa chọn phải sống sót qua
    // xoay máy và resize cửa sổ nên dùng rememberSaveable thay vì remember.
    val isTwoPane = LocalWindowLayout.current == WindowLayout.Expanded
    var selectedTransactionId by rememberSaveable { mutableStateOf<Long?>(null) }

    // Giao dịch đang chọn có thể bị xóa hoặc rơi ra khỏi bộ lọc hiện tại — khi đó pane phải
    // quay về trạng thái chờ thay vì cố hiển thị một bản ghi không còn tồn tại.
    val resolvedTransactionId = selectedTransactionId?.let { id ->
        if (state.isLoading) {
            id
        } else {
            id.takeIf { candidate -> state.transactions.any { it.id == candidate } }
        }
    }

    // Back đóng pane chi tiết trước khi thoát khỏi màn danh sách.
    BackHandler(enabled = isTwoPane && resolvedTransactionId != null) {
        selectedTransactionId = null
    }

    LaunchedEffect(isTwoPane, resolvedTransactionId) {
        if (isTwoPane) {
            onSelectDetailTransaction(resolvedTransactionId)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // Gradient Top Bar mờ dần: điều hướng, phạm vi ví và chuyển đổi 1 chạm Lịch / Danh sách
            TransactionTopBar(
                isCalendarView = state.isCalendarView,
                onToggleCalendar = onToggleViewMode,
                selectedWalletId = state.selectedWalletId,
                wallets = state.wallets,
                onBack = onBack,
                onOpenWalletPicker = { onOpenWalletPicker(true) }
            )

            // Tìm kiếm, thời gian và bộ lọc gộp trong một khung duy nhất, ngay dưới top bar
            TransactionActionBar(
                query = state.query,
                onQueryChange = onQueryChanged,
                dateLabel = stringResource(state.selectedDateRangePreset.labelRes),
                activeFilterCount = state.activeFilterCount,
                collapsed = isActionBarCollapsed && !state.isCalendarView,
                onExpandSearch = {
                    pendingSearchFocus = true
                    coroutineScope.launch { listState.animateScrollToItem(0) }
                },
                onOpenDateRange = { onOpenDateRangeSheet(true) },
                onOpenFilter = { onOpenFilterSheet(true) },
                searchFocusRequester = searchFocusRequester,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                // Ở Compact/Medium pane này chiếm trọn bề rộng; ở Expanded chia 45/55.
                TransactionListPane(
                    state = state,
                    listState = listState,
                    calendarListState = calendarListState,
                    selectedCalendarDate = selectedCalendarDate,
                    selectedTransactionId = resolvedTransactionId,
                    bottomPadding = if (isTwoPane) 24.dp else 100.dp,
                    onCalendarDayClick = { date ->
                        selectedCalendarDate = date
                        // Lịch là mục 0 của danh sách nên nhóm ngày thứ n nằm ở mục n + 1.
                        val groupIndex = state.dayGroups.indexOfFirst { it.date == date }
                        if (groupIndex >= 0) {
                            coroutineScope.launch {
                                calendarListState.animateScrollToItem(groupIndex + 1)
                            }
                        }
                    },
                    onGoToToday = onGoToToday,
                    onPreviousMonth = onPreviousMonth,
                    onNextMonth = onNextMonth,
                    onTransactionClick = { txId ->
                        // Expanded: chọn tại chỗ thay vì đẩy route chi tiết lên back stack.
                        if (isTwoPane) selectedTransactionId = txId else onTransactionClick(txId)
                    },
                    onEditTransaction = onEditTransaction,
                    onDeleteTransaction = { tx -> pendingDeleteTransaction = tx },
                    hapticFeedbackEnabled = hapticFeedbackEnabled,
                    onExport = onExportCsv,
                    modifier = Modifier
                        .weight(if (isTwoPane) 0.45f else 1f)
                        .fillMaxHeight(),
                )

                if (isTwoPane) {
                    TransactionDetailPane(
                        transactionId = resolvedTransactionId,
                        detailState = detailState,
                        onRetrySync = onRetryDetailSync,
                        onEdit = onEditTransaction,
                        onCreateBillSplit = onCreateBillSplit,
                        onCreateSubscription = onCreateSubscription,
                        modifier = Modifier
                            .weight(0.55f)
                            .fillMaxHeight(),
                    )
                }
            }
        }

        // Bottom Sheet: Khoảng thời gian (Ảnh 3)
        if (state.isDateRangeSheetOpen) {
            DateRangeBottomSheet(
                currentPreset = state.selectedDateRangePreset,
                sheetState = dateRangeSheetState,
                onDismiss = { onOpenDateRangeSheet(false) },
                onSelectPreset = onSelectDateRangePreset,
            )
        }

        // Bottom Sheet: Bộ lọc (Ảnh 4)
        if (state.isFilterSheetOpen) {
            FilterBottomSheet(
                currentType = state.selectedTransactionType,
                isTransferOnly = state.isTransferOnly,
                currentCategoryIds = state.selectedCategoryIds,
                sheetState = filterSheetState,
                onDismiss = { onOpenFilterSheet(false) },
                onClearAll = onResetFilters,
                onApply = onApplyFilters,
            )
        }

        // Bottom Sheet: Chọn tài khoản
        if (state.isWalletPickerOpen) {
            WalletPickerSheet(
                wallets = state.wallets,
                selectedWalletId = state.selectedWalletId,
                sheetState = walletPickerSheetState,
                onWalletSelected = onSelectWallet,
                onAllWalletsSelected = { onSelectWallet(null) },
                onDismiss = { onOpenWalletPicker(false) },
            )
        }

        pendingDeleteTransaction?.let { tx ->
            val itemName = tx.note.ifBlank { tx.category.localizedName() }
            ConfirmDeleteDialog(
                title = stringResource(R.string.confirm_delete_transaction_title),
                itemName = itemName,
                onConfirm = {
                    onDeleteTransaction(tx)
                    // Xóa đúng giao dịch đang mở thì chỉ đóng pane chi tiết — không popBackStack().
                    if (tx.id == selectedTransactionId) selectedTransactionId = null
                    pendingDeleteTransaction = null
                },
                onDismiss = {
                    pendingDeleteTransaction = null
                }
            )
        }
    }
}

/**
 * Pane trái: thanh hành động đã nằm ở trên dùng chung, phần này chỉ chứa thẻ thống kê + danh
 * sách (hoặc lịch). Tách khỏi [TransactionListScreen] để bố cục một cột và hai cột dùng chung
 * đúng một bản triển khai.
 */
@Composable
private fun TransactionListPane(
    state: TransactionListUiState,
    listState: LazyListState,
    calendarListState: LazyListState,
    selectedCalendarDate: LocalDate?,
    selectedTransactionId: Long?,
    bottomPadding: Dp,
    onCalendarDayClick: (LocalDate) -> Unit,
    onGoToToday: () -> Unit,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onTransactionClick: (Long) -> Unit,
    onEditTransaction: (Long) -> Unit,
    onDeleteTransaction: (Transaction) -> Unit,
    hapticFeedbackEnabled: Boolean,
    onExport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // CHẾ ĐỘ LỊCH: lưới chọn ngày gọn ở trên, danh sách giao dịch cuộn liền ngay bên dưới.
    // Gộp cả hai vào một LazyColumn để lịch không chiếm trọn màn hình và để chạm một ngày là
    // cuộn tới đúng nhóm ngày đó thay vì mở dialog.
    NotePayAnimatedContent(
        targetState = Triple(state.isCalendarView, state.isLoading, state.isEmpty),
        modifier = modifier,
        label = "transaction-list-pane",
    ) { (isCalendar, isLoading, isEmpty) ->
        if (isCalendar) {
            val grid = remember(state.calendarYear, state.calendarMonth, state.transactionsByDate) {
                buildMonthGrid(
                    year = state.calendarYear,
                    month = state.calendarMonth,
                    transactionsByDate = state.transactionsByDate,
                )
            }

            LazyColumn(
                state = calendarListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = bottomPadding,
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item(key = "calendar") {
                    CompactMonthCalendar(
                        grid = grid,
                        selectedDate = selectedCalendarDate,
                        onDayClick = onCalendarDayClick,
                        onPreviousMonth = onPreviousMonth,
                        onNextMonth = onNextMonth,
                        onGoToToday = onGoToToday,
                    )
                }

                if (state.dayGroups.isEmpty()) {
                    item(key = "calendar-empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = stringResource(R.string.tx_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.tx_empty_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                } else {
                    items(state.dayGroups, key = { it.date.toString() }) { dayGroup ->
                        DayGroupSection(
                            dayGroup = dayGroup,
                            walletsMap = state.walletsMap,
                            walletsById = state.walletsById,
                            currentUserId = state.currentUserId,
                            selectedTransactionId = selectedTransactionId,
                            onTransactionClick = onTransactionClick,
                            onEditTransaction = onEditTransaction,
                            onDeleteTransaction = onDeleteTransaction,
                            hapticFeedbackEnabled = hapticFeedbackEnabled,
                        )
                    }
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                when {
                    isLoading -> {
                        SummaryStatisticsCard(
                            totalIncome = state.totalIncome,
                            totalExpense = state.totalExpense,
                            transactionCount = state.transactionCount,
                            netBalance = state.netBalance,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        }
                    }

                    isEmpty -> {
                        SummaryStatisticsCard(
                            totalIncome = state.totalIncome,
                            totalExpense = state.totalExpense,
                            transactionCount = state.transactionCount,
                            netBalance = state.netBalance,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(32.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.tx_empty_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.tx_empty_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                bottom = bottomPadding,
                                top = 8.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            item(key = "summary") {
                                SummaryStatisticsCard(
                                    totalIncome = state.totalIncome,
                                    totalExpense = state.totalExpense,
                                    transactionCount = state.transactionCount,
                                    netBalance = state.netBalance,
                                    onExport = onExport,
                                )
                            }
                            items(state.dayGroups, key = { it.date.toString() }) { dayGroup ->
                                DayGroupSection(
                                    dayGroup = dayGroup,
                                    walletsMap = state.walletsMap,
                                    walletsById = state.walletsById,
                                    currentUserId = state.currentUserId,
                                    selectedTransactionId = selectedTransactionId,
                                    onTransactionClick = onTransactionClick,
                                    onEditTransaction = onEditTransaction,
                                    onDeleteTransaction = onDeleteTransaction,
                                    hapticFeedbackEnabled = hapticFeedbackEnabled,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pane phải của bố cục hai pane. Tái dùng nguyên [TransactionDetailContent] của route
 * độc lập nên không có bản sao nào của UI chi tiết.
 */
@Composable
private fun TransactionDetailPane(
    transactionId: Long?,
    detailState: TransactionDetailUiState,
    onRetrySync: () -> Unit,
    onEdit: (Long) -> Unit,
    onCreateBillSplit: (Long) -> Unit,
    onCreateSubscription: (name: String, amountCents: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.padding(start = 4.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        shape = AppTheme.shapes.corner24,
        color = AppTheme.colors.surfaceSunken,
    ) {
        if (transactionId == null) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                DetailPaneEmptyState()
            }
        } else {
            TransactionDetailContent(
                state = detailState,
                onEdit = onEdit,
                onCreateBillSplit = onCreateBillSplit,
                onCreateSubscription = onCreateSubscription,
                onRetrySync = onRetrySync,
            )
        }
    }
}
