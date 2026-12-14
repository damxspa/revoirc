package io.mrarm.irc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import androidx.core.app.NotificationCompat;
import androidx.appcompat.app.AlertDialog;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.CheckBox;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.X509TrustManager;

import io.mrarm.irc.config.ServerCertificateManager;
import io.mrarm.irc.config.ServerConfigData;
import io.mrarm.irc.config.ServerConfigManager;
import io.mrarm.irc.util.SettableFuture;
import io.mrarm.irc.util.WarningHelper;

public class UserOverrideTrustManager implements X509TrustManager, HostnameVerifier {

    private static final String TAG = "CertificateManager";

    private static final X509TrustManager sDefaultTrustManager = ServerCertificateManager.createKeyStoreTrustManager(null);

    private static final java.util.Map<UUID, List<X509Certificate>> sTempTrustedCertificates = new java.util.HashMap<>();

    private final Context mContext;
    private final UUID mServerUUID;
    private final ServerCertificateManager mManager;

    public UserOverrideTrustManager(Context context, UUID serverUUID) {
        mContext = context;
        mServerUUID = serverUUID;
        mManager = ServerCertificateManager.get(context, serverUUID);
    }

    public static boolean isSameCertificate(X509Certificate c1, X509Certificate c2) {
        if (c1 == c2) return true;
        if (c1 == null || c2 == null) return false;
        if (c1.equals(c2)) return true;
        try {
            return java.util.Arrays.equals(c1.getEncoded(), c2.getEncoded());
        } catch (Exception e) {
            return false;
        }
    }

    public static void addTempTrustedCertificate(UUID serverUUID, X509Certificate certificate) {
        if (serverUUID == null || certificate == null) return;
        synchronized (sTempTrustedCertificates) {
            List<X509Certificate> certs = sTempTrustedCertificates.get(serverUUID);
            if (certs == null) {
                certs = new ArrayList<>();
                sTempTrustedCertificates.put(serverUUID, certs);
            }
            for (X509Certificate existing : certs) {
                if (isSameCertificate(existing, certificate)) {
                    return;
                }
            }
            certs.add(certificate);
        }
    }

