package app.luma.android.feature.twofactor

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.luma.android.R
import app.luma.android.core.ui.LumaCard
import kotlinx.coroutines.delay
import kotlin.math.max

/**
 * 两步验证功能页（feature/twofactor）：
 *
 * - 账户列表：标题 = issuer 或 name、副标题、验证码 grouped 显示 + 倒计时环，
 *   临期（≤5 秒）标红，点击复制并 toast，「隐藏验证码」开关切换 masked 占位；
 * - 添加入口 → 扫码页或手动输入表单（issuer/name/secret/algorithm/digits/period），
 *   粘贴 otpauth 链接同样走表单预览；
 * - 行内编辑 / 删除（删除需确认）。
 *
 * 只提供 @Composable，路由由整合代理挂载。
 */
@Composable
fun TwoFactorScreen(store: TwoFactorStore, prefs: TwoFactorPrefsStore) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    // 页内时钟：驱动验证码与倒计时环。
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000.0) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis() / 1000.0
            delay(250)
        }
    }

    // 本模块的变更都发生在本页动作里，用 revision 触发重读即可。
    var revision by remember { mutableStateOf(0) }
    val accounts = remember(revision) { store.accounts }
    val hidesCodes = remember(revision) { prefs.hidesCodes }
    val missingSecretCount = remember(revision) { store.missingSecretCount }

    var page by remember { mutableStateOf<TwoFactorPage>(TwoFactorPage.Accounts) }
    var addMenuOpen by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }

    fun copyAccount(account: TwoFactorAccount) {
        val code = store.code(account, now)
        if (code == null) {
            Toast.makeText(
                context,
                context.getString(R.string.twofactor_copy_missing_secret, account.title),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            clipboard.setText(AnnotatedString(code))
            Toast.makeText(
                context,
                context.getString(R.string.twofactor_copied, account.title),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    when (val current = page) {
        TwoFactorPage.Accounts -> {
            Surface(modifier = Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color.Transparent) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spacer(modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                prefs.hidesCodes = !hidesCodes
                                revision++
                            },
                        ) {
                            Text(
                                text = stringResource(
                                    if (hidesCodes) R.string.twofactor_show_codes else R.string.twofactor_hide_codes,
                                ),
                            )
                        }
                        Box {
                            TextButton(onClick = { addMenuOpen = true }) {
                                Text(stringResource(R.string.twofactor_add))
                            }
                            DropdownMenu(
                                expanded = addMenuOpen,
                                onDismissRequest = { addMenuOpen = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.twofactor_add_scan)) },
                                    onClick = {
                                        addMenuOpen = false
                                        page = TwoFactorPage.Scan
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.twofactor_manual)) },
                                    onClick = {
                                        addMenuOpen = false
                                        page = TwoFactorPage.Editor(
                                            TwoFactorEditorSeed(mode = TwoFactorEditorMode.Manual),
                                        )
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.twofactor_paste_link)) },
                                    onClick = {
                                        addMenuOpen = false
                                        page = TwoFactorPage.Editor(
                                            TwoFactorEditorSeed(mode = TwoFactorEditorMode.Link),
                                        )
                                    },
                                )
                            }
                        }
                    }

                    if (accounts.isEmpty()) {
                        EmptyState(
                            onScan = { page = TwoFactorPage.Scan },
                            onManual = {
                                page = TwoFactorPage.Editor(
                                    TwoFactorEditorSeed(mode = TwoFactorEditorMode.Manual),
                                )
                            },
                        )
                    } else {
                        Text(
                            text = stringResource(
                                if (missingSecretCount > 0) {
                                    R.string.twofactor_missing_secret_count
                                } else {
                                    R.string.twofactor_account_count
                                },
                                if (missingSecretCount > 0) missingSecretCount else accounts.size,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (missingSecretCount > 0) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(accounts, key = { it.id }) { account ->
                                Box(modifier = Modifier.animateItem()) {
                                LumaCard(contentPadding = 0.dp) {
                                AccountRow(
                                    account = account,
                                    code = store.code(account, now),
                                    remaining = store.remainingSeconds(account, now),
                                    hidesCode = hidesCodes,
                                    onCopy = { copyAccount(account) },
                                    onEdit = {
                                        page = TwoFactorPage.Editor(
                                            TwoFactorEditorSeed(
                                                editingId = account.id,
                                                mode = TwoFactorEditorMode.Manual,
                                                issuer = account.issuer,
                                                name = account.name,
                                                secret = store.secret(account) ?: "",
                                                algorithm = account.algorithm,
                                                digits = account.digits,
                                                period = account.period,
                                            ),
                                        )
                                    },
                                    onDelete = { pendingDeleteId = account.id },
                                )
                                }
                                }
                            }
                        }
                    }
                }
            }

            pendingDeleteId?.let { id ->
                val account = accounts.firstOrNull { it.id == id }
                if (account != null) {
                    AlertDialog(
                        onDismissRequest = { pendingDeleteId = null },
                        title = {
                            Text(stringResource(R.string.twofactor_delete_confirm, account.title))
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    store.remove(account)
                                    pendingDeleteId = null
                                    revision++
                                },
                            ) { Text(stringResource(R.string.twofactor_delete)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingDeleteId = null }) {
                                Text(stringResource(R.string.twofactor_cancel))
                            }
                        },
                    )
                }
            }
        }

        TwoFactorPage.Scan -> {
            TwoFactorScanScreen(
                onPayload = { payload ->
                    page = TwoFactorPage.Editor(
                        TwoFactorEditorSeed(mode = TwoFactorEditorMode.Link, linkText = payload),
                    )
                },
                onCancel = { page = TwoFactorPage.Accounts },
            )
        }

        is TwoFactorPage.Editor -> {
            TwoFactorEditorScreen(
                store = store,
                seed = current.seed,
                now = now,
                hidesCodes = hidesCodes,
                onCancel = { page = TwoFactorPage.Accounts },
                onSaved = { message ->
                    page = TwoFactorPage.Accounts
                    revision++
                    message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                },
            )
        }
    }
}

