package io.mrarm.irc;

import android.app.NotificationChannel;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleOwner;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.mrarm.chatlib.ChatApi;
import io.mrarm.chatlib.irc.ServerConnectionApi;
import io.mrarm.chatlib.irc.ServerConnectionData;
import io.mrarm.chatlib.dto.MessageId;
import io.mrarm.chatlib.dto.MessageInfo;
import io.mrarm.chatlib.message.MessageListener;
import io.mrarm.irc.job.ServerPingScheduler;
import io.mrarm.irc.util.WarningHelper;

public class IRCService extends Service implements ServerConnectionManager.ConnectionsListener {

    private static final String TAG = "IRCService";

    public static final int IDLE_NOTIFICATION_ID = 100;
    public static final int EXIT_ACTION_ID = 102; // 101 is taken by chat summary
    public static final String ACTION_START_FOREGROUND = "start_foreground";

    private static final String IDLE_NOTIFICATION_CHANNEL = "IdleNotification";

    private final ConnectivityChangeReceiver mConnectivityReceiver = new ConnectivityChangeReceiver();

    private boolean mCreatedChannel = false;
    private boolean mIsForeground = false;
    private String mLastNotificationContent = "";

    private PowerManager.WakeLock mWakeLock;
    private long mWakeLockAcquiredTime = 0;
    private static final long WAKELOCK_MAX_HOLD_MS = 30 * 60 * 1000; // 30 minutes max
    private Handler mWakeLockHandler;
    private Runnable mWakeLockTimeoutRunnable;

    private ConnectivityManager.NetworkCallback mNetworkCallback;

    private final Map<ServerConnectionInfo, MessageListener> messageListeners = new ConcurrentHashMap<>();
    private final Map<ServerConnectionInfo, ServerConnectionInfo.StorageChangeListener> storageChangeListeners = new ConcurrentHashMap<>();
    private final DefaultLifecycleObserver mLifecycleObserver = new DefaultLifecycleObserver() {
        @Override
        public void onDestroy(LifecycleOwner owner) {
            // Process terminating - release wake lock
            releaseWakeLock();
        }
    };

    public static void start(Context context) {
        Intent intent = new Intent(context, IRCService.class);
        intent.setAction(ACTION_START_FOREGROUND);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            context.startForegroundService(intent);
        else
            context.startService(intent);
    }
    public static void stop(Context context) {
        context.stopService(new Intent(context, IRCService.class));
    }

