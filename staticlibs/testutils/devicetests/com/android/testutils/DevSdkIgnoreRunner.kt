/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.testutils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.internal.runner.junit4.AndroidJUnit4ClassRunner
import com.android.net.module.util.LinkPropertiesUtils.CompareOrUpdateResult
import com.android.testutils.DevSdkIgnoreRule.IgnoreAfter
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import java.lang.reflect.Modifier
import org.junit.Rule
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.Runner
import org.junit.runner.manipulation.Filter
import org.junit.runner.manipulation.Filterable
import org.junit.runner.manipulation.NoTestsRemainException
import org.junit.runner.manipulation.Sortable
import org.junit.runner.manipulation.Sorter
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunNotifier
import org.junit.runners.Parameterized
import org.junit.runners.model.TestClass
import org.mockito.Mockito

/**
 * A runner that can skip tests based on the development SDK as defined in [DevSdkIgnoreRule].
 *
 * Generally [DevSdkIgnoreRule] should be used for that purpose (using rules is preferable over
 * replacing the test runner), however JUnit runners inspect all methods in the test class before
 * processing test rules. This may cause issues if the test methods are referencing classes that do
 * not exist on the SDK of the device the test is run on.
 *
 * This runner inspects [IgnoreAfter] and [IgnoreUpTo] annotations on the test class, and will skip
 * the whole class if they do not match the development SDK as defined in [DevSdkIgnoreRule].
 * Otherwise, it will delegate to [AndroidJUnit4] to run the test as usual.
 *
 * This class automatically uses the Parameterized runner as its base runner when needed, so the
 * @Parameterized.Parameters annotation and its friends can be used in tests using this runner.
 *
 * Example usage:
 *
 *     @RunWith(DevSdkIgnoreRunner::class)
 *     @IgnoreUpTo(Build.VERSION_CODES.S)
 *     class MyTestClass { ... }
 */
class DevSdkIgnoreRunner(private val klass: Class<*>) : Runner(), Filterable, Sortable {
    private val leakMonitorDesc = Description.createTestDescription(klass, "ThreadLeakMonitor")
    private val shouldThreadLeakFailTest = klass.isAnnotationPresent(MonitorThreadLeak::class.java)
    private val restoreDefaultNetworkDesc =
            Description.createTestDescription(klass, "RestoreDefaultNetwork")
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val restoreDefaultNetwork =
            klass.isAnnotationPresent(RestoreDefaultNetwork::class.java) &&
            !ctx.applicationInfo.isInstantApp()

    // Inference correctly infers Runner & Filterable & Sortable for |baseRunner|, but the
    // Java bytecode doesn't have a way to express this. Give this type a name by wrapping it.
    private class RunnerWrapper<T>(private val wrapped: T) :
            Runner(), Filterable by wrapped, Sortable by wrapped
            where T : Runner, T : Filterable, T : Sortable {
        override fun getDescription(): Description = wrapped.description
        override fun run(notifier: RunNotifier?) = wrapped.run(notifier)
    }

    // Annotation for test classes to indicate the test runner should monitor thread leak.
    // TODO(b/307693729): Remove this annotation and monitor thread leak by default.
    annotation class MonitorThreadLeak

    // Annotation for test classes to indicate the test runner should verify the default network is
    // restored after each test.
    annotation class RestoreDefaultNetwork

    // Ensure that the test class has a DevSdkIgnoreRule even if the class did not declare one.
    // Without this, if a test class uses DevSdkIgnoreRunner but forgets to declare a rule,
    // @IgnoreUpTo and @IgnoreAfter will not skip the tests, which is confusing and error prone.
    // Filter the test using the rule instead of removing them in filter(), because the rule
    // causes a clear assumption failure, whereas the filter just silently skips the tests, and
    // potentially causes the whole module to fail if all tests were skipped.
    private class DevSdkIgnoreClassRunner(klass: Class<*>) : AndroidJUnit4ClassRunner(klass) {
        override fun getTestRules(target: Any?): List<TestRule> {
            val rules = super.getTestRules(target)
            if (rules.any { it is DevSdkIgnoreRule }) return rules
            return rules + DevSdkIgnoreRule()
        }
    }

    private val baseRunner: RunnerWrapper<*>? = klass.let {
        val ignoreAfter = it.getAnnotation(IgnoreAfter::class.java)
        val ignoreUpTo = it.getAnnotation(IgnoreUpTo::class.java)

        if (!isDevSdkInRange(ignoreUpTo, ignoreAfter)) {
            null
        } else if (it.hasParameterizedMethod()) {
            // Making @IgnoreUpTo / @IgnoreAfter just work for parameterized tests that don't
            // instantate the rule requires substantial code duplication due to the way that the
            // Parameterized runner constructs its sub-runners. Instead of attempting to make the
            // annotations work, ask the developer to add the rule.
            if (it.hasMethodIgnoreAnnotation() && !it.hasDevSdkIgnoreRule()) {
                throw IllegalStateException(
                    "Test class ${klass.name} has method-level @IgnoreAfter/@IgnoreUpTo with " +
                    "@Parameterized.Parameters, but does not instantiate DevSdkIgnoreRule. " +
                    "Please add: @Rule public final DevSdkIgnoreRule ignoreRule = new DevSdkIgnoreRule();"
                )
            }
            // Parameterized throws if there is no static method annotated with @Parameters, which
            // isn't too useful. Use it if there are, otherwise use its base AndroidJUnit4 runner.
            RunnerWrapper(Parameterized(klass))
        } else {
            RunnerWrapper(DevSdkIgnoreClassRunner(klass))
        }
    }

