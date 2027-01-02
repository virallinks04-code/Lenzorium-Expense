package com.lenzorium.expenses.ui.screens

import androidx.compose.material3.FilterChip

import androidx.compose.foundation.layout.FlowRow

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import coil.compose.AsyncImage
import com.lenzorium.expenses.data.CategoryKind
import com.lenzorium.expenses.data.PayMethod
import com.lenzorium.expenses.data.Repository
import com.lenzorium.expenses.data.SaveResult
import com.lenzorium.expenses.data.Txn
import com.lenzorium.expenses.domain.ReceiptGuess
import com.lenzorium.expenses.ui.ReceiptScan
import androidx.compose.material.icons.rounded.DocumentScanner
import com.lenzorium.expenses.data.Tags
import com.lenzorium.expenses.data.Template
import com.lenzorium.expenses.domain.PlanMath
import com.lenzorium.expenses.ui.components.MerchantField
import com.lenzorium.expenses.ui.components.TagEditor
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material3.IconButton
import com.lenzorium.expenses.data.TxnType
import com.lenzorium.expenses.domain.LedgerMath
import com.lenzorium.expenses.domain.Money
import com.lenzorium.expenses.ui.LedgerState
import com.lenzorium.expenses.ui.ReceiptImport
import com.lenzorium.expenses.ui.components.AmountField
import com.lenzorium.expenses.ui.components.CategoryPicker
import com.lenzorium.expenses.ui.components.ConfirmDialog
import com.lenzorium.expenses.ui.components.DateTimeField
import com.lenzorium.expenses.ui.components.ErrorBanner
import com.lenzorium.expenses.ui.components.AccountSelector
import com.lenzorium.expenses.ui.negativeWarning
import com.lenzorium.expenses.ui.components.ScreenScaffold
import com.lenzorium.expenses.ui.components.TextInput
import com.lenzorium.expenses.ui.simpleFactory
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import com.lenzorium.expenses.ui.LocalMessenger
import com.lenzorium.expenses.ui.confirmHaptic
import com.lenzorium.expenses.ui.components.CategoryGrid
import com.lenzorium.expenses.ui.components.FormSaveBar
import com.lenzorium.expenses.ui.components.FormSection
import com.lenzorium.expenses.ui.components.HeroAmountInput
import com.lenzorium.expenses.ui.components.rememberDiscardGuard
import com.lenzorium.expenses.ui.theme.LocalMoneyColors
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.UUID

class EntryViewModel(private val repo: Repository, val type: TxnType, private val editId: Long, private val templateId: Long = 0) : ViewModel() {
    var amount by mutableStateOf("")
    var categoryId by mutableStateOf<Long?>(null)
    var timestamp by mutableStateOf(System.currentTimeMillis())
    var party by mutableStateOf("")
    var accountId by mutableStateOf<Long?>(null)
    /** Expense paid out of the money this person keeps for us (instead of from an account). */
    var personId by mutableStateOf<Long?>(null)
    var notes by mutableStateOf("")
    var tags by mutableStateOf<List<String>>(emptyList())
    /** Possible duplicate awaiting confirmation. */
    var confirmDuplicate by mutableStateOf<String?>(null)
    var receipt by mutableStateOf<String?>(null)
    var loaded by mutableStateOf(editId == 0L)
    var saving by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** Projected balance awaiting confirmation when saving would make it negative. */
    var confirmNegative by mutableStateOf<String?>(null)
    var done by mutableStateOf(false)

    private var original: Txn? = null
    private var originalReceipt: String? = null
    // One id per form: repeated taps or retries can never create a second record.
    private val requestId = UUID.randomUUID().toString()

    val isEdit get() = editId != 0L

    private fun snapshot() = listOf(amount, categoryId, timestamp, party, notes, receipt, tags, personId).toString()
    private var initial: String? = if (editId == 0L) snapshot() else null
    val dirty: Boolean get() = loaded && !done && initial != null && snapshot() != initial

    init {
        if (editId != 0L) viewModelScope.launch {
            repo.txn(editId)?.let { t ->
                original = t
                val d = repo.currencyOf(t.accountId).decimals
                amount = Money.toInput(t.amountMinor, d)
                categoryId = t.categoryId
                timestamp = t.timestamp
                party = t.party
                accountId = t.accountId
                personId = t.personId
                notes = t.notes
                tags = t.tagList
                receipt = t.receiptFile
                originalReceipt = t.receiptFile
            }
            initial = snapshot()
            loaded = true
        }
        if (editId == 0L && templateId != 0L) {
            loaded = false
            viewModelScope.launch {
                repo.template(templateId)?.let { t ->
                    if (t.amountMinor > 0) amount = Money.toInput(t.amountMinor, repo.currencyOf(t.accountId).decimals)
                    categoryId = t.categoryId
                    party = t.party
                    t.accountId?.let { accountId = it }
                    tags = Tags.parse(t.tags)
                }
                initial = snapshot()
                loaded = true
            }
        }
    }

