package com.lenzorium.expenses.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.SwapHoriz
import com.lenzorium.expenses.ui.components.accountIcon
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.border
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material.icons.rounded.TrendingUp
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.EventRepeat
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import com.lenzorium.expenses.domain.BudgetLevel
import com.lenzorium.expenses.domain.PlanMath
import com.lenzorium.expenses.ui.components.ProgressRing
import com.lenzorium.expenses.ui.components.TrendBars
import com.lenzorium.expenses.ui.components.budgetColor
import java.time.YearMonth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.lenzorium.expenses.data.TxnType
import com.lenzorium.expenses.domain.LedgerMath
import com.lenzorium.expenses.domain.Money
import com.lenzorium.expenses.ui.LedgerState
import com.lenzorium.expenses.ui.Routes
import com.lenzorium.expenses.ui.components.Dates
import com.lenzorium.expenses.ui.components.DonutWithLegend
import com.lenzorium.expenses.ui.components.EmptyState
import com.lenzorium.expenses.ui.components.IconBadge
import com.lenzorium.expenses.ui.components.SectionCard
import com.lenzorium.expenses.ui.components.SectionTitle
import com.lenzorium.expenses.ui.components.Slice
import com.lenzorium.expenses.ui.components.StatTile
import com.lenzorium.expenses.ui.components.TxnRow
import com.lenzorium.expenses.ui.goTab
import com.lenzorium.expenses.ui.theme.LocalMoneyColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
fun HomeScreen(state: LedgerState, nav: NavController, repo: com.lenzorium.expenses.data.Repository, onDismissAccountsNotice: () -> Unit = {}, onToggleHide: () -> Unit = {}) {
    val c = state.currency
    val m = LocalMoneyColors.current
    val today = LocalDate.now()
    var addingAccount by remember { mutableStateOf(false) }
    if (addingAccount) AccountEditDialog(state, repo, null) { addingAccount = false }
    val dayStart = Dates.startOf(today)
    val dayEnd = Dates.startOf(today.plusDays(1))
    val monthStart = Dates.startOf(today.withDayOfMonth(1))
    val monthEnd = Dates.startOf(today.withDayOfMonth(1).plusMonths(1))
    val todayTotals = remember(state.txns) { LedgerMath.periodTotals(state.txns, dayStart, dayEnd, state.foreignIds) }
    val month = remember(state.txns) { LedgerMath.periodTotals(state.txns, monthStart, monthEnd, state.foreignIds) }
    val slices = remember(month, state.categories) {
        month.expensesByCategory.entries.sortedByDescending { it.value }.map { (id, v) ->
            val cat = id?.let { state.categoryById[it] }
            Slice(cat?.name ?: "Uncategorised", v, cat?.let { Color(it.colorArgb) } ?: Color.Gray)
        }
    }
    val upcoming = state.loanSummaries.filter { it.outstanding > 0 && it.loan.dueEpochDay != null }.sortedBy { it.loan.dueEpochDay }.take(3)
    val recent = state.txns.take(6)
    var paying by remember { mutableStateOf<com.lenzorium.expenses.data.Recurring?>(null) }
    paying?.let { r -> PayBillDialog(state, repo, r) { paying = null } }

    LazyColumn(modifier = Modifier.statusBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(greeting() + (state.settings.profileName.trim().split(' ').firstOrNull()?.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(today.format(DateTimeFormatter.ofPattern("EEEE, d MMMM")), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val dueCount = state.dueNow.size
                IconButton(onClick = { nav.navigate(PlanRoutes.BILLS) }) {
                    BadgedBox(badge = { if (dueCount > 0) Badge { Text("$dueCount") } }) {
                        Icon(Icons.Rounded.Notifications, if (dueCount > 0) "$dueCount bills due" else "Bills")
                    }
                }
                IconButton(onClick = { nav.navigate(Routes.PROFILE) }) {
                    BadgedBox(badge = { if (state.settings.googleEmail == null && state.txns.size >= 5) Badge() }) {
                        Avatar(state.settings.profileName, state.settings.googlePhoto, 34.dp)
                    }
                }
            }
        }

        // Current balances (always "now" — monthly totals are shown separately below)
        item {
            val hide = state.settings.hideAmounts
            fun shown(v: Long) = if (hide) "${c.code} ••••••" else Money.format(v, c)
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .background(Brush.linearGradient(listOf(m.heroStart, m.heroEnd)))
                    .drawBehind {
                        drawCircle(Color.White.copy(alpha = 0.06f), radius = size.width * 0.45f, center = Offset(size.width * 0.95f, size.height * 0.05f))
                        drawCircle(Color.White.copy(alpha = 0.05f), radius = size.width * 0.25f, center = Offset(size.width * 0.05f, size.height * 1.05f))
                    }
            ) {
                Column(Modifier.padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val withOthers = state.safeTotals.outstanding > 0
                        Text(if (withOthers) "Total balance" else "Available balance", style = MaterialTheme.typography.labelLarge, color = m.onHero.copy(alpha = 0.85f), modifier = Modifier.weight(1f))
                        IconButton(onClick = onToggleHide) {
                            Icon(if (hide) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, if (hide) "Show amounts" else "Hide amounts", tint = m.onHero.copy(alpha = 0.85f))
                        }
                    }
                    val headline = state.totalWithOthers
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            (if (headline < 0 && !hide) "−" else "") + c.code,
                            style = MaterialTheme.typography.titleMedium,
                            color = m.onHero.copy(alpha = 0.85f),
                            modifier = Modifier.padding(bottom = 6.dp, end = 8.dp),
                        )
                        Text(
                            if (hide) "••••••" else Money.number(kotlin.math.abs(headline), c.decimals),
                            style = MaterialTheme.typography.displaySmall,
                            color = m.onHero,
                            maxLines = 1,
                        )
                    }
                    if (headline < 0 && !hide) {
                        Text("Your balance is negative", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFD180))
                    }
                    if (state.safeTotals.outstanding > 0 && !hide) {
                        Text(
                            "In your accounts ${Money.format(state.available, c)} · With others ${Money.format(state.safeTotals.outstanding, c)}",
                            style = MaterialTheme.typography.bodySmall, color = m.onHero.copy(alpha = 0.85f),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    // Where the money is: one tile per account (Cash, Bank, ...), two per row
                    FlowRow(
                        Modifier.padding(end = 12.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        maxItemsInEachRow = 2,
                    ) {
                        state.activeAccounts.forEach { a ->
                            val bal = state.balanceOf(a.id)
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .clickable { nav.navigate(Routes.account(a.id)) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(accountIcon(a.kind), null, tint = m.onHero.copy(alpha = 0.8f), modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(a.name, style = MaterialTheme.typography.labelMedium, color = m.onHero.copy(alpha = 0.8f), maxLines = 1)
                                    }
                                    Text(
                                        if (hide) "••••" else Money.format(bal, state.currencyOf(a.id)),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (bal < 0 && !hide) Color(0xFFFFD180) else m.onHero,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                        // Money other people keep for you: one tile per person (up to two), else one summary tile.
                        val holders = state.holdersWithMoney
                        val tiles: List<Triple<String, Long, String>> = when {
                            holders.isEmpty() -> emptyList()
                            holders.size <= 2 -> holders.map { Triple("With " + it.holder.name.substringBefore(' '), it.remaining, SafeRoutes.person(it.holder.id)) }
                            else -> listOf(Triple("With ${holders.size} people", state.safeTotals.outstanding, SafeRoutes.HOME))
                        }
                        tiles.forEach { (label, amount, route) ->
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(Color(0x33CCA34C))
                                    .clickable { nav.navigate(route) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.Handshake, null, tint = m.onHero.copy(alpha = 0.8f), modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(label, style = MaterialTheme.typography.labelMedium, color = m.onHero.copy(alpha = 0.8f), maxLines = 1)
                                    }
                                    Text(if (hide) "••••" else Money.format(amount, c), style = MaterialTheme.typography.titleSmall, color = m.onHero, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                        // Add another account (bank, Easypaisa, JazzCash, NayaPay...) straight from Home.
                        Row(
                            Modifier
                                .weight(1f)
                                .clip(MaterialTheme.shapes.medium)
                                .border(1.dp, m.onHero.copy(alpha = 0.35f), MaterialTheme.shapes.medium)
                                .clickable { addingAccount = true }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .heightIn(min = 38.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Add, null, tint = m.onHero, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add account", style = MaterialTheme.typography.labelLarge, color = m.onHero, maxLines = 1)
                        }
                    }
                    if (state.foreignIds.isNotEmpty()) {
                        Text(
                            "Accounts in other currencies aren't added to the ${c.code} total.",
                            style = MaterialTheme.typography.labelSmall, color = m.onHero.copy(alpha = 0.75f),
                            modifier = Modifier.padding(top = 6.dp, end = 12.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier
                            .padding(end = 12.dp)
                            .fillMaxWidth()
                            .background(Color.White.copy(alpha = 0.10f), MaterialTheme.shapes.medium)
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Column(Modifier.weight(1f).clickable { nav.navigate(Routes.LOANS) }) {
                            Text("Outstanding debt", style = MaterialTheme.typography.labelMedium, color = m.onHero.copy(alpha = 0.8f))
                            Text(shown(state.debt), style = MaterialTheme.typography.titleSmall, color = m.onHero, maxLines = 1)
                        }
                        if (state.settings.showAfterDebt) {
                            Column(Modifier.weight(1f)) {
                                Text("After clearing debt", style = MaterialTheme.typography.labelMedium, color = m.onHero.copy(alpha = 0.8f))
                                Text(shown(state.afterDebt), style = MaterialTheme.typography.titleSmall, color = m.onHero, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        if (state.settings.accountsNotice) {
            item {
                SectionCard {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(Icons.Rounded.AccountBalanceWallet, MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text("New: Cash and Bank balances", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Your entries were sorted by how you paid (card payments count as Bank), and your starting balance was put in Cash. Check the split once in Accounts.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = onDismissAccountsNotice) { Text("Dismiss") }
                            TextButton(onClick = { onDismissAccountsNotice(); nav.navigate(Routes.ACCOUNTS) }) { Text("Review accounts") }
                        }
                    }
                }
            }
        }

        // Gentle reminder to keep an off-phone backup
        val needsBackup = state.txns.size >= 5 &&
            System.currentTimeMillis() - state.settings.lastBackupAt > 30L * 24 * 60 * 60 * 1000
        if (needsBackup) {
            item {
                SectionCard(Modifier.clickable { nav.goTab(Routes.SETTINGS) }) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(Icons.Rounded.CloudUpload, MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Back up your records", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (state.settings.lastBackupAt == 0L) "You haven't saved a backup file yet." else "Last backup ${Dates.date(state.settings.lastBackupAt)}.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }

        item {
            Button(
                onClick = { nav.navigate(Routes.entry(TxnType.EXPENSE)) },
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(8.dp))
                Text("Add Expense", style = MaterialTheme.typography.titleMedium)
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                QuickAction(Icons.Rounded.TrendingUp, m.income, "Income") { nav.navigate(Routes.entry(TxnType.INCOME)) }
                QuickAction(Icons.Rounded.SwapHoriz, MaterialTheme.colorScheme.primary, "Transfer") { nav.navigate(Routes.transfer()) }
                QuickAction(Icons.Rounded.Payments, m.loan, "Repay") { nav.navigate(Routes.repay()) }
                QuickAction(Icons.Rounded.EventRepeat, MaterialTheme.colorScheme.primary, "Bills") { nav.navigate(PlanRoutes.BILLS) }
            }
        }

        if (state.templates.isNotEmpty()) {
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.templates.take(8).forEach { t ->
                        AssistChip(
                            onClick = { nav.navigate(PlanRoutes.template(t.id, t.type)) },
                            label = { Text(t.name + if (t.amountMinor > 0) " · " + Money.format(t.amountMinor, c) else "") },
                            leadingIcon = { Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.tertiary) },
                        )
                    }
                }
            }
        }

        // Bills waiting to be paid or skipped
        if (state.dueNow.isNotEmpty()) {
            item {
                SectionTitle("Due now") { TextButton(onClick = { nav.navigate(PlanRoutes.BILLS) }) { Text("All bills") } }
                SectionCard {
                    Column {
                        state.dueNow.take(3).forEachIndexed { i, r ->
                            if (i > 0) HorizontalDivider()
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                val overdue = r.nextDueEpochDay < state.today
                                IconBadge(if (overdue) Icons.Rounded.Warning else Icons.Rounded.EventRepeat, if (overdue) m.expense else MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(r.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                    Text(
                                        "${dueText(r.nextDueEpochDay, state.today)} · ${Money.format(r.amountMinor, c)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (overdue) m.expense else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FilledTonalButton(onClick = { paying = r }) { Text(if (r.type == TxnType.INCOME) "Received" else "Pay") }
                            }
                        }
                    }
                }
            }
        }

        // Monthly budget
        item {
            val ob = state.overallBudget
            SectionTitle("This month · ${today.format(DateTimeFormatter.ofPattern("MMMM yyyy"))}")
            SectionCard(Modifier.clickable { nav.navigate(PlanRoutes.BUDGETS) }) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (ob != null) {
                        ProgressRing(ob.fraction, budgetColor(ob.level), size = 84.dp, centerTop = "${(ob.fraction * 100).toInt().coerceAtMost(999)}%", centerBottom = "of budget")
                    } else {
                        ProgressRing(0f, MaterialTheme.colorScheme.primary, size = 84.dp, centerTop = "—", centerBottom = "no budget")
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Spent this month", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(Money.format(month.expenses, c), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                        if (ob != null) {
                            Text(
                                if (ob.remaining >= 0) "${Money.format(ob.remaining, c)} left of ${Money.format(ob.available, c)}" else "${Money.format(-ob.remaining, c)} over budget",
                                style = MaterialTheme.typography.bodySmall, color = budgetColor(ob.level), fontWeight = FontWeight.SemiBold,
                            )
                        } else {
                            Text("Tap to set a monthly budget", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Text("Today ${Money.format(todayTotals.expenses, c)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Month's income", Money.format(month.income, c), Modifier.weight(1f), valueColor = m.income)
                StatTile(
                    "Loan repayments",
                    Money.format(month.repayments, c),
                    Modifier.weight(1f),
                    valueColor = m.loan,
                    caption = "Not counted as expenses",
                )
            }
        }

        // Category budgets close to their limit
        val tight = state.categoryBudgets.filter { it.level != BudgetLevel.OK }.take(3)
        if (tight.isNotEmpty()) {
            item {
                SectionTitle("Budgets to watch")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { tight.forEach { s -> BudgetRow(state, s) { nav.navigate(PlanRoutes.BUDGETS) } } }
            }
        }

        // This month vs last month
        if (state.txns.isNotEmpty()) {
            item {
                val trend = remember(state.txns) { PlanMath.monthlyExpenses(state.txns, YearMonth.now(), 6) }
                SectionTitle("Spending trend")
                SectionCard {
                    Column(Modifier.padding(16.dp)) {
                        val last = state.lastMonthSpent
                        val dayShare = today.dayOfMonth.toFloat() / today.lengthOfMonth()
                        Text(
                            when {
                                last == 0L -> "Your monthly totals will build up here."
                                month.expenses <= last * dayShare -> "On pace to spend less than last month (${Money.format(last, c)})."
                                month.expenses <= last -> "Spending is ahead of last month's pace (${Money.format(last, c)} in total)."
                                else -> "Already ${Money.format(month.expenses - last, c)} more than all of last month."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        TrendBars(
                            trend.map { it.second },
                            trend.map { it.first.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) },
                            MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item {
            SectionTitle("Spending by category")
            SectionCard {
                Column(Modifier.padding(16.dp)) {
                    if (slices.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(Icons.Rounded.PieChart, MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text("No expenses this month yet. Your breakdown appears here as you add them.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        DonutWithLegend(slices, c, "This month", Money.number(month.expenses, c.decimals))
                    }
                }
            }
        }

        if (upcoming.isNotEmpty()) {
            item {
                SectionTitle("Loan due dates")
                SectionCard {
                    Column {
                        upcoming.forEachIndexed { i, s ->
                            if (i > 0) HorizontalDivider()
                            Row(
                                Modifier.fillMaxWidth().clickable { nav.navigate(Routes.loan(s.loan.id)) }.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconBadge(if (s.overdue) Icons.Rounded.Warning else Icons.Rounded.Event, if (s.overdue) m.expense else m.loan)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(s.loan.lender, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        (if (s.overdue) "Overdue · was due " else "Due ") + Dates.epochDay(s.loan.dueEpochDay!!),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (s.overdue) m.expense else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = if (s.overdue) FontWeight.SemiBold else null,
                                    )
                                }
                                Text(Money.format(s.outstanding, c), style = MaterialTheme.typography.titleSmall)
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionTitle("Recent transactions") {
                if (recent.isNotEmpty()) TextButton(onClick = { nav.goTab(Routes.TXNS) }) { Text("See all") }
            }
        }
        if (recent.isEmpty()) {
            item {
                SectionCard {
                    EmptyState(
                        Icons.AutoMirrored.Rounded.ReceiptLong,
                        "No transactions yet",
                        "Tap \"Add Expense\" when you spend money, or use Add to record income or a loan.",
                    )
                }
            }
        } else {
            item {
                SectionCard {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        recent.forEach { t ->
                            TxnRow(t, t.categoryId?.let { state.categoryById[it] }, state.currencyFor(t), toCurrency = state.currencyOf(t.toAccountId), person = t.personId?.let { state.holderById[it]?.name }, onClick = { nav.navigate(Routes.txn(t.id)) }, showDate = true, account = state.accountLabel(t))
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

private fun greeting(): String = when (java.time.LocalTime.now().hour) {
    in 5..11 -> "Good morning"
    in 12..16 -> "Good afternoon"
    else -> "Good evening"
}

@Composable
private fun QuickAction(icon: ImageVector, tint: Color, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clickable(onClick = onClick).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconBadge(icon, tint, size = 48)
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
