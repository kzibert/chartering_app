package com.chartering.tenancy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * One background job that every desk can run, one desk at a time each, on one worker thread for
 * the installation.
 *
 * <p>The two index builders (the corpus's retrieval vectors and Ask the desk's chunks) had this
 * written out twice, line for line: a progress record per desk, a single-thread worker because
 * the embedding server is one process, {@link TenantContext#carry} so the run's writes name the
 * desk they are for, and a wrapper that never lets a failure escape the worker but records it
 * where the status screen can show it. Each owner keeps one instance and its own run body.
 *
 * <p>Deliberately not used by the parser sweep or the circular sender: their runs have modes,
 * stop and pause requests and one slot per person, and bending them into this shape would add
 * code rather than remove it.
 */
public final class DeskRuns {

    private static final Logger log = LoggerFactory.getLogger(DeskRuns.class);

    /** Mutable run state for one desk. Written by the worker, read by status polls. */
    public static final class Progress {
        private final AtomicBoolean running = new AtomicBoolean(false);
        public volatile int done;
        public volatile int total;
        public volatile String lastError;
        private volatile OffsetDateTime lastFinishedAt;

        public boolean isRunning() {
            return running.get();
        }

        public OffsetDateTime lastFinishedAt() {
            return lastFinishedAt;
        }
    }

    private final String name;
    private final Map<Long, Progress> progress = new ConcurrentHashMap<>();
    private final ExecutorService worker;

    /**
     * @param name what the run is called in the log ("Sample embedding")
     * @param threadName what the worker thread is called ("sample-embedding")
     */
    public DeskRuns(String name, String threadName) {
        this.name = name;
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
    }

    /** This desk's progress, created idle on first use. */
    public Progress progressFor(Long tenantId) {
        return progress.computeIfAbsent(tenantId, k -> new Progress());
    }

    /** The progress of the desk on the calling thread. */
    public Progress current() {
        return progressFor(TenantContext.require());
    }

    /**
     * Starts a run for the desk on the calling thread, on the worker, and returns at once.
     *
     * @return false when this desk already has a run going
     */
    public boolean start(Consumer<Progress> body) {
        Progress p = current();
        if (!p.running.compareAndSet(false, true)) return false;
        try {
            // carry(): the worker has no request, and the run's writes must name the desk they are for.
            worker.submit(TenantContext.carry(() -> execute(p, body)));
        } catch (RuntimeException e) {
            p.running.set(false);
            throw e;
        }
        return true;
    }

    /**
     * The same run as {@link #start}, on the calling thread, for tests. Refuses a second run at
     * once rather than waiting for the first.
     */
    public void runNow(Consumer<Progress> body) {
        Progress p = current();
        if (!p.running.compareAndSet(false, true)) {
            throw new IllegalStateException("An index run is already going for this desk.");
        }
        execute(p, body);
    }

    /** The whole run. Never throws: a failure is recorded as lastError. */
    private void execute(Progress p, Consumer<Progress> body) {
        try {
            p.lastError = null;
            p.done = 0;
            p.total = 0;
            body.accept(p);
        } catch (RuntimeException e) {
            log.warn("{} run failed", name, e);
            p.lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        } finally {
            p.lastFinishedAt = OffsetDateTime.now();
            p.running.set(false);
        }
    }
}
