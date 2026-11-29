package heartguard.heartguard.main;

import android.app.backup.BackupDataOutput;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/** Tests valid rule operations; does not damage database files to manufacture corruption. */
@RunWith(AndroidJUnit4.class)
public class TimerIntegrityDeviceTest {
    private static final String A = "com.android.shell", B = "com.android.settings";
    private static final String ALLOW = "allow host:timer-permanent-allow.invalid";
    private static final String BLOCK = "blockdomain timer-permanent-block.invalid";
    private Context context;
    private DatabaseHelper db;
    private RulesManager rules;
    private List<RulesBackup.Row> original;
    private final List<File> owned = new ArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread traffic, backup, recovery;
    private final AtomicReference<Throwable> backgroundFailure = new AtomicReference<>();
    private final AtomicInteger trafficWrites = new AtomicInteger(), backupWrites = new AtomicInteger(), recoveryReads = new AtomicInteger();
    private final java.util.Set<String> permanent = new java.util.HashSet<>();

    @Before public void setup() throws Exception {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"));
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        db = DatabaseHelper.getInstance(context); rules = RulesManager.getInstance(context);
        barrier();
        assertFalse(SettingsBackup.controls(context).getBoolean("automatic", false));
        if (!Boolean.parseBoolean(InstrumentationRegistry.getArguments().getString("timerResume", "false"))) {
            assertFalse(rules.getPreferenceEnabled(context));
            original = snapshot(); assertTrue("Dedicated empty fixture required", original.isEmpty());
        }
        context.getPackageManager().getApplicationInfo(A, 0);
        context.getPackageManager().getApplicationInfo(B, 0);
    }

    @After public void cleanup() throws Exception {
        running.set(false);
        if (traffic != null) { traffic.join(15000); assertFalse(traffic.isAlive()); }
        if (backup != null) { backup.join(15000); assertFalse(backup.isAlive()); }
        if (recovery != null) { recovery.join(15000); assertFalse(recovery.isAlive()); }
        barrier();
        if (original != null) {
            db.restoreRules(original); reload();
            db.getWritableDatabase().delete("access", "daddr LIKE ?", new String[]{"timer-stress-%.invalid"});
            for (File file : owned) if (file.exists()) assertTrue(file.delete());
        }
    }

    private void seed(int globalDelay, int delayA, int delayB) throws Exception {
        long now = System.currentTimeMillis();
        List<RulesBackup.Row> rows = new ArrayList<>();
        for (String text : Arrays.asList("feature enabled", "delay " + globalDelay,
                "delay package:" + A + " " + delayA, "delay package:" + B + " " + delayB, ALLOW, BLOCK)) {
            MyRule rule = MyRule.getRuleFromText(context, text); assertNotNull(text, rule);
            rows.add(new RulesBackup.Row(text, now, now, 1, rule.getMajorCategory(), rule.getMinorCategory()));
        }
        db.restoreRules(rows); reload(); rememberPermanent(); assertHealthy();
    }

    // Test: Logging waits for rule state before owning the database, so a rule refresh can still read it.
    // Why: The captured ANR held these two locks in opposite orders; this reproduces that ordering deterministically.
    @Test public void loggingCannotHoldDatabaseWhileWaitingForRuleState() throws Exception {
        seed(1, 0, 2);
        WhitelistManager.getInstance(context);
        java.lang.reflect.Field rulesField = RulesManager.class.getDeclaredField("lock"); rulesField.setAccessible(true);
        java.lang.reflect.Field dbField = DatabaseHelper.class.getDeclaredField("lock"); dbField.setAccessible(true);
        java.util.concurrent.locks.ReentrantReadWriteLock rulesLock = (java.util.concurrent.locks.ReentrantReadWriteLock) rulesField.get(rules);
        java.util.concurrent.locks.ReentrantReadWriteLock databaseLock = (java.util.concurrent.locks.ReentrantReadWriteLock) dbField.get(db);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> { try { writeTraffic(0); } catch (Throwable error) { failure.set(error); } }, "lock-order-fixture");
        rulesLock.writeLock().lock();
        boolean acquired = false;
        try {
            writer.start();
            long end = SystemClock.elapsedRealtime() + 5000;
            while (writer.getState() != Thread.State.WAITING && SystemClock.elapsedRealtime() < end) SystemClock.sleep(5);
            assertEquals(Thread.State.WAITING, writer.getState());
            acquired = databaseLock.readLock().tryLock(1, TimeUnit.SECONDS);
            assertTrue("Logging owns the database while waiting for rule state", acquired);
        } finally {
            if (acquired) databaseLock.readLock().unlock();
            rulesLock.writeLock().unlock();
            writer.join(5000);
        }
        assertFalse(writer.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertHealthy();
    }

