package io.tieringkv.storage.wal;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M1-P1-05 (Wave 2 / M1) Red draft — ALWAYS WAL: a new segment file / a new shard-XX
 * directory entry is not made durable because the containing directory is never fsynced.
 *
 * <p>Defect on v7.3.2 (ALWAYS + NIO + preallocate=false):
 * <ul>
 *   <li>WALManager.openShardsLocked() calls ShardedRecoveryManager.writeMeta(root, n) BEFORE
 *       the shard dirs exist; writeMeta fsyncs the root directory once (ShardedRecoveryManager
 *       .java:527), which persists wal.meta only — not the shard-XX directory entries created
 *       afterwards by new WALShard(...) -&gt; new SegmentManager(...) -&gt; Files.createDirectories
 *       (SegmentManager.java:59).</li>
 *   <li>SegmentManager's constructor opens the initial 000001.log (SegmentManager.java:62) and
 *       rotate() opens the next segment (SegmentManager.java:77) via LogSegment.openOrCreate;
 *       LogSegment only calls ch.force(true) on the .log file itself (LogSegment.java:200-203),
 *       which is file metadata, not the directory entry. No directory fsync follows either call.</li>
 * </ul>
 *
 * <p><b>Core evidence is DYNAMIC</b>: {@link #alwaysWalDirectoryEntriesMustBeFsynced_dynamicTrace}
 * spawns a child JVM under an LD_PRELOAD fsync/fdatasync tracer (scripts/p1_05_ldpreload_trace.so,
 * copied to the staging test classpath as /p1_05_ldpreload_trace.so by setup-staging.sh) and
 * asserts on the recorded fds: the single-shard WAL directory must be fsynced after the initial
 * segment and again after rotate(); shard-00 / shard-01 directories must be fsynced after their
 * segment is created; the WAL root must be fsynced after shard dirs exist. On v7.3.2 all three
 * directory fsync counts are 0 (the root has only the early writeMeta fsync).
 *
 * <p><b>STATIC CONTRACT tests</b> (source-level, secondary): assert the containing-directory
 * fsync call exists after the creation points in SegmentManager ctor, SegmentManager.rotate()
 * and WALManager.openShardsLocked(). They accept any helper name combining fsync/sync/force/durable/persist
 * with dir/directory/parent/folder (or an inlined FileChannel.open(dir)+
 * force(true)). They are anchored on the current method shapes: if a fix moves or encapsulates
 * the fsync call elsewhere (e.g. a shared helper), the anchor/matcher must be adjusted — the
 * dynamic trace test is the behavior contract that survives such refactors.
 *
 * <p>Two dynamic smoke tests (in-process, no tracer) prove that the ALWAYS + NIO path really
 * creates the root, shard-00/shard-01 directories and 000001.log / 000002.log segments.
 */
@Timeout(15)
class M1P1_05_WalDirectoryFsyncRedTest {

    @TempDir
    Path tempDir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // =====================================================================
    // DYNAMIC: LD_PRELOAD fsync/fdatasync trace of the ALWAYS + NIO path
    // =====================================================================

    @Test
    @Timeout(15)
    @EnabledOnOs(OS.LINUX)
    void alwaysWalDirectoryEntriesMustBeFsynced_dynamicTrace() throws Exception {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        Assumptions.assumeTrue("amd64".equals(arch) || "x86_64".equals(arch),
                "x86_64 LD_PRELOAD fsync tracer requires Linux amd64/x86_64");
        Path singleDir = tempDir.resolve("p1_05_dyn_single/wal");
        Path shardedDir = tempDir.resolve("p1_05_dyn_sharded/wal");
        Path traceLog = tempDir.resolve("p1_05_fsync_trace.log");
        Path probeOut = tempDir.resolve("p1_05_probe_child.out");
        Path tracer = tracerLibrary();
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));

        ProcessBuilder pb = new ProcessBuilder(
                javaBin.toString(),
                "-Xmx256m",
                "-cp", classpath,
                ProbeMain.class.getName(),
                singleDir.toString(),
                shardedDir.toString());
        pb.directory(tempDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(probeOut.toFile());
        pb.environment().put("LD_PRELOAD", tracer.toAbsolutePath().toString());
        pb.environment().put("TKV_FSYNC_LOG", traceLog.toAbsolutePath().toString());
        pb.environment().remove("TKV_FSYNC_TRACER_SO");

        Process process = pb.start();
        boolean exited = process.waitFor(10, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        String output = Files.exists(probeOut) ? Files.readString(probeOut, StandardCharsets.UTF_8) : "";
        assertThat(exited).as("child WAL probe JVM did not exit within 10s; output=%s", output).isTrue();
        assertThat(process.exitValue())
                .as("child WAL probe JVM failed (exit=%d); output=%s", process.exitValue(), output)
                .isZero();
        assertThat(output).as("child probe must reach its OK marker; output=%s", output).contains("P1_05_PROBE_OK");
        assertThat(traceLog).as("LD_PRELOAD tracer must have written its log; child output=%s", output).isRegularFile();
        assertThat(singleDir).as("ALWAYS single-shard WAL dir must exist").isDirectory();
        assertThat(shardedDir).as("ALWAYS 2-shard WAL dir must exist").isDirectory();

        List<FsyncEvent> events = parseFsyncTrace(traceLog);
        String singleRoot = singleDir.toRealPath().toString();
        String shardedRoot = shardedDir.toRealPath().toString();
        String singleLog1 = singleRoot + "/000001.log";
        String singleLog2 = singleRoot + "/000002.log";
        String shard00 = shardedRoot + "/shard-00";
        String shard01 = shardedRoot + "/shard-01";
        String shard00Log = shard00 + "/000001.log";
        String shard01Log = shard01 + "/000001.log";

        long singleDirF = countFsync(events, singleRoot, 'F');
        long singleLog1F = countFsync(events, singleLog1, 'F');
        long singleLog2F = countFsync(events, singleLog2, 'F');
        long shard00DirF = countFsync(events, shard00, 'F');
        long shard01DirF = countFsync(events, shard01, 'F');
        long shard00LogF = countFsync(events, shard00Log, 'F');
        long shard01LogF = countFsync(events, shard01Log, 'F');
        long rootF = countFsync(events, shardedRoot, 'F');

        int firstShardLogF = Integer.MAX_VALUE;
        for (FsyncEvent e : events) {
            if (e.op() == 'F' && (e.path().equals(shard00Log) || e.path().equals(shard01Log))) {
                firstShardLogF = Math.min(firstShardLogF, e.index());
            }
        }
        boolean rootFsyncAfterShardLog = false;
        for (FsyncEvent e : events) {
            if (e.op() == 'F' && e.path().equals(shardedRoot) && e.index() > firstShardLogF) {
                rootFsyncAfterShardLog = true;
                break;
            }
        }

        String summary = "F-counts: singleDir=" + singleDirF
                + ", single/000001.log=" + singleLog1F
                + ", single/000002.log=" + singleLog2F
                + ", shard-00=" + shard00DirF
                + ", shard-01=" + shard01DirF
                + ", shard-00/000001.log=" + shard00LogF
                + ", shard-01/000001.log=" + shard01LogF
                + ", shardedRoot=" + rootF
                + ", rootFsyncAfterShardLog=" + rootFsyncAfterShardLog
                + ", traceEvents=" + events.size();

        // Audit evidence: dump the raw trace to stdout (captured in the Maven/surefire log) and
        // best-effort copy it under tiering-storage/target/p1_05_evidence/ (staging only).
        System.out.println("P1_05_TRACE_SUMMARY " + summary);
        for (FsyncEvent e : events) {
            System.out.println("P1_05_TRACE " + e.index() + " " + e.path() + " " + e.op());
        }
        try {
            Path evidenceDir = Path.of("tiering-storage", "target", "p1_05_evidence");
            Files.createDirectories(evidenceDir);
            Files.copy(traceLog, evidenceDir.resolve("fsync-trace.log"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // best-effort audit copy only; the assertions below do not depend on it
        }

        SoftAssertions softly = new SoftAssertions();
        // Sanity: the child really exercised the ALWAYS + NIO path and the tracer saw the file fsyncs.
        softly.assertThat(singleLog1F).as("tracer sanity: ALWAYS must fsync 000001.log (F) at creation; %s", summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(singleLog2F).as("tracer sanity: rotate must fsync new 000002.log (F); %s", summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(shard00LogF).as("tracer sanity: shard-00/000001.log must be fsynced (F); %s", summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(shard01LogF).as("tracer sanity: shard-01/000001.log must be fsynced (F); %s", summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(rootF).as("tracer sanity: writeMeta must fsync the WAL root at least once; %s", summary)
                .isGreaterThanOrEqualTo(1L);

        // ---- The Red assertions: directory fsync evidence that is missing on v7.3.2 ----
        softly.assertThat(singleDirF)
                .as("M1-P1-05 DYNAMIC [single shard]: the WAL directory %s must be fsynced at least twice: once after "
                        + "creating initial 000001.log and once after rotate() creates 000002.log. v7.3.2 trace shows 0 "
                        + "directory fsyncs: only the segment files themselves are forced. %s", singleRoot, summary)
                .isGreaterThanOrEqualTo(2L);
        softly.assertThat(shard00DirF)
                .as("M1-P1-05 DYNAMIC [shard-00 directory]: %s must be fsynced after its 000001.log is created. "
                        + "v7.3.2 trace: 0 directory fsyncs. %s", shard00, summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(shard01DirF)
                .as("M1-P1-05 DYNAMIC [shard-01 directory]: %s must be fsynced after its 000001.log is created. "
                        + "v7.3.2 trace: 0 directory fsyncs. %s", shard01, summary)
                .isGreaterThanOrEqualTo(1L);
        softly.assertThat(rootF >= 2L || rootFsyncAfterShardLog)
                .as("M1-P1-05 DYNAMIC [shard-XX directory entries]: the WAL root %s must be fsynced AFTER the "
                        + "shard-XX directories exist (expected root F >= 2, or a root F after a shard log F). "
                        + "v7.3.2 only has the early writeMeta root fsync, which runs before the shard dirs are "
                        + "created and cannot persist their directory entries. %s", shardedRoot, summary)
                .isTrue();
        softly.assertAll();
    }

    /** One LD_PRELOAD tracer line: "&lt;readlink path&gt; F" (fsync) or "&lt;readlink path&gt; D" (fdatasync). */
    private record FsyncEvent(int index, String path, char op) {
    }

    private static List<FsyncEvent> parseFsyncTrace(Path traceLog) throws IOException {
        List<FsyncEvent> events = new ArrayList<>();
        List<String> lines = Files.readAllLines(traceLog, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            int sp = line.lastIndexOf(' ');
            if (sp <= 0 || sp + 1 >= line.length()) {
                continue;
            }
            char op = line.charAt(sp + 1);
            if (op != 'F' && op != 'D') {
                continue;
            }
            events.add(new FsyncEvent(i, line.substring(0, sp), op));
        }
        return events;
    }

    private static long countFsync(List<FsyncEvent> events, String path, char op) {
        long count = 0L;
        for (FsyncEvent e : events) {
            if (e.op() == op && e.path().equals(path)) {
                count++;
            }
        }
        return count;
    }

    private Path tracerLibrary() throws IOException {
        String override = System.getProperty("tkv.fsync.tracer", System.getenv("TKV_FSYNC_TRACER_SO"));
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            assertThat(Files.isRegularFile(p))
                    .as("tkv.fsync.tracer / TKV_FSYNC_TRACER_SO points to a missing file: %s", override)
                    .isTrue();
            return p;
        }
        // Build the LD_PRELOAD tracer from the checked-in x86_64 assembly text resource (zero binary blobs in git).
        try (InputStream in = M1P1_05_WalDirectoryFsyncRedTest.class
                .getResourceAsStream("/p1_05_ldpreload_trace.s")) {
            assertThat(in)
                    .as("p1_05_ldpreload_trace.s is missing from tiering-storage/src/test/resources/")
                    .isNotNull();
            Path asmFile = tempDir.resolve("p1_05_ldpreload_trace.s");
            Path objFile = tempDir.resolve("p1_05_ldpreload_trace.o");
            Path soFile = tempDir.resolve("p1_05_ldpreload_trace.so");
            Files.copy(in, asmFile, StandardCopyOption.REPLACE_EXISTING);
            Process asProc = new ProcessBuilder("as", "--64", "-o", objFile.toString(), asmFile.toString())
                    .redirectErrorStream(true).start();
            try {
                boolean ok = asProc.waitFor(10, TimeUnit.SECONDS) && asProc.exitValue() == 0;
                Assumptions.assumeTrue(ok, "GNU as unavailable to assemble LD_PRELOAD fsync tracer");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while assembling tracer", e);
            }
            String libcArg = Files.exists(Path.of("/lib/x86_64-linux-gnu/libc.so.6"))
                    ? "/lib/x86_64-linux-gnu/libc.so.6"
                    : "-lc";
            Process ldProc = new ProcessBuilder("ld", "-shared", "-o", soFile.toString(), objFile.toString(), libcArg)
                    .redirectErrorStream(true).start();
            try {
                boolean ok = ldProc.waitFor(10, TimeUnit.SECONDS) && ldProc.exitValue() == 0;
                Assumptions.assumeTrue(ok, "GNU ld unavailable to link LD_PRELOAD fsync tracer");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while linking tracer", e);
            }
            return soFile;
        }
    }

    /**
     * Child-JVM entry point: drives the ALWAYS + NIO + preallocate=false paths under the tracer.
     * Only reachable through the ProcessBuilder in the dynamic trace test (not a JUnit test).
     */
    public static final class ProbeMain {
        public static void main(String[] args) throws Exception {
            Path singleDir = Path.of(args[0]);
            Path shardedDir = Path.of(args[1]);
            byte[] key = "k".getBytes(StandardCharsets.UTF_8);
            byte[] value = "v".getBytes(StandardCharsets.UTF_8);

            WALConfig singleCfg = new WALConfig(singleDir, 1L << 20, WALConfig.FsyncPolicy.ALWAYS,
                    1, WALConfig.IoMode.NIO, false);
            try (WALManager wal = new WALManager(singleCfg)) {
                wal.append(WALEntry.put(1L, key, value, -1L, 1L));
                wal.rotate();
                wal.append(WALEntry.put(2L, key, value, -1L, 2L));
            }

            WALConfig shardedCfg = new WALConfig(shardedDir, 1L << 20, WALConfig.FsyncPolicy.ALWAYS,
                    2, WALConfig.IoMode.NIO, false);
            try (WALManager wal = new WALManager(shardedCfg)) {
                wal.append(WALEntry.put(3L, key, value, -1L, 1L));
                wal.append(WALEntry.put(4L, key, value, -1L, 2L));
            }
            System.out.println("P1_05_PROBE_OK");
        }
    }

    // =====================================================================
    // STATIC CONTRACT (secondary): source-level fsync evidence after creation
    // =====================================================================

    private static final Pattern SEGMENT_MANAGER_FULL_CTOR = Pattern.compile(
            "SegmentManager\\s*\\((?=[^()]*\\blong\\s+preallocateBytes\\b)(?=[^()]*\\bIoUringWalSubmitter\\b)[^()]*\\)\\s*(?:throws\\s+[\\w.,\\s]+)?\\{");
    private static final Pattern SEGMENT_MANAGER_ROTATE = Pattern.compile(
            "\\bvoid\\s+rotate\\s*\\(\\s*\\)\\s*(?:throws\\s+[\\w.,\\s]+)?\\{");
    private static final Pattern WAL_MANAGER_OPEN_SHARDS = Pattern.compile(
            "\\bvoid\\s+openShardsLocked\\s*\\(\\s*\\)\\s*(?:throws\\s+[\\w.,\\s]+)?\\{");

    /** Any helper name combining fsync/sync/force/durable/persist with dir/directory/parent/folder. */
    private static final Pattern DIRECTORY_FSYNC_CALL = Pattern.compile(
            "(?i)\\b(?:\\w*(?:fsync|sync|force|durable|persist)\\w*(?:dir|directory|parent|folder)\\w*"
                    + "|\\w*(?:dir|directory|parent|folder)\\w*(?:fsync|sync|force|durable|persist)\\w*)\\s*\\(");

    private record SourceFile(String name, String stripped, String masked) {
    }

    private record FsyncCall(int index, String name, String args) {
    }

    @Test
    @Timeout(15)
    void newInitialSegmentMustFsyncContainingDirectory_staticContract() throws Exception {
        SourceFile source = load("SegmentManager.java");
        String ctor = methodBody(source, SEGMENT_MANAGER_FULL_CTOR);
        assertThat(ctor)
                .as("STATIC CONTRACT anchor missing: SegmentManager 4-arg constructor not found in %s", source.name())
                .isNotNull();
        int created = ctor.lastIndexOf("LogSegment.openOrCreate");
        assertThat(created)
                .as("STATIC CONTRACT anchor missing: LogSegment.openOrCreate(...) not found in SegmentManager ctor")
                .isGreaterThanOrEqualTo(0);
        int sync = firstDirectorySyncIndexAfter(ctor, created);
        assertThat(sync)
                .as("M1-P1-05 STATIC CONTRACT [initial segment]: SegmentManager ctor must fsync the containing directory"
                        + " AFTER LogSegment.openOrCreate(...) creates 000001.log. Current v7.3.2: Files.createDirectories"
                        + " (SegmentManager.java:59) then openOrCreate (:62); LogSegment only calls ch.force(true) on the .log"
                        + " file itself (LogSegment.java:200-203) and no fsyncDirectory(...) follows. Tail after creation: %s",
                        tailAfter(ctor, created, 280))
                .isGreaterThanOrEqualTo(0);
    }

    @Test
    @Timeout(15)
    void rotatedNewSegmentMustFsyncContainingDirectory_staticContract() throws Exception {
        SourceFile source = load("SegmentManager.java");
        String rotate = methodBody(source, SEGMENT_MANAGER_ROTATE);
        assertThat(rotate)
                .as("STATIC CONTRACT anchor missing: SegmentManager.rotate() not found in %s", source.name())
                .isNotNull();
        int created = rotate.lastIndexOf("LogSegment.openOrCreate");
        assertThat(created)
                .as("STATIC CONTRACT anchor missing: LogSegment.openOrCreate(...) not found in SegmentManager.rotate()")
                .isGreaterThanOrEqualTo(0);
        int sync = firstDirectorySyncIndexAfter(rotate, created);
        assertThat(sync)
                .as("M1-P1-05 STATIC CONTRACT [rotate]: SegmentManager.rotate() must fsync the containing directory AFTER"
                        + " LogSegment.openOrCreate(...) opens the next segment (SegmentManager.java:77). Current v7.3.2:"
                        + " rotate() only forceMetadata()+close() the old segment and opens the new file — no directory"
                        + " fsync follows. Tail after creation: %s", tailAfter(rotate, created, 280))
                .isGreaterThanOrEqualTo(0);
    }

    @Test
    @Timeout(15)
    void newShardDirectoriesMustFsyncWalRoot_staticContract() throws Exception {
        SourceFile manager = load("WALManager.java");
        String open = methodBody(manager, WAL_MANAGER_OPEN_SHARDS);
        assertThat(open)
                .as("STATIC CONTRACT anchor missing: WALManager.openShardsLocked() not found in %s", manager.name())
                .isNotNull();
        int newShard = open.lastIndexOf("new WALShard");
        assertThat(newShard)
                .as("STATIC CONTRACT anchor missing: new WALShard(...) not found in openShardsLocked()")
                .isGreaterThanOrEqualTo(0);

        boolean rootFsyncAfterShards = false;
        for (FsyncCall call : directoryFsyncCalls(open)) {
            if (call.index() > newShard && !call.args().toLowerCase(Locale.ROOT).contains("shard")) {
                rootFsyncAfterShards = true;
                break;
            }
        }

        // Tolerate an equivalent fix that fsyncs the parent of each shard dir right after creating it
        // inside the SegmentManager ctor (e.g. CheckpointManager.fsyncDirectory(directory.getParent())).
        boolean parentFsyncInSegmentCtor = false;
        SourceFile segmentManager = load("SegmentManager.java");
        String ctor = methodBody(segmentManager, SEGMENT_MANAGER_FULL_CTOR);
        if (ctor != null) {
            int createDirs = ctor.indexOf("Files.createDirectories");
            for (FsyncCall call : directoryFsyncCalls(ctor)) {
                String args = call.args();
                if (call.index() > createDirs
                        && (args.contains("getParent") || args.contains("parent") || args.contains("Parent"))) {
                    parentFsyncInSegmentCtor = true;
                    break;
                }
            }
        }

        assertThat(rootFsyncAfterShards || parentFsyncInSegmentCtor)
                .as("M1-P1-05 STATIC CONTRACT [shard-XX directory entry]: after creating the shard-XX directories"
                        + " (new WALShard(...) -> new SegmentManager -> Files.createDirectories(shard-XX)),"
                        + " WALManager.openShardsLocked() must fsync the WAL root (config.directory()) so the new"
                        + " shard-XX directory entries are durable. Current v7.3.2 only fsyncs root inside"
                        + " ShardedRecoveryManager.writeMeta BEFORE the shard dirs exist (WALManager.java:152 ->"
                        + " ShardedRecoveryManager.java:527); no directory fsync follows new WALShard(...) and no"
                        + " parent-directory fsync happens in SegmentManager ctor. Tail after last new WALShard: %s",
                        tailAfter(open, newShard, 320))
                .isTrue();
    }

    private static SourceFile load(String fileName) throws IOException {
        Path path = walSourceDirectory().resolve(fileName);
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        return new SourceFile(fileName, maskJava(raw, false), maskJava(raw, true));
    }

    /** Locate tiering-storage WAL sources from the staging working dir / basedir / compiled classes location. */
    private static Path walSourceDirectory() {
        List<Path> roots = new ArrayList<>();
        addRoot(roots, System.getProperty("maven.multiModuleProjectDirectory"));
        addRoot(roots, System.getProperty("user.dir"));
        addRoot(roots, System.getProperty("basedir"));
        try {
            Path classes = Path.of(SegmentManager.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (classes.getParent() != null && classes.getParent().getParent() != null) {
                roots.add(classes.getParent().getParent()); // <module>/target/classes -> <module>
            }
        } catch (Exception ignored) {
            // fall through to the error below
        }
        for (Path root : roots) {
            for (Path candidate : List.of(
                    root.resolve("tiering-storage/src/main/java/io/tieringkv/storage/wal"),
                    root.resolve("src/main/java/io/tieringkv/storage/wal"))) {
                if (Files.isRegularFile(candidate.resolve("SegmentManager.java"))) {
                    return candidate;
                }
            }
        }
        throw new AssertionError("cannot locate tiering-storage WAL sources from candidates " + roots);
    }

    private static void addRoot(List<Path> roots, String value) {
        if (value != null && !value.isBlank()) {
            roots.add(Path.of(value).toAbsolutePath().normalize());
        }
    }

    /**
     * Single-pass Java lexer: replaces comment contents (and, when maskStrings=true, string/char/
     * text-block contents) with spaces while preserving length and newlines, so offsets stay identical.
     */
    private static String maskJava(String src, boolean maskStrings) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                out.append("  ");
                i += 2;
                while (i < n && !(src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/')) {
                    out.append(src.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                if (i < n) {
                    out.append("  ");
                    i += 2;
                }
                continue;
            }
            if (c == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                out.append(maskStrings ? "   " : "\"\"\"");
                i += 3;
                while (i < n) {
                    if (src.charAt(i) == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                        out.append(maskStrings ? "   " : "\"\"\"");
                        i += 3;
                        break;
                    }
                    char d = src.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        if (maskStrings) {
                            out.append(' ').append(src.charAt(i + 1) == '\n' ? '\n' : ' ');
                        } else {
                            out.append(d).append(src.charAt(i + 1));
                        }
                        i += 2;
                        continue;
                    }
                    out.append(maskStrings && d != '\n' ? ' ' : d);
                    i++;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                out.append(quote);
                i++;
                while (i < n) {
                    char d = src.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        if (maskStrings) {
                            out.append(' ').append(src.charAt(i + 1) == '\n' ? '\n' : ' ');
                        } else {
                            out.append(d).append(src.charAt(i + 1));
                        }
                        i += 2;
                        continue;
                    }
                    if (d == quote) {
                        out.append(quote);
                        i++;
                        break;
                    }
                    if (d == '\n') {
                        out.append('\n');
                        i++;
                        break;
                    }
                    out.append(maskStrings ? ' ' : d);
                    i++;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** Extract the brace-delimited body of the first declaration matched by {@code declaration}. */
    private static String methodBody(SourceFile source, Pattern declaration) {
        Matcher m = declaration.matcher(source.masked());
        if (!m.find()) {
            return null;
        }
        int open = source.masked().indexOf('{', m.end() - 1);
        if (open < 0) {
            return null;
        }
        int depth = 0;
        for (int i = open; i < source.masked().length(); i++) {
            char c = source.masked().charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.stripped().substring(open + 1, i);
                }
            }
        }
        return null;
    }

    private static List<FsyncCall> directoryFsyncCalls(String body) {
        List<FsyncCall> calls = new ArrayList<>();
        Matcher m = DIRECTORY_FSYNC_CALL.matcher(body);
        while (m.find()) {
            int open = m.end() - 1;
            int close = matchingParen(body, open);
            if (close < 0) {
                continue;
            }
            calls.add(new FsyncCall(m.start(), m.group().trim(), body.substring(open + 1, close).trim()));
        }
        return calls;
    }

    private static int matchingParen(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Index of the first directory-fsync evidence at/after {@code from}, or -1. Accepts a named
     * helper call (fsyncDirectory / fsyncDir / syncParentDirectory / ensureDirectoryDurable / ...)
     * or an inlined POSIX directory fsync (FileChannel.open(dir, READ) + force(true)).
     */
    private static int firstDirectorySyncIndexAfter(String body, int from) {
        for (FsyncCall call : directoryFsyncCalls(body)) {
            if (call.index() >= from) {
                return call.index();
            }
        }
        int open = body.indexOf("FileChannel.open", from);
        if (open >= 0) {
            int force = body.indexOf(".force(true)", open);
            if (force >= 0) {
                return force;
            }
        }
        return -1;
    }

    private static String tailAfter(String body, int from, int maxChars) {
        String compact = body.substring(Math.max(0, from)).replaceAll("\\s+", " ").trim();
        return compact.length() <= maxChars ? compact : compact.substring(0, maxChars) + " ...";
    }

    // =====================================================================
    // In-process dynamic smoke (passes on v7.3.2; proves the dirs/files exist)
    // =====================================================================

    @Test
    @Timeout(15)
    void alwaysSingleShardCreatesRootAndInitialSegment_dynamicSmoke() throws Exception {
        Path walDir = tempDir.resolve("p1_05_smoke_single/wal");
        WALConfig cfg = new WALConfig(walDir, 1L << 20, WALConfig.FsyncPolicy.ALWAYS,
                1, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg)) {
            assertThat(wal.activeIoBackend()).as("NIO path must be active").isEqualTo("nio");
            wal.append(WALEntry.put(1000L, bytes("k1"), bytes("v1"), -1L, 1L));
            assertThat(wal.totalFsyncCount()).as("ALWAYS append must fsync the segment file").isGreaterThan(0L);
            wal.rotate();
            assertThat(walDir.resolve("000002.log")).as("rotate must create the next segment").isRegularFile();
            wal.append(WALEntry.put(1001L, bytes("k2"), bytes("v2"), -1L, 2L));
        }
        assertThat(walDir).isDirectory();
        assertThat(walDir.resolve("000001.log")).isRegularFile();
        assertThat(Files.size(walDir.resolve("000001.log"))).isGreaterThan(0L);
        assertThat(walDir.resolve("000002.log")).isRegularFile();
    }

    @Test
    @Timeout(15)
    void alwaysTwoShardsCreateShardDirsAndInitialSegments_dynamicSmoke() throws Exception {
        Path walDir = tempDir.resolve("p1_05_smoke_sharded/wal");
        WALConfig cfg = new WALConfig(walDir, 1L << 20, WALConfig.FsyncPolicy.ALWAYS,
                2, WALConfig.IoMode.NIO, false);
        try (WALManager wal = new WALManager(cfg)) {
            assertThat(wal.shardCount()).isEqualTo(2);
            assertThat(wal.activeIoBackend()).as("NIO path must be active").isEqualTo("nio");
            wal.append(WALEntry.put(2000L, bytes("k1"), bytes("v1"), -1L, 1L));
            wal.append(WALEntry.put(2001L, bytes("k2"), bytes("v2"), -1L, 2L));
            assertThat(wal.totalFsyncCount()).as("ALWAYS append must fsync segment files").isGreaterThan(0L);
        }
        assertThat(walDir.resolve(ShardedRecoveryManager.META_FILE)).isRegularFile();
        assertThat(walDir.resolve("shard-00")).isDirectory();
        assertThat(walDir.resolve("shard-01")).isDirectory();
        assertThat(walDir.resolve("shard-00/000001.log")).isRegularFile();
        assertThat(walDir.resolve("shard-01/000001.log")).isRegularFile();
    }
}
