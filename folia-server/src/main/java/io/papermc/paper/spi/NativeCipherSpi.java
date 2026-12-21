package io.papermc.paper.spi;

import com.velocitypowered.natives.encryption.VelocityCipher;
import java.security.GeneralSecurityException;
import javax.crypto.SecretKey;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 SPI allowing an optional native cipher provider (for example, hardware AES-NI
 * interleaved AES-128-CFB8) to supply {@link VelocityCipher} instances for
 * {@code Connection#setEncryptionKey} without introducing Layer 2 imports into Layer 1 classes
 * ({@code goldleaf-ADR-001}, {@code goldleaf-ADR-028}, {@code REQ-GL-ARCH-002}).
 */
public interface NativeCipherSpi {

    /**
     * Marker interface implemented by encrypting {@link VelocityCipher} instances that expose an
     * EventLoop-confined off-heap cipher context address for interleaved batch encryption.
     */
    interface BatchEncryptCapable {
        /**
         * Returns the off-heap cipher context address when active and encrypting, or {@code 0L}
         * if closed or decrypting. Must only be invoked on the owning Netty EventLoop thread.
         *
         * @return off-heap cipher context address, or {@code 0L} when unavailable
         */
        long nativeEncryptContextAddress();
    }

    /**
     * Creates an encrypting {@link VelocityCipher} for {@code key}, or returns {@code null} to
     * fall back to Velocity's default cipher loader.
     *
     * @param key 16-byte AES-128 session secret key
     * @return native encrypting cipher, or {@code null} to use the default cipher
     * @throws GeneralSecurityException if the supplied key is invalid for AES-128-CFB8
     */
    @Nullable VelocityCipher tryCreateEncryptionCipher(SecretKey key) throws GeneralSecurityException;

    /**
     * Creates a decrypting {@link VelocityCipher} for {@code key}, or returns {@code null} to
     * fall back to Velocity's default cipher loader.
     *
     * @param key 16-byte AES-128 session secret key
     * @return native decrypting cipher, or {@code null} to use the default cipher
     * @throws GeneralSecurityException if the supplied key is invalid for AES-128-CFB8
     */
    @Nullable VelocityCipher tryCreateDecryptionCipher(SecretKey key) throws GeneralSecurityException;

    /**
     * Holder for the active Layer 2 provider (strictly {@code null} when unregistered).
     */
    final class Holder {
        private static volatile @Nullable NativeCipherSpi active;

        private Holder() {
        }

        /**
         * Returns the currently registered native cipher provider, or {@code null} if none is
         * registered.
         *
         * @return registered native cipher provider, or {@code null}
         */
        public static @Nullable NativeCipherSpi get() {
            return active;
        }

        /**
         * Registers or clears the active native cipher provider.
         *
         * @param provider native cipher provider, or {@code null} to clear
         */
        public static void register(final @Nullable NativeCipherSpi provider) {
            active = provider;
        }
    }
}
