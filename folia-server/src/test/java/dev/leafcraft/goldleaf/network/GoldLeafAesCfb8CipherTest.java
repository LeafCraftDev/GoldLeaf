package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.natives.encryption.JavaVelocityCipher;
import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.MoreByteBufUtils;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.spi.NativeCipherSpi;
import java.security.GeneralSecurityException;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.Varint21LengthFieldPrepender;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verifies ABI 5u hardware AES-NI AES-128-CFB8 single-stream, 8-byte parallel decrypt,
 * interleaved 8-way/4-way/1-way batch encryption, {@link EventLoopBroadcastWave} IV continuity,
 * and {@link CipherEncoder} shared-buffer copy guards ({@code goldleaf-ADR-028},
 * {@code goldleaf-ADR-051}, {@code S-001}, {@code S-002}, {@code S-004}).
 */
public final class GoldLeafAesCfb8CipherTest {

    private static SecretKey keyOf(final int seed) {
        final byte[] bytes = new byte[16];
        for (int i = 0; i < 16; i++) {
            bytes[i] = (byte) (seed * 37 + i * 19 + 5);
        }
        return new SecretKeySpec(bytes, "AES");
    }

    private static byte[] jceProcess(final VelocityCipher cipher, final byte[] data) {
        final ByteBuf heap = PooledByteBufAllocator.DEFAULT.heapBuffer(data.length, data.length);
        try {
            heap.writeBytes(data);
            cipher.process(heap);
            final byte[] out = new byte[data.length];
            heap.readBytes(out);
            return out;
        } finally {
            heap.release();
        }
    }

    private static byte[] drainAndDecryptWithJce(final EmbeddedChannel ch, final VelocityCipher jceDec) {
        final ByteBuf combined = PooledByteBufAllocator.DEFAULT.heapBuffer();
        try {
            ByteBuf piece;
            while ((piece = ch.readOutbound()) != null) {
                try {
                    final ByteBuf heap = MoreByteBufUtils.ensureCompatible(
                        PooledByteBufAllocator.DEFAULT, jceDec, piece
                    );
                    try {
                        jceDec.process(heap);
                        combined.writeBytes(heap);
                    } finally {
                        heap.release();
                    }
                } finally {
                    piece.release();
                }
            }
            final byte[] out = new byte[combined.readableBytes()];
            combined.readBytes(out);
            return out;
        } finally {
            combined.release();
        }
    }

    @Test
    void singleStreamEncryptAndParallelDecryptMatchJceAcrossStreamingLengths() throws GeneralSecurityException {
        Assumptions.assumeTrue(GoldLeafNativeBridge.isAes128Cfb8Available());
        assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, GoldLeafNativeBridge.abiVersion());

        final SecretKey key = keyOf(1);
        final byte[] iv = key.getEncoded();
        final int[] sizes = {1, 2, 7, 8, 9, 15, 16, 17, 31, 32, 33, 255, 256, 1025, 4096};

