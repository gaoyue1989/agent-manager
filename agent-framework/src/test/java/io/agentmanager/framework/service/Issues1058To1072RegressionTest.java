package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.DbTableNames;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.agentmanager.framework.controller.TurnFinalizer;
import io.agentmanager.framework.service.storage.S3SkillStore;
import io.agentmanager.framework.service.storage.S3StoragePrefixGuard;

class Issues1058To1072RegressionTest {

    @Test
    void turnFinalizerBlocksSecondCallerWhileFirstHoldsReleasingState() throws Exception {
        TurnLeaseStore leaseStore = mock(TurnLeaseStore.class);
        when(leaseStore.ttl()).thenReturn(Duration.ofSeconds(60));
        when(leaseStore.renewInterval()).thenReturn(Duration.ofSeconds(20));
        when(leaseStore.renew(anyString(), anyString())).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        TurnLeaseGuard lease = new TurnLeaseGuard(leaseStore, "sid-1058", "tok-1");
        SessionEventBus bus = mock(SessionEventBus.class);
        AtomicBoolean turnEnded = new AtomicBoolean(false);

        CountDownLatch insideClose = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicBoolean secondCallerResult = new AtomicBoolean(true);

        Thread t1 = new Thread(() -> TurnFinalizer.endTurn(bus, lease, "sid-1058", turnEnded, () -> {
            insideClose.countDown();
            try {
                allowFinish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        t1.start();
        assertTrue(insideClose.await(5, TimeUnit.SECONDS));

        Thread t2 = new Thread(() -> secondCallerResult.set(
            TurnFinalizer.endTurn(bus, lease, "sid-1058", turnEnded)));
        t2.start();
        t2.join(5000);
        assertFalse(secondCallerResult.get());
        verify(leaseStore, never()).release("sid-1058", "tok-1");

        allowFinish.countDown();
        t1.join(5000);
        verify(leaseStore).release("sid-1058", "tok-1");
    }

    @Test
    void publishManifestFailsClosedWhenDisabledSupplierThrows(@TempDir Path tmp) throws Exception {
        Path skillsDir = tmp.resolve("skills");
        Files.createDirectories(skillsDir.resolve("alpha"));
        Files.writeString(skillsDir.resolve("alpha/SKILL.md"), "---\nname: alpha\n---\nbody");

        S3SkillStore s3Store = mock(S3SkillStore.class);
        when(s3Store.serviceName()).thenReturn("svc");
        var props = new SkillStorageProperties("s3", "", "v1", "http://minio:9000", "ak", "sk", "b", "p", 0L, "merge");
        var sync = new S3SkillSyncService(s3Store, null, DbTableNames.unprefixed(), props, skillsDir, null, tmp.resolve("tmp"), null);
        sync.setDisabledSkillsSupplier(() -> {
            throw new IOException("db down");
        });

        assertThrows(IOException.class, () -> sync.publishManifest(1L));
        verify(s3Store, never()).putManifest(any());
    }

    @Test
    void s3SkillStoreRejectsReservedTopLevelNames(@TempDir Path tmp) throws Exception {
        S3SkillStore store = new S3SkillStore(null, "bucket", "oaf-skills/demo", false);
        assertThrows(IllegalArgumentException.class, () -> store.uploadSkillDir("_bundles", tmp));
        assertThrows(IllegalArgumentException.class, () -> store.deleteStaleSkillFiles("_bundles", Set.of("SKILL.md")));
        assertThrows(IllegalArgumentException.class, () -> store.deleteSkillDir("_manifest.json"));
        assertThrows(IllegalArgumentException.class, () -> store.putSkillFile("_bundles", "SKILL.md", new byte[0]));
    }

    @Test
    void rollbackTempDirIsCleanedUpWhenSnapshotDownloadFails(@TempDir Path tmp) throws Exception {
        Path tmpRoot = tmp.resolve("tmp");
        DataSource ds = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn("v1");
        when(rs.getLong(2)).thenReturn(1L);
        when(rs.getString(3)).thenReturn("[]");

        S3SkillStore s3Store = mock(S3SkillStore.class);
        doThrow(new IOException("s3 timeout")).when(s3Store).downloadSkillDir(anyString(), any());

        var props = new SkillStorageProperties("s3", "", "v1", "http://minio:9000", "ak", "sk", "b", "p", 0L, "merge");
        var sync = new S3SkillSyncService(s3Store, ds, DbTableNames.unprefixed(), props, tmp.resolve("skills"), null, tmpRoot, null);

        assertThrows(IOException.class, () -> sync.uploadSkill("alpha", tmp, List.of("beta")));
        if (Files.isDirectory(tmpRoot)) {
            try (var stream = Files.list(tmpRoot)) {
                assertEquals(0L, stream.count());
            }
        }
    }

    @Test
    void userSkillServiceAcceptsCompositeUserIdOver64Chars() {
        String longId = "u-1234567890__buddy-" + "a".repeat(60);
        assertTrue(longId.length() > 64 && longId.length() <= 128);
        assertTrue(UserSkillService.isValidUserId(longId));
        assertFalse(UserSkillService.isValidUserId("u-" + "a".repeat(130)));
    }

    @Test
    void s3StoragePrefixGuardCollapsesDoubleSlashesAndRejectsDotSegments() {
        assertEquals("oaf-skills/demo", SkillStorageProperties.normalizePrefix("oaf-skills//demo/"));
        var file = new AgentManagerProperties.FileConfig(
            true, 10, 10, "", 7, 100, 10, false, 10, "s3", "", "http://minio:9000", "ak", "sk", "bucket", "", "", false, "", 10, "oaf-skills//demo", "us-east-1");
        var skill = new SkillStorageProperties(
            "s3", "", "v1", "http://minio:9000", "ak", "sk", "bucket", "oaf-skills/demo", 0L, "merge");
        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(file, skill));

        var dotFile = new AgentManagerProperties.FileConfig(
            true, 10, 10, "", 7, 100, 10, false, 10, "s3", "", "http://minio:9000", "ak", "sk", "bucket", "", "", false, "", 10, "oaf-files/../escape", "us-east-1");
        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(dotFile, skill));
    }
}
