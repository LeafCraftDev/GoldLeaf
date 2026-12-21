package dev.leafcraft.goldleaf.network;

import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.BufferPreference;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.papermc.paper.spi.NativeCipherSpi;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.SecretKey;
import org.jspecify.annotations.Nullable;

/**
 * Hardware AES-NI {@link VelocityCipher} backed by {@code libgoldleaf_native} ABI 5u FFM
 * ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-051}, {@code S-001}, {@code S-002}, {@code S-004}).
 *
 * <p>Owns one {@code 192}-byte off-heap {@link MemorySegment} holding the expanded AES-128 round
 * keys and 16-byte CFB8 feedback register. The same EventLoop-confined context serves both
 * single-packet {@link net.minecraft.network.CipherEncoder} calls (1-way AES-NI encrypt / 8-byte
 * parallel decrypt) and {@link EventLoopBroadcastWave} interleaved 8-way batch encryption so IV
 * state stays strictly synchronized in FIFO wire order. Key material is wiped via
 * {@link GoldLeafNativeBridge#aes128Cfb8Wipe(MemorySegment)} before freeing the arena on
 * {@link #close()} ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-051
 * @trace S-001, S-002, S-004
 */
public final class GoldLeafAesCfb8Cipher implements VelocityCipher, NativeCipherSpi.BatchEncryptCapable {

    private final boolean encrypt;
    private final Arena arena;
    private final MemorySegment ctxSegment;
    private final long ctxAddress;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private GoldLeafAesCfb8Cipher(
        final boolean encrypt,
        final byte[] key16,
        final byte[] iv16
    ) throws GeneralSecurityException {
        if (key16.length != 16 || iv16.length != 16) {
            throw new IllegalArgumentException("AES-128-CFB8 requires 16-byte key and IV");
        }
        final Arena ownedArena = Arena.ofShared();
        try {
            final MemorySegment seg = ownedArena.allocate(GoldLeafNativeBridge.GL_AES128_CFB8_CTX_BYTES, 16L);
            final int rc = GoldLeafNativeBridge.aes128Cfb8Init(seg, key16, iv16);
            if (rc != GoldLeafNativeBridge.GL_OK) {
                GoldLeafNativeBridge.aes128Cfb8Wipe(seg);
                ownedArena.close();
                throw new GeneralSecurityException("Native AES-NI CFB8 init failed: rc=" + rc);
            }
            this.encrypt = encrypt;
            this.arena = ownedArena;
            this.ctxSegment = seg;
            this.ctxAddress = seg.address();
        } catch (final Throwable t) {
            if (t instanceof GeneralSecurityException gse) {
                throw gse;
            }
            ownedArena.close();
            if (t instanceof Error err) {
                throw err;
            }
            throw new GeneralSecurityException("Failed to initialize GoldLeafAesCfb8Cipher", t);
        }
    }

    /** Creates an encrypting AES-NI cipher for Minecraft 26.3 (key == IV) or custom IV. */
    public static GoldLeafAesCfb8Cipher forEncryption(final SecretKey key, final byte[] iv16)
        throws GeneralSecurityException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(iv16, "iv16");
        final byte[] encoded = key.getEncoded();
        if (encoded == null) {
            throw new GeneralSecurityException("SecretKey has null encoded bytes");
        }
        try {
            return new GoldLeafAesCfb8Cipher(true, encoded, iv16);
        } finally {
            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    /** Creates a decrypting AES-NI cipher for Minecraft 26.3 (key == IV) or custom IV. */
    public static GoldLeafAesCfb8Cipher forDecryption(final SecretKey key, final byte[] iv16)
        throws GeneralSecurityException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(iv16, "iv16");
        final byte[] encoded = key.getEncoded();
        if (encoded == null) {
            throw new GeneralSecurityException("SecretKey has null encoded bytes");
        }
        try {
            return new GoldLeafAesCfb8Cipher(false, encoded, iv16);
        } finally {
            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    /** Registers the default Layer 2 {@link NativeCipherSpi} provider when AES-NI is available. */
    public static NativeCipherSpi createSpiProvider() {
        return new NativeCipherSpi() {
            @Override
            public @Nullable VelocityCipher tryCreateEncryptionCipher(final SecretKey key)
                throws GeneralSecurityException {
                if (!GoldLeafNativeBridge.isAes128Cfb8Available()) {
                    return null;
                }
                final byte[] iv = key.getEncoded();
                if (iv == null || iv.length != 16) {
                    return null;
                }
                try {
                    return forEncryption(key, iv);
                } finally {
                    java.util.Arrays.fill(iv, (byte) 0);
                }
            }

            @Override
            public @Nullable VelocityCipher tryCreateDecryptionCipher(final SecretKey key)
                throws GeneralSecurityException {
                if (!GoldLeafNativeBridge.isAes128Cfb8Available()) {
                    return null;
                }
                final byte[] iv = key.getEncoded();
                if (iv == null || iv.length != 16) {
                    return null;
                }
                try {
                    return forDecryption(key, iv);
                } finally {
                    java.util.Arrays.fill(iv, (byte) 0);
                }
            }
        };
    }

    @Override
    public long nativeEncryptContextAddress() {
        return (!this.closed.get() && this.encrypt) ? this.ctxAddress : 0L;
    }

    @Override
    public void process(final ByteBuf source) {
        if (this.closed.get()) {
            throw new IllegalStateException("GoldLeafAesCfb8Cipher already closed");
        }
        final int len = source.readableBytes();
        if (len <= 0) {
            return;
        }
        final long addr = source.memoryAddress() + source.readerIndex();
        final int rc = this.encrypt
            ? GoldLeafNativeBridge.aes128Cfb8Encrypt1Way(this.ctxAddress, addr, len)
            : GoldLeafNativeBridge.aes128Cfb8Decrypt1Way(this.ctxAddress, addr, len);
        if (rc != GoldLeafNativeBridge.GL_OK) {
            throw new IllegalStateException("Native AES-NI CFB8 process failed: rc=" + rc);
        }
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            try {
                GoldLeafNativeBridge.aes128Cfb8Wipe(this.ctxSegment);
            } finally {
                this.arena.close();
            }
        }
    }

    @Override
    public BufferPreference preferredBufferType() {
        return BufferPreference.DIRECT_REQUIRED;
    }
}
