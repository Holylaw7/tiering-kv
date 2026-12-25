#!/usr/bin/env bash
set -euo pipefail

# Tiering-KV Long-Duration Steady-State & Crash-Recovery Soak Suite (Wave 11D / ADR-0402)
#
# Designed for resource-constrained slow-disk Linux hosts (e.g., 4 GB RAM / 2 vCPU / HDD VPS)
# with zero external client dependencies (requires only bash, curl, awk, and JDK 25 or Docker).
#
# Features:
#   1. Deterministic per-key content fingerprint verification (SOAKV1|keyId|seq|crc32c|body)
#      with Fail-Fast non-zero exit on any silent corruption, sequence regression, or data loss.
#   2. Periodic CSV telemetry (VmRSS, DirectBufferPool, JVM Direct, MemTable, SSTables,
#      compaction_throttled_ms_total, ops/s, P50/P99/P99.9, errors, corruptions).
#   3. Optional periodic SIGKILL (kill -9) crash injection followed by restart and full-keyspace
#      post-crash consistency verification.
#
# Example usage:
#   scripts/vps-soak-test.sh --duration 5m
#   scripts/vps-soak-test.sh --duration 24h --compaction-rate-mbps 20 --work-dir /opt/tiering-soak/run-24h
#   scripts/vps-soak-test.sh --duration 72h --crash-interval 1h --jar /opt/tiering-soak/tiering-server.jar

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

DURATION="5m"
JAR_PATH=""
DOCKER_IMAGE=""
WORK_DIR=""
PORT=16379
MGMT_PORT=19100
MEM_LIMIT_MB=256
JVM_XMS="1g"
JVM_XMX="1536m"
COMPACTION_RATE_MBPS="20"
FSYNC_POLICY="EVERY_SEC"
WAL_SHARDS=4
WAL_SEGMENT_MB=16
BLOCK_CACHE_BLOCKS=2048
KEYS=200000
VALUE_BYTES=2048
THREADS=8
WRITE_PCT=20
DELETE_PCT=5
SAMPLE_INTERVAL=10
CRASH_INTERVAL="0"
MIN_FREE_MB=2048
SKIP_DISK_CHECK=0

usage() {
    cat <<'EOF'
Usage: scripts/vps-soak-test.sh [options]

Options:
  --duration <dur>              Total soak duration, e.g. 45s, 5m, 24h, 72h (default: 5m)
  --jar <path>                  Path to shaded tiering-server/tiering-cluster JAR (auto-detected if omitted)
  --docker <image>              Run server via Docker image instead of local JAR
  --work-dir <dir>              Working directory for config, data, logs, CSV (default: /tmp/tiering-soak-<ts>)
  --port <port>                 RESP TCP port (default: 16379)
  --mgmt-port <port>            HTTP management/metrics port (default: 19100)
  --mem-limit-mb <mb>           Hot MemTable limit in MiB (default: 256)
  --xms <size>                  Server JVM -Xms (default: 1g)
  --xmx <size>                  Server JVM -Xmx (default: 1536m)
  --compaction-rate-mbps <n>    Compaction write rate limit in MB/s, 0=unlimited (default: 20)
  --fsync-policy <policy>       WAL fsync policy: EVERY_SEC | ALWAYS | NO (default: EVERY_SEC)
  --wal-shards <n>              WAL shard count, power of 2 (default: 4)
  --wal-segment-mb <mb>         WAL segment size in MiB (default: 16)
  --keys <n>                    Bounded keyspace size (default: 200000)
  --value-bytes <n>             Value payload bytes >= 96 (default: 2048)
  --threads <n>                 Concurrent driver threads (default: 8)
  --write-pct <n>               SET percentage 1..95 (default: 20)
  --delete-pct <n>              DEL percentage 0..50 (default: 5)
  --sample-interval <sec>       Metrics CSV sampling interval in seconds (default: 10)
  --crash-interval <dur>        Optional periodic kill -9 crash interval, 0=disabled (default: 0)
  --min-free-mb <mb>            Minimum required free disk MiB before starting (default: 2048)
  --skip-disk-check             Skip pre-flight disk free space guard
  -h, --help                    Show this help
EOF
}

parse_duration_sec() {
    local raw="$1"
    if [[ "$raw" =~ ^([0-9]+)$ ]]; then
        echo "${BASH_REMATCH[1]}"
    elif [[ "$raw" =~ ^([0-9]+)s$ ]]; then
        echo "${BASH_REMATCH[1]}"
    elif [[ "$raw" =~ ^([0-9]+)m$ ]]; then
        echo $(( ${BASH_REMATCH[1]} * 60 ))
    elif [[ "$raw" =~ ^([0-9]+)h$ ]]; then
        echo $(( ${BASH_REMATCH[1]} * 3600 ))
    elif [[ "$raw" =~ ^([0-9]+)d$ ]]; then
        echo $(( ${BASH_REMATCH[1]} * 86400 ))
    else
        echo "ERROR: invalid duration '$raw' (expected e.g. 45s, 5m, 24h, 72h)" >&2
        exit 2
    fi
}

while (($#)); do
    case "$1" in
        --duration) DURATION="${2:?missing value}"; shift 2 ;;
        --jar) JAR_PATH="${2:?missing value}"; shift 2 ;;
        --docker) DOCKER_IMAGE="${2:?missing value}"; shift 2 ;;
        --work-dir) WORK_DIR="${2:?missing value}"; shift 2 ;;
        --port) PORT="${2:?missing value}"; shift 2 ;;
        --mgmt-port) MGMT_PORT="${2:?missing value}"; shift 2 ;;
        --mem-limit-mb) MEM_LIMIT_MB="${2:?missing value}"; shift 2 ;;
        --xms) JVM_XMS="${2:?missing value}"; shift 2 ;;
        --xmx) JVM_XMX="${2:?missing value}"; shift 2 ;;
        --compaction-rate-mbps) COMPACTION_RATE_MBPS="${2:?missing value}"; shift 2 ;;
        --fsync-policy) FSYNC_POLICY="${2:?missing value}"; shift 2 ;;
        --wal-shards) WAL_SHARDS="${2:?missing value}"; shift 2 ;;
        --wal-segment-mb) WAL_SEGMENT_MB="${2:?missing value}"; shift 2 ;;
        --keys) KEYS="${2:?missing value}"; shift 2 ;;
        --value-bytes) VALUE_BYTES="${2:?missing value}"; shift 2 ;;
        --threads) THREADS="${2:?missing value}"; shift 2 ;;
        --write-pct) WRITE_PCT="${2:?missing value}"; shift 2 ;;
        --delete-pct) DELETE_PCT="${2:?missing value}"; shift 2 ;;
        --sample-interval) SAMPLE_INTERVAL="${2:?missing value}"; shift 2 ;;
        --crash-interval) CRASH_INTERVAL="${2:?missing value}"; shift 2 ;;
        --min-free-mb) MIN_FREE_MB="${2:?missing value}"; shift 2 ;;
        --skip-disk-check) SKIP_DISK_CHECK=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
