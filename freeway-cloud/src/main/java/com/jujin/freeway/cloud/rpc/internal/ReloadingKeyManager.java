package com.jujin.freeway.cloud.rpc.internal;

import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * The client identity as a delegate: every alias choice reads the material the
 * connection currently has, so a rotated client certificate is presented on the
 * next handshake without touching the {@code SSLContext} or the clients built
 * from it.
 *
 * <p>An alias returned by this manager carries the material generation it was
 * chosen from. TLS callbacks for one handshake are not atomic — a rotation
 * landing between {@code chooseClientAlias} and
 * {@code getCertificateChain}/{@code getPrivateKey} must not pair a
 * certificate from one generation with a private key from another. The
 * generation is local to this manager (TLS never sees the alias on the wire),
 * and the manager pins the generation per SSLSocket/SSLEngine so the trust
 * manager callbacks of the same handshake read the same snapshot.</p>
 *
 * <p>Only the client side is answered — this is outbound material, and a
 * server alias from an outbound context has no meaning. Returning {@code null}
 * when no key manager is available is what "no client identity configured"
 * already looked like.</p>
 */
public final class ReloadingKeyManager extends X509ExtendedKeyManager {

    private static final String GENERATION_PREFIX = "\u0000freeway-tls:";

    private final RotatingTlsMaterial material;

    public ReloadingKeyManager(RotatingTlsMaterial material) {
        this.material = material;
    }

    private static X509ExtendedKeyManager delegateOf(RotatingTlsMaterial.Material snapshot) {
        return RotatingTlsMaterial.firstOf(
            snapshot.keyManagers(), X509ExtendedKeyManager.class);
    }

    private static String encode(long generation, String alias) {
        return GENERATION_PREFIX + generation + ":" + alias;
    }

    private record Decoded(long generation, String alias) {}

    private static Decoded decode(String alias) {
        if (alias == null || !alias.startsWith(GENERATION_PREFIX)) {
            return new Decoded(0L, alias);
        }
        int separator = alias.indexOf(':', GENERATION_PREFIX.length());
        if (separator < 0) {
            return new Decoded(0L, alias);
        }
        try {
            long generation = Long.parseLong(
                alias.substring(GENERATION_PREFIX.length(), separator));
            return new Decoded(generation, alias.substring(separator + 1));
        } catch (NumberFormatException malformed) {
            return new Decoded(0L, alias);
        }
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        RotatingTlsMaterial.Publication publication = material.currentPublication();
        X509ExtendedKeyManager delegate = delegateOf(publication.material());
        if (delegate == null) {
            return null;
        }
        String[] aliases = delegate.getClientAliases(keyType, issuers);
        if (aliases == null) {
            return null;
        }
        String[] wrapped = new String[aliases.length];
        for (int i = 0; i < aliases.length; i++) {
            wrapped[i] = aliases[i] == null
                ? null : encode(publication.generation(), aliases[i]);
        }
        return wrapped;
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
        RotatingTlsMaterial.Publication publication =
            material.publicationForHandshake(socket);
        X509ExtendedKeyManager delegate = delegateOf(publication.material());
        if (delegate == null) {
            return null;
        }
        String alias = delegate.chooseClientAlias(keyType, issuers, socket);
        return alias == null ? null : encode(publication.generation(), alias);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        return null; // outbound material cannot serve a TLS server role
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        return null;
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
        RotatingTlsMaterial.Publication publication =
            material.publicationForHandshake(engine);
        X509ExtendedKeyManager delegate = delegateOf(publication.material());
        if (delegate == null) {
            return null;
        }
        String alias = delegate.chooseEngineClientAlias(keyType, issuers, engine);
        return alias == null ? null : encode(publication.generation(), alias);
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        return null;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        if (alias == null) {
            return null;
        }
        Decoded decoded = decode(alias);
        X509ExtendedKeyManager delegate = delegateOf(
            material.materialForGeneration(decoded.generation()));
        return delegate == null ? null : delegate.getCertificateChain(decoded.alias());
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        if (alias == null) {
            return null;
        }
        Decoded decoded = decode(alias);
        X509ExtendedKeyManager delegate = delegateOf(
            material.materialForGeneration(decoded.generation()));
        return delegate == null ? null : delegate.getPrivateKey(decoded.alias());
    }
}
