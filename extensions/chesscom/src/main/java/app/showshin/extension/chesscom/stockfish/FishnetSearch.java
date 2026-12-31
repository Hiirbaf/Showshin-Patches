package app.showshin.extension.chesscom.stockfish;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import app.showshin.extension.chesscom.gamereview.GameReview;
import app.showshin.extension.chesscom.lichesspuzzle.San;

/**
 * Analyses every position of a finished game backwards in non-overlapping chunks across parallel
 * Stockfish workers (phone or remote sf-bridge). Local phone reviews use guided backward chunking
 * (5-ply chunks tapering to 1 at the tail) so every worker walks strictly backwards for TT reuse
 * and forced-move skips while staying dynamically balanced across big.LITTLE cores and never
 * racing ahead of Lichess Cloud Eval on opening plies. Remote reviews keep 5-position chunks for
 * sf-bridge batches. Shares optional post-passes across all warm workers and reuses idle local
 * processes for 60 seconds.
 */
public final class FishnetSearch {
    /** Non-overlapping positions per chunk for remote sf-bridge batches. */
    private static final int CHUNK = 5;
    /** Longer backward chunks on local workers improve TT hit rate while still tapering to 1 at tail. */
    private static final int LOCAL_MAX_CHUNK = 8;
    /** Stockfish's defaults, which fishnet keeps; Lite Deep/Maximum uses 32 MB for better TT retention. */
    private static final int THREADS = 1, HASH_MB = 16, LITE_DEEP_HASH_MB = 32;
    /** Light node cap for opening book plies if Lichess Cloud Eval missed or offline. */
    private static final long BOOK_MAX_NODES = 40_000;
    private static final long POLL_MS = 250;
    /** Keep idle local review processes warm for 60s so repeat reviews start instantly. */
    private static final long WARM_IDLE_MS = 60_000;
    /** Maximum warm local processes kept in pool (matches max Lite auto-workers). */
    private static final int MAX_POOL = 6;

    private static final Object POOL_LOCK = new Object();
    private static final ArrayDeque<Engine> WARM_POOL = new ArrayDeque<>();
    private static boolean warmLite;
    private static int warmHashMb = HASH_MB;
    private static final AtomicBoolean PREWARMING = new AtomicBoolean();
    private static final AtomicInteger PREWARM_GEN = new AtomicInteger();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable DRAIN_IDLE = () -> {
        List<Engine> toQuit;
        synchronized (POOL_LOCK) {
            if (WARM_POOL.isEmpty()) return;
            toQuit = new ArrayList<>(WARM_POOL);
            WARM_POOL.clear();
        }
        new Thread(() -> {
            for (Engine e : toQuit) e.quit();
        }, "MorpheFishnetReaper").start();
    };

    public interface Progress {
        /** Called on the caller's thread while the engines work; throwing stops them and is passed on. */
        void searched(float fraction) throws Throwable;
    }

    /** Optional fast follow-up pass run across all warm workers after all plies finish. */
    public interface PostPass {
        void run(Engine engine, Engine.Result[] results, AtomicBoolean stop) throws Throwable;
    }

    /** Optional inline predicate run immediately after Pass 1 while TT is still 100% hot. */
    public interface InlineSecondLine {
        boolean needsSecond(int ply, Engine.Result before, Engine.Result after);
    }