done

DURATION_SEC=$(parse_duration_sec "$DURATION")
CRASH_INTERVAL_SEC=$(parse_duration_sec "$CRASH_INTERVAL")

if (( DURATION_SEC <= 0 )); then
    echo "ERROR: --duration must be > 0" >&2
    exit 2
fi
if (( VALUE_BYTES < 96 )); then
    echo "ERROR: --value-bytes must be >= 96" >&2
    exit 2
fi
if (( WRITE_PCT + DELETE_PCT > 100 )); then
    echo "ERROR: --write-pct + --delete-pct must be <= 100" >&2
    exit 2
fi

if ! command -v java >/dev/null 2>&1; then
    echo "ERROR: java (JDK 25+) is required in PATH" >&2
    exit 2
fi
if ! command -v curl >/dev/null 2>&1; then
    echo "ERROR: curl is required in PATH" >&2
    exit 2
fi

if [[ -z "$DOCKER_IMAGE" && -z "$JAR_PATH" ]]; then
    for candidate in \
        "$REPO_ROOT/tiering-server/target"/tiering-server-*-shaded.jar \
        "$REPO_ROOT/tiering-cluster/target"/tiering-cluster-*-shaded.jar \
        "$SCRIPT_DIR"/tiering-server*-shaded.jar \
        "$PWD"/tiering-server*-shaded.jar \
        "$PWD"/tiering-kv.jar; do
        if [[ -f "$candidate" ]]; then
            JAR_PATH="$candidate"
            break
        fi
    done
    if [[ -z "$JAR_PATH" ]]; then
        echo "ERROR: shaded server JAR not found; pass --jar <path> or --docker <image>" >&2
        exit 2
    fi
fi

if [[ -n "$JAR_PATH" && ! -f "$JAR_PATH" ]]; then
    echo "ERROR: JAR not found: $JAR_PATH" >&2
    exit 2
fi

if [[ -z "$WORK_DIR" ]]; then
    WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/tiering-soak.XXXXXXXX")"
    chmod 0700 "$WORK_DIR"
else
    if [[ -L "$WORK_DIR" ]]; then
        echo "ERROR: refusing symlink work directory: $WORK_DIR" >&2
        exit 2
    fi
    mkdir -p -m 0700 "$WORK_DIR"
fi
mkdir -p -m 0700 "$WORK_DIR/data" "$WORK_DIR/driver-classes"

# Pre-flight disk space guard so long runs never fill the VPS root filesystem
if (( SKIP_DISK_CHECK == 0 )); then
    FREE_MB=$(df -Pm "$WORK_DIR" | awk 'NR==2 {print $4}')
    if (( FREE_MB < MIN_FREE_MB )); then
        echo "ERROR: insufficient free disk space under $WORK_DIR: ${FREE_MB} MiB < ${MIN_FREE_MB} MiB required (pass --skip-disk-check to override)" >&2
        exit 2
    fi
fi

CFG_FILE="$WORK_DIR/soak-server.yaml"
SERVER_LOG="$WORK_DIR/server.log"
DRIVER_LOG="$WORK_DIR/driver.log"
CSV_FILE="$WORK_DIR/soak-metrics.csv"
STATS_FILE="$WORK_DIR/driver-stats.txt"
CRASH_SIGNAL="$WORK_DIR/crash.signal"
VERIFY_REQ="$WORK_DIR/verify.req"
VERIFY_DONE="$WORK_DIR/verify.done"
STOP_SIGNAL="$WORK_DIR/stop.signal"
DRIVER_SRC="$WORK_DIR/SoakDriver.java"
CONTAINER_NAME="tiering-soak-$$"

MEM_LIMIT_BYTES=$(( MEM_LIMIT_MB * 1024 * 1024 ))
WAL_SEGMENT_BYTES=$(( WAL_SEGMENT_MB * 1024 * 1024 ))
DATA_DIR_CFG="$WORK_DIR/data"
if [[ -n "$DOCKER_IMAGE" ]]; then
    DATA_DIR_CFG="/soak/data"
fi

cat > "$CFG_FILE" <<EOF
server:
  host: 127.0.0.1
  port: ${PORT}
  max-clients: 256
  timeout-seconds: 0
worker:
  shard-count: 8
  flush-workers: 1
  migration-workers: 2
memory:
  limit: ${MEM_LIMIT_BYTES}
wal:
  fsync-policy: ${FSYNC_POLICY}
  max-segment-bytes: ${WAL_SEGMENT_BYTES}
  shards: ${WAL_SHARDS}
  io-mode: auto
  preallocate: true
  batch-max-entries: 64
cache:
  block-size: ${BLOCK_CACHE_BLOCKS}
  hotkey-window-ms: 1000
  hotkey-threshold: 1000
  max-hot-keys: 1024
  hotkey-cache-ttl-ms: 500
  eviction-decay-interval-ms: 60000
  max-evictions-per-cycle: 1024
  eviction-policy: sampled-lfu
  eviction-samples: 16
tiering:
  low-watermark: 0.65
  high-watermark: 0.80
  critical-watermark: 0.92
  backpressure-timeout-ms: 5000
  drain-timeout-ms: 5000
storage:
  data-dir: ${DATA_DIR_CFG}
  sstable-format-version: 2
  sstable-compression: lz4
  sstable-restart-interval: 8
  cold-zero-copy: true
  compaction-rate-limit-mbps: ${COMPACTION_RATE_MBPS}
observability:
  management-port: ${MGMT_PORT}
  slowlog-threshold-micros: 50000
  slowlog-max-len: 128
EOF

# Write embedded pure-JDK RESP2 fingerprint soak & crash-recovery driver
cat > "$DRIVER_SRC" <<'JAVA_EOF'
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.CRC32C;

public final class SoakDriver {

    private static final int EXIT_CORRUPTION = 42;
    private static final int EXIT_UNEXPECTED_ERROR = 43;
    private static final int LAT_BUCKETS = 4096;

    // Disjoint per-key ownership (keyId % threads == workerId): zero cross-thread races
    private final String host;
    private final int port;
    private final int keys;
    private final int valueBytes;
    private final int threads;
    private final int writePct;
    private final int deletePct;
    private final String fsyncPolicy;
    private final Path workDir;
    private final Path statsFile;
    private final Path crashSignal;
    private final Path verifyReq;
    private final Path verifyDone;
    private final Path stopSignal;

    // ackedSeq[k] > 0 => live SET seq; ackedSeq[k] < 0 => deleted at seq (-ackedSeq); 0 => untouched
    private final long[] ackedSeq;
    // maxAttemptedSeq[k]: highest seq sent before/during a crash window
    private final long[] maxAttemptedSeq;
    // ackedTimeMs[k]: wall-clock ms when ackedSeq[k] was confirmed
    private final long[] ackedTimeMs;
    // preCrashAckedSeq[k]: last seq confirmed BEFORE the WAL fsync durability window
    private final long[] durableSeq;

