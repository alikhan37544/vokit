package com.vokit.workspace;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.AttributionSource;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.IContentProvider;
import android.os.Binder;
import android.os.Process;

/**
 * Minimal shell-identity Context for app_process. Adapted from scrcpy's
 * FakeContext (Apache-2.0, Genymobile) so PackageManager, ActivityManager and
 * DisplayManager see the same com.android.shell identity as ADB.
 */
@SuppressLint("PrivateApi,DiscouragedPrivateApi")
final class FakeContext extends ContextWrapper {
    static final String PACKAGE_NAME = "com.android.shell";
    private static final FakeContext INSTANCE = new FakeContext();

    private final ContentResolver contentResolver = new ContentResolver(this) {
        @SuppressWarnings("unused")
        protected IContentProvider acquireProvider(Context context, String name) {
            return WorkspaceEnv.getContentProviderExternal(name, new Binder());
        }

        @SuppressWarnings("unused")
        public boolean releaseProvider(IContentProvider provider) {
            return false;
        }

        @SuppressWarnings("unused")
        protected IContentProvider acquireUnstableProvider(Context context, String name) {
            return null;
        }

        @SuppressWarnings("unused")
        public boolean releaseUnstableProvider(IContentProvider provider) {
            return false;
        }

        @SuppressWarnings("unused")
        public void unstableProviderDied(IContentProvider provider) {
        }
    };

    static FakeContext get() {
        return INSTANCE;
    }

    private FakeContext() {
        super(WorkspaceEnv.getSystemContext());
    }

    @Override
    public ContentResolver getContentResolver() {
        return contentResolver;
    }

    @Override
    public String getPackageName() {
        return PACKAGE_NAME;
    }

    @Override
    public String getOpPackageName() {
        return PACKAGE_NAME;
    }

    @TargetApi(31)
    @Override
    public AttributionSource getAttributionSource() {
        AttributionSource.Builder builder = new AttributionSource.Builder(Process.SHELL_UID);
        builder.setPackageName(PACKAGE_NAME);
        return builder.build();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public Context createPackageContext(String packageName, int flags) {
        return this;
    }
}