    // Test: Identical expiry/activation timestamps preserve independent pauses and opposing domain rules during backups.
    // Why: Multiple timers may become due in the same handler pass, including longer app waits and global resume.
    @Test public void simultaneousBoundariesAndEarlyResumePreserveIndependentTimers() throws Exception {
        seed(5, 0, 7200);
        long boundary = System.currentTimeMillis() + 4000;
        String a = AppPauseRule.text(A, 3600), b = AppPauseRule.text(B, 600), global = AppPauseRule.text(null, 600);
        String host = "same-instant.timer-stress.invalid";
        String block = TemporaryRuleText.text("blockdomain " + host, 600);
        String allow = "allow host:" + host;
        List<RulesBackup.Row> rows = snapshot();
        rows.add(timed(a, boundary - 3600000, boundary - 3600000, 1, null));
        rows.add(timed(b, boundary - 7200000, boundary, 0, null));
        long requested = boundary - 605000;
        String waits = GlobalRuleSchedule.capture(requested, 5, java.util.Collections.singletonMap(B, 7200)).encode();
        rows.add(timed(global, requested, boundary - 600000, 1, waits));
        rows.add(timed(block, boundary - 600000, boundary - 600000, 1, null));
        rows.add(timed(allow, boundary - 5000, boundary, 0,
                GlobalRuleSchedule.capture(boundary - 5000, 5, java.util.Collections.singletonMap(B, 7200)).encode()));
        db.restoreRules(rows); reload(); startConcurrentIo();
        int uidA = context.getPackageManager().getApplicationInfo(A, 0).uid;
        int uidB = context.getPackageManager().getApplicationInfo(B, 0).uid;
        int other = context.getApplicationInfo().uid;
        assertTrue(rules.isUidPaused(uidA)); assertFalse(rules.isUidPaused(uidB)); assertTrue(rules.isUidPaused(other));
        long end = SystemClock.elapsedRealtime() + 10000;
        while ((!has(allow) || row(allow).enacted == 0 || has(global) || has(a)) && SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(25); rules.startTrueTimeRequest(context); barrier();
        }
        assertFalse(has(global)); assertFalse(has(a)); assertFalse(has(block)); assertEquals(1, row(b).enacted);
        assertFalse(rules.isUidPaused(uidA)); assertTrue(rules.isUidPaused(uidB)); assertFalse(rules.isUidPaused(other));
        assertNotNull(WhitelistManager.getInstance(context).isAllowed(context, host, other));
        assertNull("Longer app wait must still apply", WhitelistManager.getInstance(context).isAllowed(context, host, uidB));
        add(AppPauseRule.text(A, 3600)); add(global);
        // Resume the global pause while it is pending. Neither independent app pause may be removed.
        AppPause.resume(context, null); barrier(); reload();
        assertFalse(has(global)); assertTrue(rules.isUidPaused(uidA)); assertTrue(rules.isUidPaused(uidB));
        // Also resume an active global pause, while both app-specific pauses remain active.
        String immediateGlobal = AppPauseRule.text(null, 601);
        long now = System.currentTimeMillis();
        rows = snapshot(); rows.add(timed(immediateGlobal, now - 6000, now - 1000, 1,
                GlobalRuleSchedule.capture(now - 6000, 5, java.util.Collections.singletonMap(B, 7200)).encode()));
        db.restoreRules(rows); reload(); assertTrue(rules.isUidPaused(other));
        AppPause.resume(context, null); barrier(); reload();
        assertFalse(rules.isUidPaused(other)); assertTrue(rules.isUidPaused(uidA)); assertTrue(rules.isUidPaused(uidB));
        stopConcurrentIo(); assertHealthy();
    }

