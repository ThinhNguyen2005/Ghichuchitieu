import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future

fun main() = runBlocking {
    check(Futures.immediateFuture("completed").await() == "completed")
    check(future { 123 }.await() == 123)
    val pending = SettableFuture.create<String>()
    val waiting = async(start = CoroutineStart.UNDISPATCHED) { pending.await() }
    pending.set("deferred")
    check(waiting.await() == "deferred")
    val cancelTarget = SettableFuture.create<String>()
    val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { cancelTarget.await() }
    cancelled.cancelAndJoin()
    check(cancelTarget.isCancelled)
    println("4/4 actual coroutines-guava bridge checks passed against ${Futures::class.java.protectionDomain.codeSource.location}")
}
