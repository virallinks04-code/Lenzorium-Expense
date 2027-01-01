package com.lenzorium.expenses.data

import android.content.Context
import androidx.room.withTransaction
import com.lenzorium.expenses.domain.LedgerMath
import com.lenzorium.expenses.domain.Money
import com.lenzorium.expenses.domain.PlanMath
import com.lenzorium.expenses.domain.SafeMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** Thrown inside [Repository.cashTx] to undo a change that would overdraw Cash or a wallet. */
class CashNegativeException(message: String) : Exception(message)

sealed class SaveResult {
    data class Ok(val id: Long) : SaveResult()
    data class Error(val message: String) : SaveResult()
}

/** Existing loan entered during first-time setup. */
data class OpeningLoanInput(
    val lender: String,
    val title: String,
    val amountMinor: Long,
    val dueEpochDay: Long?,
    val notes: String,
)

class Repository(
    private val context: Context,
    val db: AppDatabase,
    val settings: SettingsStore,
) {
    private val dao = db.dao()

    val txns = dao.observeTxns()
    val loans = dao.observeLoans()
    val categories = dao.observeCategories()
    val accounts = dao.observeAccounts()
    val budgets = dao.observeBudgets()
    val recurring = dao.observeRecurring()
    val templates = dao.observeTemplates()
    val goals = dao.observeGoals()
    val goalEntries = dao.observeGoalEntries()
    val holders = dao.observeHolders()
    val audit = dao.observeAudit()

    val receiptsDir: File get() = File(context.filesDir, "receipts").apply { mkdirs() }
    fun receiptFile(name: String): File = File(receiptsDir, name)

    private fun fmt(minor: Long) = Money.format(minor, settings.current.currency)

    private fun startMillis(): Long =
        LocalDate.ofEpochDay(settings.current.trackingStartEpochDay).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun endOfTodayMillis(): Long =
        LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun checkDate(ts: Long): String? = when {
        ts < startMillis() -> "The date is before your tracking start date (${LocalDate.ofEpochDay(settings.current.trackingStartEpochDay)}). Your opening balance already covers that period."
        ts >= endOfTodayMillis() -> "The date can't be in the future."
        else -> null
    }

    suspend fun ensureDefaultCategories() = withContext(Dispatchers.IO) {
        if (dao.categoryCount() == 0) dao.insertCategories(DefaultCategories.all)
    }

    /**
     * Makes sure Cash and Bank exist. For people upgrading from the version without accounts, the old single
     * opening balance is placed in Cash once, and Home asks them to check the split.
     */
    suspend fun ensureAccounts() = withContext(Dispatchers.IO) {
        db.withTransaction { if (dao.allAccounts().isEmpty()) dao.insertAccounts(DefaultAccounts.all) }
        val s = settings.current
        if (s.setupDone && !s.accountsMigrated) {
            val accs = dao.allAccounts()
            val notice = s.openingBalanceMinor != 0L && accs.all { it.openingMinor == 0L }
            if (notice) {
                val cash = accs.firstOrNull { it.id == AppDatabase.CASH_ID } ?: accs.first()
                dao.updateAccount(cash.copy(openingMinor = s.openingBalanceMinor))
            }
            val hasEntries = dao.allTxns().isNotEmpty()
            settings.update { it.copy(accountsMigrated = true, accountsNotice = notice || hasEntries) }
        }
    }

    private suspend fun checkAccount(id: Long?, what: String, ledgerOnly: Boolean = false): String? {
        if (id == null) return "Choose $what."
        val a = dao.account(id) ?: return "That account no longer exists."
        if (a.archived) return "\"${a.name}\" is archived. Choose another account."
        if (ledgerOnly && a.currency != null && a.currency != settings.current.currencyCode)
            return "\"${a.name}\" is in ${a.currency}. Loans and bills use your main currency (${settings.current.currencyCode})."
        return null
    }

    suspend fun accountById(id: Long?): Account? = withContext(Dispatchers.IO) { id?.let { dao.account(it) } }

    /** Currency an account holds (the main currency unless set otherwise). */
    suspend fun currencyOf(accountId: Long?): com.lenzorium.expenses.domain.CurrencyInfo =
        com.lenzorium.expenses.domain.Currencies.find(accountById(accountId)?.currency ?: settings.current.currencyCode)

    suspend fun completeSetup(
        newSettings: AppSettings,
        pin: String?,
        openingLoans: List<OpeningLoanInput>,
        cashOpening: Long = 0L,
        bankOpening: Long = 0L,
    ) =
        withContext(Dispatchers.IO) {
            val startTs = LocalDate.ofEpochDay(newSettings.trackingStartEpochDay)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            db.withTransaction {
                if (dao.categoryCount() == 0) dao.insertCategories(DefaultCategories.all)
                if (dao.allAccounts().isEmpty()) dao.insertAccounts(DefaultAccounts.all)
                dao.account(AppDatabase.CASH_ID)?.let { dao.updateAccount(it.copy(openingMinor = cashOpening)) }
                dao.account(AppDatabase.BANK_ID)?.let { dao.updateAccount(it.copy(openingMinor = bankOpening)) }
                val now = System.currentTimeMillis()
                dao.insertLoans(openingLoans.map {
                    Loan(
                        lender = it.lender.trim(),
                        title = it.title.trim(),
                        principalMinor = it.amountMinor,
                        receivedAt = startTs,
                        dueEpochDay = it.dueEpochDay,
                        notes = it.notes.trim(),
                        isOpening = true,
                        requestId = java.util.UUID.randomUUID().toString(),
                        createdAt = now,
                    )
                })
            }
            settings.update {
                newSettings.copy(
                    setupDone = true, pinHash = it.pinHash, pinSalt = it.pinSalt,
                    openingBalanceMinor = cashOpening + bankOpening, accountsMigrated = true,
                )
            }
            if (pin != null) settings.setPin(pin)
            settings.update { it.copy(biometricEnabled = newSettings.biometricEnabled && pin != null) }
        }

    /** Saves an expense or income. Inserts when txn.id == 0, otherwise updates. */
    suspend fun saveEntry(txn: Txn, oldReceiptToDelete: String?): SaveResult = withContext(Dispatchers.IO) {
        require(txn.type == TxnType.EXPENSE || txn.type == TxnType.INCOME)
        if (txn.amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        if (txn.categoryId == null) return@withContext SaveResult.Error("Choose a category.")
        checkDate(txn.timestamp)?.let { return@withContext SaveResult.Error(it) }
        val original = if (txn.id != 0L) dao.txn(txn.id) else null
        val paidByPerson = txn.personId != null
        if (paidByPerson) {
            if (txn.type != TxnType.EXPENSE) return@withContext SaveResult.Error("Only expenses can be paid by someone holding your money.")
            if (txn.accountId != null) return@withContext SaveResult.Error("Choose either an account or a person, not both.")
        } else if (original?.accountId != txn.accountId || original == null) {
            checkAccount(txn.accountId, "an account")?.let { return@withContext SaveResult.Error(it) }
        }
        try {
            val id = cashTx {
                // Spending from money someone keeps for us can't be more than they hold.
                if (paidByPerson || original?.personId != null) {
                    txn.personId?.let { dao.holder(it) ?: throw CashNegativeException("That person no longer exists.") }
                    val related = (listOfNotNull(txn.personId, original?.personId).distinct().flatMap { dao.txnsForPerson(it) }).distinctBy { it.id }
                    SafeMath.check(related, original, txn, ::fmt)?.let { throw CashNegativeException(it) }
                }
                if (txn.id == 0L) {
                    // A repeated tap re-sends the same requestId: return the record already saved.
                    dao.txnByRequest(txn.requestId)?.id ?: dao.insertTxn(txn)
                } else {
                    dao.updateTxn(txn); txn.id
                }
            }
            oldReceiptToDelete?.let { receiptFile(it).delete() }
            SaveResult.Ok(id)
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}. Your entry is still here; try again.")
        }
    }

    /**
     * Creates or updates a loan. A new (non-opening) loan also creates its linked
     * "loan received" transaction in the same database transaction.
     */
    suspend fun saveLoan(loan: Loan, intoAccount: Long?): SaveResult = withContext(Dispatchers.IO) {
        if (loan.lender.isBlank()) return@withContext SaveResult.Error("Enter the lender's name.")
        if (loan.principalMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        if (!loan.isOpening) {
            checkDate(loan.receivedAt)?.let { return@withContext SaveResult.Error(it) }
            val current = if (loan.id != 0L) dao.txnsForLoan(loan.id).firstOrNull { it.type == TxnType.LOAN_RECEIVED }?.accountId else null
            if (loan.id == 0L || current != intoAccount) checkAccount(intoAccount, "the account the money went into", ledgerOnly = true)?.let { return@withContext SaveResult.Error(it) }
        }
        try {
            cashTx {
                if (loan.id == 0L) {
                    dao.loanByRequest(loan.requestId)?.let { return@cashTx SaveResult.Ok(it.id) }
                    val id = dao.insertLoan(loan)
                    if (!loan.isOpening) {
                        dao.insertTxn(
                            Txn(
                                type = TxnType.LOAN_RECEIVED,
                                amountMinor = loan.principalMinor,
                                timestamp = loan.receivedAt,
                                party = loan.lender,
                                notes = loan.title,
                                loanId = id,
                                accountId = intoAccount,
                                requestId = loan.requestId + "-received",
                                createdAt = System.currentTimeMillis(),
                            )
                        )
                    }
                    SaveResult.Ok(id)
                } else {
                    val existing = dao.loan(loan.id) ?: return@cashTx SaveResult.Error("This loan no longer exists.")
                    val fixed = loan.copy(isOpening = existing.isOpening, requestId = existing.requestId, createdAt = existing.createdAt)
                    val history = dao.txnsForLoan(loan.id)
                    LedgerMath.validateLoanTimeline(fixed, history, ::fmt)?.let {
                        return@cashTx SaveResult.Error("Can't change the loan this way. $it")
                    }
                    dao.updateLoan(fixed)
                    history.firstOrNull { it.type == TxnType.LOAN_RECEIVED }?.let { r ->
                        dao.updateTxn(
                            r.copy(
                                amountMinor = fixed.principalMinor,
                                timestamp = fixed.receivedAt,
                                party = fixed.lender,
                                accountId = intoAccount ?: r.accountId,
                                notes = fixed.title,
                            )
                        )
                    }
                    SaveResult.Ok(loan.id)
                }
            }
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}. Your entry is still here; try again.")
        }
    }

    /** Saves a repayment or a loan charge, rejecting anything that would over-repay the loan at any point in time. */
    suspend fun saveLoanEvent(txn: Txn): SaveResult = withContext(Dispatchers.IO) {
        require(txn.type == TxnType.LOAN_REPAYMENT || txn.type == TxnType.LOAN_CHARGE)
        if (txn.amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        val loanId = txn.loanId ?: return@withContext SaveResult.Error("Choose a loan.")
        checkDate(txn.timestamp)?.let { return@withContext SaveResult.Error(it) }
        if (txn.type == TxnType.LOAN_REPAYMENT) {
            val before = if (txn.id != 0L) dao.txn(txn.id)?.accountId else null
            if (txn.id == 0L || before != txn.accountId) checkAccount(txn.accountId, "the account you paid from", ledgerOnly = true)?.let { return@withContext SaveResult.Error(it) }
        }
        try {
            cashTx {
                val loan = dao.loan(loanId) ?: return@cashTx SaveResult.Error("This loan no longer exists.")
                if (txn.id == 0L) dao.txnByRequest(txn.requestId)?.let { return@cashTx SaveResult.Ok(it.id) }
                val others = dao.txnsForLoan(loanId).filter { it.id != txn.id }
                val candidate = txn.copy(party = loan.lender)
                LedgerMath.validateLoanTimeline(loan, others + candidate.copy(id = if (txn.id == 0L) Long.MAX_VALUE else txn.id), ::fmt)
                    ?.let { return@cashTx SaveResult.Error(it) }
                if (txn.id == 0L) SaveResult.Ok(dao.insertTxn(candidate))
                else { dao.updateTxn(candidate); SaveResult.Ok(txn.id) }
            }
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}. Your entry is still here; try again.")
        }
    }

    /** Deletes a single transaction. The "loan received" entry can only go with its loan. */
    suspend fun deleteTxn(id: Long): SaveResult = withContext(Dispatchers.IO) {
        try {
            cashTx {
                val t = dao.txn(id) ?: return@cashTx SaveResult.Ok(id)
                if (t.type == TxnType.LOAN_RECEIVED) {
                    return@cashTx SaveResult.Error("This entry is the money received for a loan. To remove it, delete the loan from the Loans screen, which also removes its repayments.")
                }
                if (t.type == TxnType.LOAN_CHARGE && t.loanId != null) {
                    val loan = dao.loan(t.loanId)
                    if (loan != null) {
                        val rest = dao.txnsForLoan(t.loanId).filter { it.id != id }
                        LedgerMath.validateLoanTimeline(loan, rest, ::fmt)?.let {
                            return@cashTx SaveResult.Error("Can't delete this charge: later repayments depend on it. $it")
                        }
                    }
                }
                if (t.type.isSafekeeping) {
                    val related = t.personId?.let { dao.txnsForPerson(it) } ?: emptyList()
                    SafeMath.check(related, t, null, ::fmt)?.let { return@cashTx SaveResult.Error(it) }
                    audit(t.id, t.personId, "DELETED", describeSafe(t))
                }
                dao.deleteTxn(t)
                SaveResult.Ok(id)
            }
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't delete: ${e.message ?: "unknown error"}")
        }
    }

    /** Deletes a loan together with its full linked history, atomically. */
    suspend fun deleteLoan(id: Long): SaveResult = withContext(Dispatchers.IO) {
        try {
            cashTx {
                val loan = dao.loan(id) ?: return@cashTx SaveResult.Ok(id)
                dao.deleteTxnsForLoan(id)
                dao.deleteLoan(loan)
                SaveResult.Ok(id)
            }
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't delete: ${e.message ?: "unknown error"}")
        }
    }

    /** Undo for [deleteTxn]: puts the exact record back (same id and receipt). */
    suspend fun restoreTxn(t: Txn) = withContext(Dispatchers.IO) {
        runCatching { cashTx {
            if (dao.txn(t.id) == null) {
                if (t.type.isSafekeeping || t.personId != null) {
                    val related = t.personId?.let { dao.txnsForPerson(it) } ?: emptyList()
                    if (SafeMath.check(related, null, t, ::fmt) != null) return@cashTx
                    if (t.type.isSafekeeping) audit(t.id, t.personId, "RESTORED", describeSafe(t))
                }
                dao.insertTxn(t)
            }
        } }
    }

    /** Everything needed to undo a loan deletion. */
    suspend fun loanSnapshot(id: Long): Pair<Loan, List<Txn>>? = withContext(Dispatchers.IO) {
        dao.loan(id)?.let { it to dao.txnsForLoan(id) }
    }

    suspend fun restoreLoan(loan: Loan, history: List<Txn>) = withContext(Dispatchers.IO) {
        runCatching { cashTx {
            if (dao.loan(loan.id) == null) {
                dao.insertLoan(loan)
                dao.insertTxns(history.filter { dao.txn(it.id) == null })
            }
        } }
    }

    /** Removes receipt photos no record points to (abandoned forms, deletions older than a day). */
    suspend fun cleanOrphanReceipts() = withContext(Dispatchers.IO) {
        runCatching {
            val used = dao.allTxns().mapNotNull { it.receiptFile }.toSet()
            val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            receiptsDir.listFiles()?.forEach { f -> if (f.name !in used && f.lastModified() < cutoff) f.delete() }
        }
    }

    /** Moves money between two accounts. Total balance is unchanged. */
    suspend fun saveTransfer(txn: Txn): SaveResult = withContext(Dispatchers.IO) {
        require(txn.type == TxnType.TRANSFER)
        if (txn.amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        if (txn.accountId == null || txn.toAccountId == null) return@withContext SaveResult.Error("Choose both accounts.")
        if (txn.accountId == txn.toAccountId) return@withContext SaveResult.Error("Choose two different accounts.")
        if (currencyOf(txn.accountId).code != currencyOf(txn.toAccountId).code && (txn.toAmountMinor == null || txn.toAmountMinor <= 0))
            return@withContext SaveResult.Error("Enter the amount that arrived in the other currency.")
        checkDate(txn.timestamp)?.let { return@withContext SaveResult.Error(it) }
        val before = if (txn.id != 0L) dao.txn(txn.id) else null
        if (before?.accountId != txn.accountId) checkAccount(txn.accountId, "the account to move money from")?.let { return@withContext SaveResult.Error(it) }
        if (before?.toAccountId != txn.toAccountId) checkAccount(txn.toAccountId, "the account to move money to")?.let { return@withContext SaveResult.Error(it) }
        try {
            val id = cashTx {
                if (txn.id == 0L) dao.txnByRequest(txn.requestId)?.id ?: dao.insertTxn(txn)
                else { dao.updateTxn(txn); txn.id }
            }
            SaveResult.Ok(id)
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}. Your entry is still here; try again.")
        }
    }

    suspend fun addAccount(name: String, kind: AccountKind, openingMinor: Long, currency: String? = null): SaveResult = withContext(Dispatchers.IO) {
        val n = name.trim()
        if (n.isEmpty()) return@withContext SaveResult.Error("Enter a name.")
        val all = dao.allAccounts()
        if (all.any { it.name.equals(n, ignoreCase = true) }) return@withContext SaveResult.Error("An account with this name already exists.")
        val cur = currency?.takeIf { it != settings.current.currencyCode }
        SaveResult.Ok(dao.insertAccount(Account(name = n, kind = kind, openingMinor = openingMinor, sortOrder = (all.maxOfOrNull { it.sortOrder } ?: 0) + 1, currency = cur)))
    }

    suspend fun updateAccount(a: Account): SaveResult = withContext(Dispatchers.IO) {
        val n = a.name.trim()
        if (n.isEmpty()) return@withContext SaveResult.Error("Enter a name.")
        if (dao.allAccounts().any { it.id != a.id && it.name.equals(n, ignoreCase = true) }) return@withContext SaveResult.Error("An account with this name already exists.")
        if (a.archived && dao.allAccounts().count { !it.archived && it.id != a.id } == 0) return@withContext SaveResult.Error("Keep at least one active account.")
        val cur = a.currency?.takeIf { it != settings.current.currencyCode }
        val old = dao.account(a.id)
        if (old != null && old.currency != cur && dao.accountUseCount(a.id) > 0)
            return@withContext SaveResult.Error("This account already has entries, so its currency can't change. Add a new account instead.")
        val main = settings.current.currencyCode
        if (cur != null && dao.allAccounts().none { it.id != a.id && !it.archived && (it.currency == null || it.currency == main) })
            return@withContext SaveResult.Error("Keep at least one account in your main currency ($main).")
        try {
            cashTx { dao.updateAccount(a.copy(name = n, currency = cur)) }
            SaveResult.Ok(a.id)
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        }
    }

    /** Deletes an account only if nothing uses it; otherwise it should be archived. */
    suspend fun deleteAccount(a: Account): SaveResult = withContext(Dispatchers.IO) {
        if (dao.accountUseCount(a.id) > 0) return@withContext SaveResult.Error("This account has entries, so it can't be deleted. Archive it instead to hide it.")
        if (dao.allAccounts().count { !it.archived && it.id != a.id } == 0) return@withContext SaveResult.Error("Keep at least one active account.")
        dao.deleteAccount(a); SaveResult.Ok(a.id)
    }

    suspend fun txn(id: Long): Txn? = withContext(Dispatchers.IO) { dao.txn(id) }
    suspend fun loan(id: Long): Loan? = withContext(Dispatchers.IO) { dao.loan(id) }

    // Categories
    suspend fun addCategory(name: String, kind: CategoryKind, iconKey: String, color: Long): SaveResult = withContext(Dispatchers.IO) {
        val n = name.trim()
        if (n.isEmpty()) return@withContext SaveResult.Error("Enter a name.")
        val existing = dao.allCategories()
        if (existing.any { it.kind == kind && it.name.equals(n, ignoreCase = true) }) return@withContext SaveResult.Error("A category with this name already exists.")
        SaveResult.Ok(dao.insertCategory(Category(name = n, kind = kind, iconKey = iconKey, colorArgb = color, sortOrder = 100)))
    }

    suspend fun updateCategory(c: Category): SaveResult = withContext(Dispatchers.IO) {
        if (c.name.isBlank()) return@withContext SaveResult.Error("Enter a name.")
        val clash = dao.allCategories().any { it.id != c.id && it.kind == c.kind && it.name.equals(c.name.trim(), ignoreCase = true) }
        if (clash) return@withContext SaveResult.Error("A category with this name already exists.")
        dao.updateCategory(c.copy(name = c.name.trim())); SaveResult.Ok(c.id)
    }

    /** Deletes a category and moves its transactions into that kind's "Other" category. */
    suspend fun deleteCategory(c: Category): SaveResult = withContext(Dispatchers.IO) {
        if (c.isFallback) return@withContext SaveResult.Error("This category is the fallback for its type and can't be deleted.")
        db.withTransaction {
            val fallback = dao.allCategories().firstOrNull { it.kind == c.kind && it.isFallback }
                ?: return@withTransaction SaveResult.Error("No fallback category found.")
            dao.moveCategory(c.id, fallback.id)
            dao.moveRecurringCategory(c.id, fallback.id)
            dao.moveTemplateCategory(c.id, fallback.id)
            dao.deleteBudgetsForCategory(c.id)
            dao.deleteCategory(c)
            SaveResult.Ok(c.id)
        }
    }

    /** Changing the tracking start is only allowed if no entries are dated before it. */
    suspend fun canMoveTrackingStart(newStartEpochDay: Long): Boolean = withContext(Dispatchers.IO) {
        val ms = LocalDate.ofEpochDay(newStartEpochDay).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        dao.allTxns().none { it.timestamp < ms }
    }


    // ---------- Cash can never go below zero ----------

    /** Accounts that can't be overdrawn: physical cash and mobile wallets. Bank accounts may (overdraft). */
    private fun noOverdraft(a: Account) = a.kind == AccountKind.CASH || a.kind == AccountKind.WALLET

    private suspend fun cashBalances(): Map<Long, Pair<Account, Long>> {
        val accs = dao.allAccounts().filter(::noOverdraft)
        if (accs.isEmpty()) return emptyMap()
        val txns = dao.allTxns()
        return accs.associate { it.id to (it to LedgerMath.accountBalance(it, txns)) }
    }

    /**
     * Runs [block] in one database transaction and rolls it back if it would leave a Cash or wallet account
     * below zero. Changes that don't lower an already-negative balance (e.g. deleting an expense) are allowed.
     */
    private suspend fun <R> cashTx(block: suspend () -> R): R = db.withTransaction {
        val before = cashBalances()
        val result = block()
        for ((id, pair) in cashBalances()) {
            val (acc, after) = pair
            val was = before[id]?.second ?: acc.openingMinor
            if (after < 0 && after < was) {
                val cur = acc.currency?.let { com.lenzorium.expenses.domain.Currencies.find(it) } ?: settings.current.currency
                throw CashNegativeException(
                    "Not enough money in ${acc.name}. It has ${Money.format(was.coerceAtLeast(0), cur)}, so this would leave it at ${Money.format(after, cur)}, " +
                        "and ${acc.name} can't go below zero. If the money came from another account, choose that one; " +
                        "if you took cash out of the bank first, record that as a transfer from Bank to ${acc.name}. " +
                        "If the money is already with someone for safekeeping, choose \"Already with them\" instead."
                )
            }
        }
        result
    }

    // ---------- Money given for safekeeping ----------

    private suspend fun audit(txnId: Long?, personId: Long?, action: String, details: String) {
        dao.insertAudit(AuditEntry(txnId = txnId, personId = personId, action = action, details = details, at = System.currentTimeMillis()))
    }

    private suspend fun describeSafe(t: Txn): String {
        val who = t.personId?.let { dao.holder(it)?.name } ?: "?"
        val acc = t.accountId?.let { dao.account(it)?.name } ?: "?"
        val date = java.time.Instant.ofEpochMilli(t.timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
        return if (t.type == TxnType.SAFE_GIVEN && t.accountId == null) "Recorded ${fmt(t.amountMinor)} already with $who on $date" + (t.party.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        else if (t.type == TxnType.SAFE_GIVEN) "Gave ${fmt(t.amountMinor)} to $who from $acc on $date" + (t.party.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        else "Received ${fmt(t.amountMinor)} back from $who into $acc on $date"
    }

    private suspend fun diffSafe(a: Txn, b: Txn): String {
        val parts = mutableListOf<String>()
        if (a.amountMinor != b.amountMinor) parts += "amount ${fmt(a.amountMinor)} → ${fmt(b.amountMinor)}"
        val zone = ZoneId.systemDefault()
        fun d(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        if (d(a.timestamp) != d(b.timestamp)) parts += "date ${d(a.timestamp)} → ${d(b.timestamp)}"
        if (a.accountId != b.accountId) parts += "account ${a.accountId?.let { dao.account(it)?.name } ?: "already with them"} → ${b.accountId?.let { dao.account(it)?.name } ?: "already with them"}"
        if (a.personId != b.personId) parts += "person ${a.personId?.let { dao.holder(it)?.name }} → ${b.personId?.let { dao.holder(it)?.name }}"
        if (a.party != b.party) parts += "purpose \"${a.party}\" → \"${b.party}\""
        if (a.dueEpochDay != b.dueEpochDay) parts += "expected return ${a.dueEpochDay?.let(LocalDate::ofEpochDay) ?: "none"} → ${b.dueEpochDay?.let(LocalDate::ofEpochDay) ?: "none"}"
        if (a.notes != b.notes) parts += "notes changed"
        if (a.receiptFile != b.receiptFile) parts += if (b.receiptFile == null) "attachment removed" else "attachment changed"
        return if (parts.isEmpty()) "No changes" else "Edited: " + parts.joinToString("; ")
    }

    suspend fun holderById(id: Long): Holder? = withContext(Dispatchers.IO) { dao.holder(id) }

    /** Adds or updates a person. Names must be unique (ignoring case). */
    suspend fun saveHolder(h: Holder): SaveResult = withContext(Dispatchers.IO) {
        val name = h.name.trim().replace(Regex("\\s+"), " ")
        if (name.isEmpty()) return@withContext SaveResult.Error("Enter the person's name.")
        val phone = h.phone.trim()
        if (phone.isNotEmpty() && phone.count { it.isDigit() } < 7) return@withContext SaveResult.Error("That contact number looks too short.")
        if (dao.allHolders().any { it.id != h.id && it.name.equals(name, ignoreCase = true) })
            return@withContext SaveResult.Error("\"$name\" is already in your list. Choose them instead, or use a different name.")
        val fixed = h.copy(name = name, phone = phone, notes = h.notes.trim())
        db.withTransaction {
            if (fixed.id == 0L) SaveResult.Ok(dao.insertHolder(fixed))
            else {
                val old = dao.holder(fixed.id) ?: return@withTransaction SaveResult.Error("This person no longer exists.")
                dao.updateHolder(fixed.copy(createdAt = old.createdAt))
                if (old.name != fixed.name || old.phone != fixed.phone)
                    audit(null, fixed.id, "PERSON_EDITED", "Details changed: " + listOfNotNull(
                        if (old.name != fixed.name) "name ${old.name} → ${fixed.name}" else null,
                        if (old.phone != fixed.phone) "phone ${old.phone.ifBlank { "none" }} → ${fixed.phone.ifBlank { "none" }}" else null,
                    ).joinToString("; "))
                SaveResult.Ok(fixed.id)
            }
        }
    }

    /** Removes a person who has no entries (delete their entries first). */
    suspend fun deleteHolder(id: Long): SaveResult = withContext(Dispatchers.IO) {
        db.withTransaction {
            val h = dao.holder(id) ?: return@withTransaction SaveResult.Ok(id)
            if (dao.txnsForPerson(id).isNotEmpty()) return@withTransaction SaveResult.Error("${h.name} still has entries. Delete those first, or keep the person for your records.")
            dao.deleteHolder(id)
            audit(null, id, "PERSON_DELETED", "Removed ${h.name}")
            SaveResult.Ok(id)
        }
    }

    /**
     * Saves money given for safekeeping or received back. Moves money out of / into the chosen account,
     * never counts as an expense or income, and never lets recoveries exceed what was given.
     */
    suspend fun saveSafe(txn: Txn, oldReceiptToDelete: String? = null): SaveResult = withContext(Dispatchers.IO) {
        if (!txn.type.isSafekeeping) return@withContext SaveResult.Error("Not a safekeeping entry.")
        val pid = txn.personId ?: return@withContext SaveResult.Error("Choose the person.")
        if (txn.amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        checkDate(txn.timestamp)?.let { return@withContext SaveResult.Error(it) }
        try {
            cashTx {
                dao.holder(pid) ?: return@cashTx SaveResult.Error("That person no longer exists.")
                val old = if (txn.id != 0L) dao.txn(txn.id) ?: return@cashTx SaveResult.Error("This entry no longer exists.") else null
                val alreadyWithThem = txn.type == TxnType.SAFE_GIVEN && txn.accountId == null
                if (!alreadyWithThem && (old == null || old.accountId != txn.accountId))
                    checkAccount(txn.accountId, if (txn.type == TxnType.SAFE_GIVEN) "where the money came from" else "where the money was received", ledgerOnly = true)
                        ?.let { return@cashTx SaveResult.Error(it) }
                if (txn.type == TxnType.SAFE_GIVEN && txn.dueEpochDay != null) {
                    val day = java.time.Instant.ofEpochMilli(txn.timestamp).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
                    if (txn.dueEpochDay < day) return@cashTx SaveResult.Error("The expected return date is before the date given.")
                }
                val related = (dao.txnsForPerson(pid) + (old?.personId?.takeIf { it != pid }?.let { dao.txnsForPerson(it) } ?: emptyList())).distinctBy { it.id }
                SafeMath.check(related, old, txn, ::fmt)?.let { return@cashTx SaveResult.Error(it) }
                val clean = txn.copy(party = txn.party.trim(), notes = txn.notes.trim(), categoryId = null, loanId = null, toAccountId = null, toAmountMinor = null,
                    dueEpochDay = if (txn.type == TxnType.SAFE_GIVEN) txn.dueEpochDay else null)
                val id = if (old == null) {
                    val existing = dao.txnByRequest(clean.requestId)
                    existing?.id ?: dao.insertTxn(clean).also { audit(it, pid, "CREATED", describeSafe(clean)) }
                } else {
                    dao.updateTxn(clean)
                    audit(clean.id, pid, "EDITED", diffSafe(old, clean))
                    clean.id
                }
                SaveResult.Ok(id)
            }.also { if (it is SaveResult.Ok) oldReceiptToDelete?.let { f -> receiptFile(f).delete() } }
        } catch (e: CashNegativeException) {
            SaveResult.Error(e.message ?: "Not enough cash.")
        } catch (e: Exception) {
            SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}")
        }
    }

    // ---------- Starting over ----------

    /**
     * Deletes every entry, loan, receipt photo and goal saving, keeping accounts (with their opening
     * balances), categories, budgets, bills, shortcuts, goals and all settings. Bills restart from today.
     */
    suspend fun clearEntries() = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.clearTxns(); dao.clearLoans(); dao.clearGoalEntries(); dao.clearAudit()
            val today = LocalDate.now().toEpochDay()
            dao.allRecurring().filter { it.active && it.nextDueEpochDay < today }.forEach { r ->
                dao.updateRecurring(r.copy(nextDueEpochDay = PlanMath.nextAfter(r, today - 1) ?: r.nextDueEpochDay))
            }
        }
        File(context.filesDir, "receipts").deleteRecursively()
    }

    /** Deletes all data and settings on this phone. The app returns to the welcome screen. */
    suspend fun resetAll() = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.clearTxns(); dao.clearLoans(); dao.clearGoalEntries(); dao.clearGoals()
            dao.clearBudgets(); dao.clearRecurring(); dao.clearTemplates()
            dao.clearCategories(); dao.clearAccounts(); dao.clearHolders(); dao.clearAudit()
        }
        File(context.filesDir, "receipts").deleteRecursively()
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        settings.resetAll()
    }

    // ---------- Budgets ----------

    suspend fun saveBudget(b: Budget): SaveResult = withContext(Dispatchers.IO) {
        if (b.limitMinor <= 0) return@withContext SaveResult.Error("Enter a monthly limit greater than zero.")
        val all = dao.allBudgets()
        if (all.any { it.id != b.id && it.categoryId == b.categoryId })
            return@withContext SaveResult.Error(if (b.categoryId == null) "You already have an overall budget. Edit it instead." else "This category already has a budget. Edit it instead.")
        if (b.categoryId != null && dao.allCategories().none { it.id == b.categoryId && it.kind == CategoryKind.EXPENSE })
            return@withContext SaveResult.Error("Choose an expense category.")
        if (b.id == 0L) SaveResult.Ok(dao.insertBudget(b)) else { dao.updateBudget(b); SaveResult.Ok(b.id) }
    }

    suspend fun deleteBudget(id: Long) = withContext(Dispatchers.IO) { dao.deleteBudget(id) }

    // ---------- Bills, subscriptions and regular income ----------

    suspend fun saveRecurring(r: Recurring): SaveResult = withContext(Dispatchers.IO) {
        if (r.name.isBlank()) return@withContext SaveResult.Error("Enter a name, e.g. Electricity or Netflix.")
        if (r.amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
        if (r.type != TxnType.EXPENSE && r.type != TxnType.INCOME) return@withContext SaveResult.Error("Choose bill or income.")
        if (r.categoryId == null) return@withContext SaveResult.Error("Choose a category.")
        if (r.intervalCount !in 1..365) return@withContext SaveResult.Error("Repeat every 1 to 365.")
        if (r.endEpochDay != null && r.endEpochDay < r.startEpochDay) return@withContext SaveResult.Error("The end date is before the first due date.")
        checkAccount(r.accountId, "an account", ledgerOnly = true)?.let { return@withContext SaveResult.Error(it) }
        val fixed = r.copy(name = r.name.trim(), party = r.party.trim().ifEmpty { r.name.trim() })
        if (fixed.id == 0L) SaveResult.Ok(dao.insertRecurring(fixed.copy(nextDueEpochDay = fixed.startEpochDay)))
        else {
            val old = dao.recurring(fixed.id) ?: return@withContext SaveResult.Error("This item no longer exists.")
            // A changed schedule restarts from the first due date that hasn't been handled yet.
            val scheduleChanged = old.startEpochDay != fixed.startEpochDay || old.frequency != fixed.frequency || old.intervalCount != fixed.intervalCount
            val next = if (scheduleChanged) {
                val handledUpTo = old.nextDueEpochDay - 1
                if (fixed.startEpochDay > handledUpTo) fixed.startEpochDay else PlanMath.nextAfter(fixed, handledUpTo) ?: fixed.startEpochDay
            } else old.nextDueEpochDay
            dao.updateRecurring(fixed.copy(nextDueEpochDay = next, createdAt = old.createdAt)); SaveResult.Ok(fixed.id)
        }
    }

    suspend fun deleteRecurring(id: Long) = withContext(Dispatchers.IO) { dao.deleteRecurring(id) }

    /**
     * Records the due payment as a normal expense/income entry and moves the item to its next date, in one
     * database transaction. The entry's request id is tied to the due date, so a repeated tap never doubles it.
     */
    suspend fun markRecurringPaid(id: Long, dueEpochDay: Long, amountMinor: Long, accountId: Long?, paidAt: Long): SaveResult =
        withContext(Dispatchers.IO) {
            val r = dao.recurring(id) ?: return@withContext SaveResult.Error("This item no longer exists.")
            if (amountMinor <= 0) return@withContext SaveResult.Error("Enter an amount greater than zero.")
            checkDate(paidAt)?.let { return@withContext SaveResult.Error(it) }
            checkAccount(accountId, "an account", ledgerOnly = true)?.let { return@withContext SaveResult.Error(it) }
            try {
                cashTx {
                    val req = "rec-$id-$dueEpochDay"
                    val existing = dao.txnByRequest(req)
                    val txnId = existing?.id ?: dao.insertTxn(
                        Txn(
                            type = r.type, amountMinor = amountMinor, categoryId = r.categoryId, timestamp = paidAt,
                            party = r.party.ifBlank { r.name }, notes = r.name, accountId = accountId,
                            recurringId = r.id, requestId = req, createdAt = System.currentTimeMillis(),
                        )
                    )
                    if (r.nextDueEpochDay == dueEpochDay) advance(r)
                    SaveResult.Ok(txnId)
                }
            } catch (e: CashNegativeException) {
                SaveResult.Error(e.message ?: "Not enough cash.")
            } catch (e: Exception) {
                SaveResult.Error("Couldn't save: ${e.message ?: "unknown error"}")
            }
        }

    /** Skips the current due date without recording anything. */
    suspend fun skipRecurring(id: Long): SaveResult = withContext(Dispatchers.IO) {
        db.withTransaction {
            val r = dao.recurring(id) ?: return@withTransaction SaveResult.Error("This item no longer exists.")
            advance(r); SaveResult.Ok(id)
        }
    }

    private suspend fun advance(r: Recurring) {
        val next = PlanMath.nextAfter(r, r.nextDueEpochDay)
        dao.updateRecurring(if (next == null) r.copy(active = false) else r.copy(nextDueEpochDay = next))
    }

    suspend fun recurringItem(id: Long): Recurring? = withContext(Dispatchers.IO) { dao.recurring(id) }

    // ---------- Quick-add templates ----------

    suspend fun saveTemplate(t: Template): SaveResult = withContext(Dispatchers.IO) {
        if (t.name.isBlank()) return@withContext SaveResult.Error("Enter a name for the shortcut.")
        if (t.amountMinor < 0) return@withContext SaveResult.Error("The amount can't be negative.")
        if (t.type != TxnType.EXPENSE && t.type != TxnType.INCOME) return@withContext SaveResult.Error("Shortcuts are for expenses or income.")
        val all = dao.allTemplates()
        if (all.any { it.id != t.id && it.name.equals(t.name.trim(), ignoreCase = true) }) return@withContext SaveResult.Error("A shortcut with this name already exists.")
        val fixed = t.copy(name = t.name.trim(), party = t.party.trim())
        if (fixed.id == 0L) SaveResult.Ok(dao.insertTemplate(fixed.copy(sortOrder = (all.maxOfOrNull { it.sortOrder } ?: 0) + 1)))
        else { dao.updateTemplate(fixed); SaveResult.Ok(fixed.id) }
    }

    suspend fun deleteTemplate(id: Long) = withContext(Dispatchers.IO) { dao.deleteTemplate(id) }
    suspend fun template(id: Long): Template? = withContext(Dispatchers.IO) { dao.template(id) }

    // ---------- Savings goals (earmarks only: no balance changes) ----------

    suspend fun saveGoal(g: Goal): SaveResult = withContext(Dispatchers.IO) {
        if (g.name.isBlank()) return@withContext SaveResult.Error("Enter a name for the goal.")
        if (g.targetMinor <= 0) return@withContext SaveResult.Error("Enter a target greater than zero.")
        val fixed = g.copy(name = g.name.trim())
        if (fixed.id == 0L) SaveResult.Ok(dao.insertGoal(fixed)) else { dao.updateGoal(fixed); SaveResult.Ok(fixed.id) }
    }

    suspend fun deleteGoal(id: Long) = withContext(Dispatchers.IO) {
        db.withTransaction { dao.deleteGoalEntries(id); dao.deleteGoal(id) }
    }

    /** Sets money aside (positive) or takes it back (negative). The goal's total can't drop below zero. */
    suspend fun addGoalEntry(goalId: Long, amountMinor: Long, note: String): SaveResult = withContext(Dispatchers.IO) {
        if (amountMinor == 0L) return@withContext SaveResult.Error("Enter an amount.")
        db.withTransaction {
            dao.goal(goalId) ?: return@withTransaction SaveResult.Error("This goal no longer exists.")
            val saved = dao.allGoalEntries().filter { it.goalId == goalId }.sumOf { it.amountMinor }
            if (saved + amountMinor < 0) return@withTransaction SaveResult.Error("You can take back at most ${fmt(saved)}.")
            SaveResult.Ok(dao.insertGoalEntry(GoalEntry(goalId = goalId, amountMinor = amountMinor, epochDay = LocalDate.now().toEpochDay(), note = note.trim(), createdAt = System.currentTimeMillis())))
        }
    }

    suspend fun deleteGoalEntry(id: Long) = withContext(Dispatchers.IO) { dao.deleteGoalEntry(id) }
}

object DefaultAccounts {
    val all: List<Account> = listOf(
        Account(id = AppDatabase.CASH_ID, name = "Cash", kind = AccountKind.CASH, sortOrder = 1),
        Account(id = AppDatabase.BANK_ID, name = "Bank", kind = AccountKind.BANK, sortOrder = 2),
    )
}

object DefaultCategories {
    // ARGB colours as Long to keep Room/backup simple.
    val all: List<Category> = listOf(
        Category(name = "Food", kind = CategoryKind.EXPENSE, iconKey = "food", colorArgb = 0xFFE4572EL, sortOrder = 1),
        Category(name = "Groceries", kind = CategoryKind.EXPENSE, iconKey = "groceries", colorArgb = 0xFF2E9E5BL, sortOrder = 2),
        Category(name = "Transport", kind = CategoryKind.EXPENSE, iconKey = "transport", colorArgb = 0xFF2D7DD2L, sortOrder = 3),
        Category(name = "Shopping", kind = CategoryKind.EXPENSE, iconKey = "shopping", colorArgb = 0xFFD64FA1L, sortOrder = 4),
        Category(name = "Bills", kind = CategoryKind.EXPENSE, iconKey = "bills", colorArgb = 0xFFF2A007L, sortOrder = 5),
        Category(name = "Rent", kind = CategoryKind.EXPENSE, iconKey = "rent", colorArgb = 0xFF7353BAL, sortOrder = 6),
        Category(name = "Health", kind = CategoryKind.EXPENSE, iconKey = "health", colorArgb = 0xFFD7263DL, sortOrder = 7),
        Category(name = "Education", kind = CategoryKind.EXPENSE, iconKey = "education", colorArgb = 0xFF1B998BL, sortOrder = 8),
        Category(name = "Entertainment", kind = CategoryKind.EXPENSE, iconKey = "entertainment", colorArgb = 0xFFFF7F11L, sortOrder = 9),
        Category(name = "Other", kind = CategoryKind.EXPENSE, iconKey = "other", colorArgb = 0xFF6C757DL, isFallback = true, sortOrder = 99),
        Category(name = "Salary", kind = CategoryKind.INCOME, iconKey = "salary", colorArgb = 0xFF0B6E4FL, sortOrder = 1),
        Category(name = "Business", kind = CategoryKind.INCOME, iconKey = "business", colorArgb = 0xFF2D7DD2L, sortOrder = 2),
        Category(name = "Freelance", kind = CategoryKind.INCOME, iconKey = "freelance", colorArgb = 0xFF7353BAL, sortOrder = 3),
        Category(name = "Gift", kind = CategoryKind.INCOME, iconKey = "gift", colorArgb = 0xFFD64FA1L, sortOrder = 4),
        Category(name = "Other Income", kind = CategoryKind.INCOME, iconKey = "other_income", colorArgb = 0xFF6C757DL, isFallback = true, sortOrder = 99),
    )
}
