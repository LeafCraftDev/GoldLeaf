package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@link StorageDaemonHistoryIpcClient} and {@link GoldLeafConfig.History.StorageDaemon}
 * fail-closed dual-writer lockout ({@code goldleaf-ADR-043}, {@code goldleaf-ADR-054} {@code PITR-05},
 * {@code goldleaf-ADR-055} {@code AUDIT-07}, {@code S-002}, {@code S-004}).
 */
public class StorageDaemonHistoryIpcClientTest {

    @Test
    void ipcClientSpeaksAuthenticatedUnixSocketWireFormatAndFailsClosedWhenOffline(@TempDir final Path tempDir)
        throws Exception {
        final String secret = "ipc-test-secret-054";
        final Path sock = tempDir.resolve(".goldleaf-storage.sock");

        // 1. Offline socket fails closed on HQ_OP_CONFLICT_CHECK (COVERAGE_PARTIAL_DEGRADED -> preserve-newer refuses!)
        final StorageDaemonHistoryIpcClient offlineClient =
            new StorageDaemonHistoryIpcClient(sock, "compute-1", "daemon-1", secret);
        final var offlineCc = offlineClient.checkPostTargetConflicts(new LshdHistoryRpcCodec.ConflictCheckRequest(
            "minecraft:overworld", 0, 0, 100L, 500L,
            List.of(new LshdHistoryRpcCodec.ConflictCheckCoord(0, 64, 0, 100L, 1L, 1))
        ));
        assertEquals(LshdHistoryRpcCodec.COVERAGE_PARTIAL_DEGRADED, offlineCc.coverageFlags());
        assertThrows(IOException.class, offlineClient::queryStatus);

        // 2. Live loopback Unix socket echoing valid A.1.1 0x27/0x28 responses matching DaemonHistoryRpcServer
        final AtomicBoolean running = new AtomicBoolean(true);
        try (ServerSocketChannel ssc = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            ssc.bind(UnixDomainSocketAddress.of(sock));
            final Thread serverThread = new Thread(() -> {
                long seq = 1L;
                while (running.get() && ssc.isOpen()) {
                    try (SocketChannel ch = ssc.accept()) {
                        final byte[] reqFrame = readFrame(ch);
                        final byte fType = GoldLeafShardPeerTransport.peekFrameType(reqFrame);
                        final LshdHistoryRpcCodec.RpcFragment frag =
                            LshdHistoryRpcCodec.decodeFragment(reqFrame, fType, "daemon-1", secret);
                        final byte[] respPayload;
                        if (fType == GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC
                            && frag.op() == LshdHistoryRpcCodec.HQ_OP_STATUS) {
                            final ByteArrayOutputStream b = new ByteArrayOutputStream();
                            try (DataOutputStream out = new DataOutputStream(b)) {
                                out.writeUTF("daemon-1");
                                out.writeByte(1);
                                out.writeByte(0x07);
                                out.writeByte(1);
                                out.writeLong(1024L);
                                out.writeLong(64L << 30);
                                out.writeLong(512L);
                                out.writeLong(64L << 30);
                                out.writeLong(1000L);
                                out.writeLong(2000L);
                                out.writeLong(100L);
                                out.writeLong(200L);
                                out.writeInt(3);
                                out.writeInt(2);
                                out.writeLong(0L);
                                out.writeLong(0L);
                                out.writeLong(0L);
                                out.writeShort(0);
                            }
                            respPayload = b.toByteArray();
                        } else if (fType == GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC
                            && frag.op() == LshdHistoryRpcCodec.HQ_OP_CONFLICT_CHECK) {
                            respPayload = LshdHistoryRpcCodec.encodeConflictCheckResponse(
                                new LshdHistoryRpcCodec.ConflictCheckResponse(
                                    LshdHistoryRpcCodec.COVERAGE_COMPLETE,
                                    1, 2, 500L,
                                    List.of(new LshdHistoryRpcCodec.ConflictEntry(
                                        0, 64, 0, new UUID(0L, 9L), "actor#9", 250L, 2
                                    ))
                                )
                            );
                        } else if (fType == GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC
                            && frag.op() == StorageDaemonHistoryIpcClient.HA_OP_WAL_APPEND) {
                            final ByteArrayOutputStream b = new ByteArrayOutputStream();
                            try (DataOutputStream out = new DataOutputStream(b)) {
                                out.writeLong(42L);
                            }
                            respPayload = b.toByteArray();
                        } else {
                            respPayload = new byte[0];
                        }
                        final byte[] respFrame = LshdHistoryRpcCodec.encodeFragmented(
                            fType,
                            frag.op() | 0x80,
                            frag.requestId(),
                            "daemon-1",
                            frag.originNodeId(),
                            seq++,
                            System.currentTimeMillis(),
                            LshdHistoryRpcCodec.STATUS_OK,
                            respPayload,
                            LshdHistoryRpcCodec.LAN_MAX_CHUNK_PAYLOAD_BYTES,
                            secret
                        ).get(0);
                        writeFrame(ch, respFrame);
                    } catch (final IOException ignored) {
                        break;
                    }
                }
            }, "Test-UnixSocket-MockDaemon");
            serverThread.setDaemon(true);
            serverThread.start();

            final var status = offlineClient.queryStatus();
            assertEquals("daemon-1", status.storageNodeId());
            assertTrue(status.snapshotsEnabled());
            assertTrue(status.actionsEnabled());
            assertTrue(status.linkSnapshots());
            assertEquals(3, status.snapshotEpochCount());
            assertEquals(2, status.actionSegmentCount());

            final var cc = offlineClient.checkPostTargetConflicts(new LshdHistoryRpcCodec.ConflictCheckRequest(
                "minecraft:overworld", 0, 0, 100L, 500L,
                List.of(new LshdHistoryRpcCodec.ConflictCheckCoord(0, 64, 0, 100L, 1L, 1))
            ));
            assertEquals(LshdHistoryRpcCodec.COVERAGE_COMPLETE, cc.coverageFlags());
            assertEquals(1, cc.conflicts().size());
            assertEquals(250L, cc.conflicts().get(0).laterTimeMs());

            final long walSeq = offlineClient.appendWalRecord(
                UUID.randomUUID(), "minecraft:overworld", "region", 0, 0, 0, 999L, new byte[] {1, 2, 3, 4}
            );
            assertEquals(42L, walSeq);

            running.set(false);
            serverThread.interrupt();
        } finally {
            Files.deleteIfExists(sock);
        }
    }