    /** Fills merchant and, if none is chosen yet, the category last used with it. */
    fun pickMerchant(name: String, state: LedgerState) {
        party = name
        if (categoryId == null) categoryId = PlanMath.suggestCategory(state.txns, name, type)
    }

    fun currentTemplate(state: LedgerState): Template {
        val minor = Money.parse(amount, state.currencyOf(accountId).decimals) ?: 0L
        val name = party.trim().ifEmpty { categoryId?.let { state.categoryById[it]?.name } ?: if (type == TxnType.EXPENSE) "Expense" else "Income" }
        return Template(name = name, type = type, amountMinor = minor.coerceAtLeast(0), categoryId = categoryId, accountId = accountId, party = party.trim(), tags = Tags.join(tags))
    }

    /** Pre-selects an account for a new entry without counting as a user change. */
    fun setDefaultAccount(id: Long?) { accountId = id }

    fun replaceReceipt(name: String?) {
        val prev = receipt
        if (prev != null && prev != originalReceipt) repo.receiptFile(prev).delete()
        receipt = name
    }

    fun save(state: LedgerState, confirmed: Boolean, duplicateOk: Boolean = confirmed) {
        if (saving || done) return
        error = null
        val d = state.currencyOf(accountId).decimals
        val minor = Money.parse(amount, d)
        when {
            minor == null -> { error = if (amount.isBlank()) "Enter an amount." else "Enter a valid amount (up to $d decimal places)."; return }
            minor <= 0 -> { error = "Enter an amount greater than zero."; return }
            categoryId == null -> { error = "Choose a category."; return }
            accountId == null && personId == null -> { error = if (type == TxnType.EXPENSE) "Choose where the money came from." else "Choose where the money went."; return }
        }
        val txn = Txn(
            id = original?.id ?: 0L,
            type = type,
            amountMinor = minor!!,
            categoryId = categoryId,
            timestamp = timestamp,
            party = party.trim(),
            paymentMethod = original?.paymentMethod,
            notes = notes.trim(),
            receiptFile = receipt,
            requestId = original?.requestId ?: requestId,
            createdAt = original?.createdAt ?: System.currentTimeMillis(),
            accountId = if (personId != null) null else accountId,
            personId = personId,
            tags = Tags.join(tags),
            recurringId = original?.recurringId,
        )
        if (!duplicateOk && original == null) PlanMath.likelyDuplicate(state.txns, txn)?.let {
            confirmDuplicate = "You saved the same amount from the same account a moment ago${it.party.takeIf { p -> p.isNotBlank() }?.let { p -> " ($p)" } ?: ""}. Save this one as well?"
            return
        }
        confirmDuplicate = null
        if (!confirmed) negativeWarning(state, original, txn)?.let { confirmNegative = it; return }
        confirmNegative = null
        saving = true
        viewModelScope.launch {
            val oldReceipt = originalReceipt?.takeIf { it != receipt }
            when (val r = repo.saveEntry(txn, oldReceipt)) {
                is SaveResult.Ok -> done = true
                is SaveResult.Error -> error = r.message
            }
            saving = false
        }
    }

    override fun onCleared() {
        // Abandoned form: remove a photo that was attached but never saved.
        if (!done) receipt?.takeIf { it != originalReceipt }?.let { repo.receiptFile(it).delete() }
    }
}

