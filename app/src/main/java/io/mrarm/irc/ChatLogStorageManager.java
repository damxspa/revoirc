package io.mrarm.irc;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.StatFs;
import android.os.storage.StorageManager;
import androidx.annotation.NonNull;

import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.mrarm.irc.config.AppSettings;
import io.mrarm.irc.config.ServerConfigData;
import io.mrarm.irc.config.ServerConfigManager;
import io.mrarm.irc.config.SettingChangeCallback;
import io.mrarm.irc.config.SettingsHelper;
import io.mrarm.irc.util.PoolSerialExecutor;
import io.mrarm.irc.util.StubMessageStorageApi;
import io.mrarm.chatlib.android.storage.SQLiteMessageStorageApi;
import io.mrarm.chatlib.message.WritableMessageStorageApi;

import java.util.concurrent.TimeUnit;

public class ChatLogStorageManager implements ServerConfigManager.ConnectionsListener, AutoCloseable {

    private static final int MIN_GLOBAL_MESSAGES_UPDATE = 1024;
    private static final int MIN_SERVER_MESSAGES_UPDATE = 128;

    private static final int GLOBAL_DELETION_CANDIDATES = 1024;
    private static final int CONNECTION_DELETION_CANDIDATES = 32;

    private static final ThreadLocal<SimpleDateFormat> sFileNameFormat = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("'messages-'yyyy-MM-dd'.db'", Locale.US);
        }
    };

    private static String formatFileName(Date date) {
        return sFileNameFormat.get().format(date);
    }

    private static String formatFileName(long time) {
        return sFileNameFormat.get().format(time);
    }

    private static Date parseFileName(String name) throws ParseException {
        return sFileNameFormat.get().parse(name);
    }

    private static volatile ChatLogStorageManager sInstance;

    public static ChatLogStorageManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ChatLogStorageManager.class) {
                if (sInstance == null) {
                    sInstance = new ChatLogStorageManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private final ServerConnectionManager mConnectionManager;
    private final ServerConfigManager mServerConfigManager;
    private volatile long mBlockSize = 0L;
    private long mLastBlockSizeRefresh = 0L;
    private static final long BLOCK_SIZE_REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000; // 24 hours
    private final Map<UUID, ServerManager> mServerManagers = new ConcurrentHashMap<>();
    private final AtomicInteger mGlobalMessageCounter = new AtomicInteger(0);
    private final TreeSet<DeletionCandidate> mGlobalDeletionCandidates = new TreeSet<>();
    private long mGlobalTotalSize = 0L;
    private long mGlobalLimit;
    private long mDefaultServerLimit;
    private final Executor mExecutor;
    private volatile boolean mDestroyed = false;

    private final BroadcastReceiver mStorageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && (Intent.ACTION_MEDIA_MOUNTED.equals(intent.getAction())
                    || Intent.ACTION_MEDIA_EJECT.equals(intent.getAction())
                    || Intent.ACTION_MEDIA_UNMOUNTED.equals(intent.getAction()))) {
                invalidateBlockSizeCache();
            }
        }
    };

    private final Context mContext;

    public ChatLogStorageManager(Context context) {
        mContext = context.getApplicationContext();
        mConnectionManager = ServerConnectionManager.getInstance(mContext);
        mServerConfigManager = ServerConfigManager.getInstance(mContext);

        SettingsHelper.registerCallbacks(this);
        onSettingChanged();

        mExecutor = new PoolSerialExecutor();

        mServerConfigManager.addListener(this);
        List<ServerConfigData> servers = mServerConfigManager.getServers();
        mExecutor.execute(() -> {
            for (ServerConfigData data : servers)
                mServerManagers.put(data.uuid, new ServerManager(data));
            performUpdate(null);
        });
        // Register for shutdown on app exit
        if (context instanceof IRCApplication) {
            ((IRCApplication) context).registerCloseable(this);
        }
        
        // Register storage change listeners
        registerStorageListeners(mContext);
    }

    private void registerStorageListeners(Context context) {
        // Register for media mount/unmount events
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_EJECT);
        filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        filter.addDataScheme("file");
        context.registerReceiver(mStorageReceiver, filter);
    }

    /**
     * Destroys this manager, unregistering callbacks and shutting down the executor.
     * Should be called when the application is terminating.
     */
    @Override
    public void close() {
        destroy();
    }

    public void destroy() {
        mDestroyed = true;
        SettingsHelper.unregisterCallbacks(this);
        mServerConfigManager.removeListener(this);
        if (mExecutor instanceof PoolSerialExecutor) {
            ((PoolSerialExecutor) mExecutor).shutdown();
            try {
                if (!((PoolSerialExecutor) mExecutor).awaitTermination(5, TimeUnit.SECONDS)) {
                    ((PoolSerialExecutor) mExecutor).shutdownNow();
                }
            } catch (InterruptedException e) {
                ((PoolSerialExecutor) mExecutor).shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        mServerManagers.clear();
        mGlobalDeletionCandidates.clear();
        
        // Unregister storage listeners
        try {
            mContext.unregisterReceiver(mStorageReceiver);
        } catch (Exception e) {
            // Ignore if not registered
        }
    }

    /**
     * @return true if this manager has been destroyed
     */
    public boolean isDestroyed() {
        return mDestroyed;
    }

    @SettingChangeCallback(keys = {
            AppSettings.PREF_STORAGE_LIMIT_GLOBAL,
            AppSettings.PREF_STORAGE_LIMIT_SERVER
    })
    private void onSettingChanged() {
        mGlobalLimit = AppSettings.getStorageLimitGlobal();
        mDefaultServerLimit = AppSettings.getStorageLimitServer();
    }

    public void requestUpdate(UUID serverUUID) {
        if (mDestroyed) return;
        mExecutor.execute(() -> performUpdate(serverUUID));
    }

    public void requestUpdate(UUID serverUUID, Runnable callback) {
        if (mDestroyed) return;
        mExecutor.execute(() -> {
            performUpdate(serverUUID);
            callback.run();
        });
    }

    /**
     * Deletes all chat logs for a server and provides a new storage API for the server.
     * This is used when the user wants to clear chat logs for a specific server.
     */
    public interface DeleteServerLogsCallback {
        void onNewStorageApi(WritableMessageStorageApi storageApi);
    }

    public void deleteServerLogs(UUID uuid, DeleteServerLogsCallback callback) {
        if (mDestroyed || uuid == null) return;
        mExecutor.execute(() -> {
            // Get the server's log directory
            File logDir = mServerConfigManager.getServerChatLogDir(uuid);
            
            // First, close any existing storage API for this server to release file locks
            ServerManager manager = mServerManagers.get(uuid);
            if (manager != null) {
                // The manager's storage will be closed when we remove it
                synchronized (mGlobalDeletionCandidates) {
                    manager.remove();
                }
            }
            
            // Delete all message database files in the directory
            if (logDir != null && logDir.exists()) {
                File[] files = logDir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (file.getName().startsWith("messages-")) {
                            if (file.getName().endsWith(".db")) {
                                SettingsHelper.deleteSQLiteDatabase(file);
                            } else if (file.exists()) {
                                file.delete();
                            }
                        }
                    }
                }
            }
            
            // Reload if server config exists
            ServerConfigData serverConfig = mServerConfigManager.findServer(uuid);
            if (serverConfig != null) {
                mServerManagers.put(uuid, new ServerManager(serverConfig));
            } else {
                mServerManagers.remove(uuid);
            }
            
            // Post callback to main thread to create newStorageApi (which instantiates a Handler) and execute callback
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                WritableMessageStorageApi newStorageApi = logDir != null ? new SQLiteMessageStorageApi(logDir) : null;
                if (callback != null) {
                    callback.onNewStorageApi(newStorageApi);
                }
            });
        });
    }

    private void performUpdate(UUID serverUUID) {
        Calendar calendar = Calendar.getInstance();
        int currentYear = calendar.get(Calendar.YEAR);
        int currentMonth = calendar.get(Calendar.MONTH);
        int currentDay = calendar.get(Calendar.DAY_OF_MONTH);
        if (serverUUID == null) {
            for (ServerManager manager : mServerManagers.values())
                manager.update(currentYear, currentMonth, currentDay);
        } else {
            ServerManager manager = mServerManagers.get(serverUUID);
            if (manager != null)
                manager.update(currentYear, currentMonth, currentDay);
        }
        synchronized (mGlobalDeletionCandidates) {
            if (mGlobalLimit != -1L && mGlobalTotalSize > mGlobalLimit)
                performGlobalDeletion(mGlobalTotalSize - mGlobalLimit);
        }
    }

    private void performGlobalDeletion(long size) {
        synchronized (mGlobalDeletionCandidates) {
            while (size > 0 && !mGlobalDeletionCandidates.isEmpty()) {
                // Get the oldest candidate (first in sorted order)
                DeletionCandidate candidate = mGlobalDeletionCandidates.first();
                File file = new File(candidate.server.mLogsDir, formatFileName(candidate.dateMs));
                
                // Skip deleting the active log file
                if (candidate.server.mCurrentLogFile != null && file.getAbsolutePath().equals(candidate.server.mCurrentLogFile.getAbsolutePath())) {
                    mGlobalDeletionCandidates.remove(candidate);
                    candidate.server.mDeletionCandidates.remove(candidate);
                    continue;
                }
                
                long actualFileSize = getFileSize(file);
                
                // Delete the file
                SettingsHelper.deleteSQLiteDatabase(file);
                
                // Update tracking using actual file size
                mGlobalTotalSize -= actualFileSize;
                if (mGlobalTotalSize < 0L) mGlobalTotalSize = 0L;
                candidate.server.mTotalSize -= actualFileSize;
                if (candidate.server.mTotalSize < 0L) candidate.server.mTotalSize = 0L;
                
                // Remove from both candidate sets
                mGlobalDeletionCandidates.remove(candidate);
                candidate.server.mDeletionCandidates.remove(candidate);
                
                size -= actualFileSize;
            }
            // If we deleted all candidates and still need to delete more, reload
            if (size > 0) {
                for (ServerManager manager : mServerManagers.values())
                    manager.reload();
            }
        }
    }

    public void onMessage(ServerConnectionInfo connection) {
        if (mDestroyed) return;
        if (mGlobalMessageCounter.incrementAndGet() >= MIN_GLOBAL_MESSAGES_UPDATE) {
            requestUpdate(null);
            for (ServerConnectionInfo info : mConnectionManager.getConnections())
                info.mChatLogStorageUpdateCounter.set(0);
            mGlobalMessageCounter.set(0);
            return;
        }
        if (connection.mChatLogStorageUpdateCounter.incrementAndGet() >= MIN_SERVER_MESSAGES_UPDATE) {
            requestUpdate(connection.getUUID());
            connection.mChatLogStorageUpdateCounter.set(0);
        }
    }

    private void addGlobalDeletionCandidate(DeletionCandidate candidate) {
        synchronized (mGlobalDeletionCandidates) {
            if (mGlobalDeletionCandidates.size() < GLOBAL_DELETION_CANDIDATES) {
                mGlobalDeletionCandidates.add(candidate);
            } else if (candidate.compareTo(mGlobalDeletionCandidates.last()) < 0) {
                mGlobalDeletionCandidates.add(candidate);
                mGlobalDeletionCandidates.remove(mGlobalDeletionCandidates.last());
            }
        }
    }

    private long getBlockSize() {
        long now = System.currentTimeMillis();
        if (mBlockSize > 0L && (now - mLastBlockSizeRefresh) < BLOCK_SIZE_REFRESH_INTERVAL_MS) {
            return mBlockSize;
        }
        File chatLogDir = mServerConfigManager.getChatLogDir();
        if (chatLogDir != null && chatLogDir.exists()) {
            try {
                StatFs statFs = new StatFs(chatLogDir.getAbsolutePath());
                long size = statFs.getBlockSizeLong();
                if (size > 0L) {
                    mBlockSize = size;
                    mLastBlockSizeRefresh = now;
                }
            } catch (Exception ignored) {
            }
        }
        return mBlockSize > 0L ? mBlockSize : 4096L;
    }

    private long getFileSize(File file) {
        long blockSize = getBlockSize();
        return (file.length() + blockSize - 1) / blockSize * blockSize;
    }

    /**
     * Invalidates the cached block size, forcing a refresh on next access.
     * Should be called if the storage path may have changed (e.g., adoptable storage).
     */
    public void invalidateBlockSizeCache() {
        mBlockSize = 0L;
        mLastBlockSizeRefresh = 0L;
    }

    @Override
    public void onConnectionAdded(ServerConfigData data) {
        mExecutor.execute(() -> {
            mServerManagers.put(data.uuid, new ServerManager(data));
        });
    }

    @Override
    public void onConnectionRemoved(ServerConfigData data) {
        mExecutor.execute(() -> {
            ServerManager manager = mServerManagers.get(data.uuid);
            if (manager != null) {
                manager.remove();
            }
            mServerManagers.remove(data.uuid);
        });
    }

    @Override
    public void onConnectionUpdated(ServerConfigData data) {
        requestUpdate(data.uuid);
    }

    public class ServerManager {

        private final ServerConfigData mServerConfig;
        private final File mLogsDir;
        private long mTotalSize = 0L;
        private final Calendar mCurrentLogTime;
        private File mCurrentLogFile;
        private long mCurrentLogSize = 0L;
        private final TreeSet<DeletionCandidate> mDeletionCandidates = new TreeSet<>();

        public ServerManager(ServerConfigData config) {
            mServerConfig = config;
            mCurrentLogTime = Calendar.getInstance();
            mLogsDir = mServerConfigManager.getServerChatLogDir(config.uuid);
            reload();
        }

        private void reload() {
            remove();
            File[] files = mLogsDir.listFiles();
            if (files == null)
                return;
            synchronized (mGlobalDeletionCandidates) {
                mTotalSize = 0L;
                int currentYear = mCurrentLogTime.get(Calendar.YEAR);
                int currentMonth = mCurrentLogTime.get(Calendar.MONTH);
                int currentDay = mCurrentLogTime.get(Calendar.DAY_OF_MONTH);
                Calendar calendar = Calendar.getInstance();
                for (File file : files) {
                    long fileSize = getFileSize(file);
                    mTotalSize += fileSize;
                    Date date;
                    try {
                        date = parseFileName(file.getName());
                    } catch (ParseException ignored) {
                        continue;
                    }
                    if (date == null)
                        continue;
                    calendar.setTime(date);
                    if (calendar.get(Calendar.YEAR) == currentYear &&
                            calendar.get(Calendar.MONTH) == currentMonth &&
                            calendar.get(Calendar.DAY_OF_MONTH) == currentDay) {
                        mCurrentLogFile = file;
                        mCurrentLogSize = fileSize;
                        continue;
                    }
                    DeletionCandidate candidate = new DeletionCandidate(this, fileSize, date.getTime());
                    addDeletionCandidate(candidate);
                    addGlobalDeletionCandidate(candidate);
                }
                mGlobalTotalSize += mTotalSize;
            }
        }

        public void remove() {
            synchronized (mGlobalDeletionCandidates) {
                mGlobalTotalSize -= mTotalSize;
                // Remove this server's candidates from global set
                for (Iterator<DeletionCandidate> iterator = mGlobalDeletionCandidates.iterator(); iterator.hasNext(); ) {
                    DeletionCandidate candidate = iterator.next();
                    if (candidate.server == this)
                        iterator.remove();
                }
                mDeletionCandidates.clear();
                mTotalSize = 0L;
                mCurrentLogFile = null;
                mCurrentLogSize = 0L;
            }
        }

        public void update(int currentYear, int currentMonth, int currentDay) {
            synchronized (mGlobalDeletionCandidates) {
                mTotalSize -= mCurrentLogSize;
                mGlobalTotalSize -= mCurrentLogSize;
                mCurrentLogSize = mCurrentLogFile == null ? 0L : getFileSize(mCurrentLogFile);
                mTotalSize += mCurrentLogSize;
                mGlobalTotalSize += mCurrentLogSize;

                long blockSize = getBlockSize();
                while (currentYear > mCurrentLogTime.get(Calendar.YEAR) || (currentYear == mCurrentLogTime.get(Calendar.YEAR) &&
                        (currentMonth > mCurrentLogTime.get(Calendar.MONTH) || (currentMonth == mCurrentLogTime.get(Calendar.MONTH) &&
                                currentDay > mCurrentLogTime.get(Calendar.DAY_OF_MONTH))))) {
                    if (mCurrentLogFile != null && mCurrentLogFile.exists()) {
                        DeletionCandidate candidate = new DeletionCandidate(this, mCurrentLogSize,
                                mCurrentLogTime.getTimeInMillis());
                        addDeletionCandidate(candidate);
                        addGlobalDeletionCandidate(candidate);
                    }

                    mCurrentLogTime.add(Calendar.DAY_OF_MONTH, 1);
                    mCurrentLogFile = new File(mLogsDir, formatFileName(mCurrentLogTime.getTime()));
                    mCurrentLogSize = (mCurrentLogFile.length() + blockSize - 1) / blockSize * blockSize;
                    mTotalSize += mCurrentLogSize;
                    mGlobalTotalSize += mCurrentLogSize;
                }

                long limit = mServerConfig.storageLimit != 0L ? mServerConfig.storageLimit : mDefaultServerLimit;
                if (limit != -1L && mTotalSize >= limit)
                    performDeletion(mTotalSize - limit);
            }
        }

        private void performDeletion(long size) {
            synchronized (mGlobalDeletionCandidates) {
                while (size > 0 && !mDeletionCandidates.isEmpty()) {
                    // Get the oldest candidate (first in sorted order)
                    DeletionCandidate candidate = mDeletionCandidates.first();
                    File file = new File(candidate.server.mLogsDir, formatFileName(candidate.dateMs));

                    // Skip deleting the active log file
                    if (candidate.server.mCurrentLogFile != null && file.getAbsolutePath().equals(candidate.server.mCurrentLogFile.getAbsolutePath())) {
                        mDeletionCandidates.remove(candidate);
                        mGlobalDeletionCandidates.remove(candidate);
                        continue;
                    }

                    long actualFileSize = getFileSize(file);
                    
                    // Delete the file
                    SettingsHelper.deleteSQLiteDatabase(file);
                    
                    // Update tracking using actual file size
                    mGlobalTotalSize -= actualFileSize;
                    if (mGlobalTotalSize < 0L) mGlobalTotalSize = 0L;
                    mTotalSize -= actualFileSize;
                    if (mTotalSize < 0L) mTotalSize = 0L;
                    
                    // Remove from both candidate sets
                    mDeletionCandidates.remove(candidate);
                    mGlobalDeletionCandidates.remove(candidate);
                    
                    size -= actualFileSize;
                }
                // If we deleted all candidates and still need to delete more, reload
                if (size > 0) {
                    reload();
                }
            }
        }

        private void addDeletionCandidate(DeletionCandidate candidate) {
            if (mDeletionCandidates.size() < CONNECTION_DELETION_CANDIDATES) {
                mDeletionCandidates.add(candidate);
            } else if (candidate.compareTo(mDeletionCandidates.last()) < 0) {
                mDeletionCandidates.add(candidate);
                mDeletionCandidates.remove(mDeletionCandidates.last());
            }
        }

    }


    private static class DeletionCandidate implements Comparable<DeletionCandidate> {

        private static final AtomicLong sIdGenerator = new AtomicLong(0);

        private final long id = sIdGenerator.getAndIncrement();
        private ServerManager server;
        private long size;
        private long dateMs;

        public DeletionCandidate(ServerManager server, long size, long dateMs) {
            this.server = server;
            this.size = size;
            this.dateMs = dateMs;
        }

        @Override
        public int compareTo(@NonNull DeletionCandidate o) {
            if (this == o)
                return 0;
            if (dateMs != o.dateMs)
                return Long.compare(dateMs, o.dateMs);
            if (size != o.size)
                return Long.compare(size, o.size);
            if (server != o.server && server != null && o.server != null && server.mServerConfig != null && o.server.mServerConfig != null) {
                int res = server.mServerConfig.uuid.compareTo(o.server.mServerConfig.uuid);
                if (res != 0)
                    return res;
            }
            return Long.compare(this.id, o.id);
        }

    }

}