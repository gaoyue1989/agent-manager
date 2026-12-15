package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.service.storage.FileStorage;

class SessionCleanupExternalFileTest {

    @Test
    void cleanupExpiredSessionFilesSkipsStorageDeleteWhenStorageTypeIsExternal() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var selectPs = mock(PreparedStatement.class);
        var deletePs = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.startsWith("SELECT")) {
                return selectPs;
            }
            return deletePs;
        });
        when(selectPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("id")).thenReturn("f-ext", "f-loc");
        when(rs.getString("storage_type")).thenReturn("external", "local");
        when(rs.getString("storage_key")).thenReturn("https://example.com/a.pdf", "local/b.pdf");
        when(deletePs.executeUpdate()).thenReturn(1);

        var fileStorage = mock(FileStorage.class);
        var svc = new SessionCleanupService(ds, null, null, null, null, null, null, null, fileStorage, null, null);
        Method m = SessionCleanupService.class.getDeclaredMethod("cleanupExpiredSessionFiles", Instant.class);
        m.setAccessible(true);
        int deleted = (int) m.invoke(svc, Instant.now());

        assertEquals(2, deleted);
        verify(fileStorage, never()).delete("https://example.com/a.pdf");
        verify(fileStorage).delete("local/b.pdf");
    }
}