// MARK: - 空状态

@Composable
private fun EmptyState(onScan: () -> Unit, onManual: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.twofactor_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.twofactor_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onScan) {
                Text(stringResource(R.string.twofactor_add_scan))
            }
            OutlinedButton(onClick = onManual) {
                Text(stringResource(R.string.twofactor_add_manual))
            }
        }
    }
}

// MARK: - 账户行

@Composable
private fun AccountRow(
    account: TwoFactorAccount,
    code: String?,
    remaining: Int,
    hidesCode: Boolean,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val expiring = remaining <= TwoFactorStore.EXPIRING_SECONDS
    val codeColor = if (expiring) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = code != null, onClick = onCopy)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = account.initial,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = account.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (account.subtitle.isEmpty()) {
                        account.detailText
                    } else {
                        "${account.subtitle} · ${account.detailText}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.twofactor_edit),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.twofactor_edit)) },
                        onClick = {
                            menuOpen = false
                            onEdit()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.twofactor_delete)) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (code != null) {
                Text(
                    text = TotpGenerator.display(code, hidesCode),
                    style = MaterialTheme.typography.headlineSmall,
                    fontFamily = FontFamily.Monospace,
                    color = codeColor,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = stringResource(R.string.twofactor_missing_secret_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
            }
            CountdownRing(remaining = remaining, period = account.period, expiring = expiring)
        }
    }
}