    private RulesBackup.Row timed(String text, long created, long at, int active, String waits) {
        MyRule parsed = MyRule.getRuleFromText(context, text); assertNotNull(parsed);
        return new RulesBackup.Row(text, created, at, active, parsed.getMajorCategory(), parsed.getMinorCategory(), waits);
    }

    // Test: One-hour app pause, two-hour pending app pause and five-second-delayed global pause remain independent.
    // Why: Reproduces the user's exact proposed data-loss scenario at every start/end boundary, including reloading saved rules.
    @Test public void hourAppAndTwoHourPendingAppOverlapTenMinuteGlobalPause() throws Exception {
        seed(5, 0, 7200);
        String localA = AppPauseRule.text(A, 3600), localB = AppPauseRule.text(B, 600);
        String global = AppPauseRule.text(null, 600);
        add(localA); add(localB); add(global);
        assertEquals(7200000, row(localB).enactAt - row(localB).created);
        assertEquals(5000, row(global).enactAt - row(global).created);
        int uidA = context.getPackageManager().getApplicationInfo(A, 0).uid;
        int uidB = context.getPackageManager().getApplicationInfo(B, 0).uid;
        int other = context.getApplicationInfo().uid;
        assertTrue(rules.isUidPaused(uidA)); assertFalse(rules.isUidPaused(uidB));
        assertFalse(rules.isUidPaused(other));
        byte[] saved = RulesBackup.encode(snapshot());
        db.restoreRules(RulesBackup.decode(saved)); reload();
        assertArrayEquals(saved, RulesBackup.encode(snapshot()));

        advanceTimers(6000); // Six seconds after confirmation: the global pause has started.
        assertTrue(rules.isUidPaused(uidA)); assertFalse(rules.isUidPaused(uidB));
        assertTrue(rules.isUidPaused(other)); assertHealthy();
        advanceTimers(600000); // Global pause ended; the app's own hour has not.
        assertTrue(rules.isUidPaused(uidA)); assertFalse(rules.isUidPaused(uidB));
        assertFalse(rules.isUidPaused(other)); assertFalse(has(global)); assertTrue(has(localA)); assertHealthy();
        advanceTimers(2995000); // One hour passed: only the two-hour wait remains.
        assertFalse(rules.isUidPaused(uidA)); assertFalse(rules.isUidPaused(uidB));
        assertFalse(has(localA)); assertEquals(0, row(localB).enacted); assertHealthy();
        advanceTimers(3600000); // The second app can now begin its own full ten minutes.
        assertTrue(rules.isUidPaused(uidB)); assertFalse(rules.isUidPaused(uidA));
        assertFalse(rules.isUidPaused(other)); assertEquals(1, row(localB).enacted); assertHealthy();
        advanceTimers(601000);
        assertFalse(rules.isUidPaused(uidB)); assertFalse(has(localB));
        assertEquals(6, snapshot().size()); assertHealthy();
    }

