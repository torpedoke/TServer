import tserver.api.io.*;
import tserver.runtime.io.*;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Historical reproductions for d49ff9a; success confirms the documented defects, not correctness. */
public class IoContractReviewProbe {
    public static void main(String[] args) throws Exception {
        IoReviewProbe.main(args);
        IoAdditionalProbe.main(args);
    }
}

class IoReviewProbe {
    static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
    public static void main(String[] args) throws Exception {
        IoValue shared = IoValue.Companion.list(List.of());
        var sharedResult = IoValue.Companion.validate(
            IoValue.Companion.list(List.of(shared, shared)), 65536, 16, 10000);
        System.out.println("shared immutable subtree: " + sharedResult);
        require(sharedResult instanceof IoValueValidation.Rejected r
            && r.getReason() == IoFailure.INVALID_VALUE, "shared subtree did not reproduce");

        String largeText = "x".repeat(8 * 1024 * 1024);
        var value = new IoValue.Text(largeText);
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        IoValue.Companion.validate(new IoValue.Text("warmup"), 65536, 16, 10000);
        long before = bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        var validation = IoValue.Companion.validate(value, 65536, 16, 10000);
        long allocated = bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;
        System.out.println("8 MiB text / 64 KiB budget: " + validation + ", allocated bytes=" + allocated);
        require(allocated >= 8 * 1024 * 1024, "allocation did not reproduce");

        AtomicLong now = new AtomicLong(0);
        try (var runtime = new ManagedIoRuntime(new IoRuntimeConfig(), now::get, Logger.getAnonymousLogger())) {
            var owner = runtime.owner$tserver_server_runtime("probe", () -> true);
            var target = ((CallbackTargetResult.Captured)owner.getCallbacks().application()).getTarget();
            List<IoResult> delivered = new ArrayList<>();
            CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
            var accepted = (IoSubmission.Accepted)owner.submit(
                new IoOptions("deadline-probe", 50, 1024),
                target.sink(delivered::add), signal -> {
                    started.countDown();
                    try {
                        if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("probe timeout");
                    } catch (InterruptedException e) { throw new RuntimeException(e); }
                    return new IoValue.Text("late");
                });
            require(started.await(3, TimeUnit.SECONDS), "worker did not start");
            now.set(TimeUnit.MILLISECONDS.toNanos(500));
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (accepted.getTicket().snapshot().getDelivery() != TaskDeliveryState.READY && System.nanoTime() < deadline)
                Thread.sleep(1);
            runtime.drainCallbacks$tserver_server_runtime(32, 50000000);
            System.out.println("50 ms deadline, worker completes at 500 ms before lifecycle poll: " + delivered);
            require(delivered.size() == 1 && delivered.get(0) instanceof IoResult.Completed, "late success did not reproduce");

            delivered.clear();
            var oversized = (IoSubmission.Accepted)owner.submit(new IoOptions("oversized", 5000, 8),
                target.sink(delivered::add), signal -> new IoValue.Text("x".repeat(64)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (oversized.getTicket().snapshot().getDelivery() != TaskDeliveryState.READY && System.nanoTime() < deadline)
                Thread.sleep(1);
            runtime.drainCallbacks$tserver_server_runtime(32, 50000000);
            System.out.println("oversized worker result: " + delivered);
            require(delivered.size() == 1 && delivered.get(0) instanceof IoResult.Failed r
                && r.getReason() == IoFailure.RESULT_BUDGET_EXCEEDED, "failure code did not reproduce");

            var fake = new CallbackTarget() {};
            var sink = new CompletionSink<IoResult>(fake, result -> {});
            var forged = owner.submit(new IoOptions("forged", 5000, 8), sink, signal -> IoValue.Null.INSTANCE);
            System.out.println("Java can construct target/sink, submit returns: " + forged);
            require(forged instanceof IoSubmission.Rejected r && r.getReason() == IoFailure.STALE_TARGET,
                "forged target was not rejected");
        }
        System.out.println("All current-branch review probes reproduced.");
    }
}


class IoAdditionalProbe {
    static void await(BooleanSupplier test, String label) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!test.getAsBoolean() && System.nanoTime() < end) Thread.sleep(1);
        if (!test.getAsBoolean()) throw new AssertionError(label);
    }
    static IoRuntimeConfig oneWorker() {
        return new IoRuntimeConfig(1,256,32,256,32,33554432L,4194304L,8,2,2000000L,100,10000);
    }
    public static void main(String[] args) throws Exception {
        AtomicLong now = new AtomicLong();
        try (var runtime = new ManagedIoRuntime(oneWorker(), now::get, Logger.getAnonymousLogger())) {
            var owner = runtime.owner$tserver_server_runtime("queued", () -> true);
            var target = ((CallbackTargetResult.Captured)owner.getCallbacks().application()).getTarget();
            CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
            owner.submit(new IoOptions("blocker",60000,1024),target.sink(result -> {}),signal -> {
                started.countDown();
                try { if (!release.await(3,TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
                catch(InterruptedException e) { throw new RuntimeException(e); }
                return IoValue.Null.INSTANCE;
            });
            if (!started.await(3,TimeUnit.SECONDS)) throw new AssertionError("start timeout");
            AtomicInteger sideEffects = new AtomicInteger();
            List<IoResult> delivered = new ArrayList<>();
            var queued = (IoSubmission.Accepted)owner.submit(new IoOptions("expired-in-queue",50,1024),
                target.sink(delivered::add),signal -> {
                    sideEffects.incrementAndGet(); return new IoValue.Text("executed too late");
                });
            now.set(TimeUnit.MILLISECONDS.toNanos(500));
            release.countDown();
            await(() -> queued.getTicket().snapshot().getDelivery() == TaskDeliveryState.READY,"queued READY");
            runtime.drainCallbacks$tserver_server_runtime(32,50000000L);
            System.out.println("expired queued task: sideEffects=" + sideEffects.get() + ", delivery=" + delivered);
            if (sideEffects.get() != 1) throw new AssertionError("queued expiry did not reproduce");

            for (int i=0;i<10000;i++) owner.getCallbacks().application();
            var stateGetter = Arrays.stream(owner.getClass().getMethods())
                .filter(m -> m.getName().startsWith("getState$")).findFirst().orElseThrow();
            Object state = stateGetter.invoke(owner);
            Map<?,?> targets = (Map<?,?>)state.getClass().getMethod("getTargets").invoke(state);
            System.out.println("after 10000 extra captures: registered targets=" + targets.size()
                + ", callback slots=" + runtime.stats$tserver_server_runtime().getCallbackSlots());
            if(targets.size()!=10001) throw new AssertionError("target retention did not reproduce");
        }
        try (var runtime = new ManagedIoRuntime(oneWorker(), System::nanoTime, Logger.getAnonymousLogger())) {
            var owner = runtime.owner$tserver_server_runtime("interrupt", () -> true);
            var target = ((CallbackTargetResult.Captured)owner.getCallbacks().application()).getTarget();
            var interrupted = (IoSubmission.Accepted)owner.submit(new IoOptions("interrupt",5000,1024),
                target.sink(result -> {}),signal -> {
                    try { throw new InterruptedException("probe"); }
                    catch (InterruptedException ex) { return IoAdditionalProbe.<RuntimeException,IoValue>raise(ex); }
                });
            await(() -> interrupted.getTicket().snapshot().getDelivery()==TaskDeliveryState.READY,"interrupt READY");
            await(() -> Thread.getAllStackTraces().entrySet().stream().anyMatch(e ->
                e.getKey().getName().equals("tserver-io-worker") && Arrays.stream(e.getValue())
                    .anyMatch(f -> f.getClassName().equals("java.util.concurrent.ThreadPoolExecutor")
                        && f.getMethodName().equals("getTask"))),"logical worker exits to executor queue");
            var next=(IoSubmission.Accepted)owner.submit(new IoOptions("after-interrupt",5000,1024),
                target.sink(result -> {}),signal -> new IoValue.Text("must progress"));
            // The executor thread now waits for an executor runnable, while workAvailable only
            // signals the already exited workerLoop. No scheduling race is needed for this observation.
            Thread.sleep(50);
            System.out.println("after InterruptedException: runtime=" + runtime.stats$tserver_server_runtime().getState()
                + ", next accepted task=" + next.getTicket().snapshot());
            if(next.getTicket().snapshot().getExecution()!=TaskExecutionState.QUEUED)
                throw new AssertionError("worker loss did not reproduce");
        }
        System.out.println("All additional review probes reproduced.");
    }
    @SuppressWarnings("unchecked")
    static <E extends Throwable,R> R raise(Throwable error) throws E { throw (E)error; }
}