        final GoldLeafAesCfb8Cipher enc = GoldLeafAesCfb8Cipher.forEncryption(key, iv);
        final GoldLeafAesCfb8Cipher dec = GoldLeafAesCfb8Cipher.forDecryption(key, iv);
        final VelocityCipher jceEnc = JavaVelocityCipher.FACTORY.forEncryption(key);
        final VelocityCipher jceDec = JavaVelocityCipher.FACTORY.forDecryption(key);
        final ByteBufAllocator alloc = PooledByteBufAllocator.DEFAULT;
        try {
            assertTrue(enc.nativeEncryptContextAddress() != 0L);
            assertEquals(0L, dec.nativeEncryptContextAddress());
            for (int idx = 0; idx < sizes.length; idx++) {
                final int len = sizes[idx];
                final byte[] plain = new byte[len];
                for (int i = 0; i < len; i++) {
                    plain[i] = (byte) ((i * 73 + idx * 17) ^ 0xA5);
                }
                final byte[] expectedCt = jceProcess(jceEnc, plain);
                final ByteBuf buf = alloc.directBuffer(len, len);
                try {
                    buf.writeBytes(plain);
                    enc.process(buf);
                    final byte[] gotCt = new byte[len];
                    buf.getBytes(0, gotCt);
                    assertArrayEquals(expectedCt, gotCt, "1-way encrypt mismatch at len=" + len);

                    dec.process(buf);
                    final byte[] gotPt = new byte[len];
                    buf.readBytes(gotPt);
                    assertArrayEquals(plain, gotPt, "8-byte parallel decrypt mismatch at len=" + len);

                    assertArrayEquals(plain, jceProcess(jceDec, gotCt));
                } finally {
                    buf.release();
                }
            }
        } finally {
            enc.close();
            enc.close(); // idempotent close (S-002)
            assertEquals(0L, enc.nativeEncryptContextAddress());
            assertThrows(IllegalStateException.class, () -> enc.process(alloc.directBuffer(4).release() ? null : null));
            dec.close();
            jceEnc.close();
            jceDec.close();
        }
    }

    @Test
    void eventLoopBroadcastWaveBatchEncryptsTenEncryptedViewersWithExactIvContinuity() throws GeneralSecurityException {
        Assumptions.assumeTrue(GoldLeafNativeBridge.isAes128Cfb8Available());

        final int viewers = 10; // exercises 8-way + 1-way interleaved batch encryption
        final EmbeddedChannel[] channels = new EmbeddedChannel[viewers];
        final ChannelHandlerContext[] prependerCtxs = new ChannelHandlerContext[viewers];
        final ChannelHandlerContext[] encryptCtxs = new ChannelHandlerContext[viewers];
        final VelocityCipher[] jceDecs = new VelocityCipher[viewers];

        final byte[] preRaw = new byte[] {0x04, 0x20, 0x01, 0x02, 0x03};
        final byte[] pktGroup0 = new byte[] {0x05, 0x2B, 0x10, 0x20, 0x30, 0x40};
        final byte[] pktGroup1 = new byte[] {0x03, 0x4C, 0x55, 0x66};
        final byte[] pktIndiv = new byte[] {0x04, 0x2E, 0x77, 0x78, 0x79};
        final byte[] postRaw = new byte[] {0x06, 0x21, 0x09, 0x08, 0x07, 0x06, 0x05};

        final byte[] slab = new byte[pktGroup0.length + pktGroup1.length + pktIndiv.length];
        System.arraycopy(pktGroup0, 0, slab, 0, pktGroup0.length);
        final int offG1 = pktGroup0.length;
        System.arraycopy(pktGroup1, 0, slab, offG1, pktGroup1.length);
        final int offInd = offG1 + pktGroup1.length;
        System.arraycopy(pktIndiv, 0, slab, offInd, pktIndiv.length);

        try {
            final int[] members = new int[viewers];
            final int[] viewerTotalBytes = new int[viewers];
            final int[] viewerExcludedBytes = new int[viewers];
            for (int v = 0; v < viewers; v++) {
                members[v] = v;
                final SecretKey key = keyOf(20 + v);
                jceDecs[v] = JavaVelocityCipher.FACTORY.forDecryption(key);
                final GoldLeafAesCfb8Cipher enc = GoldLeafAesCfb8Cipher.forEncryption(key, key.getEncoded());
                final EmbeddedChannel ch = new EmbeddedChannel();
                ch.pipeline()
                    .addLast(HandlerNames.ENCRYPT, new CipherEncoder(enc))
                    .addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                channels[v] = ch;
                prependerCtxs[v] = ch.pipeline().context(HandlerNames.PREPENDER);
                encryptCtxs[v] = ch.pipeline().context(HandlerNames.ENCRYPT);
                assertNotNull(prependerCtxs[v]);
                assertNotNull(encryptCtxs[v]);
            }

            // 1. Pre-wave write through CipherEncoder (advances each stream's IV)
            for (int v = 0; v < viewers; v++) {
                final ByteBuf pre = PooledByteBufAllocator.DEFAULT.directBuffer(preRaw.length, preRaw.length);
                pre.writeBytes(preRaw);
                prependerCtxs[v].writeAndFlush(pre);
            }

            // 2. Coalesced EventLoopBroadcastWave: viewer 2 excluded from pktGroup0, viewer 7 gets pktIndiv too
            viewerExcludedBytes[2] = pktGroup0.length;
            viewerTotalBytes[7] = pktIndiv.length;
            final EventLoopBroadcastWave wave = new EventLoopBroadcastWave(
                slab,
                channels,
                prependerCtxs,
                encryptCtxs,
                viewerTotalBytes,
                new int[] {offInd},
                new int[] {pktIndiv.length},
                new int[] {1},
                new int[] {7},
                new int[][] {members},
                new int[] {pktGroup0.length + pktGroup1.length},
                viewerExcludedBytes,
                new int[] {0, 0},
                new int[] {0, offG1},
                new int[] {pktGroup0.length, pktGroup1.length},
                new int[] {2, -1}
            );
            wave.run();

            // 3. Post-wave write through CipherEncoder (verifies exact IV continuity after batch encrypt)
            for (int v = 0; v < viewers; v++) {
                final ByteBuf post = PooledByteBufAllocator.DEFAULT.directBuffer(postRaw.length, postRaw.length);
                post.writeBytes(postRaw);
                prependerCtxs[v].writeAndFlush(post);
            }

            for (int v = 0; v < viewers; v++) {
                final ByteBuf expectedBuf = PooledByteBufAllocator.DEFAULT.heapBuffer();
                try {
                    expectedBuf.writeBytes(preRaw);
                    if (v != 2) {
                        expectedBuf.writeBytes(pktGroup0);
                    }
                    expectedBuf.writeBytes(pktGroup1);
                    if (v == 7) {
                        expectedBuf.writeBytes(pktIndiv);
                    }
                    expectedBuf.writeBytes(postRaw);
                    final byte[] expected = new byte[expectedBuf.readableBytes()];
                    expectedBuf.readBytes(expected);
                    final byte[] actual = drainAndDecryptWithJce(channels[v], jceDecs[v]);
                    assertArrayEquals(expected, actual, "Encrypted broadcast wave mismatch on viewer " + v);
                } finally {
                    expectedBuf.release();
                }
            }
        } finally {
            for (int v = 0; v < viewers; v++) {
                if (jceDecs[v] != null) {
                    jceDecs[v].close();
                }
                if (channels[v] != null) {
                    channels[v].finishAndReleaseAll();
                }
            }
        }
    }

    @Test
    void cipherEncoderCopiesSharedPooledSliceInsteadOfMutatingInPlace() throws GeneralSecurityException {
        Assumptions.assumeTrue(GoldLeafNativeBridge.isAes128Cfb8Available());

        final byte[] plain = new byte[64];
        for (int i = 0; i < plain.length; i++) {
            plain[i] = (byte) ((i * 59) ^ 0x5A);
        }
        final ByteBuf origin = PooledByteBufAllocator.DEFAULT.directBuffer(plain.length, plain.length);
        origin.writeBytes(plain);

        final SecretKey kA = keyOf(81);
        final SecretKey kB = keyOf(82);
        final EmbeddedChannel chA = new EmbeddedChannel(
            new CipherEncoder(GoldLeafAesCfb8Cipher.forEncryption(kA, kA.getEncoded()))
        );
        final EmbeddedChannel chB = new EmbeddedChannel(
            new CipherEncoder(GoldLeafAesCfb8Cipher.forEncryption(kB, kB.getEncoded()))
        );
        final VelocityCipher decA = JavaVelocityCipher.FACTORY.forDecryption(kA);
        final VelocityCipher decB = JavaVelocityCipher.FACTORY.forDecryption(kB);
        try {
            assertTrue(chA.writeOutbound(origin.retainedSlice()));
            assertTrue(chB.writeOutbound(origin.retainedSlice()));

            assertArrayEquals(plain, drainAndDecryptWithJce(chA, decA));
            assertArrayEquals(plain, drainAndDecryptWithJce(chB, decB));

            final byte[] after = new byte[plain.length];
            origin.getBytes(0, after);
            assertArrayEquals(plain, after, "Shared direct ByteBuf must remain unmodified");
            origin.release();
            assertEquals(0, origin.refCnt());
        } finally {
            decA.close();
            decB.close();
            chA.finishAndReleaseAll();
            chB.finishAndReleaseAll();
        }
    }

    @Test
    void spiProviderCreatesWorkingEncryptionAndDecryptionCiphers() throws GeneralSecurityException {
        Assumptions.assumeTrue(GoldLeafNativeBridge.isAes128Cfb8Available());

        final NativeCipherSpi spi = GoldLeafAesCfb8Cipher.createSpiProvider();
        final SecretKey key = keyOf(99);
        final VelocityCipher enc = spi.tryCreateEncryptionCipher(key);
        final VelocityCipher dec = spi.tryCreateDecryptionCipher(key);
        assertNotNull(enc);
        assertNotNull(dec);
        try {
            final byte[] msg = "GoldLeaf AES-NI CFB8 SPI parity check!".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final ByteBuf buf = PooledByteBufAllocator.DEFAULT.directBuffer(msg.length, msg.length);
            try {
                buf.writeBytes(msg);
                enc.process(buf);
                dec.process(buf);
                final byte[] out = new byte[msg.length];
                buf.readBytes(out);
                assertArrayEquals(msg, out);
            } finally {
                buf.release();
            }
        } finally {
            enc.close();
            dec.close();
        }
    }
}