    // Test: Repeated mixed live timers, cancellations and opposing temporary rules coexist with traffic and backup writes.
    // Why: Searches for database loss from normal concurrent app activity rather than deliberate file damage.
    @Test public void mixedRealTimersTrafficAndBackupKeepDatabaseIntact() throws Exception {
        String fixture = InstrumentationRegistry.getArguments().getString("timerFixture");
        if (fixture == null) seed(1, 0, 2);
        else {
            List<RulesBackup.Row> rows = RulesBackup.decode(java.nio.file.Files.readAllBytes(new File(fixture).toPath()));
            long now = System.currentTimeMillis();
            rows.add(timed(ALLOW, now, now, 1, null)); rows.add(timed(BLOCK, now, now, 1, null));
            db.restoreRules(rows); reload(); rememberPermanent(); assertHealthy();
        }
        startConcurrentIo();
        long seed = Long.parseLong(InstrumentationRegistry.getArguments().getString("timerSeed", "2991127"));
        Random random = new Random(seed);
        for (int round = 0; round < 120; round++) {
            int seconds = 1 + random.nextInt(5);
            String host = "mix-" + random.nextInt(4) + ".timer-stress.invalid";
            switch (random.nextInt(10)) {
                case 0: add(AppPauseRule.text(A, seconds)); break;
                case 1: add(AppPauseRule.text(B, seconds)); break;
                case 2: add(AppPauseRule.text(null, seconds)); break;
                case 3: add(TemporaryRuleText.text("allow host:" + host, seconds)); break;
                case 4: add(TemporaryRuleText.text("blockdomain " + host, seconds)); break;
                case 5: add(TemporaryRuleText.text("allow package:" + A + " host:" + host, seconds)); break;
                case 6: add(TemporaryRuleText.text("block package:" + B + " host:" + host, seconds)); break;
                default:
                    List<RulesBackup.Row> candidates = new ArrayList<>();
                    for (RulesBackup.Row item : snapshot())
                        if (!item.text.startsWith("- ") && !item.text.startsWith("abandon ")
                                && (item.text.startsWith("pause ") || TemporaryRuleText.isTemporary(item.text))) candidates.add(item);
                    if (!candidates.isEmpty()) {
                        RulesBackup.Row chosen = candidates.get(random.nextInt(candidates.size()));
                        add((chosen.enacted == 0 ? "abandon " : "- ") + chosen.text);
                    }
            }
            assertHealthy(); checkBackground();
            if (round == 10) Log.i("DomainGuard.TimerStress", "INTERRUPT_READY seed=" + seed);
            SystemClock.sleep(70);
        }
        for (int i = 0; i < 8; i++) { SystemClock.sleep(1000); rules.startTrueTimeRequest(context); barrier(); assertHealthy(); }
        stopConcurrentIo();
        Log.i("DomainGuard.TimerStress", "PASS seed=" + seed + ": 120 mixed rounds; traffic writes=" + trafficWrites.get()
                + "; backup callbacks=" + backupWrites.get() + "; recovery reads=" + recoveryReads.get());
        assertHealthy();
    }

    private void startConcurrentIo() throws Exception {
        File savedFile = own(new File(context.getFilesDir(), "backup/rules.json"));
        own(new File(context.getNoBackupFilesDir(), "rules-recovery/rules.json"));
        own(new File(context.getNoBackupFilesDir(), "rules-recovery/rules.json.new"));
        File data = own(new File(context.getCacheDir(), "timer-backup-data"));
        File oldState = own(new File(context.getCacheDir(), "timer-backup-old"));
        File nextState = own(new File(context.getCacheDir(), "timer-backup-next"));
        running.set(true);
        traffic = new Thread(() -> {
            try {
                while (running.get()) {
                    writeTraffic(trafficWrites.getAndIncrement());
                    SystemClock.sleep(5);
                }
            } catch (Throwable error) { backgroundFailure.compareAndSet(null, error); }
        }, "timer-traffic-fixture");
        backup = new Thread(() -> {
            class Agent extends SettingsBackupAgent { Agent() { attachBaseContext(context); } }
            Agent agent = new Agent(); agent.onCreate();
            int mode = ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE;
            try {
                while (running.get()) {
                    try (ParcelFileDescriptor prior = ParcelFileDescriptor.open(oldState, mode);
                         ParcelFileDescriptor output = ParcelFileDescriptor.open(data, mode);
                         ParcelFileDescriptor next = ParcelFileDescriptor.open(nextState, mode)) {
                        // Android constructs this transport object; its constructor is absent from the public SDK stub.
                        BackupDataOutput transport = BackupDataOutput.class.getDeclaredConstructor(java.io.FileDescriptor.class)
                                .newInstance(output.getFileDescriptor());
                        agent.onBackup(prior, transport, next);
                    }
                    assertTrue(RulesBackup.decode(java.nio.file.Files.readAllBytes(savedFile.toPath())).stream()
                            .anyMatch(row -> ALLOW.equals(row.text)));
                    backupWrites.incrementAndGet(); SystemClock.sleep(25);
                }
            } catch (Throwable error) { backgroundFailure.compareAndSet(null, error); }
        }, "timer-backup-fixture");
        recovery = new Thread(() -> {
            try {
                while (running.get()) {
                    for (RulesRecovery.Snapshot snapshot : RulesRecovery.of(context).available()) {
                        assertTrue(RulesBackup.decode(snapshot.bytes).stream().anyMatch(row -> ALLOW.equals(row.text)));
                        recoveryReads.incrementAndGet();
                    }
                    SystemClock.sleep(20);
                }
            } catch (Throwable error) { backgroundFailure.compareAndSet(null, error); }
        }, "timer-recovery-fixture");
        traffic.start(); backup.start(); recovery.start();
    }