/** 倒计时环：弧线为剩余比例，临期标红。 */
@Composable
private fun CountdownRing(remaining: Int, period: Int, expiring: Boolean) {
    val fraction = (remaining.toFloat() / max(1, period)).coerceIn(0.04f, 1f)
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val activeColor = if (expiring) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary

    Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(
                color = trackColor,
                radius = (size.minDimension / 2f) - (3.dp.toPx() / 2f),
                style = stroke,
            )
            drawArc(
                color = activeColor,
                startAngle = -90f,
                sweepAngle = 360f * fraction,
                useCenter = false,
                style = stroke,
            )
        }
        Text(
            text = remaining.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = if (expiring) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - 添加 / 编辑表单

/** 表单页种子：editingId 为 null 表示新建。 */
data class TwoFactorEditorSeed(
    val editingId: String? = null,
    val mode: TwoFactorEditorMode = TwoFactorEditorMode.Manual,
    val issuer: String = "",
    val name: String = "",
    val secret: String = "",
    val algorithm: TOTPAlgorithm = TOTPAlgorithm.sha1,
    val digits: Int = 6,
    val period: Int = 30,
    val linkText: String = "",
)

enum class TwoFactorEditorMode { Manual, Link }

private sealed interface TwoFactorPage {
    data object Accounts : TwoFactorPage
    data object Scan : TwoFactorPage
    data class Editor(val seed: TwoFactorEditorSeed) : TwoFactorPage
}

@Composable
private fun TwoFactorEditorScreen(
    store: TwoFactorStore,
    seed: TwoFactorEditorSeed,
    now: Double,
    hidesCodes: Boolean,
    onCancel: () -> Unit,
    onSaved: (message: String?) -> Unit,
) {
    val context = LocalContext.current
    val isEditing = seed.editingId != null
    var mode by remember { mutableStateOf(seed.mode) }
    var issuer by remember { mutableStateOf(seed.issuer) }
    var name by remember { mutableStateOf(seed.name) }
    var secret by remember { mutableStateOf(seed.secret) }
    var algorithm by remember { mutableStateOf(seed.algorithm) }
    var digits by remember { mutableStateOf(seed.digits) }
    var period by remember { mutableStateOf(seed.period) }
    var linkText by remember { mutableStateOf(seed.linkText) }
    var message by remember { mutableStateOf<String?>(null) }
    var isErrorMessage by remember { mutableStateOf(false) }

    /** 空表单不提示校验错误，避免刚打开就出现红色警告。 */
    val isManualPristine: Boolean =
        issuer.trim().isEmpty() && name.trim().isEmpty() && secret.trim().isEmpty()

    val draftResult: OTPAuthParseResult? = when {
        mode == TwoFactorEditorMode.Link -> {
            val text = linkText.trim()
            if (text.isEmpty()) null else OTPAuthURIParser.draft(text)
        }
        else -> TwoFactorAccountDraft(
            issuer = issuer,
            name = name,
            secret = secret,
            algorithm = algorithm,
            digits = digits,
            period = period,
        ).validated()
    }

    fun save() {
        val result = draftResult ?: return
        when (result) {
            is OTPAuthParseResult.Err -> {
                message = result.error.description
                isErrorMessage = true
            }
            is OTPAuthParseResult.Ok -> {
                val draft = result.draft
                val editingAccount = seed.editingId
                    ?.let { id -> store.accounts.firstOrNull { it.id == id } }
                if (editingAccount != null) {
                    if (!store.update(editingAccount, draft)) {
                        message = context.getString(R.string.twofactor_save_failed)
                        isErrorMessage = true
                    } else {
                        onSaved(context.getString(R.string.twofactor_updated, draft.displayTitle))
                    }
                } else {
                    val summary = store.addAll(listOf(draft))
                    if (summary.isProblem) {
                        message = summary.message
                        isErrorMessage = true
                    } else {
                        onSaved(summary.message)
                    }
                }
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color.Transparent) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.twofactor_back))
                }
                Text(
                    text = stringResource(
                        if (isEditing) R.string.twofactor_editor_edit_title else R.string.twofactor_editor_add_title,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { save() },
                    enabled = draftResult != null,
                ) {
                    Text(stringResource(if (isEditing) R.string.twofactor_save else R.string.twofactor_add))
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (!isEditing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (entry in TwoFactorEditorMode.entries) {
                            val title = stringResource(
                                if (entry == TwoFactorEditorMode.Manual) {
                                    R.string.twofactor_manual
                                } else {
                                    R.string.twofactor_paste_link
                                },
                            )
                            if (mode == entry) {
                                Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(title) }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        mode = entry
                                        message = null
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text(title) }
                            }
                        }
                    }
                }

                when (mode) {
                    TwoFactorEditorMode.Manual -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = issuer,
                                onValueChange = { issuer = it },
                                modifier = Modifier.weight(1f),
                                label = { Text(stringResource(R.string.twofactor_field_issuer)) },
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it },
                                modifier = Modifier.weight(1f),
                                label = { Text(stringResource(R.string.twofactor_field_account)) },
                                singleLine = true,
                            )
                        }
                        OutlinedTextField(
                            value = secret,
                            onValueChange = { secret = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.twofactor_field_secret)) },
                            placeholder = { Text(stringResource(R.string.twofactor_secret_placeholder)) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MenuPicker(
                                modifier = Modifier.weight(1f),
                                label = stringResource(R.string.twofactor_field_algorithm),
                                options = TOTPAlgorithm.entries,
                                selected = algorithm,
                                optionLabel = { it.title },
                                onSelect = { algorithm = it },
                            )
                            MenuPicker(
                                modifier = Modifier.weight(1f),
                                label = stringResource(R.string.twofactor_field_digits),
                                options = digitOptions(digits),
                                selected = digits,
                                optionLabel = { it.toString() },
                                onSelect = { digits = it },
                            )
                            MenuPicker(
                                modifier = Modifier.weight(1f),
                                label = stringResource(R.string.twofactor_field_period),
                                options = periodOptions(period),
                                selected = period,
                                optionLabel = { option ->
                                    context.getString(R.string.twofactor_period_seconds, option)
                                },
                                onSelect = { period = it },
                            )
                        }
                    }

                    TwoFactorEditorMode.Link -> {
                        Text(
                            text = stringResource(R.string.twofactor_link_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = linkText,
                            onValueChange = { linkText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.twofactor_paste_link)) },
                            placeholder = { Text(stringResource(R.string.twofactor_link_placeholder)) },
                            minLines = 2,
                            maxLines = 4,
                        )
                    }
                }

                // 预览：空表单不提示错误；其余按校验结果展示验证码或错误文案。
                if (draftResult is OTPAuthParseResult.Ok) {
                    DraftPreview(
                        draft = draftResult.draft,
                        now = now,
                        hidesCodes = hidesCodes,
                    )
                } else if (draftResult is OTPAuthParseResult.Err && !isManualPristine) {
                    Text(
                        text = draftResult.error.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                message?.let { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isErrorMessage) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }
        }
    }
}

/** 校验通过后的实时预览：标题 + 副标题 + 当前验证码。 */
@Composable
private fun DraftPreview(
    draft: TwoFactorAccountDraft,
    now: Double,
    hidesCodes: Boolean,
) {
    val key = Base32.decode(draft.secret)
    if (key == null) return
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = draft.displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = draft.displaySubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val code = TotpGenerator.code(
                secret = key,
                algorithm = draft.algorithm,
                digits = draft.digits,
                period = draft.period,
                atEpochSeconds = now,
            )
            Text(
                text = TotpGenerator.display(code, hidesCodes),
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 下拉选择器。 */
@Composable
private fun <T> MenuPicker(
    modifier: Modifier = Modifier,
    label: String,
    options: List<T>,
    selected: T,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(optionLabel(selected))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in options) {
                    DropdownMenuItem(
                        text = { Text(optionLabel(option)) },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

/** 与 Mac 端一致：常规位数/周期之外把当前值一并列为可选项。 */
private fun digitOptions(digits: Int): List<Int> {
    val base = listOf(6, 7, 8)
    return if (digits in base) base else (base + digits).sorted()
}

private fun periodOptions(period: Int): List<Int> {
    val base = listOf(30, 60)
    return if (period in base) base else (base + period).sorted()
}