    private fun <T> Class<T>.hasParameterizedMethod(): Boolean = methods.any {
        Modifier.isStatic(it.modifiers) &&
                it.isAnnotationPresent(Parameterized.Parameters::class.java) }

    private fun <T> Class<T>.hasDevSdkIgnoreRule(): Boolean {
        val testClass = TestClass(this)
        return testClass.getAnnotatedFields(Rule::class.java).any {
            DevSdkIgnoreRule::class.java.isAssignableFrom(it.type)
        } || testClass.getAnnotatedMethods(Rule::class.java).any {
            DevSdkIgnoreRule::class.java.isAssignableFrom(it.returnType)
        }
    }

    private fun <T> Class<T>.hasMethodIgnoreAnnotation(): Boolean {
        val testClass = TestClass(this)
        return testClass.getAnnotatedMethods(IgnoreAfter::class.java).isNotEmpty() ||
                testClass.getAnnotatedMethods(IgnoreUpTo::class.java).isNotEmpty()
    }

    private fun checkThreadLeak(
            notifier: RunNotifier,
            threadCountsBeforeTest: Map<String, Int>
    ) {
        notifier.fireTestStarted(leakMonitorDesc)
        val threadCountsAfterTest = getAllThreadNameCounts()
        // TODO : move CompareOrUpdateResult to its own util instead of LinkProperties.
        val threadsDiff = CompareOrUpdateResult(
                threadCountsBeforeTest.entries,
                threadCountsAfterTest.entries
        ) { it.key }
        // Ignore removed threads, which typically are generated by previous tests.
        // Because this is in the threadsDiff.updated member, for sure there is a
        // corresponding key in threadCountsBeforeTest.
        val increasedThreads = threadsDiff.updated
                .filter { threadCountsBeforeTest[it.key]!! < it.value }
        if (threadsDiff.added.isNotEmpty() || increasedThreads.isNotEmpty()) {
            notifier.fireTestFailure(Failure(
                    leakMonitorDesc,
                    IllegalStateException("Unexpected thread changes: $threadsDiff")
            ))
        }
        notifier.fireTestFinished(leakMonitorDesc)
    }

    override fun run(notifier: RunNotifier) {
        if (baseRunner == null) {
            // Report a single, skipped placeholder test for this class, as the class is expected to
            // report results when run. In practice runners that apply the Filterable implementation
            // would see a NoTestsRemainException and not call the run method.
            notifier.fireTestIgnored(
                    Description.createTestDescription(klass, "skippedClassForDevSdkMismatch")
            )
            return
        }

        val networkRestoreMonitor = if (restoreDefaultNetwork) {
            DefaultNetworkRestoreMonitor(ctx, notifier).apply {
                init(ConnectUtil(ctx))
            }
        } else {
            null
        }
        val threadCountsBeforeTest = if (shouldThreadLeakFailTest) {
            // Dump threads as a baseline to monitor thread leaks.
            getAllThreadNameCounts()
        } else {
            null
        }

        baseRunner.run(notifier)

        if (threadCountsBeforeTest != null) {
            checkThreadLeak(notifier, threadCountsBeforeTest)
        }
        networkRestoreMonitor?.reportResultAndCleanUp(restoreDefaultNetworkDesc)
        // Clears up internal state of all inline mocks.
        // TODO: Call clearInlineMocks() at the end of each test.
        Mockito.framework().clearInlineMocks()
    }

    private fun getAllThreadNameCounts(): Map<String, Int> {
        // Get the counts of threads in the group per name.
        // Filter system thread groups.
        // Also ignore threads with 1 count, this effectively filtered out threads created by the
        // test runner or other system components. e.g. hwuiTask*, queued-work-looper,
        // SurfaceSyncGroupTimer, RenderThread, Time-limited test, etc.
        return Thread.getAllStackTraces().keys
                .filter { it.threadGroup?.name != "system" }
                .groupingBy { it.name }.eachCount()
                .filter { it.value != 1 }
    }

    override fun getDescription(): Description {
        if (baseRunner == null) {
            return Description.createSuiteDescription(klass)
        }

        return baseRunner.description.also {
            if (shouldThreadLeakFailTest) {
                it.addChild(leakMonitorDesc)
            }
            if (restoreDefaultNetwork) {
                it.addChild(restoreDefaultNetworkDesc)
            }
        }
    }

    /**
     * Get the test count before applying the [Filterable] implementation.
     */
    override fun testCount(): Int {
        // When ignoring the tests, a skipped placeholder test is reported, so test count is 1.
        if (baseRunner == null) return 1

        var testCount = baseRunner.testCount()
        if (shouldThreadLeakFailTest) {
            testCount += 1
        }
        if (restoreDefaultNetwork) {
            testCount += 1
        }
        return testCount
    }

    @Throws(NoTestsRemainException::class)
    override fun filter(filter: Filter?) {
        baseRunner?.filter(filter) ?: throw NoTestsRemainException()
    }

    override fun sort(sorter: Sorter?) {
        baseRunner?.sort(sorter)
    }
}
