package com.notepay.feature.debt.management

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import com.notepay.domain.money.Money
import com.notepay.domain.usecase.debt.DebtSummary
import com.notepay.core.designsystem.adaptive.LocalWindowLayout
import com.notepay.core.designsystem.adaptive.WindowLayout
import com.notepay.core.designsystem.adaptive.DetailPaneEmptyState
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.feature.debt.management.sheet.CreateDebtBottomSheet
import com.notepay.feature.debt.detail.DebtDetailScreen
import com.notepay.feature.debt.management.component.DebtItemCard
import com.notepay.feature.debt.management.component.DebtSummaryCard
import com.notepay.feature.debt.DebtRecoveryHeader
import com.notepay.feature.debt.DebtRecoveryRow
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.core.navigation.NotePayAnimatedContent
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
fun DebtManagementScreen(
    onBack: () -> Unit,
    onDebtClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onFeedback: suspend (UiFeedback) -> Boolean = { false },
    initialShowCreate: Boolean = false,
    onClearShowCreate: () -> Unit = {},
    viewModel: DebtViewModel = hiltViewModel(),
) {
    val collectedState by viewModel.uiState.collectAsStateWithLifecycle()
    val admitted by viewModel.routeAdmitted.collectAsStateWithLifecycle(initialValue = viewModel.isRouteCurrent())
    val routeCurrent = admitted && viewModel.isRouteCurrent()
    val uiState = if (routeCurrent) collectedState else DebtUiState(isLoading = true)
    val coroutineScope = rememberCoroutineScope()
    var reviewRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    DisposableEffect(viewModel) {
        onDispose { reviewRequestId?.let(viewModel::cancelLocalReviewPicker) }
    }
    // Separate registry key per request. A result from a disposed/recreated
    // picker cannot be interpreted as a newer same-route export.
    reviewRequestId?.takeIf { routeCurrent }?.let { requestId ->
        key(requestId) {
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
                viewModel.finishLocalReviewExport(requestId, uri)
                if (reviewRequestId == requestId) reviewRequestId = null
            }
            DisposableEffect(requestId) {
                onDispose { viewModel.cancelLocalReviewPicker(requestId) }
            }
            LaunchedEffect(requestId) {
                if (viewModel.claimLocalReviewPicker(requestId)) {
                    try {
                        launcher.launch("notepay-local-debt-review.txt")
                    } catch (_: Exception) {
                        viewModel.localReviewPickerUnavailable(requestId)
                        if (reviewRequestId == requestId) reviewRequestId = null
                    }
                } else if (reviewRequestId == requestId) reviewRequestId = null
            }
        }
    }
    LaunchedEffect(routeCurrent) {
        if (!routeCurrent) {
            reviewRequestId?.let(viewModel::cancelLocalReviewPicker)
            reviewRequestId = null
        }
    }

    val debtCreatedMsg = stringResource(R.string.debt_create_success)
    val viewDebtLabel = stringResource(R.string.action_view_debt)

    var showCreateSheet by rememberSaveable { mutableStateOf(false) }
    var isSearchActive by remember { mutableStateOf(false) }

    LaunchedEffect(initialShowCreate, routeCurrent) {
        if (initialShowCreate && routeCurrent) {
            showCreateSheet = true
            onClearShowCreate()
        }
    }

    // Tablet/foldable: danh sách bên trái, chi tiết bên phải. Lựa chọn phải sống sót qua
    // xoay máy và resize cửa sổ nên dùng rememberSaveable thay vì remember.
    val isTwoPane = LocalWindowLayout.current == WindowLayout.Expanded
    var selectedDebtId by rememberSaveable { mutableStateOf<Long?>(null) }

    // Khoản nợ đang chọn có thể bị xóa hoặc rơi ra khỏi bộ lọc hiện tại — khi đó pane phải
    // quay về trạng thái chờ thay vì cố hiển thị một bản ghi không còn tồn tại.
    LaunchedEffect(routeCurrent) {
        if (!routeCurrent) {
            showCreateSheet = false
            selectedDebtId = null
        }
    }

    val resolvedDebtId = selectedDebtId?.takeIf { routeCurrent }?.let { id ->
        if (uiState.isLoading) {
            id
        } else {
            id.takeIf { candidate -> uiState.debts.any { it.debt.id == candidate } }
        }
    }

    // Back đóng pane chi tiết trước khi thoát khỏi màn danh sách.
    BackHandler(enabled = isTwoPane && resolvedDebtId != null) {
        selectedDebtId = null
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            if (!viewModel.isRouteCurrent()) return@collect
            when (event) {
                is DebtUiEvent.DebtCreated -> {
                    showCreateSheet = false
                    coroutineScope.launch {
                        onFeedback(
                            UiFeedback(
                                message = debtCreatedMsg,
                                actionLabel = viewDebtLabel,
                                type = FeedbackType.Success,
                                duration = FeedbackDuration.Long,
                                onAction = {
                                    if (viewModel.isRouteCurrent()) {
                                        if (isTwoPane) selectedDebtId = event.debtId else onDebtClick(event.debtId)
                                    }
                                },
                            ),
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(viewModel, onFeedback) {
        viewModel.feedback.collect { feedback ->
            launch { onFeedback(feedback) }
        }
    }

    DebtManagementContent(
        uiState = uiState,
        isSearchActive = isSearchActive,
        isTwoPane = isTwoPane,
        selectedDebtId = resolvedDebtId,
        onBack = onBack,
        onToggleSearch = { isSearchActive = !isSearchActive },
        onSearchQueryChange = viewModel::setSearchQuery,
        onTabSelected = viewModel::setTab,
        onToggleUnsettled = { viewModel.setOnlyUnsettled(!uiState.onlyUnsettled) },
        onDebtClick = { debtId ->
            if (viewModel.isRouteCurrent()) {
                if (isTwoPane) selectedDebtId = debtId else onDebtClick(debtId)
            }
        },
        onAddClick = { if (viewModel.isRouteCurrent()) showCreateSheet = true },
        onClosePane = { selectedDebtId = null },
        onLocalReviewExport = if (routeCurrent && reviewRequestId == null) {
            {
                coroutineScope.launch {
                    val requestId = viewModel.beginLocalReviewExport()
                    if (requestId != null) {
                        try {
                            ensureActive()
                            if (viewModel.isRouteCurrent()) reviewRequestId = requestId
                            else viewModel.cancelLocalReviewPicker(requestId)
                        } catch (cancelled: CancellationException) {
                            viewModel.cancelLocalReviewPicker(requestId)
                            throw cancelled
                        }
                    }
                }
            }
        } else null,
        onFeedback = onFeedback,
        modifier = modifier,
    )

    if (showCreateSheet && routeCurrent) {
        CreateDebtBottomSheet(
            wallets = uiState.wallets,
            onDismiss = { showCreateSheet = false },
            onConfirm = { name, phone, type, amount, walletId, dueDate, note, sync ->
                viewModel.createDebt(
                    personName = name,
                    phoneNumber = phone,
                    type = type,
                    amount = amount,
                    walletId = walletId,
                    dueDate = dueDate,
                    note = note,
                    syncWithWallet = sync
                )
            },
            isSubmitting = uiState.isSubmitting,
            feedbackFlow = viewModel.createSheetFeedback,
        )
    }
}

/**
 * Giao diện stateless của màn hình Sổ nợ, hỗ trợ xem trước (Preview) và phân tách trạng thái.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebtManagementContent(
    uiState: DebtUiState,
    isSearchActive: Boolean,
    isTwoPane: Boolean,
    selectedDebtId: Long?,
    onBack: () -> Unit,
    onToggleSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onTabSelected: (DebtType?) -> Unit,
    onToggleUnsettled: () -> Unit,
    onDebtClick: (Long) -> Unit,
    onAddClick: () -> Unit,
    onClosePane: () -> Unit,
    modifier: Modifier = Modifier,
    onFeedback: suspend (UiFeedback) -> Boolean = { false },
    onLocalReviewExport: (() -> Unit)? = null,
) {
    // Không còn Scaffold: màn này tự dựng top bar + FAB, nhờ vậy ở Expanded có thể chia
    // danh sách và chi tiết thành hai pane mà không sinh thêm một lớp inset lồng nhau.
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
        ) {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.debt_nav_title),
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onToggleSearch) {
                        Icon(
                            imageVector = if (isSearchActive) Icons.Rounded.Clear else Icons.Rounded.Search,
                            contentDescription = stringResource(
                                if (isSearchActive) R.string.debt_action_close_search else R.string.debt_action_search
                            )
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                // FAB đặt trong pane danh sách để ở chế độ hai pane không đè lên pane chi tiết.
                Box(
                    modifier = Modifier
                        .weight(if (isTwoPane) 0.45f else 1f)
                        .fillMaxHeight()
                ) {
                    DebtListPane(
                        uiState = uiState,
                        isSearchActive = isSearchActive,
                        selectedDebtId = selectedDebtId,
                        onSearchQueryChange = onSearchQueryChange,
                        onTabSelected = onTabSelected,
                        onToggleUnsettled = onToggleUnsettled,
                        onDebtClick = onDebtClick,
                        onAddClick = onAddClick,
                        onLocalReviewExport = onLocalReviewExport,
                        modifier = Modifier.fillMaxSize(),
                    )

                    // Khi danh sách trống, nút "Thêm khoản nợ" đã nằm giữa màn nên ẩn FAB để
                    // không có hai nút cùng một chức năng.
                    if (uiState.isLoading || uiState.debts.isNotEmpty()) {
                        ExtendedFloatingActionButton(
                            onClick = onAddClick,
                            containerColor = AppTheme.colors.ink,
                            contentColor = AppTheme.colors.onInk,
                            shape = AppTheme.shapes.capsule,
                            icon = { Icon(imageVector = Icons.Rounded.Add, contentDescription = null) },
                            text = { Text(stringResource(R.string.debt_action_add)) },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(16.dp),
                        )
                    }
                }

                if (isTwoPane) {
                    DebtDetailPane(
                        debtId = selectedDebtId,
                        onClosePane = onClosePane,
                        onFeedback = onFeedback,
                        modifier = Modifier
                            .weight(0.55f)
                            .fillMaxHeight(),
                    )
                }
            }
        }
    }
}

@Composable
private fun DebtListPane(
    uiState: DebtUiState,
    isSearchActive: Boolean,
    selectedDebtId: Long?,
    onSearchQueryChange: (String) -> Unit,
    onTabSelected: (DebtType?) -> Unit,
    onToggleUnsettled: () -> Unit,
    onDebtClick: (Long) -> Unit,
    onAddClick: () -> Unit,
    onLocalReviewExport: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        // Thanh tìm kiếm
        if (isSearchActive) {
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text(stringResource(R.string.debt_search_hint)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = AppTheme.shapes.corner16,
            )
        }

        // Tab dạng capsule: Tất cả / Cần thu / Cần trả. Chấm màu dùng token thu/chi của theme.
        // Hỗ trợ cuộn ngang khi phóng to fontScale (1.3x - 2.0x) để không bị cụt mép phải.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DebtTabPill(
                label = stringResource(R.string.transaction_list_filter_all),
                dotColor = null,
                selected = uiState.selectedTab == null,
                onClick = { onTabSelected(null) },
            )
            DebtTabPill(
                label = stringResource(R.string.debt_collect),
                dotColor = AppTheme.colors.success,
                selected = uiState.selectedTab == DebtType.LEND,
                onClick = { onTabSelected(DebtType.LEND) },
            )
            DebtTabPill(
                label = stringResource(R.string.debt_tab_borrow),
                dotColor = AppTheme.colors.error,
                selected = uiState.selectedTab == DebtType.BORROW,
                onClick = { onTabSelected(DebtType.BORROW) },
            )
        }

        // Filter Chip "Chưa tất toán"
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.End
        ) {
            FilterChip(
                selected = uiState.onlyUnsettled,
                onClick = onToggleUnsettled,
                label = { Text(stringResource(R.string.debt_filter_unsettled_only)) },
                shape = AppTheme.shapes.capsule,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.FilterList,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = AppTheme.colors.sand,
                    selectedLabelColor = AppTheme.colors.onSand,
                    selectedLeadingIconColor = AppTheme.colors.onSand,
                )
            )
        }

        // Danh sách nội dung
        NotePayAnimatedContent(
            targetState = Triple(uiState.isLoading, uiState.debts.isEmpty() && !uiState.hasReviewHistory, uiState.selectedTab to uiState.onlyUnsettled),
            modifier = Modifier.fillMaxSize(),
            label = "debt-list-content",
        ) { (isLoading, isEmpty, _) ->
            if (isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (isEmpty) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, AppTheme.shapes.corner24),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Handshake,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.debt_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.debt_empty_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    // Hành động chính nằm ngay trong màn trống, không bắt người dùng đi tìm FAB.
                    Button(
                        onClick = onAddClick,
                        shape = AppTheme.shapes.capsule,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppTheme.colors.ink,
                            contentColor = AppTheme.colors.onInk,
                        ),
                        modifier = Modifier.defaultMinSize(minHeight = 56.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = stringResource(R.string.debt_action_add),
                            modifier = Modifier.padding(start = 8.dp),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = 96.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Summary card on top
                if (uiState.summary != null) {
                    item {
                        DebtSummaryCard(
                            summary = uiState.summary
                        )
                    }
                }

                if (uiState.hasReviewHistory) {
                    // Recovery-only content does not use the overlay FAB: keep the
                    // normal local creation action visible and scroll-accessible,
                    // separate from all non-actionable historical rows.
                    if (uiState.debts.isEmpty()) {
                        item(key = "debt-recovery-add") {
                            Button(
                                onClick = onAddClick,
                                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp),
                                shape = AppTheme.shapes.capsule,
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null)
                                Text(
                                    text = stringResource(R.string.debt_action_add),
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                    item(key = "debt-recovery-header") {
                        DebtRecoveryHeader(
                            onExportLocal = onLocalReviewExport?.takeIf { uiState.reviewMetadata?.hasExportableCounts == true },
                            hasSharedHistory = uiState.recoveryRecords.any { it.isSharedHistory },
                            metadata = uiState.reviewMetadata,
                        )
                    }
                    items(uiState.recoveryRecords, key = { "debt-recovery-${it.debtId}" }) {
                        DebtRecoveryRow(it)
                    }
                }

                // Danh sách thẻ nợ
                items(
                    items = uiState.debts,
                    key = { it.debt.id }
                ) { item ->
                    DebtItemCard(
                        item = item,
                        onClick = { onDebtClick(item.debt.id) },
                        isSelected = item.debt.id == selectedDebtId
                    )
                }
            }
        }
        }
    }
}

/** Tab dạng capsule: mục đang chọn có nền surface + viền, mục còn lại trong suốt. */
@Composable
private fun DebtTabPill(
    label: String,
    dotColor: Color?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = AppTheme.shapes.capsule,
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .semantics { this.selected = selected },
    ) {
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (dotColor != null) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(dotColor, AppTheme.shapes.capsule)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun DebtDetailPane(
    debtId: Long?,
    onClosePane: () -> Unit,
    onFeedback: suspend (UiFeedback) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    Surface(
        modifier = modifier.padding(start = 4.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        shape = AppTheme.shapes.corner24,
        color = AppTheme.colors.surfaceSunken,
    ) {
        if (debtId == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                DetailPaneEmptyState(icon = Icons.Rounded.Handshake)
            }
        } else {
            // Dùng lại nguyên route chi tiết: cùng ViewModel, cùng UI, chỉ khác nguồn id.
            DebtDetailScreen(
                onBack = onClosePane,
                onFeedback = onFeedback,
                onDeleted = { feedback ->
                    onClosePane()
                    coroutineScope.launch { onFeedback(feedback) }
                },
                debtId = debtId,
                paneMode = true,
            )
        }
    }
}

// ==== PREVIEWS ====

private val sampleUiState = DebtUiState(
    isLoading = false,
    summary = DebtSummary(
        totalToCollect = Money(15_000_000_00),
        totalToPay = Money(5_000_000_00),
        netBalance = Money(10_000_000_00),
        activeDebtsCount = 4,
        overdueCount = 1,
        dueTodayCount = 0,
    ),
    debts = listOf(
        DebtWithHistory(
            debt = Debt(
                id = 1L,
                personName = "Nguyễn Văn A",
                phoneNumber = "0901234567",
                type = DebtType.LEND,
                originalAmount = Money(5_000_000_00),
                createdAt = Instant.parse("2026-10-01T00:00:00Z"),
                dueDate = Instant.parse("2026-10-30T00:00:00Z"),
                note = "Vay tiền mua laptop",
            ),
            payments = listOf(
                DebtPayment(
                    id = 101L,
                    debtId = 1L,
                    amount = Money(2_000_000_00),
                    paidAt = Instant.parse("2026-10-15T00:00:00Z"),
                )
            )
        ),
        DebtWithHistory(
            debt = Debt(
                id = 2L,
                personName = "Trần Thị B",
                type = DebtType.BORROW,
                originalAmount = Money(3_000_000_00),
                createdAt = Instant.parse("2026-10-05T00:00:00Z"),
                dueDate = Instant.parse("2026-10-20T00:00:00Z"),
                note = "Mượn tiền nhập hàng",
            )
        )
    )
)

@Preview(name = "Light", showBackground = true)
@Composable
private fun DebtManagementContentPreviewLight() {
    NotePayTheme(darkTheme = false) {
        DebtManagementContent(
            uiState = sampleUiState,
            isSearchActive = false,
            isTwoPane = false,
            selectedDebtId = null,
            onBack = {},
            onToggleSearch = {},
            onSearchQueryChange = {},
            onTabSelected = {},
            onToggleUnsettled = {},
            onDebtClick = {},
            onAddClick = {},
            onClosePane = {},
        )
    }
}

@Preview(name = "Dark", uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun DebtManagementContentPreviewDark() {
    NotePayTheme(darkTheme = true) {
        DebtManagementContent(
            uiState = sampleUiState,
            isSearchActive = false,
            isTwoPane = false,
            selectedDebtId = null,
            onBack = {},
            onToggleSearch = {},
            onSearchQueryChange = {},
            onTabSelected = {},
            onToggleUnsettled = {},
            onDebtClick = {},
            onAddClick = {},
            onClosePane = {},
        )
    }
}

@Preview(name = "FontScale 1.3", fontScale = 1.3f, showBackground = true)
@Composable
private fun DebtManagementContentPreviewFont13() {
    NotePayTheme(darkTheme = false) {
        DebtManagementContent(
            uiState = sampleUiState,
            isSearchActive = false,
            isTwoPane = false,
            selectedDebtId = null,
            onBack = {},
            onToggleSearch = {},
            onSearchQueryChange = {},
            onTabSelected = {},
            onToggleUnsettled = {},
            onDebtClick = {},
            onAddClick = {},
            onClosePane = {},
        )
    }
}

@Preview(name = "FontScale 2.0", fontScale = 2.0f, showBackground = true)
@Composable
private fun DebtManagementContentPreviewFont20() {
    NotePayTheme(darkTheme = false) {
        DebtManagementContent(
            uiState = sampleUiState,
            isSearchActive = false,
            isTwoPane = false,
            selectedDebtId = null,
            onBack = {},
            onToggleSearch = {},
            onSearchQueryChange = {},
            onTabSelected = {},
            onToggleUnsettled = {},
            onDebtClick = {},
            onAddClick = {},
            onClosePane = {},
        )
    }
}