    public static boolean isTempTrustedCertificate(UUID serverUUID, X509Certificate certificate) {
        if (serverUUID == null || certificate == null) return false;
        synchronized (sTempTrustedCertificates) {
            List<X509Certificate> certs = sTempTrustedCertificates.get(serverUUID);
            if (certs == null) return false;
            for (X509Certificate cert : certs) {
                if (isSameCertificate(cert, certificate)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Clears all temporarily trusted certificates for a server.
     * Should be called when the connection is permanently closed.
     */
    public static void clearTempTrustedCertificates(UUID serverUUID) {
        if (serverUUID == null) return;
        synchronized (sTempTrustedCertificates) {
            sTempTrustedCertificates.remove(serverUUID);
        }
    }

    private String getServerName() {
        ServerConfigData server = ServerConfigManager.getInstance(mContext).findServer(mServerUUID);
        if (server != null)
            return server.name;
        return null;
    }

    private Future<Boolean> askUser(X509Certificate certificate, int stringId, Object... stringArgs) {
        SSLCertWarning warning = new SSLCertWarning(certificate, stringId, stringArgs);
        WarningHelper.showWarning(warning);
        return warning.mReturnValue;
    }

    public void addCertificateException(X509Certificate certificate, boolean temporary) {
        if (temporary) {
            addTempTrustedCertificate(mServerUUID, certificate);
        } else {
            mManager.addCertificateException(certificate);
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        throw new CertificateException("Not supported");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        if (chain == null || chain.length == 0)
            throw new CertificateException("Certificate chain is empty");
        try {
            if (sDefaultTrustManager == null)
                throw new CertificateException("No default trust manager");
            sDefaultTrustManager.checkServerTrusted(chain, authType);
        } catch (Exception e) {
            try {
                mManager.checkServerTrusted(chain, authType);
            } catch (Exception e2) {
                try {
                    if (mManager.hasCertificate(chain[0])) {
                        Log.i(TAG, "Accepting custom certificate from keystore");
                        return;
                    }
                } catch (Exception ignored) {
                }
                if (isTempTrustedCertificate(mServerUUID, chain[0])) {
                    Log.i(TAG, "A temporarily trusted certificate is being used - trusting the server");
                    return;
                }
                Log.i(TAG, "Unrecognized certificate");
                try {
                    X509Certificate cert = chain[0];
                    Boolean result;
                    try {
                        result = askUser(cert, R.string.certificate_bad_cert).get(30, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.TimeoutException e4) {
                        Log.w(TAG, "User did not respond to certificate prompt in time");
                        throw new CertificateException("Certificate validation prompt timed out");
                    }
                    if (!Boolean.TRUE.equals(result))
                        throw new UserRejectedCertificateException();
                } catch (InterruptedException e3) {
                    Thread.currentThread().interrupt();
                    throw new CertificateException("Asking user about the certificate failed - interrupted", e3);
                } catch (ExecutionException e3) {
                    throw new CertificateException("Asking user about the certificate failed", e3);
                }
            }
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        if (sDefaultTrustManager == null)
            return new X509Certificate[0];
        return sDefaultTrustManager.getAcceptedIssuers();
    }

    @Override
    public boolean verify(String hostname, SSLSession session) {
        if (HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session))
            return true;
        X509Certificate cert;
        try {
            java.security.cert.Certificate[] certs = session.getPeerCertificates();
            if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate))
                return false;
            cert = (X509Certificate) certs[0];
        } catch (SSLPeerUnverifiedException e) {
            Log.e(TAG, "Error while trying to get certificate info");
            return false;
        }
        try {
            if (isTempTrustedCertificate(mServerUUID, cert)) {
                Log.i(TAG, "Accepting hostname as a temporarily trusted certificate is being used");
                return true;
            }
            if (mManager.hasCertificate(cert)) {
                Log.i(TAG, "Accepting hostname as a custom cert is being used");
                return true;
            }
            if (ServerCertificateManager.certAppliesToHostname(cert, hostname)) {
                return true;
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to find the certificate in the custom key store", e);
        }
        Log.i(TAG, "Failed to verify hostname, asking user");
        try {
            Boolean res = askUser(cert, R.string.certificate_bad_hostname, ServerCertificateManager.buildCertAppliesToString(cert), hostname).get(30, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(res);
        } catch (java.util.concurrent.TimeoutException e) {
            Log.w(TAG, "User did not respond to hostname verification prompt in time");
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.e(TAG, "Interrupted while waiting for hostname verification prompt", e);
            return false;
        } catch (ExecutionException e) {
            Log.e(TAG, "Error while trying to show a dialog", e);
            return false;
        }
    }

    private class SSLCertWarning extends WarningHelper.Warning {

        private final X509Certificate mCertificate;
        private final SettableFuture<Boolean> mReturnValue;
        private final int mStringId;
        private final Object[] mStringArgs;
        private WeakReference<AlertDialog> mLastDialog;

        public SSLCertWarning(X509Certificate certificate, int stringId, Object[] stringArgs) {
            mCertificate = certificate;
            mStringId = stringId;
            mStringArgs = stringArgs;
            mReturnValue = new SettableFuture<>();
        }

        @Override
        protected void buildNotification(Context context, NotificationCompat.Builder notification, int notificationId) {
            super.buildNotification(context, notification, notificationId);
            notification.setContentText(context.getString(R.string.certificate_error, getServerName()));
            Intent notificationIntent = new Intent(context, MainActivity.class);
            notificationIntent.putExtra(MainActivity.ARG_SERVER_UUID, mServerUUID.toString());
            notification.setContentIntent(PendingIntent.getActivity(context, notificationId, notificationIntent, PendingIntent.FLAG_CANCEL_CURRENT | IRCService.getPendingIntentFlagsMutable()));
        }

        @Override
        public void showDialog(Activity activity) {
            dismissDialog(null);
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(activity.getString(R.string.certificate_error, getServerName()));
            LayoutInflater inflater = activity.getLayoutInflater();
            View view = inflater.inflate(R.layout.bad_certificate_layout, null, false);
            ((TextView) view.findViewById(R.id.error_certificate)).setText(ServerCertificateManager.buildCertOverviewString(mCertificate));
            ((TextView) view.findViewById(R.id.error_header)).setText(String.format(activity.getString(mStringId), mStringArgs));
            builder.setView(view);
            builder.setCancelable(false);
            builder.setPositiveButton(R.string.action_cancel, (DialogInterface dialog, int which) -> {
                if (!mReturnValue.isDone())
                    mReturnValue.set(false);
                dismiss();
            });
            builder.setNegativeButton(R.string.certificate_error_ignore, (DialogInterface dialog, int which) -> {
                if (mReturnValue.isDone())
                    return;
                boolean remember = (((CheckBox) view.findViewById(R.id.error_remember)).isChecked());
                addCertificateException(mCertificate, !remember);
                mReturnValue.set(true);
                dismiss();
            });
            builder.setOnDismissListener((DialogInterface di) -> {
                if (mLastDialog != null && mLastDialog.get() == di)
                    mLastDialog = null;
                if (!mReturnValue.isDone())
                    mReturnValue.set(false);
            });
            mLastDialog = new WeakReference<>(builder.show());
        }

        @Override
        public void dismissDialog(Activity activity) {
            if (mLastDialog != null) {
                AlertDialog dialog = mLastDialog.get();
                if (dialog != null)
                    dialog.dismiss();
                mLastDialog = null;
            }
        }
    }

    public static class UserRejectedCertificateException extends CertificateException {

        public UserRejectedCertificateException() {
            super("User rejected the certificate");
        }

    }

}