    @Test
    void goldLeafConfigFailsClosedOnDualWriterOrMissingDaemonSecret(@TempDir final Path tempDir) throws Exception {
        final Path cfgPath = tempDir.resolve("goldleaf.yml");

        // Dual-writer conflict (storage-daemon + explicit standalone actions) must fail closed (AUDIT-07, S-004)
        Files.writeString(cfgPath, """
            config-version: 1
            history:
              storage-daemon:
                enabled: true
                ipc-socket: ".goldleaf-storage.sock"
                target-node-id: "shard-1"
                cluster-secret: "secret-123"
              actions:
                enabled: true
            """);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(cfgPath));

        // Missing secret when storage-daemon enabled must fail closed
        Files.writeString(cfgPath, """
            config-version: 1
            history:
              storage-daemon:
                enabled: true
                ipc-socket: ".goldleaf-storage.sock"
                target-node-id: "shard-1"
                cluster-secret: ""
            """);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(cfgPath));

        // Valid storage-daemon-only configuration loads cleanly (snapshots always active and delegated to daemon)
        Files.writeString(cfgPath, """
            config-version: 1
            history:
              storage-daemon:
                enabled: true
                ipc-socket: ".goldleaf-storage.sock"
                target-node-id: "shard-1"
                cluster-secret: "secret-123"
              actions:
                enabled: false
            """);
        final GoldLeafConfig loaded = GoldLeafConfig.load(cfgPath);
        assertTrue(loaded.history.storageDaemon.enabled);
        assertTrue(loaded.history.snapshots.enabled);
        assertFalse(loaded.history.actions.enabled);

        // Storage-daemon enabled without explicit standalone switches auto-disables implicit standalone actions
        final Path implicitDaemonCfg = tempDir.resolve("daemon-only").resolve("goldleaf.yml");
        Files.createDirectories(implicitDaemonCfg.getParent());
        Files.writeString(implicitDaemonCfg, """
            config-version: 1
            history:
              storage-daemon:
                enabled: true
                ipc-socket: ".goldleaf-storage.sock"
                target-node-id: "shard-1"
                cluster-secret: "secret-123"
            """);
        final GoldLeafConfig implicitLoaded = GoldLeafConfig.load(implicitDaemonCfg);
        assertTrue(implicitLoaded.history.storageDaemon.enabled);
        assertTrue(implicitLoaded.history.snapshots.enabled);
        assertFalse(implicitLoaded.history.actions.enabled);
    }

    private static byte[] readFrame(final SocketChannel ch) throws IOException {
        final ByteBuffer lenBuf = ByteBuffer.allocate(4);
        while (lenBuf.hasRemaining()) {
            if (ch.read(lenBuf) < 0) {
                throw new IOException("EOF");
            }
        }
        lenBuf.flip();
        final byte[] data = new byte[lenBuf.getInt()];
        final ByteBuffer body = ByteBuffer.wrap(data);
        while (body.hasRemaining()) {
            if (ch.read(body) < 0) {
                throw new IOException("EOF");
            }
        }
        return data;
    }

    private static void writeFrame(final SocketChannel ch, final byte[] frame) throws IOException {
        final ByteBuffer buf = ByteBuffer.allocate(4 + frame.length);
        buf.putInt(frame.length);
        buf.put(frame);
        buf.flip();
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }
}