    private FishnetSearch() {}

    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, Progress progress)
        throws Throwable {
        return search(context, startFen, moves, fens, nodesPerMove, lines, engines, remote, false, 0, null, progress, null);
    }

    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, Progress progress,
                                         PostPass postPass)
        throws Throwable {
        return search(context, startFen, moves, fens, nodesPerMove, lines, engines, remote, false, 0, null, progress, postPass);
    }

    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, boolean lite,
                                         Progress progress, PostPass postPass)
        throws Throwable {
        return search(context, startFen, moves, fens, nodesPerMove, lines, engines, remote, lite, 0, null, progress, postPass);
    }

    /** Targeted MultiPV=1 (searchmoves-excluded) budget for finding the exact 2nd-best move on hot TT. */
    public static long secondLineNodes(long nodesPerMove) {
        return Math.max(30_000L, nodesPerMove / 8);
    }

    /**
     * Pre-warms up to 2 lightweight Stockfish Lite workers in the background while the user picks
     * a reviewer in ReviewChooser. Automatically reaped after 60s if unused.
     */
    public static void prewarmLocal(Context context) {
        if (context == null || !GameReview.liteEngine() || !GameReview.hasLiteBinary(context)) return;
        int desiredHash = GameReview.reviewDepthIndex() >= 2 ? LITE_DEEP_HASH_MB : HASH_MB;
        int target = Math.min(2, defaultEngines(context, true));
        synchronized (POOL_LOCK) {
            if (warmLite && warmHashMb == desiredHash && WARM_POOL.size() >= target) return;
        }
        if (!PREWARMING.compareAndSet(false, true)) return;
        final int gen = PREWARM_GEN.get();
        Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < target; i++) {
                    if (PREWARM_GEN.get() != gen) break;
                    synchronized (POOL_LOCK) {
                        if (warmLite && warmHashMb == desiredHash && WARM_POOL.size() >= target) break;
                    }
                    Engine e = new Engine(THREADS, desiredHash, true);
                    if (e.start(app)) {
                        synchronized (POOL_LOCK) {
                            if (WARM_POOL.isEmpty()) {
                                warmLite = true;
                                warmHashMb = desiredHash;
                            }
                            if (warmLite && warmHashMb == desiredHash && WARM_POOL.size() < MAX_POOL) {
                                WARM_POOL.addLast(e);
                                MAIN.removeCallbacks(DRAIN_IDLE);
                                MAIN.postDelayed(DRAIN_IDLE, WARM_IDLE_MS);
                            } else {
                                e.quit();
                            }
                        }
                    }
                }
            } finally {
                PREWARMING.set(false);
            }
        }, "MorpheLitePrewarm");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Every position of a game: {@code fens[0]} is the start and {@code fens[i]} the position
     * after {@code i} moves. {@code moves} are the game's UCI moves, or null to send each position
     * as its FEN. {@code bookPlies} skips full search on opening book plies if Cloud Eval misses;
     * {@code forcedMoves[i]} is the normalized UCI of a single-legal-move ply (null otherwise).
     */
    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, boolean lite,
                                         int bookPlies, String[] forcedMoves, Progress progress, PostPass postPass)
        throws Throwable {
        return search(context, startFen, moves, fens, nodesPerMove, lines, engines, remote, lite,
            bookPlies, forcedMoves, progress, null, postPass);
    }

    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, boolean lite,
                                         int bookPlies, String[] forcedMoves, Progress progress,
                                         PostPass secondLinePass, PostPass postPass)
        throws Throwable {
        return search(context, startFen, moves, fens, nodesPerMove, lines, engines, remote, lite,
            bookPlies, forcedMoves, progress, null, secondLinePass, postPass);
    }

    public static Engine.Result[] search(Context context, String startFen, List<String> moves, String[] fens,
                                         long nodesPerMove, int lines, int engines, boolean remote, boolean lite,
                                         int bookPlies, String[] forcedMoves, Progress progress,
                                         InlineSecondLine inlineSecond, PostPass secondLinePass, PostPass postPass)
        throws Throwable {
        // Pareto-optimal local two-stage: Pass 1 runs MultiPV=1 at 4/7 (~171k at Standard, beating
        // 257k MultiPV=2 in depth and tightened EP_RMSE on both Full and Lite), while candidate
        // plies resolve their exact 2nd move immediately on the hot TT via searchmoves at B/8 (~37.5k).
        boolean deferredSecondLine = !remote && lines > 1 && secondLinePass != null;
        if (!remote) PREWARM_GEN.incrementAndGet();
        long nodes = deferredSecondLine ? (nodesPerMove * 4 / 7) : (nodesPerMove * 6 / 7);
        long secondNodes = secondLineNodes(nodesPerMove);
        int pass1Lines = deferredSecondLine ? 1 : Math.max(1, lines);
        int workerHashMb = (!remote && lite && nodesPerMove >= 1_000_000) ? LITE_DEEP_HASH_MB : HASH_MB;
        int total = fens.length;
        int last = total - 1;

        List<int[]> chunks = null;
        if (remote) {
            chunks = new ArrayList<>();
            for (int first = 0; first <= last; first += CHUNK) {
                int len = Math.min(CHUNK, last - first + 1);
                int[] chunk = new int[len];
                for (int k = 0; k < len; k++) chunk[k] = last - (first + k);
                chunks.add(chunk);
            }
        }

        AtomicReferenceArray<Engine.Result> results = new AtomicReferenceArray<>(total);
        AtomicInteger next = new AtomicInteger(), searched = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        // On phone reviews, prefetch opening plies from persistent Cloud Eval cache + 3-way HTTP
        // pipelining (always requesting full lines so Cloud Eval supplies secondScore for free).
        Thread cloud = !remote ? CloudEval.startPrefetch(context, fens, Math.max(1, lines), results, stop) : null;
        // Standard has enough positions to benefit from overlapping shorter searches. Fast and
        // the deeper presets keep a single process to avoid extra startup or competing searches.
        NetEngine firstRemote = remote ? new NetEngine(chunks.size() >= 4 && nodesPerMove == 300_000) : null;
        CountDownLatch connected = new CountDownLatch(1);
        int count = remote
            ? (firstRemote.canStartSecondary() ? 2 : 1)
            : Math.max(1, Math.min(engines, total));

        // Guided backward chunking for local workers: starts at the end of the game (never racing
        // Cloud Eval on opening plies), walks strictly backwards for TT reuse and forced-move skips,
        // and tapers chunk size (8 -> 1) near the end to eliminate tail stalls on big.LITTLE CPUs.
        final int[] localCursor = !remote ? new int[]{last} : null;

        final List<int[]> remoteChunks = chunks;
        CountDownLatch workDone = new CountDownLatch(count);
        CountDownLatch secondLineDone = new CountDownLatch(count);
        final Engine.Result[][] sharedSnapshot = new Engine.Result[1][];
        Thread[] workers = new Thread[count];
        for (int w = 0; w < workers.length; w++) {
            boolean secondRemote = remote && w == 1;
            workers[w] = new Thread(() -> {
                Engine engine = null;
                boolean pooled = false;
                boolean cleanExit = false;
                try {
                    try {
                        boolean reused = false;
                        if (remote) {
                            if (secondRemote) {
                                try {
                                    connected.await();
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                                engine = firstRemote.secondary();
                            } else {
                                engine = firstRemote;
                            }
                            if (engine == null || stop.get()) return;
                            if (!engine.start(context)) return;
                            if (engine == firstRemote) connected.countDown();
                            reused = true;
                        } else {
                            if (stop.get()) return;
                            boolean[] reusedOut = new boolean[1];
                            engine = acquireLocal(context, lite, workerHashMb, reusedOut);
                            if (engine == null) return;
                            reused = reusedOut[0];
                            pooled = true;
                        }
                        // Fresh local processes boot with an empty TT; only reused/remote engines need ucinewgame.
                        if (reused) engine.newGame();
                        int lineCount = Math.max(1, lines);
                        if (remote) {
                            NetEngine bridge = engine instanceof NetEngine ? (NetEngine) engine : null;
                            for (int c; !stop.get() && (c = next.getAndIncrement()) < remoteChunks.size(); ) {
                                int[] chunk = remoteChunks.get(c);
                                Engine.Result[] known = null;
                                boolean batch = false;
                                if (bridge != null && bridge.supportsReviewBatches(nodes)) {
                                    known = new Engine.Result[chunk.length];
                                    List<String> positions = new ArrayList<>(chunk.length);
                                    for (int k = 0; k < chunk.length; k++) {
                                        int ply = chunk[k];
                                        known[k] = finished(fens[ply]);
                                        if (known[k] == null) {
                                            positions.add(Engine.reviewPosition(startFen,
                                                moves != null ? moves.subList(0, ply) : null, fens[ply]));
                                        }
                                    }
                                    batch = bridge.startReviewBatch(positions, nodes, lineCount);
                                }
                                for (int k = 0; k < chunk.length && !stop.get(); k++) {
                                    int ply = chunk[k];
                                    Engine.Result result = known == null ? finished(fens[ply]) : known[k];
                                    if (result == null && !batch) result = results.get(ply);
                                    if (result == null) {
                                        if (batch) {
                                            result = bridge.nextReviewResult(fens[ply], lineCount);
                                        } else {
                                            result = engine.analyseGame(startFen,
                                                moves != null ? moves.subList(0, ply) : null,
                                                fens[ply], 0, nodes, lineCount);
                                        }
                                        if (!result.valid()) return;
                                    }
                                    results.compareAndSet(ply, null, result);
                                    searched.incrementAndGet();
                                }
                            }
                        } else {
                            while (!stop.get()) {
                                int startPly, endPly;
                                synchronized (localCursor) {
                                    int cur = localCursor[0];
                                    while (cur >= 0 && results.get(cur) != null) cur--;
                                    if (cur < 0) {
                                        localCursor[0] = -1;
                                        break;
                                    }
                                    int step = Math.max(1, Math.min(LOCAL_MAX_CHUNK, (cur + 1 + count - 1) / (2 * count)));
                                    startPly = cur;
                                    endPly = Math.max(0, cur - step + 1);
                                    localCursor[0] = endPly - 1;
                                }
                                for (int ply = startPly; ply >= endPly && !stop.get(); ply--) {
                                    Engine.Result result = finished(fens[ply]);
                                    if (result == null) result = results.get(ply);
                                    if (result == null && forcedMoves != null
                                        && ply < forcedMoves.length && forcedMoves[ply] != null && ply + 1 < total) {
                                        Engine.Result after = results.get(ply + 1);
                                        if (after != null && after.valid() && !after.over
                                            && ((after.mate == 0 && Math.abs(after.score) < 50f)
                                                || (after.mate != 0 && Math.abs(after.mate) <= 50))) {
                                            result = forcedResult(forcedMoves[ply], fens[ply], after);
                                        }
                                    }
                                    if (result == null) {
                                        boolean lightBook = ply < bookPlies;
                                        Engine.Result after = (ply + 1 < total) ? results.get(ply + 1) : null;
                                        long plyNodes = lightBook ? Math.min(nodes, BOOK_MAX_NODES) : nodes;
                                        int plyLines = lightBook ? 1 : pass1Lines;
                                        List<String> hist = moves != null ? moves.subList(0, ply) : null;
                                        result = engine.analyseGame(startFen, hist, fens[ply],
                                            0, plyNodes, plyLines);
                                        if (!result.valid()) return;
                                        // Hot-TT inline 2nd-move probe (searchmoves excluding M1) while TT is 100% warm.
                                        if (deferredSecondLine && inlineSecond != null && !lightBook
                                            && !result.over && result.lineScores.length <= 1
                                            && !result.moves.isEmpty() && after != null && !stop.get()
                                            && inlineSecond.needsSecond(ply, result, after)) {
                                            String altMoves = San.legalMovesExcept(fens[ply], result.moves.get(0));
                                            if (!altMoves.isEmpty()) {
                                                Engine.Result r2 = engine.analyseSearchMoves(startFen, hist, fens[ply],
                                                    0, secondNodes, altMoves);
                                                if (r2 != null && r2.valid()) {
                                                    result = Engine.Result.withExcludedSecond(result, r2);
                                                }
                                            }
                                        }
                                    }
                                    results.compareAndSet(ply, null, result);
                                    searched.incrementAndGet();
                                }
                            }
                        }
                    } finally {
                        workDone.countDown();
                        if (engine == firstRemote) connected.countDown();
                    }
                    try {
                        if (deferredSecondLine && !stop.get() && engine != null && engine.ready()) {
                            try {
                                workDone.await();
                                if (!stop.get()) {
                                    Engine.Result[] snapshot = buildSnapshot(sharedSnapshot, results, total);
                                    if (snapshot != null) secondLinePass.run(engine, snapshot, stop);
                                }
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            } catch (Throwable ignored) {
                                // Best-effort second-line pass: never fail a completed review.
                            }
                        }
                    } finally {
                        secondLineDone.countDown();
                    }
                    if (postPass != null && !stop.get() && engine != null && engine.ready()) {
                        try {
                            if (deferredSecondLine) secondLineDone.await();
                            else workDone.await();
                            if (!stop.get()) {
                                Engine.Result[] snapshot = buildSnapshot(sharedSnapshot, results, total);
                                if (snapshot != null) postPass.run(engine, snapshot, stop);
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } catch (Throwable ignored) {
                            // Best-effort post-pass: never fail a completed review.
                        }
                    }
                    cleanExit = !stop.get();
                } finally {
                    if (engine != null) {
                        if (pooled && cleanExit && engine.ready()) releaseLocal(engine, lite, workerHashMb);
                        else engine.quit();
                    }
                }
            }, "MorpheFishnet" + w);
            workers[w].start();
        }

        try {
            float pass1Cap = (deferredSecondLine || postPass != null) ? 0.92f : 1f;
            for (Thread worker : workers) {
                while (worker.isAlive()) {
                    progress.searched(Math.min(pass1Cap, (float) searched.get() / total * pass1Cap));
                    worker.join(POLL_MS);
                }
            }
        } catch (Throwable stopped) {
            stop.set(true);
            if (cloud != null) cloud.interrupt();
            for (Thread worker : workers) worker.interrupt();
            for (Thread worker : workers) worker.join();
            throw stopped;
        }
        stop.set(true);
        if (cloud != null) cloud.interrupt();
        Engine.Result[] out = sharedSnapshot[0];
        if (out == null) {
            out = new Engine.Result[total];
            for (int i = 0; i < total; i++) {
                Engine.Result result = results.get(i);
                if (result == null) {
                    throw new IOException(remote
                        ? "The computer's Stockfish did not answer: check the address, the token and that sf-bridge is running"
                        : "Stockfish could not analyse the game");
                }
                out[i] = result;
            }
        }
        progress.searched(1f);
        return out;
    }

    private static Engine.Result[] buildSnapshot(Engine.Result[][] holder,
                                                 AtomicReferenceArray<Engine.Result> results, int total) {
        synchronized (holder) {
            if (holder[0] != null) return holder[0];
            Engine.Result[] snapshot = new Engine.Result[total];
            for (int i = 0; i < total; i++) {
                snapshot[i] = results.get(i);
                if (snapshot[i] == null) return null;
            }
            holder[0] = snapshot;
            return snapshot;
        }
    }

    /** Exact minimax identity for a single-legal-move ply whose successor is already evaluated. */
    private static Engine.Result forcedResult(String moveUci, String fen, Engine.Result after) {
        List<String> pv = new ArrayList<>(Math.min(8, after.pv.size() + 1));
        pv.add(moveUci);
        for (int i = 0; i < after.pv.size() && pv.size() < 8; i++) pv.add(after.pv.get(i));
        int mate = after.mate;
        float score = after.score;
        if (mate != 0) {
            boolean moverWhite = fen == null || fen.indexOf(" b ") < 0;
            if ((mate > 0) == moverWhite) {
                mate = mate > 0 ? mate + 1 : mate - 1;
            }
            score = mate > 0 ? Engine.MATE_SCORE - mate : -Engine.MATE_SCORE - mate;
        }
        return new Engine.Result(Collections.singletonList(moveUci), score, mate,
            after.depth, false, pv, new float[]{score});
    }

    private static Engine acquireLocal(Context context, boolean lite, int hashMb, boolean[] reusedOut) {
        List<Engine> stale = null;
        Engine reused = null;
        synchronized (POOL_LOCK) {
            MAIN.removeCallbacks(DRAIN_IDLE);
            if ((warmLite != lite || warmHashMb != hashMb) && !WARM_POOL.isEmpty()) {
                stale = new ArrayList<>(WARM_POOL);
                WARM_POOL.clear();
            }
            warmLite = lite;
            warmHashMb = hashMb;
            while (!WARM_POOL.isEmpty()) {
                Engine candidate = WARM_POOL.pollFirst();
                if (candidate.ready()) {
                    reused = candidate;
                    break;
                }
                if (stale == null) stale = new ArrayList<>();
                stale.add(candidate);
            }
        }
        if (stale != null) {
            for (Engine e : stale) e.quit();
        }
        if (reused != null) {
            reusedOut[0] = true;
            return reused;
        }
        reusedOut[0] = false;
        Engine fresh = new Engine(THREADS, hashMb, lite);
        return fresh.start(context) ? fresh : null;
    }

    private static void releaseLocal(Engine engine, boolean lite, int hashMb) {
        boolean kept = false;
        synchronized (POOL_LOCK) {
            if (warmLite == lite && warmHashMb == hashMb && WARM_POOL.size() < MAX_POOL) {
                WARM_POOL.addLast(engine);
                kept = true;
                MAIN.removeCallbacks(DRAIN_IDLE);
                MAIN.postDelayed(DRAIN_IDLE, WARM_IDLE_MS);
            }
        }
        if (!kept) engine.quit();
    }

    /**
     * fishnet's score for a position where the game is over (shakmaty's outcome), or null: the
     * side to move is mated, or it is a draw.
     */
    private static Engine.Result finished(String fen) {
        San.Outcome outcome = San.outcome(fen);
        if (outcome == San.Outcome.CHECKMATE) {
            boolean whiteToMove = !fen.contains(" b ");
            float score = whiteToMove ? -Engine.MATE_SCORE : Engine.MATE_SCORE;
            return new Engine.Result(new ArrayList<>(), score, 0, 0, true, new ArrayList<>(), new float[]{score});
        }
        boolean stalemate = outcome == San.Outcome.STALEMATE;
        if (stalemate || outcome == San.Outcome.INSUFFICIENT_MATERIAL) {
            return new Engine.Result(new ArrayList<>(), 0f, 0, 0, stalemate, new ArrayList<>(), new float[]{0f});
        }
        return null;
    }

    public static int defaultEngines(Context context) {
        return defaultEngines(context, GameReview.liteEngine());
    }

    /**
     * Engines side by side when the user has not picked: Full holds ~160 MB per process so stays
     * capped at 1-4 by RAM; Lite (~20 MB per process) scales up to 6 workers on 8-core >= 4 GB
     * phones while always leaving at least 2 cores free for smooth Android UI.
     */
    public static int defaultEngines(Context context, boolean lite) {
        long totalMb = 0;
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null) {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            totalMb = info.totalMem / (1024L * 1024L);
        }
        int cores = Runtime.getRuntime().availableProcessors();
        int byMemory;
        if (lite) {
            byMemory = (totalMb >= 4_000 && cores >= 8) ? Math.min(MAX_POOL, cores - 2)
                : totalMb >= 2_000 ? 4 : 2;
        } else {
            byMemory = totalMb >= 7_000 ? 4 : totalMb >= 5_000 ? 3 : totalMb >= 3_000 ? 2 : 1;
        }
        return Math.max(1, Math.min(cores, byMemory));
    }
}