    private final LongAdder totalOps = new LongAdder();
    private final LongAdder totalReads = new LongAdder();
    private final LongAdder totalWrites = new LongAdder();
    private final LongAdder totalDeletes = new LongAdder();
    private final LongAdder totalErrors = new LongAdder();
    private final LongAdder totalCorruptions = new LongAdder();
    private final LongAdder intervalOps = new LongAdder();
    private final AtomicLong[] latencyHist = new AtomicLong[LAT_BUCKETS];

    private final AtomicBoolean fatalAbort = new AtomicBoolean(false);
    private final AtomicInteger fatalCode = new AtomicInteger(0);
    private final AtomicBoolean pausedForCrash = new AtomicBoolean(false);
    private final AtomicInteger pausedWorkers = new AtomicInteger(0);

    private SoakDriver(
            String host, int port, int keys, int valueBytes, int threads,
            int writePct, int deletePct, String fsyncPolicy, Path workDir) {
        this.host = host;
        this.port = port;
        this.keys = keys;
        this.valueBytes = valueBytes;
        this.threads = threads;
        this.writePct = writePct;
        this.deletePct = deletePct;
        this.fsyncPolicy = fsyncPolicy.toUpperCase(Locale.ROOT);
        this.workDir = workDir;
        this.statsFile = workDir.resolve("driver-stats.txt");
        this.crashSignal = workDir.resolve("crash.signal");
        this.verifyReq = workDir.resolve("verify.req");
        this.verifyDone = workDir.resolve("verify.done");
        this.stopSignal = workDir.resolve("stop.signal");
        this.ackedSeq = new long[keys];
        this.maxAttemptedSeq = new long[keys];
        this.ackedTimeMs = new long[keys];
        this.durableSeq = new long[keys];
        for (int i = 0; i < LAT_BUCKETS; i++) {
            latencyHist[i] = new AtomicLong();
        }
    }

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        int keys = Integer.parseInt(args[2]);
        int valueBytes = Integer.parseInt(args[3]);
        int threads = Integer.parseInt(args[4]);
        int writePct = Integer.parseInt(args[5]);
        int deletePct = Integer.parseInt(args[6]);
        String fsyncPolicy = args[7];
        Path workDir = Path.of(args[8]);

