package com.lenzorium.expenses.domain

import com.lenzorium.expenses.data.Holder
import com.lenzorium.expenses.data.Txn
import com.lenzorium.expenses.data.TxnType

/** One person's safekeeping position. Remaining = total given − total recovered. */
data class HolderSummary(
    val holder: Holder,
    val given: Long,
    val returned: Long,
    /** Part of [given] that was income received by them for us. */
    val receivedForUs: Long = 0L,
    /** Spent on our behalf out of the money they keep (recorded as expenses "paid by" them). */
    val spent: Long = 0L,
    val entries: List<Txn>,
    /** Earliest expected return date among the money still outstanding, if any was set. */
    val expectedBy: Long?,
    val lastActivity: Long,
) {
    val remaining: Long get() = given - returned - spent
    val settled: Boolean get() = remaining <= 0 && given > 0
    /** Share of what was given that has come back or been spent. */
    val fraction: Float get() = if (given <= 0) 0f else ((returned + spent).toFloat() / given).coerceIn(0f, 1f)
    fun overdue(today: Long): Boolean = remaining > 0 && expectedBy != null && expectedBy < today
}

data class SafeTotals(val given: Long, val returned: Long, val peopleHolding: Int, val spent: Long = 0L) {
    val outstanding: Long get() = given - returned - spent
}

/** Money given for safekeeping: pure Kotlin rules, unit-tested. */
object SafeMath {
    /** Everything placed with this person for us: money given to keep, plus income they received on our behalf. */
    fun given(txns: List<Txn>, personId: Long): Long = txns.sumOf { if (it.personId == personId && (it.type == TxnType.SAFE_GIVEN || it.type == TxnType.INCOME)) it.amountMinor else 0L }
    /** Income that went straight to this person for us (e.g. salary paid to Sana). */
    fun receivedForUs(txns: List<Txn>, personId: Long): Long = txns.sumOf { if (it.type == TxnType.INCOME && it.personId == personId) it.amountMinor else 0L }
    fun returned(txns: List<Txn>, personId: Long): Long = txns.sumOf { if (it.type == TxnType.SAFE_RETURNED && it.personId == personId) it.amountMinor else 0L }
    /** Expenses paid out of the money this person keeps for us. */
    fun spent(txns: List<Txn>, personId: Long): Long = txns.sumOf { if (it.type == TxnType.EXPENSE && it.personId == personId) it.amountMinor else 0L }
    /** Returned plus spent: everything that has come out of what they hold. */
    fun used(txns: List<Txn>, personId: Long): Long = returned(txns, personId) + spent(txns, personId)
    fun remaining(txns: List<Txn>, personId: Long): Long = given(txns, personId) - used(txns, personId)

    /** Entries that belong to someone's safekeeping history. */
    fun isHolderEntry(t: Txn): Boolean = t.personId != null && (t.type.isSafekeeping || t.type == TxnType.EXPENSE || t.type == TxnType.INCOME)

    fun summaries(holders: List<Holder>, txns: List<Txn>): List<HolderSummary> {
        val byPerson = txns.filter(::isHolderEntry).groupBy { it.personId!! }
        return holders.map { h ->
            val list = (byPerson[h.id] ?: emptyList()).sortedWith(compareByDescending<Txn> { it.timestamp }.thenByDescending { it.id })
            val g = list.sumOf { if (it.type == TxnType.SAFE_GIVEN || it.type == TxnType.INCOME) it.amountMinor else 0L }
            val r = list.sumOf { if (it.type == TxnType.SAFE_RETURNED) it.amountMinor else 0L }
            val sp = list.sumOf { if (it.type == TxnType.EXPENSE) it.amountMinor else 0L }
            val expected = if (g > r + sp) list.filter { it.type == TxnType.SAFE_GIVEN }.mapNotNull { it.dueEpochDay }.minOrNull() else null
            HolderSummary(h, g, r, list.sumOf { if (it.type == TxnType.INCOME) it.amountMinor else 0L }, sp, list, expected, list.maxOfOrNull { it.timestamp } ?: h.createdAt)
        }
    }

    fun totals(summaries: List<HolderSummary>): SafeTotals =
        SafeTotals(summaries.sumOf { it.given }, summaries.sumOf { it.returned }, summaries.count { it.remaining > 0 }, summaries.sumOf { it.spent })

    /**
     * Checks a change against the rule "recoveries never exceed what was given".
     * [all] is every entry; [old] is the entry being replaced (null when adding) and [new] the new version
     * (null when deleting). Returns an error message or null when allowed.
     */
    fun check(all: List<Txn>, old: Txn?, new: Txn?, fmt: (Long) -> String): String? {
        val affected = setOfNotNull(old?.personId, new?.personId)
        val after = all.filter { it.id != old?.id } + listOfNotNull(new)
        for (p in affected) {
            val g = given(after, p); val r = used(after, p)
            if (r > g) {
                val before = all.filter { it.id != old?.id }
                val left = given(before, p) - used(before, p)
                return when {
                    new == null -> "Can't delete this: ${fmt(r)} has already been received back or spent from it, which would be more than the ${fmt(g)} left given. Delete or reduce those entries first."
                    new.type == TxnType.SAFE_RETURNED -> "That's more than is outstanding. At most ${fmt(left.coerceAtLeast(0))} can be received back."
                    new.type == TxnType.EXPENSE -> "Only ${fmt(left.coerceAtLeast(0))} of your money is with this person, so they can't pay more than that."
                    else -> "The total given can't be less than the ${fmt(r)} already received back or spent."
                }
            }
        }
        return null
    }
}
