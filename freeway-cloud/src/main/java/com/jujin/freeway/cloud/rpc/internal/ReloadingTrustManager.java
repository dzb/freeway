package com.jujin.freeway.cloud.rpc.internal;

import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The trust anchors as a delegate: every peer check reads the material the
 * connection currently has, so a rotated truststore takes effect on the next
 * handshake — the case a CA rotation produces, and the one a restart-only policy
 * answers with a rolling restart of every process.
 *
 * <p>Each check works from one material snapshot (pinned per handshake
 * connection), so a rotation cannot mix the extended delegate and its fallback
 * or use different anchors for two callbacks of the same handshake. A delegate
 * that is not engine-aware (an older provider) still works: the
 * {@code SSLEngine} overloads fall back to the socket-shaped check, which is
 * what the JDK default managers implement anyway.</p>
 */
public final class ReloadingTrustManager extends X509ExtendedTrustManager {

    private final RotatingTlsMaterial material;

    public ReloadingTrustManager(RotatingTlsMaterial material) {
        this.material = material;
    }

    private static X509TrustManager delegateOf(RotatingTlsMaterial.Material snapshot) {
        return RotatingTlsMaterial.firstOf(
            snapshot.trustManagers(), X509TrustManager.class);
    }

    private static X509ExtendedTrustManager extendedOf(RotatingTlsMaterial.Material snapshot) {
        return RotatingTlsMaterial.firstOf(
            snapshot.trustManagers(), X509ExtendedTrustManager.class);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        RotatingTlsMaterial.Material snapshot =
            material.publicationForHandshake(socket).material();
        X509ExtendedTrustManager delegate = extendedOf(snapshot);
        if (delegate != null) {
            delegate.checkClientTrusted(chain, authType, socket);
            return;
        }
        requireDelegate(snapshot).checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        RotatingTlsMaterial.Material snapshot =
            material.publicationForHandshake(socket).material();
        X509ExtendedTrustManager delegate = extendedOf(snapshot);
        if (delegate != null) {
            delegate.checkServerTrusted(chain, authType, socket);
            return;
        }
        requireDelegate(snapshot).checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        RotatingTlsMaterial.Material snapshot =
            material.publicationForHandshake(engine).material();
        X509ExtendedTrustManager delegate = extendedOf(snapshot);
        if (delegate != null) {
            delegate.checkClientTrusted(chain, authType, engine);
            return;
        }
        requireDelegate(snapshot).checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        RotatingTlsMaterial.Material snapshot =
            material.publicationForHandshake(engine).material();
        X509ExtendedTrustManager delegate = extendedOf(snapshot);
        if (delegate != null) {
            delegate.checkServerTrusted(chain, authType, engine);
            return;
        }
        requireDelegate(snapshot).checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        requireDelegate(material.current()).checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        requireDelegate(material.current()).checkServerTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        X509TrustManager delegate = delegateOf(material.current());
        return delegate == null ? new X509Certificate[0] : delegate.getAcceptedIssuers();
    }

    private static X509TrustManager requireDelegate(RotatingTlsMaterial.Material snapshot)
            throws CertificateException {
        X509TrustManager delegate = delegateOf(snapshot);
        if (delegate == null) {
            throw new CertificateException("no trust manager configured");
        }
        return delegate;
    }
}
