package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.tgnet.ConnectionsManager;

/**
 * A reload commit writes the authentication key before the Java account
 * exists. The marker is on disk first, so a crash in that window is rolled
 * back on the next start instead of leaving a usable key behind.
 */
public final class OpengramReloadRecovery {

    private static final String PREFS = "opengram_reload";
    private static final String PENDING = "pending_commit_";

    private OpengramReloadRecovery() {
    }

    public static void markPending(Context context, int account) {
        if (context == null || !valid(account)) {
            return;
        }
        preferences(context).edit().putBoolean(PENDING + account, true).commit();
    }

    public static void clearPending(Context context, int account) {
        if (context == null || !valid(account)) {
            return;
        }
        preferences(context).edit().putBoolean(PENDING + account, false).commit();
    }

    public static boolean isPending(Context context, int account) {
        return context != null && valid(account) && preferences(context).getBoolean(PENDING + account, false);
    }

    public static void recoverOrphanedKeys(Context context) {
        if (context == null) {
            return;
        }
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (!isPending(context, account)) {
                continue;
            }
            if (UserConfig.getInstance(account).isClientActivated()) {
                clearPending(context, account);
                continue;
            }
            final int slot = account;
            ConnectionsManager.getInstance(slot).beginDiscardPersistedAuthKey((ok, ignoredDc, ignoredKey) -> {
                if (ok) {
                    clearPending(context, slot);
                }
            });
        }
    }

    private static boolean valid(int account) {
        return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
