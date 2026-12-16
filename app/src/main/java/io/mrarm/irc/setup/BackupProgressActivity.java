package io.mrarm.irc.setup;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.webkit.MimeTypeMap;

import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.exception.ZipExceptionConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

import io.mrarm.irc.config.BackupManager;
import io.mrarm.irc.R;
import io.mrarm.irc.util.PoolSerialExecutor;

public class BackupProgressActivity extends SetupProgressActivity {

    private static final int BACKUP_FILE_REQUEST_CODE = 1000;
    private static final int BACKUP_PASSWORD_REQUEST_CODE = 1001;

    public static final String ARG_USER_PASSWORD = "password";
    public static final String ARG_RESTORE_MODE = "restore_mode";

    private boolean mRestoreMode = false;
    private File mBackupFile;
    private final ExecutorService mExecutor = new PoolSerialExecutor();

    private final androidx.activity.result.ActivityResultLauncher<Intent> mBackupFileLauncher =
            registerForActivityResult(
                    new androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        Intent data = result.getData();
                        if (data != null && data.getData() != null) {
                            try {
                                Uri uri = data.getData();
                                if (mRestoreMode) {
                                    ParcelFileDescriptor desc = getContentResolver().openFileDescriptor(uri, "r");
                                    mBackupFile = new File(getCacheDir(), "temp-backup.zip");
                                    if (mBackupFile.exists() && !mBackupFile.delete())
                                        android.util.Log.w("BackupProgressActivity", "Failed to delete old temp-backup.zip");
                                    mBackupFile.deleteOnExit();
                                    FileInputStream fis = new FileInputStream(desc.getFileDescriptor());
                                    FileOutputStream fos = new FileOutputStream(mBackupFile);
                                    mExecutor.execute(new CopyFileTask(this, new CopyRequest(fis, fos, desc)));
                                } else {
                                    ParcelFileDescriptor desc = getContentResolver().openFileDescriptor(uri, "w");
                                    FileOutputStream fos = new FileOutputStream(desc.getFileDescriptor());
                                    FileInputStream fis = new FileInputStream(mBackupFile);
                                    mExecutor.execute(new CopyFileTask(this, new CopyRequest(fis, fos, desc)));
                                }
                            } catch (IOException e) {
                                android.util.Log.e("BackupProgressActivity", "Failed to process backup file result", e);
                                setDone(R.string.error_generic);
                            }
                        } else {
                            cancel();
                        }
                    });

    private final androidx.activity.result.ActivityResultLauncher<Intent> mBackupPasswordLauncher =
            registerForActivityResult(
                    new androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() == BackupPasswordActivity.RESULT_CODE_PASSWORD && result.getData() != null) {
                            startRestoreTask(result.getData().getStringExtra(BackupPasswordActivity.RET_PASSWORD));
                        } else {
                            cancel();
                        }
                    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (getIntent().getBooleanExtra(ARG_RESTORE_MODE, false)) {
            mRestoreMode = true;
            setTitle(R.string.title_activity_backup_progress_restore);
            askOpenBackup();
        } else {
            BackupRequest request = new BackupRequest();
            request.password = getIntent().getStringExtra(ARG_USER_PASSWORD);
            acquireExitLock();
            mExecutor.execute(new BackupTask(this, request));
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseExitLock();
        mExecutor.shutdown();
    }

    public void setDone(int resId) {
        releaseExitLock();
        Intent intent = new Intent(BackupProgressActivity.this, BackupCompleteActivity.class);
        intent.putExtra(BackupCompleteActivity.ARG_DESC_TEXT, resId);
        if (mRestoreMode)
            intent.putExtra(BackupCompleteActivity.ARG_RESTORE_MODE, true);
        startNextActivity(intent);
    }

    public void askOpenBackup() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(MimeTypeMap.getSingleton().getMimeTypeFromExtension("zip"));
        mBackupFileLauncher.launch(intent);
        setSlideAnimation(false);
    }

    public void onBackupDone(File file) {
        if (file == null) {
            setDone(R.string.error_generic);
            return;
        }
        mBackupFile = file;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(MimeTypeMap.getSingleton().getMimeTypeFromExtension("zip"));
        String date = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
        intent.putExtra(Intent.EXTRA_TITLE, "irc-client-backup-" + date + ".zip");
        mBackupFileLauncher.launch(intent);
        setSlideAnimation(false);
    }

    public void onRestoreDone(Integer result) {
        if (result == RestoreTask.RESULT_OK) {
            setDone(R.string.backup_restored);
        } else if (result == RestoreTask.RESULT_ERROR) {
            setDone(R.string.error_generic);
        } else if (result == RestoreTask.RESULT_INVALID_PASSWORD) {
            Intent intent = new Intent(BackupProgressActivity.this, BackupPasswordActivity.class);
            intent.putExtra(BackupPasswordActivity.ARG_RESTORE_MODE, true);
            intent.putExtra(BackupPasswordActivity.ARG_WAS_INVALID, true);
            mBackupPasswordLauncher.launch(intent);
        }
    }

    public void onBackupCopyDone(boolean success) {
        if (success) {
            if (mRestoreMode) {
                if (!BackupManager.verifyBackupDetailed(this, mBackupFile).isValid) {
                    if (!mBackupFile.delete())
                        android.util.Log.w("BackupProgressActivity", "Failed to delete invalid backup file");
                    setDone(R.string.backup_restore_invalid);
                } else if (BackupManager.isBackupPasswordProtected(mBackupFile)) {
                    Intent intent = new Intent(BackupProgressActivity.this, BackupPasswordActivity.class);
                    intent.putExtra(BackupPasswordActivity.ARG_RESTORE_MODE, true);
                    mBackupPasswordLauncher.launch(intent);
                } else {
                    startRestoreTask(null);
                }
            } else {
                setDone(R.string.backup_created);
            }
        } else {
            setDone(R.string.error_generic);
        }
    }

    public void startRestoreTask(String password) {
        acquireExitLock();
        RestoreRequest request = new RestoreRequest();
        request.file = mBackupFile;
        request.password = password;
        mExecutor.execute(new RestoreTask(this, request));
    }

    public void cancel() {
        if (mBackupFile != null && mBackupFile.exists()) {
            if (!mBackupFile.delete())
                android.util.Log.w("BackupProgressActivity", "Failed to delete backup file on cancel");
        }
        setDone(mRestoreMode ? R.string.backup_restore_cancelled : R.string.backup_cancelled);
        setSlideAnimation(true);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
    }

    private static class BackupRequest {
        public String password;
    }

    private static class BackupTask implements Runnable {
        private final WeakReference<BackupProgressActivity> mActivity;
        private final Context mContext;
        private final BackupRequest mRequest;

        public BackupTask(BackupProgressActivity activity, BackupRequest request) {
            mActivity = new WeakReference<>(activity);
            mContext = activity.getApplicationContext();
            mRequest = request;
        }

        @Override
        public void run() {
            File backupFile = new File(mContext.getCacheDir(), "temp-backup.zip");
            if (backupFile.exists() && !backupFile.delete())
                android.util.Log.w("BackupProgressActivity", "Failed to delete old temp backup file");
            backupFile.deleteOnExit(); // in case something fails
            try {
                BackupManager.createBackup(mContext, backupFile, mRequest.password);
            } catch (IOException e) {
                android.util.Log.e("BackupProgressActivity", "Backup creation failed", e);
                if (!backupFile.delete())
                    android.util.Log.w("BackupProgressActivity", "Failed to delete temp backup file on error");
                backupFile = null;
            }
            final File result = backupFile;
            BackupProgressActivity activity = mActivity.get();
            if (activity != null) {
                activity.runOnUiThread(() -> activity.onBackupDone(result));
            }
        }
    }


    private static class RestoreRequest {
        public File file;
        public boolean deleteFile = true;
        public String password;
    }

    private static class RestoreTask implements Runnable {
        public static final int RESULT_OK = 0;
        public static final int RESULT_ERROR = 1;
        public static final int RESULT_INVALID_PASSWORD = 2;

        private final WeakReference<BackupProgressActivity> mActivity;
        private final Context mContext;
        private final RestoreRequest mRequest;

        public RestoreTask(BackupProgressActivity activity, RestoreRequest request) {
            mActivity = new WeakReference<>(activity);
            mContext = activity.getApplicationContext();
            mRequest = request;
        }

        @Override
        public void run() {
            RestoreRequest request = mRequest;
            int result;
            try {
                BackupManager.restoreBackup(mContext, request.file, request.password);
                if (request.deleteFile && request.file != null && request.file.exists()) {
                    if (!request.file.delete())
                        android.util.Log.w("BackupProgressActivity", "Failed to delete restore file");
                }
                result = RESULT_OK;
            } catch (IOException e) {
                android.util.Log.e("BackupProgressActivity", "Restore failed", e);
                if (e.getCause() != null && e.getCause() instanceof ZipException &&
                        ((ZipException) e.getCause()).getCode() == ZipExceptionConstants.WRONG_PASSWORD)
                    result = RESULT_INVALID_PASSWORD;
                else
                    result = RESULT_ERROR;
                if (request.deleteFile && request.file != null && request.file.exists()) {
                    if (!request.file.delete())
                        android.util.Log.w("BackupProgressActivity", "Failed to delete restore file on error");
                }
            }
            final int finalResult = result;
            BackupProgressActivity activity = mActivity.get();
            if (activity != null) {
                activity.runOnUiThread(() -> activity.onRestoreDone(finalResult));
            }
        }
    }


    private static class CopyRequest {
        public FileInputStream fis;
        public FileOutputStream fos;
        public ParcelFileDescriptor fd;
        public CopyRequest(FileInputStream fis, FileOutputStream fos, ParcelFileDescriptor fd) {
            this.fis = fis;
            this.fos = fos;
            this.fd = fd;
        }
    }

    private static class CopyFileTask implements Runnable {
        private final WeakReference<BackupProgressActivity> mActivity;
        private final CopyRequest mRequest;

        public CopyFileTask(BackupProgressActivity activity, CopyRequest request) {
            mActivity = new WeakReference<>(activity);
            mRequest = request;
        }

        @Override
        public void run() {
            boolean success = false;
            try {
                FileInputStream fis = mRequest.fis;
                FileOutputStream fos = mRequest.fos;
                byte[] buf = new byte[1024 * 16];
                int c;
                while ((c = fis.read(buf, 0, buf.length)) > 0) {
                    fos.write(buf, 0, c);
                }
                fis.close();
                fos.close();
                success = true;
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                try {
                    if (mRequest.fd != null)
                        mRequest.fd.close();
                } catch (Exception ignored) {
                }
            }
            final boolean finalSuccess = success;
            BackupProgressActivity activity = mActivity.get();
            if (activity != null) {
                activity.runOnUiThread(() -> activity.onBackupCopyDone(finalSuccess));
            }
        }
    }

}