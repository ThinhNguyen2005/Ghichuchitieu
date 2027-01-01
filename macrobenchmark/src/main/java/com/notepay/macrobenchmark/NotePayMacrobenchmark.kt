package com.notepay.macrobenchmark

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MemoryUsageMetric
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class NotePayMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val device = UiDevice.getInstance(instrumentation)
    private val targetPackage = requireNotNull(args.getString("notepay.targetPackage")).also {
        require(it in setOf("com.notepay.benchmark", "com.notepay.full.benchmark"))
    }
    private val count = (args.getString("notepay.fixtureCount") ?: "100").toInt().also {
        require(it in setOf(100, 1_000, 10_000))
    }
    private val date = LocalDate.parse(args.getString("notepay.fixtureDate") ?: LocalDate.now().toString()).also {
        require(it == LocalDate.now())
    }
    private val preset = (args.getString("notepay.fixturePreset") ?: "warm_silk").also {
        require(it in setOf("warm_silk", "minimal_canvas"))
    }
    private val iterations = (args.getString("notepay.iterations") ?: "30").toInt().also {
        require(it in 1..60)
    }
    private val readySelector = By.res("notepay_benchmark_home_ready")

    @Test
    fun fixtureEntryRejectsOrdinaryCaller() {
        val context = instrumentation.context
        val component = ComponentName(targetPackage, "com.notepay.benchmark.BenchmarkFixtureActivity")
        @Suppress("DEPRECATION")
        val info = context.packageManager.getActivityInfo(component, 0)
        assertEquals("android.permission.DUMP", info.permission)
        assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission("android.permission.DUMP"))
        assertThrows(SecurityException::class.java) {
            context.startActivity(Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        // Shell access and complete fixture materialization are proven by seed's actual UI endpoint.
        seed()
    }

    @Test
    fun coldStartup() = startup(StartupMode.COLD)

    @Test
    fun warmStartup() = startup(StartupMode.WARM)

    private fun startup(mode: StartupMode) {
        seed()
        benchmarkRule.measureRepeated(
            packageName = targetPackage,
            metrics = listOf(StartupTimingMetric()),
            compilationMode = CompilationMode.None(),
            startupMode = mode,
            iterations = iterations,
            setupBlock = { pressHome() },
        ) {
            launchHome()
            awaitHomeReady()
        }
    }

    @Test
    fun scrollHome() {
        seed()
        benchmarkRule.measureRepeated(
            packageName = targetPackage,
            metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Max)),
            compilationMode = CompilationMode.None(),
            iterations = iterations,
            setupBlock = { resetToHome() },
        ) {
            scrollTo(By.text("Recent transactions"))
            swipeUp()
            swipeDown()
            awaitObject(By.text("Recent transactions"))
        }
    }

    @Test
    fun openTransactionDetails() {
        seed()
        benchmarkRule.measureRepeated(
            packageName = targetPackage,
            metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Max)),
            compilationMode = CompilationMode.None(),
            iterations = iterations,
            setupBlock = {
                resetToHome()
                scrollTo(By.text("Benchmark latest"))
            },
        ) {
            awaitObject(By.text("Benchmark latest")).click()
            awaitObject(By.text("Transaction details"))
            awaitObject(By.text("Benchmark latest"))
        }
    }

    @Test
    fun openBillSplit() {
        seed()
        benchmarkRule.measureRepeated(
            packageName = targetPackage,
            metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Max)),
            compilationMode = CompilationMode.None(),
            iterations = iterations,
            setupBlock = {
                resetToHome()
                scrollTo(By.text("Bill split"))
            },
        ) {
            awaitObject(By.text("Bill split")).click()
            awaitObject(By.text("Benchmark debtor"))
        }
    }

    // Compare the actual VietQR dialog under global system motion settings, not an
    // isolated particle toggle. Restoring the original system setting is mandatory.
    @Test
    fun vietQrGlobalMotionEnabled() = vietQrMotion("1")

    @Test
    fun vietQrGlobalMotionReduced() = vietQrMotion("0")

    private fun vietQrMotion(scale: String) {
        val oldScale = device.executeShellCommand("settings get global animator_duration_scale").trim()
        require(oldScale == "null" || oldScale.matches(Regex("[0-9]+(\\.[0-9]+)?")))
        try {
            device.executeShellCommand("settings put global animator_duration_scale $scale")
            check(device.executeShellCommand("settings get global animator_duration_scale").trim().toFloat() == scale.toFloat())
            seed()
            benchmarkRule.measureRepeated(
                packageName = targetPackage,
                metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Max)),
                compilationMode = CompilationMode.None(),
                iterations = iterations,
                setupBlock = {
                    resetToHome()
                    scrollTo(By.text("Bill split")).click()
                    awaitObject(By.text("Benchmark debtor")).click()
                    scrollTo(By.text("Configure VietQR"))
                },
            ) {
                awaitObject(By.text("Configure VietQR")).click()
                awaitObject(By.text("Choose a receiving bank"))
                swipeUp()
                swipeDown()
                awaitObject(By.desc("Close VietQR configuration")).click()
                awaitObject(By.text("Configure VietQR"))
            }
        } finally {
            if (oldScale == "null") {
                device.executeShellCommand("settings delete global animator_duration_scale")
            } else {
                device.executeShellCommand("settings put global animator_duration_scale $oldScale")
            }
            check(device.executeShellCommand("settings get global animator_duration_scale").trim() == oldScale)
        }
    }

    private fun seed() {
        // All parameters are validated above; only the isolated benchmark target is ever stopped.
        device.executeShellCommand("am force-stop $targetPackage")
        val result = device.executeShellCommand(
            "am start -W -n $targetPackage/com.notepay.benchmark.BenchmarkFixtureActivity " +
                "--ei fixture_count $count --es fixture_date $date --es fixture_preset $preset",
        )
        check(!result.contains("Error") && !result.contains("Exception")) { "Fixture launch failed: $result" }
        val marker = "BENCHMARK_READY:$count:$date:$preset"
        check(device.wait(Until.hasObject(By.text(marker)), 120_000L)) { "Synthetic fixture did not finish" }
        device.executeShellCommand("am force-stop $targetPackage")
    }

    private fun MacrobenchmarkScope.resetToHome() {
        // Frame journey setup occurs outside the measured block.
        device.executeShellCommand("am force-stop $targetPackage")
        launchHome()
        awaitHomeReady()
    }

    private fun MacrobenchmarkScope.launchHome() {
        startActivityAndWait(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(targetPackage, "com.notepay.MainActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
    }

    private fun awaitHomeReady() {
        check(device.wait(Until.hasObject(readySelector), 15_000L)) {
            // Only known synthetic/UI markers, never a raw hierarchy or account details.
            val wallet = device.hasObject(By.textContains("Benchmark Wallet"))
            val englishHome = device.hasObject(By.text("Home"))
            val vietnameseHome = device.hasObject(By.text("Trang chủ"))
            val signIn = device.hasObject(By.textContains("Sign in")) ||
                device.hasObject(By.textContains("Đăng nhập"))
            "Home fixture readiness missing: targetForeground=${device.currentPackageName == targetPackage}, " +
                "walletVisible=$wallet, englishHome=$englishHome, vietnameseHome=$vietnameseHome, signIn=$signIn"
        }
    }

    private fun awaitObject(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 15_000L)) {
            "Expected UI element not reached: $selector"
        }

    private fun scrollTo(selector: BySelector): UiObject2 {
        repeat(10) {
            device.findObject(selector)?.let { return it }
            swipeUp()
        }
        return awaitObject(selector)
    }

    private fun swipeUp() {
        val x = device.displayWidth / 2
        check(device.swipe(x, device.displayHeight * 72 / 100, x, device.displayHeight * 30 / 100, 24))
    }

    private fun swipeDown() {
        val x = device.displayWidth / 2
        check(device.swipe(x, device.displayHeight * 30 / 100, x, device.displayHeight * 72 / 100, 24))
    }
}
