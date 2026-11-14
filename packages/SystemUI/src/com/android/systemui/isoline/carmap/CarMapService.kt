/*
 * Copyright (C) 2026 The Isoline Project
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

package com.android.systemui.isoline.carmap

import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import android.view.WindowManager
import android.window.WindowContainerTransaction
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.shared.system.TaskStackChangeListener
import com.android.systemui.shared.system.TaskStackChangeListeners
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.taskview.TaskView
import com.android.wm.shell.taskview.TaskViewBase
import com.android.wm.shell.taskview.TaskViewFactory
import com.android.wm.shell.taskview.TaskViewTransitions
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.isoline.carmode.ICarMapClient
import org.isoline.carmode.ICarMapService
import org.isoline.carmode.ICarMapSession

/**
 * Car mode map: a remote TaskView for the car screen app (org.isoline.carmode).
 *
 * The car screen owns a SurfaceView and sends its SurfaceControl and bounds; SystemUI
 * owns the navigator's task through the shell's TaskView stack (ShellTaskOrganizer +
 * TaskViewTransitions). The TaskView from [TaskViewFactory] is never attached to a
 * window here: only its [com.android.wm.shell.taskview.TaskViewTaskController] is used,
 * like RemoteCarTaskViewServerImpl in CarSystemUI.
 *
 * Built from an earlier TaskView experiment. One session at a time; bound with
 * org.isoline.permission.CAR_MAP.
 */
