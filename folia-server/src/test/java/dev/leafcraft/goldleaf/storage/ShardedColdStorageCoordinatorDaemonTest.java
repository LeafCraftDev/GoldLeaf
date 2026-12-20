package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 verification for {@link ShardedColdStorageCoordinator} loopback Unix-socket delegation
 * to {@code :GoldLeaf:storage-daemon} via {@link StorageDaemonHistoryIpcClient}
 * ({@code goldleaf-ADR-043} {@code STORAGE-03}, {@code STORAGE-05}, {@code S-002}, {@code S-004}).
 *
 * @governedBy goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
final class ShardedColdStorageCoordinatorDaemonTest {

    @Test
    void delegatesWakePromotionHibernateDemotionAndHealthOverLoopbackIpc(final @TempDir Path tempDir) throws Exception {
        final String secret = "adr043-handoff-secret";
        final Path sockPath = tempDir.resolve(".goldleaf-storage.sock");
        final Path daemonReplicaDir = tempDir.resolve("daemon-replicas");
        Files.createDirectories(daemonReplicaDir);
        final byte[] replicaBytes = "mock-lca-v3-region-payload".getBytes(StandardCharsets.UTF_8);
        final Path daemonReplicaFile = daemonReplicaDir.resolve("r.0.0.lca");
        Files.write(daemonReplicaFile, replicaBytes);

        final AtomicReference<byte[]> demotedCopy = new AtomicReference<>();
        final AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocketChannel ssc = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            ssc.bind(UnixDomainSocketAddress.of(sockPath));
            final Thread serverThread = new Thread(() -> {
                while (running.get() && ssc.isOpen()) {
                    try (SocketChannel client = ssc.accept()) {
                        final byte[] reqFrame = readLengthPrefixed(client);
                        final byte frameType = GoldLeafShardPeerTransport.peekFrameType(reqFrame);
                        final LshdHistoryRpcCodec.RpcFragment frag =
                            LshdHistoryRpcCodec.decodeFragment(reqFrame, frameType, "daemon-1", secret);
                        final int respOp = frag.op() | 0x80;
                        final byte[] respPayload;
                        int status = LshdHistoryRpcCodec.STATUS_OK;

                        if (frameType == GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC
                            && frag.op() == StorageDaemonHistoryIpcClient.HQ_OP_HEALTH) {
                            final ByteArrayOutputStream b = new ByteArrayOutputStream(64);
                            try (DataOutputStream out = new DataOutputStream(b)) {
                                out.writeUTF("daemon-1");
                                out.writeByte(1); // STORAGE_ONLINE
                                out.writeLong(4096L);
                                out.writeInt(3);
                                out.writeInt(2);
                                out.writeInt(25586);
                            }
                            respPayload = b.toByteArray();
                        } else if (frameType == GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC
                            && frag.op() == StorageDaemonHistoryIpcClient.HA_OP_PROMOTE_REGION) {
                            final Path targetPath;
                            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(frag.payload()))) {
                                in.readLong();
                                in.readLong();
                                in.readUTF();
                                in.readUTF();
                                in.readInt();
                                in.readInt();
                                targetPath = Path.of(in.readUTF());
                            }
                            Files.createDirectories(targetPath.getParent());
                            Files.write(targetPath, Files.readAllBytes(daemonReplicaFile));
                            respPayload = encodeHandoffResp(true, 4, replicaBytes.length, "PROMOTED_LOCAL");
                        } else if (frameType == GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC
                            && frag.op() == StorageDaemonHistoryIpcClient.HA_OP_DEMOTE_REGION) {
                            final Path srcPath;
                            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(frag.payload()))) {
                                in.readLong();
                                in.readLong();
                                in.readUTF();
                                in.readUTF();
                                in.readInt();
                                in.readInt();
                                srcPath = Path.of(in.readUTF());
                            }
                            final byte[] absorbed = Files.readAllBytes(srcPath);
                            demotedCopy.set(absorbed);
                            respPayload = encodeHandoffResp(true, 4, absorbed.length, "DEMOTED_LOCAL");
                        } else {
                            status = LshdHistoryRpcCodec.STATUS_NOT_FOUND;
                            respPayload = new byte[0];
                        }

                        final List<byte[]> respFrames = LshdHistoryRpcCodec.encodeFragmented(
                            frameType,
                            respOp,
                            frag.requestId(),
                            "daemon-1",
                            "shard-1",
                            1L,
                            System.currentTimeMillis(),
                            status,
                            respPayload,
                            LshdHistoryRpcCodec.LAN_MAX_CHUNK_PAYLOAD_BYTES,
                            secret
                        );
                        for (final byte[] rf : respFrames) {
                            writeLengthPrefixed(client, rf);
                        }
                    } catch (final ClosedChannelException ignored) {
                        break;
                    } catch (final IOException ignored) {
                        // test teardown
                    }
                }
            }, "Test-Daemon-IPC");
            serverThread.setDaemon(true);
            serverThread.start();

            final StorageDaemonHistoryIpcClient client =
                new StorageDaemonHistoryIpcClient(sockPath, "shard-1", "daemon-1", secret);

            // 1. Verify loopback health probe matches ADR-043 §4.2 contract.
            final StorageDaemonHistoryIpcClient.DaemonHealthResponse health = client.queryHealth();
            assertEquals("daemon-1", health.storageNodeId());
            assertEquals(1, health.storageState());
            assertEquals(4096L, health.walBacklogBytes());
            assertEquals(3, health.warmRegionCount());
            assertEquals(25586, health.storagePort());

            // 2. Verify ShardedColdStorageCoordinator prioritizes daemon promotion over cold-store fetch.
            final Path coldDir = tempDir.resolve("cold-store");
            final FileSystemColdRegionBlobStore coldStore = new FileSystemColdRegionBlobStore(coldDir);
            try (ShardedColdStorageCoordinator coord = new ShardedColdStorageCoordinator(
                coldStore, null, 0L, 30, false
            )) {
                coord.setStorageDaemonClient(client);
                final Path activeRegion = tempDir.resolve("active-world/region/r.0.0.lca");
                assertFalse(Files.exists(activeRegion));
                assertTrue(coord.hydrateIfMissingLocally("world", "region", 0, 0, activeRegion, null));
                assertEquals(1L, coord.daemonPromotions());
                assertEquals(0L, coord.coldHydrations());
                assertArrayEquals(replicaBytes, Files.readAllBytes(activeRegion));

                // 3. Modify active file and demote back to daemon on quiesce/hibernate.
                final byte[] updatedBytes = "updated-quiescent-lca-payload".getBytes(StandardCharsets.UTF_8);
                Files.write(activeRegion, updatedBytes);
                assertTrue(coord.demoteRegionToDaemon("world", "region", 0, 0, activeRegion));
                assertEquals(1L, coord.daemonDemotions());
                assertArrayEquals(updatedBytes, demotedCopy.get());
            }

            // 4. Verify legacy in-JVM fallback when no storage-daemon client is attached.
            final Path seedFile = tempDir.resolve("seed/r.1.1.lca");
            Files.createDirectories(seedFile.getParent());
            final byte[] coldFallbackBytes = "cold-store-fallback".getBytes(StandardCharsets.UTF_8);
            Files.write(seedFile, coldFallbackBytes);
            final FileSystemColdRegionBlobStore coldStore2 = new FileSystemColdRegionBlobStore(coldDir);
            coldStore2.uploadRegionAtomic("world", "region", 1, 1, seedFile);
            try (ShardedColdStorageCoordinator legacyCoord = new ShardedColdStorageCoordinator(
                coldStore2, null, 0L, 30, false
            )) {
                final Path legacyTarget = tempDir.resolve("legacy-world/region/r.1.1.lca");
                assertTrue(legacyCoord.hydrateIfMissingLocally("world", "region", 1, 1, legacyTarget, null));
                assertEquals(0L, legacyCoord.daemonPromotions());
                assertEquals(1L, legacyCoord.coldHydrations());
                assertArrayEquals(coldFallbackBytes, Files.readAllBytes(legacyTarget));
            }
        } finally {
            running.set(false);
        }
    }

    private static byte[] encodeHandoffResp(
        final boolean ok,
        final int chunks,
        final long bytesCopied,
        final String diag
    ) throws IOException {
        final ByteArrayOutputStream b = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(b)) {
            out.writeBoolean(ok);
            out.writeInt(chunks);
            out.writeLong(bytesCopied);
            out.writeUTF(diag);
        }
        return b.toByteArray();
    }

    private static byte[] readLengthPrefixed(final SocketChannel ch) throws IOException {
        final ByteBuffer lenBuf = ByteBuffer.allocate(4);
        while (lenBuf.hasRemaining()) {
            if (ch.read(lenBuf) < 0) {
                throw new IOException("EOF reading IPC length");
            }
        }
        lenBuf.flip();
        final int len = lenBuf.getInt();
        final ByteBuffer body = ByteBuffer.allocate(len);
        while (body.hasRemaining()) {
            if (ch.read(body) < 0) {
                throw new IOException("EOF reading IPC body");
            }
        }
        return body.array();
    }

    private static void writeLengthPrefixed(final SocketChannel ch, final byte[] frame) throws IOException {
        final ByteBuffer buf = ByteBuffer.allocate(4 + frame.length);
        buf.putInt(frame.length);
        buf.put(frame);
        buf.flip();
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }
}
