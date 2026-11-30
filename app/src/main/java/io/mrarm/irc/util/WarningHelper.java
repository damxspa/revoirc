package io.mrarm.irc.util;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import androidx.core.app.NotificationCompat;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Iterator;

import io.mrarm.irc.R;

public class WarningHelper {

    public static final int WARNING_NOTIFICATION_ID_RANGE_START = 200;
    public static final int WARNING_NOTIFICATION_ID_RANGE_END = 300;

    private static final String NOTIFICATION_CHANNEL_NAME = "warning";

    private static boolean sNotificationChannelCreated = false;

    private static int sNextNotificationId = WARNING_NOTIFICATION_ID_RANGE_START;

    public static int getNotificationId() {
        int ret = sNextNotificationId++;
        if (ret >= WARNING_NOTIFICATION_ID_RANGE_END) {
            sNextNotificationId = WARNING_NOTIFICATION_ID_RANGE_START;
            ret = sNextNotificationId++;
        }
        return ret;
    }

    private static Context mAppContext;
    private static WeakReference<Activity> mActivityRef = new WeakReference<>(null);

    // Use WeakReference for warnings to allow GC when dismissed
    private static final List<WeakReference<Warning>> mWarnings = new ArrayList<>();

    public static void setAppContext(Context context) {
        mAppContext = context;
    }

    public static void setActivity(Activity activity) {
        Activity oldActivity = mActivityRef.get();
        mActivityRef = new WeakReference<>(activity);
        // Clean up dismissed warnings first
        cleanupDismissedWarnings();
        synchronized (mWarnings) {
            Iterator<WeakReference<Warning>> iterator = mWarnings.iterator();
            while (iterator.hasNext()) {
                WeakReference<Warning> ref = iterator.next();
                Warning warning = ref.get();
                if (warning == null) {
                    // Warning was GC'd, remove the reference
                    iterator.remove();
                    continue;
                }
                synchronized (warning) {
                    if (warning.mDismissed) {
                        // Already dismissed, will be cleaned up
                        continue;
                    }
                }
                if (activity != null) {
                    warning.showDialog(activity);
                    warning.dismissNotification(mAppContext);
                } else {
                    warning.showNotification(mAppContext);
                    if (oldActivity != null)
                        warning.dismissDialog(oldActivity);
                }
            }
        }
    }

    public static Activity getActivity() {
        return mActivityRef.get();
    }

    public static void showWarning(Warning warning) {
        synchronized (mWarnings) {
            synchronized (warning) {
                if (warning.mDismissed)
                    return;
            }
            // Clean up dismissed warnings periodically
            cleanupDismissedWarnings();
            mWarnings.add(new WeakReference<>(warning));
            Activity activity = mActivityRef.get();
            if (activity != null) {
                activity.runOnUiThread(() -> {
                    Activity currentActivity = mActivityRef.get();
                    if (currentActivity != null)
                        warning.showDialog(currentActivity);
                });
            } else {
                warning.showNotification(mAppContext);
            }
        }
    }

    private static void cleanupDismissedWarnings() {
        synchronized (mWarnings) {
            Iterator<WeakReference<Warning>> iterator = mWarnings.iterator();
            while (iterator.hasNext()) {
                WeakReference<Warning> ref = iterator.next();
                Warning warning = ref.get();
                if (warning == null) {
                    // Warning was GC'd, remove the reference
                    iterator.remove();
                } else {
                    synchronized (warning) {
                        if (warning.mDismissed) {
                            iterator.remove();
                        }
                    }
                }
            }
        }
    }

    public static String getNotificationChannel(Context context) {
        if (!sNotificationChannelCreated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager notificationManager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel channel = new NotificationChannel(NOTIFICATION_CHANNEL_NAME,
                    context.getString(R.string.notification_channel_warning),
                    NotificationManager.IMPORTANCE_HIGH);
            channel.setGroup(
                    io.mrarm.irc.NotificationManager.getSystemNotificationChannelGroup(context));
            notificationManager.createNotificationChannel(channel);
            sNotificationChannelCreated = true;
        }
        return NOTIFICATION_CHANNEL_NAME;
    }

    public static class Warning {

        private boolean mDismissed = false;
        private int mNotificationId = -1;

        public Warning() {
            //
        }

        public void dismiss() {
            synchronized (this) {
                mDismissed = true;
            }
            // Warning will be cleaned up by cleanupDismissedWarnings()
        }

        public void showNotification(Context context) {
            Context ctx = mAppContext != null ? mAppContext : context;
            if (ctx == null)
                return;
            NotificationCompat.Builder notification = new NotificationCompat.Builder(ctx,
                    getNotificationChannel(context));
            if (mNotificationId == -1)
                mNotificationId = getNotificationId();
            buildNotification(context, notification, mNotificationId);
            NotificationManager notificationManager = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (notificationManager != null)
                notificationManager.notify(mNotificationId, notification.build());
        }

        protected void buildNotification(Context context, NotificationCompat.Builder notification,
                                         int notificationId) {
            notification.setSmallIcon(R.drawable.ic_warning);
            notification.setPriority(NotificationCompat.PRIORITY_HIGH);
            notification.setContentTitle(context.getString(R.string.notification_action_required));
        }

        public void dismissNotification(Context context) {
            int id = mNotificationId;
            if (id == -1)
                return;
            mNotificationId = -1;
            NotificationManager notificationManager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            notificationManager.cancel(id);
        }

        public void showDialog(Activity activity) {
        }

        public void dismissDialog(Activity activity) {
        }

    }


}