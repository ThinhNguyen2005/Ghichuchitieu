import com.notepay.domain.analytics.*
import com.notepay.domain.model.*
import com.notepay.domain.money.Money
import com.notepay.feature.home.HomeUiState
import kotlinx.collections.immutable.toImmutableList
import androidx.compose.ui.geometry.Offset
import java.lang.management.ManagementFactory
import com.sun.management.ThreadMXBean
import kotlin.time.Instant

@Volatile private var escaped: Any? = null
@Volatile private var drawChecksum = 0f
private const val calls = 100_000
private val thread = Thread.currentThread().id
private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

private fun sample(operation: (Int) -> Unit): Long {
    val start = bean.getThreadAllocatedBytes(thread)
    repeat(calls) { operation(it) }
    return bean.getThreadAllocatedBytes(thread) - start
}
private fun compare(name: String, before: (Int) -> Unit, after: (Int) -> Unit) {
    repeat(3) { sample(before); sample(after) }
    val b = mutableListOf<Long>()
    val a = mutableListOf<Long>()
    repeat(5) { round ->
        if (round % 2 == 0) { b.add(sample(before)); a.add(sample(after)) }
        else { a.add(sample(after)); b.add(sample(before)) }
    }
    fun values(values: List<Long>) = values.joinToString(",") { "${it.toDouble()/calls}" }
    println("$name before B/op=[${values(b)}], after B/op=[${values(a)}], median=${b.sorted()[2].toDouble()/calls}->${a.sorted()[2].toDouble()/calls}")
}
fun main() {
    check(bean.isThreadAllocatedMemorySupported)
    bean.isThreadAllocatedMemoryEnabled = true
    val now = Instant.parse("2026-12-30T00:00:00Z")
    for (count in listOf(100, 1_000, 10_000)) {
        val transactions = List(count) { index ->
            val id = index + 1L
            Transaction(id, Money(1_000_000L + id*100), TransactionType.EXPENSE, Category.FOOD, "Benchmark transaction $id", now, 1L, createdAt=now)
        }
        val total = transactions.sumOf { it.amount.amountInCents }
        check(total == count*1_000_000L+100L*count*(count+1L)/2L)
        val pool = HomeSmartTipGenerator.generatePool(
            SmartTipInput(transactions,listOf(SmartTipWalletSnapshot("Benchmark Wallet",Money(10_000_000_000L-total),null)),1,0,20817),
        )
        val cached = pool.toImmutableList()
        val state = HomeUiState()
        for (offset in 0..pool.size*2) {
            val selected = HomeSmartTipGenerator.selectTip(pool,20817,offset).second
            val previous = state.copy(smartTips=pool.toImmutableList(),activeSmartTipIndex=selected)
            val candidate = state.copy(smartTips=cached,activeSmartTipIndex=selected)
            check(previous == candidate && previous.activeSmartTip == candidate.activeSmartTip)
            check(candidate.smartTips === cached)
        }
        compare("tip #91 projected n=$count pool=${pool.size}",
            before={ i -> escaped=state.copy(smartTips=pool.toImmutableList(),activeSmartTipIndex=i % pool.size) },
            after={ i -> escaped=state.copy(smartTips=cached,activeSmartTipIndex=i % pool.size) }
        )
    }
    val left = listOf(Offset(14f,1f),Offset(24f,5f))
    val right = listOf(Offset(320f,1f),Offset(310f,5f))
    val centers = left + right
    compare("overlay four anchors JVM combine/iteration",
        before={ (left+right).forEach { drawChecksum+=it.x+it.y } },
        after={ centers.forEach { drawChecksum+=it.x+it.y } }
    )
}