    private void writeTraffic(int n) {
        Packet p = new Packet(); p.time = System.currentTimeMillis(); p.uid = 2000;
        p.version = 4; p.protocol = 6; p.dport = 443; p.sport = 40000;
        p.saddr = "192.0.2.100"; p.daddr = "198.18.42." + (1 + n % 16); p.allowed = n % 2 == 0;
        db.updateAccess(context, p, "timer-stress-" + n % 16 + ".invalid");
    }

    private void checkBackground() { if (backgroundFailure.get() != null) throw new AssertionError("Concurrent fixture failed", backgroundFailure.get()); }
    private void stopConcurrentIo() throws Exception {
        running.set(false); traffic.join(15000); backup.join(15000); recovery.join(15000);
        assertFalse(traffic.isAlive()); assertFalse(backup.isAlive()); assertFalse(recovery.isAlive()); checkBackground();
        assertTrue(trafficWrites.get() > 100); assertTrue(backupWrites.get() > 10); assertTrue(recoveryReads.get() > 0);
    }

    // Test: An explicitly supplied recovered file decodes and round-trips without applying its private rules.
    // Why: A snapshot can be valid JSON yet contain unparseable commands or damaged saved deadlines.
    @Test public void suppliedRecoveryFileValidatesWithoutApplyingIt() throws Exception {
        String path = InstrumentationRegistry.getArguments().getString("validateRecoveryPath");
        org.junit.Assume.assumeNotNull(path);
        List<RulesBackup.Row> rows = RulesBackup.decode(java.nio.file.Files.readAllBytes(new File(path).toPath()));
        for (int i = 0; i < rows.size(); i++) assertNotNull("Unparseable rule at index " + i, MyRule.getRuleFromText(context, rows.get(i).text));
        byte[] canonical = RulesBackup.encode(rows);
        assertArrayEquals(canonical, RulesBackup.encode(RulesBackup.decode(canonical)));
        assertTrue("Validation must not install recovered rules", snapshot().isEmpty());
        Log.i("DomainGuard.TimerStress", "PASS: supplied recovery file decoded and round-tripped; rules=" + rows.size());
    }

    private void rememberPermanent() {
        for (RulesBackup.Row row : snapshot()) if (!row.text.startsWith("pause ") && !TemporaryRuleText.isTemporary(row.text)) permanent.add(row.text);
    }

    // Test: A separate app process can read its rules and backup after force-stop during mixed timer/traffic/backup writes.
    // Why: Android may terminate a process while timers overlap; database journaling must preserve committed rules.
    @Test public void afterInterruptedTimerWritesRulesRemainUsable() throws Exception {
        org.junit.Assume.assumeTrue(Boolean.parseBoolean(InstrumentationRegistry.getArguments().getString("timerResume", "false")));
        String fixture = InstrumentationRegistry.getArguments().getString("timerFixture");
        if (fixture != null) {
            for (RulesBackup.Row row : RulesBackup.decode(java.nio.file.Files.readAllBytes(new File(fixture).toPath())))
                if (!row.text.startsWith("pause ") && !TemporaryRuleText.isTemporary(row.text)) permanent.add(row.text);
        }
        assertHealthy();
        File saved = new File(context.getFilesDir(), "backup/rules.json");
        byte[] bytes = new android.util.AtomicFile(saved).readFully();
        List<RulesBackup.Row> rows = RulesBackup.decode(bytes);
        assertTrue(rows.stream().anyMatch(row -> ALLOW.equals(row.text)));
        assertTrue(rows.stream().anyMatch(row -> BLOCK.equals(row.text)));
        assertTrue(rows.stream().anyMatch(row -> "feature enabled".equals(row.text)));
        java.util.Set<String> savedTexts = new java.util.HashSet<>();
        for (RulesBackup.Row row : rows) savedTexts.add(row.text);
        assertTrue("Backup lost baseline rules", savedTexts.containsAll(permanent));
        Log.i("DomainGuard.TimerStress", "PASS: process restart retained rules and usable backup; rule count=" + snapshot().size());
        // The interrupted fixture required an empty emulator before starting; only clean after verification succeeds.
        original = new ArrayList<>();
        owned.add(saved);
        owned.add(new File(context.getNoBackupFilesDir(), "rules-recovery/rules.json"));
        owned.add(new File(context.getNoBackupFilesDir(), "rules-recovery/rules.json.new"));
        owned.add(new File(context.getCacheDir(), "timer-backup-data"));
        owned.add(new File(context.getCacheDir(), "timer-backup-old"));
        owned.add(new File(context.getCacheDir(), "timer-backup-next"));
    }