    /** Returns PendingIntent flags compatible with the current API level. */
    public static int getPendingIntentFlags(boolean mutable) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return mutable ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return PendingIntent.FLAG_IMMUTABLE;
        }
        return 0;
    }

    public static int getPendingIntentFlagsMutable() {
        return getPendingIntentFlags(false);
    }

    public static void createNotificationChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        android.app.NotificationManager mgr = (android.app.NotificationManager)
                ctx.getSystemService(NOTIFICATION_SERVICE);
        if (mgr.getNotificationChannel(IDLE_NOTIFICATION_CHANNEL) != null) {
            return; // Channel already exists
        }
        NotificationChannel channel = new NotificationChannel(IDLE_NOTIFICATION_CHANNEL,
                ctx.getString(R.string.notification_channel_idle),
                android.app.NotificationManager.IMPORTANCE_MIN);
        channel.setGroup(NotificationManager.getSystemNotificationChannelGroup(ctx));
        channel.setShowBadge(false);
        mgr.createNotificationChannel(channel);
    }

    private static volatile IRCService sInstance;

    public static synchronized IRCService getInstance() {
        return sInstance;
    }

    public static void onStorageApiChanged(ServerConnectionInfo connection) {
        IRCService instance = getInstance();
        if (instance != null && connection != null && connection.isConnected()) {
            try {
                ChatApi api = connection.getApiInstance();
                if (api != null && api instanceof ServerConnectionApi) {
                    ServerConnectionData connectionData = ((ServerConnectionApi) api).getServerConnectionData();
                    if (connectionData.getMessageStorageApi() != null) {
                        instance.onConnectionAdded(connection);
                    }
                }
            } catch (Exception e) {
                Log.e("IRCService", "Error in onStorageApiChanged", e);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();

        // Initialize WakeLock timeout handler
        initWakeLockHandler();

        sInstance = this;

        updateWakeLock();

        // Register lifecycle observer to release wake lock when process terminates
        ProcessLifecycleOwner.get().getLifecycle().addObserver(mLifecycleObserver);

        WarningHelper.setAppContext(getApplicationContext());

        ChatLogStorageManager.getInstance(getApplicationContext());

        for (ServerConnectionInfo connection : ServerConnectionManager.getInstance(this).getConnections())
            onConnectionAdded(connection);
        ServerConnectionManager.getInstance(this).addListener(this);

        registerNetworkCallback();

        ServerPingScheduler.getInstance(this).startIfEnabled();
    }

    private synchronized void initWakeLockHandler() {
        mWakeLockHandler = new Handler(Looper.getMainLooper());
        mWakeLockTimeoutRunnable = new Runnable() {
            @Override
            public void run() {
                // 30-minute timeout - release wake lock if still held
                if (mWakeLock != null && mWakeLock.isHeld()) {
                    Log.i(TAG, "WakeLock auto-release timeout reached (30 min)");
                    releaseWakeLock();
                }
            }
        };
    }

    private synchronized void releaseWakeLockTimeout() {
        if (mWakeLockHandler != null && mWakeLockTimeoutRunnable != null) {
            mWakeLockHandler.removeCallbacks(mWakeLockTimeoutRunnable);
        }
    }

    private void registerNetworkCallback() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    Log.i(TAG, "NetworkCallback: onAvailable");
                    checkAndNotifyConnectivity(cm, network);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                    Log.i(TAG, "NetworkCallback: onCapabilitiesChanged");
                    boolean hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        hasInternet = hasInternet && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    }
                    ServerConnectionManager.getInstance(IRCService.this).notifyConnectivityChanged(hasInternet);
                    ServerPingScheduler.getInstance(IRCService.this).onSettingChanged();
                }

                @Override
                public void onLost(Network network) {
                    Log.i(TAG, "NetworkCallback: onLost");
                    ServerConnectionManager.getInstance(IRCService.this).notifyConnectivityChanged(false);
                    ServerPingScheduler.getInstance(IRCService.this).onSettingChanged();
                }
            };
            cm.registerDefaultNetworkCallback(mNetworkCallback);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    Log.i(TAG, "NetworkCallback: onAvailable");
                    checkAndNotifyConnectivity(cm, network);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                    Log.i(TAG, "NetworkCallback: onCapabilitiesChanged");
                    boolean hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        hasInternet = hasInternet && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    }
                    ServerConnectionManager.getInstance(IRCService.this).notifyConnectivityChanged(hasInternet);
                    ServerPingScheduler.getInstance(IRCService.this).onSettingChanged();
                }

                @Override
                public void onLost(Network network) {
                    Log.i(TAG, "NetworkCallback: onLost");
                    ServerConnectionManager.getInstance(IRCService.this).notifyConnectivityChanged(false);
                    ServerPingScheduler.getInstance(IRCService.this).onSettingChanged();
                }
            };
            cm.registerNetworkCallback(request, mNetworkCallback);
        } else {
            IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mConnectivityReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mConnectivityReceiver, filter);
            }
        }
    }

    private void checkAndNotifyConnectivity(ConnectivityManager cm, Network network) {
        boolean hasInternet = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            hasInternet = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        }
        ServerConnectionManager.getInstance(IRCService.this).notifyConnectivityChanged(hasInternet);
        ServerPingScheduler.getInstance(IRCService.this).onSettingChanged();
    }

    private void unregisterNetworkCallback() {
        if (mNetworkCallback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(mNetworkCallback);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to unregister NetworkCallback", e);
                }
            }
            mNetworkCallback = null;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            try {
                unregisterReceiver(mConnectivityReceiver);
            } catch (Exception ignored) {}
        }
    }

    private synchronized void updateWakeLock() {
        boolean hasConnections = false;
        if (ServerConnectionManager.hasInstance()) {
            for (ServerConnectionInfo conn : ServerConnectionManager.getInstance(this).getConnections()) {
                if (conn.isConnected() || conn.isConnecting() || !conn.hasUserDisconnectRequest()) {
                    hasConnections = true;
                    break;
                }
            }
        }
        if (hasConnections) {
            acquireWakeLock();
            // Ensure timeout is scheduled
            if (mWakeLockHandler != null && mWakeLockTimeoutRunnable != null) {
                mWakeLockHandler.postDelayed(mWakeLockTimeoutRunnable, WAKELOCK_MAX_HOLD_MS);
            }
        } else {
            releaseWakeLock();
        }
    }

    private synchronized void acquireWakeLock() {
        if (mWakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "revolution-irc:IRCServiceWakeLock");
            }
        }
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            try {
                mWakeLock.acquire();
                mWakeLockAcquiredTime = System.currentTimeMillis();
                Log.i(TAG, "WakeLock acquired for IRCService");
                // Schedule auto-release after 30 minutes
                if (mWakeLockHandler != null && mWakeLockTimeoutRunnable != null) {
                    mWakeLockHandler.postDelayed(mWakeLockTimeoutRunnable, WAKELOCK_MAX_HOLD_MS);
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to acquire wake lock", e);
            }
        }
    }

    private synchronized void releaseWakeLock() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            try {
                mWakeLock.release();
                mWakeLockAcquiredTime = 0;
                Log.i(TAG, "WakeLock released for IRCService");
            } catch (Exception e) {
                Log.e(TAG, "Failed to release wake lock", e);
            }
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();

        releaseWakeLockTimeout();

        sInstance = null;

        // Unregister lifecycle observer
        ProcessLifecycleOwner.get().getLifecycle().removeObserver(mLifecycleObserver);

        releaseWakeLock();
        mWakeLock = null;

        if (ServerConnectionManager.hasInstance()) {
            for (ServerConnectionInfo connection : ServerConnectionManager.getInstance(this)
                    .getConnections())
                onConnectionRemoved(connection);
            ServerConnectionManager.getInstance(this).removeListener(this);
        }

        unregisterNetworkCallback();

        ServerPingScheduler.getInstance(this).stop();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // App removed from recents - release wake lock
        releaseWakeLockTimeout();
        releaseWakeLock();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !mCreatedChannel) {
            createNotificationChannel(this);
            mCreatedChannel = true;
        }
        if (action == null || ACTION_START_FOREGROUND.equals(action)) {
            StringBuilder b = new StringBuilder();
            int connectedCount = 0;
            int connectingCount = 0;
            int disconnectedCount = 0;
            for (ServerConnectionInfo connectionInfo :
                    ServerConnectionManager.getInstance(this).getConnections()) {
                if (connectionInfo.isConnected())
                    connectedCount++;
                else if (connectionInfo.isConnecting())
                    connectingCount++;
                else
                    disconnectedCount++;
            }
            b.append(getResources().getQuantityString(R.plurals.service_status_connected, connectedCount, connectedCount));
            if (connectingCount > 0) {
                b.append(getResources().getString(R.string.text_comma));
                b.append(getResources().getQuantityString(R.plurals.service_status_connecting, connectingCount, connectingCount));
            }
            if (disconnectedCount > 0) {
                b.append(getResources().getString(R.string.text_comma));
                b.append(getResources().getQuantityString(R.plurals.service_status_disconnected, disconnectedCount, disconnectedCount));
            }
            
            String notificationContent = b.toString();
            
            // Only update notification if content actually changed
            if (!mIsForeground || !notificationContent.equals(mLastNotificationContent)) {
                Intent mainIntent = MainActivity.getLaunchIntent(this, null, null);
                PendingIntent exitIntent = PendingIntent.getBroadcast(this, EXIT_ACTION_ID,
                        ExitActionReceiver.getIntent(this),
                        PendingIntent.FLAG_CANCEL_CURRENT | getPendingIntentFlagsMutable());
                NotificationCompat.Builder notification = new NotificationCompat.Builder(this, IDLE_NOTIFICATION_CHANNEL)
                        .setContentTitle(getString(R.string.service_title))
                        .setContentText(notificationContent)
                        .setPriority(NotificationCompat.PRIORITY_MIN)
                        .setOnlyAlertOnce(true)
                        .setContentIntent(PendingIntent.getActivity(this, IDLE_NOTIFICATION_ID, mainIntent, PendingIntent.FLAG_CANCEL_CURRENT | getPendingIntentFlagsMutable()))
                        .addAction(R.drawable.ic_close, getString(R.string.action_exit), exitIntent)
                        .setSmallIcon(R.drawable.ic_server_connected);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(IDLE_NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
                } else {
                    startForeground(IDLE_NOTIFICATION_ID, notification.build());
                }
                mIsForeground = true;
                mLastNotificationContent = notificationContent;
            }
        }
        return START_STICKY;
    }

    private void onMessage(ServerConnectionInfo connection, String channel, MessageInfo info,
                           MessageId messageId) {
        NotificationManager.getInstance().processMessage(this, connection, channel, info, messageId);
        ChatLogStorageManager.getInstance(this).onMessage(connection);
        if (channel != null) {
            connection.addChannelIfAbsent(channel);
        }
    }



    @Override
    public void onConnectionAdded(ServerConnectionInfo connection) {
        if (connection == null) return;
        onConnectionRemoved(connection);
        ServerConnectionInfo.StorageChangeListener storageListener = (conn) -> onStorageApiChanged(conn);
        storageChangeListeners.put(connection, storageListener);
        // Update wake lock status based on connections
        updateWakeLock();
        connection.addStorageChangeListener(storageListener);
        if (connection.getApiInstance() == null || connection.getApiInstance().getMessageStorageApi() == null) {
            return;
        }
        MessageListener listener = (channel, info, id) -> onMessage(connection, channel, info, id);
        messageListeners.put(connection, listener);
        connection.getApiInstance().getMessageStorageApi().subscribeChannelMessages(null, listener, null, null);
        // Trigger notification update
        updateNotification();
    }
    
    /**
     * Updates the foreground notification with current connection status.
     * Only updates if content has actually changed.
     */
    private void updateNotification() {
        StringBuilder b = new StringBuilder();
        int connectedCount = 0;
        int connectingCount = 0;
        int disconnectedCount = 0;
        for (ServerConnectionInfo connectionInfo :
                ServerConnectionManager.getInstance(this).getConnections()) {
            if (connectionInfo.isConnected())
                connectedCount++;
            else if (connectionInfo.isConnecting())
                connectingCount++;
            else
                disconnectedCount++;
        }
        b.append(getResources().getQuantityString(R.plurals.service_status_connected, connectedCount, connectedCount));
        if (connectingCount > 0) {
            b.append(getResources().getString(R.string.text_comma));
            b.append(getResources().getQuantityString(R.plurals.service_status_connecting, connectingCount, connectingCount));
        }
        if (disconnectedCount > 0) {
            b.append(getResources().getString(R.string.text_comma));
            b.append(getResources().getQuantityString(R.plurals.service_status_disconnected, disconnectedCount, disconnectedCount));
        }
        
        String notificationContent = b.toString();
        
        // Only update notification if content actually changed
        if (!mIsForeground || !notificationContent.equals(mLastNotificationContent)) {
            Intent mainIntent = MainActivity.getLaunchIntent(this, null, null);
            PendingIntent exitIntent = PendingIntent.getBroadcast(this, EXIT_ACTION_ID,
                    ExitActionReceiver.getIntent(this),
                    PendingIntent.FLAG_CANCEL_CURRENT | getPendingIntentFlagsMutable());
            NotificationCompat.Builder notification = new NotificationCompat.Builder(this, IDLE_NOTIFICATION_CHANNEL)
                    .setContentTitle(getString(R.string.service_title))
                    .setContentText(notificationContent)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(PendingIntent.getActivity(this, IDLE_NOTIFICATION_ID, mainIntent, PendingIntent.FLAG_CANCEL_CURRENT | getPendingIntentFlagsMutable()))
                    .addAction(R.drawable.ic_close, getString(R.string.action_exit), exitIntent)
                    .setSmallIcon(R.drawable.ic_server_connected);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(IDLE_NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
            } else {
                startForeground(IDLE_NOTIFICATION_ID, notification.build());
            }
            mIsForeground = true;
            mLastNotificationContent = notificationContent;
        }
    }

    @Override
    public void onConnectionRemoved(ServerConnectionInfo connection) {
        if (connection == null) return;
        ServerConnectionInfo.StorageChangeListener storageListener = storageChangeListeners.remove(connection);
        if (storageListener != null) {
            connection.removeStorageChangeListener(storageListener);
        }
        MessageListener listener = messageListeners.remove(connection);
        if (listener != null && connection.getApiInstance() != null && connection.getApiInstance().getMessageStorageApi() != null) {
            connection.getApiInstance().getMessageStorageApi().unsubscribeChannelMessages(null, listener, null, null);
        }
        // Trigger notification update
        updateNotification();
        // Update wake lock status based on connections
        updateWakeLock();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static class BootReceiver extends BroadcastReceiver {

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()))
                return;
            Log.i("IRCService", "Device booted");
            IRCService.start(context);
        }

    }

    public static class ExitActionReceiver extends BroadcastReceiver {

        public static final String ACTION_EXIT = "io.mrarm.irc.ACTION_EXIT";

        public static Intent getIntent(Context context) {
            return new Intent(context, ExitActionReceiver.class).setAction(ACTION_EXIT);
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_EXIT.equals(intent.getAction()))
                return;
            ((IRCApplication) context.getApplicationContext()).requestExit();
        }

    }

    public static class ConnectivityChangeReceiver extends BroadcastReceiver {

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ConnectivityManager.CONNECTIVITY_ACTION.equals(intent.getAction()))
                return;
            Log.i(TAG, "Connectivity changed");
            ServerConnectionManager.getInstance(context).notifyConnectivityChanged(!intent
                    .getBooleanExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, Boolean.FALSE));
            ServerPingScheduler.getInstance(context).onSettingChanged();
        }

    }

}