        SoakDriver driver = new SoakDriver(
                host, port, keys, valueBytes, threads, writePct, deletePct, fsyncPolicy, workDir);
        int code = driver.run();
        System.exit(code);
    }

    private int run() throws Exception {
        System.out.printf(Locale.ROOT,
                "[%s] SoakDriver starting: host=%s:%d keys=%d valueBytes=%d threads=%d write=%d%% del=%d%% fsync=%s%n",
                Instant.now(), host, port, keys, valueBytes, threads, writePct, deletePct, fsyncPolicy);
        System.out.flush();

        // Warmup seed: populate an initial slice so both hot & cold layers receive reads quickly
        int seedKeys = Math.min(keys, Math.max(2000, keys / 10));
        seedInitialKeys(seedKeys);
        if (fatalAbort.get()) {
            return fatalCode.get();
        }

        Thread statsThread = new Thread(this::statsLoop, "soak-stats");
        statsThread.setDaemon(true);
        statsThread.start();

        Thread coordinatorThread = new Thread(this::crashCoordinatorLoop, "soak-crash-coord");
        coordinatorThread.setDaemon(true);
        coordinatorThread.start();

        CountDownLatch done = new CountDownLatch(threads);
        for (int w = 0; w < threads; w++) {
            final int workerId = w;
            Thread t = new Thread(() -> workerLoop(workerId, done), "soak-worker-" + workerId);
            t.start();
        }

        while (!done.await(500, TimeUnit.MILLISECONDS)) {
            if (fatalAbort.get()) {
                break;
            }
        }
        writeStatsSnapshot(1.0);

        if (fatalAbort.get()) {
            System.err.printf(Locale.ROOT, "[%s] SoakDriver ABORTED with code=%d errors=%d corruptions=%d%n",
                    Instant.now(), fatalCode.get(), totalErrors.sum(), totalCorruptions.sum());
            return fatalCode.get();
        }

        // Final steady-state spot verification across sampled keys before exit
        verifyAllTouchedKeys(false, System.currentTimeMillis());
        if (fatalAbort.get()) {
            return fatalCode.get();
        }
        System.out.printf(Locale.ROOT,
                "[%s] SoakDriver COMPLETED CLEANLY: totalOps=%d reads=%d writes=%d deletes=%d errors=%d corruptions=%d%n",
                Instant.now(), totalOps.sum(), totalReads.sum(), totalWrites.sum(), totalDeletes.sum(),
                totalErrors.sum(), totalCorruptions.sum());
        return 0;
    }

    private void seedInitialKeys(int seedKeys) {
        long t0 = System.nanoTime();
        try (RespConn conn = new RespConn(host, port)) {
            for (int id = 0; id < seedKeys && !Files.exists(stopSignal) && !fatalAbort.get(); id++) {
                byte[] key = keyBytes(id);
                long seq = 1L;
                byte[] val = buildValue(id, seq, valueBytes);
                maxAttemptedSeq[id] = seq;
                conn.set(key, val);
                long now = System.currentTimeMillis();
                ackedSeq[id] = seq;
                durableSeq[id] = seq;
                ackedTimeMs[id] = now;
                totalWrites.increment();
                totalOps.increment();
                intervalOps.increment();
            }
            double sec = (System.nanoTime() - t0) / 1e9;
            System.out.printf(Locale.ROOT, "[%s] Seeded %d keys in %.2fs%n", Instant.now(), seedKeys, sec);
            System.out.flush();
        } catch (Throwable ex) {
            failFast(EXIT_UNEXPECTED_ERROR, "Seed failed: " + ex);
        }
    }

    private void crashCoordinatorLoop() {
        while (!fatalAbort.get() && !Files.exists(stopSignal)) {
            try {
                if (Files.exists(crashSignal) && !pausedForCrash.get()) {
                    pausedForCrash.set(true);
                }
                if (Files.exists(verifyReq)) {
                    pausedForCrash.set(true);
                    long waitStart = System.currentTimeMillis();
                    while (pausedWorkers.get() < threads && !fatalAbort.get()
                            && System.currentTimeMillis() - waitStart < 30_000L) {
                        Thread.sleep(20L);
                    }
                    if (fatalAbort.get()) {
                        return;
                    }
                    long crashEpochMs = System.currentTimeMillis();
                    try {
                        String rawTs = Files.readString(verifyReq).trim();
                        if (!rawTs.isEmpty()) {
                            crashEpochMs = Long.parseLong(rawTs);
                        }
                    } catch (Exception ignored) {
                    }
                    verifyAllTouchedKeys(true, crashEpochMs);
                    if (fatalAbort.get()) {
                        return;
                    }
                    Files.deleteIfExists(verifyReq);
                    Files.writeString(verifyDone, "OK\n");
                    pausedForCrash.set(false);
                }
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable ex) {
                failFast(EXIT_UNEXPECTED_ERROR, "Crash coordinator failed: " + ex);
                return;
            }
        }
    }

    private void workerLoop(int workerId, CountDownLatch done) {
        SplittableRandom rng = new SplittableRandom(0x50A4_11D0L + workerId * 9973L);
        RespConn conn = null;
        try {
            while (!fatalAbort.get() && !Files.exists(stopSignal)) {
                if (pausedForCrash.get() || Files.exists(crashSignal) || Files.exists(verifyReq)) {
                    closeQuietly(conn);
                    conn = null;
                    pausedWorkers.incrementAndGet();
                    try {
                        while ((pausedForCrash.get() || Files.exists(crashSignal) || Files.exists(verifyReq))
                                && !fatalAbort.get() && !Files.exists(stopSignal)) {
                            Thread.sleep(25L);
                        }
                    } finally {
                        pausedWorkers.decrementAndGet();
                    }
                    continue;
                }
                if (conn == null) {
                    try {
                        conn = new RespConn(host, port);
                    } catch (IOException ex) {
                        if (pausedForCrash.get() || Files.exists(crashSignal)
                                || Files.exists(verifyReq) || Files.exists(stopSignal)) {
                            continue;
                        }
                        totalErrors.increment();
                        failFast(EXIT_UNEXPECTED_ERROR, "Worker-" + workerId + " connect failed: " + ex);
                        return;
                    }
                }

                // Choose a key owned exclusively by this worker (80% skewed hot/warm band, 20% full keyspace)
                int strideCount = (keys - 1 - workerId) / threads + 1;
                int slot;
                if (rng.nextInt(100) < 80) {
                    int hotBand = Math.max(1, strideCount / 4);
                    slot = rng.nextInt(hotBand);
                } else {
                    slot = rng.nextInt(strideCount);
                }
                int keyId = workerId + slot * threads;
                if (keyId >= keys) {
                    keyId = workerId;
                }
                byte[] key = keyBytes(keyId);
                int roll = rng.nextInt(100);
                long opStart = System.nanoTime();
                try {
                    if (roll < writePct) {
                        long nextSeq = Math.abs(maxAttemptedSeq[keyId]) + 1L;
                        byte[] val = buildValue(keyId, nextSeq, valueBytes);
                        long prevAcked = ackedSeq[keyId];
                        long prevTime = ackedTimeMs[keyId];
                        maxAttemptedSeq[keyId] = nextSeq;
                        conn.set(key, val);
                        long now = System.currentTimeMillis();
                        if (prevTime > 0L && now - prevTime > 3000L) {
                            durableSeq[keyId] = prevAcked;
                        }
                        ackedSeq[keyId] = nextSeq;
                        ackedTimeMs[keyId] = now;
                        totalWrites.increment();
                    } else if (roll < writePct + deletePct) {
                        long nextSeq = Math.abs(maxAttemptedSeq[keyId]) + 1L;
                        long prevAcked = ackedSeq[keyId];
                        long prevTime = ackedTimeMs[keyId];
                        maxAttemptedSeq[keyId] = nextSeq;
                        conn.del(key);
                        long now = System.currentTimeMillis();
                        if (prevTime > 0L && now - prevTime > 3000L) {
                            durableSeq[keyId] = prevAcked;
                        }
                        ackedSeq[keyId] = -nextSeq;
                        ackedTimeMs[keyId] = now;
                        totalDeletes.increment();
                    } else {
                        byte[] got = conn.get(key);
                        long expected = ackedSeq[keyId];
                        verifySteadyStateRead(keyId, expected, got);
                        totalReads.increment();
                    }
                    long latMicros = Math.max(0L, (System.nanoTime() - opStart) / 1000L);
                    recordLatencyMicros(latMicros);
                    totalOps.increment();
                    intervalOps.increment();
                } catch (IOException ioEx) {
                    closeQuietly(conn);
                    conn = null;
                    if (pausedForCrash.get() || Files.exists(crashSignal)
                            || Files.exists(verifyReq) || Files.exists(stopSignal)) {
                        // Expected disconnect during injected SIGKILL crash window
                        continue;
                    }
                    totalErrors.increment();
                    failFast(EXIT_UNEXPECTED_ERROR,
                            "Unexpected server disconnect/IO error on worker-" + workerId + ": " + ioEx);
                    return;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            totalErrors.increment();
            failFast(EXIT_UNEXPECTED_ERROR, "Worker-" + workerId + " fatal exception: " + t);
        } finally {
            closeQuietly(conn);
            done.countDown();
        }
    }

    private void verifySteadyStateRead(int keyId, long expectedSignedSeq, byte[] got) {
        if (expectedSignedSeq <= 0L) {
            if (got != null) {
                totalCorruptions.increment();
                failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                        "CORRUPTION(unexpected-present): key=soak:k:%07d expected=nil(acked=%d) gotLen=%d preview=%s",
                        keyId, expectedSignedSeq, got.length, preview(got)));
            }
            return;
        }
        if (got == null) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(missing-live-key): key=soak:k:%07d expectedSeq=%d got=nil",
                    keyId, expectedSignedSeq));
            return;
        }
        long parsedSeq = validateFingerprintOrAbort(keyId, got, "steady-read");
        if (parsedSeq < 0L) {
            return;
        }
        if (parsedSeq != expectedSignedSeq) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(seq-mismatch): key=soak:k:%07d expectedSeq=%d actualSeq=%d",
                    keyId, expectedSignedSeq, parsedSeq));
        }
    }

    private void verifyAllTouchedKeys(boolean afterCrash, long crashEpochMs) {
        long t0 = System.nanoTime();
        long checked = 0L;
        long liveVerified = 0L;
        long nilVerified = 0L;
        long fsyncWindowSkips = 0L;
        // For ALWAYS fsync, 0ms window (100% confirmed keys must survive);
        // for EVERY_SEC, keys confirmed >= 3500ms prior to SIGKILL must be durable on disk.
        long durabilityMarginMs = "ALWAYS".equals(fsyncPolicy) ? 0L : 3500L;
        try (RespConn conn = new RespConn(host, port)) {
            for (int id = 0; id < keys && !fatalAbort.get(); id++) {
                long ack = ackedSeq[id];
                long maxAttempt = maxAttemptedSeq[id];
                if (ack == 0L && maxAttempt == 0L) {
                    continue;
                }
                byte[] got = conn.get(keyBytes(id));
                checked++;

                if (got != null) {
                    long actualSeq = validateFingerprintOrAbort(id, got, afterCrash ? "post-crash" : "final-verify");
                    if (actualSeq < 0L) {
                        return;
                    }
                    if (actualSeq > maxAttempt) {
                        totalCorruptions.increment();
                        failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                "CORRUPTION(future-seq): key=soak:k:%07d actualSeq=%d maxAttempted=%d",
                                id, actualSeq, maxAttempt));
                        return;
                    }
                    if (!afterCrash) {
                        if (ack <= 0L || actualSeq != ack) {
                            totalCorruptions.increment();
                            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                    "CORRUPTION(final-mismatch): key=soak:k:%07d expectedAck=%d actualSeq=%d",
                                    id, ack, actualSeq));
                            return;
                        }
                    } else {
                        boolean mustBeDurable = (ackedTimeMs[id] > 0L)
                                && (crashEpochMs - ackedTimeMs[id] >= durabilityMarginMs)
                                && (Math.abs(ack) == maxAttempt);
                        if (mustBeDurable && ack < 0L) {
                            totalCorruptions.increment();
                            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                    "CORRUPTION(resurrected-delete-after-crash): key=soak:k:%07d ackDel=%d actualSeq=%d ageMs=%d",
                                    id, ack, actualSeq, crashEpochMs - ackedTimeMs[id]));
                            return;
                        }
                        if (mustBeDurable && ack > 0L && actualSeq < ack) {
                            totalCorruptions.increment();
                            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                    "CORRUPTION(seq-regression-after-crash): key=soak:k:%07d expectedSeq=%d actualSeq=%d ageMs=%d",
                                    id, ack, actualSeq, crashEpochMs - ackedTimeMs[id]));
                            return;
                        }
                        // Resync in-memory expectation to actual recovered post-crash state
                        ackedSeq[id] = actualSeq;
                        maxAttemptedSeq[id] = actualSeq;
                        durableSeq[id] = actualSeq;
                        ackedTimeMs[id] = System.currentTimeMillis();
                    }
                    liveVerified++;
                } else {
                    if (!afterCrash) {
                        if (ack > 0L) {
                            totalCorruptions.increment();
                            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                    "CORRUPTION(final-missing): key=soak:k:%07d expectedSeq=%d got=nil", id, ack));
                            return;
                        }
                    } else {
                        boolean mustBeDurable = (ackedTimeMs[id] > 0L)
                                && (crashEpochMs - ackedTimeMs[id] >= durabilityMarginMs)
                                && (ack > 0L)
                                && (ack == maxAttempt);
                        if (mustBeDurable) {
                            totalCorruptions.increment();
                            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                                    "CORRUPTION(durable-key-lost-after-crash): key=soak:k:%07d expectedSeq=%d ageMs=%d fsync=%s",
                                    id, ack, crashEpochMs - ackedTimeMs[id], fsyncPolicy));
                            return;
                        }
                        if (ack > 0L) {
                            fsyncWindowSkips++;
                        }
                        // Resync to actual recovered nil state
                        ackedSeq[id] = 0L;
                        maxAttemptedSeq[id] = Math.max(maxAttempt, 0L);
                        durableSeq[id] = 0L;
                        ackedTimeMs[id] = System.currentTimeMillis();
                    }
                    nilVerified++;
                }
            }
            double sec = (System.nanoTime() - t0) / 1e9;
            System.out.printf(Locale.ROOT,
                    "[%s] %s OK: checked=%d live=%d nil=%d withinFsyncWindow=%d elapsed=%.2fs corruptions=0%n",
                    Instant.now(), afterCrash ? "CRASH_VERIFY" : "FINAL_VERIFY",
                    checked, liveVerified, nilVerified, fsyncWindowSkips, sec);
            System.out.flush();
        } catch (Throwable ex) {
            totalErrors.increment();
            failFast(EXIT_UNEXPECTED_ERROR, "Verification failed: " + ex);
        }
    }

    private long validateFingerprintOrAbort(int expectedKeyId, byte[] raw, String phase) {
        if (raw.length != valueBytes) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s length): key=soak:k:%07d expectedLen=%d actualLen=%d preview=%s",
                    phase, expectedKeyId, valueBytes, raw.length, preview(raw)));
            return -1L;
        }
        // Parse header: SOAKV1|<keyId>|<seq>|<crcHex>|
        int p1 = indexOfByte(raw, (byte) '|', 0, 64);
        int p2 = p1 < 0 ? -1 : indexOfByte(raw, (byte) '|', p1 + 1, 64);
        int p3 = p2 < 0 ? -1 : indexOfByte(raw, (byte) '|', p2 + 1, 64);
        int p4 = p3 < 0 ? -1 : indexOfByte(raw, (byte) '|', p3 + 1, 80);
        if (p1 < 0 || p2 < 0 || p3 < 0 || p4 < 0) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s bad-header): key=soak:k:%07d preview=%s",
                    phase, expectedKeyId, preview(raw)));
            return -1L;
        }
        String magic = new String(raw, 0, p1, StandardCharsets.US_ASCII);
        if (!"SOAKV1".equals(magic)) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s bad-magic): key=soak:k:%07d magic=%s",
                    phase, expectedKeyId, magic));
            return -1L;
        }
        int actualKeyId;
        long actualSeq;
        long expectedCrc;
        try {
            actualKeyId = Integer.parseInt(new String(raw, p1 + 1, p2 - p1 - 1, StandardCharsets.US_ASCII));
            actualSeq = Long.parseLong(new String(raw, p2 + 1, p3 - p2 - 1, StandardCharsets.US_ASCII));
            expectedCrc = Long.parseUnsignedLong(new String(raw, p3 + 1, p4 - p3 - 1, StandardCharsets.US_ASCII), 16);
        } catch (NumberFormatException ex) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s header-parse): key=soak:k:%07d preview=%s",
                    phase, expectedKeyId, preview(raw)));
            return -1L;
        }
        if (actualKeyId != expectedKeyId) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s key-swap): expectedKeyId=%d actualKeyId=%d seq=%d",
                    phase, expectedKeyId, actualKeyId, actualSeq));
            return -1L;
        }
        CRC32C crc = new CRC32C();
        crc.update(raw, 0, p3);
        crc.update(raw, p4 + 1, raw.length - (p4 + 1));
        long actualCrc = crc.getValue();
        if (actualCrc != expectedCrc) {
            totalCorruptions.increment();
            failFast(EXIT_CORRUPTION, String.format(Locale.ROOT,
                    "CORRUPTION(%s crc32c-mismatch): key=soak:k:%07d seq=%d expectedCrc=%08x actualCrc=%08x",
                    phase, expectedKeyId, actualSeq, expectedCrc, actualCrc));
            return -1L;
        }
        return actualSeq;
    }

    private static byte[] buildValue(int keyId, long seq, int totalBytes) {
        String prefix = "SOAKV1|" + keyId + "|" + seq + "|";
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.US_ASCII);
        // Reserve 9 bytes for "XXXXXXXX|"
        int bodyStart = prefixBytes.length + 9;
        byte[] out = new byte[totalBytes];
        System.arraycopy(prefixBytes, 0, out, 0, prefixBytes.length);
        // Fill body with deterministic mixed entropy (high-entropy bytes so LZ4 still yields substantial SSTables)
        long state = ((long) keyId * 0x9E3779B97F4A7C15L) ^ (seq * 0xBF58476D1CE4E5B9L) ^ 0x94D049BB133111EBL;
        for (int i = bodyStart; i < totalBytes; i++) {
            state ^= (state >>> 30);
            state *= 0xBF58476D1CE4E5B9L;
            state ^= (state >>> 27);
            state *= 0x94D049BB133111EBL;
            state ^= (state >>> 31);
            // Printable ASCII range [33..126] avoids any control char ambiguity in logs while keeping high entropy
            out[i] = (byte) (33 + (int) (Long.remainderUnsigned(state, 94L)));
        }
        CRC32C crc = new CRC32C();
        crc.update(out, 0, prefixBytes.length - 1); // SOAKV1|<keyId>|<seq>
        crc.update(out, bodyStart, totalBytes - bodyStart);
        String crcHex = String.format(Locale.ROOT, "%08x|", crc.getValue());
        byte[] crcBytes = crcHex.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(crcBytes, 0, out, prefixBytes.length, 9);
        return out;
    }

    private static byte[] keyBytes(int keyId) {
        return String.format(Locale.ROOT, "soak:k:%07d", keyId).getBytes(StandardCharsets.US_ASCII);
    }

    private static int indexOfByte(byte[] arr, byte target, int from, int maxEnd) {
        int lim = Math.min(arr.length, maxEnd);
        for (int i = from; i < lim; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private static String preview(byte[] raw) {
        int len = Math.min(raw.length, 64);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            int b = raw[i] & 0xFF;
            sb.append((b >= 32 && b < 127) ? (char) b : '.');
        }
        return sb.toString();
    }

    private void recordLatencyMicros(long micros) {
        int idx;
        if (micros < 1000L) {
            idx = (int) micros; // 0..999 us (1 us resolution)
        } else if (micros < 10_000L) {
            idx = 1000 + (int) ((micros - 1000L) / 10L); // 1..10 ms (10 us resolution) -> 1000..1899
        } else if (micros < 100_000L) {
            idx = 1900 + (int) ((micros - 10_000L) / 100L); // 10..100 ms (100 us resolution) -> 1900..2799
        } else {
            idx = Math.min(LAT_BUCKETS - 1, 2800 + (int) ((micros - 100_000L) / 1000L)); // 100ms..1.4s+
        }
        latencyHist[idx].incrementAndGet();
    }

    private static double bucketToMillis(int idx) {
        if (idx < 1000) {
            return idx / 1000.0;
        }
        if (idx < 1900) {
            return (1000L + (idx - 1000L) * 10L) / 1000.0;
        }
        if (idx < 2800) {
            return (10_000L + (idx - 1900L) * 100L) / 1000.0;
        }
        return (100_000L + (idx - 2800L) * 1000L) / 1000.0;
    }

    private void statsLoop() {
        long lastTs = System.nanoTime();
        while (!fatalAbort.get() && !Files.exists(stopSignal)) {
            try {
                Thread.sleep(1000L);
                long now = System.nanoTime();
                double sec = Math.max(0.001, (now - lastTs) / 1e9);
                lastTs = now;
                writeStatsSnapshot(sec);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException ignored) {
            }
        }
    }

    private void writeStatsSnapshot(double elapsedSec) throws IOException {
        long opsDelta = intervalOps.sumThenReset();
        double opsPerSec = opsDelta / elapsedSec;
        long[] snap = new long[LAT_BUCKETS];
        long total = 0L;
        for (int i = 0; i < LAT_BUCKETS; i++) {
            long c = latencyHist[i].getAndSet(0L);
            snap[i] = c;
            total += c;
        }
        double p50 = percentileMs(snap, total, 0.50);
        double p99 = percentileMs(snap, total, 0.99);
        double p999 = percentileMs(snap, total, 0.999);
        String line = String.format(Locale.ROOT,
                "%.1f %d %.3f %.3f %.3f %d %d%n",
                opsPerSec, totalOps.sum(), p50, p99, p999, totalErrors.sum(), totalCorruptions.sum());
        Path tmp = workDir.resolve("driver-stats.txt.tmp");
        Files.writeString(tmp, line);
        Files.move(tmp, statsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static double percentileMs(long[] hist, long total, double q) {
        if (total == 0L) {
            return 0.0;
        }
        long target = Math.max(1L, (long) Math.ceil(total * q));
        long acc = 0L;
        for (int i = 0; i < hist.length; i++) {
            acc += hist[i];
            if (acc >= target) {
                return bucketToMillis(i);
            }
        }
        return bucketToMillis(hist.length - 1);
    }

    private void failFast(int code, String message) {
        if (fatalAbort.compareAndSet(false, true)) {
            fatalCode.set(code);
            System.err.printf(Locale.ROOT, "[%s] FATAL(code=%d): %s%n", Instant.now(), code, message);
            System.err.flush();
        }
    }

    private static void closeQuietly(RespConn conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class RespConn implements AutoCloseable {
        private static final byte[] CMD_GET = "*2\r\n$3\r\nGET\r\n".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] CMD_SET = "*3\r\n$3\r\nSET\r\n".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] CMD_DEL = "*2\r\n$3\r\nDEL\r\n".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] CRLF = new byte[]{'\r', '\n'};

        private final Socket socket;
        private final BufferedInputStream in;
        private final BufferedOutputStream out;

        RespConn(String host, int port) throws IOException {
            this.socket = new Socket();
            this.socket.setTcpNoDelay(true);
            this.socket.setSoTimeout(15_000);
            this.socket.connect(new InetSocketAddress(host, port), 5_000);
            this.in = new BufferedInputStream(socket.getInputStream(), 32 * 1024);
            this.out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
        }

        void set(byte[] key, byte[] val) throws IOException {
            out.write(CMD_SET);
            writeBulk(key);
            writeBulk(val);
            out.flush();
            int type = readByte();
            String line = readLine();
            if (type != '+' || !"OK".equals(line)) {
                throw new IOException("SET unexpected reply: " + (char) type + line);
            }
        }

        long del(byte[] key) throws IOException {
            out.write(CMD_DEL);
            writeBulk(key);
            out.flush();
            int type = readByte();
            String line = readLine();
            if (type != ':') {
                throw new IOException("DEL unexpected reply: " + (char) type + line);
            }
            return Long.parseLong(line);
        }

        byte[] get(byte[] key) throws IOException {
            out.write(CMD_GET);
            writeBulk(key);
            out.flush();
            int type = readByte();
            if (type == '-') {
                throw new IOException("GET error reply: -" + readLine());
            }
            if (type != '$') {
                throw new IOException("GET unexpected type: " + (char) type + " " + readLine());
            }
            int len = Integer.parseInt(readLine());
            if (len < 0) {
                return null;
            }
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(buf, off, len - off);
                if (r < 0) {
                    throw new EOFException("EOF reading bulk body");
                }
                off += r;
            }
            int cr = readByte();
            int lf = readByte();
            if (cr != '\r' || lf != '\n') {
                throw new IOException("Missing CRLF after bulk payload");
            }
            return buf;
        }

        private void writeBulk(byte[] data) throws IOException {
            out.write('$');
            out.write(Integer.toString(data.length).getBytes(StandardCharsets.US_ASCII));
            out.write(CRLF);
            out.write(data);
            out.write(CRLF);
        }

        private int readByte() throws IOException {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("EOF");
            }
            return b;
        }

        private String readLine() throws IOException {
            StringBuilder sb = new StringBuilder(32);
            while (true) {
                int b = readByte();
                if (b == '\r') {
                    int lf = readByte();
                    if (lf != '\n') {
                        throw new IOException("Expected LF after CR");
                    }
                    return sb.toString();
                }
                sb.append((char) b);
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
JAVA_EOF

# Compile driver once if javac is available (faster startup & lower driver memory on 4 GB VPS)
DRIVER_CMD=(java -Xms64m -Xmx256m)
if command -v javac >/dev/null 2>&1; then
    javac -d "$WORK_DIR/driver-classes" "$DRIVER_SRC"
    DRIVER_CMD+=(-cp "$WORK_DIR/driver-classes" SoakDriver)
else
    DRIVER_CMD+=("$DRIVER_SRC")
fi

SERVER_PID=""
DRIVER_PID=""
DOCKER_STARTED=0

stop_server_graceful() {
    if [[ -n "$DOCKER_IMAGE" ]]; then
        if (( DOCKER_STARTED == 1 )); then
            docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
            DOCKER_STARTED=0
        fi
        return
    fi
    if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
        kill -TERM "$SERVER_PID" 2>/dev/null || true
        for _ in $(seq 1 50); do
            if ! kill -0 "$SERVER_PID" 2>/dev/null; then
                break
            fi
            sleep 0.2
        done
        kill -KILL "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    SERVER_PID=""
}

kill_server_hard() {
    if [[ -n "$DOCKER_IMAGE" ]]; then
        docker kill --signal=KILL "$CONTAINER_NAME" >/dev/null 2>&1 || true
        docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
        DOCKER_STARTED=0
        return
    fi
    if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
        kill -KILL "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    SERVER_PID=""
}

cleanup() {
    touch "$STOP_SIGNAL" 2>/dev/null || true
    if [[ -n "$DRIVER_PID" ]] && kill -0 "$DRIVER_PID" 2>/dev/null; then
        for _ in $(seq 1 25); do
            if ! kill -0 "$DRIVER_PID" 2>/dev/null; then
                break
            fi
            sleep 0.2
        done
        kill -KILL "$DRIVER_PID" 2>/dev/null || true
        wait "$DRIVER_PID" 2>/dev/null || true
    fi
    stop_server_graceful
}
trap cleanup EXIT INT TERM

start_server() {
    local arena_max="${MALLOC_ARENA_MAX:-2}"
    if [[ -n "$DOCKER_IMAGE" ]]; then
        docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
        docker run -d --name "$CONTAINER_NAME" --network host \
            -v "$WORK_DIR:/soak" \
            -e "MALLOC_ARENA_MAX=${arena_max}" \
            -e "JAVA_OPTS=-XX:+UseZGC -Xms${JVM_XMS} -Xmx${JVM_XMX} -Dio.netty.allocator.type=pooled --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow" \
            "$DOCKER_IMAGE" --config /soak/soak-server.yaml >> "$SERVER_LOG" 2>&1
        DOCKER_STARTED=1
        SERVER_PID=$(docker inspect -f '{{.State.Pid}}' "$CONTAINER_NAME" 2>/dev/null || echo "")
    else
        MALLOC_ARENA_MAX="${arena_max}" java -XX:+UseZGC -Xms"${JVM_XMS}" -Xmx"${JVM_XMX}" \
            -Dio.netty.allocator.type=pooled \
            --enable-native-access=ALL-UNNAMED \
            --sun-misc-unsafe-memory-access=allow \
            -jar "$JAR_PATH" --config "$CFG_FILE" >> "$SERVER_LOG" 2>&1 &
        SERVER_PID=$!
    fi
    for _ in $(seq 1 240); do
        if curl -fsS "http://127.0.0.1:${MGMT_PORT}/readyz" >/dev/null 2>&1 \
                && (exec 3<>/dev/tcp/127.0.0.1/"${PORT}" && exec 3>&-) 2>/dev/null; then
            return 0
        fi
        if [[ -z "$DOCKER_IMAGE" ]] && ! kill -0 "$SERVER_PID" 2>/dev/null; then
            echo "ERROR: server exited before becoming ready; tail of $SERVER_LOG:" >&2
            tail -n 40 "$SERVER_LOG" >&2 || true
            return 1
        fi
        sleep 0.25
    done
    echo "ERROR: timed out waiting for server /readyz on port $MGMT_PORT" >&2
    tail -n 40 "$SERVER_LOG" >&2 || true
    return 1
}

server_alive() {
    if [[ -n "$DOCKER_IMAGE" ]]; then
        [[ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER_NAME" 2>/dev/null || echo false)" == "true" ]]
    else
        [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null
    fi
}

read_rss_kib() {
    local pid="$SERVER_PID"
    if [[ -n "$pid" && -r "/proc/${pid}/status" ]]; then
        awk '/^VmRSS:/ {print $2; found=1} END {if (!found) print 0}' "/proc/${pid}/status"
    else
        echo 0
    fi
}

extract_metric() {
    local body="$1"
    local name="$2"
    awk -v m="$name" '$1 == m {print $2; found=1; exit} END {if (!found) print 0}' <<< "$body"
}

echo "=== Tiering-KV VPS Soak Suite (Wave 11D) ==="
echo "work_dir=$WORK_DIR duration=${DURATION} (${DURATION_SEC}s) mem_limit=${MEM_LIMIT_MB}MiB"
echo "jvm=-Xms${JVM_XMS} -Xmx${JVM_XMX} compaction_rate=${COMPACTION_RATE_MBPS}MB/s fsync=${FSYNC_POLICY}"
echo "keys=${KEYS} value_bytes=${VALUE_BYTES} threads=${THREADS} write=${WRITE_PCT}% del=${DELETE_PCT}% crash_interval=${CRASH_INTERVAL}"
if [[ -n "$DOCKER_IMAGE" ]]; then
    echo "runtime=docker image=$DOCKER_IMAGE"
else
    echo "runtime=jar path=$JAR_PATH"
fi

echo "timestamp,elapsed_sec,rss_kib,jvm_direct_bytes,direct_pool_alloc_bytes,direct_pool_pooled_bytes,memtable_used_bytes,cold_sstables,cold_disk_bytes,compaction_total,compaction_throttled_ms,ops_per_sec,total_ops,p50_ms,p99_ms,p999_ms,server_errors,driver_errors,corruptions,crashes" > "$CSV_FILE"

start_server

rm -f "$CRASH_SIGNAL" "$VERIFY_REQ" "$VERIFY_DONE" "$STOP_SIGNAL" "$STATS_FILE"
"${DRIVER_CMD[@]}" "127.0.0.1" "$PORT" "$KEYS" "$VALUE_BYTES" "$THREADS" "$WRITE_PCT" "$DELETE_PCT" "$FSYNC_POLICY" "$WORK_DIR" >> "$DRIVER_LOG" 2>&1 &
DRIVER_PID=$!

START_EPOCH=$(date +%s)
END_EPOCH=$(( START_EPOCH + DURATION_SEC ))
NEXT_SAMPLE=$START_EPOCH
NEXT_CRASH=0
if (( CRASH_INTERVAL_SEC > 0 )); then
    NEXT_CRASH=$(( START_EPOCH + CRASH_INTERVAL_SEC ))
fi
CRASH_COUNT=0

sample_once() {
    local now_epoch="$1"
    local elapsed=$(( now_epoch - START_EPOCH ))
    local ts
    ts=$(date -u +"%Y-%m-%dT%H:%M:%SZ")
    local rss_kib
    rss_kib=$(read_rss_kib)
    local metrics_body=""
    metrics_body=$(curl -fsS --max-time 3 "http://127.0.0.1:${MGMT_PORT}/metrics" 2>/dev/null || true)

    local jvm_direct direct_alloc direct_pooled mem_used cold_sst cold_disk comp_total comp_throttled srv_err
    jvm_direct=$(extract_metric "$metrics_body" "tieringkv_jvm_direct_buffer_used_bytes")
    direct_alloc=$(extract_metric "$metrics_body" "tieringkv_direct_pool_allocated_bytes_total")
    direct_pooled=$(extract_metric "$metrics_body" "tieringkv_direct_pool_pooled_bytes")
    mem_used=$(extract_metric "$metrics_body" "tieringkv_memory_used_bytes")
    cold_sst=$(extract_metric "$metrics_body" "tieringkv_cold_sstables")
    cold_disk=$(extract_metric "$metrics_body" "tieringkv_cold_disk_bytes")
    comp_total=$(extract_metric "$metrics_body" "tieringkv_compaction_total")
    comp_throttled=$(extract_metric "$metrics_body" "tieringkv_compaction_throttled_ms_total")
    srv_err=$(extract_metric "$metrics_body" "tieringkv_errors_total")

    local ops_sec=0 tot_ops=0 p50=0 p99=0 p999=0 drv_err=0 corr=0
    if [[ -r "$STATS_FILE" ]]; then
        read -r ops_sec tot_ops p50 p99 p999 drv_err corr < "$STATS_FILE" || true
    fi

    echo "${ts},${elapsed},${rss_kib},${jvm_direct},${direct_alloc},${direct_pooled},${mem_used},${cold_sst},${cold_disk},${comp_total},${comp_throttled},${ops_sec},${tot_ops},${p50},${p99},${p999},${srv_err},${drv_err},${corr},${CRASH_COUNT}" >> "$CSV_FILE"
    printf "[%s] t=%ds rss=%dMiB direct=%dMiB mem=%dMiB sst=%s cold=%dMiB comp=%s thr=%sms ops/s=%s p99=%sms err=%s/%s corr=%s crashes=%d\n" \
        "$ts" "$elapsed" $(( rss_kib / 1024 )) $(( jvm_direct / 1048576 )) $(( mem_used / 1048576 )) \
        "$cold_sst" $(( cold_disk / 1048576 )) "$comp_total" "$comp_throttled" \
        "$ops_sec" "$p99" "$srv_err" "$drv_err" "$corr" "$CRASH_COUNT"
}

while true; do
    NOW_EPOCH=$(date +%s)

    # Fail-Fast: if driver exited early (corruption or unexpected error), abort immediately
    if ! kill -0 "$DRIVER_PID" 2>/dev/null; then
        wait "$DRIVER_PID" || DRIVER_RC=$?
        DRIVER_RC=${DRIVER_RC:-0}
        echo "ERROR: SoakDriver exited prematurely with rc=${DRIVER_RC}!" >&2
        tail -n 40 "$DRIVER_LOG" >&2 || true
        tail -n 40 "$SERVER_LOG" >&2 || true
        exit "${DRIVER_RC:-1}"
    fi

    # Fail-Fast: if server died unexpectedly outside crash injection window
    if ! server_alive; then
        echo "ERROR: Tiering-KV server died unexpectedly at t=$(( NOW_EPOCH - START_EPOCH ))s!" >&2
        tail -n 60 "$SERVER_LOG" >&2 || true
        tail -n 40 "$DRIVER_LOG" >&2 || true
        exit 44
    fi

    if (( NOW_EPOCH >= NEXT_SAMPLE )); then
        sample_once "$NOW_EPOCH"
        NEXT_SAMPLE=$(( NOW_EPOCH + SAMPLE_INTERVAL ))
    fi

    if (( NOW_EPOCH >= END_EPOCH )); then
        break
    fi

    if (( NEXT_CRASH > 0 && NOW_EPOCH >= NEXT_CRASH && END_EPOCH - NOW_EPOCH > 10 )); then
        CRASH_COUNT=$(( CRASH_COUNT + 1 ))
        echo "[$(date -u +"%Y-%m-%dT%H:%M:%SZ")] CRASH_INJECT #${CRASH_COUNT}: sending SIGKILL to server (pid=${SERVER_PID})"
        CRASH_MS=$(date +%s%3N)
        touch "$CRASH_SIGNAL"
        kill_server_hard
        sleep 1
        start_server
        rm -f "$CRASH_SIGNAL" "$VERIFY_DONE"
        echo "$CRASH_MS" > "$VERIFY_REQ"
        # Wait for full-keyspace post-crash verification (Fail-Fast if driver aborts!)
        for _ in $(seq 1 600); do
            if [[ -f "$VERIFY_DONE" ]]; then
                rm -f "$VERIFY_DONE"
                break
            fi
            if ! kill -0 "$DRIVER_PID" 2>/dev/null; then
                wait "$DRIVER_PID" || DRIVER_RC=$?
                echo "ERROR: Post-crash verification FAILED (rc=${DRIVER_RC:-1})!" >&2
                tail -n 60 "$DRIVER_LOG" >&2 || true
                exit "${DRIVER_RC:-42}"
            fi
            sleep 0.5
        done
        if [[ -f "$VERIFY_REQ" ]]; then
            echo "ERROR: Post-crash verification timed out!" >&2
            tail -n 40 "$DRIVER_LOG" >&2 || true
            exit 45
        fi
        echo "[$(date -u +"%Y-%m-%dT%H:%M:%SZ")] CRASH_INJECT #${CRASH_COUNT}: restart & full-keyspace verification PASSED"
        NEXT_CRASH=$(( $(date +%s) + CRASH_INTERVAL_SEC ))
    fi

    sleep 1
done

sample_once "$(date +%s)"
touch "$STOP_SIGNAL"

DRIVER_RC=0
wait "$DRIVER_PID" || DRIVER_RC=$?
DRIVER_PID=""

if (( DRIVER_RC != 0 )); then
    echo "ERROR: SoakDriver failed during final verification (rc=${DRIVER_RC})!" >&2
    tail -n 60 "$DRIVER_LOG" >&2 || true
    exit "$DRIVER_RC"
fi

stop_server_graceful

echo "=== SOAK_TEST_PASSED ==="
echo "CSV:    $CSV_FILE"
echo "Server: $SERVER_LOG"
echo "Driver: $DRIVER_LOG"
tail -n 5 "$DRIVER_LOG"