    private File own(File file) { assertFalse("Fixture path already exists: " + file, file.exists()); owned.add(file); return file; }
    private void add(String text) throws Exception { rules.queueRuleText(context, text); barrier(); }
    private void barrier() throws Exception { CountDownLatch done = new CountDownLatch(1); rules.handler.post(done::countDown); assertTrue(done.await(20, TimeUnit.SECONDS)); }
    private void reload() throws Exception { rules.reloadAfterRestore(context); barrier(); barrier(); }
    private List<RulesBackup.Row> snapshot() {
        List<RulesBackup.Row> result = new ArrayList<>();
        try (Cursor c = db.getAllRules()) { while (c.moveToNext()) result.add(new RulesBackup.Row(
                c.getString(c.getColumnIndexOrThrow("ruletext")), c.getLong(c.getColumnIndexOrThrow("create_time")),
                c.getLong(c.getColumnIndexOrThrow("enact_time")), c.getInt(c.getColumnIndexOrThrow("enacted")),
                c.getInt(c.getColumnIndexOrThrow("major_category")), c.getInt(c.getColumnIndexOrThrow("minor_category")),
                c.getString(c.getColumnIndexOrThrow("global_waits")))); }
        return result;
    }
    private boolean has(String text) { return snapshot().stream().anyMatch(row -> text.equals(row.text)); }
    private RulesBackup.Row row(String text) { return snapshot().stream().filter(row -> text.equals(row.text)).findFirst().orElseThrow(() -> new AssertionError(text)); }
    private void assertHealthy() {
        java.util.Set<String> texts = new java.util.HashSet<>();
        for (RulesBackup.Row row : snapshot()) texts.add(row.text);
        assertTrue("A baseline rule was lost", texts.containsAll(permanent));
        assertTrue("Permanent allow was lost", has(ALLOW)); assertTrue("Permanent block was lost", has(BLOCK));
        assertTrue("Protection switch was lost", has("feature enabled"));
        try (Cursor c = db.getReadableDatabase().rawQuery("PRAGMA integrity_check", null)) {
            assertTrue(c.moveToFirst()); assertEquals("ok", c.getString(0)); assertFalse(c.moveToNext());
        }
    }
    // Move valid saved deadlines into the past to exercise hour-long boundaries without changing the device clock.
    private void advanceTimers(long elapsed) throws Exception {
        barrier(); android.database.sqlite.SQLiteDatabase sql = db.getWritableDatabase(); sql.beginTransaction();
        try {
            for (RulesBackup.Row item : snapshot()) if (item.text.startsWith("pause ")) {
                ContentValues values = new ContentValues(); values.put("create_time", item.created - elapsed);
                values.put("enact_time", item.enactAt - elapsed);
                if (item.globalWaits != null) {
                    org.json.JSONObject json = new org.json.JSONObject(item.globalWaits);
                    java.util.Iterator<String> keys = json.keys();
                    while (keys.hasNext()) { String key = keys.next(); json.put(key, json.getLong(key) - elapsed); }
                    values.put("global_waits", json.toString());
                }
                sql.update("rules", values, "ruletext = ?", new String[]{item.text});
            }
            sql.setTransactionSuccessful();
        } finally { sql.endTransaction(); }
        reload();
    }
}