@Composable
fun EntryScreen(repo: Repository, state: LedgerState, type: TxnType, editId: Long, nav: NavController, templateId: Long = 0) {
    val vm: EntryViewModel = viewModel(factory = simpleFactory { EntryViewModel(repo, type, editId, templateId) })
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = state.currencyOf(vm.accountId)
    val isExpense = type == TxnType.EXPENSE
    val kind = if (isExpense) CategoryKind.EXPENSE else CategoryKind.INCOME
    val cats = state.categories.filter { it.kind == kind }
    var addCat by remember { mutableStateOf(false) }
    var addAccount by remember { mutableStateOf(false) }
    if (addAccount) AccountEditDialog(state, repo, null) { addAccount = false }
    var importing by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var guess by remember { mutableStateOf<ReceiptGuess?>(null) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    val focus = remember { FocusRequester() }

    val messenger = LocalMessenger.current
    val view = LocalView.current
    val accent = if (isExpense) LocalMoneyColors.current.expense else LocalMoneyColors.current.income
    LaunchedEffect(vm.done) {
        if (vm.done) {
            view.confirmHaptic()
            val amount = Money.parse(vm.amount, c.decimals)?.let { Money.format(it, c) } ?: ""
            messenger.show(if (vm.isEdit) "Changes saved" else "${if (isExpense) "Expense" else "Income"} of $amount saved")
            nav.popBackStack()
        }
    }
    LaunchedEffect(vm.loaded) { if (vm.loaded && !vm.isEdit) runCatching { focus.requestFocus() } }
    LaunchedEffect(vm.loaded, state.accounts) {
        if (vm.loaded && !vm.isEdit && vm.accountId == null) vm.setDefaultAccount(state.activeAccounts.firstOrNull()?.id)
    }
    val back = rememberDiscardGuard(vm.dirty) { nav.popBackStack() }

    fun importUri(uri: Uri?) {
        if (uri == null) return
        importing = true
        scope.launch {
            val name = ReceiptImport.importImage(context, uri, repo.receiptsDir)
            importing = false
            if (name == null) vm.error = "Couldn't read that photo. Try another one."
            else vm.replaceReceipt(name)
        }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { importUri(it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) importUri(cameraUri) }

    val title = (if (vm.isEdit) "Edit " else "Add ") + if (isExpense) "Expense" else "Income"
    ScreenScaffold(
        title, nav, onBack = back,
        actions = {
            if (!vm.isEdit && vm.loaded) IconButton(onClick = {
                scope.launch {
                    when (val r = repo.saveTemplate(vm.currentTemplate(state))) {
                        is SaveResult.Ok -> messenger.show("Saved as a shortcut. Find it under Add.")
                        is SaveResult.Error -> vm.error = r.message
                    }
                }
            }) { Icon(Icons.Rounded.BookmarkAdd, "Save as shortcut") }
        },
        bottomBar = {
            if (vm.loaded) FormSaveBar(
                if (vm.isEdit) "Save changes" else if (isExpense) "Save expense" else "Save income",
                saving = vm.saving, enabled = !importing,
            ) { vm.save(state, confirmed = false) }
        },
    ) { padding ->
        if (!vm.loaded) {
            Box(Modifier.padding(padding).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@ScreenScaffold
        }
        Column(
            Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            HeroAmountInput(
                vm.amount, { vm.amount = it }, c, accent,
                label = if (isExpense) "You spent" else "You received",
                modifier = Modifier.focusRequester(focus).padding(vertical = 12.dp),
                isError = vm.error != null && Money.parse(vm.amount, c.decimals).let { it == null || it <= 0 },
            )
            FormSection {
                CategoryGrid(cats, vm.categoryId, { vm.categoryId = it }, onAddCustom = { addCat = true })
            }
            FormSection {
                AccountSelector(
                    state.activeAccounts + listOfNotNull(vm.accountId?.let { id -> state.accountById[id]?.takeIf { it.archived } }),
                    if (vm.personId != null) null else vm.accountId, { vm.accountId = it; vm.personId = null }, state.accountBalances, c,
                    label = if (isExpense) "Paid from" else "Received into",
                    onAdd = { addAccount = true },
                )
                // Spending from money someone keeps for you comes off what they hold; income received by them adds to it.
                // Either way your Cash and Bank don't change.
                val holders = if (isExpense) state.safeSummaries.filter { it.remaining > 0 || it.holder.id == vm.personId } else state.safeSummaries
                if (holders.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(if (isExpense) "Or paid from money someone keeps for you" else "Or received by someone who keeps money for you", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        holders.forEach { h ->
                            FilterChip(vm.personId == h.holder.id, { vm.personId = if (vm.personId == h.holder.id) null else h.holder.id }, {
                                Text("${h.holder.name} · ${Money.format(h.remaining, c)}", maxLines = 1)
                            })
                        }
                    }
                    vm.personId?.let { pid -> state.holderById[pid] }?.let { h ->
                        Text(
                            if (isExpense) "This is taken from the money ${h.name} keeps for you. Your Cash and Bank don't change."
                            else "${h.name} received this for you. It's added to the money ${h.name} keeps for you and to your total. Your Cash and Bank don't change.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            FormSection {
                MerchantField(
                    vm.party, { vm.party = it }, { vm.pickMerchant(it, state) },
                    if (isExpense) state.merchantsExpense else state.merchantsIncome,
                    if (isExpense) "Merchant or place" else "Source",
                    if (isExpense) "e.g. Imtiaz, petrol pump, pharmacy" else "e.g. employer or client",
                )
                DateTimeField(vm.timestamp, { vm.timestamp = it }, minDate = LocalDate.ofEpochDay(state.settings.trackingStartEpochDay), showTime = true, label = "Date and time")
                TextInput(vm.notes, { vm.notes = it }, "Notes", singleLine = false)
            }
            FormSection { TagEditor(vm.tags, { vm.tags = it }, state.allTags) }

            if (isExpense) {
                FormSection {
                    Column {
                        Text("Receipt", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        val r = vm.receipt
                        if (r != null) {
                            Box {
                                AsyncImage(
                                    model = repo.receiptFile(r),
                                    contentDescription = "Receipt photo",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(120.dp).clip(MaterialTheme.shapes.medium),
                                )
                                FilledTonalIconButton(onClick = { vm.replaceReceipt(null) }, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(32.dp)) {
                                    Icon(Icons.Rounded.Close, "Remove receipt", Modifier.size(18.dp))
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(enabled = !scanning, onClick = {
                                scanning = true
                                scope.launch {
                                    ReceiptScan.read(context, repo.receiptFile(r), c.decimals).fold(
                                        { g -> if (g.totalMinor == null && g.date == null && g.merchant == null) vm.error = "Couldn't read any text on this photo. Try a sharper, well-lit picture." else guess = g },
                                        { vm.error = "Couldn't read the receipt on this phone." },
                                    )
                                    scanning = false
                                }
                            }) {
                                if (scanning) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Rounded.DocumentScanner, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp)); Text(if (scanning) "Reading…" else "Read amount from receipt")
                            }
                            Text("Read on your phone. Nothing is uploaded.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (importing) {
                            CircularProgressIndicator(Modifier.size(32.dp))
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val u = ReceiptImport.newCameraUri(context); cameraUri = u
                                    runCatching { camera.launch(u) }.onFailure { vm.error = "No camera app is available." }
                                }, modifier = Modifier.weight(1f)) { Icon(Icons.Rounded.PhotoCamera, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Camera") }
                                OutlinedButton(onClick = {
                                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }, modifier = Modifier.weight(1f)) { Icon(Icons.Rounded.PhotoLibrary, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Gallery") }
                            }
                        }
                    }
                }
            }

            ErrorBanner(vm.error)
            Spacer(Modifier.height(8.dp))
        }
    }

    guess?.let { g ->
        var useAmount by remember(g) { mutableStateOf(g.totalMinor != null) }
        var useDate by remember(g) { mutableStateOf(g.date != null) }
        var useMerchant by remember(g) { mutableStateOf(g.merchant != null && vm.party.isBlank()) }
        AlertDialog(
            onDismissRequest = { guess = null },
            title = { Text("Found on the receipt") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Check these before using them. Untick anything that's wrong.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    g.totalMinor?.let {
                        ScanRow(useAmount, { useAmount = it }, "Amount", Money.format(it, c), if (g.totalConfident) null else "Best guess: the largest number on the receipt")
                    }
                    g.date?.let { ScanRow(useDate, { useDate = it }, "Date", com.lenzorium.expenses.ui.components.Dates.date(it), null) }
                    g.merchant?.let { ScanRow(useMerchant, { useMerchant = it }, "Shop", it, null) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (useAmount) g.totalMinor?.let { vm.amount = Money.toInput(it, c.decimals) }
                    if (useMerchant) g.merchant?.let { vm.pickMerchant(it, state) }
                    if (useDate) g.date?.let { d ->
                        val time = com.lenzorium.expenses.ui.components.Dates.localDateTime(vm.timestamp).toLocalTime()
                        val start = LocalDate.ofEpochDay(state.settings.trackingStartEpochDay)
                        if (!d.isBefore(start)) vm.timestamp = d.atTime(time).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli().coerceAtMost(System.currentTimeMillis())
                    }
                    guess = null
                }) { Text("Use selected") }
            },
            dismissButton = { TextButton(onClick = { guess = null }) { Text("Cancel") } },
        )
    }
    vm.confirmDuplicate?.let { msg ->
        ConfirmDialog(
            title = "Possible duplicate",
            message = msg,
            confirmLabel = "Save anyway",
            onConfirm = { vm.save(state, confirmed = false, duplicateOk = true) },
            onDismiss = { vm.confirmDuplicate = null },
        )
    }
    vm.confirmNegative?.let { msg ->
        ConfirmDialog(
            title = "Balance will go negative",
            message = msg,
            confirmLabel = "Save anyway",
            onConfirm = { vm.save(state, confirmed = true, duplicateOk = true) },
            onDismiss = { vm.confirmNegative = null },
        )
    }
    if (addCat) {
        CategoryEditDialog(
            kind = kind,
            existing = null,
            onSave = { name, icon, color ->
                scope.launch {
                    when (val r = repo.addCategory(name, kind, icon, color)) {
                        is SaveResult.Ok -> { vm.categoryId = r.id; addCat = false }
                        is SaveResult.Error -> vm.error = r.message
                    }
                }
            },
            onDismiss = { addCat = false },
        )
    }
}


@Composable
private fun ScanRow(checked: Boolean, onChange: (Boolean) -> Unit, label: String, value: String, note: String?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.Checkbox(checked, onChange)
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleSmall)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = com.lenzorium.expenses.ui.theme.LocalMoneyColors.current.warning) }
        }
    }
}