class CarMapService
@Inject
constructor(
    private val taskViewFactory: Optional<TaskViewFactory>,
    @Main private val mainExecutor: Executor,
) : Service() {

    private var session: Session? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val host =
        object : ICarMapService.Stub() {
            override fun create(
                client: ICarMapClient,
                hostActivity: ComponentName,
            ): ICarMapSession? =
                onMainSync(CREATE_TIMEOUT_MS) {
                    // A create() queued while the service was being destroyed would make a
                    // session that nothing releases any more.
                    if (destroyed) return@onMainSync null
                    // The same client re-creating its session must not get a late
                    // onSessionReleased for the old one after the new one exists.
                    session?.release(
                        "replaced by a new client",
                        notifyClient = session?.isClient(client) != true,
                    )
                    val s = Session(client, hostActivity)
                    session = s.takeIf { it.create() }
                    session?.binder
                }
        }

    /**
     * Runs block on the main thread and waits for its result. If the main thread has not
     * started it within timeoutMs, it is cancelled (never runs) and null is returned; once
     * started, it is waited for, so a caller never gets "timeout" while its side effects
     * (a session, a veil) still happen later.
     */
    private fun <T> onMainSync(timeoutMs: Long, block: () -> T?): T? {
        val out = java.util.concurrent.atomic.AtomicReference<T?>(null)
        val done = CountDownLatch(1)
        // 0 queued, 1 running, 2 cancelled.
        val state = java.util.concurrent.atomic.AtomicInteger(0)
        onMain {
            if (!state.compareAndSet(0, 1)) return@onMain
            try {
                out.set(block())
            } finally {
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            if (state.compareAndSet(0, 2)) return null
            done.await()
        }
        return out.get()
    }

    override fun onBind(intent: Intent): IBinder = host

    // The last client unbound without releasing (its activity was destroyed while the
    // process lives on, so no binder death either): nothing else would ever release
    // the session, its TaskView and its task stack listener.
    // Main thread only.
    private var destroyed = false

    override fun onDestroy() {
        destroyed = true
        session?.release("service destroyed")
        session = null
        super.onDestroy()
    }

    private fun onMain(block: () -> Unit) = mainExecutor.execute(block)

    /**
     * One client's session. Threading: all session state is confined to the SystemUI main
     * thread. TaskViewBase callbacks arrive on the shell thread on a [Gen] and are posted to
     * main before they touch the session; the few fields read on both threads are @Volatile
     * and say so. The controller's own task state (TaskView.taskInfo) is only read on the
     * shell thread; main keeps its own copy ([task]).
     */
    private inner class Session(
        private val client: ICarMapClient,
        private val hostActivity: ComponentName,
    ) : IBinder.DeathRecipient {

        // Current TaskView generation; null while a new one is being created.
        private var gen: Gen? = null
        val taskView: TaskView? get() = gen?.tv
        private var genSeq = 0
        // Main thread copy of the embedded task, from the current generation's callbacks.
        private var task: RunningTaskInfo? = null
        // Slot bounds on screen. Read on the shell thread (getCurrentBoundsOnScreen,
        // bounds reconciliation).
        @Volatile private var bounds = Rect()
        // Client surface; null while the car screen is not on screen. Read on the shell
        // thread by bounds reconciliation.
        @Volatile private var surface: SurfaceControl? = null
        private val pending = ArrayList<(TaskView) -> Unit>()
        // Read by Gen callbacks on the shell thread.
        @Volatile private var released = false
        // Veil or fade layer over the task while it is being resized. Read and replaced on
        // both threads (the fade loops run on the shell thread).
        @Volatile private var veil: Veil? = null
        // Task bounds from the last onTaskInfoChanged (written on the shell thread).
        // TaskViewTaskController.getTaskInfo() is not refreshed by onTaskInfoChanged, so it
        // can be stale after a resize.
        @Volatile private var taskBounds = Rect()
        // Car screen background, used to cover the task (the client sends it with each fade).
        private var coverColor = DEFAULT_COVER_COLOR
        // Launch waiting for the previous task to vanish and the TaskView to be replaced.
        private var startAfterRemoval: (() -> Unit)? = null
        // Sequence of startActivity requests: an asynchronous step of an older request
        // (the loose-task lookup) is dropped when a newer one came in.
        // Read on the shell thread by removeTask's decision.
        @Volatile private var startSeq = 0

        /**
         * The binder the client drives this session with. Every call is checked against
         * the current session on the main thread: a stale client (its session released or
         * replaced) cannot touch the session of another one.
         */
        val binder: ICarMapSession.Stub =
            object : ICarMapSession.Stub() {
                private fun live(block: Session.() -> Unit) = onMain {
                    val s = this@Session
                    if (session === s && !s.released) s.block()
                }

                // The handle is released when the call is rejected (stale session).
                override fun notifySurfaceCreated(surface: SurfaceControl, bounds: Rect) =
                    onMain {
                        val s = this@Session
                        if (session === s && !s.released) {
                            s.surfaceCreated(surface, bounds)
                        } else {
                            surface.release()
                        }
                    }

                override fun setWindowBounds(bounds: Rect) = live { setBounds(bounds) }

                override fun notifySurfaceDestroyed() = live { surfaceDestroyed() }

                override fun fadeForResize(newBounds: Rect, color: Int, fadeInMs: Int) =
                    live { fadeForResize(newBounds, color, fadeInMs) }

                override fun startActivity(
                    packageName: String,
                    launchBounds: Rect?,
                    multipleTask: Boolean,
                ) = live { startNavigator(packageName, launchBounds, multipleTask) }

                override fun reorderTask(onTop: Boolean) = live { reorder(onTop) }

                override fun setTaskVisibility(visible: Boolean) = live { setVisible(visible) }

                override fun removeTask() = live { removeTask() }

                override fun release() = live {
                    release("client request")
                    if (session === this) session = null
                }

                // Session state is main-thread confined: read it there.
                override fun dump(): String =
                    onMainSync(DUMP_TIMEOUT_MS) { this@Session.toString() } ?: "timeout"
            }

        // False when the client died before the session was set up.
        fun create(): Boolean {
            try {
                client.asBinder().linkToDeath(this, 0)
            } catch (e: android.os.RemoteException) {
                Log.w(TAG, "client died before the session was created")
                released = true
                return false
            }
            TaskStackChangeListeners.getInstance().registerTaskStackListener(taskStackListener)
            newTaskView()
            return true
        }

        /**
         * External launches of the embedded app. A launcher icon, notification or deep link
         * that targets the existing task brings it to front, but the task is drawn inside
         * the host's SurfaceView: with the host stopped it stays invisible ("nothing
         * happened"). Bring the host up instead (it raises the task in
         * onResume) and ask it to expand the map. Called on the main thread.
         */
        private val taskStackListener =
            object : TaskStackChangeListener {
                override fun onActivityRestartAttempt(
                    task: RunningTaskInfo,
                    homeTaskVisible: Boolean,
                    clearedTask: Boolean,
                    wasVisible: Boolean,
                ) {
                    onExternalLaunch(task.taskId, "restart attempt, wasVisible=$wasVisible")
                }

                override fun onTaskMovedToFront(taskInfo: RunningTaskInfo) {
                    if (released) return
                    // Our own moves (reorder in the host's onResume, a start, an adoption)
                    // are expected and consumed here, not taken for external launches.
                    val own = consumeExpectedMove(taskInfo)
                    maybeAdoptEscapedTask(taskInfo)
                    maybeAdoptSlotAppTask(taskInfo)
                    maybeLowerSupersededEscape(taskInfo)
                    // After the escape check: it compares with the ids seen before.
                    maxSeenTaskId = maxOf(maxSeenTaskId, taskInfo.taskId)
                    // A launcher icon that is a trampoline (Settings' .Settings alias starts the
                    // homepage) is a regular start in the existing task, not a restart attempt:
                    // only "moved to front" reports it.
                    if (!own) onExternalLaunch(taskInfo.taskId, "moved to front")
                }
            }

        /**
         * Moved-to-front events we cause ourselves, keyed by task id; [LAUNCH_TASK] stands for
         * the task of a launch that has not appeared yet (matched by package). Each one is
         * consumed by the matching onTaskMovedToFront. The expiry is only a fallback for a
         * move that never reports: raising a task that already is on top (a `reorder:on`
         * command while the map is above the car screen) produces no event, and without an
         * expiry that expectation would swallow a later genuine launch.
         */
        private val expectedMoves = HashMap<Int, Long>()
        private var expectedLaunchPackage: String? = null

        private fun expectMove(taskId: Int) {
            expectedMoves[taskId] = SystemClock.uptimeMillis() + SELF_MOVE_EXPIRY_MS
        }

        private fun consumeExpectedMove(info: RunningTaskInfo): Boolean {
            val now = SystemClock.uptimeMillis()
            expectedMoves.entries.removeIf { it.value < now }
            if (expectedMoves.remove(info.taskId) != null) return true
            if (expectedMoves.containsKey(LAUNCH_TASK) && packageOf(info) == expectedLaunchPackage) {
                expectedMoves.remove(LAUNCH_TASK)
                return true
            }
            return false
        }

        private var lastExternalLaunch = 0L

        private fun onExternalLaunch(taskId: Int, why: String) {
            val embedded = task?.taskId ?: return
            if (released || taskId != embedded) return
            val now = SystemClock.uptimeMillis()
            // Both callbacks can report the same launch.
            if (now - lastExternalLaunch < EXTERNAL_DEDUP_MS) return
            lastExternalLaunch = now
            val hostVisible = surface != null
            Log.i(TAG, "external launch of task $taskId ($why, hostVisible=$hostVisible)")
            if (!hostVisible) startHost()
            call { onExternalLaunch(taskId) }
        }

        // True while the current TaskView has not been used for a launch yet. A TaskView whose
        // launch "was not found" (trampoline finished inside the launch transition) is left
        // with mTaskNotFound set and would remove an adopted task right away (4.12), so
        // adoption only goes into a fresh one.
        private var taskViewFresh = false

        // Package just started in the TaskView and until when a new task of it is adopted.
        private var adoptPackage: String? = null
        private var adoptUntil = 0L

        // App the client put into the slot (last start). Its task belongs in the TaskView
        // even after the embedded task is gone (swiped away in recents, killed).
        private var slotPackage: String? = null
        // Task being moved into the TaskView; a start meanwhile would launch a second copy.
        // Cleared when the task appears in the TaskView or the adoption fails.
        private var adoptingTask = -1
        // Package of adoptingTask.
        private var adoptingPackage: String? = null

        // Per package: overlapping launches of different apps each keep their window. Read
        // on the shell thread too.
        private val superseded = java.util.concurrent.ConcurrentHashMap<String, Superseded>()
        // Highest task id this session has seen (task stack listener, TaskView). Main thread.
        private var maxSeenTaskId = 0

        // Main thread: the adoption window of the current launch ends without adoption.
        private fun supersedeLaunch() {
            val pkg = adoptPackage ?: return
            val now = SystemClock.uptimeMillis()
            if (now < adoptUntil) superseded[pkg] = Superseded(adoptUntil, now, maxSeenTaskId)
        }

        private fun liveSuperseded(pkg: String): Superseded? {
            val s = superseded[pkg] ?: return null
            if (SystemClock.uptimeMillis() <= s.until) return s
            superseded.remove(pkg, s)
            return null
        }

        /**
         * A superseded trampoline's escaped task would sit fullscreen over the car screen.
         * It is sent behind the car screen, not removed: WM gives no link from an escaped
         * task to the launch that caused it, so "package + time window" may also match a
         * task the user opened on purpose — moving that one back loses nothing (it stays
         * in recents), deleting it would. Only when the car screen is on screen at the
         * moment the task comes to front, and checked again on the shell thread right
         * before the move.
         */
        private fun maybeLowerSupersededEscape(info: RunningTaskInfo) {
            if (released) return
            val pkg = packageOf(info) ?: return
            val entry = liveSuperseded(pkg) ?: return
            // A task that existed when the launch was superseded is not its escape.
            if (info.taskId <= entry.minTaskId) return
            // The escape covering the car screen destroys its surface, and the task stack
            // listener can report the move to front only after that (tested): a surface that
            // went away just now, after the launch was superseded, counts as on screen. A
            // task opened on purpose would have to be a new task of the same app, opened
            // within this second and within the superseded launch's 5 s; moving it behind
            // the car screen loses nothing (it stays in recents).
            if (surface == null) {
                val gone = surfaceGoneAt
                if (gone < entry.since || SystemClock.uptimeMillis() - gone > ESCAPE_COVER_MS) {
                    return
                }
            }
            if (!isLooseTaskOf(info, pkg, task?.taskId) || adoptingTask == info.taskId) return
            val g = gen ?: return
            onShell(g.tv) { lowerEscapeOnShell(g, info.taskId, pkg, attempt = 0) }
        }

        // Shell thread. Not the surface again: the escape covering the car screen destroys
        // it. WM reports a new task to the shell organizer only once it has been shown, which
        // can be after the move to front is reported: until then, look again.
        private fun lowerEscapeOnShell(g: Gen, taskId: Int, pkg: String, attempt: Int) {
            val tv = g.tv
            if (released || g.retired) return
            if (liveSuperseded(pkg) == null) return
            val organizer = tv.controller.taskOrganizer
            val now = organizer.getRunningTaskInfo(taskId)
            if (now == null) {
                if (attempt < ESCAPE_LOOKUP_ATTEMPTS) {
                    shellExecutor(tv).executeDelayed(
                        { lowerEscapeOnShell(g, taskId, pkg, attempt + 1) }, ADOPT_RETRY_MS)
                }
                return
            }
            if (!isLooseTaskOf(now, pkg, tv.taskInfo?.taskId)) return
            Log.i(TAG, "escaped task ${now.taskId} of superseded launch ($pkg), " +
                "moving it behind the car screen")
            val wct = WindowContainerTransaction()
            wct.reorder(now.token, false)
            organizer.applyTransaction(wct)
        }

        /**
         * Trampolines ("a new task"): many launcher activities (Files' LauncherActivity,
         * splash screens) start the real activity in a NEW task and finish.
         * The TaskView task vanishes and the app runs fullscreen outside the slot. If, shortly
         * after a start, a task of the same package comes to front outside the TaskView, move
         * it into the TaskView: multi-window, slot bounds, leash under the client surface,
         * TaskView listener — the same steps bubbles use to convert a running task.
         */
        private fun maybeAdoptEscapedTask(info: RunningTaskInfo) {
            val pkg = adoptPackage ?: return
            if (released || SystemClock.uptimeMillis() > adoptUntil) return
            if (packageOf(info) != pkg || info.userId != UserHandle.myUserId()) return
            if (info.windowingMode == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW) return
            if (task?.taskId == info.taskId) return
            if (slotRejection(info, pkg) != null) return
            Log.i(TAG, "escaped task ${info.taskId} of $pkg (mode=${info.windowingMode}), adopting")
            adoptPackage = null
            beginAdoption(info.taskId, pkg, raiseHost = false)
        }

        /**
         * The slot app's task is gone (swiped away in recents while the car screen was in
         * the background) and the user opens the app again from the launcher: it gets a new
         * fullscreen task. With the slot empty, that task is the slot app — move it into the
         * TaskView and bring the car screen up expanded, as for an external launch.
         */
        private fun maybeAdoptSlotAppTask(info: RunningTaskInfo) {
            val pkg = slotPackage ?: return
            if (released || task != null || adoptingTask != -1) return
            // A start of ours is in flight: maybeAdoptEscapedTask handles its tasks.
            if (startAfterRemoval != null || SystemClock.uptimeMillis() < adoptUntil) return
            if (!isLooseTaskOf(info, pkg, embeddedId = null)) return
            // A task that was moved out of the slot (see [eject]) or another app on top.
            if (slotRejection(info, pkg) != null) return
            val now = SystemClock.uptimeMillis()
            if (now - lastExternalLaunch < EXTERNAL_DEDUP_MS) return
            lastExternalLaunch = now
            Log.i(TAG, "slot app $pkg opened outside in task ${info.taskId}, adopting")
            // The car screen comes up once the task is in the TaskView (onGenTaskAppeared),
            // not now: WM reports a task to the shell organizer only after it has been
            // visible, and a car screen raised over a cold-starting app keeps it from ever
            // becoming visible — the task could then never be adopted (tested). If the
            // adoption fails, the app simply stays on screen fullscreen.
            beginAdoption(info.taskId, pkg, raiseHost = true)
        }

        // Task whose adoption should bring the car screen up, expanded (slot app reopened).
        private var raiseHostFor = -1

        /**
         * Moves a running task into the TaskView. Main thread. Waits until the TaskView is
         * fresh and empty (a trampoline's task has vanished and the TaskView was replaced),
         * looks the task up on the shell thread, then hands it over there.
         */
        // Adoption epoch: every step of an adoption (retries, the main-thread decision, the
        // appear timeout) checks it, so a newer adoption or a removeTask() cancels it.
        private var adoptEpoch = 0

        private fun beginAdoption(taskId: Int, pkg: String, raiseHost: Boolean) {
            val epoch = ++adoptEpoch
            adoptingTask = taskId
            adoptingPackage = pkg
            raiseHostFor = if (raiseHost) taskId else -1
            adopt(taskId, attempt = 0, epoch)
        }

        private fun cancelAdoption() {
            adoptEpoch++
            adoptingTask = -1
            adoptingPackage = null
            raiseHostFor = -1
        }

        private fun adopt(taskId: Int, attempt: Int, epoch: Int) {
            if (released || epoch != adoptEpoch) return
            val testDelay = android.os.SystemProperties.getLong(PROP_ADOPT_DELAY, 0L)
            if (attempt == 0 && testDelay > 0) {
                // Test hook: widen the window before the handover (cancellation tests).
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, testDelay)
                return
            }
            if (attempt > ADOPT_ATTEMPTS) {
                Log.w(TAG, "adopt: gave up on task $taskId")
                cancelAdoption()
                runDeferredStart()
                return
            }
            val g = gen
            if (g != null && task == null && !taskViewFresh) {
                // Used but empty (the launch was "not found"): replace it, then adopt.
                Log.i(TAG, "adopt: replacing the used, empty TaskView first")
                gen = null
                retire(g, "used and empty")
                newTaskView()
            }
            val ready = gen
            if (ready == null || task != null || !taskViewFresh) {
                if (attempt % 20 == 0) {
                    Log.i(TAG, "adopt: task $taskId waits for a free TaskView (gen=${ready?.id} " +
                        "task=${task?.taskId} fresh=$taskViewFresh, attempt $attempt)")
                }
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, ADOPT_RETRY_MS)
                return
            }
            val want = adoptingPackage
            onShell(ready.tv) {
                val found = ready.tv.controller.taskOrganizer.initialTasks
                    .firstOrNull { it.first.taskId == taskId }
                val why = found?.let { slotRejection(it.first, want) }
                mainHandler.post {
                    if (why != null) {
                        if (released || epoch != adoptEpoch) return@post
                        Log.w(TAG, "adopt: task $taskId not allowed in the slot ($why)")
                        cancelAdoption()
                        runDeferredStart()
                    } else {
                        adoptFound(ready, taskId, attempt, epoch, found)
                    }
                }
            }
        }

        private fun adoptFound(
            g: Gen,
            taskId: Int,
            attempt: Int,
            epoch: Int,
            found: android.util.Pair<RunningTaskInfo, SurfaceControl>?,
        ) {
            if (released || epoch != adoptEpoch) return
            if (found == null || gen !== g || task != null || !taskViewFresh) {
                if (attempt % 20 == 0) {
                    Log.i(TAG, "adopt: task $taskId not ready (found=${found != null} " +
                        "sameGen=${gen === g} task=${task?.taskId} fresh=$taskViewFresh, " +
                        "attempt $attempt)")
                }
                // Moved to front before the shell got its transition, or the TaskView
                // changed meanwhile: try again shortly.
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, ADOPT_RETRY_MS)
                return
            }
            taskViewFresh = false
            g.launchPending = true
            expectMove(taskId)
            val taskInfo = found.first
            val leash = found.second
            val want = adoptingPackage
            onShell(g.tv) {
                if (g.retired) return@onShell
                // The task can have changed since the lookup (another activity on top, the
                // package replaced): check it again right before the handover.
                val organizer = g.tv.controller.taskOrganizer
                val current = organizer.getRunningTaskInfo(taskId)
                val why = if (current == null) "gone" else slotRejection(current, want)
                if (why != null) {
                    Log.w(TAG, "adopt: task $taskId not allowed in the slot any more ($why)")
                    mainHandler.post {
                        if (released || epoch != adoptEpoch) return@post
                        g.launchPending = false
                        if (gen === g && task == null) taskViewFresh = true
                        cancelAdoption()
                        runDeferredStart()
                    }
                    return@onShell
                }
                val wct = WindowContainerTransaction()
                wct.setWindowingMode(taskInfo.token, WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW)
                // Above the car screen's task: an adopted task can be behind it (the host came
                // up for an external launch and its onResume had nothing to raise yet), and a
                // task under the fullscreen host is not drawn (black slot).
                wct.reorder(taskInfo.token, true)
                // Bounds, leash reparenting, back interception and listener notifications are
                // done by prepareOpenAnimation inside startRootTask.
                transitions(g.tv).startRootTask(g.tv.controller, taskInfo, leash, wct)
                g.tv.controller.taskOrganizer.addListenerForTaskId(g.tv.controller, taskId)
                Log.i(TAG, "adopt: task $taskId handed to the TaskView")
            }
            // Normally cleared when the task appears (onGenTaskAppeared).
            mainHandler.postDelayed({
                if (epoch == adoptEpoch && adoptingTask == taskId) {
                    Log.w(TAG, "adopt: task $taskId did not appear in the TaskView")
                    cancelAdoption()
                    runDeferredStart()
                }
            }, ADOPT_APPEAR_TIMEOUT_MS)
        }

        // A start deferred behind an adoption that failed: nothing will land to be replaced,
        // so run it now (in this TaskView if it is free, else when the next one exists).
        private fun runDeferredStart() {
            val start = startAfterRemoval ?: return
            if (gen == null) return // newTaskView runs it
            startAfterRemoval = null
            start()
        }

        private fun startHost() {
            val intent =
                Intent(Intent.ACTION_MAIN)
                    .setComponent(hostActivity)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_EXPAND, true)
            runCatching { startActivityAsUser(intent, UserHandle.CURRENT) }
                .onFailure { Log.w(TAG, "cannot start host $hostActivity", it) }
        }

        /**
         * A TaskViewTaskController is not reusable after its task vanished: it can be left
         * with mTaskNotFound set and then removes the next task right after it appears. So
         * every launch after a removal gets a fresh TaskView, re-attached to the same surface.
         */
        private fun newTaskView() {
            val factory = taskViewFactory.orElse(null)
            if (factory == null) {
                Log.e(TAG, "No TaskViewFactory in this SystemUI")
                return
            }
            val g = Gen(++genSeq)
            factory.create(windowContext(), mainExecutor) { tv ->
                // Released meanwhile, or a concurrent request already made the current one.
                if (released || gen != null) {
                    tv.release()
                    return@create
                }
                g.tv = tv
                gen = g
                task = null
                taskViewFresh = true
                // Take over the base from the (unattached) TaskView: bounds come from the
                // client's SurfaceView, not from this process.
                tv.controller.setTaskViewBase(g)
                tv.setListener(mainExecutor, g)
                Log.i(TAG, "TaskView ${g.id} created, ${pending.size} pending calls")
                surface?.let { sc ->
                    g.attachSurface(sc)
                    tv.onLocationChanged(Rect(bounds))
                }
                pending.forEach { it(tv) }
                pending.clear()
                startAfterRemoval?.let {
                    startAfterRemoval = null
                    it()
                }
            }
        }

        private fun withTaskView(block: (TaskView) -> Unit) {
            taskView?.let(block) ?: pending.add(block)
        }

        /**
         * Surface and bounds are session state, taken over right away (not queued until a
         * TaskView exists): the received handle is owned from the start and released on
         * every path; newTaskView attaches whatever surface and bounds are current.
         */
        fun surfaceCreated(surface: SurfaceControl, newBounds: Rect) {
            Log.i(TAG, "surfaceCreated bounds=$newBounds")
            bounds = Rect(newBounds)
            // The handle received from the client is ours (parcelled reference): release
            // the previous one; controllers hold their own copies.
            val old = this.surface
            this.surface = surface
            if (old != null && old !== surface) old.release()
            val g = gen ?: return
            val tv = g.tv
            // The host comes back with a different slot size than the task has (it changed
            // its state while hidden: expanded for an external launch, collapsed on Home).
            // Cover the task right away and reveal it once it is resized, instead of showing
            // the old-size frames being reflowed.
            val have = taskBounds
            if (task != null && !have.isEmpty &&
                (have.width() != newBounds.width() || have.height() != newBounds.height())) {
                coverUntilResized(tv, surface, Rect(newBounds))
            }
            g.attachSurface(surface)
            tv.onLocationChanged(Rect(newBounds))
        }

        fun setBounds(newBounds: Rect) {
            Log.i(TAG, "setWindowBounds $newBounds")
            bounds = Rect(newBounds)
            val g = gen ?: return
            g.tv.onLocationChanged(Rect(newBounds))
            // TaskViewTransitions can drop this change if another one is in flight (4.21);
            // check once things settle even if no onTaskInfoChanged follows.
            if (surface != null) onShell(g.tv) { reconcileOnShell(g, attempt = 0) }
        }

        fun surfaceDestroyed() {
            Log.i(TAG, "surfaceDestroyed")
            // The veil's layers are children of the client's surface, which is going away.
            veil?.let { removeVeil(it) }
            gen?.detachSurface()
            surface?.release()
            surface = null
            surfaceGoneAt = SystemClock.uptimeMillis()
        }

        // When the client's surface was last destroyed (see maybeLowerSupersededEscape).
        private var surfaceGoneAt = 0L

        /**
         * Only a navigator may go into the slot: an app with an Android Auto navigation
         * service. The launch intent and its PendingIntent are made here, from the package
         * name alone, so the client cannot start anything else in the TaskView.
         */
        fun startNavigator(pkg: String, launchBounds: Rect?, multipleTask: Boolean) {
            if (!isNavigator(pkg)) {
                Log.w(TAG, "start: $pkg is not a navigator (no Android Auto navigation " +
                    "service), ignored")
                return
            }
            if (packageManager.getLaunchIntentForPackage(pkg) == null) {
                Log.w(TAG, "start: no launch activity in $pkg")
                return
            }
            startActivity(pkg, launchBounds, multipleTask)
        }

        private fun startActivity(pkg: String, launchBounds: Rect?, multipleTask: Boolean) {
            // Numbered before it is queued (TaskView still being created, shell lookup): a
            // newer start or a removeTask() in between makes it stale, and it does nothing.
            val seq = ++startSeq
            withTaskView { tv -> startNow(tv, seq, pkg, launchBounds, multipleTask) }
        }

        private fun startNow(
            tv: TaskView,
            seq: Int,
            pkg: String,
            launchBounds: Rect?,
            multipleTask: Boolean,
        ) {
            val g = gen ?: return
            if (seq != startSeq) {
                Log.i(TAG, "start of $pkg superseded before it ran")
                return
            }
            val current = task
            if (startAfterRemoval != null) {
                // The current task is already being removed for an earlier start: the
                // latest request wins, the removal is not queued again.
                Log.i(TAG, "start: removal in progress, $pkg starts after it")
                startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
                return
            }
            if (current != null) {
                // One TaskView, one task: a start into an occupied TaskView (another app, or
                // the same app with FLAG_ACTIVITY_MULTIPLE_TASK) would make the controller
                // switch to the new task and leave the old one unmanaged. Remove the current
                // task first; the start runs in the fresh TaskView that replaces it.
                Log.i(TAG, "replacing task ${current.taskId} with $pkg")
                startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
                onShell(tv) { if (!g.retired) g.requestRemove() }
                return
            }
            // Before the launch-in-flight check: an adoption handed to Shell also counts as
            // a launch in flight, but a start of the same app must be ignored, not queued.
            if (current == null && adoptingTask != -1) {
                if (pkg == adoptingPackage) {
                    // The app being adopted is the one asked for (a refill racing an
                    // external launch): starting it would make a second copy.
                    Log.i(TAG, "start: task $adoptingTask is being adopted, ignoring the start")
                } else {
                    // Another app: let the adoption land, then replace it.
                    Log.i(TAG, "start: task $adoptingTask is being adopted, $pkg starts after it")
                    startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
                }
                return
            }
            if (current == null && g.launchPending) {
                // A launch is still in flight here. Retiring this TaskView now would lose
                // that launch's task if it is a trampoline (its real task escapes and nobody
                // adopts it). Let it land, then replace it: the latest request starts once
                // the landed task is removed (onGenTaskAppeared), or in a fresh TaskView if
                // Shell gives up on the launch (awaitLaunch).
                Log.i(TAG, "start: launch in flight, $pkg starts after it")
                startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
                onShell(tv) { awaitLaunch(g) }
                return
            }
            if (current == null && !taskViewFresh) {
                // Used but empty TaskView (its launch was "not found"): start in a fresh one.
                Log.i(TAG, "start: replacing the used, empty TaskView first")
                startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
                gen = null
                retire(g, "used and empty")
                newTaskView()
                return
            }
            // The app may already run outside the slot (opened from the launcher while the
            // slot was empty). Starting it would bring that task to front fullscreen first;
            // move it into the TaskView directly instead. A task of it that may not be in the
            // slot (moved out with another app on top, see [eject]) is left alone: the start
            // then makes a new task, or a plain start would bring that one to front.
            onShell(tv) {
                val tasks = tv.controller.taskOrganizer.initialTasks.map { it.first }
                    .filter { isLooseTaskOf(it, pkg, embeddedId = null) }
                val loose = tasks.firstOrNull { slotRejection(it, pkg) == null }
                val blocked = loose == null && tasks.isNotEmpty()
                mainHandler.post {
                    if (released || gen !== g || seq != startSeq) return@post
                    if (task != null || !taskViewFresh || adoptingTask != -1) return@post
                    slotPackage = pkg
                    if (loose != null) {
                        Log.i(TAG, "start: $pkg already runs in task ${loose.taskId}, adopting")
                        beginAdoption(loose.taskId, pkg, raiseHost = false)
                    } else {
                        if (blocked) Log.i(TAG, "start: $pkg runs outside with another app " +
                            "on top, starting a new task")
                        launch(g, seq, pkg, launchBounds, multipleTask || blocked)
                    }
                }
            }
        }

        private fun launch(
            g: Gen,
            seq: Int,
            pkg: String,
            launchBounds: Rect?,
            multipleTask: Boolean,
        ) {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch == null) {
                Log.w(TAG, "start: no launch activity in $pkg")
                return
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (multipleTask) launch.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            // A PendingIntent of its own per launch, one shot: intent flags are not part of
            // PendingIntent identity, so a cached PendingIntent of an earlier launch of the
            // same app (this or an earlier session, still queued) would be returned with that
            // launch's FLAG_ACTIVITY_MULTIPLE_TASK (or its absence). A random identifier is
            // part of the identity (Intent.filterEquals) and nothing else.
            launch.setIdentifier(java.util.UUID.randomUUID().toString())
            if (testLoseLaunch()) {
                // Test hook: a launch that brings no task and that the watch takes as given
                // up on by Shell, as when the task went to another TaskView's launch (an
                // activity that does not exist: the start fails, nothing lands).
                Log.i(TAG, "test: losing the launch of $pkg")
                launch.component = ComponentName(pkg, "$pkg.IsolineCarMapLostLaunch")
                g.testLost = true
            }
            val intent =
                PendingIntent.getActivity(
                    this@CarMapService, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            Log.i(TAG, "startActivity $pkg multi=$multipleTask bounds=$launchBounds")
            slotPackage = pkg
            expectMove(LAUNCH_TASK)
            expectedLaunchPackage = pkg
            supersedeLaunch()
            adoptPackage = pkg
            adoptUntil = SystemClock.uptimeMillis() + ADOPT_WINDOW_MS
            taskViewFresh = false
            // Before the launch is handed to Shell, so that a retirement deciding on the shell
            // thread sees it.
            g.launchPending = true
            val options = ActivityOptions.makeBasic()
            // The pending intent is sent by the shell, not by the client in the foreground.
            options.setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
            )
            g.tv.startActivity(intent, null, options, launchBounds ?: Rect(bounds))
            val adoptDeadline = adoptUntil
            onShell(g.tv) { watchLaunch(g, seq, pkg, launchBounds, multipleTask, adoptDeadline) }
        }

        // Server retries of a lost launch left until a task appears (see watchLaunch).
        private var lostLaunchRetries = LOST_LAUNCH_RETRIES

        /**
         * Shell thread. Follows a launch of this session until its task appears. A launch
         * can get lost: Shell gives up on it (not found) and no task comes — e.g. a
         * single-task navigator whose task was being created by a launch of a released
         * session lands there (that session's retired TaskView removes it), so this one's
         * cookie never matches. Nothing else would start it again until the client's next
         * start, and the slot stays empty. Once the launch's adoption window is over (a
         * trampoline's real task escapes and is adopted instead), it is started again
         * once in a fresh TaskView.
         */
        private fun watchLaunch(
            g: Gen,
            seq: Int,
            pkg: String,
            launchBounds: Rect?,
            multipleTask: Boolean,
            adoptDeadline: Long,
        ) {
            if (g.retired || g.tv.taskInfo != null || !g.launchPending) return
            if (!launchGivenUp(g)) {
                shellExecutor(g.tv).executeDelayed({
                    watchLaunch(g, seq, pkg, launchBounds, multipleTask, adoptDeadline)
                }, releasePollMs())
                return
            }
            // After the adoption window (adoption still runs at its last instant).
            val wait = (adoptDeadline + 1 - SystemClock.uptimeMillis()).coerceAtLeast(0L)
            Log.i(TAG, "TaskView ${g.id}: launch of $pkg not found, deciding in $wait ms")
            mainHandler.postDelayed({
                retryLostLaunch(g, seq, pkg, launchBounds, multipleTask)
            }, wait)
        }

        // Main thread. See watchLaunch.
        private fun retryLostLaunch(
            g: Gen,
            seq: Int,
            pkg: String,
            launchBounds: Rect?,
            multipleTask: Boolean,
        ) {
            // Still this session's current launch (no newer start, no removeTask, no
            // release), still nothing in the slot (launchPending: a task that appeared on the
            // shell thread may not have reached main yet), nothing waiting or being adopted.
            if (!isCurrent(g) || seq != startSeq || !g.launchPending || task != null ||
                startAfterRemoval != null || adoptingTask != -1) {
                Log.i(TAG, "TaskView ${g.id}: lost launch of $pkg not retried (current=" +
                    "${isCurrent(g)} latest=${seq == startSeq} pending=${g.launchPending} " +
                    "task=${task?.taskId} queued=${startAfterRemoval != null} " +
                    "adopting=$adoptingTask)")
                return
            }
            if (lostLaunchRetries <= 0) {
                Log.w(TAG, "TaskView ${g.id}: launch of $pkg lost again, not retrying")
                return
            }
            lostLaunchRetries--
            Log.i(TAG, "TaskView ${g.id}: launch of $pkg lost (not found, no task), " +
                "starting it again in a fresh TaskView")
            // The effective flag of the lost launch (a blocked loose task forced a new one).
            startAfterRemoval = { startActivity(pkg, launchBounds, multipleTask) }
            gen = null
            retire(g, "launch lost")
            newTaskView()
        }

        // TaskViewTransitions.removeTaskView updates its repository and visibility state on
        // the calling thread before it posts the transition: call it on the shell thread.
        /**
         * Removes the embedded task. A launch still in flight is cancelled by retiring the
         * TaskView (its task is removed when it appears); an empty TaskView is left alone.
         * A start waiting for a removal is dropped.
         */
        fun removeTask() {
            // Cancels starts that have not reached Shell yet (queued for the TaskView, shell
            // lookup on its way) and a start waiting for a removal.
            startSeq++
            startAfterRemoval = null
            // And an adoption not handed to Shell yet (one handed over is a launch in
            // flight, cancelled below).
            cancelAdoption()
            // The slot is meant to stay empty: no task of the cancelled start (a trampoline's
            // escape) and no reopened slot app may be adopted into it. An escape of the
            // cancelled start is treated like one of a superseded start: kept behind the car
            // screen. The next start sets all of this again.
            supersedeLaunch()
            adoptPackage = null
            adoptUntil = 0L
            slotPackage = null
            expectedMoves.remove(LAUNCH_TASK)
            expectedLaunchPackage = null
            val g = gen ?: return
            Log.i(TAG, "removeTask")
            // An explicit removal wins over the slot policy: a check still queued must not
            // move the task out instead (the move would drop the queued removal). Marked
            // with this removal's start number; cleared when nothing gets removed.
            val seq = startSeq
            g.removing = seq
            fun done() = mainHandler.post { if (g.removing == seq) g.removing = 0 }
            onShell(g.tv) {
                if (g.retired) return@onShell
                when {
                    // A newer start came in meanwhile: what is in the TaskView now is its
                    // launch, or a task it replaces itself. Leave both to it.
                    seq != startSeq -> done()
                    g.tv.taskInfo != null -> g.requestRemove()
                    g.launchPending -> mainHandler.post {
                        if (!isCurrent(g) || task != null || seq != startSeq) {
                            if (g.removing == seq) g.removing = 0
                            return@post
                        }
                        Log.i(TAG, "removeTask: cancelling the launch in flight")
                        gen = null
                        retire(g, "launch cancelled")
                        newTaskView()
                    }
                    else -> {
                        Log.i(TAG, "removeTask: nothing to remove")
                        done()
                    }
                }
            }
        }

        fun setVisible(visible: Boolean) = withTaskView { tv ->
            Log.i(TAG, "setTaskViewVisible $visible")
            onShell(tv) { transitions(tv).setTaskViewVisible(tv.controller, visible) }
        }

        /** Like CarTaskViewHost.reorderTask / showEmbeddedTask: raise the task over the host. */
        fun reorder(onTop: Boolean) = withTaskView { tv ->
            Log.i(TAG, "reorderTaskViewTask onTop=$onTop")
            if (onTop) task?.let { expectMove(it.taskId) }
            onShell(tv) { transitions(tv).reorderTaskViewTask(tv.controller, onTop) }
        }

        /**
         * Fade-through resize (like the shade's fade instead of a morph). A solid effect layer
         * above the task, inside the client's SurfaceView (it follows the SurfaceView size):
         * fades in, hides the resize and the app's relaunch/redraw, fades out once the task
         * has the new bounds and no TaskView transition is pending.
         */
        private fun coverUntilResized(tv: TaskView, parent: SurfaceControl, want: Rect) {
            veil?.let { removeVeil(it) }
            val v = Veil(newFadeLayer(parent, coverColor, alpha = 1f)).startFrom(1f)
            veil = v
            Log.i(TAG, "cover: task ${taskBounds.width()}x${taskBounds.height()} -> " +
                "${want.width()}x${want.height()}")
            val shown = SystemClock.uptimeMillis()
            onShell(tv) { checkVeil(tv, v, shown, want, minMs = FADE_HOLD_MIN_MS) }
        }

        private fun newFadeLayer(parent: SurfaceControl, color: Int, alpha: Float): SurfaceControl {
            val layer =
                SurfaceControl.Builder()
                    .setName("CarMap fade")
                    .setEffectLayer()
                    .setParent(parent)
                    .setCallsite("CarMapService.newFadeLayer")
                    .build()
            SurfaceControl.Transaction()
                .setLayer(layer, Int.MAX_VALUE)
                .setColor(
                    layer,
                    floatArrayOf(
                        android.graphics.Color.red(color) / 255f,
                        android.graphics.Color.green(color) / 255f,
                        android.graphics.Color.blue(color) / 255f,
                    ),
                )
                .setAlpha(layer, alpha)
                .show(layer)
                .apply()
            return layer
        }

        fun fadeForResize(newBounds: Rect, color: Int, fadeInMs: Int) {
            coverColor = color
            val tv = taskView ?: return
            val parent = surface ?: return
            if (newBounds.isEmpty) return
            // A fade still on screen (quick expand/collapse) is continued from its current
            // alpha instead of being replaced, so the map does not flash in between.
            val current = veil
            if (current != null && current.takeOver()) {
                val v = Veil(current.root).startFrom(current.alpha)
                veil = v
                val start = SystemClock.uptimeMillis()
                Log.i(TAG, "fade: continue from alpha ${v.alpha}, target " +
                    "${newBounds.width()}x${newBounds.height()}")
                onShell(tv) { fadeIn(tv, v, start, fadeInMs.toLong(), Rect(newBounds)) }
                return
            }
            current?.let { removeVeil(it) }
            val v = Veil(newFadeLayer(parent, color, alpha = 0f)).startFrom(0f)
            veil = v
            val start = SystemClock.uptimeMillis()
            Log.i(TAG, "fade: in ${fadeInMs}ms, target ${newBounds.width()}x${newBounds.height()}")
            onShell(tv) { fadeIn(tv, v, start, fadeInMs.toLong(), Rect(newBounds)) }
        }

        private fun fadeIn(tv: TaskView, v: Veil, start: Long, duration: Long, want: Rect) {
            if (veil !== v || !v.isLive) return
            val f = ((SystemClock.uptimeMillis() - start).toFloat() / duration).coerceIn(0f, 1f)
            // Accelerate: the map goes dark softly at first, then quickly.
            v.alpha = v.startAlpha + (1f - v.startAlpha) * f * f
            SurfaceControl.Transaction().setAlpha(v.root, v.alpha).apply()
            if (f < 1f) {
                shellExecutor(tv).executeDelayed({ fadeIn(tv, v, start, duration, want) }, 16)
            } else {
                checkVeil(tv, v, SystemClock.uptimeMillis(), want, minMs = FADE_HOLD_MIN_MS)
            }
        }

        // Shell thread: wait for the resize transition to finish, then fade the veil out.
        private fun checkVeil(
            tv: TaskView,
            sc: Veil,
            shown: Long,
            want: Rect,
            minMs: Long = FADE_HOLD_MIN_MS,
        ) {
            if (veil !== sc || !sc.isLive) return
            val have = taskBounds
            val elapsed = SystemClock.uptimeMillis() - shown
            val resized = have.width() == want.width() &&
                have.height() == want.height() && !transitions(tv).hasPending()
            if ((resized && elapsed >= minMs) || elapsed >= VEIL_MAX_MS) {
                Log.i(TAG, "veil: fading after ${elapsed}ms (resized=$resized)")
                fadeOut(tv, sc, SystemClock.uptimeMillis())
            } else {
                shellExecutor(tv).executeDelayed({ checkVeil(tv, sc, shown, want, minMs) }, 16)
            }
        }

        // Shell thread, ~60 Hz: decelerated alpha down to zero.
        private fun fadeOut(tv: TaskView, sc: Veil, start: Long) {
            if (veil !== sc || !sc.isLive) return
            val f = ((SystemClock.uptimeMillis() - start).toFloat() / VEIL_FADE_OUT_MS)
                .coerceIn(0f, 1f)
            if (f >= 1f) {
                removeVeil(sc)
                return
            }
            val alpha = (1f - f) * (1f - f)
            sc.alpha = alpha
            SurfaceControl.Transaction().setAlpha(sc.root, alpha).apply()
            shellExecutor(tv).executeDelayed({ fadeOut(tv, sc, start) }, 16)
        }

        // Any thread. Removes the layers and releases the handles, once.
        private fun removeVeil(sc: Veil) {
            if (veil === sc) veil = null
            sc.remove()
        }

        private fun shellExecutor(tv: TaskView) =
            tv.controller.taskOrganizer.executor as ShellExecutor

        // TaskViewTransitions must be driven on the shell main thread, which is not the
        // SystemUI main thread (Transitions.startTransition asserts it).
        private fun onShell(tv: TaskView, block: () -> Unit) =
            tv.controller.taskOrganizer.executor.execute(block)

        // TaskView has no public accessor for its TaskViewController (TaskViewTransitions).
        private fun transitions(tv: TaskView): TaskViewTransitions {
            val field = TaskView::class.java.getDeclaredField("mTaskViewController")
            field.isAccessible = true
            return field.get(tv) as TaskViewTransitions
        }

        /**
         * Takes a TaskView generation out of service (session release, a used and empty
         * TaskView being replaced). Main thread. The controller is not released while it can
         * still get a task: releasing unregisters it, and a launch that is still in flight
         * would then appear as an ordinary task outside any TaskView, without any callback
         * to clean it up (tested: 5.7). So, deciding on the shell thread where the
         * controller's state lives:
         *  - it has a task: remove it; the controller is released when the task vanished;
         *  - a launch is in flight and Shell has not marked it "not found": check again
         *    later — the task is removed when it appears (Gen.onTaskAppeared);
         *  - otherwise nothing can come any more: release the controller.
         */
        private fun retire(g: Gen, why: String) {
            if (g.retired) return
            g.retired = true
            Log.i(TAG, "TaskView ${g.id} retired: $why")
            onShell(g.tv) { decideRelease(g) }
        }

        // Shell thread.
        private fun decideRelease(g: Gen) {
            val tv = g.tv
            when {
                tv.taskInfo != null -> {
                    // onTaskVanished releases the controller.
                    g.requestRemove()
                    return
                }
                g.launchPending && !launchGivenUp(g) -> {
                    if (!g.waitLogged) {
                        g.waitLogged = true
                        Log.i(TAG, "TaskView ${g.id}: launch in flight, removing its task " +
                            "when it appears")
                    }
                    shellExecutor(tv).executeDelayed({ decideRelease(g) }, releasePollMs())
                }
                else -> mainHandler.post { g.releaseController() }
            }
        }

        // Shell thread. TaskViewTransitions marks a launch whose task never showed up (a
        // trampoline that finished inside the launch transition) with setTaskNotFound.
        // Shell thread. Shell gave up on g's launch (or the test hook says so).
        private fun launchGivenUp(g: Gen): Boolean = g.testLost || taskNotFound(g.tv)

        private fun taskNotFound(tv: TaskView): Boolean =
            runCatching {
                val f = tv.controller.javaClass.getDeclaredField("mTaskNotFound")
                f.isAccessible = true
                f.getBoolean(tv.controller)
            }.getOrDefault(false)

        /** Ends the session; its TaskView is retired (see [retire]). Main thread. */
        fun isClient(other: ICarMapClient) = client.asBinder() == other.asBinder()

        fun release(reason: String, notifyClient: Boolean = true) {
            if (released) return
            Log.i(TAG, "release: $reason")
            // Terminal, unlike a routine TaskView replacement: tell the client before the
            // session stops talking to it.
            if (notifyClient) runCatching { client.onSessionReleased() }
            released = true
            TaskStackChangeListeners.getInstance().unregisterTaskStackListener(taskStackListener)
            runCatching { client.asBinder().unlinkToDeath(this, 0) }
            pending.clear()
            startAfterRemoval = null
            veil?.let { removeVeil(it) }
            val g = gen
            gen = null
            task = null
            if (g != null) retire(g, "session released")
            surface?.release()
            surface = null
        }

        override fun binderDied() = onMain {
            release("client died")
            if (session === this) session = null
        }

        private fun call(block: ICarMapClient.() -> Unit) {
            // A released session is gone for the client.
            if (released) return
            runCatching { client.block() }.onFailure { Log.w(TAG, "client call failed", it) }
        }

        // ---- Callbacks of a generation, on the main thread. Stale ones are dropped. ----

        private fun isCurrent(g: Gen) = !released && gen === g

        private fun onGenTaskAppeared(g: Gen, info: RunningTaskInfo) {
            if (!isCurrent(g)) return
            task = info
            lostLaunchRetries = LOST_LAUNCH_RETRIES
            maxSeenTaskId = maxOf(maxSeenTaskId, info.taskId)
            if (adoptingTask == info.taskId) adoptingTask = -1
            checkedPackages = null
            // A task being replaced is removed below anyway.
            if (startAfterRemoval == null && enforceSlotPolicy(g, info)) {
                raiseHostFor = -1
                return
            }
            report(info)
            if (raiseHostFor == info.taskId) {
                raiseHostFor = -1
                if (surface == null) startHost()
                call { onExternalLaunch(info.taskId) }
            }
            if (startAfterRemoval != null) {
                // A newer start came in while this task was on its way: it replaces it.
                Log.i(TAG, "task ${info.taskId} superseded by a newer start, removing it")
                onShell(g.tv) { if (!g.retired) g.requestRemove() }
            }
        }

        // Shell thread. A start is waiting for the launch in flight in g; if Shell gives
        // up on that launch (not found), nothing will land: replace the TaskView so the
        // waiting start runs in a fresh one.
        private fun awaitLaunch(g: Gen) {
            if (g.retired) return
            if (g.tv.taskInfo != null || !g.launchPending) return
            if (!launchGivenUp(g)) {
                shellExecutor(g.tv).executeDelayed({ awaitLaunch(g) }, releasePollMs())
                return
            }
            mainHandler.post {
                if (!isCurrent(g) || task != null || startAfterRemoval == null) return@post
                Log.i(TAG, "TaskView ${g.id}: launch not found, starting in a fresh TaskView")
                gen = null
                retire(g, "launch not found")
                newTaskView()
            }
        }

        private fun onGenTaskInfoChanged(g: Gen, info: RunningTaskInfo) {
            if (!isCurrent(g)) return
            task = info
            if (startAfterRemoval == null && enforceSlotPolicy(g, info)) return
            report(info)
            reconcileBounds(g, info)
        }

        // (base, top) packages of the embedded task last found allowed, with the test deny
        // list and the slot app: the check (a package manager query) runs again only when
        // they change.
        private var checkedPackages: List<String?>? = null

        /**
         * Only the slot's navigator stays in the slot: the task's base activity
         * must be the navigator the client started (slotPackage), and on top of it only that
         * navigator or a system screen (permission request, chooser, account picker) may be.
         * Anything else (a link the navigator opened in its own task, even into another
         * navigator; a task that changed since it was checked) moves the task out of the
         * slot. True when it was moved out.
         */
        private fun enforceSlotPolicy(g: Gen, info: RunningTaskInfo): Boolean {
            if (g.removing != 0) return false
            val packages = listOf(info.baseActivity?.packageName,
                info.topActivity?.packageName, testDeny(), slotPackage)
            if (packages == checkedPackages) return false
            val why = slotRejection(info, slotPackage)
            if (why == null) {
                checkedPackages = packages
                return false
            }
            checkedPackages = null
            Log.w(TAG, "task ${info.taskId} not allowed in the slot ($why), moving it out")
            eject(g, info.taskId)
            return true
        }

        /**
         * Moves the task out of the TaskView as a regular fullscreen task on top: the user
         * keeps what was opened, only the slot does not show it. The controller lets go of
         * the task first (unregistered from TaskViewTransitions, no task listener), so no
         * TaskView transition claims the change; WM puts the task's surface back into the
         * display hierarchy when the transition finishes. This goes through the TaskView
         * transition queue (TaskViewTransitions.detachTaskView, Isoline): a TaskView
         * transition already running finishes first — its finish transaction puts the leash
         * under the TaskView's surface, and must not come after the move out. The slot gets a
         * fresh TaskView; the client is told the task is gone (it refills the slot on resume).
         */
        private fun eject(g: Gen, taskId: Int) {
            gen = null
            task = null
            g.ejected = true
            g.retired = true
            veil?.let { removeVeil(it) }
            val tv = g.tv
            onShell(tv) {
                val token = tv.taskInfo?.token
                if (token == null) {
                    // Gone meanwhile: nothing to move out.
                    mainHandler.post { g.releaseController() }
                    return@onShell
                }
                val wct = WindowContainerTransaction()
                wct.setWindowingMode(token, WindowConfiguration.WINDOWING_MODE_UNDEFINED)
                wct.setBounds(token, Rect())
                wct.setInterceptBackPressedOnTaskRoot(token, false)
                wct.setTaskTrimmableFromRecents(token, true)
                wct.setAlwaysOnTop(token, false)
                wct.setHidden(token, false)
                wct.reorder(token, true)
                transitions(tv).detachTaskView(tv.controller, wct) {
                    Log.i(TAG, "TaskView ${g.id}: task $taskId moved out")
                    mainHandler.post { g.releaseController() }
                }
            }
            // After the client's onTaskCreated for this task (posted earlier on main).
            call { onTaskRemovalStarted(taskId) }
            newTaskView()
        }

        private fun onGenTaskVanished(g: Gen) {
            if (g.retired) {
                g.releaseController()
                return
            }
            if (!isCurrent(g)) return
            // Routine: the embedded task is gone (removed, finished, killed). The controller
            // cannot be reused (see newTaskView): replace it.
            Log.i(TAG, "TaskView ${g.id}: task vanished, replacing the TaskView")
            gen = null
            task = null
            g.retired = true
            g.releaseController()
            newTaskView()
        }

        /**
         * TaskViewTransitions.setTaskBounds only records new bounds while another TaskView
         * transition is in flight and never applies them afterwards; a later call with the
         * same bounds is skipped as "same bounds". Two quick changes (rotation relayout,
         * fast expand/collapse) leave the task with the first bounds. Re-apply the bounds
         * the client asked for once nothing is pending.
         */
        private fun reconcileBounds(g: Gen, info: RunningTaskInfo) {
            if (surface == null || bounds.isEmpty) return
            if (bounds == info.configuration.windowConfiguration.bounds) return
            onShell(g.tv) { reconcileOnShell(g, attempt = 0) }
        }

        // Shell thread. Waits (polls) until no TaskView transition is pending, because the
        // drift is noticed while the transition that caused it is still running.
        private fun reconcileOnShell(g: Gen, attempt: Int) {
            val tv = g.tv
            if (g.retired || tv.taskInfo == null || surface == null) return
            val want = Rect(bounds)
            val have = taskBounds
            if (want.isEmpty || want == have) return
            val t = transitions(tv)
            if (t.hasPending()) {
                // A rotation keeps a transition pending for seconds: wait up to 10 s.
                if (attempt < RECONCILE_ATTEMPTS) {
                    shellExecutor(tv).executeDelayed({ reconcileOnShell(g, attempt + 1) }, 50)
                } else {
                    Log.w(TAG, "bounds drifted: task=$have want=$want, gave up (transition " +
                        "still pending)")
                }
                return
            }
            Log.i(TAG, "bounds drifted: task=$have want=$want, re-applying")
            t.updateBoundsState(tv.controller, Rect())
            t.setTaskBounds(tv.controller, want)
        }

        private fun report(info: RunningTaskInfo) = call {
            onTaskInfoChanged(
                info.taskId,
                Rect(info.configuration.windowConfiguration.bounds),
                info.windowingMode,
                describe(info),
            )
        }

        override fun toString(): String {
            return "CarMap session gen=${gen?.id} bounds=$bounds task=" +
                (task?.let { describe(it) } ?: "none") +
                " slot=$slotPackage adopting=$adoptingTask pending=${pending.size} " +
                "released=$released"
        }

        /**
         * One TaskView and its controller. It is the controller's TaskViewBase and the
         * TaskView's listener, so every callback carries the generation it belongs to; the
         * session drops those of a generation that is no longer current.
         */
        inner class Gen(val id: Int) : TaskViewBase, TaskView.Listener {
            lateinit var tv: TaskView
            // Taken out of service (see retire); any task that appears afterwards is removed.
            @Volatile var retired = false
            // Main thread: removeTask() asked for its task to be removed (its start number,
            // 0 = no removal).
            var removing = 0
            // Its task is being moved out of the slot (see eject), not removed.
            @Volatile var ejected = false
            // A launch or adoption was handed to Shell and its task has not appeared yet.
            @Volatile var launchPending = false
            // Test hook (PROP_LOSE_LAUNCH): this TaskView's launch is taken as lost.
            @Volatile var testLost = false
            // Main thread: the controller was released.
            private var controllerReleased = false
            // Read on the shell thread: after the release, a late task is removed directly.
            @Volatile private var controllerGone = false
            // Shell thread only: the task removal was requested (it must not be queued twice).
            private var removeRequested = false
            // Shell thread only.
            var waitLogged = false
            // This controller's own reference to the client's surface (see attachSurface).
            private var surfaceCopy: SurfaceControl? = null

            /**
             * Main thread. The controller keeps the SurfaceControl it is given. Each
             * generation gets its own reference, so the session can release the one it
             * received from the client without pulling it from under a controller that is
             * still being retired, and each reference is released exactly once.
             */
            fun attachSurface(sc: SurfaceControl) {
                val copy = SurfaceControl(sc, "CarMap gen $id")
                tv.controller.surfaceCreated(copy)
                surfaceCopy?.release()
                surfaceCopy = copy
            }

            // Main thread. The controller drops its reference synchronously.
            fun detachSurface() {
                tv.controller.surfaceDestroyed()
                surfaceCopy?.release()
                surfaceCopy = null
            }

            /**
             * Shell thread. The only way this TaskView's task is removed. Once per task, and
             * only when the controller has one: TaskViewTransitions.removeTaskView with no
             * task token unregisters the TaskView instead, after which its next launch
             * would be rejected and end up outside any TaskView.
             */
            fun requestRemove(): Boolean {
                if (removeRequested || tv.taskInfo == null) return false
                removeRequested = true
                Log.i(TAG, "TaskView $id: removing its task")
                // Without killing the process: the same app may be started again right
                // away (replacement, latest start wins), and a start into a process being
                // killed is dropped ("starting-proc-removed"). The stopped process goes
                // like any cached one.
                transitions(tv).removeTaskView(tv.controller, null, false /* killProcess */)
                return true
            }

            // Main thread.
            fun releaseController() {
                if (controllerReleased) return
                controllerReleased = true
                controllerGone = true
                Log.i(TAG, "TaskView $id: controller released")
                tv.release()
                // After the controller's own shell-side cleanup (queued by release()).
                val copy = surfaceCopy
                surfaceCopy = null
                if (copy != null) onShell(tv) { copy.release() }
            }

            // TaskViewBase: shell thread.

            override fun getCurrentBoundsOnScreen(): Rect = Rect(bounds)

            override fun setResizeBgColor(t: SurfaceControl.Transaction, color: Int) {
                // The client's SurfaceView could take it (CarTaskViewClient does); not needed.
            }

            override fun onTaskAppeared(taskInfo: RunningTaskInfo, leash: SurfaceControl) {
                launchPending = false
                // A TaskView transition (reorder) before the controller's release reached the
                // shell thread reports the ejected task again: it stays, it is not removed.
                if (ejected) return
                if (retired) {
                    // Launched before this TaskView was retired: the task must not outlive it.
                    // While the controller is held, remove through it (its vanish then
                    // releases it); once it is released, remove the task directly.
                    Log.i(TAG, "TaskView $id: task ${taskInfo.taskId} appeared after " +
                        "retirement, removing it")
                    if (!controllerGone) {
                        requestRemove()
                    } else {
                        val wct = WindowContainerTransaction()
                        wct.removeTask(taskInfo.token, true /* removeFromRecents */,
                            false /* killProcess */)
                        tv.controller.taskOrganizer.applyTransaction(wct)
                    }
                    return
                }
                Log.i(TAG, "onTaskAppeared ${describe(taskInfo)}")
                taskBounds = Rect(taskInfo.configuration.windowConfiguration.bounds)
                mainHandler.post { onGenTaskAppeared(this, taskInfo) }
            }

            override fun onTaskInfoChanged(taskInfo: RunningTaskInfo) {
                if (retired) return
                Log.i(TAG, "onTaskInfoChanged ${describe(taskInfo)}")
                taskBounds = Rect(taskInfo.configuration.windowConfiguration.bounds)
                mainHandler.post { onGenTaskInfoChanged(this, taskInfo) }
            }

            override fun onTaskVanished(taskInfo: RunningTaskInfo) {
                Log.i(TAG, "TaskView $id: onTaskVanished ${taskInfo.taskId}")
                mainHandler.post { onGenTaskVanished(this) }
            }

            // TaskView.Listener: main thread.

            override fun onInitialized() {
                if (isCurrent(this)) call { onInitialized() }
            }

            // A routine controller release is not the client's business; the terminal
            // session release is reported by Session.release (onSessionReleased).
            override fun onReleased() {}

            override fun onTaskCreated(taskId: Int, name: ComponentName) {
                Log.i(TAG, "TaskView $id: onTaskCreated $taskId $name")
                if (isCurrent(this)) call { onTaskCreated(taskId, name) }
            }

            override fun onTaskVisibilityChanged(taskId: Int, visible: Boolean) {
                Log.i(TAG, "TaskView $id: onTaskVisibilityChanged $taskId $visible")
                if (isCurrent(this)) call { onTaskVisibilityChanged(taskId, visible) }
            }

            override fun onTaskRemovalStarted(taskId: Int) {
                Log.i(TAG, "TaskView $id: onTaskRemovalStarted $taskId")
                if (isCurrent(this)) call { onTaskRemovalStarted(taskId) }
            }

            override fun onBackPressedOnTaskRoot(taskId: Int) {
                Log.i(TAG, "TaskView $id: onBackPressedOnTaskRoot $taskId")
                if (isCurrent(this)) call { onBackPressedOnTaskRoot(taskId) }
            }
        }
    }

    /**
     * Layers of a veil or fade. Used from the main and the shell thread; [remove] removes
     * the layers and releases the handles exactly once.
     */
    private class Veil(val root: SurfaceControl) {
        // Current alpha of root; a continued fade starts from it.
        @Volatile var alpha = 1f
        val startAlpha: Float get() = startAlphaValue
        @Volatile private var startAlphaValue = 0f
        // 0 live, 1 handed over to a continuing Veil (owns no layers any more), 2 removed.
        private val state = java.util.concurrent.atomic.AtomicInteger(0)

        val isLive: Boolean get() = state.get() == 0 && root.isValid

        fun startFrom(a: Float) = apply {
            alpha = a
            startAlphaValue = a
        }

        // A fade continued by a new Veil on the same layer: this one stops owning it.
        fun takeOver(): Boolean = root.isValid && state.compareAndSet(0, 1)

        fun remove() {
            if (!state.compareAndSet(0, 2)) return
            if (root.isValid) SurfaceControl.Transaction().remove(root).apply()
            root.release()
        }
    }

    // Test hook (see PROP_LOSE_LAUNCH): true once per new value of the property.
    private fun testLoseLaunch(): Boolean {
        if (android.os.Build.TYPE == "user") return false
        val token = android.os.SystemProperties.get(PROP_LOSE_LAUNCH, "")
        if (token.isEmpty() || token == lostLaunchToken) return false
        lostLaunchToken = token
        return true
    }

    // Test deny list (see PROP_DENY); always empty on user builds.
    private fun testDeny(): String =
        if (android.os.Build.TYPE == "user") "" else android.os.SystemProperties.get(PROP_DENY, "")

    /**
     * A launch that was superseded by a newer one or cancelled by removeTask(): its
     * trampoline's escape is adopted by nobody. [until]: end of its adoption window;
     * [since]: when it was superseded; [minTaskId]: tasks known by then are older than the
     * escape and never match.
     */
    private class Superseded(val until: Long, val since: Long, val minTaskId: Int)

    // Any thread.
    private fun isNavigator(pkg: String): Boolean {
        if (android.os.Build.TYPE != "user") {
            val deny = testDeny()
            if (deny.isNotEmpty() && pkg in deny.split(',')) return false
            if (android.os.SystemProperties.getBoolean(PROP_ANY_APP, false)) return true
        }
        val query = Intent(CAR_APP_SERVICE).addCategory(CAR_APP_NAVIGATION).setPackage(pkg)
        return packageManager.queryIntentServices(query, 0).isNotEmpty()
    }

    // System screens an app may open in its own task (permission request, chooser,
    // account picker, credential manager): allowed on top of the navigator.
    private val intermediaries: Set<String> by lazy {
        setOfNotNull(
            "android",
            "com.android.intentresolver",
            "com.android.credentialmanager",
            runCatching { packageManager.permissionControllerPackageName }.getOrNull(),
        )
    }

    /**
     * Why the task may not be in the slot as [slotApp]'s task, or null when it may (see
     * Session.enforceSlotPolicy). Any thread.
     */
    private fun slotRejection(info: RunningTaskInfo, slotApp: String?): String? {
        val top = info.topActivity?.packageName
        // An empty task: checked again once it has an activity. An activity without a known
        // base is not enough: the base must be the navigator.
        val base = info.baseActivity?.packageName
            ?: return if (top == null) null else "base activity unknown"
        // The navigator filter can be declared by any app: only the one the client started
        // (the user's choice) counts, never another one that turns up in the task.
        if (slotApp == null) return "no slot app"
        if (base != slotApp) return "$base is not the slot app $slotApp"
        if (!isNavigator(base)) return "$base is not a navigator"
        if (top == null || top == base || top in intermediaries) return null
        return "$top on top of $base"
    }

    private fun windowContext(): Context {
        val display =
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }

    private companion object {
        const val TAG = "CarMap"
        const val EXTRA_EXPAND = "org.isoline.carmode.EXPAND"
        // Until the car screen sends its background with the first fade: Isoline's dark
        // background (car mode is usually night).
        const val DEFAULT_COVER_COLOR = 0xFF000000.toInt()
        // A trampoline's real task normally appears well within this after the start.
        const val ADOPT_WINDOW_MS = 5000L
        // Fallback expiry of an expected own move that never reports (see expectedMoves).
        const val SELF_MOVE_EXPIRY_MS = 3000L
        // expectedMoves key for the task of a launch that has not appeared yet.
        const val LAUNCH_TASK = -1
        const val DUMP_TIMEOUT_MS = 500L
        // Bounds reconciliation polls every 50 ms while a transition is pending: 10 s.
        const val RECONCILE_ATTEMPTS = 200
        const val CREATE_TIMEOUT_MS = 2000L
        const val EXTERNAL_DEDUP_MS = 1000L
        // A superseded escape that destroyed the car screen's surface this recently is
        // still treated as covering it.
        const val ESCAPE_COVER_MS = 1000L
        // Lookup of a superseded escape in the shell organizer: 2 s.
        const val ESCAPE_LOOKUP_ATTEMPTS = 40
        const val ADOPT_RETRY_MS = 50L
        // 10 s: the task of a cold start (a killed app opened again) can take seconds to
        // reach the shell organizer.
        const val ADOPT_ATTEMPTS = 200
        // Adoption: how long the handed-over task may take to appear in the TaskView.
        const val ADOPT_APPEAR_TIMEOUT_MS = 5000L
        // A lost launch (see watchLaunch) is started again this often until a task appears.
        const val LOST_LAUNCH_RETRIES = 1
        // How often a retired TaskView with a launch in flight is checked again.
        const val RELEASE_POLL_MS = 250L
        // Test hook for that interval (debug builds; 0 = as often as allowed).
        const val PROP_RELEASE_POLL = "debug.isoline.carmap.release_poll_ms"
        // Test hook: delay before an adoption starts looking for its task.
        const val PROP_ADOPT_DELAY = "debug.isoline.carmap.adopt_delay_ms"

        fun releasePollMs(): Long =
            android.os.SystemProperties.getLong(PROP_RELEASE_POLL, RELEASE_POLL_MS)
                .coerceAtLeast(50L)
        // The cover gives up waiting for the resize after this long and fades out anyway.
        const val VEIL_MAX_MS = 1500L
        const val VEIL_FADE_OUT_MS = 250L
        // Fade-through: stay dark at least this long after the fade-in, so a relaunching
        // app has drawn its first frame at the new size before the map shows again.
        const val FADE_HOLD_MIN_MS = 80L

        const val CAR_APP_SERVICE = "androidx.car.app.CarAppService"
        const val CAR_APP_NAVIGATION = "androidx.car.app.category.NAVIGATION"
        // Test hook (userdebug/eng only): any app may go into the slot, so the regression
        // suite can use apps that are not navigators (Jelly, Etar, Files).
        const val PROP_ANY_APP = "debug.isoline.carmap.any_app"
        // Test hook (userdebug/eng only): comma-separated packages that are never navigators,
        // even with any_app (tests of the slot policy).
        const val PROP_DENY = "debug.isoline.carmap.deny"
        // Test hook (userdebug/eng only): every new value makes the next launch get lost
        // (Shell finds no task for it), to test the retry of a lost launch (watchLaunch).
        const val PROP_LOSE_LAUNCH = "debug.isoline.carmap.lose_launch"
        // Last value of PROP_LOSE_LAUNCH acted on (process-wide: one shot per value); a
        // value left from before SystemUI started is not acted on.
        @Volatile var lostLaunchToken: String =
            android.os.SystemProperties.get(PROP_LOSE_LAUNCH, "")

        fun packageOf(info: RunningTaskInfo): String? =
            info.baseActivity?.packageName ?: info.topActivity?.packageName

        // A standard task of pkg that is not in a TaskView (fullscreen or freeform).
        // Pure function of its arguments: safe on any thread.
        // The same app in another user (a work profile) is another app: the slot only takes
        // the user the launches are made for (this process's).
        fun isLooseTaskOf(info: RunningTaskInfo, pkg: String, embeddedId: Int?): Boolean =
            packageOf(info) == pkg && info.userId == UserHandle.myUserId() &&
                info.activityType == WindowConfiguration.ACTIVITY_TYPE_STANDARD &&
                info.windowingMode != WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW &&
                info.taskId != embeddedId

        fun describe(info: RunningTaskInfo): String =
            "id=${info.taskId} top=${info.topActivity?.flattenToShortString()} " +
                "mode=${info.windowingMode} visible=${info.isVisible} " +
                "bounds=${info.configuration.windowConfiguration.bounds} " +
                "app=${info.configuration.windowConfiguration.appBounds} " +
                "dp=${info.configuration.screenWidthDp}x${info.configuration.screenHeightDp} " +
                "orient=${info.configuration.orientation}"
    }
}
